// ddspill <pid> <directory> [max MB]: moves memory of a process that sits in swap to a file without a name, and
//   maps the file in its place. The process stops for one small piece at a time.
// ddspill state <pid>: how much of the moved memory the process has given back.
// Exit status: 0 done, 1 failed, 2 usage, 3 not enough storage, 4 not a process this works on, 5 try again later.
#define _GNU_SOURCE
#include <dirent.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "memspill.h"

#ifndef PTRACE_GET_RSEQ_CONFIGURATION
#define PTRACE_GET_RSEQ_CONFIGURATION 0x420f
#endif

#if defined(__x86_64__)
#define MACHINE EM_X86_64  // for the tests
#else
#define MACHINE EM_AARCH64
#endif

// The session asks for an end here when the player goes back to Steam.
#ifndef STORE_END
#define STORE_END "/tmp/.dd-zram.store.end"
#endif

#define PAGE 4096ULL
#define PIECE (4ULL << 20)
#define LONGEST_STOP 10  // ms, after which a stop begins no other run
#define SHORTEST_RUN (4 * PAGE)
#define LONGEST_RUN (1ULL << 20)
#define KEEP_FREE (1ULL << 30)
#define SWAPPED(e) (((e) >> 62 & 1) && !((e) >> 58 & 1))  // bit 58: a guard page, which cannot be read

struct regs { uint64_t x[31], sp, pc, pstate; };
struct run { uint64_t addr, len; };
struct vma { uint64_t start, end; int prot, keep, ours; };

static pid_t target;
static int mem = -1, pagemap = -1;
static int tids[4096], sigs[4096], ntids, held[64][2], nheld, masked;
static uint64_t old_mask;
static double stopped_at;
static uint64_t svc_at;
static struct run *runs;
static size_t nruns, room;
static struct vma *vmas;
static size_t nvmas, vroom;
static char copy[PIECE], buf[1 << 18];
static uint64_t state_at, arm_at, table_at, table_len, old_table, old_table_len;
static struct dd_spill_table *table;

static double ms(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (double)t.tv_sec * 1e3 + (double)t.tv_nsec / 1e6;
}

static int regs_get(int tid, struct regs *r) {
  struct iovec v = {r, sizeof *r};
  return (int)ptrace(PTRACE_GETREGSET, tid, (void *)NT_PRSTATUS, &v);
}

static int regs_set(int tid, struct regs *r) {
  struct iovec v = {r, sizeof *r};
  return (int)ptrace(PTRACE_SETREGSET, tid, (void *)NT_PRSTATUS, &v);
}

// Whether the thread raised the signal it is stopped at by what it ran, and did not get it from a program. The kernel
// reports a step over a system call as sent by process 0.
static int own_fault(int tid) {
  siginfo_t info = {0};
  return !ptrace(PTRACE_GETSIGINFO, tid, 0, &info) && (info.si_code > 0 || (info.si_code == SI_USER && !info.si_pid));
}

// Lets signals wait while the first thread makes calls, so that they arrive later as they were sent. Those of a fault
// cannot wait: the kernel would take away the handler the process has for them.
static int mask(void) {
  static const int faults[] = {SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGTRAP};
  uint64_t all = ~0ULL;
  for (size_t i = 0; i < sizeof faults / sizeof *faults; i++) all &= ~(1ULL << (faults[i] - 1));
  if (masked) return 0;
  if (ptrace(PTRACE_GETSIGMASK, tids[0], sizeof old_mask, &old_mask) || ptrace(PTRACE_SETSIGMASK, tids[0], sizeof all, &all)) return -1;
  masked = 1;
  return 0;
}

// Keeps a signal that stopped the first thread during a call all the same.
static int hold(int tid, int sig) {
  if (own_fault(tid) || nheld == 64) return -1;
  held[nheld][0] = tid, held[nheld++][1] = sig;
  return 0;
}

// Waits for a thread to stop. A process that is killed keeps its first thread until the others held here are collected.
static int stopped(int tid, int *st) {
  for (;;) {
    pid_t got = waitpid(tid, st, WNOHANG | __WALL);
    if (got) return got == tid && WIFSTOPPED(*st);
    siginfo_t info = {0};
    if (!waitid(P_ALL, 0, &info, WEXITED | WNOHANG | WNOWAIT | __WALL) && info.si_pid && info.si_pid != tid &&
        info.si_code != CLD_TRAPPED && info.si_code != CLD_STOPPED)
      waitpid(info.si_pid, &(int){0}, WNOHANG | __WALL);
    sched_yield();
  }
}

static int stop(void) {
  char p[64];
  snprintf(p, sizeof p, "/proc/%d/task", target);
  ntids = 0;
  stopped_at = 0;
  for (int held_before = -1, bad = 0; held_before != ntids;) {
    held_before = ntids;
    DIR *d = opendir(p);
    if (!d) return -1;
    // Attaching lets a thread run on. Stopped together, they are held for the time of one, not of all in turn.
    for (struct dirent *e; !bad && (e = readdir(d));) {
      int t = atoi(e->d_name), have = t == 0;
      for (int i = 0; i < ntids && !have; i++) have = tids[i] == t;
      if (have) continue;
      if (ntids == (int)(sizeof tids / sizeof *tids) || ptrace(PTRACE_SEIZE, t, 0, 0)) bad = errno != ESRCH;
      else tids[ntids++] = t;
    }
    closedir(d);
    if (!stopped_at) stopped_at = ms();
    int kept = held_before;
    for (int i = held_before; i < ntids; i++) ptrace(PTRACE_INTERRUPT, tids[i], 0, 0);
    for (int i = held_before, st; i < ntids; i++) {
      if (!stopped(tids[i], &st)) continue;
      sigs[kept] = st >> 16 ? 0 : WSTOPSIG(st);
      tids[kept++] = tids[i];
    }
    ntids = kept;
    if (bad) return -1;
  }
  return ntids && tids[0] == target ? 0 : -1;
}

static void go(void) {
  if (masked) ptrace(PTRACE_SETSIGMASK, tids[0], sizeof old_mask, &old_mask);
  masked = 0;
  // A thread that was stopped at a signal goes on with it.
  for (int i = 0; i < ntids; i++) ptrace(PTRACE_DETACH, tids[i], 0, (long)sigs[i]);
  for (int i = 0; i < nheld; i++) syscall(SYS_tgkill, target, held[i][0], held[i][1]);
  ntids = nheld = 0;
}

static long call(long nr, uint64_t a, uint64_t b, uint64_t c, uint64_t d, uint64_t e, uint64_t f) {
  struct regs old, r;
  int tid = tids[0], st;
  long ret;
  if (mask() || regs_get(tid, &old)) return -EPERM;
  r = old;
  r.x[8] = (uint64_t)nr;
  r.x[0] = a, r.x[1] = b, r.x[2] = c, r.x[3] = d, r.x[4] = e, r.x[5] = f;
  r.pc = svc_at;
  r.pstate &= ~(3ULL << 10);
  if (regs_set(tid, &r)) return -EPERM;
  for (;;) {
    if (ptrace(PTRACE_SINGLESTEP, tid, 0, 0) || !stopped(tid, &st)) return -ESRCH;
    if (st >> 16) continue;  // the interrupt of stop(), if a signal had stopped the thread first
    if (WSTOPSIG(st) == SIGTRAP && own_fault(tid)) {
      ret = regs_get(tid, &r) ? -EPERM : (long)r.x[0];
      break;
    }
    if (hold(tid, WSTOPSIG(st))) { ret = -EINTR; break; }
  }
  return regs_set(tid, &old) ? -EPERM : ret;
}

static int wait_sigtrap_or(int tid, int also) {
  for (int st;;) {
    if (!stopped(tid, &st)) return -1;
    int sig = WSTOPSIG(st);
    if (sig == also) return 0;
    if (st >> 16 == 0 && hold(tid, sig)) return -1;
    if (ptrace(PTRACE_CONT, tid, 0, 0)) return -1;
  }
}

// Calls a function of the process on its main thread, the others stopped. It returns to address 0, where it faults.
static int call_function(uint64_t at, long *ret) {
  struct regs old, r;
  int tid = tids[0];
  if (mask() || regs_get(tid, &old)) return -1;
  r = old;
  r.x[30] = 0, r.sp = (old.sp - 512) & ~15ULL, r.pc = at;
  // No branch target check or condition flags left over from where it stopped.
  r.pstate &= ~(3ULL << 10);
  int ok = !regs_set(tid, &r) && !ptrace(PTRACE_CONT, tid, 0, 0) && !wait_sigtrap_or(tid, SIGSEGV) && !regs_get(tid, &r) && r.pc == 0;
  *ret = (long)(int)r.x[0];
  return regs_set(tid, &old) || !ok ? -1 : 0;
}

// The kernel writes to the rseq area of the thread that makes the calls each time it returns, so a copy would be old.
static uint64_t rseq_page(void) {
  struct { uint64_t at; uint32_t size, signature, flags, pad; } c = {0};
  return ptrace(PTRACE_GET_RSEQ_CONFIGURATION, tids[0], sizeof c, &c) > 0 ? c.at & ~(PAGE - 1) : 0;
}

static int peek(uint64_t at, void *to, size_t n) { return pread64(mem, to, n, (off64_t)at) == (ssize_t)n ? 0 : -1; }
static int poke(uint64_t at, const void *from, size_t n) { return pwrite64(mem, from, n, (off64_t)at) == (ssize_t)n ? 0 : -1; }

// Finds dd_spill and dd_spill_arm in the session library loaded at base.
static int find_symbols(uint64_t base) {
  Elf64_Ehdr eh;
  // The x86 client has the library too, whose code this cannot run in it.
  if (peek(base, &eh, sizeof eh) || memcmp(eh.e_ident, ELFMAG, SELFMAG) || eh.e_machine != MACHINE) return -1;
  uint64_t dynamic = 0, symtab = 0, strtab = 0;
  for (int i = 0; i < eh.e_phnum; i++) {
    Elf64_Phdr ph;
    if (peek(base + eh.e_phoff + (uint64_t)i * sizeof ph, &ph, sizeof ph)) return -1;
    if (ph.p_type == PT_DYNAMIC) dynamic = base + ph.p_vaddr;
  }
  Elf64_Dyn d;
  for (uint64_t at = dynamic; at && !peek(at, &d, sizeof d) && d.d_tag != DT_NULL; at += sizeof d) {
    // The loader has already turned these into addresses.
    if (d.d_tag == DT_SYMTAB) symtab = d.d_un.d_ptr;
    if (d.d_tag == DT_STRTAB) strtab = d.d_un.d_ptr;
  }
  if (symtab && symtab < base) symtab += base;
  if (strtab && strtab < base) strtab += base;
  Elf64_Sym sym;
  for (uint64_t at = symtab; symtab && at + sizeof sym <= strtab && !(state_at && arm_at); at += sizeof sym) {
    char name[16] = "";
    if (peek(at, &sym, sizeof sym)) return -1;
    if (!sym.st_value || pread64(mem, name, sizeof name, (off64_t)(strtab + sym.st_name)) <= 0) continue;
    if (!strcmp(name, "dd_spill")) state_at = base + sym.st_value;
    if (!strcmp(name, "dd_spill_arm")) arm_at = base + sym.st_value;
  }
  return state_at && arm_at ? 0 : -1;
}

static int find_state(void) {
  char p[64], line[1024];
  snprintf(p, sizeof p, "/proc/%d/maps", target);
  FILE *f = fopen(p, "r");
  uint64_t base = 0;
  while (f && !base && fgets(line, sizeof line, f)) {
    unsigned long a, off;
    if (strstr(line, "/libddsession.so") && sscanf(line, "%lx-%*x %*s %lx", &a, &off) == 2 && off == 0) base = a;
  }
  if (f) fclose(f);
  return base ? find_symbols(base) : -1;
}

// With every thread stopped: whether one may be in the middle of a discard that has not seen the table.
static int in_discard(const struct dd_spill_state *s) {
  if (s->busy) return 1;
  for (int t = 0; t < ntids; t++) {
    struct regs r;
    if (regs_get(tids[t], &r)) return 1;
    for (int i = 0; i < 2; i++)
      if (r.pc > s->entry[i] && r.pc < s->entry[i] + s->entry_len[i]) return 1;
  }
  return 0;
}

// 0: armed, 5: come back later, 4: never.
static int ready(struct dd_spill_state *s) {
  if (sigs[0]) return 5;  // it cannot make calls before it has had the signal
  if (peek(state_at, s, sizeof *s) || s->magic != DD_SPILL_MAGIC) return 4;
  if (s->status == DD_SPILL_IDLE) {
    long ret = 0;
    if (call_function(arm_at, &ret) || peek(state_at, s, sizeof *s)) { puts("cannot arm"); return 4; }
    if (s->status == DD_SPILL_WRITE) {
      int32_t armed = DD_SPILL_ARMED;
      if (s->code_len > sizeof s->code[0]) return 4;
      for (int i = 0; i < 2; i++)
        if (poke(s->site[i], s->code[i], s->code_len)) { puts("cannot change the code"); return 4; }
      if (poke(state_at + offsetof(struct dd_spill_state, status), &armed, sizeof armed)) return 4;
    } else if (s->status != DD_SPILL_ARMED) {
      printf("cannot arm: %ld\n", ret);
      return 4;
    }
    return 5;
  }
  if (s->status != DD_SPILL_ARMED) { printf("status %d\n", s->status); return 4; }
  return in_discard(s) ? 5 : 0;
}

static int by_start(const void *a, const void *b) {
  const struct dd_spill_run *x = a, *y = b;
  return x->start < y->start ? -1 : x->start > y->start;
}

// A table for the pages about to be moved and those a file from an earlier time is mapped at. The bits of the new ones
// are set as they move.
static int build_table(void) {
  struct dd_spill_run *all = calloc(nvmas + nruns + 1, sizeof *all);
  uint64_t n = 0, count = 0, pages = 0;
  for (size_t i = 0; i < nvmas; i++)
    if (vmas[i].ours) all[count++] = (struct dd_spill_run){vmas[i].start, vmas[i].end, 0};
  for (size_t i = 0; i < nruns; i++) all[count++] = (struct dd_spill_run){runs[i].addr, runs[i].addr + runs[i].len, 0};
  qsort(all, count, sizeof *all, by_start);
  for (uint64_t i = 0; i < count; i++) {
    if (n && all[i].start <= all[n - 1].end) { if (all[i].end > all[n - 1].end) all[n - 1].end = all[i].end; }
    else all[n++] = all[i];
  }
  for (uint64_t i = 0; i < n; i++) all[i].first = pages, pages += (all[i].end - all[i].start) / PAGE;
  table_len = 8 + n * sizeof *all + (pages + 63) / 64 * 8;
  table = calloc(1, table_len + 8);
  table->count = n;
  memcpy(table->runs, all, n * sizeof *all);
  uint64_t *bits = (uint64_t *)&table->runs[n];
  for (size_t i = 0, k = 0; i < nvmas; i++) {
    if (!vmas[i].ours) continue;
    while (all[k].end < vmas[i].end) k++;
    uint64_t bit = all[k].first + (vmas[i].start - all[k].start) / PAGE, end = bit + (vmas[i].end - vmas[i].start) / PAGE;
    for (; bit < end; bit++) bits[bit / 64] |= 1ULL << bit % 64;
  }
  free(all);
  return 0;
}

// Sets the run's bits in the process, where discards since the last stop may have cleared others.
static int mark(const struct run *r) {
  uint64_t lo = 0, hi = table->count;
  while (lo < hi) {
    uint64_t mid = (lo + hi) / 2;
    if (table->runs[mid].end <= r->addr) lo = mid + 1;
    else hi = mid;
  }
  uint64_t bit = table->runs[lo].first + (r->addr - table->runs[lo].start) / PAGE, end = bit + r->len / PAGE;
  uint64_t base = table_at + 8 + table->count * sizeof table->runs[0];
  for (uint64_t w = bit / 64; w <= (end - 1) / 64; w++) {
    uint64_t v;
    if (peek(base + w * 8, &v, 8)) return -1;
    for (int b = 0; b < 64; b++)
      if (w * 64 + (uint64_t)b >= bit && w * 64 + (uint64_t)b < end) v |= 1ULL << b;
    if (poke(base + w * 8, &v, 8)) return -1;
  }
  return 0;
}

// Data of a library that the loader has written to: each process has its own copy. Not the library this tool works with.
static int library(const char *name) {
  const char *so = strstr(name, ".so");
  return name[0] == '/' && so && (!so[3] || so[3] == '.') && !strstr(name, "/libddsession.so");
}

// Private memory without a file behind it, as mapped now, and all that is mapped to a file of this tool: a discard has to
// find that also when it could not be read at this moment.
static int read_maps(int flags) {
  char p[64], line[1024];
  snprintf(p, sizeof p, "/proc/%d/%s", target, flags ? "smaps" : "maps");
  FILE *f = fopen(p, "r");
  if (!f) return -1;
  nvmas = 0;
  int ours = 0;
  while (fgets(line, sizeof line, f)) {
    unsigned long a, b;
    char perm[8], name[512] = "";
    if (!strncmp(line, "VmFlags:", 8)) {
      // Memory with rules of its own: locked, left out of or wiped in a fork, watched by userfaultfd.
      if (ours && (strstr(line, " lo") || strstr(line, " dc") || strstr(line, " wf") || strstr(line, " um") || strstr(line, " uw")))
        vmas[nvmas - 1].keep = 1;
      continue;
    }
    if (sscanf(line, "%lx-%lx %7s %*s %*s %*s %511s", &a, &b, perm, name) < 3) continue;
    ours = 0;
    if (!strcmp(name, "[vdso]"))
      for (uint64_t q = a; q < b && !svc_at; q += 4) {
        uint32_t i;
        if (pread64(mem, &i, 4, (off64_t)q) == 4 && i == 0xd4000001) svc_at = q;
      }
    int moved = strstr(name, "/" DD_SPILL_NAME) != NULL, usable = perm[0] == 'r' && perm[2] != 'x' && perm[3] == 'p';
    if (!moved && (!usable || (name[0] && strcmp(name, "[heap]") && strncmp(name, "[anon:", 6) && !library(name)))) continue;
    ours = 1;
    if (nvmas == vroom) vmas = realloc(vmas, (vroom = vroom ? vroom * 2 : 4096) * sizeof *vmas);
    vmas[nvmas++] = (struct vma){a, b, usable ? PROT_READ | (perm[1] == 'w' ? PROT_WRITE : 0) : -1,
                                 !usable || (a <= old_table && old_table < b), moved};
  }
  fclose(f);
  return svc_at ? 0 : -1;
}

static void find_runs(void) {
  static uint64_t e[4096];
  for (size_t v = 0; v < nvmas; v++) {
    uint64_t start = 0, pg = vmas[v].start / PAGE, end = vmas[v].end / PAGE;
    if (vmas[v].keep) continue;
    while (pg < end) {
      size_t n = end - pg < 4096 ? (size_t)(end - pg) : 4096;
      ssize_t got = pread64(pagemap, e, n * 8, (off64_t)(pg * 8)) / 8;
      if (got <= 0) break;
      for (ssize_t i = 0; i <= got; i++) {
        int in = i < got && SWAPPED(e[i]) && (!start || (pg + (uint64_t)i) * PAGE - start < LONGEST_RUN);
        uint64_t at = (pg + (uint64_t)i) * PAGE;
        if (in && !start) start = at;
        if (!in && start) {
          if (at - start >= SHORTEST_RUN) {
            if (nruns == room) runs = realloc(runs, (room = room ? room * 2 : 4096) * sizeof *runs);
            runs[nruns++] = (struct run){start, at - start};
          }
          start = i < got && SWAPPED(e[i]) ? at : 0;
        }
      }
      pg += (uint64_t)got;
    }
  }
}

static int prot_of(const struct run *r) {
  size_t lo = 0, hi = nvmas;
  while (lo < hi) {
    size_t mid = (lo + hi) / 2;
    if (vmas[mid].end <= r->addr) lo = mid + 1;
    else hi = mid;
  }
  return lo < nvmas && vmas[lo].start <= r->addr && r->addr + r->len <= vmas[lo].end ? vmas[lo].prot : -1;
}

static int still_swapped(const struct run *r) {
  static uint64_t e[PIECE / PAGE];
  size_t n = r->len / PAGE;
  if (pread64(pagemap, e, n * 8, (off64_t)(r->addr / PAGE * 8)) != (ssize_t)(n * 8)) return 0;
  for (size_t i = 0; i < n; i++)
    if (!SWAPPED(e[i])) return 0;
  return 1;
}

// Whether the kernel may write to memory of the process while all its threads are stopped.
static int async_io(void) {
  char p[64], name[512];
  snprintf(p, sizeof p, "/proc/%d/fd", target);
  DIR *d = opendir(p);
  int found = 0;
  for (struct dirent *e; d && !found && (e = readdir(d));) {
    ssize_t n = readlinkat(dirfd(d), e->d_name, name, sizeof name - 1);
    if (n > 0) name[n] = 0, found = !strcmp(name, "anon_inode:[io_uring]");
  }
  if (d) closedir(d);
  snprintf(p, sizeof p, "/proc/%d/maps", target);
  FILE *f = fopen(p, "r");
  while (f && !found && fgets(name, sizeof name, f)) found = strstr(name, "/[aio]") != NULL;
  if (f) fclose(f);
  return found;
}

struct part { struct run r; uint64_t at; };

// Copies the next runs that are still in swap to the file while the process runs. Reading brings them back from swap.
static size_t take(struct part *parts, size_t *next, size_t *gone, int out, uint64_t off) {
  size_t n = 0;
  uint64_t have = 0;
  for (; *next < nruns && have + runs[*next].len <= PIECE; ++*next) {
    struct run r = runs[*next];
    if (!still_swapped(&r) || pread64(mem, copy + have, r.len, (off64_t)r.addr) != (ssize_t)r.len) { ++*gone; continue; }
    parts[n++] = (struct part){r, have};
    have += r.len;
  }
  if (!have) return 0;
  // On storage before anything depends on it, and out of the page cache, where it would push out files that are in use.
  if (pwrite64(out, copy, have, (off64_t)off) != (ssize_t)have ||
      sync_file_range(out, (off_t)off, (off_t)have, SYNC_FILE_RANGE_WAIT_BEFORE | SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER)) return SIZE_MAX;
  posix_fadvise(out, (off_t)off, (off_t)have, POSIX_FADV_DONTNEED);
  return n;
}

// With every thread stopped: whether the run still reads as it was copied.
static int same(const struct part *p) {
  for (uint64_t k = 0; k < p->r.len; k += sizeof buf) {
    size_t n = p->r.len - k < sizeof buf ? (size_t)(p->r.len - k) : sizeof buf;
    if (peek(p->r.addr + k, buf, n) || memcmp(buf, copy + p->at + k, n)) return 0;
  }
  return 1;
}

static int open_target(const char *pid) {
  char p[64];
  target = atoi(pid);
  snprintf(p, sizeof p, "/proc/%d/mem", target), mem = open(p, O_RDWR | O_CLOEXEC);
  snprintf(p, sizeof p, "/proc/%d/pagemap", target), pagemap = open(p, O_RDONLY | O_CLOEXEC);
  return target > 1 && mem >= 0 && pagemap >= 0 ? 0 : -1;
}

// Opens the file in the process.
static long open_there(int file) {
  struct regs r;
  char path[64], keep[64];
  snprintf(path, sizeof path, "/proc/%d/fd/%d", getpid(), file);
  if (regs_get(tids[0], &r)) return -EPERM;
  uint64_t sp = (r.sp - 4096) & ~15ULL;
  if (peek(sp, keep, sizeof keep) || poke(sp, path, sizeof path)) return -EFAULT;
  long fd = call(SYS_openat, (uint64_t)AT_FDCWD, sp, O_RDONLY | O_CLOEXEC, 0, 0, 0);
  poke(sp, keep, sizeof keep);
  return fd;
}

// The app pauses the session, the player is back in Steam, or a save is about to stop the process itself (end_spills() in
// ddsnap.c).
static int asked_to_end(void) {
  sigset_t s;
  return !access("/tmp/.dd-zram.hold", F_OK) || !access(STORE_END, F_OK) || (!sigpending(&s) && sigismember(&s, SIGTERM));
}

int main(int argc, char **argv) {
  if (argc < 3) return 2;
  if (sysconf(_SC_PAGESIZE) != (long)PAGE) return 4;
  setvbuf(stdout, NULL, _IOLBF, 0);
  // Ended while it holds a process, this would leave a thread of it in the middle of a call that is not its own.
  sigset_t all;
  sigfillset(&all);
  sigprocmask(SIG_BLOCK, &all, NULL);
  if (!strcmp(argv[1], "state")) {
    struct dd_spill_state now;
    if (open_target(argv[2]) || find_state() || peek(state_at, &now, sizeof now)) return 1;
    printf("status %d, given back %llu KB, zeroed %llu KB, %llu lookups, %u moves\n", now.status, (unsigned long long)now.discarded >> 10,
           (unsigned long long)now.zeroed >> 10, (unsigned long long)now.lookups, now.moves);
    return 0;
  }
  if (open_target(argv[1]) || find_state()) { puts("not a process this works on"); return 4; }
  struct dd_spill_state s;
  int why = 5;
  for (int tries = 0; tries < 20 && why == 5; tries++) {
    if (tries) usleep(100000);
    if (stop() || read_maps(0)) { go(); return 1; }
    why = ready(&s);
    go();
  }
  if (why) return why;
  uint64_t count = 0;
  struct dd_spill_run last = {0, 0, 0};
  old_table = s.table;
  if (old_table && !peek(old_table, &count, 8) && count && !peek(old_table + 8 + (count - 1) * sizeof last, &last, sizeof last))
    old_table_len = (8 + count * sizeof last + (last.first + (last.end - last.start) / PAGE + 63) / 64 * 8 + PAGE - 1) & ~(PAGE - 1);
  if (async_io()) { puts("the kernel writes to its memory on its own"); return 4; }
  if (read_maps(1)) return 1;
  find_runs();

  uint64_t max = argc > 3 ? strtoull(argv[3], 0, 10) << 20 : 1ULL << 30, off = 0, total = 0;
  for (size_t i = 0; i < nruns; i++) {
    if (total + runs[i].len > max || i == 8192) nruns = i;
    else total += runs[i].len;
  }
  if (!nruns) { puts("nothing to move"); return 0; }
  struct statvfs fs;
  if (statvfs(argv[2], &fs) || (uint64_t)fs.f_bavail * fs.f_frsize < KEEP_FREE + total) { puts("not enough storage"); return 3; }
  char p[512];
  snprintf(p, sizeof p, "%s/" DD_SPILL_NAME "%d", argv[2], getpid());
  int out = open(p, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
  if (out < 0) { perror("ddspill"); return 1; }
  unlink(p);
  // With its room set aside the file cannot fail for want of storage once the process depends on it.
  if (fallocate(out, 0, 0, (off_t)total)) { puts("not enough storage"); return 3; }

  static struct part parts[PIECE / SHORTEST_RUN];
  double longest = 0, together = 0;
  size_t stops = 0, gone = 0, i = 0, n = 0, k = 0;
  uint64_t moved = 0, base = 0;
  int bad = 0, waits = 0, unwritten = 0;
  while (!bad && !asked_to_end()) {
    if (k == n) {
      base = off, k = 0;
      n = take(parts, &i, &gone, out, base);
      if (n == SIZE_MAX) { bad = unwritten = 1; break; }
      if (!n) break;
      off = base + parts[n - 1].at + parts[n - 1].r.len;
    }
    if (stop()) { go(); bad = 1; break; }
    why = ready(&s);
    if (why == 5 && ++waits < 100) { go(); usleep(20000); continue; }
    if (why || read_maps(0)) { go(); bad = 1; break; }
    if (!table_at) {
      long at;
      static const uint32_t none[2];
      if (build_table() ||
          (at = call(SYS_mmap, 0, (table_len + PAGE - 1) & ~(PAGE - 1), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, (uint64_t)-1, 0)) < 0 ||
          poke((uint64_t)at, table, table_len) || poke(state_at + offsetof(struct dd_spill_state, table), &at, 8) ||
          poke(state_at + offsetof(struct dd_spill_state, moves), none, sizeof none)) { go(); bad = 1; break; }
      table_at = (uint64_t)at;
      if (old_table && old_table_len) call(SYS_munmap, old_table, old_table_len, 0, 0, 0, 0);
    }
    // Closed again before the process goes on: another tool may hold the process when this one wants to end.
    long fd = open_there(out);
    if (fd < 0) { printf("open in the process: %ld\n", fd); go(); bad = 1; break; }
    uint64_t rseq = rseq_page();
    for (int first = 1; k < n && !bad && (first || ms() - stopped_at < LONGEST_STOP); k++, first = 0) {
      struct part *p = &parts[k];
      if (rseq >= p->r.addr && rseq < p->r.addr + p->r.len) continue;
      int prot = prot_of(&p->r);
      if (prot < 0 || !same(p)) { gone++; continue; }
      if (mark(&p->r)) { bad = 1; break; }
      long at = call(SYS_mmap, p->r.addr, p->r.len, (uint64_t)prot, MAP_PRIVATE | MAP_FIXED | MAP_NORESERVE, (uint64_t)fd, base + p->at);
      if (at != (long)p->r.addr) { printf("mmap: %ld\n", at); bad = 1; break; }
      moved += p->r.len;
    }
    if (call(SYS_close, (uint64_t)fd, 0, 0, 0, 0, 0)) bad = 1;
    go();
    double t = ms() - stopped_at;
    together += t, stops++;
    if (t > longest) longest = t;
    usleep(50000);
  }
  if (off < total && ftruncate(out, (off_t)off)) perror("ddspill");
  if (fdatasync(out)) bad = unwritten = 1;
  printf("moved %llu MB in %zu stops, longest %.0f ms, together %.0f ms; %zu runs, %zu used again meanwhile%s%s\n",
         (unsigned long long)moved >> 20, stops, longest, together, nruns, gone, i < nruns || k < n ? "; stopped early" : "",
         unwritten ? "; storage did not take all of it" : "");
  return bad;
}
