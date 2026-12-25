// Runs as "steamwebhelper" with libddsession.so preloaded.
//   basic [unsafe]             each discard on spilled memory against the same one on anonymous memory
//   limit                      discards when the process may not have another mapping
//   stress <seconds> [malloc] [unsafe]
//                              a second process stops this one again and again and spills what it finds
//   crowded                    dd_spill_arm() with little free memory near libc
//   bench                      what a discard costs
//   child                      a short workload, for a program started from the others
// unsafe spills without dd_spill_arm() and without a table: every mode must then find stale memory.
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <malloc.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/user.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "../linuxfs/preload/memspill.h"

#ifndef PTRACE_GET_RSEQ_CONFIGURATION
#define PTRACE_GET_RSEQ_CONFIGURATION 0x420f
#endif
#define PG 4096UL
#define MAX_RUNS 200000

extern char **environ;

struct shared {
  char path[256];
  int errors, stop, ready;
  struct {
    const char *format;
    int count;
    char text[160];
  } kinds[24];
  uint64_t allocations, callocs, regions, threads, forks, execs, remaps, remap_refused, lookups, discarded, every;
};

static struct shared *sh;
static struct dd_spill_state *state;
static int (*arm)(void);
static char self_path[512];

static double now_us(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec * 1e6 + t.tv_nsec / 1e3;
}

static void fail(const char *format, ...) {
  __atomic_fetch_add(&sh->errors, 1, __ATOMIC_RELAXED);
  for (size_t i = 0; i < sizeof sh->kinds / sizeof *sh->kinds; i++) {
    const char *none = NULL;
    if (__atomic_compare_exchange_n(&sh->kinds[i].format, &none, format, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
      va_list ap;
      va_start(ap, format);
      vsnprintf(sh->kinds[i].text, sizeof sh->kinds[i].text, format, ap);
      va_end(ap);
    } else if (none != format) {
      continue;
    }
    __atomic_fetch_add(&sh->kinds[i].count, 1, __ATOMIC_RELAXED);
    return;
  }
}

// ---- the outside tool ----

void one_syscall(void);
#if defined(__aarch64__)
typedef struct user_regs_struct regs;
#define REG_PC(r) (r).pc
__asm__(".text\n.globl one_syscall\n.type one_syscall, %function\none_syscall:\n  svc #0\n  ret\n");
#else
typedef struct user_regs_struct regs;
#define REG_PC(r) (r).rip
__asm__(".text\n.globl one_syscall\n.type one_syscall, @function\none_syscall:\n  syscall\n  ret\n");
#endif

static struct {
  pid_t pid;  // 0: this process
  int mem, tids[4096], count, ended, status, held;
} target;

static struct dd_spill_run runs[MAX_RUNS], merged[MAX_RUNS];
static size_t files;

static void die(const char *what) {
  fprintf(stderr, "tool: %s: %s, process %s %x\n", what, strerror(errno), target.ended ? "ended" : "alive", target.status);
  if (target.pid) kill(target.pid, SIGKILL);
  _exit(3);
}

// A dying process keeps its first thread until every other thread still traced here is collected, also those that
// were already dying when they should have been detached.
static int ended(void) {
  siginfo_t info;
  int st;
  while (!target.ended) {
    info.si_pid = 0;
    if (waitid(P_ALL, 0, &info, WEXITED | WNOHANG | WNOWAIT | __WALL) || !info.si_pid) break;
    if (info.si_code == CLD_TRAPPED || info.si_code == CLD_STOPPED) break;  // waitid() tells of these without being asked
    if (waitpid(info.si_pid, &st, WNOHANG | __WALL) == target.pid && !WIFSTOPPED(st)) target.ended = 1, target.status = st;
  }
  return target.ended;
}

static int await(int tid) {
  int st;
  for (;;) {
    pid_t got = waitpid(tid, &st, WNOHANG | __WALL);
    if (got == tid && tid == target.pid && !WIFSTOPPED(st)) target.ended = 1, target.status = st;
    if (got == tid) return WIFSTOPPED(st) ? WSTOPSIG(st) : 0;
    if (got < 0 || ended()) return 0;
    sched_yield();
  }
}

static void get_regs(int tid, regs *r) {
  struct iovec v = {r, sizeof *r};
  if (ptrace(PTRACE_GETREGSET, tid, (void *)NT_PRSTATUS, &v)) die("registers");
}

static void set_regs(int tid, regs *r) {
  struct iovec v = {r, sizeof *r};
  if (ptrace(PTRACE_SETREGSET, tid, (void *)NT_PRSTATUS, &v)) die("set registers");
}

// A signal that was on its way to the thread stops it first, and is handed over when the thread goes on.
static int run_on(int tid, int request) {
  int sig = ptrace(request, tid, 0, 0) ? 0 : await(tid);
  if (!sig) die("the thread is gone");
  if (sig != SIGTRAP && sig != SIGSEGV) target.held = sig;
  return sig;
}

static long remote(long nr, long a, long b, long c, long d, long e, long f) {
  if (!target.pid) {
    long ret = syscall(nr, a, b, c, d, e, f);
    return ret == -1 ? -errno : ret;
  }
  int tid = target.tids[0];
  regs old, r;
  get_regs(tid, &old);
  r = old;
#if defined(__aarch64__)
  r.regs[8] = nr, r.regs[0] = a, r.regs[1] = b, r.regs[2] = c, r.regs[3] = d, r.regs[4] = e, r.regs[5] = f;
#else
  r.orig_rax = -1, r.rax = nr, r.rdi = a, r.rsi = b, r.rdx = c, r.r10 = d, r.r8 = e, r.r9 = f;
#endif
  REG_PC(r) = (uintptr_t)one_syscall;
  set_regs(tid, &r);
  while (run_on(tid, PTRACE_SINGLESTEP) != SIGTRAP) {}
  get_regs(tid, &r);
  set_regs(tid, &old);
#if defined(__aarch64__)
  return (long)r.regs[0];
#else
  return (long)r.rax;
#endif
}

static int remote_arm(void) {
  if (!target.pid) return arm();
  int tid = target.tids[0], stopped;
  regs old, r;
  static char fp[1 << 16];
  struct iovec v = {fp, sizeof fp};
  get_regs(tid, &old);
  if (ptrace(PTRACE_GETREGSET, tid, (void *)NT_PRFPREG, &v)) die("fp registers");
  r = old;
#if defined(__aarch64__)
  r.sp = (r.sp - 1024) & ~15UL;
  r.regs[30] = 0;
#else
  uint64_t zero = 0;
  r.rsp = ((r.rsp - 1024) & ~15UL) - 8;
  if (pwrite(target.mem, &zero, 8, (off_t)r.rsp) != 8) die("stack");
  r.orig_rax = -1;
#endif
  REG_PC(r) = (uintptr_t)arm;
  set_regs(tid, &r);
  do {
    stopped = run_on(tid, PTRACE_CONT);
  } while (stopped != SIGSEGV);
  get_regs(tid, &r);
  if (REG_PC(r)) die("dd_spill_arm crashed");
  set_regs(tid, &old);
  if (ptrace(PTRACE_SETREGSET, tid, (void *)NT_PRFPREG, &v)) die("set fp registers");
#if defined(__aarch64__)
  return (int)r.regs[0];
#else
  return (int)r.rax;
#endif
}

static void stop_target(void) {
  char dir[64];
  target.count = 0;
  snprintf(dir, sizeof dir, "/proc/%d/task", target.pid);
  for (int added = 1; added;) {
    added = 0;
    DIR *d = opendir(dir);
    struct dirent *e;
    while (d && (e = readdir(d))) {
      int tid = atoi(e->d_name), have = tid == 0;
      for (int i = 0; i < target.count && !have; i++) have = target.tids[i] == tid;
      if (have || ptrace(PTRACE_SEIZE, tid, 0, 0)) continue;
      ptrace(PTRACE_INTERRUPT, tid, 0, 0);
      if (await(tid)) target.tids[target.count++] = tid, added = 1;
    }
    if (d) closedir(d);
  }
}

static void resume_target(void) {
  for (int i = 0; i < target.count; i++) ptrace(PTRACE_DETACH, target.tids[i], 0, (long)(i ? 0 : target.held));
  target.held = 0;
}

static void peek(uint64_t at, void *out, size_t n) {
  if (pread(target.mem, out, n, (off_t)at) != (ssize_t)n) die("read memory");
}

static void poke(uint64_t at, const void *in, size_t n) {
  if (pwrite(target.mem, in, n, (off_t)at) != (ssize_t)n) die("write memory");
}

static int by_start(const void *a, const void *b) {
  const struct dd_spill_run *x = a, *y = b;
  return x->start < y->start ? -1 : x->start > y->start;
}

static uint64_t table_at, table_size;

static void arm_target(void) {
  struct dd_spill_state s;
  int status = remote_arm(), armed = DD_SPILL_ARMED;
  if (status == DD_SPILL_WRITE) {
    peek((uint64_t)(uintptr_t)state, &s, sizeof s);
    for (int i = 0; i < 2; i++) {
      uint64_t from = s.site[i] & ~(PG - 1);
      if (!target.pid) mprotect((void *)from, 2 * PG, PROT_READ | PROT_WRITE | PROT_EXEC);
      poke(s.site[i], s.code[i], s.code_len);
      if (!target.pid) mprotect((void *)from, 2 * PG, PROT_READ | PROT_EXEC);
    }
    poke((uint64_t)(uintptr_t)&state->status, &armed, sizeof armed);
    printf("the tool wrote the code\n");
    status = armed;
  }
  if (status != DD_SPILL_ARMED) {
    printf("arm failed with %d\n", status);
    die("arm");
  }
}

static void put_table(size_t count) {
  char line[1024], path[64];
  size_t n = 0;
  if (target.pid) snprintf(path, sizeof path, "/proc/%d/maps", target.pid);
  else strcpy(path, "/proc/self/maps");
  FILE *f = fopen(path, "r");
  if (!f) die("read maps");
  while (n < MAX_RUNS && fgets(line, sizeof line, f)) {
    unsigned long a, b;
    char *name = strrchr(line, '/');
    if (name && !strncmp(name + 1, DD_SPILL_NAME, strlen(DD_SPILL_NAME)) && sscanf(line, "%lx-%lx", &a, &b) == 2)
      merged[n++] = (struct dd_spill_run){a, b, 0};
  }
  fclose(f);
  for (size_t i = 0; i < count && n < MAX_RUNS; i++) merged[n++] = runs[i];
  qsort(merged, n, sizeof *merged, by_start);
  size_t kept = 0;
  uint64_t pages = 0;
  for (size_t i = 0; i < n; i++) {
    if (kept && merged[i].start <= merged[kept - 1].end) {
      if (merged[i].end > merged[kept - 1].end) merged[kept - 1].end = merged[i].end;
    } else {
      merged[kept++] = merged[i];
    }
  }
  for (size_t i = 0; i < kept; i++) merged[i].first = pages, pages += (merged[i].end - merged[i].start) / PG;
  size_t head = sizeof(struct dd_spill_table) + kept * sizeof *merged, bytes = (pages + 63) / 64 * 8;
  uint64_t size = (head + bytes + PG - 1) & ~(PG - 1), old_at = table_at, old_size = table_size;
  char *image = malloc(size);
  memset(image, 0, size);
  ((struct dd_spill_table *)image)->count = kept;
  memcpy(((struct dd_spill_table *)image)->runs, merged, kept * sizeof *merged);
  for (uint64_t i = 0; i < pages; i++) ((uint64_t *)(image + head))[i / 64] |= 1ULL << i % 64;
  long at = remote(SYS_mmap, 0, (long)size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (at < 0 && at > -4096) die("table");
  table_at = (uint64_t)at, table_size = size;
  poke(table_at, image, size);
  poke((uint64_t)(uintptr_t)&state->table, &table_at, 8);
  uint32_t none[2] = {0, 0};
  poke((uint64_t)(uintptr_t)&state->moves, none, sizeof none);
  if (old_at) remote(SYS_munmap, (long)old_at, (long)old_size, 0, 0, 0, 0);
  free(image);
}

static uint64_t spill_runs(size_t count, const int *prots, int unsafe) {
  static char copy[1 << 20];
  uint64_t offset = 0;
  snprintf(sh->path, sizeof sh->path, "%s/%s%d-%zu", getenv("SPILL_DIR") ? getenv("SPILL_DIR") : "/tmp", DD_SPILL_NAME, getpid(), files++);
  int out = open(sh->path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
  if (out < 0) die(sh->path);
  for (size_t i = 0; i < count; i++)
    for (uint64_t at = runs[i].start; at < runs[i].end;) {
      size_t n = runs[i].end - at < sizeof copy ? runs[i].end - at : sizeof copy;
      peek(at, copy, n);
      if (write(out, copy, n) != (ssize_t)n) die("write file");
      at += n;
    }
  long fd = remote(SYS_openat, AT_FDCWD, (long)sh->path, O_RDONLY | O_CLOEXEC, 0, 0, 0);
  if (fd < 0) die("open in target");
  unlink(sh->path);
  if (!unsafe) put_table(count);
  for (size_t i = 0; i < count; i++) {
    uint64_t n = runs[i].end - runs[i].start;
    if (remote(SYS_mmap, (long)runs[i].start, (long)n, prots[i], MAP_PRIVATE | MAP_FIXED, fd, (long)offset) != (long)runs[i].start) die("map file");
    offset += n;
  }
  remote(SYS_close, fd, 0, 0, 0, 0, 0);
  close(out);
  return offset;
}

static int has_flag(const char *line, const char *flags) {
  for (; *flags; flags += 3) {
    char word[4] = {' ', flags[0], flags[1], 0};
    if (strstr(line, word)) return 1;
  }
  return 0;
}

// The kernel notes the CPU here whenever the thread goes on, so also while it makes the calls of this tool: a copy
// taken before them is old by the time it is mapped, for which newer kernels end the process.
static uint64_t written_by_kernel(int tid) {
  struct { uint64_t at; uint32_t size, signature, flags, pad; } rseq = {0};
  return ptrace(PTRACE_GET_RSEQ_CONFIGURATION, tid, sizeof rseq, &rseq) > 0 ? rseq.at & ~(PG - 1) : 0;
}

static size_t find_runs(int *prots, size_t most) {
  char path[64], line[1024];
  static uint64_t entries[4096];
  int split = rand() % 2;
  size_t count = 0;
  uint64_t rseq = written_by_kernel(target.tids[0]);
  snprintf(path, sizeof path, "/proc/%d/pagemap", target.pid);
  int pagemap = open(path, O_RDONLY | O_CLOEXEC);
  snprintf(path, sizeof path, "/proc/%d/smaps", target.pid);
  FILE *f = fopen(path, "r");
  if (pagemap < 0 || !f) die("read maps");
  uint64_t start = 0, end = 0;
  int prot = 0, wanted = 0;
  while (fgets(line, sizeof line, f)) {
    unsigned long a, b;
    char perms[8], name[512] = "";
    if (sscanf(line, "%lx-%lx %7s %*s %*s %*s %511[^\n]", &a, &b, perms, name) >= 3) {
      start = a, end = b;
      prot = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0);
      wanted = perms[3] == 'p' && perms[2] != 'x' && (!name[0] || !strcmp(name, "[heap]") || !strncmp(name, "[anon:", 6));
    } else if (!strncmp(line, "VmFlags:", 8) && wanted) {
      wanted = 0;
      if (has_flag(line, "lo\0io\0pf\0mt\0ht\0wf\0dc\0um\0uw\0gd\0sl\0")) continue;
      for (uint64_t at = start; at < end && count < most;) {
        size_t n = (end - at) / PG < 4096 ? (end - at) / PG : 4096;
        ssize_t got = pread(pagemap, entries, n * 8, (off_t)(at / PG * 8)) / 8;
        if (got <= 0) break;
        for (ssize_t i = 0; i < got && count < most; i++, at += PG) {
          if (at - table_at < table_size || at == rseq) continue;
          int here = (entries[i] >> 62) && !(entries[i] >> 61 & 1) && !(entries[i] >> 58 & 1);
          if (!here || (split && rand() % 8 == 0)) continue;
          if (count && runs[count - 1].end == at && prots[count - 1] == prot && !(split && rand() % 64 == 0)) runs[count - 1].end += PG;
          else runs[count] = (struct dd_spill_run){at, at + PG, 0}, prots[count++] = prot;
        }
        if (count == most) break;
      }
    }
  }
  fclose(f);
  close(pagemap);
  return count;
}

static int run_tool(pid_t pid, double seconds, int unsafe) {
  static int prots[MAX_RUNS];
  char path[64];
  int st, passes = 0, busy = 0;
  uint64_t bytes = 0;
  target.pid = pid;
  snprintf(path, sizeof path, "/proc/%d/mem", pid);
  target.mem = open(path, O_RDWR | O_CLOEXEC);
  if (target.mem < 0) die("open memory");
  while (!__atomic_load_n(&sh->ready, __ATOMIC_ACQUIRE)) usleep(1000);
  double started = now_us();
  while (now_us() - started < seconds * 1e6) {
    if (ended()) break;
    stop_target();
    if (target.ended) break;
    if (!target.count) continue;
    struct dd_spill_state s;
    peek((uint64_t)(uintptr_t)state, &s, sizeof s);
    int ok = 1;
    if (!unsafe) {
      if (s.magic != DD_SPILL_MAGIC || s.status < 0 || s.status == DD_SPILL_OFF) die("state");
      for (int i = 0; ok && i < target.count; i++) {
        regs r;
        get_regs(target.tids[i], &r);
        for (int k = 0; k < 2; k++) ok &= !(REG_PC(r) > s.entry[k] && REG_PC(r) < s.entry[k] + s.entry_len[k]);
      }
      if (ok && s.status == DD_SPILL_IDLE) {
        arm_target();
        ok = 0;
      }
      ok &= !s.busy;
      busy += s.busy != 0;
    }
    if (ok) {
      size_t n = find_runs(prots, 400);
      bytes += spill_runs(n, prots, unsafe);
      passes++;
    }
    resume_target();
    usleep(ok ? 20000 : 300);
  }
  __atomic_store_n(&sh->stop, 1, __ATOMIC_RELEASE);
  for (int waited = 0; !ended(); waited++) {
    if (waited == 600) {
      kill(pid, SIGKILL);
      fail("the process hung");
    }
    usleep(100000);
  }
  st = target.status;
  if (WIFSIGNALED(st)) fail("the process died from signal %d", WTERMSIG(st));
  else if (WEXITSTATUS(st)) fail("the process ended with %d", WEXITSTATUS(st));
  printf("spilled %llu MB in %d passes, %d put off; %llu blocks, %llu callocs, %llu threads, %llu region steps, %llu moves (%llu refused), "
         "%llu forks, %llu programs\n",
         (unsigned long long)bytes >> 20, passes, busy, (unsigned long long)sh->allocations, (unsigned long long)sh->callocs,
         (unsigned long long)sh->threads, (unsigned long long)sh->regions, (unsigned long long)sh->remaps,
         (unsigned long long)sh->remap_refused, (unsigned long long)sh->forks, (unsigned long long)sh->execs);
  printf("%llu lookups, %llu MB discarded, every %llu\n", (unsigned long long)sh->lookups, (unsigned long long)sh->discarded >> 20,
         (unsigned long long)sh->every);
  printf("errors %d\n", sh->errors);
  for (size_t i = 0; i < sizeof sh->kinds / sizeof *sh->kinds && sh->kinds[i].format; i++)
    printf("  %d times: %s\n", sh->kinds[i].count, sh->kinds[i].text);
  return sh->errors != 0;
}

// ---- the workload ----

static uint32_t next(uint32_t *seed) {
  *seed ^= *seed << 13, *seed ^= *seed >> 17, *seed ^= *seed << 5;
  return *seed;
}

struct block {
  uint8_t *at;
  size_t size;
  uint8_t tag;
};

static struct block shelf[4096];
static pthread_mutex_t shelf_lock[4096];

static int all_are(const uint8_t *at, size_t size, uint8_t value) {
  for (size_t i = 0; i < size; i++)
    if (at[i] != value) return 0;
  return 1;
}

static void use_block(struct block *b, uint32_t *seed) {
  if (b->at) {
    if (!all_are(b->at, b->size, b->tag)) fail("a malloc block of %zu bytes changed", b->size);
    if (next(seed) % 6 == 0) {
      size_t size = 1 + next(seed) % (b->size * 2);
      uint8_t *at = realloc(b->at, size);
      if (!all_are(at, size < b->size ? size : b->size, b->tag)) fail("realloc lost data");
      b->at = at, b->size = size;
      memset(at, b->tag, size);
      return;
    }
    free(b->at);
    b->at = NULL;
  }
  uint32_t kind = next(seed) % 100;
  size_t size = 1 + (kind < 70 ? next(seed) % 2048 : kind < 95 ? next(seed) % 100000 : next(seed) % 2000000);
  __atomic_fetch_add(&sh->allocations, 1, __ATOMIC_RELAXED);
  if (next(seed) % 2) {
    b->at = calloc(1, size);
    __atomic_fetch_add(&sh->callocs, 1, __ATOMIC_RELAXED);
    if (!all_are(b->at, size, 0)) fail("calloc(%zu) gave memory that is not zero", size);
  } else if (next(seed) % 8 == 0) {
    b->at = memalign(4096, size);
  } else {
    b->at = malloc(size);
  }
  b->size = size;
  b->tag = (uint8_t)(1 + next(seed) % 255);
  memset(b->at, b->tag, size);
}

// Grows an arena and gives its end back, and lets realloc() grow a block that has a mapping of its own.
static void wave(uint32_t *seed) {
  struct block mine[64] = {{0}};
  int n = 0;
  size_t had = (1 << 20) + next(seed) % 100000, wants = had * 2;
  uint8_t *big = malloc(had);
  memset(big, 0x3c, had);
  for (; n < 64; n++) {
    size_t size = 20000 + next(seed) % 200000;
    mine[n] = (struct block){calloc(1, size), size, (uint8_t)(1 + next(seed) % 255)};
    __atomic_fetch_add(&sh->callocs, 1, __ATOMIC_RELAXED);
    if (!all_are(mine[n].at, size, 0)) fail("calloc(%zu) gave memory that is not zero", size);
    memset(mine[n].at, mine[n].tag, size);
  }
  usleep(next(seed) % 30000);
  big = realloc(big, wants);
  if (!all_are(big, had, 0x3c)) fail("realloc lost data of a large block");
  memset(big + had, 0x3d, wants - had);
  free(big);
  while (n--) {
    if (!all_are(mine[n].at, mine[n].size, mine[n].tag)) fail("a malloc block changed before free");
    free(mine[n].at);
  }
}

static void *malloc_thread(void *arg) {
  uint32_t seed = (uint32_t)(uintptr_t)arg * 2654435761u | 1;
  while (!__atomic_load_n(&sh->stop, __ATOMIC_RELAXED)) {
    // The first threads only make waves, so that no other block keeps the end of their arena in use.
    if ((uintptr_t)arg <= 4) {
      wave(&seed);
      continue;
    }
    uint32_t slot = next(&seed) % 4096;
    pthread_mutex_lock(&shelf_lock[slot]);
    use_block(&shelf[slot], &seed);
    pthread_mutex_unlock(&shelf_lock[slot]);
    if (next(&seed) % 2000 == 0) malloc_trim(next(&seed) % 2 ? 0 : 1 << 16);
  }
  return NULL;
}

static int discard(void *at, size_t len, int advice, uint32_t way) {
  return way % 2 ? (int)syscall(SYS_madvise, at, len, advice) : madvise(at, len, advice);
}

#define PAGES 96
enum { ZERO = 0, MAYBE = 256 };  // MAYBE + n: n or zero

static void check_page(const uint8_t *at, int want, const char *after) {
  int value = at[0];
  if (!all_are(at, PG, (uint8_t)value) || !(value == (want & 255) || ((want & MAYBE) && value == 0)))
    fail("a page holds %d instead of %d after %s", value, want & 255, after);
}

static void *region_thread(void *arg) {
  uint32_t seed = (uint32_t)(uintptr_t)arg * 40503u | 1;
  int want[PAGES] = {0}, prot[PAGES];
  uint8_t *at = mmap(NULL, PAGES * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  for (int i = 0; i < PAGES; i++) prot[i] = PROT_READ | PROT_WRITE;
  const char *last = "the start";
  while (!__atomic_load_n(&sh->stop, __ATOMIC_RELAXED)) {
    int lo = (int)(next(&seed) % PAGES), n = 1 + (int)(next(&seed) % 24);
    if (lo + n > PAGES) n = PAGES - lo;
    __atomic_fetch_add(&sh->regions, 1, __ATOMIC_RELAXED);
    uint32_t op = next(&seed) % 11;
    if (op < 5) {
      for (int i = lo; i < lo + n; i++) {
        if (!(prot[i] & PROT_READ)) continue;
        check_page(at + i * PG, want[i], last);
        want[i] = at[i * PG];
        if (!(prot[i] & PROT_WRITE)) continue;
        want[i] = 1 + (int)(next(&seed) % 255);
        memset(at + i * PG, want[i], PG);
      }
    } else if (op < 8) {
      int advice = op == 7 ? MADV_FREE : MADV_DONTNEED;
      errno = 0;
      int ret = discard(at + lo * PG, n * PG - next(&seed) % PG, advice, next(&seed));
      if (ret || errno) fail("madvise gave %d, errno %d", ret, errno);
      for (int i = lo; i < lo + n; i++)
        want[i] = advice == MADV_FREE && want[i] ? MAYBE | want[i] : ZERO;
      last = advice == MADV_FREE ? "MADV_FREE" : "MADV_DONTNEED";
    } else if (op < 10) {
      int p = (int[]){PROT_NONE, PROT_READ, PROT_READ | PROT_WRITE, PROT_READ | PROT_WRITE}[next(&seed) % 4];
      if (mprotect(at + lo * PG, n * PG, p)) continue;
      for (int i = lo; i < lo + n; i++) prot[i] = p;
    } else {
      mmap(at + lo * PG, n * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
      for (int i = lo; i < lo + n; i++) want[i] = ZERO, prot[i] = PROT_READ | PROT_WRITE;
    }
  }
  return NULL;
}

static void *move_thread(void *arg) {
  uint32_t seed = (uint32_t)(uintptr_t)arg * 69069u | 1;
  while (!__atomic_load_n(&sh->stop, __ATOMIC_RELAXED)) {
    size_t had = 4 + next(&seed) % 40, wants = 1 + next(&seed) % 80, kept = had < wants ? had : wants;
    uint8_t *at = mmap(NULL, had * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    memset(at, 0x5a, had * PG);
    usleep(next(&seed) % 40000);
    uint8_t *to = next(&seed) % 2 ? mremap(at, had * PG, wants * PG, MREMAP_MAYMOVE)
                                  : (uint8_t *)syscall(SYS_mremap, at, had * PG, wants * PG, MREMAP_MAYMOVE, 0);
    __atomic_fetch_add(&sh->remaps, 1, __ATOMIC_RELAXED);
    if (to == MAP_FAILED) {
      if (errno != EFAULT) fail("mremap failed with %d", errno);
      __atomic_fetch_add(&sh->remap_refused, 1, __ATOMIC_RELAXED);
      munmap(at, had * PG);
      continue;
    }
    if (!all_are(to, kept * PG, 0x5a)) fail("mremap lost data");
    if (wants > had && !all_are(to + had * PG, (wants - had) * PG, 0)) fail("mremap grew into memory that is not zero");
    memset(to, 0x6b, wants * PG);
    usleep(next(&seed) % 20000);
    discard(to, wants * PG, MADV_DONTNEED, next(&seed));
    if (!all_are(to, wants * PG, 0)) fail("moved memory is not zero after MADV_DONTNEED");
    munmap(to, wants * PG);
  }
  return NULL;
}

static void *short_thread(void *arg) {
  uint8_t stack[65536];
  memset(stack, (int)(uintptr_t)arg, sizeof stack);
  uint8_t *p = calloc(1, 50000);
  if (!all_are(p, 50000, 0)) fail("calloc in a new thread gave memory that is not zero");
  memset(p, 1, 50000);
  usleep(1000);
  if (!all_are(stack, sizeof stack, (uint8_t)(uintptr_t)arg)) fail("a stack changed");
  free(p);
  return NULL;
}

static void *thread_thread(void *arg) {
  (void)arg;
  for (uintptr_t round = 1; !__atomic_load_n(&sh->stop, __ATOMIC_RELAXED); round++) {
    pthread_t t[8];
    for (int i = 0; i < 8; i++) pthread_create(&t[i], NULL, short_thread, (void *)(round * 8 + (uintptr_t)i));
    for (int i = 0; i < 8; i++) pthread_join(t[i], NULL);
    __atomic_fetch_add(&sh->threads, 8, __ATOMIC_RELAXED);
  }
  return NULL;
}

static int small_workload(uint32_t seed) {
  static struct block mine[256];
  int before = sh ? sh->errors : 0;
  for (int i = 0; i < 4000; i++) use_block(&mine[next(&seed) % 256], &seed);
  malloc_trim(0);
  uint8_t *p = mmap(NULL, 16 * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  memset(p, 7, 16 * PG);
  if (madvise(p, 16 * PG, MADV_DONTNEED) || !all_are(p, 16 * PG, 0)) fail("MADV_DONTNEED in a child");
  pthread_t t;
  if (!pthread_create(&t, NULL, short_thread, NULL)) pthread_join(t, NULL);
  return sh->errors != before;
}

static void *child_thread(void *arg) {
  uint8_t *kept = mmap(NULL, 64 * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  uint32_t seed = (uint32_t)(uintptr_t)arg | 1;
  memset(kept, 0x77, 64 * PG);
  for (int round = 0; !__atomic_load_n(&sh->stop, __ATOMIC_RELAXED); round++) {
    usleep(30000);
    int st;
    pid_t pid = fork();
    if (pid == 0) {
      if (!all_are(kept, 64 * PG, 0x77)) fail("a fork sees other data");
      madvise(kept, 32 * PG, MADV_DONTNEED);
      if (!all_are(kept, 32 * PG, 0) || !all_are(kept + 32 * PG, 32 * PG, 0x77)) fail("MADV_DONTNEED in a fork");
      _exit(small_workload(next(&seed)));
    }
    if (waitpid(pid, &st, 0) != pid || st) fail("a fork ended with %x", st);
    if (!all_are(kept, 64 * PG, 0x77)) fail("a fork's MADV_DONTNEED reached its parent");
    __atomic_fetch_add(&sh->forks, 1, __ATOMIC_RELAXED);
    static char *empty[] = {NULL};
    char *argv[] = {round % 2 ? "steamwebhelper" : "other", "child", NULL};
    if (posix_spawn(&pid, self_path, NULL, NULL, argv, round % 3 ? environ : empty) || waitpid(pid, &st, 0) != pid || st)
      fail("a program ended with %x", st);
    __atomic_fetch_add(&sh->execs, 1, __ATOMIC_RELAXED);
  }
  return NULL;
}

static void crashed(int sig, siginfo_t *info, void *context) {
  ucontext_t *c = context;
#if defined(__aarch64__)
  uintptr_t where[] = {c->uc_mcontext.pc, c->uc_mcontext.regs[30], c->uc_mcontext.sp, (uintptr_t)__builtin_thread_pointer(), (uintptr_t)info->si_addr};
#else
  uintptr_t where[] = {(uintptr_t)c->uc_mcontext.gregs[REG_RIP], 0, (uintptr_t)c->uc_mcontext.gregs[REG_RSP], (uintptr_t)__builtin_thread_pointer(), (uintptr_t)info->si_addr};
#endif
  static char maps[1 << 20];
  size_t n = 0;
  ssize_t got;
  int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
  while (fd >= 0 && n < sizeof maps - 1 && (got = read(fd, maps + n, sizeof maps - 1 - n)) > 0) n += (size_t)got;
  dprintf(2, "signal %d code %d at %lx, pc %lx, called from %lx, stack %lx, thread %lx\n", sig, info->si_code, where[4], where[0], where[1], where[2], where[3]);
  for (char *line = maps, *end; (end = strchr(line, '\n')); line = end + 1) {
    unsigned long from, to;
    if (sscanf(line, "%lx-%lx", &from, &to) != 2) continue;
    for (int i = 0; i < 5; i++)
      if (where[i] >= from && where[i] < to) {
        dprintf(2, "%.*s\n", (int)(end - line), line);
        break;
      }
  }
  signal(sig, SIG_DFL);
  raise(sig);
}

static int workload(int only_malloc) {
  struct sigaction crash = {.sa_sigaction = crashed, .sa_flags = SA_SIGINFO};
  sigaction(SIGSEGV, &crash, NULL);
  sigaction(SIGBUS, &crash, NULL);
  sigaction(SIGTRAP, &crash, NULL);
  sigaction(SIGILL, &crash, NULL);
  pthread_t t[64];
  int n = 0;
  mallopt(M_ARENA_MAX, 16);
  mallopt(M_MMAP_THRESHOLD, 1 << 20);
  mallopt(M_TRIM_THRESHOLD, 1 << 16);
  for (int i = 0; i < 4096; i++) pthread_mutex_init(&shelf_lock[i], NULL);
  for (uintptr_t i = 1; i <= 12; i++) pthread_create(&t[n++], NULL, malloc_thread, (void *)i);
  if (!only_malloc) {
    for (uintptr_t i = 1; i <= 4; i++) pthread_create(&t[n++], NULL, region_thread, (void *)i);
    for (uintptr_t i = 1; i <= 2; i++) pthread_create(&t[n++], NULL, move_thread, (void *)i);
    pthread_create(&t[n++], NULL, thread_thread, NULL);
    pthread_create(&t[n++], NULL, child_thread, (void *)99);
  }
  __atomic_store_n(&sh->ready, 1, __ATOMIC_RELEASE);
  while (n) pthread_join(t[--n], NULL);
  for (int i = 0; i < 4096; i++)
    if (shelf[i].at && !all_are(shelf[i].at, shelf[i].size, shelf[i].tag)) fail("a malloc block changed by the end");
  if (state->busy) fail("%u threads still counted as busy", state->busy);
  sh->lookups = state->lookups, sh->discarded = state->discarded, sh->every = state->every;
  return 0;
}

// ---- one discard at a time ----

static int self_spill(uint8_t *at, size_t pages, int prot, int unsafe) {
  if (!target.mem) target.mem = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
  if (!unsafe && state->status == DD_SPILL_IDLE) arm_target();
  runs[0] = (struct dd_spill_run){(uint64_t)(uintptr_t)at, (uint64_t)(uintptr_t)at + pages * PG, 0};
  spill_runs(1, &prot, unsafe);
  return 0;
}

static void look(uint8_t *at, size_t pages, char *perms, uint8_t *bytes) {
  char line[1024];
  FILE *f = fopen("/proc/self/maps", "r");
  memset(perms, '-', pages);
  while (fgets(line, sizeof line, f)) {
    unsigned long a, b;
    char p[8];
    if (sscanf(line, "%lx-%lx %7s", &a, &b, p) != 3) continue;
    for (size_t i = 0; i < pages; i++) {
      unsigned long page = (unsigned long)at + i * PG;
      if (page >= a && page < b) perms[i] = (char)('0' + (p[0] == 'r') + 2 * (p[1] == 'w'));
    }
  }
  fclose(f);
  for (size_t i = 0; i < pages; i++)
    if (perms[i] == '-' || pread(target.mem, bytes + i * PG, PG, (off_t)(uintptr_t)(at + i * PG)) != (ssize_t)PG) memset(bytes + i * PG, 0xee, PG);
}

#define SIZE 16
typedef long (*step)(uint8_t *at);

static long s_all(uint8_t *at) { return madvise(at, SIZE * PG, MADV_DONTNEED); }
static long s_middle(uint8_t *at) { return madvise(at + 5 * PG, 3 * PG, MADV_DONTNEED); }
static long s_length(uint8_t *at) { return madvise(at + 2 * PG, PG + 1, MADV_DONTNEED); }
static long s_start(uint8_t *at) { return madvise(at + 1, PG, MADV_DONTNEED); }
static long s_none(uint8_t *at) { return madvise(at, 0, MADV_DONTNEED); }
static long s_huge(uint8_t *at) { return madvise(at, -PG + 1, MADV_DONTNEED) + 10 * madvise(at, (size_t)-1, MADV_DONTNEED); }
static long s_syscall(uint8_t *at) { return syscall(SYS_madvise, at + PG, 4 * PG, MADV_DONTNEED); }
static long s_locked(uint8_t *at) { return madvise(at, 4 * PG, 24); }
static long s_unknown(uint8_t *at) { return madvise(at, 4 * PG, 9999); }
static long s_needed(uint8_t *at) { return madvise(at, 4 * PG, MADV_NORMAL); }
static long s_hole(uint8_t *at) {
  munmap(at + 6 * PG, 2 * PG);
  return madvise(at + 4 * PG, 8 * PG, MADV_DONTNEED);
}
static long s_only_hole(uint8_t *at) {
  munmap(at + 6 * PG, 2 * PG);
  return madvise(at + 6 * PG, 2 * PG, MADV_DONTNEED);
}
static long s_protections(uint8_t *at) {
  mprotect(at, 4 * PG, PROT_NONE);
  mprotect(at + 4 * PG, 4 * PG, PROT_READ);
  return madvise(at + 2 * PG, 8 * PG, MADV_DONTNEED);
}
static long s_recommit(uint8_t *at) {
  mprotect(at, SIZE * PG, PROT_NONE);
  long ret = madvise(at, SIZE * PG, MADV_DONTNEED);
  mprotect(at, SIZE * PG, PROT_READ | PROT_WRITE);
  at[3 * PG] = 9;
  return ret;
}
static long s_written(uint8_t *at) {
  memset(at, 0x44, 8 * PG);
  return madvise(at + 4 * PG, 8 * PG, MADV_DONTNEED);
}
static long s_twice(uint8_t *at) {
  madvise(at, 8 * PG, MADV_DONTNEED);
  memset(at, 0x44, 8 * PG);
  return madvise(at, 4 * PG, MADV_DONTNEED);
}
static long s_guard(uint8_t *at) {
  long ret = madvise(at, 4 * PG, 102);
  return ret ? ret : madvise(at, 4 * PG, 103);
}
static long s_shrink(uint8_t *at) { return mremap(at, SIZE * PG, 4 * PG, 0) == at ? 0 : -1; }
static long s_kept(uint8_t *at) {
  uint8_t *to = mremap(at, SIZE * PG, SIZE * PG, MREMAP_MAYMOVE | 4, NULL);  // MREMAP_DONTUNMAP
  if (to == MAP_FAILED) return -1;
  return to != at && all_are(to + 2 * PG, PG, 0x82) ? 0 : 1;
}
static long s_reused(uint8_t *at) {
  munmap(at, 4 * PG);
  FILE *f = tmpfile();
  for (size_t i = 0; i < 4 * PG; i++) fputc(0x33, f);
  fflush(f);
  mmap(at, 4 * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_FIXED, fileno(f), 0);
  fclose(f);
  memset(at, 0x55, 4 * PG);
  return madvise(at, 4 * PG, MADV_DONTNEED);
}

static int is_locked(uint8_t *at, size_t pages) {
  int n = 0;
  for (size_t i = 0; i < pages; i++) n += msync(at + i * PG, PG, MS_INVALIDATE) && errno == EBUSY;
  errno = 0;
  return n;
}

// Locks pages 4..8 and gives the result, errno and the number of pages locked after the discard.
static long with_lock(uint8_t *at, size_t from, size_t pages, int advice) {
  if (mlock(at + 4 * PG, 4 * PG) || is_locked(at, SIZE) != 4) fail("mlock: %d", errno);
  errno = 0;
  long ret = madvise(at + from * PG, pages * PG, advice), code = errno;
  ret = ret * 10000 - code * 100 - is_locked(at, SIZE);
  munlock(at + 4 * PG, 4 * PG);
  return ret;
}
static long s_lock(uint8_t *at) { return with_lock(at, 4, 4, MADV_DONTNEED); }
static long s_lock_inside(uint8_t *at) { return with_lock(at, 1, 12, MADV_DONTNEED); }
static long s_lock_beside(uint8_t *at) { return with_lock(at, 8, 4, MADV_DONTNEED); }
static long s_lock_guard(uint8_t *at) { return with_lock(at, 1, 12, 102); }
static long s_lock_kept(uint8_t *at) { return with_lock(at, 2, 4, 24); }
static long s_lock_first(uint8_t *at) {
  mmap(at + 4 * PG, 4 * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  return with_lock(at, 4, 8, MADV_DONTNEED);
}
static long s_lock_grown(uint8_t *at) {
  mlock(at, 4 * PG);
  uint8_t *to = mremap(at, 4 * PG, 8 * PG, MREMAP_MAYMOVE);
  if (to == MAP_FAILED) return -1;
  long ret = all_are(to + 3 * PG, PG, 0x83) && all_are(to + 4 * PG, 4 * PG, 0) ? is_locked(to, 8) : -2;
  munmap(to, 8 * PG);
  return ret;
}

static uint8_t *pattern(void) {
  uint8_t *at = mmap(NULL, (SIZE + 2) * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  at += PG;
  mprotect(at, SIZE * PG, PROT_READ | PROT_WRITE);
  for (int i = 0; i < SIZE; i++) memset(at + i * PG, 0x80 + i, PG);
  return at;
}

static int report(const char *name, int ok) {
  printf("%s %s\n", ok ? "ok" : "WRONG", name);
  return !ok;
}

static int same(const char *name, step run, int unsafe) {
  static uint8_t bytes[2][SIZE * PG];
  char perms[2][SIZE + 1] = {{0}};
  long ret[2];
  int err[2];
  for (int spilled = 0; spilled < 2; spilled++) {
    uint8_t *at = pattern();
    if (spilled) self_spill(at, SIZE, PROT_READ | PROT_WRITE, unsafe);
    errno = 0;
    ret[spilled] = run(at);
    err[spilled] = errno;
    look(at, SIZE, perms[spilled], bytes[spilled]);
  }
  int ok = ret[0] == ret[1] && err[0] == err[1] && !strcmp(perms[0], perms[1]) && !memcmp(bytes[0], bytes[1], sizeof bytes[0]);
  if (!ok)
    printf("  anonymous: %ld errno %d %s, spilled: %ld errno %d %s, contents %s\n", ret[0], err[0], perms[0], ret[1], err[1], perms[1],
           memcmp(bytes[0], bytes[1], sizeof bytes[0]) ? "differ" : "agree");
  return report(name, ok);
}

static int basic(int unsafe) {
  static const struct {
    const char *name;
    step run;
  } steps[] = {{"whole range", s_all}, {"middle", s_middle}, {"unaligned length", s_length}, {"unaligned start", s_start},
               {"empty", s_none}, {"overflow", s_huge}, {"through syscall", s_syscall}, {"DONTNEED_LOCKED", s_locked},
               {"unknown advice", s_unknown}, {"other advice", s_needed}, {"over a hole", s_hole}, {"only a hole", s_only_hole},
               {"mixed protections", s_protections}, {"PROT_NONE and back", s_recommit}, {"written since", s_written},
               {"twice", s_twice}, {"guard pages", s_guard}, {"shrink", s_shrink}, {"moved and kept", s_kept}, {"another file at the address", s_reused},
               {"locked", s_lock}, {"locked inside", s_lock_inside}, {"locked beside", s_lock_beside}, {"guard pages and a lock", s_lock_guard},
               {"DONTNEED_LOCKED keeps the lock", s_lock_kept}, {"locked memory before it", s_lock_first}, {"locked and grown", s_lock_grown}};
  int wrong = 0;
  target.mem = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
  for (size_t i = 0; i < sizeof steps / sizeof *steps; i++) wrong += same(steps[i].name, steps[i].run, unsafe);

  uint8_t *at = pattern();
  self_spill(at, SIZE, PROT_READ | PROT_WRITE, unsafe);
  int ret = madvise(at, SIZE * PG, MADV_FREE);
  wrong += report("MADV_FREE", ret == 0 && all_are(at, SIZE * PG, 0));

  // As for a thread that called syscall() right before the tool armed the process.
  at = pattern();
  self_spill(at, SIZE, PROT_READ | PROT_WRITE, unsafe);
  int32_t status = state->status;
  state->status = DD_SPILL_IDLE;
  ret = (int)syscall(SYS_madvise, at, SIZE * PG, MADV_DONTNEED);
  state->status = status;
  wrong += report("syscall before arming", ret == 0 && all_are(at, SIZE * PG, 0));

  at = pattern();
  self_spill(at, SIZE, PROT_READ | PROT_WRITE, unsafe);
  int st;
  pid_t pid = fork();
  if (!pid) _exit(madvise(at, 4 * PG, MADV_DONTNEED) || !all_are(at, 4 * PG, 0) || !all_are(at + 4 * PG, PG, 0x84));
  waitpid(pid, &st, 0);
  wrong += report("fork", st == 0 && all_are(at, PG, 0x80) && all_are(at + 3 * PG, PG, 0x83));

  // Without the table, reading a grown block would go past the end of the file and end the process.
  if (unsafe) return 1;
  uint8_t *many[DD_SPILL_MOVES + 8];
  int bad = 0;
  for (int i = 0; i < DD_SPILL_MOVES + 8; i++) self_spill(many[i] = pattern(), SIZE, PROT_READ | PROT_WRITE, 0);
  for (int i = 0; i < DD_SPILL_MOVES + 8; i++) {
    at = many[i];
    uint8_t *to = mremap(at, SIZE * PG, 40 * PG, MREMAP_MAYMOVE);
    bad |= to == MAP_FAILED || to == at || !all_are(to + 15 * PG, PG, 0x8f) || !all_are(to + SIZE * PG, 24 * PG, 0);
    bad |= madvise(to, 40 * PG, MADV_DONTNEED) || !all_are(to, 40 * PG, 0);
  }
  wrong += report("moved and grown", !bad && state->every);
  wrong += report("nothing left busy", !state->busy);

  // As for a fork() while another thread is inside a discard.
  state->busy = 1;
  pid = fork();
  if (!pid) _exit(state->busy != 0);
  int ended = pid > 0;
  if (ended) {
    pid_t got;
    do got = waitpid(pid, &st, 0);
    while (got < 0 && errno == EINTR);
    ended = got == pid;
  }
  state->busy = 0;
  wrong += report("a fork starts with nothing busy", ended && st == 0);
  return wrong != 0;
}

static int limit(void) {
  uint8_t *plain = pattern(), *closed = pattern();
  self_spill(plain, SIZE, PROT_READ | PROT_WRITE, 0);
  self_spill(closed, SIZE, PROT_READ | PROT_WRITE, 0);
  mprotect(closed, SIZE * PG, PROT_NONE);
  size_t pages = 0;
  uint8_t *room = mmap(NULL, 1UL << 32, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  while (pages < 1UL << 20 && !mprotect(room + pages * PG, PG, PROT_READ)) pages += 2;
  int ok = pages < 1UL << 20 && !madvise(plain + 4 * PG, 2 * PG, MADV_DONTNEED) && !madvise(closed + 4 * PG, 2 * PG, MADV_FREE);
  uint64_t zeroed = state->zeroed;
  munmap(room, 1UL << 32);
  mprotect(closed, SIZE * PG, PROT_READ | PROT_WRITE);
  ok &= all_are(plain + 4 * PG, 2 * PG, 0) && all_are(closed + 4 * PG, 2 * PG, 0);
  ok &= all_are(plain + 3 * PG, PG, 0x83) && all_are(plain + 6 * PG, PG, 0x86);
  ok &= all_are(closed + 3 * PG, PG, 0x83) && all_are(closed + 6 * PG, PG, 0x86);
  printf("%zu mappings, %llu bytes overwritten\n", pages, (unsigned long long)zeroed);
  return report("no room for another mapping", ok && zeroed == 4 * PG);
}

// Takes all free memory near libc, but for 60 KB up to a multiple of 64 KB when leave is set.
static uint64_t crowd(int leave) {
  char line[1024];
  uint64_t libc = state->entry[0], low = (libc - (124UL << 20)) & ~(PG - 1), high = low + (248UL << 20), last = low, left = 0;
  size_t n = 0;
  FILE *f = fopen("/proc/self/maps", "r");
  while (fgets(line, sizeof line, f)) {
    unsigned long a, b;
    if (sscanf(line, "%lx-%lx", &a, &b) != 2 || b <= low || a >= high) continue;
    if (a > last) runs[n++] = (struct dd_spill_run){last, a, 0};
    last = b;
  }
  fclose(f);
  if (last < high) runs[n++] = (struct dd_spill_run){last, high, 0};
  for (size_t i = 0; i < n; i++) {
    uint64_t end = runs[i].end & ~0xffffUL, middle = (runs[i].start + runs[i].end) / 2 & ~0xffffUL;
    if (runs[i].end - runs[i].start > 1 << 20) end = middle;
    uint64_t start = end - 15 * PG;
    int here = leave && !left && end > runs[i].start + 16 * PG;
    if (here) left = start;
    for (int part = 0; part < 1 + here; part++) {
      uint64_t from = part ? end : runs[i].start, to = here && !part ? start : runs[i].end;
      if (from < to) mmap((void *)from, to - from, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0);
    }
  }
  return left;
}

static int crowded(void) {
  int st;
  pid_t pid = fork();
  if (!pid) {
    crowd(0);
    _exit(arm() != DD_SPILL_NO_ROOM);
  }
  waitpid(pid, &st, 0);
  int wrong = report("no room near libc", st == 0);
  uint64_t gap = crowd(1);
  uint8_t *at = pattern();
  self_spill(at, SIZE, PROT_READ | PROT_WRITE, 0);
  char line[1024];
  int inside = 0;
  FILE *f = fopen("/proc/self/maps", "r");
  while (fgets(line, sizeof line, f)) {
    unsigned long a, b;
    char perms[8];
    if (sscanf(line, "%lx-%lx %7s", &a, &b, perms) == 3) inside |= a >= gap && b <= gap + 15 * PG && b == a + PG && perms[2] == 'x';
  }
  fclose(f);
  wrong += report("a gap of 60 KB near libc", gap && inside && !madvise(at, SIZE * PG, MADV_DONTNEED) && all_are(at, SIZE * PG, 0));
  return wrong != 0;
}

static double each(uint8_t *at, size_t step, int n) {
  double start = now_us();
  for (int i = 0; i < n; i++) madvise(at + (size_t)i * step, PG, MADV_DONTNEED);
  return (now_us() - start) / n;
}

static int bench(void) {
  uint8_t *other = mmap(NULL, 64 * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  double idle = each(other, 0, 200000);
  size_t pages = 4096;
  uint8_t *at = mmap(NULL, pages * PG, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  memset(at, 1, pages * PG);
  self_spill(at, pages, PROT_READ | PROT_WRITE, 0);
  double miss = each(other, 0, 200000), hit = each(at, 2 * PG, 500);
  uint8_t *room = mmap(NULL, 40000 * PG, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  for (int i = 0; i < 40000; i += 2) mprotect(room + (size_t)i * PG, PG, PROT_READ);
  double many = each(at + 2000 * PG, 2 * PG, 500);
  printf("madvise before %.3f us, armed and not spilled %.3f us, spilled %.1f us, spilled with 40000 more mappings %.1f us\n", idle, miss, hit, many);
  return 0;
}

int main(int argc, char **argv) {
  const char *mode = argc > 1 ? argv[1] : "";
  int unsafe = 0, only_malloc = 0;
  for (int i = 2; i < argc; i++) unsafe |= !strcmp(argv[i], "unsafe"), only_malloc |= !strcmp(argv[i], "malloc");
  setvbuf(stdout, NULL, _IONBF, 0);
  sh = mmap(NULL, sizeof *sh, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  ssize_t n = readlink("/proc/self/exe", self_path, sizeof self_path - 1);
  self_path[n > 0 ? n : 0] = 0;
  if (!strcmp(mode, "child")) return small_workload((uint32_t)getpid());
  state = dlsym(RTLD_DEFAULT, "dd_spill");
  arm = (int (*)(void))dlsym(RTLD_DEFAULT, "dd_spill_arm");
  if (!state || !arm || state->magic != DD_SPILL_MAGIC || state->status != DD_SPILL_IDLE) {
    printf("not ready: %d\n", state ? state->status : -99);
    return 2;
  }
  if (!strcmp(mode, "basic")) return basic(unsafe);
  if (!strcmp(mode, "limit")) return limit();
  if (!strcmp(mode, "crowded")) return crowded();
  if (!strcmp(mode, "bench")) return bench();
  if (strcmp(mode, "stress")) return 2;
  srand((unsigned)getpid());
  pid_t pid = fork();
  if (!pid) _exit(workload(only_malloc));
  return run_tool(pid, atof(argv[2]), unsafe);
}
