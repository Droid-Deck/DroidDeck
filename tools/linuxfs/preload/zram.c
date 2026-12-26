#define _GNU_SOURCE
#pragma GCC optimize("no-stack-protector", "no-tree-loop-distribute-patterns")
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <time.h>
#if defined(__i386__)
#include <asm/ldt.h>
#endif
#include <unistd.h>

#include "memspill.h"

#ifndef PR_SET_SYSCALL_USER_DISPATCH
#define PR_SET_SYSCALL_USER_DISPATCH 59
#endif
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif
#ifndef ZR_CTL
#define ZR_CTL "/tmp/.dd-zram"
#endif
#define ZR_PATH 256
#define ZR_SWAPPED (1ULL << 62)
#define ZR_PRESENT (1ULL << 63)
#define ZR_BATCH 512
#define ZR_CHUNK (1UL << 20)
#define ZR_SLOT_BITS 15
#define ZR_SLOTS (1UL << ZR_SLOT_BITS)
#define ZR_PROBES 16
#define ZR_HEAT_MAX 3
#define ZR_SKIP 32U
#define ZR_INLINE_KB (32UL << 10)
#define ZR_INLINE_CHUNKS 512UL
#define ZR_FAILED (~0UL)
#ifndef ZR_MEMINFO
#define ZR_MEMINFO "/proc/meminfo"
#endif
#define ZR_CANCELLED (-2L)
#define ZR_FUTEX_WAIT 0
#define ZR_PTRACE_DETACH 17
#define ZR_PTRACE_GETREGSET 0x4204
#define ZR_PTRACE_SEIZE 0x4206
#define ZR_PTRACE_INTERRUPT 0x4207
#define ZR_PTRACE_SETOPTIONS 0x4200
#define ZR_PTRACE_O_EXITKILL (1 << 20)
#define ZR_SPILL_CHUNK (8UL << 20)
#define ZR_READERS 3
#define ZR_READ_CHUNK (4UL << 20)
#define ZR_READ_IOV 64
#define ZR_SPILL_RUNS ((16UL << 20) / sizeof(struct zr_run))
#define ZR_SPILL_TIDS 8192
#define ZR_PARK_MS 3000
#define ZR_REFUSED_MS 100
#define ZR_RESUME_POLL_MS 50
#define ZR_STACK (128UL << 10)
#define ZR_THREAD (CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SIGHAND | CLONE_THREAD | CLONE_SYSVSEM | \
                   CLONE_SETTLS | CLONE_PARENT_SETTID | CLONE_CHILD_CLEARTID)
#define ZR_TEXT(x) #x
#define ZR_NR(x) ZR_TEXT(x)
#define ZR_CALL(n, a, b, c, d, e, f, ...) \
  zr_call((long)(n), (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
#define zr_sys(...) ZR_CALL(__VA_ARGS__, 0, 0, 0, 0, 0, 0, 0)

#if defined(__aarch64__)
#define ZR_MMAP SYS_mmap
__asm__(".pushsection .text\n"
        ".p2align 2\n"
        ".hidden zr_call\n"
        ".type zr_call, %function\n"
        "zr_call:\n"
        "  mov x8, x0\n"
        "  mov x0, x1\n"
        "  mov x1, x2\n"
        "  mov x2, x3\n"
        "  mov x3, x4\n"
        "  mov x4, x5\n"
        "  mov x5, x6\n"
        "  svc #0\n"
        "  ret\n"
        ".size zr_call, . - zr_call\n"
        ".hidden zr_clone\n"
        ".type zr_clone, %function\n"
        "zr_clone:\n"
        "  mov x5, x2\n"
        "  mov x2, x3\n"
        "  mov x3, x4\n"
        "  mov x4, x5\n"
        "  mov x8, #" ZR_NR(SYS_clone) "\n"
        "  svc #0\n"
        "  cbnz x0, 1f\n"
        "  mov x29, xzr\n"
        "  mov x30, xzr\n"
        "  bl zr_thread\n"
        "  mov x0, xzr\n"
        "  mov x8, #" ZR_NR(SYS_exit) "\n"
        "  svc #0\n"
        "  brk #0\n"
        "1:\n"
        "  ret\n"
        ".size zr_clone, . - zr_clone\n"
        ".popsection\n");
#elif defined(__x86_64__)
#define ZR_MMAP SYS_mmap
__asm__(".pushsection .text\n"
        ".p2align 4\n"
        ".hidden zr_call\n"
        ".type zr_call, @function\n"
        "zr_call:\n"
        "  mov %rdi, %rax\n"
        "  mov %rsi, %rdi\n"
        "  mov %rdx, %rsi\n"
        "  mov %rcx, %rdx\n"
        "  mov %r8, %r10\n"
        "  mov %r9, %r8\n"
        "  mov 8(%rsp), %r9\n"
        "  syscall\n"
        "  ret\n"
        ".size zr_call, . - zr_call\n"
        ".hidden zr_clone\n"
        ".type zr_clone, @function\n"
        "zr_clone:\n"
        "  mov %rdx, %r10\n"
        "  mov %rcx, %rdx\n"
        "  mov $" ZR_NR(SYS_clone) ", %eax\n"
        "  syscall\n"
        "  test %rax, %rax\n"
        "  jnz 1f\n"
        "  xor %ebp, %ebp\n"
        "  call zr_thread\n"
        "  xor %edi, %edi\n"
        "  mov $" ZR_NR(SYS_exit) ", %eax\n"
        "  syscall\n"
        "  hlt\n"
        "1:\n"
        "  ret\n"
        ".size zr_clone, . - zr_clone\n"
        ".popsection\n");
#elif defined(__i386__)
#define ZR_MMAP SYS_mmap2
__asm__(".pushsection .text\n"
        ".p2align 4\n"
        ".hidden zr_call\n"
        ".type zr_call, @function\n"
        "zr_call:\n"
        "  push %ebp\n"
        "  push %edi\n"
        "  push %esi\n"
        "  push %ebx\n"
        "  mov 20(%esp), %eax\n"
        "  mov 24(%esp), %ebx\n"
        "  mov 28(%esp), %ecx\n"
        "  mov 32(%esp), %edx\n"
        "  mov 36(%esp), %esi\n"
        "  mov 40(%esp), %edi\n"
        "  mov 44(%esp), %ebp\n"
        "  int $0x80\n"
        "  pop %ebx\n"
        "  pop %esi\n"
        "  pop %edi\n"
        "  pop %ebp\n"
        "  ret\n"
        ".size zr_call, . - zr_call\n"
        ".hidden zr_clone\n"
        ".type zr_clone, @function\n"
        "zr_clone:\n"
        "  push %ebx\n"
        "  push %esi\n"
        "  push %edi\n"
        "  mov 16(%esp), %ebx\n"
        "  mov 20(%esp), %ecx\n"
        "  mov 24(%esp), %edi\n"
        "  mov 28(%esp), %edx\n"
        "  mov 32(%esp), %esi\n"
        "  mov $" ZR_NR(SYS_clone) ", %eax\n"
        "  int $0x80\n"
        "  test %eax, %eax\n"
        "  jnz 1f\n"
        "  xor %ebp, %ebp\n"
        "  call zr_thread\n"
        "  xor %ebx, %ebx\n"
        "  mov $" ZR_NR(SYS_exit) ", %eax\n"
        "  int $0x80\n"
        "  hlt\n"
        "1:\n"
        "  pop %edi\n"
        "  pop %esi\n"
        "  pop %ebx\n"
        "  ret\n"
        ".size zr_clone, . - zr_clone\n"
        ".popsection\n");
#else
#error "zram.c needs a raw system call for this architecture"
#endif

long zr_call(long n, long a, long b, long c, long d, long e, long f) __attribute__((visibility("hidden")));
long zr_clone(long flags, char *stack, int *child, int *parent, void *tls) __attribute__((visibility("hidden")));
void zr_thread(void) __attribute__((visibility("hidden")));

static unsigned long zr_page;
static unsigned zr_requests;
static int zr_stack_busy;
static int zr_loaded;
static int zr_tid;
static long zr_filters;
static char *zr_stack;
static char zr_maps[8192];
static uint64_t zr_entries[ZR_BATCH];
static struct iovec zr_iov[ZR_BATCH];
static char zr_sink[ZR_BATCH];
static struct zr_slot {
  unsigned long key;
  uint16_t gen;
  uint16_t pushed;
  uint16_t kept;
  uint8_t heat;
  uint8_t skip;
} zr_slots[ZR_SLOTS];
static uint16_t zr_gen = 1;
static unsigned long zr_cursor;
static unsigned long zr_visits;
static struct zr_run {
  unsigned long addr, len, off, writable;
} *zr_runs;
static char *zr_bounce;  // followed by the readers' stacks
#define ZR_BOUNCE (ZR_SPILL_CHUNK + ZR_READERS * ZR_STACK)
static unsigned long zr_run_count;
static long zr_owner;
static long zr_reaper;
static int zr_seized;
static int zr_refused;
static long zr_held_at;
static uint32_t zr_tool;
static int zr_tids[ZR_SPILL_TIDS];
static signed char zr_stopped[ZR_SPILL_TIDS];
static unsigned char zr_signals[ZR_SPILL_TIDS];
static char *zr_helper_stack;
static int zr_helper_done;
static int zr_helper_discarded;
static int zr_helper_released;
static unsigned long zr_helper_spilled;
static unsigned long zr_baseline;  // the resume count the spill was asked under

static int zr_prefix(const char *text, const char *prefix) {
  while (*prefix)
    if (*text++ != *prefix++) return 0;
  return 1;
}

// A named mapping never merges with the game's anonymous memory, so excluding it from a spill excludes only it.
static void zr_name(long addr, unsigned long len) {
  zr_sys(SYS_prctl, 0x53564d41, 0, addr, len, "dd-zram");
}

static char *zr_find(char *text, char c, size_t n) {
  for (; n > 0; n--, text++)
    if (*text == c) return text;
  return NULL;
}

static char zr_ctl[ZR_PATH] = ZR_CTL;
static char zr_hold[ZR_PATH + sizeof(".hold")];
static char zr_resume[ZR_PATH + sizeof(".resume")];
static char zr_moving[ZR_PATH + sizeof(".move")];

static int zr_open(const char *path) {
  return (int)zr_sys(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
}

// Taken by whoever writes into another process, until the write is done. A mover holds it alone while it compares memory
// and maps a file there, so such a write is over before the comparison or comes after the mapping. A mover holds it for
// a few ms, so a writer that gets nothing for 2 s gives up. Returns 0, or the errno the write fails with: only a session
// without the file, and so without a mover, is written to unlocked.
__attribute__((visibility("hidden"))) int dd_write_lock(int *lock) {
  *lock = -1;
  int fd = zr_open(zr_moving);
  if (fd < 0) return fd == -ENOENT ? 0 : -fd;
  for (long waited = 0, step = 50;; step = step < 500 ? step * 2 : 1000) {
    long got = zr_sys(SYS_flock, fd, LOCK_SH | LOCK_NB);
    if (got == 0) {
      *lock = fd;
      return 0;
    }
    if (got != -EAGAIN && got != -EINTR) {
      zr_sys(SYS_close, fd);
      return (int)-got;
    }
    if (waited >= 2000000) {
      zr_sys(SYS_close, fd);
      return EAGAIN;
    }
    struct { long sec, nsec; } wait = {0, step * 1000};
    zr_sys(SYS_nanosleep, &wait, 0);
    waited += step;
  }
}

// The number after a request's mode: kB to trim, or for a spill the resume count it was asked under.
static unsigned long zr_request_arg;

static void zr_path(char *path, const char *suffix, int session, long pid) {
  char digits[20];
  size_t n = 0, d = 0;
  for (const char *p = zr_ctl; *p; p++) path[n++] = *p;
  for (const char *p = suffix; *p; p++) path[n++] = *p;
  if (session) path[n++] = 's';
  do digits[d++] = (char)('0' + pid % 10); while ((pid /= 10) > 0);
  while (d > 0) path[n++] = digits[--d];
  path[n] = 0;
}

static long zr_read_text(const char *path, char *text, size_t size) {
  int fd = zr_open(path);
  if (fd < 0) return 0;
  long n = zr_sys(SYS_read, fd, text, size);
  zr_sys(SYS_close, fd);
  return n;
}

// The session asks and is answered under names of its own ("s" before the pid): in a loaded session its programs know this
// one by the number it was saved with, which may be the kernel's number of another by now, and the app by the kernel's.
int dd_pid_virtual(int real) __attribute__((weak));
static long zr_session_pid(long pid) { return dd_pid_virtual ? dd_pid_virtual((int)pid) : pid; }
static int zr_by_session;        // who asked last
static int zr_spill_by_session;  // who asked for the spill under way

static int zr_mode(unsigned long *want) {
  char text[24];
  char own[sizeof(zr_ctl) + sizeof(".hold.s") + 20];
  long pid = zr_sys(SYS_getpid);
  zr_path(own, ".hold.", 0, pid);
  long n = zr_read_text(own, text, sizeof(text));
  if (n < 1) n = zr_read_text(zr_hold, text, sizeof(text));
  int session = n < 1;
  if (session) {
    zr_path(own, ".hold.", 1, zr_session_pid(pid));
    n = zr_read_text(own, text, sizeof(text));
    session = n > 0;
  }
  if (n < 1) n = zr_read_text(zr_ctl, text, sizeof(text));
  if (n < 1 || text[0] < '0' || text[0] > '4') return -1;
  unsigned long kb = 0;
  for (long i = 2; i < n && text[i] >= '0' && text[i] <= '9'; i++)
    kb = kb * 10 + (unsigned long)(text[i] - '0');
  zr_request_arg = kb;
  zr_by_session = session;
  *want = kb / (zr_page / 1024);
  if ((text[0] == '2' || text[0] == '3') && *want == 0) return -1;
  return text[0] - '0';
}

static unsigned long zr_hex(const char **p) {
  unsigned long v = 0;
  for (;; (*p)++) {
    char c = **p;
    if (c >= '0' && c <= '9') v = v * 16 + (unsigned long)(c - '0');
    else if (c >= 'a' && c <= 'f') v = v * 16 + (unsigned long)(c - 'a' + 10);
    else return v;
  }
}

static int zr_eligible(const char *line, int compress, unsigned long *start, unsigned long *end) {
  const char *p = line;
  *start = zr_hex(&p);
  if (*p++ != '-') return 0;
  *end = zr_hex(&p);
  if (*p++ != ' ' || p[0] != 'r' || p[3] != 'p') return 0;
  if (!compress) return 1;
  int writable = p[1] == 'w';
  if (p[2] == 'x' && !writable) return 0;
  for (int field = 0; field < 4; field++) {
    while (*p && *p != ' ') p++;
    while (*p == ' ') p++;
  }
  return (writable || compress == 1) && (*p == 0 || zr_prefix(p, "[heap]") || zr_prefix(p, "[anon:"));
}

static long zr_field(const char *text, const char *key);

// "0 <kB>" keeps that much memory free. Without room, each page read back makes Android reclaim another one,
// and its low memory killer ends programs over that, this session's included.
static int zr_may_read(void) {
  unsigned long keep = zr_request_arg, want;
  char text[160];
  if (keep == 0) return 1;
  if (zr_mode(&want) != 0) return 0;
  long n = zr_read_text(ZR_MEMINFO, text, sizeof(text) - 1);
  if (n < 1) return 1;
  text[n] = 0;
  return zr_field(text, "MemFree:") >= (long)keep;
}

static void zr_read_back(int pagemap, unsigned long start, unsigned long end) {
  pid_t self = (pid_t)zr_sys(SYS_getpid);
  struct iovec local = {zr_sink, 0};
  for (unsigned long addr = start; addr < end;) {
    unsigned long count = (end - addr) / zr_page;
    if (count > ZR_BATCH) count = ZR_BATCH;
    if (zr_sys(SYS_lseek, pagemap, (long)(addr / zr_page * sizeof(uint64_t)), SEEK_SET) < 0) return;
    long got = zr_sys(SYS_read, pagemap, zr_entries, count * sizeof(uint64_t));
    if (got < (long)sizeof(uint64_t)) return;
    unsigned long n = 0;
    for (unsigned long i = 0; i < (unsigned long)got / sizeof(uint64_t); i++) {
      if (!(zr_entries[i] & ZR_SWAPPED)) continue;
      zr_iov[n].iov_base = (void *)(addr + i * zr_page);
      zr_iov[n++].iov_len = 1;
    }
    if (n > 0 && !zr_may_read()) {
      zr_visits = 0;
      return;
    }
    for (unsigned long done = 0; done < n;) {
      local.iov_len = n - done;
      long r = zr_sys(SYS_process_vm_readv, self, &local, 1UL, zr_iov + done, n - done, 0UL);
      done += r > 0 ? (unsigned long)r : 1;
    }
    addr += (unsigned long)got / sizeof(uint64_t) * zr_page;
  }
}

static unsigned long zr_count(int pagemap, unsigned long start, unsigned long end, uint64_t bit) {
  unsigned long count = 0;
  long size = (long)((end - start) / zr_page * sizeof(uint64_t));
  long got;
  do {
    if (zr_sys(SYS_lseek, pagemap, (long)(start / zr_page * sizeof(uint64_t)), SEEK_SET) < 0) return ZR_FAILED;
    got = zr_sys(SYS_read, pagemap, zr_entries, size);
  } while (got == -EINTR);
  if (got != size) return ZR_FAILED;
  for (long i = 0; i < got / (long)sizeof(uint64_t); i++)
    if (zr_entries[i] & bit) count++;
  return count;
}

static struct zr_slot *zr_slot(unsigned long addr, int create) {
  unsigned long key = addr / zr_page + 1;
  // MiB-aligned chunks share the low page bits. Use the high bits of the Fibonacci hash.
  unsigned long home = (key * UINT64_C(11400714819323198485)) >> (64 - ZR_SLOT_BITS);
  for (unsigned long i = 0; i < ZR_PROBES; i++) {
    struct zr_slot *slot = &zr_slots[(home + i) % ZR_SLOTS];
    if (slot->key == key) return slot;
    if (slot->key == 0 && !create) return NULL;
    if (slot->key == 0) {
      slot->key = key;
      return slot;
    }
  }
  if (!create) return NULL;
  zr_slots[home] = (struct zr_slot){.key = key};
  return &zr_slots[home];
}

static unsigned long zr_trim(int pagemap, unsigned long start, unsigned long end,
                             unsigned long want, int force, unsigned long lo, unsigned long hi) {
  unsigned long done = 0;
  for (unsigned long addr = start, next; addr < end && done < want; addr = next) {
    next = (addr | (ZR_CHUNK - 1)) + 1;
    if (next > end || next < addr) next = end;
    if (next <= lo || addr >= hi) continue;
    if (zr_visits == 0) break;
    zr_visits--;
    zr_cursor = next;
    if (addr < (unsigned long)(zr_slots + ZR_SLOTS) && next > (unsigned long)zr_slots) continue;
    unsigned long present = zr_count(pagemap, addr, next, ZR_PRESENT);
    if (present == ZR_FAILED) continue;
    struct zr_slot *slot = zr_slot(addr, 0);
    if (slot != NULL && slot->gen == zr_gen && slot->pushed > 0) {
      if (present > slot->kept && (present - slot->kept) * 4 > slot->pushed) {
        if (slot->heat < ZR_HEAT_MAX) slot->heat++;
        slot->skip = (uint8_t)(ZR_SKIP << slot->heat > 255 ? 255 : ZR_SKIP << slot->heat);
        slot->pushed = 0;
      } else if (slot->heat > 0) {
        slot->heat--;
      }
    }
    if (slot != NULL && slot->skip > 0 && !force) {
      slot->skip--;
      continue;
    }
    if (present == 0) continue;
    unsigned long from = addr < lo ? lo : addr;
    unsigned long left = present;
    while (from < next && done + present - left < want) {
      unsigned long budget = want - done - (present - left);
      unsigned long i = (from - addr) / zr_page;
      for (; i < (next - addr) / zr_page && budget > 0; i++)
        if (zr_entries[i] & ZR_PRESENT) budget--;
      unsigned long to = addr + i * zr_page;
      zr_sys(SYS_madvise, from, to - from, MADV_PAGEOUT);
      from = to;
      unsigned long now = zr_count(pagemap, addr, next, ZR_PRESENT);
      if (now == ZR_FAILED) break;
      left = now < present ? now : present;
    }
    if (from < next) zr_cursor = from;
    if (left >= present) continue;
    if (slot == NULL) slot = zr_slot(addr, 1);
    if (slot->gen != zr_gen) slot->pushed = 0;
    slot->gen = zr_gen;
    slot->pushed = (uint16_t)(slot->pushed + present - left);
    slot->kept = (uint16_t)left;
    done += present - left;
  }
  return done;
}

static unsigned long zr_walk(int mode, unsigned long want, unsigned long lo, unsigned long hi) {
  int maps = zr_open("/proc/self/maps");
  if (maps < 0) return 0;
  int pagemap = mode == 1 ? -1 : zr_open("/proc/self/pagemap");
  if (mode != 1 && pagemap < 0) {
    zr_sys(SYS_close, maps);
    return 0;
  }
  unsigned long done = 0;
  size_t have = 0;
  while (done < want && zr_visits > 0) {
    long n = zr_sys(SYS_read, maps, zr_maps + have, sizeof(zr_maps) - 1 - have);
    if (n == -EINTR) continue;
    if (n <= 0) break;
    have += (size_t)n;
    zr_maps[have] = 0;
    char *line = zr_maps;
    char *nl;
    while (done < want && zr_visits > 0 && (nl = zr_find(line, '\n', have - (size_t)(line - zr_maps))) != NULL) {
      *nl = 0;
      unsigned long s, e;
      if (zr_eligible(line, mode, &s, &e) && e > s) {
        if (mode == 0) zr_read_back(pagemap, s, e);
        else if (mode == 1) zr_sys(SYS_madvise, s, e - s, MADV_PAGEOUT);
        else done += zr_trim(pagemap, s, e, want - done, mode == 3, lo, hi);
      }
      line = nl + 1;
    }
    have -= (size_t)(line - zr_maps);
    for (size_t i = 0; i < have; i++) zr_maps[i] = line[i];
    if (have == sizeof(zr_maps) - 1) have = 0;
  }
  if (pagemap >= 0) zr_sys(SYS_close, pagemap);
  zr_sys(SYS_close, maps);
  return done;
}

static void zr_answer_to(int session, long value, const char *suffix) {
  char path[sizeof(zr_ctl) + sizeof(".restored.s") + 20];
  char digits[20];
  size_t n = 0, d;
  long pid = __atomic_load_n(&zr_owner, __ATOMIC_ACQUIRE);
  if (pid == 0) pid = zr_sys(SYS_getpid);
  zr_path(path, suffix, session, session ? zr_session_pid(pid) : pid);
  int fd = (int)zr_sys(SYS_openat, AT_FDCWD, path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) return;
  if (value < -1) {
    path[n++] = '-';
    value = -value;
  }
  for (d = 0; value >= 0 && (d == 0 || value > 0); value /= 10) digits[d++] = (char)('0' + value % 10);
  while (d > 0) path[n++] = digits[--d];
  if (n > 0) zr_sys(SYS_write, fd, path, n);
  zr_sys(SYS_close, fd);
}

static void zr_ack(long value, const char *suffix) { zr_answer_to(zr_by_session, value, suffix); }

#if defined(__aarch64__) || defined(__x86_64__)
static void zr_nap(int *word, int value, long ms) {
  struct { long sec, nsec; } wait = {ms / 1000, ms % 1000 * 1000000};
  zr_sys(SYS_futex, word, ZR_FUTEX_WAIT, value, &wait, NULL, 0);
}

// The mark (SHIFT_MARK in tools/nativeguest/hook/clockshift.c) takes the call past the filter of a session loaded from
// a save. Its trap would kill a helper, which has every signal blocked, and before Linux 5.16 the program with it.
#define ZR_CLOCK_MARK 0x000044c55ca1ab1eULL

static long zr_now_us(void) {
  struct { long sec, nsec; } now = {0, 0};
  zr_sys(SYS_clock_gettime, CLOCK_MONOTONIC, &now, 0, 0, 0, ZR_CLOCK_MARK);
  return now.sec * 1000000 + now.nsec / 1000;
}

static long zr_now_ms(void) { return zr_now_us() / 1000; }

static size_t zr_digits(char *out, long value) {
  char digits[20];
  size_t d = 0, n = 0;
  do digits[d++] = (char)('0' + value % 10); while ((value /= 10) > 0);
  while (d > 0) out[n++] = digits[--d];
  return n;
}

static int zr_seized_index(long tid) {
  for (int i = 0; i < zr_seized; i++)
    if (zr_tids[i] == tid && zr_stopped[i] >= 0) return i;
  return -1;
}

static void zr_proc_path(char *path, long pid, const char *name) {
  size_t n = 6 + zr_digits(path + 6, pid);
  for (const char *p = "/proc/"; *p; p++) *path++ = *p;
  for (path += n - 6; *name; name++) *path++ = *name;
  *path = 0;
}

// Seizes the owner's threads it has not seized yet, which run on. Returns how many, or -1. One that ends just now counts
// as well: it may have started another that is not in this list.
static long zr_seize_new(void) {
  char path[48];
  zr_proc_path(path, zr_owner, "/task");
  int fd = (int)zr_sys(SYS_openat, AT_FDCWD, path, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
  if (fd < 0) return -1;
  long added = 0, got;
  while ((got = zr_sys(SYS_getdents64, fd, zr_maps, sizeof(zr_maps))) > 0) {
    for (long at = 0; at < got;) {
      unsigned short reclen = *(unsigned short *)(zr_maps + at + 16);
      const char *name = zr_maps + at + 19;
      at += reclen;
      long tid = 0;
      for (const char *p = name; *p >= '0' && *p <= '9'; p++) tid = tid * 10 + (*p - '0');
      if (tid <= 0 || tid == zr_reaper || zr_seized_index(tid) >= 0) continue;
      if (zr_seized == ZR_SPILL_TIDS) {
        added = -1;
        break;
      }
      long r = zr_sys(SYS_ptrace, ZR_PTRACE_SEIZE, tid, 0, 0);
      if (r == -ESRCH || (r == -EPERM && tid != zr_owner)) {
        zr_refused = 1;
        added++;
        continue;
      }
      if (r < 0) {
        added = -1;
        break;
      }
      zr_tids[zr_seized] = (int)tid;
      zr_signals[zr_seized] = 0;
      zr_stopped[zr_seized++] = 0;
      added++;
    }
    if (added < 0) break;
  }
  zr_sys(SYS_close, fd);
  return got < 0 ? -1 : added;
}

static void zr_detach_all(void) {
  for (int i = 0; i < zr_seized; i++)
    if (zr_stopped[i] >= 0) zr_sys(SYS_ptrace, ZR_PTRACE_DETACH, zr_tids[i], 0, zr_signals[i]);
  zr_seized = 0;
}

// Whether the owner has no other threads than those held here and the one that waits for this process. The list of its
// threads alone does not tell: the kernel leaves some out when another ends while it is read.
static int zr_all_held(void) {
  char path[48];
  long held = 1;
  zr_proc_path(path, zr_owner, "/status");
  long n = zr_read_text(path, zr_maps, sizeof(zr_maps) - 1);
  if (n <= 0) return 0;
  zr_maps[n] = 0;
  for (int i = 0; i < zr_seized; i++) held += zr_stopped[i] > 0;
  return zr_field(zr_maps, "Threads:") == held;
}

// A thread stopped by ptrace stays stopped whatever its signal mask, and SIGCONT does not start it again:
// only the detach after the restore does.
static int zr_seize_all(long limit) {
  zr_seized = 0;
  zr_held_at = 0;
  long start = zr_now_ms(), added;
  int idle = 0;
  do {
    int before = zr_seized;
    zr_refused = 0;
    added = zr_seize_new();
    if (added < 0) return 0;
    if (zr_held_at == 0) zr_held_at = zr_now_us();
    // Asked together, all are stopped for as long as one takes, not for the sum.
    for (int i = before; i < zr_seized; i++) zr_sys(SYS_ptrace, ZR_PTRACE_INTERRUPT, zr_tids[i], 0, 0);
    for (;;) {
      int status, waiting = 0;
      long tid;
      while ((tid = zr_sys(SYS_wait4, -1, &status, __WALL | WNOHANG, NULL)) > 0) {
        int i = zr_seized_index(tid);
        if (i < 0) continue;
        zr_stopped[i] = WIFSTOPPED(status) ? 1 : -1;
        // A signal that reached the thread before the interrupt stops it in that signal's delivery, which a
        // detach without the signal would drop.
        if (WIFSTOPPED(status) && (status >> 16) == 0) zr_signals[i] = (unsigned char)WSTOPSIG(status);
      }
      for (int i = 0; i < zr_seized; i++) waiting += zr_stopped[i] == 0;
      if (waiting == 0) break;
      long waited = zr_now_ms() - start;
      if (waited >= limit) return 0;
      if (waited < 2) zr_sys(SYS_sched_yield);
      else zr_nap(&idle, 0, 1);
    }
    if (added == 0 && !zr_all_held()) {
      zr_refused = 1;
      added = 1;
      zr_sys(SYS_sched_yield);
    }
    if (zr_refused && zr_now_ms() - start >= (limit < ZR_REFUSED_MS ? limit : ZR_REFUSED_MS)) return 0;
  } while (added > 0);
  return 1;
}

static void *zr_area(unsigned long len) {
  long area = zr_sys(ZR_MMAP, 0, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  if ((unsigned long)area > -4096UL) return NULL;
  zr_name(area, len);
  return (void *)area;
}

// The mover, for the tool that moves unused memory to a file: see memspill.h.
static int zr_in_discard(void) {
  if (__atomic_load_n(&dd_spill.busy, __ATOMIC_SEQ_CST) != 0) return 1;
  for (int t = 0; t < zr_seized; t++) {
    unsigned long regs[40];
    struct iovec into = {regs, sizeof(regs)};
    if (zr_stopped[t] <= 0) continue;
    if (zr_sys(SYS_ptrace, ZR_PTRACE_GETREGSET, zr_tids[t], 1, &into) < 0) return 1;
#if defined(__aarch64__)
    unsigned long pc = regs[32];
#else
    unsigned long pc = regs[16];
#endif
    for (int i = 0; i < 2; i++)
      if (pc > dd_spill.entry[i] && pc < dd_spill.entry[i] + dd_spill.entry_len[i]) return 1;
  }
  return 0;
}

static int zr_arm(void) {
  int status = dd_spill.status == DD_SPILL_IDLE ? dd_spill_arm() : dd_spill.status;
  if (status != DD_SPILL_WRITE) return status == DD_SPILL_ARMED;
  char path[48];
  zr_proc_path(path, zr_owner, "/mem");
  int mem = (int)zr_sys(SYS_openat, AT_FDCWD, path, O_RDWR | O_CLOEXEC, 0), written = 0;
  if (mem < 0) return 0;
  for (int i = 0; i < 2; i++)
    written += zr_sys(SYS_pwrite64, mem, dd_spill.code[i], dd_spill.code_len, dd_spill.site[i]) == (long)dd_spill.code_len;
  zr_sys(SYS_close, mem);
  if (written == 2) __atomic_store_n(&dd_spill.status, DD_SPILL_ARMED, __ATOMIC_RELEASE);
  return written == 2;
}

static long zr_hold_all(long limit) {
  if (!zr_seize_all(limit)) return DD_MOVE_STUCK;
  long answer = DD_MOVE_DONE;
  int status = dd_spill.status;
  if (status != DD_SPILL_ARMED && status != DD_SPILL_IDLE && status != DD_SPILL_WRITE) answer = DD_MOVE_NEVER;
  else if (zr_in_discard()) answer = DD_MOVE_LATER;
  else if (status != DD_SPILL_ARMED) answer = zr_arm() ? DD_MOVE_LATER : DD_MOVE_NEVER;
  if (answer != DD_MOVE_DONE) zr_detach_all();
  return answer;
}

// The bits come first: a discard of a page that is marked and not mapped only takes longer.
static long zr_put(int file, const struct dd_move_run *run) {
  struct dd_spill_table *t = (struct dd_spill_table *)dd_spill.table;
  uint64_t a = 0, b = t ? t->count : 0;
  while (a < b) {
    uint64_t mid = (a + b) / 2;
    if (t->runs[mid].end <= run->start) a = mid + 1;
    else b = mid;
  }
  if (t == NULL || a == t->count || t->runs[a].start > run->start || t->runs[a].end < run->start + run->bytes) return -EINVAL;
  uint64_t *bits = (uint64_t *)&t->runs[t->count];
  uint64_t bit = t->runs[a].first + (run->start - t->runs[a].start) / DD_SPILL_PAGE;
  for (uint64_t left = run->bytes / DD_SPILL_PAGE; left > 0; left--, bit++)
    __atomic_fetch_or(&bits[bit / 64], 1ULL << bit % 64, __ATOMIC_RELAXED);
  long at = zr_sys(SYS_mmap, run->start, run->bytes, run->protection, MAP_PRIVATE | MAP_FIXED | MAP_NORESERVE, file, run->offset);
  return at == (long)run->start ? 0 : at < 0 ? at : -EFAULT;
}

static int zr_receive(int fd, void *to, size_t size, long ms) {
  const long end = zr_now_ms() + ms;
  for (size_t have = 0; have < size;) {
    struct { int fd; short events, revents; } wait = {fd, 1 /* POLLIN */, 0};
    const long left = end > zr_now_ms() ? end - zr_now_ms() : 0;
    struct { long sec, nsec; } time = {left / 1000, left % 1000 * 1000000};
    long n = zr_sys(SYS_ppoll, &wait, 1, &time, NULL, 0);
    if (n == -EINTR) continue;
    if (n <= 0) return n < 0 || have > 0 ? -1 : 0;
    n = zr_sys(SYS_read, fd, (char *)to + have, size - have);
    if (n == -EINTR) continue;
    if (n <= 0) return -1;
    have += (size_t)n;
  }
  return 1;
}

static int zr_answer(int fd, long result, long value) {
  struct dd_move_answer answer = {result, value};
  return zr_sys(SYS_write, fd, &answer, sizeof(answer)) == (long)sizeof(answer);
}

static int zr_open_of(long pid, int number, int flags) {
  char path[48], name[24] = "/fd/";
  name[4 + zr_digits(name + 4, number)] = 0;
  zr_proc_path(path, pid, name);
  return (int)zr_sys(SYS_openat, AT_FDCWD, path, flags | O_CLOEXEC, 0);
}

// Its copies of the program's descriptors would keep pipes and sockets open that the program closes meanwhile.
static int zr_close_all(void) {
  int fd = (int)zr_sys(SYS_openat, AT_FDCWD, "/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
  long got;
  if (fd < 0) return 0;
  for (int closed = 1; closed;) {
    closed = 0;
    zr_sys(SYS_lseek, fd, 0, SEEK_SET);
    while ((got = zr_sys(SYS_getdents64, fd, zr_maps, sizeof(zr_maps))) > 0)
      for (long at = 0; at < got; at += *(unsigned short *)(zr_maps + at + 16)) {
        const char *name = zr_maps + at + 19;
        int number = 0;
        if (*name < '0' || *name > '9') continue;
        for (; *name; name++) number = number * 10 + (*name - '0');
        if (number != fd && zr_sys(SYS_close, number) == 0) closed = 1;
      }
  }
  zr_sys(SYS_close, fd);
  return 1;
}

static void zr_drop_table(uint64_t at) {
  const struct dd_spill_table *t = (const struct dd_spill_table *)at;
  if (t == NULL) return;
  const struct dd_spill_run *last = t->count ? &t->runs[t->count - 1] : NULL;
  uint64_t pages = last ? last->first + (last->end - last->start) / DD_SPILL_PAGE : 0;
  zr_sys(SYS_munmap, at, sizeof(*t) + t->count * sizeof(t->runs[0]) + (pages + 63) / 64 * 8);
}

static void zr_mover(void) {
  static struct dd_move_run runs[DD_MOVE_RUNS];
  zr_sys(SYS_prctl, PR_SET_NAME, "zr-move");
  if (!zr_close_all()) return;
  int orders = zr_open_of(zr_tool, dd_spill.orders, O_RDONLY);
  int answers = zr_open_of(zr_tool, dd_spill.answers, O_WRONLY);
  int file = zr_open_of(zr_tool, dd_spill.file, O_RDONLY);
  int lock = zr_open(zr_moving);
  if (orders < 0 || answers < 0 || file < 0 || lock < 0 || !zr_answer(answers, DD_MOVE_DONE, zr_sys(SYS_getpid))) return;
  int held = 0;
  for (;;) {
    struct dd_move_order order;
    int got = zr_receive(orders, &order, sizeof(order), held ? DD_MOVE_HOLD_MS : 1000);
    if (got == 0 && !held && zr_sys(SYS_getppid) == zr_owner) continue;
    if (got <= 0) break;
    long result = -EINVAL, value = 0;
    if (order.what == DD_MOVE_HOLD && !held) {
      const int locked = zr_sys(SYS_flock, lock, LOCK_EX | LOCK_NB) == 0;
      result = locked ? zr_hold_all((long)order.value) : DD_MOVE_LATER;
      held = result == DD_MOVE_DONE;
      // LATER with the lock taken has stopped the threads and let them go again.
      value = held || (locked && result == DD_MOVE_LATER && zr_held_at) ? zr_now_us() - zr_held_at : 0;
      if (!held && result != DD_MOVE_STUCK) zr_sys(SYS_flock, lock, LOCK_UN);
    } else if (order.what == DD_MOVE_TABLE && held) {
      long room = zr_sys(SYS_mmap, 0, order.value, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
      if (room <= 0) break;
      if (zr_receive(orders, (void *)room, order.value, DD_MOVE_HOLD_MS) != 1) {
        zr_sys(SYS_munmap, room, order.value);
        break;
      }
      // The program goes on from wherever this process dies, so what it knows of moved memory is dropped last.
      uint64_t old = dd_spill.table;
      __atomic_store_n(&dd_spill.table, (uint64_t)room, __ATOMIC_RELEASE);
      __atomic_store_n(&dd_spill.moves, 0, __ATOMIC_RELEASE);
      __atomic_store_n(&dd_spill.every, 0, __ATOMIC_RELEASE);
      zr_drop_table(old);
      result = 0;
    } else if (order.what == DD_MOVE_MAP && held && order.count <= DD_MOVE_RUNS) {
      if (zr_receive(orders, runs, order.count * sizeof(runs[0]), DD_MOVE_HOLD_MS) != 1) break;
      for (result = 0; value < order.count && (result = zr_put(file, &runs[value])) == 0;) value++;
    } else if (order.what == DD_MOVE_GO && held) {
      zr_detach_all();
      zr_sys(SYS_flock, lock, LOCK_UN);
      held = 0;
      result = 0;
      value = zr_now_us() - zr_held_at;
    }
    // Threads that did not stop in time are still seized, and only the end of the tracer lets them go.
    if (!zr_answer(answers, result, value) || result == DD_MOVE_STUCK) break;
  }
  zr_detach_all();
  if (held) zr_answer(answers, DD_MOVE_LET_GO, zr_now_us() - zr_held_at);
}

#endif

#if defined(__aarch64__)
static int zr_read_small(const char *path, char *text, long size) {
  int fd = zr_open(path);
  if (fd < 0) return 0;
  long n;
  do n = zr_sys(SYS_read, fd, text, size); while (n == -EINTR);
  zr_sys(SYS_close, fd);
  return n > 0 ? (int)n : 0;
}

// The spill must not drop the memory it runs on: the stacks, this file's state and the run index.
static int zr_own(unsigned long start, unsigned long end) {
  const unsigned long marks[] = {
      (unsigned long)zr_slots, (unsigned long)&zr_owner, (unsigned long)zr_maps, (unsigned long)zr_entries,
      (unsigned long)zr_tids, (unsigned long)zr_stack, (unsigned long)zr_runs, (unsigned long)zr_helper_stack,
      (unsigned long)zr_bounce,
  };
  for (unsigned long i = 0; i < sizeof(marks) / sizeof(marks[0]); i++)
    if (marks[i] >= start && marks[i] < end) return 1;
  return 0;
}

static int zr_flag(const char *flags, char a, char b) {
  for (const char *p = flags; p[0] && p[1]; p++)
    if (p[0] == a && p[1] == b && (p == flags || p[-1] == ' ') && (p[2] == ' ' || p[2] == 0 || p[2] == '\n'))
      return 1;
  return 0;
}

// Private anonymous memory that can be read, whatever else its protection allows now.
static int zr_spillable(const char *line, unsigned long *start, unsigned long *end, int *writable) {
  const char *p = line;
  *start = zr_hex(&p);
  if (*p++ != '-') return 0;
  *end = zr_hex(&p);
  if (*p++ != ' ' || p[0] != 'r' || p[3] != 'p') return 0;
  *writable = p[1] == 'w';
  for (int field = 0; field < 4; field++) {
    while (*p && *p != ' ') p++;
    while (*p == ' ') p++;
  }
  return *p == 0 || zr_prefix(p, "[heap]") || zr_prefix(p, "[stack]") || zr_prefix(p, "[anon:");
}

static long zr_io(long call, int fd, unsigned long addr, unsigned long len, unsigned long off, int *direct) {
  unsigned long done = 0;
  while (done < len) {
    unsigned long step = len - done > ZR_SPILL_CHUNK ? ZR_SPILL_CHUNK : len - done;
    long n = zr_sys(call, fd, addr + done, step, off + done);
    if (n == -EINTR) continue;
    if (n == -EINVAL && *direct) {
      long flags = zr_sys(SYS_fcntl, fd, F_GETFL);
      if (flags < 0 || zr_sys(SYS_fcntl, fd, F_SETFL, flags & ~O_DIRECT) < 0) return -1;
      *direct = 0;
      continue;
    }
    if (n <= 0) return -1;
    // f2fs on an encrypted volume may serve O_DIRECT through the page cache without saying so; a failed
    // writeback (EIO, ENOSPC) leaves the run in memory.
    if (call == SYS_pwrite64) {
      long synced = zr_sys(SYS_sync_file_range, fd, off + done, n, 7);
      if (synced < 0 && synced != -ENOSYS && synced != -EINVAL) return -1;
    }
    zr_sys(SYS_fadvise64, fd, off + done, n, 4);
    done += (unsigned long)n;
  }
  return 0;
}

static struct {
  int fd, direct, active, failed;
  unsigned long next, total;
} zr_job;

static int zr_readv(struct iovec *iov, int count, unsigned long off) {
  while (count > 0) {
    long n = zr_sys(SYS_preadv, zr_job.fd, iov, count, off);
    if (n == -EINTR) continue;
    if (n == -EINVAL && __atomic_load_n(&zr_job.direct, __ATOMIC_ACQUIRE)) {
      long flags = zr_sys(SYS_fcntl, zr_job.fd, F_GETFL);
      if (flags < 0 || zr_sys(SYS_fcntl, zr_job.fd, F_SETFL, flags & ~O_DIRECT) < 0) return -1;
      __atomic_store_n(&zr_job.direct, 0, __ATOMIC_RELEASE);
      continue;
    }
    if (n <= 0) return -1;
    zr_sys(SYS_fadvise64, zr_job.fd, off, n, 4);
    off += (unsigned long)n;
    for (; count > 0 && (unsigned long)n >= iov->iov_len; iov++, count--) n -= (long)iov->iov_len;
    if (count > 0) {
      iov->iov_base = (char *)iov->iov_base + n;
      iov->iov_len -= (unsigned long)n;
    }
  }
  return 0;
}

// Each reader takes the next chunk of the file and reads it straight into the pages it came from, so that one
// reader's page faults overlap another's wait for storage.
static void zr_read_part(void) {
  struct iovec iov[ZR_READ_IOV];
  while (!__atomic_load_n(&zr_job.failed, __ATOMIC_ACQUIRE)) {
    unsigned long at = __atomic_fetch_add(&zr_job.next, ZR_READ_CHUNK, __ATOMIC_ACQ_REL);
    if (at >= zr_job.total) return;
    unsigned long end = zr_job.total - at > ZR_READ_CHUNK ? at + ZR_READ_CHUNK : zr_job.total;
    unsigned long i = 0, last = zr_run_count;
    while (i < last) {
      unsigned long mid = (i + last) / 2;
      if (zr_runs[mid].off + zr_runs[mid].len <= at) i = mid + 1;
      else last = mid;
    }
    for (unsigned long pos = at; pos < end;) {
      unsigned long from = pos;
      int count = 0;
      while (count < ZR_READ_IOV && pos < end && zr_runs[i].writable) {
        const struct zr_run *run = &zr_runs[i];
        unsigned long to = run->off + run->len < end ? run->off + run->len : end;
        iov[count].iov_base = (void *)(run->addr + (pos - run->off));
        iov[count++].iov_len = to - pos;
        pos = to;
        if (to == run->off + run->len) i++;
      }
      if (count > 0) {
        if (zr_readv(iov, count, from) < 0) __atomic_store_n(&zr_job.failed, 1, __ATOMIC_RELEASE);
      } else {
        // Not writable in place: left for zr_restore_runs.
        pos = zr_runs[i].off + zr_runs[i].len;
        i++;
      }
    }
  }
}

// The runs are in the file in order and without gaps, so it is read in whole chunks, which storage serves many times
// faster than each run on its own. Pages that cannot be written in place go back through /proc/<pid>/mem, which the
// tracer may write.
static int zr_restore_runs(int fd, int mem, int *direct) {
  zr_job.fd = fd;
  zr_job.direct = *direct;
  zr_job.failed = 0;
  zr_job.next = 0;
  zr_job.total = zr_run_count ? zr_runs[zr_run_count - 1].off + zr_runs[zr_run_count - 1].len : 0;
  __atomic_store_n(&zr_job.active, 1, __ATOMIC_RELEASE);
  long readers[ZR_READERS];
  for (int i = 0; i < ZR_READERS; i++)
    readers[i] = zr_clone(CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SYSVSEM,
                          zr_bounce + ZR_SPILL_CHUNK + (i + 1) * ZR_STACK, NULL, NULL, NULL);
  zr_read_part();
  for (int i = 0; i < ZR_READERS; i++) {
    int status = 0;
    long got = 0;
    if (readers[i] <= 0) continue;
    while ((got = zr_sys(SYS_wait4, readers[i], &status, __WALL, NULL)) == -EINTR) {
    }
    // A reader that was killed left its chunk unread.
    if (got != readers[i] || status != 0) zr_job.failed = 1;
  }
  __atomic_store_n(&zr_job.active, 0, __ATOMIC_RELEASE);
  *direct = zr_job.direct;
  if (zr_job.failed) return -1;
  for (unsigned long i = 0; i < zr_run_count; i++) {
    const struct zr_run *run = &zr_runs[i];
    if (run->writable) continue;
    for (unsigned long done = 0; done < run->len;) {
      unsigned long step = run->len - done > ZR_SPILL_CHUNK ? ZR_SPILL_CHUNK : run->len - done;
      if (zr_io(SYS_pread64, fd, (unsigned long)zr_bounce, step, run->off + done, direct) < 0) return -1;
      for (unsigned long put = 0; put < step;) {
        long n = mem < 0 ? -1 : zr_sys(SYS_pwrite64, mem, zr_bounce + put, step - put, run->addr + done + put);
        if (n == -EINTR) continue;
        if (n <= 0) return -1;
        put += (unsigned long)n;
      }
      done += step;
    }
  }
  return 0;
}

static unsigned long zr_spill_range(int pagemap, int fd, unsigned long start, unsigned long end, int writable,
                                    unsigned long *off, int *direct, int *full) {
  unsigned long spilled = 0;
  for (unsigned long addr = start; addr < end && !*full;) {
    unsigned long count = (end - addr) / zr_page;
    if (count > ZR_BATCH) count = ZR_BATCH;
    if (zr_sys(SYS_lseek, pagemap, (long)(addr / zr_page * sizeof(uint64_t)), SEEK_SET) < 0) return spilled;
    long got = zr_sys(SYS_read, pagemap, zr_entries, count * sizeof(uint64_t));
    if (got < (long)sizeof(uint64_t)) return spilled;
    unsigned long pages = (unsigned long)got / sizeof(uint64_t);
    for (unsigned long i = 0; i < pages && !*full;) {
      if (!(zr_entries[i] & (ZR_PRESENT | ZR_SWAPPED))) {
        i++;
        continue;
      }
      unsigned long j = i;
      while (j < pages && (zr_entries[j] & (ZR_PRESENT | ZR_SWAPPED))) j++;
      unsigned long from = addr + i * zr_page, len = (j - i) * zr_page;
      if (zr_run_count == ZR_SPILL_RUNS || zr_io(SYS_pwrite64, fd, from, len, *off, direct) < 0) {
        *full = 1;
        break;
      }
      zr_helper_discarded = 1;
      if (zr_sys(SYS_madvise, from, len, MADV_DONTNEED) == 0) {
        zr_runs[zr_run_count++] = (struct zr_run){from, len, *off, (unsigned long)writable};
        *off += len;
        spilled += len;
      }
      i = j;
    }
    addr += pages * zr_page;
  }
  return spilled;
}

static unsigned long zr_spill_all(int fd, int *direct) {
  int smaps = zr_open("/proc/self/smaps");
  int pagemap = zr_open("/proc/self/pagemap");
  unsigned long spilled = 0, off = 0, s = 0, e = 0;
  int take = 0, full = 0, writable = 0;
  size_t have = 0;
  while (smaps >= 0 && pagemap >= 0 && !full) {
    long n = zr_sys(SYS_read, smaps, zr_maps + have, sizeof(zr_maps) - 1 - have);
    if (n == -EINTR) continue;
    if (n <= 0) break;
    have += (size_t)n;
    zr_maps[have] = 0;
    char *line = zr_maps, *nl;
    while (!full && (nl = zr_find(line, '\n', have - (size_t)(line - zr_maps))) != NULL) {
      *nl = 0;
      if ((line[0] >= '0' && line[0] <= '9') || (line[0] >= 'a' && line[0] <= 'f')) {
        take = zr_spillable(line, &s, &e, &writable) && e > s && !zr_own(s, e);
      } else if (take && zr_prefix(line, "VmFlags:")) {
        const char *flags = line + 8;
        // Tagged memory (mt) stays: dropping its pages drops the tags, which reading the bytes back cannot restore.
        if (!zr_flag(flags, 'u', 'm') && !zr_flag(flags, 'u', 'w') && !zr_flag(flags, 'l', 'o') &&
            !zr_flag(flags, 'i', 'o') && !zr_flag(flags, 'p', 'f') && !zr_flag(flags, 'm', 't'))
          spilled += zr_spill_range(pagemap, fd, s, e, writable, &off, direct, &full);
        take = 0;
      }
      line = nl + 1;
    }
    have -= (size_t)(line - zr_maps);
    for (size_t i = 0; i < have; i++) zr_maps[i] = line[i];
    if (have == sizeof(zr_maps) - 1) have = 0;
  }
  if (pagemap >= 0) zr_sys(SYS_close, pagemap);
  if (smaps >= 0) zr_sys(SYS_close, smaps);
  return spilled;
}

static int zr_spill_file(void) {
  char path[sizeof(zr_ctl) + sizeof(".spill.") + 20];
  char digits[20];
  size_t n = 0, d = 0;
  for (const char *p = zr_ctl; *p; p++) path[n++] = *p;
  for (const char *p = ".spill."; *p; p++) path[n++] = *p;
  long pid = zr_sys(SYS_getpid);
  do digits[d++] = (char)('0' + pid % 10); while ((pid /= 10) > 0);
  while (d > 0) path[n++] = digits[--d];
  path[n] = 0;
  int fd = (int)zr_sys(SYS_openat, AT_FDCWD, path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC | O_DIRECT, 0600);
  if (fd >= 0 && zr_sys(SYS_unlinkat, AT_FDCWD, path, 0) < 0) {
    zr_sys(SYS_close, fd);
    return -1;
  }
  return fd;
}

// A count other than the request's; a marker that cannot be read is no resume.
static int zr_resumed(void) {
  char now[24];
  int got = zr_read_small(zr_resume, now, sizeof(now));
  unsigned long count = 0;
  int digits = 0;
  for (int i = 0; i < got && now[i] >= '0' && now[i] <= '9'; i++, digits++) count = count * 10 + (unsigned long)(now[i] - '0');
  return digits > 0 && count != zr_baseline;
}

// Watched rather than polled for, so that the read back starts as soon as the resume count is written.
static int zr_watch_resume(void) {
  char dir[sizeof(zr_resume)];
  size_t n = 0;
  for (size_t i = 0; zr_resume[i]; i++) {
    dir[i] = zr_resume[i];
    if (zr_resume[i] == '/') n = i;
  }
  dir[n] = 0;
  int watch = (int)zr_sys(SYS_inotify_init1, O_NONBLOCK | O_CLOEXEC);
  if (watch >= 0 && zr_sys(SYS_inotify_add_watch, watch, dir, 0x88 /* IN_CLOSE_WRITE | IN_MOVED_TO */) < 0) {
    zr_sys(SYS_close, watch);
    watch = -1;
  }
  return watch;
}

// The resume count is looked at again when the folder changes, and each second for a lost owner.
static void zr_wait_resume(int watch, int *idle) {
  if (watch < 0) {
    zr_nap(idle, 0, ZR_RESUME_POLL_MS);
    return;
  }
  struct { int fd; short events, revents; } wait = {watch, 1 /* POLLIN */, 0};
  struct { long sec, nsec; } time = {1, 0};
  if (zr_sys(SYS_ppoll, &wait, 1, &time, NULL, 0) > 0)
    while (zr_sys(SYS_read, watch, zr_maps, sizeof(zr_maps)) > 0) {
    }
}

// Runs in a process that shares the owner's memory, so it keeps running while every owner thread is stopped.
// Once pages are dropped, the owner must not outlive a helper that ends without detaching: the kernel kills
// every thread still traced when its tracer exits. Only a stopped tracee takes options, which all are here.
static int zr_exit_kill(void) {
  for (int i = 0; i < zr_seized; i++) {
    if (zr_stopped[i] <= 0) continue;
    long r = zr_sys(SYS_ptrace, ZR_PTRACE_SETOPTIONS, zr_tids[i], 0, ZR_PTRACE_O_EXITKILL);
    if (r < 0 && r != -ESRCH) return 0;
  }
  return 1;
}

static void zr_helper(void) {
  zr_sys(SYS_prctl, PR_SET_NAME, "zr-spill");
  if (!zr_seize_all(ZR_PARK_MS) || zr_resumed() || !zr_exit_kill()) {
    zr_detach_all();
    return;
  }
  int fd = zr_spill_file();
  if (fd < 0) {
    zr_detach_all();
    return;
  }
  int direct = 1, idle = 0;
  zr_run_count = 0;
  unsigned long spilled = zr_spill_all(fd, &direct);
  zr_helper_spilled = spilled;
  zr_helper_done = 1;
  // nothing written (a full volume): the owner pages out to zram instead and acknowledges that
  if (spilled > 0) {
    zr_answer_to(zr_spill_by_session, (long)(spilled / 1024), ".ack.");
    int watch = zr_watch_resume();
    while (!zr_resumed()) {
      // reparented: the owner is gone and there is nothing to read back into
      if (zr_sys(SYS_getppid) != zr_owner) {
        zr_sys(SYS_close, fd);
        return;
      }
      zr_wait_resume(watch, &idle);
    }
    if (watch >= 0) zr_sys(SYS_close, watch);
    char path[48] = "/proc/";
    size_t n = 6 + zr_digits(path + 6, zr_owner);
    for (const char *p = "/mem"; *p; p++) path[n++] = *p;
    path[n] = 0;
    int mem = (int)zr_sys(SYS_openat, AT_FDCWD, path, O_RDWR | O_CLOEXEC, 0);
    int restored = 1;
    if (zr_restore_runs(fd, mem, &direct) < 0) {
      zr_sys(SYS_kill, zr_owner, SIGKILL);
      restored = 0;
    }
    if (mem >= 0) zr_sys(SYS_close, mem);
    zr_sys(SYS_close, fd);
    zr_helper_released = restored;
    zr_detach_all();
    // After the detach, so a controller that sees the marker finds the process out of its tracing stop. It names
    // the count the spill was asked under: a marker that lands late cannot complete a later spill.
    if (restored) zr_answer_to(zr_spill_by_session, (long)zr_baseline, ".restored.");
    return;
  }
  zr_helper_released = 1;
  zr_sys(SYS_close, fd);
  zr_detach_all();
}

static int zr_spill(void) {
  if (zr_runs == NULL) zr_runs = zr_area(ZR_SPILL_RUNS * sizeof(struct zr_run));
  if (zr_helper_stack == NULL) zr_helper_stack = zr_area(ZR_STACK);
  if (zr_bounce == NULL) zr_bounce = zr_area(ZR_BOUNCE);
  if (zr_runs == NULL || zr_helper_stack == NULL || zr_bounce == NULL) return 0;
  zr_baseline = zr_request_arg;
  zr_spill_by_session = zr_by_session;
  zr_helper_done = 0;
  zr_helper_spilled = 0;
  zr_helper_discarded = 0;
  zr_helper_released = 0;
  zr_reaper = zr_sys(SYS_gettid);
  __atomic_store_n(&zr_owner, zr_sys(SYS_getpid), __ATOMIC_RELEASE);
  long child = zr_clone(CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SYSVSEM, zr_helper_stack + ZR_STACK, NULL, NULL, NULL);
  if (child > 0) {
    int status;
    while (zr_sys(SYS_wait4, child, &status, __WALL, NULL) == -EINTR) {
    }
    // A helper that ended between dropping pages and reading them back took them with it.
    if (zr_helper_discarded && !zr_helper_released) zr_sys(SYS_kill, zr_sys(SYS_getpid), SIGKILL);
  }
  __atomic_store_n(&zr_owner, 0, __ATOMIC_RELEASE);
  return child > 0 && zr_helper_done && zr_helper_spilled > 0;
}
#endif

#if defined(__aarch64__) || defined(__x86_64__)
extern char __bss_start[] __attribute__((visibility("hidden")));
extern char _end[] __attribute__((visibility("hidden")));

static void zr_move(void) {
  uint32_t tool = __atomic_exchange_n(&dd_spill.tool, 0, __ATOMIC_ACQ_REL);
  if (tool == 0) return;
  if (zr_helper_stack == NULL) zr_helper_stack = zr_area(ZR_STACK);
  if (zr_helper_stack == NULL) return;
  const unsigned long own[DD_MOVE_OWN][2] = {
      {(unsigned long)__bss_start, (unsigned long)_end},
      {(unsigned long)zr_stack, (unsigned long)zr_stack + ZR_STACK},
      {(unsigned long)zr_helper_stack, (unsigned long)zr_helper_stack + ZR_STACK},
      {(unsigned long)zr_runs, zr_runs ? (unsigned long)(zr_runs + ZR_SPILL_RUNS) : 0},
      {(unsigned long)zr_bounce, zr_bounce ? (unsigned long)zr_bounce + ZR_BOUNCE : 0},
  };
  for (int i = 0; i < DD_MOVE_OWN; i++) dd_spill.own[i][0] = own[i][0], dd_spill.own[i][1] = own[i][1];
  zr_tool = tool;
  zr_reaper = zr_sys(SYS_gettid);
  __atomic_store_n(&zr_owner, zr_sys(SYS_getpid), __ATOMIC_RELEASE);
  long child = zr_clone(CLONE_VM, zr_helper_stack + ZR_STACK, NULL, NULL, NULL);
  int status;
  while (child > 0 && zr_sys(SYS_wait4, child, &status, __WALL, NULL) == -EINTR) {
  }
  __atomic_store_n(&zr_owner, 0, __ATOMIC_RELEASE);
  zr_tool = 0;
}
#endif

static void zr_request(int worker) {
  unsigned long want = 0;
#if defined(__aarch64__) || defined(__x86_64__)
  if (worker) zr_move();
#endif
  int mode = zr_mode(&want);
  if (mode < 0) return;
  if (mode == 4) {
    // A request that reaches this after the resume it was asked before has nothing left to do: the
    // controller no longer waits for it, and holding the process now would stop it after the resume.
#if defined(__aarch64__)
    zr_baseline = zr_request_arg;
    if (zr_resumed()) return;
#endif
    zr_ack(-1, ".ack.");
#if defined(__aarch64__)
    if (worker && zr_spill()) return;
    // it acknowledged the start, so the controller waits for a final answer
    if (zr_resumed()) {
      zr_ack(ZR_CANCELLED, ".ack.");
      return;
    }
#endif
    zr_visits = worker ? ZR_FAILED : ZR_INLINE_CHUNKS;
    zr_walk(1, 1, 0, 0);
    zr_gen++;
    zr_ack(0, ".ack.");
    return;
  }
  if (!worker && want > ZR_INLINE_KB / (zr_page / 1024)) want = ZR_INLINE_KB / (zr_page / 1024);
  zr_visits = worker ? ZR_FAILED : ZR_INLINE_CHUNKS;
  if (mode > 0) zr_ack(-1, mode > 1 ? ".trim." : ".ack.");
  if (mode < 2) {
    zr_walk(mode, 1, 0, 0);
    zr_gen++;
    if (mode == 1) zr_ack(1, ".ack.");
    return;
  }
  unsigned long from = zr_cursor;
  unsigned long done = zr_walk(mode, want, from, ~0UL);
  if (done < want && from > 0) done += zr_walk(mode, want - done, 0, from);
  zr_ack((long)(done * (zr_page / 1024)), ".trim.");
}

static void zr_drain(int worker) {
  unsigned seen;
  do {
    seen = __atomic_load_n(&zr_requests, __ATOMIC_ACQUIRE);
    zr_request(worker);
  } while (!__atomic_compare_exchange_n(&zr_requests, &seen, 0, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE));
}

void zr_thread(void) {
#if defined(__aarch64__) || defined(__x86_64__)
  long owner = __atomic_load_n(&zr_owner, __ATOMIC_ACQUIRE);
  if (owner != 0 && zr_sys(SYS_getpid) != owner) {
#if defined(__aarch64__)
    if (__atomic_load_n(&zr_job.active, __ATOMIC_ACQUIRE)) {
      zr_read_part();
      return;
    }
#endif
    if (zr_tool != 0) zr_mover();
#if defined(__aarch64__)
    else zr_helper();
#endif
    return;
  }
#endif
  zr_sys(SYS_prctl, PR_SET_NAME, "zr-worker");
  zr_drain(1);
  // A load does not bring back the word that the kernel clears when this thread ends.
  if (__atomic_load_n(&zr_loaded, __ATOMIC_ACQUIRE)) zr_sys(SYS_set_tid_address, &zr_stack_busy);
}

static void *zr_tls(void *desc) {
#if defined(__aarch64__)
  (void)desc;
  return __builtin_thread_pointer();
#elif defined(__x86_64__)
  (void)desc;
  void *self;
  __asm__("mov %%fs:0, %0" : "=r"(self));
  return self;
#else
  struct user_desc *entry = desc;
  unsigned short selector;
  __asm__("mov %%gs, %0" : "=r"(selector));
  entry->entry_number = selector >> 3;
  return zr_sys(SYS_get_thread_area, entry) == 0 ? entry : NULL;
#endif
}

static long zr_field(const char *text, const char *key) {
  for (const char *line = text; *line; line++) {
    if ((line == text || line[-1] == '\n') && zr_prefix(line, key)) {
      long value = 0;
      for (const char *k = key; *k; k++) line++;
      while (*line == ' ' || *line == '\t') line++;
      for (; *line >= '0' && *line <= '9'; line++) value = value * 10 + (*line - '0');
      return value;
    }
  }
  return -1;
}

static int zr_status(char *text, long size, long *threads, long *filters) {
  int fd = zr_open("/proc/thread-self/status");
  if (fd < 0) return 0;
  long have = 0, n;
  while (have < size - 1 &&
         ((n = zr_sys(SYS_read, fd, text + have, (size_t)(size - 1 - have))) > 0 || n == -EINTR))
    if (n > 0) have += n;
  zr_sys(SYS_close, fd);
  text[have] = 0;
  *threads = zr_field(text, "Threads:");
  *filters = zr_field(text, "Seccomp_filters:");
  return have > 0;
}

// Some programs look for a second thread before they go into a sandbox, so one that has none gets it only for a move,
// which would otherwise keep it in this signal handler until the end.
static int zr_may_start(long threads) {
#if defined(__aarch64__) || defined(__x86_64__)
  if (__atomic_load_n(&dd_spill.tool, __ATOMIC_ACQUIRE) != 0) return 1;
#endif
  return threads >= 2;
}

// Called by a restore before the threads run: a loaded session has one filter more than the program started with. One
// that the program sets up for itself later still counts. zr_maps may hold what a thread was reading at the save.
__attribute__((visibility("default"))) void dd_zram_restored(void) {
  __atomic_store_n(&zr_loaded, 1, __ATOMIC_RELEASE);
  char text[2048];
  long threads;
  if (!zr_status(text, sizeof(text), &threads, &zr_filters)) zr_filters = -1;
}

static int zr_start(void) {
  long threads, filters;
  if (!zr_status(zr_maps, sizeof(zr_maps), &threads, &filters) || !zr_may_start(threads) || filters > zr_filters) return 0;
  if (zr_stack == NULL) {
    long base = zr_sys(ZR_MMAP, 0, ZR_STACK, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_STACK | MAP_NORESERVE, -1, 0);
    if ((unsigned long)base > -4096UL) return 0;
    zr_stack = (char *)base;
    zr_name(base, ZR_STACK);
  }
  struct { long sec, nsec; } wait = {0, 5000000};
  for (int i = 0; i < 20 && __atomic_load_n(&zr_stack_busy, __ATOMIC_ACQUIRE); i++)
    zr_sys(SYS_futex, &zr_stack_busy, ZR_FUTEX_WAIT, 1, &wait, NULL, 0);
  if (__atomic_load_n(&zr_stack_busy, __ATOMIC_ACQUIRE)) return 0;
  uint64_t desc[4] = {0};
  void *tls = zr_tls(desc);
  if (tls == NULL) return 0;
  uint64_t all = ~0ULL, previous;
  if (zr_sys(SYS_rt_sigprocmask, SIG_SETMASK, &all, &previous, sizeof(all)) != 0) return 0;
  __atomic_store_n(&zr_stack_busy, 1, __ATOMIC_RELEASE);
  long tid = zr_clone(ZR_THREAD, zr_stack + ZR_STACK, &zr_stack_busy, &zr_tid, tls);
  zr_sys(SYS_rt_sigprocmask, SIG_SETMASK, &previous, NULL, sizeof(previous));
  if (tid > 0) return 1;
  __atomic_store_n(&zr_stack_busy, 0, __ATOMIC_RELEASE);
  return 0;
}

static pthread_key_t zr_key;
static int zr_key_ready;
static pthread_mutex_t zr_key_lock = PTHREAD_MUTEX_INITIALIZER;
static unsigned char zr_idle;

static void zr_key_make(void) {
  if (__atomic_load_n(&zr_key_ready, __ATOMIC_ACQUIRE)) return;
  pthread_mutex_lock(&zr_key_lock);
  if (!__atomic_load_n(&zr_key_ready, __ATOMIC_ACQUIRE)) {
    pthread_key_t key;
    if (pthread_key_create(&key, NULL) == 0) {
      if (pthread_getspecific(key) == NULL) {
        zr_key = key;
        __atomic_store_n(&zr_key_ready, 1, __ATOMIC_RELEASE);
      } else {
        pthread_key_delete(key);
      }
    }
  }
  pthread_mutex_unlock(&zr_key_lock);
}

static void zr_key_child(void) {
  pthread_mutex_init(&zr_key_lock, NULL);
}

static volatile unsigned char *zr_selector(void) {
  return __atomic_load_n(&zr_key_ready, __ATOMIC_ACQUIRE) ? (volatile unsigned char *)pthread_getspecific(zr_key) : NULL;
}

int prctl(int option, ...) {
  va_list ap;
  va_start(ap, option);
  unsigned long arg2 = va_arg(ap, unsigned long);
  unsigned long arg3 = va_arg(ap, unsigned long);
  unsigned long arg4 = va_arg(ap, unsigned long);
  unsigned long arg5 = va_arg(ap, unsigned long);
  va_end(ap);
  int arming = option == PR_SET_SYSCALL_USER_DISPATCH && arg2;
  if (arming) {
    zr_key_make();
    if (!__atomic_load_n(&zr_key_ready, __ATOMIC_ACQUIRE)) {
      errno = EAGAIN;
      return -1;
    }
  }
  volatile unsigned char *dispatch = zr_selector();
  unsigned char selector = dispatch != NULL ? *dispatch : 0;
  if (selector) *dispatch = 0;
  if (arming && pthread_setspecific(zr_key, dispatch != NULL ? (void *)dispatch : (void *)&zr_idle) != 0) {
    if (selector) *dispatch = selector;
    errno = ENOMEM;
    return -1;
  }
  long result = zr_sys(SYS_prctl, option, arg2, arg3, arg4, arg5);
  int failed = (unsigned long)result > -4096UL;
  if (arming) pthread_setspecific(zr_key, failed ? (void *)dispatch : (void *)arg5);
  if (selector) *dispatch = selector;
  int ready = __atomic_load_n(&zr_key_ready, __ATOMIC_ACQUIRE);
  if (failed) {
    errno = (int)-result;
    return -1;
  }
  if (option == PR_SET_SYSCALL_USER_DISPATCH && !arg2 && ready) pthread_setspecific(zr_key, NULL);
  return (int)result;
}

static void zr_handler(int sig, siginfo_t *info, void *context) {
  (void)sig;
  (void)context;
  if (info == NULL || info->si_code != SI_USER) return;
  volatile unsigned char *dispatch = zr_selector();
  unsigned char selector = dispatch != NULL ? *dispatch : 0;
  if (selector) *dispatch = 0;
  int saved = errno;
  if (__atomic_fetch_add(&zr_requests, 1, __ATOMIC_ACQ_REL) == 0 && !zr_start()) zr_drain(0);
  errno = saved;
  if (selector) *dispatch = selector;
}

static void zr_child(void) {
  __atomic_store_n(&zr_owner, 0, __ATOMIC_RELEASE);
  __atomic_store_n(&zr_requests, 0, __ATOMIC_RELEASE);
  __atomic_store_n(&zr_stack_busy, 0, __ATOMIC_RELEASE);
}

// The native userland hook maps guest paths in libc only; these raw calls see the host's paths.
static void zr_paths(void) {
  const char *root = getenv("DDNATV_ROOT");
  size_t r = root && root[0] == '/' ? strlen(root) : 0, c = sizeof(ZR_CTL) - 1;
  while (r > 1 && root[r - 1] == '/') r--;
  if (r > 1 && ZR_CTL[0] == '/' && r + c < sizeof(zr_ctl)) {
    memcpy(zr_ctl, root, r);
    memcpy(zr_ctl + r, ZR_CTL, c + 1);
  }
  size_t n = strlen(zr_ctl);
  memcpy(zr_hold, zr_ctl, n);
  memcpy(zr_hold + n, ".hold", sizeof(".hold"));
  memcpy(zr_moving, zr_ctl, n);
  memcpy(zr_moving + n, ".move", sizeof(".move"));
  memcpy(zr_resume, zr_ctl, n);
  memcpy(zr_resume + n, ".resume", sizeof(".resume"));
}

__attribute__((constructor)) static void zr_init(void) {
  pthread_atfork(NULL, NULL, zr_key_child);
  zr_paths();
  int fd = zr_open(zr_ctl);
  if (fd < 0) return;
  zr_sys(SYS_close, fd);
  long page = sysconf(_SC_PAGESIZE);
  zr_page = page > 0 ? (unsigned long)page : 4096UL;
  long threads;
  if (!zr_status(zr_maps, sizeof(zr_maps), &threads, &zr_filters)) zr_filters = -1;
  struct sigaction old;
  if (sigaction(SIGURG, NULL, &old) != 0) return;
  if ((old.sa_flags & SA_SIGINFO) || old.sa_handler != SIG_DFL) return;
  struct sigaction sa;
  memset(&sa, 0, sizeof(sa));
  sa.sa_sigaction = zr_handler;
  sa.sa_flags = SA_SIGINFO | SA_RESTART;
  sigemptyset(&sa.sa_mask);
  if (sigaction(SIGURG, &sa, NULL) == 0) pthread_atfork(NULL, NULL, zr_child);
}
