// Runs ddspill's own code for test_ddspill.py. Built as steamwebhelper, with libddsession.so (memspill.c) preloaded.
//   find, guards, table        the search for swapped memory, and the table
//   storage, no-room, status, busy, busy-ends, inside, move, again, closed, budget, end, changes, library, aio, unwritten, x86, rseq, signal, branch
//                              all of main() on this process itself: ptrace() is played here, the rest is real
//   signals, thread-signal, killed
//                              stop() and go() on a real process
//   real-signal, real-overflow, real-branch
//                              call() on a real process, which needs arm64
//   whole <ddspill> <dir>      the built tool on this process, which needs arm64 and swap
static char end_file[4096];
#define STORE_END end_file
#define main ddspill_main
#include "ddspill.c"
#undef main
#include <dlfcn.h>
#include <pthread.h>
#include <stdarg.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/vfs.h>

#define CHECK(what) \
  do { \
    if (!(what)) { \
      printf("line %d: %s\n", __LINE__, #what); \
      _exit(1); \
    } \
  } while (0)
#define SWAP (1ULL << 62)

// ---- a ptrace() for a process that traces itself ----
static int played, stops, detached, next_status, signal_at_stop, end_at_stop, branch, faults;
static struct regs now_regs;
static uint64_t rseq_at, swapped[8][2];
static uint8_t stack[1 << 16];
static uint64_t free_space = 1ULL << 40;
static int no_room, busy_stops;
static struct dd_spill_state *net;
static uint64_t mapped_now, mapped_most;  // in one stop

long __real_ptrace(int request, pid_t tid, void *addr, void *data);
pid_t __real_waitpid(pid_t pid, int *status, int options);
ssize_t __real_pread64(int fd, void *to, size_t n, off64_t at);
static int signal_after_seize, seized_thread, to_process;

long __wrap_ptrace(int request, pid_t tid, void *addr, void *data) {
  if (!played) {
    long ret = __real_ptrace(request, tid, addr, data);
    if (request == PTRACE_SEIZE && !ret && tid == seized_thread) {
      if (to_process) kill(target, signal_after_seize);
      else syscall(SYS_tgkill, target, tid, signal_after_seize);
      siginfo_t at = {0};
      for (int i = 0; i < 2000 && !waitid(P_PID, tid, &at, WSTOPPED | WNOHANG | WNOWAIT | __WALL) && !at.si_pid; i++) usleep(1000);
    }
    return ret;
  }
  struct iovec *v = data;
  switch (request) {
    case PTRACE_SEIZE: return 0;
    case PTRACE_INTERRUPT:
      stops++;
      mapped_now = 0;
      if (busy_stops && stops > busy_stops) net->busy = 0;
      next_status = PTRACE_EVENT_STOP << 16 | SIGTRAP << 8 | 0x7f;
      if (stops == signal_at_stop) next_status = SIGUSR1 << 8 | 0x7f;
      if (stops == end_at_stop) close(open(end_file, O_CREAT | O_WRONLY, 0600));
      return 0;
    case PTRACE_DETACH:
      detached++;
      if (data) raise((int)(uintptr_t)data);
      return 0;
    case PTRACE_GETSIGMASK: memset(data, 0, 8); return 0;
    case PTRACE_SETSIGMASK: return 0;
    case PTRACE_GETSIGINFO: ((siginfo_t *)data)->si_code = SI_USER, ((siginfo_t *)data)->si_pid = 0; return 0;
    case PTRACE_GETREGSET: memcpy(v->iov_base, &now_regs, sizeof now_regs); return 0;
    case PTRACE_SETREGSET: memcpy(&now_regs, v->iov_base, sizeof now_regs); return 0;
    case PTRACE_GET_RSEQ_CONFIGURATION:
      if (!rseq_at) return -1;
      memcpy(data, &rseq_at, sizeof rseq_at);
      return 24;
    case PTRACE_SINGLESTEP:
      if (now_regs.pstate & 3ULL << 10) {  // svc is no place for an indirect branch to land
        next_status = SIGILL << 8 | 0x7f;
        if (++faults == 1000) puts("the call never ends"), _exit(1);
        return 0;
      }
      CHECK(now_regs.pc == svc_at);
      if (now_regs.x[8] == SYS_mmap && now_regs.x[3] & MAP_FIXED) mapped_now += now_regs.x[1];
      if (mapped_now > mapped_most) mapped_most = mapped_now;
      now_regs.x[0] = (uint64_t)syscall((long)now_regs.x[8], now_regs.x[0], now_regs.x[1], now_regs.x[2], now_regs.x[3], now_regs.x[4], now_regs.x[5]);
      if (now_regs.x[0] == (uint64_t)-1) now_regs.x[0] = (uint64_t)-errno;
      next_status = SIGTRAP << 8 | 0x7f;
      return 0;
    case PTRACE_CONT:
      CHECK(now_regs.pc == arm_at && now_regs.x[30] == 0);
      now_regs.x[0] = (uint64_t)((int (*)(void))now_regs.pc)();
      now_regs.pc = 0;
      next_status = SIGSEGV << 8 | 0x7f;
      return 0;
  }
  CHECK(!"another ptrace request");
  return -1;
}

pid_t __wrap_waitpid(pid_t pid, int *status, int options) {
  if (!played) return __real_waitpid(pid, status, options);
  *status = next_status;
  return pid;
}

ssize_t __wrap_pread64(int fd, void *to, size_t n, off64_t at) {
  if (!played || fd != pagemap) return __real_pread64(fd, to, n, at);
  for (size_t i = 0; i < n / 8; i++) {
    uint64_t address = ((uint64_t)at / 8 + i) * PAGE;
    ((uint64_t *)to)[i] = 1ULL << 63;
    for (int k = 0; k < 8; k++)
      if (address >= swapped[k][0] && address < swapped[k][1]) ((uint64_t *)to)[i] = SWAP;
  }
  return (ssize_t)n;
}

int __wrap_statvfs(const char *path, struct statvfs *out) {
  (void)path;
  memset(out, 0, sizeof *out);
  out->f_frsize = 4096, out->f_bavail = free_space / 4096;
  return 0;
}

int __real_fallocate(int fd, int mode, off_t at, off_t len);
int __wrap_fallocate(int fd, int mode, off_t at, off_t len) {
  if (!no_room) return __real_fallocate(fd, mode, at, len);
  errno = ENOSPC;
  return -1;
}

static int fails_at, syncs;
static uint8_t *changes;  // a page the process writes to after it was copied
int __real_sync_file_range(int fd, off_t at, off_t len, unsigned flags);
int __wrap_sync_file_range(int fd, off_t at, off_t len, unsigned flags) {
  if (changes && syncs == 0) memset(changes, 0xee, PAGE);
  if (++syncs != fails_at) return __real_sync_file_range(fd, at, len, flags);
  errno = EIO;
  return -1;
}

// ---- main() on this process ----
#define PAGES 4096
static uint8_t *region;
static char *directory;
static volatile sig_atomic_t signals;

static void count(int sig) { (void)sig, signals++; }

static uint8_t value(size_t page) { return (uint8_t)(page % 251 + 1); }

static int holds(size_t page, uint8_t want) {
  for (size_t i = 0; i < PAGE; i++)
    if (region[page * PAGE + i] != want) return 0;
  return 1;
}

// How many pages of from..to are mapped to a file.
static size_t moved_pages(size_t from, size_t to) {
  char line[1024];
  size_t n = 0;
  uint64_t lo = (uint64_t)region + from * PAGE, hi = (uint64_t)region + to * PAGE;
  FILE *f = fopen("/proc/self/maps", "r");
  while (fgets(line, sizeof line, f)) {
    unsigned long a, b;
    if (!strstr(line, "/" DD_SPILL_NAME) || sscanf(line, "%lx-%lx", &a, &b) != 2) continue;
    if (a < lo) a = lo;
    if (b > hi) b = hi;
    if (a < b) n += (b - a) / PAGE;
  }
  fclose(f);
  return n;
}

static void swap(int slot, size_t from, size_t to) {
  swapped[slot][0] = (uint64_t)region + from * PAGE, swapped[slot][1] = (uint64_t)region + to * PAGE;
}

static void prepare(void) {
  region = mmap(NULL, PAGES * PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  for (size_t i = 0; i < PAGES; i++) memset(region + i * PAGE, value(i), PAGE);
  net = dlsym(RTLD_DEFAULT, "dd_spill");
  CHECK(net && net->status == DD_SPILL_IDLE);
  if (!svc_at) svc_at = 4;
  now_regs.sp = (uint64_t)(stack + sizeof stack - 256);
  now_regs.pc = 0x1000;
  signal(SIGUSR1, count);
  swap(0, 4, 20);
  swap(1, 100, 103);
  swap(2, 200, 1400);
}

static int run(void) {
  char pid[16];
  char *argv[] = {"ddspill", pid, directory, NULL};
  snprintf(pid, sizeof pid, "%d", getpid());
  stops = detached = 0;
  table_at = old_table = old_table_len = state_at = arm_at = 0;
  nruns = 0;
  played = 1;
  int ret = ddspill_main(3, argv);
  played = 0;
  sigset_t none;
  sigemptyset(&none);
  sigprocmask(SIG_SETMASK, &none, NULL);
  return ret;
}

// Pages from..to as the data of a library which the loader wrote to.
static void as_library(const char *name, size_t from, size_t to) {
  char path[4096];
  snprintf(path, sizeof path, "%s/%s", directory, name);
  int fd = open(path, O_CREAT | O_RDWR, 0600);
  CHECK(fd >= 0 && !ftruncate(fd, (off_t)((to - from + 1) * PAGE)));
  CHECK(mmap(region + from * PAGE, (to - from) * PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_FIXED, fd, PAGE) != MAP_FAILED);
  for (size_t i = from; i < to; i++) memset(region + i * PAGE, value(i), PAGE);
  CHECK(!mprotect(region + from * PAGE, (to - from) * PAGE, PROT_READ));
  close(fd), unlink(path);
}

static void untouched(void) {
  CHECK(moved_pages(0, PAGES) == 0 && !net->table);
  for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
}

static void all_moved(void) {
  CHECK(moved_pages(4, 20) == 16 && moved_pages(200, 1400) == 1200 && moved_pages(0, PAGES) == 1216);
  for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
}

static int on_itself(const char *mode) {
  prepare();
  if (!strcmp(mode, "storage")) {
    free_space = (1ULL << 30) + 1216 * PAGE - 4096;
    CHECK(run() == 3);
    untouched();
    free_space += 4096;
    CHECK(run() == 0);
    all_moved();
  } else if (!strcmp(mode, "no-room")) {
    no_room = 1;
    CHECK(run() == 3);
    untouched();
  } else if (!strcmp(mode, "status")) {
    for (int status = DD_SPILL_NO_EXEC; status <= DD_SPILL_WRITE + 1; status++) {
      if (status == DD_SPILL_IDLE || status == DD_SPILL_ARMED) continue;
      net->status = status;
      CHECK(run() == 4 && stops == 1 && detached == 1);
      untouched();
    }
    net->status = DD_SPILL_IDLE;
    net->magic++;
    CHECK(run() == 4);
    untouched();
  } else if (!strcmp(mode, "busy")) {
    net->busy = 1;
    CHECK(run() == 5 && stops == 20 && detached == 20);
    untouched();
  } else if (!strcmp(mode, "busy-ends")) {
    net->busy = 1;
    busy_stops = 5;
    CHECK(run() == 0 && stops == detached);
    all_moved();
  } else if (!strcmp(mode, "inside")) {
    now_regs.pc = net->entry[1] + 4;
    CHECK(run() == 5 && stops == 20 && detached == 20);
    untouched();
  } else if (!strcmp(mode, "move")) {
    CHECK(run() == 0 && stops == detached);
    all_moved();
    CHECK(net->status == DD_SPILL_ARMED && !madvise(region + 6 * PAGE, 3 * PAGE, MADV_DONTNEED));
    CHECK(holds(5, value(5)) && holds(6, 0) && holds(8, 0) && holds(9, value(9)));
  } else if (!strcmp(mode, "again")) {
    CHECK(run() == 0);
    uint64_t first = net->table;
    swap(0, 20, 40);
    swap(2, 2000, 2100);
    CHECK(run() == 0 && net->table != first);
    CHECK(moved_pages(4, 40) == 36 && moved_pages(200, 1400) == 1200 && moved_pages(2000, 2100) == 100);
    CHECK(!madvise(region, PAGES * PAGE, MADV_DONTNEED) && moved_pages(0, PAGES) == 0);
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, 0));
  } else if (!strcmp(mode, "closed")) {
    CHECK(run() == 0);
    uint64_t first = net->table;
    uint8_t *closed = region + 200 * PAGE;
    CHECK(!mprotect(closed, 600 * PAGE, PROT_NONE) && !mprotect(closed + 600 * PAGE, 600 * PAGE, PROT_READ | PROT_EXEC));
    swap(3, 2000, 2100);
    CHECK(run() == 0 && net->table != first && moved_pages(2000, 2100) == 100);
    CHECK(read_maps(0) == 0 && prot_of(&(struct run){(uint64_t)closed, PAGE}) == -1);
    CHECK(prot_of(&(struct run){(uint64_t)region + 2000 * PAGE, PAGE}) == (PROT_READ | PROT_WRITE));
    CHECK(!mprotect(closed, 1200 * PAGE, PROT_READ | PROT_WRITE));
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
    CHECK(!madvise(closed, 1200 * PAGE, MADV_DONTNEED));
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, i >= 200 && i < 1400 ? 0 : value(i)));
  } else if (!strcmp(mode, "budget")) {
    swap(0, 0, 0), swap(1, 100, 868), swap(2, 900, 1668);
    CHECK(run() == 0 && moved_pages(0, PAGES) == 2 * 768);
    if (mapped_most > PIECE) printf("%llu KB in one stop\n", (unsigned long long)mapped_most >> 10), _exit(1);
  } else if (!strcmp(mode, "cache")) {
    struct statfs fs;
    CHECK(!statfs(directory, &fs));
    if (fs.f_type == 0x01021994) return 77;  // tmpfs is nothing but page cache
    unsigned char in[1200];
    size_t kept = 0;
    CHECK(run() == 0 && !mincore(region + 200 * PAGE, sizeof in * PAGE, in));
    for (size_t i = 0; i < sizeof in; i++) kept += in[i] & 1;
    CHECK(kept == 0);
    all_moved();
  } else if (!strcmp(mode, "changes")) {
    changes = region + 300 * PAGE;
    CHECK(run() == 0 && moved_pages(300, 301) == 0 && holds(300, 0xee));
    CHECK(moved_pages(4, 20) == 16 && moved_pages(200, 1400) >= 1200 - 256);
    for (size_t i = 0; i < PAGES; i++) CHECK(i == 300 || holds(i, value(i)));
  } else if (!strcmp(mode, "library")) {
    as_library("libcef.so", 2000, 2100);
    as_library("libz.so.1", 2200, 2300);
    as_library("libddsession.so", 2400, 2500);
    as_library("resources.pak", 2600, 2700);
    swap(1, 2000, 2700);
    CHECK(run() == 0);
    CHECK(moved_pages(2000, 2100) == 100 && moved_pages(2200, 2300) == 100);
    CHECK(moved_pages(2400, 2500) == 0 && moved_pages(2600, 2700) == 0);
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
  } else if (!strcmp(mode, "aio")) {
    unsigned long context = 0;
    if (syscall(SYS_io_setup, 8, &context)) return 77;
    CHECK(run() == 4);
    untouched();
    CHECK(!syscall(SYS_io_destroy, context) && run() == 0);
    all_moved();
  } else if (!strcmp(mode, "unwritten")) {
    swap(1, 2000, 3000);
    fails_at = 2;
    CHECK(run() == 1 && syncs == 2);
    size_t moved = moved_pages(0, PAGES);
    CHECK(moved >= 768 && moved <= 1024);
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
  } else if (!strcmp(mode, "end")) {
    swap(1, 2000, 3000);
    end_at_stop = 4;  // the second one that moves memory
    CHECK(run() == 0 && stops == 4);
    unlink(end_file);
    size_t moved = moved_pages(0, PAGES);
    CHECK(moved >= 1024 && moved < 2216);
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
  } else if (!strcmp(mode, "x86")) {
    // The library of a program for another machine, as FEX maps it.
    Elf64_Ehdr *header = mmap(NULL, PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    char pid[16];
    snprintf(pid, sizeof pid, "%d", getpid());
    CHECK(!open_target(pid) && !find_state());
    Dl_info info;
    CHECK(dladdr(net, &info));
    memcpy(header, info.dli_fbase, sizeof *header);
    CHECK(header->e_machine == MACHINE);
    header->e_machine = MACHINE == EM_X86_64 ? EM_AARCH64 : EM_X86_64;
    header->e_phnum = 0;
    state_at = arm_at = 1;
    CHECK(find_symbols((uint64_t)header) == -1);
    header->e_machine = MACHINE;
    CHECK(find_symbols((uint64_t)header) == 0);
  } else if (!strcmp(mode, "rseq")) {
    rseq_at = (uint64_t)region + 7 * PAGE + 128;
    CHECK(run() == 0);
    CHECK(moved_pages(7, 8) == 0 && moved_pages(200, 1400) == 1200 && holds(7, value(7)));
  } else if (!strcmp(mode, "signal")) {
    signal_at_stop = 3;
    CHECK(run() == 0);
    all_moved();
    CHECK(signals == 1);
  } else if (!strcmp(mode, "branch")) {
    now_regs.pstate = 1ULL << 10;
    CHECK(run() == 0);
    all_moved();
    CHECK(now_regs.pstate == 1ULL << 10);
  } else {
    return 2;
  }
  return 0;
}

// ---- the search and the table ----
static int scratch(void) {
  char path[4096];
  snprintf(path, sizeof path, "%s/scratch-XXXXXX", directory);
  int fd = mkstemp(path);
  CHECK(fd >= 0);
  unlink(path);
  return fd;
}

static void entry(uint64_t page, uint64_t count, uint64_t bits) {
  for (uint64_t i = 0; i < count; i++) CHECK(pwrite64(pagemap, &bits, 8, (off64_t)((page + i) * 8)) == 8);
}

static int find(void) {
  static struct vma some[] = {
      {16 * PAGE, 9000 * PAGE, 3, 0, 0}, {9000 * PAGE, 9100 * PAGE, 3, 1, 0}, {9100 * PAGE, 9200 * PAGE, 1, 0, 0}, {9200 * PAGE, 9300 * PAGE, 3, 0, 0}};
  vmas = some, nvmas = 4;
  pagemap = scratch();
  entry(0, 9300, 1ULL << 63);
  entry(20, 3, SWAP);          // too short
  entry(30, 4, SWAP);
  entry(4100, 40, SWAP);       // the page map is read in parts, from 16 and from 4112
  entry(5000, 400, SWAP);      // more than one run holds
  entry(9050, 20, SWAP);       // memory with rules of its own
  entry(9190, 20, SWAP);       // two mappings
  entry(9250, 10, 0);          // never touched
  find_runs();
  const struct run want[] = {{30, 4}, {4100, 12}, {4112, 28}, {5000, 256}, {5256, 144}, {9190, 10}, {9200, 10}};
  CHECK(nruns == sizeof want / sizeof *want);
  for (size_t i = 0; i < nruns; i++) CHECK(runs[i].addr == want[i].addr * PAGE && runs[i].len == want[i].len * PAGE);
  return 0;
}

// Linux 6.13 shows guard pages, which cannot be read, as swapped with bit 58 set.
static int guards(void) {
  static struct vma one[] = {{0, 100 * PAGE, 3, 0, 0}};
  vmas = one, nvmas = 1;
  pagemap = scratch();
  entry(0, 100, 1ULL << 63);
  entry(10, 16, SWAP | 1ULL << 58);
  entry(26, 8, SWAP);
  find_runs();
  CHECK(nruns == 1 && runs[0].addr == 26 * PAGE && runs[0].len == 8 * PAGE);
  return 0;
}

static int bit(uint64_t page) {
  const uint64_t *bits = (const uint64_t *)&table->runs[table->count];
  for (uint64_t i = 0; i < table->count; i++)
    if (page * PAGE >= table->runs[i].start && page * PAGE < table->runs[i].end) {
      uint64_t at = table->runs[i].first + page - table->runs[i].start / PAGE;
      return (int)(bits[at / 64] >> at % 64 & 1);
    }
  return -1;
}

static int table_test(void) {
  // Mapped earlier: 100..170, 170..172 and 300..310. New: 172..180, 90..100, 305..320 (partly mapped earlier), 500..700.
  static struct vma some[] = {{100 * PAGE, 170 * PAGE, 3, 0, 1}, {170 * PAGE, 172 * PAGE, 1, 0, 1}, {180 * PAGE, 200 * PAGE, 3, 0, 0},
                              {300 * PAGE, 310 * PAGE, 3, 0, 1}, {500 * PAGE, 800 * PAGE, 3, 0, 0}};
  static struct run fresh[] = {{172 * PAGE, 8 * PAGE}, {90 * PAGE, 10 * PAGE}, {305 * PAGE, 15 * PAGE}, {500 * PAGE, 200 * PAGE}};
  vmas = some, nvmas = 5, runs = fresh, nruns = 4;
  CHECK(build_table() == 0 && table->count == 3);
  const uint64_t want[][3] = {{90, 180, 0}, {300, 320, 90}, {500, 700, 110}};
  for (int i = 0; i < 3; i++)
    CHECK(table->runs[i].start == want[i][0] * PAGE && table->runs[i].end == want[i][1] * PAGE && table->runs[i].first == want[i][2]);
  CHECK(table_len == 8 + 3 * sizeof(struct dd_spill_run) + 5 * 8);
  for (uint64_t p = 0; p < 900; p++) {
    int in = (p >= 90 && p < 180) || (p >= 300 && p < 320) || (p >= 500 && p < 700);
    int old = (p >= 100 && p < 172) || (p >= 300 && p < 310);
    CHECK(bit(p) == (in ? old : -1));
  }
  // The process has the table now, and has discarded page 101 since.
  mem = scratch();
  table_at = 3 * PAGE;
  uint64_t *bits = (uint64_t *)&table->runs[3], at = 101 - 90;
  bits[at / 64] &= ~(1ULL << at % 64);
  CHECK(poke(table_at, table, table_len) == 0);
  for (int i = 0; i < 4; i++) {
    CHECK(mark(&fresh[i]) == 0 && peek(table_at, table, table_len) == 0);
    for (uint64_t p = 0; p < 900; p++) {
      int on = (p >= 100 && p < 172 && p != 101) || (p >= 300 && p < 310);
      for (int k = 0; k <= i; k++) on |= p >= fresh[k].addr / PAGE && p < (fresh[k].addr + fresh[k].len) / PAGE;
      CHECK(bit(p) == on || (bit(p) == -1 && !on));
    }
  }
  return 0;
}

// ---- a real process ----
static struct { int ready, stop, tid, got, elsewhere, changed; } *seen;

static void note(int sig, siginfo_t *info, void *context) {
  (void)context;
  __atomic_fetch_add(&seen->got, 1, __ATOMIC_SEQ_CST);
  // zram.c takes a request only from kill().
  if (sig == SIGSEGV ? info->si_code > 0 : info->si_code != (sig == SIGUSR1 ? SI_TKILL : SI_USER)) __atomic_fetch_add(&seen->changed, 1, __ATOMIC_SEQ_CST);
  if (syscall(SYS_gettid) != seen->tid) __atomic_fetch_add(&seen->elsewhere, 1, __ATOMIC_SEQ_CST);
}

static void *wait_there(void *arg) {
  seen->tid = (int)syscall(SYS_gettid);
  __atomic_store_n(&seen->ready, 1, __ATOMIC_SEQ_CST);
  while (!__atomic_load_n(&seen->stop, __ATOMIC_SEQ_CST)) usleep(1000);
  return arg;
}

static void start(void) {
  seen = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  target = fork();
  if (!target) {
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    struct sigaction act = {.sa_sigaction = note, .sa_flags = SA_SIGINFO | SA_RESTART};
    sigaction(SIGRTMIN, &act, NULL);
    sigaction(SIGUSR1, &act, NULL);
    sigaction(SIGSEGV, &act, NULL);
    // The first thread gets every SIGRTMIN, also one that comes while it handles another.
    sigset_t rt;
    sigemptyset(&rt), sigaddset(&rt, SIGRTMIN);
    pthread_t t;
    pthread_sigmask(SIG_BLOCK, &rt, NULL);
    pthread_create(&t, NULL, wait_there, NULL);
    pthread_sigmask(SIG_UNBLOCK, &rt, NULL);
    wait_there(NULL);
    pthread_join(t, NULL);
    _exit(0);
  }
  while (!__atomic_load_n(&seen->ready, __ATOMIC_SEQ_CST)) usleep(1000);
  usleep(20000);
}

static void finish(int want) {
  int st;
  for (int i = 0; i < 500 && __atomic_load_n(&seen->got, __ATOMIC_SEQ_CST) < want; i++) usleep(10000);
  usleep(50000);
  seen->stop = 1;
  CHECK(__real_waitpid(target, &st, 0) == target && WIFEXITED(st) && !WEXITSTATUS(st));
  if (seen->got != want) printf("%d signals arrived instead of %d\n", seen->got, want), _exit(1);
  if (seen->changed) printf("%d signals arrived as if sent in another way\n", seen->changed), _exit(1);
}

static int real_signals(void) {
  start();
  pid_t sender = fork();
  if (!sender) {
    for (int i = 0; i < 1000; i++) {
      kill(target, i % 10 ? SIGRTMIN : SIGSEGV);
      usleep(500);
      // Two of these at once would arrive as one.
      while (i % 10 == 0 && __atomic_load_n(&seen->got, __ATOMIC_SEQ_CST) <= i) usleep(500);
    }
    _exit(0);
  }
  int st;
  while (!__real_waitpid(sender, &st, WNOHANG)) {
    CHECK(stop() == 0 && ntids == 2);
    go();
    usleep(300);
  }
  // One that is sure to meet a stop.
  seized_thread = target, signal_after_seize = SIGRTMIN, to_process = 1;
  CHECK(stop() == 0 && sigs[0] == SIGRTMIN);
  go();
  finish(1001);
  return 0;
}

static int thread_signal(void) {
  start();
  char p[64];
  snprintf(p, sizeof p, "/proc/%d/task", target);
  DIR *d = opendir(p);
  for (struct dirent *e; (e = readdir(d));)
    if (atoi(e->d_name) && atoi(e->d_name) != target) seized_thread = atoi(e->d_name);
  closedir(d);
  seen->tid = seized_thread;
  signal_after_seize = SIGUSR1;
  // The kernel gives a signal for the process to any thread, so by chance also to the right one.
  for (int i = 1; i <= 30; i++) {
    CHECK(stop() == 0 && sigs[1] == SIGUSR1);
    go();
    for (int k = 0; k < 500 && __atomic_load_n(&seen->got, __ATOMIC_SEQ_CST) < i; k++) usleep(1000);
  }
  finish(30);
  CHECK(!seen->elsewhere);
  return 0;
}

// What a low memory killer does while the first thread makes a call and the others stand.
static int killed(void) {
  start();
  CHECK(stop() == 0 && ntids == 2);
  CHECK(!ptrace(PTRACE_CONT, tids[0], 0, 0) && !kill(target, SIGKILL));
  alarm(5);
  CHECK(wait_sigtrap_or(tids[0], SIGSEGV) == -1);
  return 0;
}

// A call on the first thread of a real process, with signals on their way, or right after an indirect branch.
static int real_call(int after_branch, int overflow) {
  uint32_t *guarded = NULL;
  if (after_branch) {  // stands for the vdso of a kernel built with branch protection
    guarded = mmap(NULL, PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    guarded[0] = 0xd4000001;  // svc #0
    __builtin___clear_cache((char *)guarded, (char *)(guarded + 1));
    if (mprotect(guarded, PAGE, PROT_READ | PROT_EXEC | 0x10 /* PROT_BTI */)) return 77;
  }
  start();
  char pid[16];
  snprintf(pid, sizeof pid, "%d", target);
  CHECK(!open_target(pid) && stop() == 0 && read_maps(0) == 0);
  struct regs r;
  CHECK(regs_get(target, &r) == 0);
  if (after_branch) r.pstate |= 1ULL << 10, svc_at = (uint64_t)guarded;
  CHECK(regs_set(target, &r) == 0);
  alarm(10);
  CHECK(call(SYS_getpid, 1234567, 0, 0, 0, 0, 0) == target);
  if (!after_branch) {
    struct regs now;
    // One that waits, and one that cannot because a fault may raise it too.
    CHECK(!kill(target, SIGRTMIN) && !syscall(SYS_tgkill, target, target, SIGSEGV));
    if (overflow) nheld = 64;
    CHECK(call(SYS_getpid, 1234567, 0, 0, 0, 0, 0) == (overflow ? -EINTR : target));
    CHECK(regs_get(target, &now) == 0 && !memcmp(&now, &r, offsetof(struct regs, pstate)));
    if (overflow) nheld = 0;
    else CHECK(nheld == 1 && held[0][1] == SIGSEGV);
  }
  if (after_branch) r.pstate &= ~(1ULL << 10);
  CHECK(regs_set(target, &r) == 0);
  go();
  finish(after_branch ? 0 : overflow ? 1 : 2);
  return 0;
}

// ---- the built tool ----
static int spill_me(const char *tool) {
  char pid[16];
  snprintf(pid, sizeof pid, "%d", getpid());
  pid_t child = fork();
  if (!child) {
    unsetenv("LD_PRELOAD");
    execl(tool, "ddspill", pid, directory, (char *)NULL);
    _exit(127);
  }
  int st;
  while (__real_waitpid(child, &st, 0) != child) {}
  return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

static size_t in_swap(size_t from, size_t to) {
  uint64_t e;
  size_t n = 0;
  int fd = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
  for (size_t i = from; i < to; i++)
    n += __real_pread64(fd, &e, 8, (off64_t)(((uint64_t)region / PAGE + i) * 8)) == 8 && SWAPPED(e);
  close(fd);
  return n;
}

static void *churn(void *arg) {
  uint64_t rounds = 0;
  while (!__atomic_load_n(&seen->stop, __ATOMIC_SEQ_CST)) {
    uint8_t *at = mmap(NULL, 16 * PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    memset(at, 7, 16 * PAGE);
    CHECK(!madvise(at, 16 * PAGE, MADV_DONTNEED) && at[5 * PAGE] == 0);
    munmap(at, 16 * PAGE);
    rounds++;
    usleep(100);
  }
  CHECK(rounds);
  return arg;
}

static int whole(const char *tool) {
  prctl(PR_SET_PTRACER, PR_SET_PTRACER_ANY);
  prepare();
  seen = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  pthread_t t[3];
  for (int i = 0; i < 3; i++) pthread_create(&t[i], NULL, churn, NULL);
  for (int round = 0; round < 2; round++) {
    size_t from = round ? 2000 : 0, to = round ? PAGES : 1500;
    madvise(region + from * PAGE, (to - from) * PAGE, 21 /* MADV_PAGEOUT */);
    usleep(200000);
    if (in_swap(from, to) < (to - from) / 2) {
      puts("no swap");
      return 77;
    }
    CHECK(spill_me(tool) == 0);
    CHECK(moved_pages(from, to) > (to - from) / 4);
  }
  for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
  CHECK(moved_pages(0, 1500) && !madvise(region + 100 * PAGE, 3000 * PAGE, MADV_DONTNEED));
  for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, i >= 100 && i < 3100 ? 0 : value(i)));
  seen->stop = 1;
  for (int i = 0; i < 3; i++) pthread_join(t[i], NULL);
  CHECK(!net->busy && net->discarded);
  return 0;
}

int main(int argc, char **argv) {
  setvbuf(stdout, NULL, _IONBF, 0);
  if (argc < 3) return 2;
  const char *mode = argv[1];
  directory = argv[argc - 1];
  snprintf(end_file, sizeof end_file, "%s/end", directory);
  if (!strcmp(mode, "find")) return find();
  if (!strcmp(mode, "guards")) return guards();
  if (!strcmp(mode, "table")) return table_test();
  if (!strcmp(mode, "signals")) return real_signals();
  if (!strcmp(mode, "thread-signal")) return thread_signal();
  if (!strcmp(mode, "killed")) return killed();
  if (!strncmp(mode, "real-", 5)) return real_call(!strcmp(mode, "real-branch"), !strcmp(mode, "real-overflow"));
  if (!strcmp(mode, "whole")) return argc == 4 ? whole(argv[2]) : 2;
  return on_itself(mode);
}
