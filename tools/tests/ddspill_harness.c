// Runs ddspill's own code for test_ddspill.py. Built as steamwebhelper, with libddsession.so preloaded.
//   find, guards, table        the search for swapped memory, and the table
//   whole <ddspill> <dir>      the built tool on this process, which needs swap
//   all others                 the tool, in a child, on this process. Which pages are in swap is made up, the rest is real.
static char end_file[4096];
#define STORE_END end_file
#define PIECE (1ULL << 20)
#define BETWEEN_STOPS between_stops
static int between_stops = 1000;
#define main ddspill_main
#include "ddspill.c"
#undef main
#include <dlfcn.h>
#include <pthread.h>
#include <sys/file.h>
#include <sys/resource.h>
#include <sched.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <sys/vfs.h>
#include <sys/wait.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <ucontext.h>

#define CHECK(what) \
  do { \
    if (!(what)) { \
      printf("line %d: %s\n", __LINE__, #what); \
      _exit(1); \
    } \
  } while (0)
#define SWAP (1ULL << 62)

static uint64_t swapped[8][2];
static uint64_t free_space = 1ULL << 40;
static int no_room, fails_at, ends_at, syncs, few_mappings, striped;
static uint64_t changes;  // a page the process writes to after it was copied
static struct dd_spill_state *net;

ssize_t __real_pread64(int fd, void *to, size_t n, off64_t at);
ssize_t __wrap_pread64(int fd, void *to, size_t n, off64_t at) {
  if (!swapped[0][1] || fd != pagemap) return __real_pread64(fd, to, n, at);
  for (size_t i = 0; i < n / 8; i++) {
    uint64_t address = ((uint64_t)at / 8 + i) * PAGE;
    ((uint64_t *)to)[i] = 1ULL << 63;
    for (int k = 0; k < 8; k++)
      if (address >= swapped[k][0] && address < swapped[k][1] && !(striped && address / PAGE % 8 > 3)) ((uint64_t *)to)[i] = SWAP;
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

// Where the tool passes its table on it falls behind for longer than the threads are held.
static int late, slow_to_map;
static void fall_behind(const void *from) {
  if (!late || !table || from != table) return;
  late = 0;
  usleep(DD_MOVE_HOLD_MS * 1000 + 1500000);
}

ssize_t __real_write(int fd, const void *from, size_t n);
ssize_t __wrap_write(int fd, const void *from, size_t n) {
  fall_behind(from);
  if (slow_to_map && n == sizeof(struct dd_move_order) && ((const struct dd_move_order *)from)->what == DD_MOVE_MAP) usleep((useconds_t)slow_to_map * 1000);
  return __real_write(fd, from, n);
}

ssize_t __real_pwrite64(int fd, const void *from, size_t n, off64_t at);
ssize_t __wrap_pwrite64(int fd, const void *from, size_t n, off64_t at) {
  fall_behind(from);
  return __real_pwrite64(fd, from, n, at);
}

int __real_sync_file_range(int fd, off_t at, off_t len, unsigned flags);
int __wrap_sync_file_range(int fd, off_t at, off_t len, unsigned flags) {
  static const uint8_t other[PAGE] = {1, 2, 3};
  if (changes && syncs == 1) poke(changes, other, PAGE);
  if (++syncs == ends_at) close(open(end_file, O_CREAT | O_WRONLY, 0600));
  if (syncs != fails_at) return __real_sync_file_range(fd, at, len, flags);
  errno = EIO;
  return -1;
}

FILE *__real_fopen(const char *path, const char *how);
FILE *__wrap_fopen(const char *path, const char *how) {
  if (few_mappings && !strcmp(path, "/proc/sys/vm/max_map_count")) {
    static char text[16];
    snprintf(text, sizeof text, "%d\n", few_mappings);
    return fmemopen(text, strlen(text), "r");
  }
  return __real_fopen(path, how);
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

static int unmapped(uint64_t at) { return msync((void *)at, PAGE, MS_ASYNC) == -1 && errno == ENOMEM; }

#define TABLES 20000
static struct { uint32_t step, wrong, before, stop; uint64_t old, first; } *seen;

// A process that shares the memory and is not held, as the program is not once a mover died. While the table is the old
// one, the list of memory that mremap() took elsewhere has to be there.
static int look_on(void *arg) {
  prctl(PR_SET_PDEATHSIG, SIGKILL);
  while (!__atomic_load_n(&seen->stop, __ATOMIC_ACQUIRE)) {
    uint32_t step = __atomic_load_n(&seen->step, __ATOMIC_SEQ_CST);
    if (step % 2) continue;
    uint32_t moves = __atomic_load_n(&net->moves, __ATOMIC_SEQ_CST);
    uint64_t table = __atomic_load_n(&net->table, __ATOMIC_SEQ_CST), old = __atomic_load_n(&seen->old, __ATOMIC_SEQ_CST);
    if (table != old || __atomic_load_n(&seen->step, __ATOMIC_SEQ_CST) != step) continue;
    if (moves) seen->before++;
    else seen->wrong++;
  }
  return 0;
}

static size_t mapped_now(void) {
  size_t pages = 0;
  FILE *f = fopen("/proc/self/statm", "r");
  CHECK(f && fscanf(f, "%zu", &pages) == 1);
  fclose(f);
  return pages;
}

static int stop_all, lone;
static pthread_t idling;

static void *idle(void *arg) {
  while (!__atomic_load_n(&stop_all, __ATOMIC_SEQ_CST)) usleep(1000);
  return arg;
}

static void prepare(void) {
  region = mmap(NULL, PAGES * PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  for (size_t i = 0; i < PAGES; i++) memset(region + i * PAGE, value(i), PAGE);
  net = dlsym(RTLD_DEFAULT, "dd_spill");
  CHECK(net && net->status == DD_SPILL_IDLE);
  signal(SIGUSR1, count);
  prctl(PR_SET_PTRACER, PR_SET_PTRACER_ANY);
  lone = getenv("LONE") != NULL;
  CHECK(lone || !pthread_create(&idling, NULL, idle, NULL));
  swap(0, 4, 20);
  swap(1, 100, 103);
  swap(2, 200, 1400);
}

static pid_t begin(void) {
  static char pid[16];
  char *argv[] = {"ddspill", pid, directory, "1024", getenv("LIMIT"), NULL};
  snprintf(pid, sizeof pid, "%d", getpid());
  pid_t child = fork();
  if (child) return child;
  prctl(PR_SET_NAME, "ddspill");
  exit(ddspill_main(argv[4] ? 5 : 4, argv));
}

static int end(pid_t child) {
  int st;
  while (waitpid(child, &st, 0) != child) CHECK(errno == EINTR);
  return WIFEXITED(st) ? WEXITSTATUS(st) : -WTERMSIG(st);
}

static int run(void) { return end(begin()); }

// The mover, a child of this process that a plain wait does not see.
static pid_t mover_now(void) {
  char path[64], text[256];
  pid_t found = 0;
  DIR *d = opendir("/proc");
  for (struct dirent *e; !found && (e = readdir(d));) {
    pid_t pid = atoi(e->d_name);
    int parent;
    if (!pid) continue;
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    FILE *f = __real_fopen(path, "r");
    if (f && fgets(text, sizeof text, f) && strstr(text, "(zr-move) ") && sscanf(strstr(text, ") ") + 2, "%*c %d", &parent) == 1 && parent == getpid()) found = pid;
    if (f) fclose(f);
  }
  closedir(d);
  return found;
}

// Whether the request of a tool that is gone has come to its end too.
static int all_quiet(void) {
  for (int k = 0; k < 10000; k++) {
    int threads = 0;
    DIR *d = opendir("/proc/self/task");
    for (struct dirent *e; (e = readdir(d));) threads += atoi(e->d_name) > 0;
    closedir(d);
    if (!net->tool && threads == 2 - lone && !mover_now()) return 1;
    usleep(1000);
  }
  return 0;
}

// Pages from..to as written pages of a private file mapping, as the data a loader relocated is.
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

static void same_as_before(void) {
  for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
}

static void all_moved(void) {
  CHECK(moved_pages(4, 20) == 16 && moved_pages(200, 1400) == 1200 && moved_pages(0, PAGES) == 1216);
  same_as_before();
}

static void *not_busy(void *arg) {
  usleep(400000);
  __atomic_store_n(&net->busy, 0, __ATOMIC_SEQ_CST);
  return arg;
}

static void *chain(void *arg) {
  pthread_t t;
  pthread_attr_t small;
  pthread_attr_init(&small);
  pthread_attr_setdetachstate(&small, PTHREAD_CREATE_DETACHED);
  pthread_attr_setstacksize(&small, 1 << 17);
  while (!__atomic_load_n(&stop_all, __ATOMIC_SEQ_CST) && pthread_create(&t, &small, chain, NULL)) usleep(100);
  return arg;
}

// Every thread of the process is held, but for the one that waits for the mover.
static void all_stopped(void) {
  char path[64], text[256];
  snprintf(path, sizeof path, "/proc/%d/task", target);
  DIR *d = opendir(path);
  for (struct dirent *e; (e = readdir(d));) {
    if (!atoi(e->d_name)) continue;
    snprintf(path, sizeof path, "/proc/%d/task/%s/stat", target, e->d_name);
    FILE *f = __real_fopen(path, "r");
    if (f && fgets(text, sizeof text, f) && !strstr(text, "(zr-worker)") && strrchr(text, ')') && !strchr("tZX", strrchr(text, ')')[2]))
      printf("not stopped: %s\n", text), _exit(1);
    if (f) fclose(f);
  }
  closedir(d);
}

static double worst_nap(pid_t child, int *st) {
  double worst = 0;
  while (!waitpid(child, st, WNOHANG)) {
    double from = ms();
    struct timespec nap = {0, 200000000};
    nanosleep(&nap, NULL);
    if (ms() - from > worst) worst = ms() - from;
  }
  return worst;
}

// Every byte of the region counts up, in a thread of its own.
static uint64_t *counters;
static void *writer(void *arg) {
  uint64_t round = 0;
  size_t n = PAGES * PAGE / 8;
  while (!__atomic_load_n(&stop_all, __ATOMIC_SEQ_CST)) {
    round++;
    for (size_t i = 0; i < n; i += 64) {
      if (counters[i] != round - 1) printf("word %zu is %llu in round %llu\n", i, (unsigned long long)counters[i], (unsigned long long)round), _exit(1);
      counters[i] = round;
    }
    usleep(3000);
  }
  return arg;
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
      if (status == DD_SPILL_IDLE || status == DD_SPILL_ARMED || status == DD_SPILL_WRITE) continue;
      net->status = status;
      CHECK(run() == 4);
      untouched();
    }
    net->status = DD_SPILL_IDLE;
    net->magic++;
    CHECK(run() == 4);
    untouched();
  } else if (!strcmp(mode, "busy")) {
    net->busy = 1;
    CHECK(run() == 5);
    untouched();
  } else if (!strcmp(mode, "busy-ends")) {
    net->busy = 1;
    pthread_t t;
    pthread_create(&t, NULL, not_busy, NULL);
    CHECK(run() == 0);
    all_moved();
  } else if (!strcmp(mode, "inside")) {
    swap(2, 0, 0);
    CHECK(run() == 0 && moved_pages(0, PAGES) == 16);
    // The first thread of this process waits in here.
    net->entry[1] = (uint64_t)dlsym(RTLD_DEFAULT, "wait4"), net->entry_len[1] = 256;
    swap(2, 200, 1400);
    int st;
    pid_t child = begin();
    while (wait4(child, &st, 0, NULL) != child) {}
    CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 5 && moved_pages(0, PAGES) == 16);
  } else if (!strcmp(mode, "move")) {
    char left[4096];
    snprintf(left, sizeof left, "%s/" DD_SPILL_NAME "1", directory);
    CHECK(!close(open(left, O_CREAT | O_WRONLY, 0600)));
    CHECK(run() == 0);
    all_moved();
    CHECK(access(left, F_OK) == -1);
    CHECK(net->status == DD_SPILL_ARMED && !madvise(region + 6 * PAGE, 3 * PAGE, MADV_DONTNEED));
    CHECK(holds(5, value(5)) && holds(6, 0) && holds(8, 0) && holds(9, value(9)));
  } else if (!strcmp(mode, "again")) {
    CHECK(run() == 0);
    uint64_t first = net->table;
    swap(0, 20, 40);
    swap(2, 2000, 2100);
    CHECK(run() == 0 && net->table != first && unmapped(first));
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
    target = getpid();
    CHECK(read_maps(0) == 0 && prot_of(&(struct run){(uint64_t)closed, PAGE}) == -1);
    CHECK(prot_of(&(struct run){(uint64_t)region + 2000 * PAGE, PAGE}) == (PROT_READ | PROT_WRITE));
    CHECK(!mprotect(closed, 1200 * PAGE, PROT_READ | PROT_WRITE));
    same_as_before();
    CHECK(!madvise(closed, 1200 * PAGE, MADV_DONTNEED));
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, i >= 200 && i < 1400 ? 0 : value(i)));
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
  } else if (!strcmp(mode, "unwritten")) {
    fails_at = 3;
    CHECK(run() == 1);
    size_t moved = moved_pages(0, PAGES);
    CHECK(moved > 0 && moved <= 512);
    same_as_before();
  } else if (!strcmp(mode, "end")) {
    ends_at = 3;
    CHECK(run() == 0);
    unlink(end_file);
    size_t moved = moved_pages(0, PAGES);
    CHECK(moved > 0 && moved <= 768);
    same_as_before();
  } else if (!strcmp(mode, "ended")) {
    close(open(end_file, O_CREAT | O_WRONLY, 0600));
    CHECK(run() == 5 && !unlink(end_file));
    untouched();
  } else if (!strcmp(mode, "changes")) {
    changes = (uint64_t)region + 205 * PAGE;
    CHECK(run() == 0);
    CHECK(region[205 * PAGE + 2] == 3 && holds(204, value(204)) && moved_pages(205, 206) == 0 && moved_pages(4, 20) == 16);
    CHECK(moved_pages(200, 1400) >= 1200 - 256);
  } else if (!strcmp(mode, "aio")) {
    unsigned long context = 0;
    if (syscall(SYS_io_setup, 8, &context)) return 77;
    CHECK(run() == 4);
    untouched();
    CHECK(!syscall(SYS_io_destroy, context) && run() == 0);
    all_moved();
  } else if (!strcmp(mode, "crowded")) {
    target = getpid();
    CHECK(!read_maps(0));
    striped = 1;
    swap(0, 0, PAGES);
    few_mappings = (int)(2 * (mappings + 100));
    CHECK(run() == 0 && !read_maps(0) && mappings <= (size_t)few_mappings / 2 + 4 && moved_pages(0, PAGES) > 0);
  } else if (!strcmp(mode, "sleep")) {
    swap(2, 200, 3000);
    between_stops = 50000;
    int st;
    double worst = worst_nap(begin(), &st);
    CHECK(WIFEXITED(st) && !WEXITSTATUS(st) && moved_pages(200, 3000) == 2800);
    printf("the longest sleep of 200 ms took %.0f ms\n", worst);
    CHECK(worst < 350);
  } else if (!strcmp(mode, "signals")) {
    swap(0, 0, PAGES);
    between_stops = 20000;
    pid_t child = begin();
    int st, sent = 0;
    while (!waitpid(child, &st, WNOHANG)) {
      kill(getpid(), SIGUSR1);
      for (sent++; signals < sent;) usleep(100);
      usleep(200);
    }
    CHECK(WIFEXITED(st) && !WEXITSTATUS(st) && signals == sent && sent > 100);
    same_as_before();
  } else if (!strcmp(mode, "threads")) {
    pthread_t t;
    pthread_create(&t, NULL, chain, NULL);
    for (int i = 0; i < 10; i++) {
      int ret = run();
      CHECK(ret == 0 || ret == 5 || ret == 1);
      same_as_before();
    }
    static char pid[16];
    snprintf(pid, sizeof pid, "%d", getpid());
    pid_t child = fork();
    if (!child) {
      signal(SIGPIPE, SIG_IGN);
      CHECK(!open_target(pid) && !find_state() && !connect_mover(open(directory, O_RDONLY | O_DIRECTORY)));
      int held = 0, gave_up = 0;
      for (int i = 0; i < 1500; i++) {
        int result = (int)order(DD_MOVE_HOLD, 1000, NULL, 0).result;
        if (result == DD_MOVE_LATER) continue;
        if (result == DD_MOVE_STUCK) {  // on a busy machine; the mover has let go of the process and ended
          gave_up++;
          end_mover();
          CHECK(!connect_mover(open(directory, O_RDONLY | O_DIRECTORY)));
          continue;
        }
        if (result) printf("hold: %d\n", result), _exit(1);
        held++;
        all_stopped();
        order(DD_MOVE_GO, 0, NULL, 0);
        usleep(200);
      }
      printf("held %d times, gave up %d times\n", held, gave_up);
      end_mover();
      exit(held > 100 && gave_up < 50 ? 0 : 1);
    }
    CHECK(end(child) == 0);
    stop_all = 1;
    usleep(100000);
  } else if (!strcmp(mode, "library")) {
    as_library("libcef.so", 2000, 2100);
    as_library("libz.so.1", 2200, 2300);
    as_library("libddsession.so", 2400, 2500);
    as_library("resources.pak", 2600, 2700);
    swap(1, 2000, 2700);
    CHECK(run() == 0);
    CHECK(moved_pages(2000, 2100) == 0 && moved_pages(2200, 2300) == 0);
    CHECK(moved_pages(2400, 2500) == 0 && moved_pages(2600, 2700) == 0);
    CHECK(moved_pages(2100, 2200) == 100);
    for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, value(i)));
  } else if (!strcmp(mode, "limit")) {
    const size_t some = getenv("SLOW") ? 512 : PAGES;
    slow_to_map = getenv("SLOW") ? atoi(getenv("SLOW")) : 0;
    swap(0, 0, some);
    CHECK(run() == 0);
    CHECK(atof(getenv("LIMIT")) < 1 ? moved_pages(0, some) < some : moved_pages(0, some) == some);
    same_as_before();
  } else if (!strcmp(mode, "foreign")) {
    // Wine's server writes like this into the memory of a program. Nothing else writes there, so each write can be read back.
    // The tool takes its time between the comparison and the mapping.
    slow_to_map = 20;
    int *stop = mmap(NULL, PAGE, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    pid_t owner = getpid(), writer = fork();
    if (!writer) {
      uint64_t last[PAGES] = {0}, wrote = 0, lost = 0, state = 1;
      const int raw = getenv("UNLOCKED") != NULL;
      while (!*stop) {
        state = state * 6364136223846793005ULL + 1442695040888963407ULL;
        size_t page = (state >> 40) % PAGES;
        uint64_t value = state, there;
        struct iovec from = {&value, 8}, into = {region + page * PAGE + 64, 8}, back = {&there, 8};
        if (last[page] && (process_vm_readv(owner, &back, 1, &into, 1, 0) != 8 || there != last[page])) lost++;
        ssize_t n = raw ? syscall(SYS_process_vm_writev, owner, &from, 1, &into, 1, 0) : process_vm_writev(owner, &from, 1, &into, 1, 0);
        if (n == 8) last[page] = value, wrote++;
        usleep(3000);
      }
      for (size_t page = 0; page < PAGES; page++) {
        uint64_t there = 0;
        struct iovec into = {region + page * PAGE + 64, 8}, back = {&there, 8};
        if (last[page] && (process_vm_readv(owner, &back, 1, &into, 1, 0) != 8 || there != last[page])) lost++;
      }
      printf("%llu writes, %llu of them lost\n", (unsigned long long)wrote, (unsigned long long)lost);
      exit(wrote > 50 ? 0 : 1);
    }
    swap(0, 0, PAGES);
    for (int i = 0; i < 2; i++) {
      CHECK(run() == 0);
      CHECK(!mprotect(region, PAGES * PAGE, PROT_READ | PROT_WRITE));
    }
    *stop = 1;
    CHECK(end(writer) == 0);
    CHECK(moved_pages(0, PAGES) > 0);
  } else if (!strcmp(mode, "refused")) {
    // A write that cannot take part in the lock is not made.
    char path[512];
    snprintf(path, sizeof path, "%s/tmp/.dd-zram.move", getenv("DDNATV_ROOT"));
    uint64_t *word = mmap(NULL, PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0), value = 7;
    struct iovec from = {&value, 8}, into = {word, 8};
    int held = open(path, O_RDONLY | O_CLOEXEC);
    CHECK(held >= 0 && !flock(held, LOCK_EX));
    struct timespec a, b;
    clock_gettime(CLOCK_MONOTONIC, &a);
    CHECK(process_vm_writev(getpid(), &from, 1, &into, 1, 0) == -1 && errno == EAGAIN && !*word);
    clock_gettime(CLOCK_MONOTONIC, &b);
    CHECK(b.tv_sec - a.tv_sec >= 1 && b.tv_sec - a.tv_sec < 10);
    close(held);
    struct rlimit was, none;
    CHECK(!getrlimit(RLIMIT_NOFILE, &was));
    none = was, none.rlim_cur = 0;
    CHECK(!setrlimit(RLIMIT_NOFILE, &none));
    CHECK(process_vm_writev(getpid(), &from, 1, &into, 1, 0) == -1 && errno == EMFILE && !*word);
    CHECK(!setrlimit(RLIMIT_NOFILE, &was));
    CHECK(process_vm_writev(getpid(), &from, 1, &into, 1, 0) == 8 && *word == 7);
    CHECK(!unlink(path));
    value = 8;
    CHECK(process_vm_writev(getpid(), &from, 1, &into, 1, 0) == 8 && *word == 8);
  } else if (!strcmp(mode, "late")) {
    // The program takes new memory all the time, so what the mover gave back is in use again when the tool goes on.
    enum { BLOCKS = 20000 };
    static uint8_t *block[BLOCKS];
    late = 1;
    pid_t child = begin();
    int st, wrong = 0, blocks = 0;
    while (!waitpid(child, &st, WNOHANG)) {
      if (blocks < BLOCKS) {
        block[blocks] = mmap(NULL, PAGE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        memset(block[blocks++], 0xaa, PAGE);
      }
      usleep(100);
    }
    for (int i = 0; i < blocks; i++)
      for (size_t k = 0; k < PAGE; k++) wrong += block[i][k] != 0xaa;
    printf("%d bytes of the program were written over\n", wrong);
    CHECK(!wrong && WIFEXITED(st) && WEXITSTATUS(st) == 1 && all_quiet());
    untouched();
  } else if (!strcmp(mode, "publish")) {
    static char pid[16], stack[65536] __attribute__((aligned(16)));
    snprintf(pid, sizeof pid, "%d", getpid());
    seen = mmap(NULL, PAGE, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    seen->step = 1;
    pid_t watcher = clone(look_on, stack + sizeof stack, CLONE_VM | SIGCHLD, NULL);
    CHECK(watcher > 0);
    pid_t child = fork();
    if (!child) {
      signal(SIGPIPE, SIG_IGN);
      CHECK(!open_target(pid) && !find_state() && !connect_mover(open(directory, O_RDONLY | O_DIRECTORY)));
      int64_t result;
      while ((result = order(DD_MOVE_HOLD, 1000, NULL, 0).result) == DD_MOVE_LATER) usleep(1000);
      CHECK(!result);
      const uint32_t one = 1;
      for (int i = 0; i < TABLES; i++) {
        static const uint8_t none[PAGE];
        CHECK(!peek(state_at + offsetof(struct dd_spill_state, table), &seen->old, 8));
        if (i == 1) seen->first = seen->old;
        CHECK(!poke(state_at + offsetof(struct dd_spill_state, moves), &one, sizeof one));
        __atomic_fetch_add(&seen->step, 1, __ATOMIC_SEQ_CST);
        CHECK(!use_table(none, sizeof none));
        __atomic_fetch_add(&seen->step, 1, __ATOMIC_SEQ_CST);
      }
      order(DD_MOVE_GO, 0, NULL, 0);
      end_mover();
      exit(0);
    }
    int code = end(child);
    seen->stop = 1;
    CHECK(waitpid(watcher, NULL, 0) == watcher);
    printf("%u times without a table or a list, %u times with the old ones\n", seen->wrong, seen->before);
    CHECK(code == 0 && !seen->wrong && seen->before && !net->moves && !unmapped(net->table));
    CHECK(seen->first && unmapped(seen->first) && unmapped(seen->old));
    // A tool that sends half a table and falls silent, ends, or goes on a byte at a time.
    uint64_t table = net->table;
    size_t size = 0;
    for (int i = 0; i < 6; i++) {
      if (!(child = fork())) {
        signal(SIGPIPE, SIG_IGN);
        CHECK(!open_target(pid) && !find_state() && !connect_mover(open(directory, O_RDONLY | O_DIRECTORY)));
        while (order(DD_MOVE_HOLD, 1000, NULL, 0).result == DD_MOVE_LATER) usleep(1000);
        static const uint8_t half[64 * PAGE];
        const struct dd_move_order head = {DD_MOVE_TABLE, 0, 2 * sizeof half};
        CHECK(!send_all(&head, sizeof head) && !send_all(half, sizeof half));
        if (i % 2) sleep(1 + DD_MOVE_HOLD_MS / 1000);
        for (int k = 0; i >= 4 && k < DD_MOVE_HOLD_MS / 100 + 30 && !send_all(half, 1); k++) usleep(100000);
        exit(0);
      }
      int st;
      CHECK(worst_nap(child, &st) < DD_MOVE_HOLD_MS + 1200 && WIFEXITED(st) && !WEXITSTATUS(st) && all_quiet());
      CHECK(net->table == table && (!size || mapped_now() == size));
      size = mapped_now();
    }
  } else if (!strcmp(mode, "writers")) {
    counters = (uint64_t *)region;
    memset(region, 0, PAGES * PAGE);
    swap(0, 0, PAGES);
    pthread_t t;
    pthread_create(&t, NULL, writer, NULL);
    for (int i = 0; i < 5; i++) CHECK(run() == 0);
    stop_all = 1;
    pthread_join(t, NULL);
  } else if (!strcmp(mode, "tool-killed") || !strcmp(mode, "mover-killed")) {
    int by_tool = mode[0] == 't', died = 0;
    CHECK(run() == 0);  // the first time takes longer
    size_t most = 0;
    srand(1);
    for (int i = 0; i < 60; i++) {
      swap(0, 0, PAGES);
      pid_t child = begin(), victim = child;
      if (!by_tool)
        for (int k = 0; k < 1000 && !(victim = mover_now()); k++) {}
      usleep((useconds_t)(rand() % 40000));
      if (victim && !kill(victim, SIGKILL)) died++;
      int st;
      while (waitpid(child, &st, 0) != child) {}
      CHECK(by_tool || WIFEXITED(st));
      CHECK(all_quiet());
      same_as_before();
      size_t moved = moved_pages(0, PAGES);
      if (moved > most) most = moved;
      CHECK(!madvise(region, PAGES * PAGE, MADV_DONTNEED) && moved_pages(0, PAGES) == 0);
      for (size_t k = 0; k < PAGES; k++) CHECK(holds(k, 0));
      for (size_t k = 0; k < PAGES; k++) memset(region + k * PAGE, value(k), PAGE);
    }
    printf("killed %d times, moved %zu pages at most\n", died, most);
    CHECK(died > 30 && most > 0);
    CHECK(run() == 0 && moved_pages(0, PAGES) == PAGES);
  } else if (!strcmp(mode, "armstop")) {
    // The stop that only arms the mover is answered with LATER, and says how long it lasted.
    static char pid[16];
    snprintf(pid, sizeof pid, "%d", getpid());
    pid_t child = fork();
    if (!child) {
      signal(SIGPIPE, SIG_IGN);
      CHECK(!open_target(pid) && !find_state() && !connect_mover(open(directory, O_RDONLY | O_DIRECTORY)));
      struct dd_move_answer h = order(DD_MOVE_HOLD, 1000, NULL, 0);
      CHECK(h.result == DD_MOVE_LATER && h.value > 0);
      _exit(0);
    }
    int st;
    CHECK(waitpid(child, &st, 0) == child && WIFEXITED(st) && !WEXITSTATUS(st));
  } else if (!strcmp(mode, "stuck")) {
    // A thread that has called vfork() cannot be stopped before its child is done.
    net->busy = 1;
    pid_t child = begin();
    while (!mover_now()) {}
    if (!vfork()) {
      struct timespec nap = {4, 0};
      syscall(SYS_nanosleep, &nap, NULL);
      _exit(0);
    }
    CHECK(end(child) == 5 && !mover_now());
    untouched();
    net->busy = 0;
    CHECK(run() == 0);
    all_moved();
  } else if (!strcmp(mode, "silent")) {
    // A tool that holds the threads and does not go on.
    static char pid[16];
    snprintf(pid, sizeof pid, "%d", getpid());
    CHECK(run() == 0);
    int st;
    pid_t child = fork();
    if (!child) {
      signal(SIGPIPE, SIG_IGN);
      int out = open(directory, O_RDONLY | O_DIRECTORY);
      CHECK(!open_target(pid) && !find_state() && !connect_mover(out));
      CHECK(!order(DD_MOVE_HOLD, LONGEST_WAIT, NULL, 0).result);
      sleep(2 + DD_MOVE_HOLD_MS / 1000);
      CHECK(order(DD_MOVE_GO, 0, NULL, 0).result == -EPIPE);
      printf("held for %.0f ms\n", let_go);
      CHECK(let_go >= DD_MOVE_HOLD_MS && let_go < DD_MOVE_HOLD_MS + 1500);
      // The stop the mover ended counts like any other.
      struct stops seen = {0};
      stopped_at_go(&seen, (struct dd_move_answer){-EPIPE, 0});
      CHECK(seen.count == 1 && seen.longest >= DD_MOVE_HOLD_MS);
      exit(0);
    }
    double worst = worst_nap(child, &st);
    CHECK(worst < DD_MOVE_HOLD_MS + 1200 && WIFEXITED(st) && !WEXITSTATUS(st));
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
    state_at = 1;
    CHECK(find_symbols((uint64_t)header) == -1);
    header->e_machine = MACHINE;
    CHECK(find_symbols((uint64_t)header) == 0);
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
  return end(child);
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
  while (!__atomic_load_n(&stop_all, __ATOMIC_SEQ_CST)) {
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
  prepare();
  memset(swapped, 0, sizeof swapped);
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
  same_as_before();
  CHECK(moved_pages(0, 1500) && !madvise(region + 100 * PAGE, 3000 * PAGE, MADV_DONTNEED));
  for (size_t i = 0; i < PAGES; i++) CHECK(holds(i, i >= 100 && i < 3100 ? 0 : value(i)));
  stop_all = 1;
  for (int i = 0; i < 3; i++) pthread_join(t[i], NULL);
  if (!lone) pthread_join(idling, NULL);  // a thread that ends gives its stack back with madvise(), which counts in busy
  if (net->busy || !net->discarded) printf("busy %u, given back %llu, zeroed %llu, lookups %llu, moves %u, status %d", net->busy, (unsigned long long)net->discarded, (unsigned long long)net->zeroed, (unsigned long long)net->lookups, net->moves, net->status);
  CHECK(!net->busy && net->discarded);
  return 0;
}

// A session loaded from a save runs under a filter that traps each read of the monotonic clock without a mark
// (tools/nativeguest/hook/clockshift.c, arm64 only). A program with every signal blocked dies of it.
static void on_trap(int sig, siginfo_t *info, void *context) {
  ucontext_t *uc = context;
#if defined(__aarch64__)
  uc->uc_mcontext.regs[0] = (unsigned long long)syscall(SYS_clock_gettime, uc->uc_mcontext.regs[0], uc->uc_mcontext.regs[1], 0, 0, 0,
                                                        0x000044c55ca1ab1eULL);
#else
  uc->uc_mcontext.gregs[REG_RAX] = syscall(SYS_clock_gettime, uc->uc_mcontext.gregs[REG_RDI], uc->uc_mcontext.gregs[REG_RSI], 0, 0, 0,
                                           0x000044c55ca1ab1eULL);
#endif
}

static void as_loaded(char **argv) {
  const char *how = getenv("LOADED");
  if (!how) return;
  struct sigaction act = {.sa_sigaction = on_trap, .sa_flags = SA_SIGINFO | SA_RESTART};
  sigaction(SIGSYS, &act, NULL);
  if (!strcmp(how, "started")) return;
  struct sock_filter f[] = {
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
      BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_clock_gettime, 0, 5),
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args)),
      BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, CLOCK_MONOTONIC, 0, 3),
      BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args) + 8 * 5),
      BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0x5ca1ab1e, 1, 0),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
      BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
  };
  struct sock_fprog program = {sizeof f / sizeof *f, f};
  if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) || prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program)) exit(77);
  if (!strcmp(how, "start")) {
    // started after the load: the filter was there first
    setenv("LOADED", "started", 1);
    execv("/proc/self/exe", argv);
    exit(78);
  }
  int (*restored)(void) = (int (*)(void))dlsym(RTLD_DEFAULT, "dd_zram_restored");
  if (restored) restored();
}

int main(int argc, char **argv) {
  setvbuf(stdout, NULL, _IONBF, 0);
  if (argc < 3) return 2;
  as_loaded(argv);
  // another copy of the library, mapped below the program's own as a restorer's is
  const char *second = getenv("SECOND");
  if (second && !dlopen(second, RTLD_NOW)) return 79;
  const char *mode = argv[1];
  directory = argv[argc - 1];
  snprintf(end_file, sizeof end_file, "%s/end", directory);
  if (!strcmp(mode, "find")) return find();
  if (!strcmp(mode, "guards")) return guards();
  if (!strcmp(mode, "table")) return table_test();
  if (!strcmp(mode, "whole")) return argc == 4 ? whole(argv[2]) : 2;
  return on_itself(mode);
}
