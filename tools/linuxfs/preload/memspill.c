#define _GNU_SOURCE
#if defined(__aarch64__)
#pragma GCC target("general-regs-only")
#endif
#include "memspill.h"

#if defined(__aarch64__) || defined(__x86_64__)

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>

// Memory of steamwebhelper that lies unused during a game is replaced from outside by private mappings of a
// file. Discarding such a page brings the file's bytes back where malloc, PartitionAlloc and V8 count on
// zeroes, so libc's madvise() and mremap() are led here first. A seccomp filter cannot do this: glibc ends
// every thread with a madvise() while all signals are blocked, where SECCOMP_RET_TRAP kills the process, and
// a filter outlives exec while its handler does not.

#ifndef MADV_DONTNEED_LOCKED
#define MADV_DONTNEED_LOCKED 24
#endif
#define DD_MADV_GUARD_INSTALL 102
#ifndef MLOCK_ONFAULT
#define MLOCK_ONFAULT 1
#endif
#ifndef MREMAP_DONTUNMAP
#define MREMAP_DONTUNMAP 4
#endif
#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif

struct dd_spill_state dd_spill = {.magic = DD_SPILL_MAGIC};

static uintptr_t page = 4096;
static int *(*errno_at)(void);

static long raw(long nr, long a, long b, long c, long d, long e, long f) {
#if defined(__aarch64__)
  register long x8 __asm__("x8") = nr;
  register long x0 __asm__("x0") = a;
  register long x1 __asm__("x1") = b;
  register long x2 __asm__("x2") = c;
  register long x3 __asm__("x3") = d;
  register long x4 __asm__("x4") = e;
  register long x5 __asm__("x5") = f;
  __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
  return x0;
#else
  long ret;
  register long r10 __asm__("r10") = d;
  register long r8 __asm__("r8") = e;
  register long r9 __asm__("r9") = f;
  __asm__ volatile("syscall" : "=a"(ret) : "a"(nr), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9)
                   : "rcx", "r11", "memory", "cc");
  return ret;
#endif
}

static uintptr_t page_up(uintptr_t n) { return (n + page - 1) & ~(page - 1); }

static int discards(int advice) {
  return advice == MADV_DONTNEED || advice == MADV_FREE || advice == MADV_DONTNEED_LOCKED || advice == DD_MADV_GUARD_INSTALL;
}

// Whether the file may be mapped in lo..hi. With clear, notes that it no longer is.
static int spilled(const struct dd_spill_table *t, uintptr_t lo, uintptr_t hi, int clear) {
  int found = __atomic_load_n(&dd_spill.every, __ATOMIC_ACQUIRE) != 0;
  uint32_t moves = __atomic_load_n(&dd_spill.moves, __ATOMIC_ACQUIRE);
  for (uint32_t i = 0; i < moves && i < DD_SPILL_MOVES; i++)
    found |= dd_spill.moved[i][0] < hi && dd_spill.moved[i][1] > lo;
  uint64_t *bits = (uint64_t *)&t->runs[t->count];
  uint64_t a = 0, b = t->count;
  while (a < b) {
    uint64_t mid = (a + b) / 2;
    if (t->runs[mid].end <= lo) a = mid + 1;
    else b = mid;
  }
  for (; a < t->count && t->runs[a].start < hi; a++) {
    const struct dd_spill_run *run = &t->runs[a];
    uint64_t bit = run->first + ((lo > run->start ? lo : run->start) - run->start) / DD_SPILL_PAGE;
    uint64_t end = run->first + ((hi < run->end ? hi : run->end) - run->start) / DD_SPILL_PAGE;
    while (bit < end) {
      uint64_t n = 64 - bit % 64;
      if (n > end - bit) n = end - bit;
      uint64_t mask = (n == 64 ? ~0ULL : (1ULL << n) - 1) << bit % 64;
      if (clear) __atomic_fetch_and(&bits[bit / 64], ~mask, __ATOMIC_RELAXED);
      else if (__atomic_load_n(&bits[bit / 64], __ATOMIC_RELAXED) & mask) return 1;
      bit += n;
    }
  }
  return found;
}

// A discard that cannot be done right must not go unnoticed: stale bytes would pass for zeroes.
static int proc_open(const char *path, int flags) {
  for (int tries = 0;; tries++) {
    long fd = raw(SYS_openat, AT_FDCWD, (long)path, flags | O_CLOEXEC, 0, 0, 0);
    if (fd >= 0) return (int)fd;
    if (tries == 2000 || (fd != -EMFILE && fd != -ENFILE && fd != -ENOMEM && fd != -EINTR)) __builtin_trap();
    struct timespec wait = {0, 1000000};
    raw(SYS_nanosleep, (long)&wait, 0, 0, 0, 0, 0);
  }
}

// Whether part of lo..hi is locked. Beside this call only smaps tells, which is slow in a large process.
static int locked(uintptr_t lo, uintptr_t hi) {
  return raw(SYS_msync, (long)lo, (long)(hi - lo), MS_INVALIDATE, 0, 0, 0) == -EBUSY;
}

// Where the kernel ends a discard of lo..hi: it refuses locked memory, and does not get to what follows.
static uintptr_t before_lock(uintptr_t lo, uintptr_t hi) {
  if (!locked(lo, hi)) return hi;
  while (hi - lo > page) {
    uintptr_t mid = lo + (hi - lo) / page / 2 * page;
    if (locked(lo, mid)) hi = mid;
    else lo = mid;
  }
  return lo;
}

static int write_zeroes(uintptr_t lo, uintptr_t hi) {
  static const char zeroes[4096];
  int fd = proc_open("/proc/self/mem", O_RDWR);
  uintptr_t at = lo;
  while (at < hi && raw(SYS_pwrite64, fd, (long)zeroes, sizeof zeroes, (long)at, 0, 0) == sizeof zeroes) at += sizeof zeroes;
  raw(SYS_close, fd, 0, 0, 0, 0, 0);
  if (at < hi) return 0;
  __atomic_fetch_add(&dd_spill.zeroed, hi - lo, __ATOMIC_RELAXED);
  return 1;
}

// Puts fresh anonymous memory, with the protection and lock it has now, wherever the file is mapped in lo..hi. Where the
// kernel has no room for another mapping the file stays, and is overwritten when zero is set. Returns whether any stayed.
static int replace(uintptr_t lo, uintptr_t hi, int zero) {
  static const char name[] = DD_SPILL_NAME;
  const int length = sizeof name - 1;
  char buf[4096];
  uintptr_t number = 0, start = 0, end = 0;
  int field = 0, prot = 0, private = 0, matched = -1, stayed = 0;
  int fd = proc_open("/proc/self/maps", O_RDONLY);
  __atomic_fetch_add(&dd_spill.lookups, 1, __ATOMIC_RELAXED);
  for (;;) {
    long n = raw(SYS_read, fd, (long)buf, sizeof buf, 0, 0, 0);
    if (n < 0) __builtin_trap();
    if (n == 0) break;
    for (long i = 0; i < n; i++) {
      char c = buf[i];
      if (c == '\n') {
        if (start >= hi) goto done;
        uintptr_t from = start > lo ? start : lo, to = end < hi ? end : hi;
        if (matched == length && private && from < to) {
          if (zero) {
            if (!write_zeroes(from, to)) {
              // Some kernels let only a tracer write through a protection. All of the mapping changes, so none is split.
              if (raw(SYS_mprotect, (long)start, (long)(end - start), PROT_READ | PROT_WRITE, 0, 0, 0) || !write_zeroes(from, to))
                __builtin_trap();
              raw(SYS_mprotect, (long)start, (long)(end - start), prot, 0, 0, 0);
            }
          } else {
            int lock = locked(from, to);
            if (raw(SYS_mmap, (long)from, (long)(to - from), prot, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED | MAP_NORESERVE,
                    -1, 0) == (long)from) {
              if (lock) raw(SYS_mlock2, (long)from, (long)(to - from), MLOCK_ONFAULT, 0, 0, 0);
              __atomic_fetch_add(&dd_spill.discarded, to - from, __ATOMIC_RELAXED);
            } else {
              stayed = 1;
            }
          }
        }
        number = 0;
        field = prot = private = 0;
        matched = -1;
      } else if (field == 0) {
        if (c == '-') start = number, number = 0;
        else if (c == ' ') end = number, field = 1;
        else number = number * 16 + (uintptr_t)(c <= '9' ? c - '0' : c - 'a' + 10);
      } else if (field == 1) {
        if (c == 'r') prot |= PROT_READ;
        else if (c == 'w') prot |= PROT_WRITE;
        else if (c == 'x') prot |= PROT_EXEC;
        else if (c == 'p') private = 1;
        else if (c == ' ') field = 2;
      } else if (c == '/') {
        matched = 0;
      } else if (matched >= 0 && matched < length) {
        matched = c == name[matched] ? matched + 1 : -1;
      }
    }
  }
done:
  raw(SYS_close, fd, 0, 0, 0, 0, 0);
  return stayed;
}

// Kernels before 6.13 know no guard pages, those before 5.18 no MADV_DONTNEED_LOCKED. They leave the memory as it is.
static int works(int advice) {
  static int tried[2];
  int *known = &tried[advice == DD_MADV_GUARD_INSTALL];
  if (advice != DD_MADV_GUARD_INSTALL && advice != MADV_DONTNEED_LOCKED) return 1;
  int now = __atomic_load_n(known, __ATOMIC_RELAXED);
  if (now) return now > 0;
  long at = raw(SYS_mmap, 0, (long)page, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if ((unsigned long)at >= -4095UL) return 0;
  now = raw(SYS_madvise, at, (long)page, advice, 0, 0, 0) ? -1 : 1;
  raw(SYS_munmap, at, (long)page, 0, 0, 0, 0);
  __atomic_store_n(known, now, __ATOMIC_RELAXED);
  return now > 0;
}

static long spill_madvise(uintptr_t addr, size_t len, int advice) {
  if (!discards(advice)) return raw(SYS_madvise, (long)addr, (long)len, advice, 0, 0, 0);
#if defined(__aarch64__)
  uintptr_t lo = addr & ((1ULL << 56) - 1);  // the kernel ignores the tag byte
#else
  uintptr_t lo = addr;
#endif
  uintptr_t hi = lo + page_up(len), end;
  long ret;
  __atomic_fetch_add(&dd_spill.busy, 1, __ATOMIC_SEQ_CST);
  const struct dd_spill_table *t = (const struct dd_spill_table *)__atomic_load_n(&dd_spill.table, __ATOMIC_ACQUIRE);
  if (!t || (lo & (page - 1)) || page_up(len) < len || hi <= lo || !spilled(t, lo, hi, 0) || !works(advice)) {
    ret = raw(SYS_madvise, (long)addr, (long)len, advice, 0, 0, 0);
  } else if (end = advice == MADV_DONTNEED_LOCKED ? hi : before_lock(lo, hi), !replace(lo, end, 0)) {
    ret = raw(SYS_madvise, (long)addr, (long)len, advice, 0, 0, 0);
    spilled(t, lo, end, 1);
  } else if (advice == DD_MADV_GUARD_INSTALL) {
    ret = -ENOMEM;
  } else {
    ret = raw(SYS_madvise, (long)addr, (long)len, advice == MADV_FREE ? MADV_DONTNEED : advice, 0, 0, 0);
    replace(lo, end, 1);
  }
  __atomic_fetch_sub(&dd_spill.busy, 1, __ATOMIC_SEQ_CST);
  return ret;
}

static void note_move(uintptr_t lo, uintptr_t hi) {
  uint32_t i = __atomic_load_n(&dd_spill.moves, __ATOMIC_RELAXED);
  do {
    if (i == DD_SPILL_MOVES) {
      __atomic_store_n(&dd_spill.every, 1, __ATOMIC_RELEASE);
      return;
    }
  } while (!__atomic_compare_exchange_n(&dd_spill.moves, &i, i + 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED));
  dd_spill.moved[i][0] = lo;
  dd_spill.moved[i][1] = hi;
}

static long spill_mremap(uintptr_t old, size_t old_len, size_t new_len, int flags, uintptr_t to) {
  uintptr_t had = page_up(old_len), wants = page_up(new_len);
  __atomic_fetch_add(&dd_spill.busy, 1, __ATOMIC_SEQ_CST);
  const struct dd_spill_table *t = (const struct dd_spill_table *)__atomic_load_n(&dd_spill.table, __ATOMIC_ACQUIRE);
  int hit = t && old + had > old && spilled(t, old, old + had, 0);
  long ret = raw(SYS_mremap, (long)old, (long)old_len, (long)new_len, flags, (long)to, 0);
  if (hit && (unsigned long)ret < -4095UL) {
    uintptr_t now = (uintptr_t)ret;
    // The file goes on past the old end, or stops there and faults.
    if (wants > had && replace(now + had, now + wants, 0)) replace(now + had, now + wants, 1);
    if (now != old) {
      note_move(now, now + (had < wants ? had : wants));
      if ((flags & MREMAP_DONTUNMAP) && replace(old, old + had, 0)) replace(old, old + had, 1);
      else spilled(t, old, old + had, 1);
    }
  }
  __atomic_fetch_sub(&dd_spill.busy, 1, __ATOMIC_SEQ_CST);
  return ret;
}

static long result(long ret) {
  if ((unsigned long)ret < -4095UL) return ret;
  *errno_at() = (int)-ret;
  return -1;
}

static int libc_madvise(void *addr, size_t len, int advice) { return (int)result(spill_madvise((uintptr_t)addr, len, advice)); }

static void *libc_mremap(void *old, size_t old_len, size_t new_len, int flags, void *to) {
  return (void *)result(spill_mremap((uintptr_t)old, old_len, new_len, flags, (uintptr_t)to));
}

// Programs also reach the two calls through libc's syscall(), which has no entry of its own to change. They are counted in
// busy before anything is spilled too: the tool may come between a look at status and the system call.
__attribute__((visibility("hidden"))) int dd_spill_syscall(long number, const long *args, long *ret) {
  if (__atomic_load_n(&dd_spill.status, __ATOMIC_ACQUIRE) == DD_SPILL_OFF) return 0;
  if (number == SYS_madvise) *ret = result(spill_madvise((uintptr_t)args[0], (size_t)args[1], (int)args[2]));
  else if (number == SYS_mremap) *ret = result(spill_mremap((uintptr_t)args[0], (size_t)args[1], (size_t)args[2], (int)args[3], (uintptr_t)args[4]));
  else return 0;
  return 1;
}

// One instruction of each function becomes a jump to a page near libc, which jumps on to here. With a single
// instruction changed, a thread that is already further inside the function finishes the old one.
#define REACH (120UL << 20)  // an arm64 branch reaches 128 MB

#if defined(__aarch64__)
#define JUMP_BYTES 4
#define INSN_BTI_C 0xd503245fU
#define INSN_BTI_JC 0xd50324dfU
#define INSN_PACIASP 0xd503233fU
#define INSN_PACIBSP 0xd503237fU
#define INSN_AUTIASP 0xd50323bfU
#define INSN_NOP 0xd503201fU
#define INSN_SVC 0xd4000001U

static uintptr_t jump_site(uintptr_t entry, size_t size, long nr) {
  const uint32_t *code = (const uint32_t *)entry;
  uint32_t wants = 0xd2800008U | (uint32_t)nr << 5;
  size_t count = size / 4, at = 0;
  while (at < count && code[at] != wants) at++;
  size_t limit = at + 8 < count ? at + 8 : count;
  while (at < limit && code[at] != INSN_SVC) at++;
  if (at >= limit || code[0] == INSN_PACIBSP) return 0;
  return entry + (code[0] == INSN_BTI_C || code[0] == INSN_BTI_JC || code[0] == INSN_PACIASP ? 4 : 0);
}

static void write_far(uint32_t *out, uintptr_t entry, uintptr_t target) {
  out[0] = *(const uint32_t *)entry == INSN_PACIASP ? INSN_AUTIASP : INSN_NOP;
  out[1] = 0x58000070U;  // ldr x16, out + 4
  out[2] = 0xd61f0200U;  // br x16
  out[3] = INSN_NOP;
  memcpy(out + 4, &target, sizeof target);
}

static void write_near(uint8_t *out, uintptr_t site, uintptr_t far) {
  uint32_t insn = 0x14000000U | ((uint32_t)((intptr_t)(far - site) >> 2) & 0x3ffffffU);
  memcpy(out, &insn, sizeof insn);
}
#else
#define JUMP_BYTES 5

static uintptr_t jump_site(uintptr_t entry, size_t size, long nr) {
  const uint8_t *code = (const uint8_t *)entry;
  uint8_t wants[5] = {0xb8, (uint8_t)nr, 0, 0, 0};
  size_t at = 0;
  while (at + 7 <= size && memcmp(code + at, wants, sizeof wants)) at++;
  while (at + 2 <= size && !(code[at] == 0x0f && code[at + 1] == 0x05)) at++;
  if (at + 2 > size) return 0;
  return entry + (memcmp(code, "\xf3\x0f\x1e\xfa", 4) ? 0 : 4);
}

static void write_far(uint32_t *out, uintptr_t entry, uintptr_t target) {
  (void)entry;
  uint8_t code[12] = {0x48, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xe0};  // movabs rax, target; jmp rax
  memcpy(code + 2, &target, sizeof target);
  memcpy(out, code, sizeof code);
}

static void write_near(uint8_t *out, uintptr_t site, uintptr_t far) {
  int32_t distance = (int32_t)(far - (site + JUMP_BYTES));
  out[0] = 0xe9;
  memcpy(out + 1, &distance, sizeof distance);
}
#endif

#define FAR_WORDS 8

// The page of the gap lo..hi that is closest to at, if it is in reach and the kernel gives it.
static uint32_t *map_gap(uintptr_t lo, uintptr_t hi, uintptr_t at) {
  if (hi < lo + page) return NULL;
  uintptr_t want = lo > at ? lo : hi - page;
  if ((want > at ? want - at : at - want) > REACH) return NULL;
  long got = raw(SYS_mmap, (long)want, (long)page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
  if (got == (long)want) return (uint32_t *)want;
  if ((unsigned long)got < -4095UL) raw(SYS_munmap, got, (long)page, 0, 0, 0, 0);
  return NULL;
}

// The web helper has hundreds of megabytes of libraries around libc, with gaps of less than 64 KB between them.
static uint32_t *map_near(uintptr_t at) {
  char buf[4096];
  uintptr_t number = 0, last = page;
  uint32_t *found = NULL;
  int in_range = 1;
  long n, fd = raw(SYS_openat, AT_FDCWD, (long)"/proc/self/maps", O_RDONLY | O_CLOEXEC, 0, 0, 0);
  if (fd < 0) return NULL;
  while (!found && (n = raw(SYS_read, fd, (long)buf, sizeof buf, 0, 0, 0)) > 0)
    for (long i = 0; i < n && !found; i++) {
      char c = buf[i];
      if (c == '\n') {
        number = 0;
        in_range = 1;
      } else if (in_range && c == '-') {
        if (number > last) found = map_gap(last, number, at);
        number = 0;
      } else if (in_range && c == ' ') {
        last = number;
        in_range = 0;
      } else if (in_range) {
        number = number * 16 + (uintptr_t)(c <= '9' ? c - '0' : c - 'a' + 10);
      }
    }
  raw(SYS_close, fd, 0, 0, 0, 0, 0);
  return found;
}

// Only raw system calls: the other threads are stopped anywhere, inside malloc and the loader included.
int dd_spill_arm(void) {
  static const long numbers[2] = {SYS_madvise, SYS_mremap};
  const uintptr_t targets[2] = {(uintptr_t)libc_madvise, (uintptr_t)libc_mremap};
  if (dd_spill.status != DD_SPILL_IDLE) return dd_spill.status;
  int status = DD_SPILL_ARMED;
  for (int i = 0; i < 2; i++)
    if (!(dd_spill.site[i] = jump_site(dd_spill.entry[i], dd_spill.entry_len[i], numbers[i]))) return dd_spill.status = DD_SPILL_BAD_CODE;
  uint32_t *far = map_near(dd_spill.site[0]);
  if (!far) return dd_spill.status = DD_SPILL_NO_ROOM;
  for (int i = 0; i < 2; i++) {
    write_far(far + i * FAR_WORDS, dd_spill.entry[i], targets[i]);
    write_near(dd_spill.code[i], dd_spill.site[i], (uintptr_t)(far + i * FAR_WORDS));
  }
  dd_spill.code_len = JUMP_BYTES;
  __builtin___clear_cache((char *)far, (char *)(far + 2 * FAR_WORDS));
  if (raw(SYS_mprotect, (long)far, (long)page, PROT_READ | PROT_EXEC, 0, 0, 0)) return dd_spill.status = DD_SPILL_NO_EXEC;
  long fd = raw(SYS_openat, AT_FDCWD, (long)"/proc/self/mem", O_RDWR | O_CLOEXEC, 0, 0, 0);
  for (int i = 1; i >= 0 && status == DD_SPILL_ARMED; i--) {
    if (fd < 0 || raw(SYS_pwrite64, fd, (long)dd_spill.code[i], JUMP_BYTES, (long)dd_spill.site[i], 0, 0) != JUMP_BYTES) status = DD_SPILL_WRITE;
    __builtin___clear_cache((char *)dd_spill.site[i], (char *)dd_spill.site[i] + JUMP_BYTES);
  }
  if (fd >= 0) raw(SYS_close, fd, 0, 0, 0, 0, 0);
  __atomic_store_n(&dd_spill.status, status, __ATOMIC_RELEASE);
  return status;
}

static uint64_t function(void *libc, const char *name, uint64_t *size) {
  Dl_info info;
  const ElfW(Sym) *symbol = NULL;
  void *at = dlsym(libc, name);
  if (!at || !dladdr1(at, &info, (void **)&symbol, RTLD_DL_SYMENT) || !symbol) return 0;
  *size = symbol->st_size;
  return (uint64_t)(uintptr_t)at;
}

// Programs that stay for the whole session and whose unused memory the session moves during a game. Every Windows program is
// "wine" at this point. Which of them is moved is up to the session.
static int may_spill(void) {
  static const char *const names[] = {"steamwebhelper", "steam", "wine", "wine-preloader", "python3", "crashpad_handler"};
  for (size_t i = 0; i < sizeof names / sizeof *names; i++)
    if (!strcmp(program_invocation_short_name, names[i])) return 1;
  return 0;
}

// The threads that were inside at a fork() are not in the child, and their counts would put off every move of it.
static void spill_child(void) { __atomic_store_n(&dd_spill.busy, 0, __ATOMIC_RELEASE); }

__attribute__((constructor)) static void spill_init(void) {
  if (!may_spill()) return;
  void *libc = dlopen("libc.so.6", RTLD_LAZY | RTLD_NOLOAD);
  if (!libc) return;
  dd_spill.entry[0] = function(libc, "madvise", &dd_spill.entry_len[0]);
  dd_spill.entry[1] = function(libc, "mremap", &dd_spill.entry_len[1]);
  page = (uintptr_t)getauxval(AT_PAGESZ);
  errno_at = __errno_location;
  pthread_atfork(NULL, NULL, spill_child);
  dd_spill.status = dd_spill.entry[0] && dd_spill.entry[1] ? DD_SPILL_IDLE : DD_SPILL_BAD_CODE;
}

#else

struct dd_spill_state dd_spill = {.magic = DD_SPILL_MAGIC};

int dd_spill_arm(void) { return dd_spill.status; }

#endif
