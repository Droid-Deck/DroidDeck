// ddsnap: checkpoint a running guest process to a directory and restore it into a new process.
// arm64 only. Runs without CONFIG_CHECKPOINT_RESTORE: threads are recreated with rt_sigreturn frames,
// and pids, pointer authentication keys and the vdso address are whatever the new process gets.
#define _GNU_SOURCE
#include <asm/ptrace.h>
#include <asm/sigcontext.h>
#include <dirent.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <ucontext.h>
#include <unistd.h>

#define SNAP_MAGIC 0x31706e7364644444ULL  // "DDdsnp1"
#define MAX_THREADS 1024
#define MAX_VMAS 65536
#define MAX_FDS 4096
#define PATH_LEN 512
#define CHUNK (8UL << 20)
#define PM_PRESENT (1ULL << 63)
#define PM_SWAPPED (1ULL << 62)
#define PM_FILE (1ULL << 61)

enum vma_kind { VMA_ANON, VMA_FILE_PRIVATE, VMA_FILE_SHARED, VMA_SHARED_COPY, VMA_VDSO, VMA_VVAR, VMA_SKIP };
enum fd_kind { FD_FILE, FD_PIPE_R, FD_PIPE_W, FD_NULL };

struct snap_thread {
  int32_t tid;
  int32_t main;
  struct user_pt_regs regs;
  struct user_fpsimd_state fp;
  uint64_t tls;
  uint64_t sigmask;
  uint64_t robust_head;
  uint64_t robust_len;
  uint64_t ctid;  // where the thread's own tid lives (glibc's pd->tid), 0 if unknown
  stack_t altstack;
  char comm[16];
};

struct snap_sigaction {
  uint64_t handler, flags, restorer, mask;
};

struct snap_vma {
  uint64_t start, end, offset;
  uint32_t prot, kind, growsdown, pad;
  uint64_t data_off;  // first page record in the data file
  uint64_t pages;     // page records for this vma
  char path[PATH_LEN];
};

struct snap_page_run {
  uint64_t addr, len, data_off;
};

struct snap_fd {
  int32_t fd, kind;
  int32_t flags, pair;  // pair: index of the other end of a pipe in this table, -1 if none
  int64_t pos;
  char path[PATH_LEN];
};

struct snap_header {
  uint64_t magic;
  int32_t pid, nthreads, nvmas, nfds, nruns;
  int32_t umask_value;
  uint32_t limits_read, pad0;
  uint64_t brk_start, brk;
  struct snap_sigaction act[65];
  struct rlimit limits[RLIM_NLIMITS];
  char cwd[PATH_LEN];
  char exe[PATH_LEN];
};

static struct snap_header hdr;
static struct snap_thread threads[MAX_THREADS];
static struct snap_vma *vmas;
static struct snap_page_run *runs;
static size_t nruns_cap;
static struct snap_fd fds[MAX_FDS];

#define TRACE_FD 4095

// The guest's preloads interpose libc's syscall(); the restore closes the descriptors they rely on.
long rsys(long n, long a, long b, long c, long d, long e, long f);
__asm__(".text\n"
        ".global rsys\n"
        ".type rsys, %function\n"
        "rsys:\n"
        "  mov x8, x0\n"
        "  mov x0, x1\n"
        "  mov x1, x2\n"
        "  mov x2, x3\n"
        "  mov x3, x4\n"
        "  mov x4, x5\n"
        "  mov x5, x6\n"
        "  svc #0\n"
        "  ret\n"
        ".size rsys, . - rsys\n");
#define RS(n, ...) rsys_n((long)(n), __VA_ARGS__)
#define rsys_n(n, ...) rsys_pick(n, __VA_ARGS__, 0, 0, 0, 0, 0, 0)
#define rsys_pick(n, a, b, c, d, e, f, ...) rsys(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
#define syscall(n, ...) RS(n, __VA_ARGS__)

static void die(const char *fmt, ...) {
  char line[512];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(line, sizeof(line) - 1, fmt, ap);
  va_end(ap);
  if (n < 0) n = 0;
  if (n > (int)sizeof(line) - 2) n = (int)sizeof(line) - 2;
  line[n++] = '\n';
  syscall(SYS_write, 2, "ddsnap: ", 8);
  syscall(SYS_write, 2, line, (size_t)n);
  syscall(SYS_write, TRACE_FD, line, (size_t)n);
  _exit(1);
}

static int verbose = -1;

// Writes with raw calls to a descriptor the restore keeps, so it still works after the fds move.
static void say(const char *fmt, ...) {
  if (verbose < 0) verbose = getenv("DDSNAP_VERBOSE") != NULL;
  if (!verbose) return;
  char line[512];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(line, sizeof(line) - 1, fmt, ap);
  va_end(ap);
  if (n < 0) return;
  if (n > (int)sizeof(line) - 2) n = (int)sizeof(line) - 2;
  line[n++] = '\n';
  int fd = (int)syscall(SYS_fcntl, TRACE_FD, F_GETFD) >= 0 ? TRACE_FD : 2;
  syscall(SYS_write, fd, line, (size_t)n);
}

static void write_all(int fd, const void *buf, size_t len) {
  const char *p = buf;
  while (len > 0) {
    ssize_t n = write(fd, p, len);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) die("write: %s", strerror(errno));
    p += n;
    len -= (size_t)n;
  }
}

static void read_all(int fd, void *buf, size_t len, off_t off) {
  char *p = buf;
  while (len > 0) {
    ssize_t n = pread(fd, p, len, off);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) die("read at %lld: %s", (long long)off, n < 0 ? strerror(errno) : "short file");
    p += n;
    off += n;
    len -= (size_t)n;
  }
}

/* ---------------------------------------------------------------- dump */

// The native guest hook rewrites the links libc reads back into guest paths; the restore opens host paths.
static ssize_t host_readlink(const char *path, char *buf, size_t len) {
  return (ssize_t)syscall(SYS_readlinkat, AT_FDCWD, path, buf, len);
}

static pid_t target;
static uint64_t svc_addr;

static int regs_get(pid_t tid, int type, void *buf, size_t len) {
  struct iovec iov = {buf, len};
  return (int)ptrace(PTRACE_GETREGSET, tid, (void *)(long)type, &iov);
}

static int regs_set(pid_t tid, int type, void *buf, size_t len) {
  struct iovec iov = {buf, len};
  return (int)ptrace(PTRACE_SETREGSET, tid, (void *)(long)type, &iov);
}

static int mem_fd = -1;

static long peek_mem(uint64_t addr, void *buf, size_t len) {
  return pread(mem_fd, buf, len, (off_t)addr);
}

// Runs one system call in a stopped thread and puts its registers back.
static long inject(pid_t tid, long nr, long a0, long a1, long a2, long a3) {
  struct user_pt_regs saved, regs;
  if (regs_get(tid, NT_PRSTATUS, &saved, sizeof(saved)) != 0) die("regs of %d: %s", tid, strerror(errno));
  regs = saved;
  regs.pc = svc_addr;
  regs.regs[8] = (uint64_t)nr;
  regs.regs[0] = (uint64_t)a0;
  regs.regs[1] = (uint64_t)a1;
  regs.regs[2] = (uint64_t)a2;
  regs.regs[3] = (uint64_t)a3;
  if (regs_set(tid, NT_PRSTATUS, &regs, sizeof(regs)) != 0) die("set regs of %d: %s", tid, strerror(errno));
  if (ptrace(PTRACE_SINGLESTEP, tid, 0, 0) != 0) die("step %d: %s", tid, strerror(errno));
  int status;
  if (waitpid(tid, &status, __WALL) != tid) die("wait %d: %s", tid, strerror(errno));
  if (!WIFSTOPPED(status)) die("thread %d left during a call", tid);
  if (regs_get(tid, NT_PRSTATUS, &regs, sizeof(regs)) != 0) die("regs of %d: %s", tid, strerror(errno));
  if (regs_set(tid, NT_PRSTATUS, &saved, sizeof(saved)) != 0) die("restore regs of %d: %s", tid, strerror(errno));
  return (long)regs.regs[0];
}

static int seized_count;
static pid_t seized[MAX_THREADS];

static int seized_has(pid_t tid) {
  for (int i = 0; i < seized_count; i++)
    if (seized[i] == tid) return 1;
  return 0;
}

static int seize_new(void) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/task", target);
  DIR *d = opendir(path);
  if (!d) die("open %s: %s", path, strerror(errno));
  int added = 0;
  struct dirent *e;
  while ((e = readdir(d))) {
    pid_t tid = (pid_t)atoi(e->d_name);
    if (tid <= 0 || seized_has(tid)) continue;
    if (seized_count == MAX_THREADS) die("too many threads");
    if (ptrace(PTRACE_SEIZE, tid, 0, 0) != 0) {
      if (errno == ESRCH) continue;
      die("seize %d: %s", tid, strerror(errno));
    }
    if (ptrace(PTRACE_INTERRUPT, tid, 0, 0) != 0) die("interrupt %d: %s", tid, strerror(errno));
    int status;
    if (waitpid(tid, &status, __WALL) != tid) die("wait %d: %s", tid, strerror(errno));
    seized[seized_count++] = tid;
    added++;
  }
  closedir(d);
  return added;
}

static void find_svc(void) {
  char path[64], line[1024];
  snprintf(path, sizeof(path), "/proc/%d/maps", target);
  FILE *f = fopen(path, "r");
  if (!f) die("open %s", path);
  uint32_t buf[4096];
  while (!svc_addr && fgets(line, sizeof(line), f)) {
    uint64_t s, e;
    char perms[8];
    if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s", &s, &e, perms) != 3 || perms[2] != 'x') continue;
    for (uint64_t a = s; a < e && !svc_addr; a += sizeof(buf)) {
      size_t len = e - a < sizeof(buf) ? e - a : sizeof(buf);
      if (peek_mem(a, buf, len) != (long)len) break;
      for (size_t i = 0; i < len / 4; i++)
        if (buf[i] == 0xd4000001) {
          svc_addr = a + i * 4;
          break;
        }
    }
  }
  fclose(f);
  if (!svc_addr) die("no svc instruction in %d", target);
}

static uint64_t status_hex(pid_t tid, const char *key) {
  char path[64], line[256];
  snprintf(path, sizeof(path), "/proc/%d/task/%d/status", target, tid);
  FILE *f = fopen(path, "r");
  uint64_t v = 0;
  while (f && fgets(line, sizeof(line), f))
    if (!strncmp(line, key, strlen(key))) v = strtoull(line + strlen(key), NULL, 16);
  if (f) fclose(f);
  return v;
}

// glibc keeps the thread's tid a few words before its robust list head in struct pthread.
// glibc's struct pthread sits just below the thread pointer and holds the thread's tid; the kernel clears
// that word when the thread exits. Its distance from the thread pointer is the one at which every thread's
// own tid is found.
#define CTID_WINDOW 4096

static void assign_ctids(void) {
  static int32_t words[MAX_THREADS][CTID_WINDOW / 4];
  int usable[MAX_THREADS];
  for (int t = 0; t < hdr.nthreads; t++)
    usable[t] = threads[t].tls > CTID_WINDOW &&
                peek_mem(threads[t].tls - CTID_WINDOW, words[t], CTID_WINDOW) == (long)CTID_WINDOW;
  int found = -1;
  for (int i = CTID_WINDOW / 4 - 1; i >= 0 && found < 0; i--) {
    int all = 1, any = 0;
    for (int t = 0; t < hdr.nthreads && all; t++) {
      if (!usable[t]) continue;
      any = 1;
      if (words[t][i] != threads[t].tid) all = 0;
    }
    if (all && any) found = i;
  }
  if (found < 0) return;
  uint64_t delta = CTID_WINDOW - (uint64_t)found * 4;
  for (int t = 0; t < hdr.nthreads; t++)
    if (usable[t]) threads[t].ctid = threads[t].tls - delta;
  say("tid word sits %llu bytes below the thread pointer", (unsigned long long)delta);
}

static void dump_threads(void) {
  hdr.nthreads = 0;
  for (int i = 0; i < seized_count; i++) {
    pid_t tid = seized[i];
    struct snap_thread *t = &threads[hdr.nthreads++];
    memset(t, 0, sizeof(*t));
    t->tid = tid;
    t->main = tid == target;
    if (regs_get(tid, NT_PRSTATUS, &t->regs, sizeof(t->regs)) != 0) die("regs %d", tid);
    if (regs_get(tid, NT_PRFPREG, &t->fp, sizeof(t->fp)) != 0) die("fp regs %d", tid);
    if (regs_get(tid, NT_ARM_TLS, &t->tls, sizeof(t->tls)) != 0) die("tls %d", tid);
    t->sigmask = status_hex(tid, "SigBlk:");
    struct robust_list_head *head = NULL;
    size_t len = 0;
    if (syscall(SYS_get_robust_list, tid, &head, &len) == 0) {
      t->robust_head = (uint64_t)head;
      t->robust_len = len;
    }
    uint64_t scratch = (t->regs.sp - 512) & ~15ULL;
    if (inject(tid, SYS_sigaltstack, 0, (long)scratch, 0, 0) == 0) peek_mem(scratch, &t->altstack, sizeof(t->altstack));
    else t->altstack.ss_flags = SS_DISABLE;
    char path[96];
    snprintf(path, sizeof(path), "/proc/%d/task/%d/comm", target, tid);
    int fd = open(path, O_RDONLY);
    if (fd >= 0) {
      ssize_t n = read(fd, t->comm, sizeof(t->comm) - 1);
      if (n > 0 && t->comm[n - 1] == '\n') t->comm[n - 1] = 0;
      close(fd);
    }
    say("thread %d pc=%llx sp=%llx tls=%llx robust=%llx ctid=%llx", tid, (unsigned long long)t->regs.pc,
        (unsigned long long)t->regs.sp, (unsigned long long)t->tls, (unsigned long long)t->robust_head,
        (unsigned long long)t->ctid);
  }
}

static void dump_process(void) {
  struct user_pt_regs regs;
  regs_get(target, NT_PRSTATUS, &regs, sizeof(regs));
  uint64_t scratch = (regs.sp - 1024) & ~15ULL;
  for (int sig = 1; sig <= 64; sig++) {
    if (sig == SIGKILL || sig == SIGSTOP) continue;
    if (inject(target, SYS_rt_sigaction, sig, 0, (long)scratch, 8) == 0)
      peek_mem(scratch, &hdr.act[sig], sizeof(hdr.act[sig]));
  }
  hdr.brk = (uint64_t)inject(target, SYS_brk, 0, 0, 0, 0);
  char path[64], buf[4096];
  snprintf(path, sizeof(path), "/proc/%d/stat", target);
  int fd = open(path, O_RDONLY);
  ssize_t n = fd >= 0 ? read(fd, buf, sizeof(buf) - 1) : -1;
  if (fd >= 0) close(fd);
  if (n > 0) {
    buf[n] = 0;
    char *p = strrchr(buf, ')');
    // fields after the command: state is field 3; start_brk is field 47
    for (int field = 2; p && field < 47; field++) p = strchr(p + 1, ' ');
    if (p) hdr.brk_start = strtoull(p + 1, NULL, 10);
  }
  snprintf(path, sizeof(path), "/proc/%d/cwd", target);
  ssize_t c = host_readlink(path, hdr.cwd, sizeof(hdr.cwd) - 1);
  hdr.cwd[c > 0 ? c : 0] = 0;
  snprintf(path, sizeof(path), "/proc/%d/exe", target);
  c = host_readlink(path, hdr.exe, sizeof(hdr.exe) - 1);
  hdr.exe[c > 0 ? c : 0] = 0;
  for (int r = 0; r < RLIM_NLIMITS; r++)
    if (syscall(SYS_prlimit64, target, r, NULL, &hdr.limits[r]) == 0) hdr.limits_read |= 1u << r;
  say("limits read: %x", hdr.limits_read);
  hdr.umask_value = (int)status_hex(target, "Umask:");
}

static int add_run(uint64_t addr, uint64_t len, uint64_t off) {
  if ((size_t)hdr.nruns == nruns_cap) {
    nruns_cap = nruns_cap ? nruns_cap * 2 : 4096;
    runs = realloc(runs, nruns_cap * sizeof(*runs));
    if (!runs) die("out of memory");
  }
  runs[hdr.nruns++] = (struct snap_page_run){addr, len, off};
  return hdr.nruns - 1;
}

static void dump_memory(int data) {
  char path[64], line[1024 + PATH_LEN];
  snprintf(path, sizeof(path), "/proc/%d/maps", target);
  FILE *f = fopen(path, "r");
  snprintf(path, sizeof(path), "/proc/%d/pagemap", target);
  int pagemap = open(path, O_RDONLY);
  if (!f || pagemap < 0) die("maps or pagemap of %d", target);
  long page = sysconf(_SC_PAGESIZE);
  uint64_t entries[512];
  char *buf = malloc(CHUNK);
  uint64_t off = 0;
  while (fgets(line, sizeof(line), f)) {
    if (hdr.nvmas == MAX_VMAS) die("too many mappings");
    struct snap_vma *v = &vmas[hdr.nvmas];
    memset(v, 0, sizeof(*v));
    char perms[8], dev[16];
    unsigned long long ino;
    int name = 0;
    if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %" SCNx64 " %15s %llu %n", &v->start, &v->end, perms, &v->offset, dev, &ino,
               &name) < 6)
      continue;
    char *p = line + name;
    p[strcspn(p, "\n")] = 0;
    snprintf(v->path, sizeof(v->path), "%s", p);
    v->prot = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0) | (perms[2] == 'x' ? PROT_EXEC : 0);
    int shared = perms[3] == 's';
    int file = v->path[0] == '/' && ino != 0 && !strstr(v->path, " (deleted)") && strncmp(v->path, "/memfd:", 7) &&
               strncmp(v->path, "/dev/", 5);
    if (!strcmp(v->path, "[vdso]")) v->kind = VMA_VDSO;
    else if (!strcmp(v->path, "[vvar]")) v->kind = VMA_VVAR;
    else if (!strncmp(v->path, "/dev/", 5) && strncmp(v->path, "/dev/shm/", 9) && strncmp(v->path, "/dev/zero", 9)) v->kind = VMA_SKIP;
    else if (file && shared) v->kind = VMA_FILE_SHARED;
    else if (file) v->kind = VMA_FILE_PRIVATE;
    else if (shared) v->kind = VMA_SHARED_COPY;
    else v->kind = VMA_ANON;
    v->growsdown = !strcmp(v->path, "[stack]");
    v->data_off = (uint64_t)hdr.nruns;
    if (v->kind == VMA_ANON || v->kind == VMA_FILE_PRIVATE || v->kind == VMA_SHARED_COPY) {
      for (uint64_t a = v->start; a < v->end;) {
        uint64_t count = (v->end - a) / (uint64_t)page;
        if (count > 512) count = 512;
        if (pread(pagemap, entries, count * 8, (off_t)(a / (uint64_t)page * 8)) != (ssize_t)(count * 8)) die("pagemap");
        for (uint64_t i = 0; i < count;) {
          int want;
          if (v->kind == VMA_SHARED_COPY) want = 1;
          else if (v->kind == VMA_ANON) want = (entries[i] & (PM_PRESENT | PM_SWAPPED)) != 0;
          else want = (entries[i] & PM_SWAPPED) || ((entries[i] & PM_PRESENT) && !(entries[i] & PM_FILE));
          if (!want) {
            i++;
            continue;
          }
          uint64_t j = i;
          while (j < count) {
            int w2 = v->kind == VMA_SHARED_COPY ? 1
                     : v->kind == VMA_ANON     ? (entries[j] & (PM_PRESENT | PM_SWAPPED)) != 0
                                               : ((entries[j] & PM_SWAPPED) || ((entries[j] & PM_PRESENT) && !(entries[j] & PM_FILE)));
            if (!w2) break;
            j++;
          }
          uint64_t from = a + i * (uint64_t)page, len = (j - i) * (uint64_t)page;
          add_run(from, len, off);
          v->pages += j - i;
          for (uint64_t done = 0; done < len;) {
            size_t step = len - done > CHUNK ? CHUNK : len - done;
            if (!(v->prot & PROT_READ) || peek_mem(from + done, buf, step) != (long)step) memset(buf, 0, step);
            write_all(data, buf, step);
            done += step;
          }
          off += len;
          i = j;
        }
        a += count * (uint64_t)page;
      }
    }
    v->pages = (uint64_t)hdr.nruns - v->data_off;
    hdr.nvmas++;
  }
  free(buf);
  close(pagemap);
  fclose(f);
}

static void dump_fds(void) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/fd", target);
  DIR *d = opendir(path);
  if (!d) die("open %s", path);
  struct dirent *e;
  hdr.nfds = 0;
  while ((e = readdir(d))) {
    if (e->d_name[0] == '.') continue;
    if (hdr.nfds == MAX_FDS) die("too many fds");
    struct snap_fd *s = &fds[hdr.nfds];
    memset(s, 0, sizeof(*s));
    s->fd = atoi(e->d_name);
    s->pair = -1;
    char link[96], info[512];
    snprintf(link, sizeof(link), "/proc/%d/fd/%d", target, s->fd);
    ssize_t n = host_readlink(link, s->path, sizeof(s->path) - 1);
    s->path[n > 0 ? n : 0] = 0;
    snprintf(link, sizeof(link), "/proc/%d/fdinfo/%d", target, s->fd);
    int fi = open(link, O_RDONLY);
    n = fi >= 0 ? read(fi, info, sizeof(info) - 1) : -1;
    if (fi >= 0) close(fi);
    info[n > 0 ? n : 0] = 0;
    char *p;
    if ((p = strstr(info, "pos:"))) s->pos = strtoll(p + 4, NULL, 10);
    if ((p = strstr(info, "flags:"))) s->flags = (int)strtol(p + 6, NULL, 8);
    if (!strncmp(s->path, "pipe:", 5)) s->kind = (s->flags & O_ACCMODE) == O_WRONLY ? FD_PIPE_W : FD_PIPE_R;
    else if (s->path[0] == '/' && !strstr(s->path, " (deleted)")) s->kind = FD_FILE;
    else s->kind = FD_NULL;
    hdr.nfds++;
  }
  closedir(d);
  for (int i = 0; i < hdr.nfds; i++)
    for (int j = 0; j < hdr.nfds; j++)
      if (i != j && fds[i].kind == FD_PIPE_R && fds[j].kind == FD_PIPE_W && !strcmp(fds[i].path, fds[j].path)) {
        fds[i].pair = j;
        fds[j].pair = i;
      }
}

static int cmd_dump(pid_t pid, const char *dir, int kill_after) {
  target = pid;
  vmas = calloc(MAX_VMAS, sizeof(*vmas));
  if (!vmas) die("out of memory");
  if (mkdir(dir, 0700) != 0 && errno != EEXIST) die("mkdir %s: %s", dir, strerror(errno));
  while (seize_new() > 0) {
  }
  char path[PATH_LEN + 32];
  snprintf(path, sizeof(path), "/proc/%d/mem", target);
  mem_fd = open(path, O_RDWR);
  if (mem_fd < 0) die("open %s: %s", path, strerror(errno));
  find_svc();
  hdr.magic = SNAP_MAGIC;
  hdr.pid = target;
  dump_threads();
  assign_ctids();
  dump_process();
  dump_fds();
  snprintf(path, sizeof(path), "%s/pages", dir);
  int data = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
  if (data < 0) die("create %s: %s", path, strerror(errno));
  dump_memory(data);
  close(data);
  snprintf(path, sizeof(path), "%s/index", dir);
  int idx = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
  if (idx < 0) die("create %s", path);
  write_all(idx, &hdr, sizeof(hdr));
  write_all(idx, threads, sizeof(threads[0]) * (size_t)hdr.nthreads);
  write_all(idx, vmas, sizeof(vmas[0]) * (size_t)hdr.nvmas);
  write_all(idx, runs, sizeof(runs[0]) * (size_t)hdr.nruns);
  write_all(idx, fds, sizeof(fds[0]) * (size_t)hdr.nfds);
  close(idx);
  uint64_t bytes = 0;
  for (int i = 0; i < hdr.nruns; i++) bytes += runs[i].len;
  fprintf(stderr, "ddsnap: saved %d threads, %d mappings, %d fds, %" PRIu64 " MB\n", hdr.nthreads, hdr.nvmas, hdr.nfds,
          bytes >> 20);
  if (kill_after) {
    kill(target, SIGKILL);
  } else {
    for (int i = 0; i < seized_count; i++) ptrace(PTRACE_DETACH, seized[i], 0, 0);
  }
  return 0;
}

/* ------------------------------------------------------------- restore */

struct frame {
  uint64_t robust_head, robust_len;
  siginfo_t info;
  ucontext_t uc;
};

long ddsnap_clone(unsigned long flags, void *stack, int *ptid, unsigned long tls, int *ctid);
void ddsnap_enter(void *frame_base) __attribute__((noreturn));

__asm__(".text\n"
        ".global ddsnap_clone\n"
        ".type ddsnap_clone, %function\n"
        "ddsnap_clone:\n"
        "  mov x8, #220\n"
        "  svc #0\n"
        "  cbz x0, 1f\n"
        "  ret\n"
        "1:\n"
        "  mov x9, sp\n"
        "  ldr x0, [x9]\n"
        "  ldr x1, [x9, #8]\n"
        "  cbz x0, 2f\n"
        "  mov x8, #99\n"
        "  svc #0\n"
        "2:\n"
        "  add sp, sp, #16\n"
        "  mov x8, #139\n"
        "  svc #0\n"
        "  brk #0\n"
        ".size ddsnap_clone, . - ddsnap_clone\n"
        ".global ddsnap_enter\n"
        ".type ddsnap_enter, %function\n"
        "ddsnap_enter:\n"
        "  mov sp, x0\n"
        "  ldr x0, [sp]\n"
        "  ldr x1, [sp, #8]\n"
        "  cbz x0, 3f\n"
        "  mov x8, #99\n"
        "  svc #0\n"
        "3:\n"
        "  add sp, sp, #16\n"
        "  mov x8, #139\n"
        "  svc #0\n"
        "  brk #0\n"
        ".size ddsnap_enter, . - ddsnap_enter\n");

static void build_frame(struct frame *f, const struct snap_thread *t) {
  memset(f, 0, sizeof(*f));
  f->robust_head = t->robust_head;
  f->robust_len = t->robust_len;
  mcontext_t *mc = &f->uc.uc_mcontext;
  for (int i = 0; i < 31; i++) mc->regs[i] = t->regs.regs[i];
  mc->sp = t->regs.sp;
  mc->pc = t->regs.pc;
  mc->pstate = t->regs.pstate;
  memcpy(&f->uc.uc_sigmask, &t->sigmask, sizeof(t->sigmask));
  f->uc.uc_stack = t->altstack;
  if (f->uc.uc_stack.ss_flags & SS_ONSTACK) f->uc.uc_stack.ss_flags &= ~SS_ONSTACK;
  struct fpsimd_context *fp = (struct fpsimd_context *)mc->__reserved;
  fp->head.magic = FPSIMD_MAGIC;
  fp->head.size = sizeof(*fp);
  fp->fpsr = t->fp.fpsr;
  fp->fpcr = t->fp.fpcr;
  memcpy(fp->vregs, t->fp.vregs, sizeof(fp->vregs));
  struct _aarch64_ctx *end = (struct _aarch64_ctx *)((char *)fp + sizeof(*fp));
  end->magic = 0;
  end->size = 0;
}

struct own_map {
  uint64_t start, end;
  char name[64];
};

static int overlaps(uint64_t s1, uint64_t e1, uint64_t s2, uint64_t e2) { return s1 < e2 && s2 < e1; }

// Our own mappings must not sit where the target's go; the vdso and vvar move to the target's addresses.
static int collides(uint64_t *vdso, uint64_t *vdso_end, uint64_t *vvar, uint64_t *vvar_end) {
  FILE *f = fopen("/proc/self/maps", "r");
  char line[1024];
  int clash = 0;
  while (f && fgets(line, sizeof(line), f)) {
    uint64_t s, e;
    if (sscanf(line, "%" SCNx64 "-%" SCNx64, &s, &e) != 2) continue;
    if (strstr(line, "[vdso]")) {
      *vdso = s;
      *vdso_end = e;
    } else if (strstr(line, "[vvar]")) {
      *vvar = s;
      *vvar_end = e;
    }
    for (int i = 0; i < hdr.nvmas && !clash; i++) {
      if (vmas[i].kind == VMA_SKIP) continue;
      if (overlaps(s, e, vmas[i].start, vmas[i].end)) {
        if ((strstr(line, "[vdso]") && vmas[i].kind == VMA_VDSO) || (strstr(line, "[vvar]") && vmas[i].kind == VMA_VVAR))
          continue;
        clash = 1;
        say("clash: own %s at %llx with target %s", strtok(line + strcspn(line, " "), "\n"),
            (unsigned long long)vmas[i].start, vmas[i].path);
      }
    }
  }
  if (f) fclose(f);
  return clash;
}

// Raw calls only: the guest's libc hooks keep descriptors of their own, which this closes.
static void restore_fds(void) {
  static int pipes[MAX_FDS][2], temp[MAX_FDS];
  for (int i = 0; i < hdr.nfds; i++) pipes[i][0] = pipes[i][1] = -1;
  for (int i = 0; i < hdr.nfds; i++) {
    struct snap_fd *s = &fds[i];
    long fd = -1;
    if (s->kind == FD_FILE) {
      int flags = (s->flags & ~(O_CREAT | O_TRUNC | O_EXCL | O_NOCTTY)) | O_CLOEXEC;
      fd = syscall(SYS_openat, AT_FDCWD, s->path, flags, 0);
      if (fd >= 0 && s->pos > 0) syscall(SYS_lseek, fd, s->pos, SEEK_SET);
    } else if ((s->kind == FD_PIPE_R || s->kind == FD_PIPE_W) && s->pair >= 0) {
      int r = s->kind == FD_PIPE_R ? i : s->pair, w = s->kind == FD_PIPE_W ? i : s->pair;
      if (pipes[r][0] < 0) {
        int p[2];
        if (syscall(SYS_pipe2, p, O_CLOEXEC) == 0) {
          pipes[r][0] = p[0];
          pipes[w][1] = p[1];
        }
      }
      long end = s->kind == FD_PIPE_R ? pipes[r][0] : pipes[w][1];
      if (end >= 0) fd = syscall(SYS_fcntl, end, F_DUPFD_CLOEXEC, 2048);
    }
    if (fd < 0) fd = syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDWR | O_CLOEXEC, 0);
    temp[i] = (int)syscall(SYS_fcntl, fd, F_DUPFD_CLOEXEC, 3000 + i);
    syscall(SYS_close, fd);
  }
  for (int i = 0; i < hdr.nfds; i++)
    for (int j = 0; j < 2; j++)
      if (pipes[i][j] >= 0) syscall(SYS_close, pipes[i][j]);
  for (int fd = 0; fd < 3000; fd++) syscall(SYS_close, fd);
  for (int i = 0; i < hdr.nfds; i++) {
    int flags = (fds[i].flags & O_CLOEXEC) ? O_CLOEXEC : 0;
    if (syscall(SYS_dup3, temp[i], fds[i].fd, flags) < 0) die("dup fd %d", fds[i].fd);
    syscall(SYS_close, temp[i]);
  }
}

static void move_special(uint64_t from, uint64_t from_end, uint64_t to, uint64_t to_end) {
  if (!from || !to || from == to) return;
  if (from_end - from != to_end - to) die("vdso size changed: the kernel is not the one that made the snapshot");
  if (mremap((void *)from, from_end - from, to_end - to, MREMAP_MAYMOVE | MREMAP_FIXED, (void *)to) == MAP_FAILED)
    die("move vdso: %s", strerror(errno));
}

static int cmd_restore(const char *dir, char **argv) {
  char path[PATH_LEN + 32];
  const char *log = getenv("DDSNAP_LOG");
  if (log) {
    int fd = open(log, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd >= 0 && fd != TRACE_FD) {
      dup3(fd, TRACE_FD, O_CLOEXEC);
      close(fd);
    }
  }
  snprintf(path, sizeof(path), "%s/index", dir);
  int idx = open(path, O_RDONLY | O_CLOEXEC);
  if (idx < 0) die("open %s: %s", path, strerror(errno));
  vmas = calloc(MAX_VMAS, sizeof(*vmas));
  read_all(idx, &hdr, sizeof(hdr), 0);
  if (hdr.magic != SNAP_MAGIC) die("%s is not a snapshot", dir);
  off_t at = sizeof(hdr);
  read_all(idx, threads, sizeof(threads[0]) * (size_t)hdr.nthreads, at);
  at += (off_t)(sizeof(threads[0]) * (size_t)hdr.nthreads);
  read_all(idx, vmas, sizeof(vmas[0]) * (size_t)hdr.nvmas, at);
  at += (off_t)(sizeof(vmas[0]) * (size_t)hdr.nvmas);
  runs = malloc(sizeof(runs[0]) * (size_t)(hdr.nruns + 1));
  read_all(idx, runs, sizeof(runs[0]) * (size_t)hdr.nruns, at);
  at += (off_t)(sizeof(runs[0]) * (size_t)hdr.nruns);
  read_all(idx, fds, sizeof(fds[0]) * (size_t)hdr.nfds, at);
  close(idx);

  struct frame *frames = aligned_alloc(16, sizeof(struct frame) * (size_t)hdr.nthreads);
  char *stacks = aligned_alloc(16, (size_t)(hdr.nthreads + 1) * 16384);
  if (!frames || !stacks) die("out of memory");
  uint64_t vdso = 0, vdso_end = 0, vvar = 0, vvar_end = 0;
  if (collides(&vdso, &vdso_end, &vvar, &vvar_end)) {
    int tries = getenv("DDSNAP_TRIES") ? atoi(getenv("DDSNAP_TRIES")) : 0;
    if (tries >= 64) die("could not find a free layout");
    char n[16];
    snprintf(n, sizeof(n), "%d", tries + 1);
    setenv("DDSNAP_TRIES", n, 1);
    execv(argv[0], argv);
    die("re-exec %s: %s", argv[0], strerror(errno));
  }
  say("restore: layout free after %s tries; vdso %llx vvar %llx", getenv("DDSNAP_TRIES") ? getenv("DDSNAP_TRIES") : "0",
      (unsigned long long)vdso, (unsigned long long)vvar);
  snprintf(path, sizeof(path), "%s/pages", dir);
  int data = open(path, O_RDONLY | O_CLOEXEC);
  if (data < 0) die("open %s: %s", path, strerror(errno));
  data = fcntl(data, F_DUPFD_CLOEXEC, 4000);

  uint64_t t_vdso = 0, t_vdso_end = 0, t_vvar = 0, t_vvar_end = 0;
  for (int i = 0; i < hdr.nvmas; i++) {
    struct snap_vma *v = &vmas[i];
    if (v->kind == VMA_VDSO) {
      t_vdso = v->start;
      t_vdso_end = v->end;
      continue;
    }
    if (v->kind == VMA_VVAR) {
      t_vvar = v->start;
      t_vvar_end = v->end;
      continue;
    }
    if (v->kind == VMA_SKIP) continue;
    size_t len = v->end - v->start;
    void *want = (void *)v->start, *got;
    int prot = PROT_READ | PROT_WRITE;
    if (v->kind == VMA_FILE_PRIVATE || v->kind == VMA_FILE_SHARED) {
      int fd = open(v->path, (v->kind == VMA_FILE_SHARED && (v->prot & PROT_WRITE)) ? O_RDWR : O_RDONLY);
      if (fd < 0) die("open %s: %s", v->path, strerror(errno));
      int flags = (v->kind == VMA_FILE_SHARED ? MAP_SHARED : MAP_PRIVATE) | MAP_FIXED_NOREPLACE;
      got = mmap(want, len, v->kind == VMA_FILE_SHARED ? (int)v->prot : prot, flags, fd, (off_t)v->offset);
      close(fd);
    } else if (v->kind == VMA_SHARED_COPY) {
      got = mmap(want, len, prot, MAP_SHARED | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    } else {
      got = mmap(want, len, prot, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    }
    if (got != want) die("map %llx-%llx %s: %s", (unsigned long long)v->start, (unsigned long long)v->end, v->path,
                         got == MAP_FAILED ? strerror(errno) : "moved");
    for (uint64_t r = v->data_off; r < v->data_off + v->pages; r++) read_all(data, (void *)runs[r].addr, runs[r].len,
                                                                             (off_t)runs[r].data_off);
    if (v->kind != VMA_FILE_SHARED && mprotect(want, len, (int)v->prot) != 0)
      die("protect %llx %s: %s", (unsigned long long)v->start, v->path, strerror(errno));
  }
  close(data);
  say("restore: memory in place");

  sigset_t all;
  sigfillset(&all);
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, &all, NULL, 8);
  for (int sig = 1; sig <= 64; sig++) {
    if (sig == SIGKILL || sig == SIGSTOP) continue;
    syscall(SYS_rt_sigaction, sig, &hdr.act[sig], NULL, 8);
  }
  for (int r = 0; r < RLIM_NLIMITS; r++)
    if (hdr.limits_read & (1u << r)) syscall(SYS_prlimit64, 0, r, &hdr.limits[r], NULL);
  umask((mode_t)hdr.umask_value);
  if (hdr.cwd[0] && syscall(SYS_chdir, hdr.cwd) != 0) say("chdir %s failed", hdr.cwd);

  int main_index = 0;
  for (int i = 0; i < hdr.nthreads; i++) {
    build_frame(&frames[i], &threads[i]);
    if (threads[i].main) main_index = i;
  }
  say("restore: handlers, limits and frames ready");
  restore_fds();
  say("restore: fds in place; vdso %llx -> %llx, vvar %llx -> %llx", (unsigned long long)vdso, (unsigned long long)t_vdso,
      (unsigned long long)vvar, (unsigned long long)t_vvar);

  // Every syscall from here is raw: our own libc may still read the vdso address it cached.
  move_special(vvar, vvar_end, t_vvar, t_vvar_end);
  move_special(vdso, vdso_end, t_vdso, t_vdso_end);
  say("restore: vdso moved, starting %d threads", hdr.nthreads);

  for (int i = 0; i < hdr.nthreads; i++) {
    if (i == main_index) continue;
    struct snap_thread *t = &threads[i];
    char *top = stacks + (size_t)(i + 1) * 16384;
    struct frame *f = (struct frame *)(((uintptr_t)top - sizeof(struct frame)) & ~(uintptr_t)15);
    *f = frames[i];
    unsigned long flags = CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SIGHAND | CLONE_THREAD | CLONE_SYSVSEM | CLONE_SETTLS;
    if (t->ctid) flags |= CLONE_CHILD_SETTID | CLONE_CHILD_CLEARTID;
    long r = ddsnap_clone(flags, f, NULL, t->tls, (int *)t->ctid);
    say("restore: thread %d is now %ld (pc %llx)", t->tid, r, (unsigned long long)t->regs.pc);
    if (r < 0) _exit(70);
    if (t->comm[0]) {
      char p[64];
      int n = snprintf(p, sizeof(p), "/proc/self/task/%ld/comm", r);
      (void)n;
      int fd = (int)syscall(SYS_openat, AT_FDCWD, p, O_WRONLY);
      if (fd >= 0) {
        syscall(SYS_write, fd, t->comm, strlen(t->comm));
        syscall(SYS_close, fd);
      }
    }
  }
  struct snap_thread *m = &threads[main_index];
  if (m->ctid) {
    long tid = syscall(SYS_set_tid_address, (int *)m->ctid);
    *(int *)m->ctid = (int)tid;
  }
  if (m->comm[0]) syscall(SYS_prctl, PR_SET_NAME, m->comm, 0, 0, 0);
  say("restore: entering main thread at pc %llx", (unsigned long long)m->regs.pc);
  if (!getenv("DDSNAP_KEEP_TRACE")) syscall(SYS_close, TRACE_FD);
  __asm__ volatile("msr tpidr_el0, %0" ::"r"(m->tls));
  char *main_top = stacks + (size_t)(hdr.nthreads + 1) * 16384;
  struct frame *f = (struct frame *)(((uintptr_t)main_top - sizeof(struct frame)) & ~(uintptr_t)15);
  *f = frames[main_index];
  ddsnap_enter(f);
}

int main(int argc, char **argv) {
  if (argc >= 4 && !strcmp(argv[1], "dump")) return cmd_dump((pid_t)atoi(argv[2]), argv[3], argc > 4 && !strcmp(argv[4], "--kill"));
  if (argc >= 3 && !strcmp(argv[1], "restore")) return cmd_restore(argv[2], argv);
  fprintf(stderr, "usage: ddsnap dump <pid> <dir> [--kill] | ddsnap restore <dir>\n");
  return 2;
}
