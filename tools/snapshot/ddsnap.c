// ddsnap: checkpoint a set of running guest processes to a directory and restore them into new ones.
// arm64 only. Runs without CONFIG_CHECKPOINT_RESTORE: threads are recreated with rt_sigreturn frames,
// shared kernel objects (pipes, sockets, eventfds, timers, epoll sets, shared memory) are recreated by a
// coordinator, and pids, pointer authentication keys and the vdso address are whatever the new processes
// get; the preload's pidmap and pacfix make the old ids and signatures work.
#define _GNU_SOURCE
#include <asm/ptrace.h>
#include <asm/sigcontext.h>
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <limits.h>
#include <linux/futex.h>
#include <linux/netlink.h>
#include <malloc.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <sys/file.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/personality.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/resource.h>
#include <sys/statvfs.h>
#include <sys/signalfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/timerfd.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <ucontext.h>
#include <unistd.h>

#include "../linuxfs/preload/pidmap.h"
#include "step.h"

#define SNAP_MAGIC 0x33706e7364644444ULL  // "DDdsnp3"
#define MAX_PROCS PM_PROCESSES
#define MAX_THREADS 1024
#define MAX_VMAS 65536
// a process's descriptors: each needs a temporary one above RESTORER_FD_BASE during its restore (see the
// assertion there)
#define MAX_FDS 6144
#define MAX_OBJS 8192
#define MAX_EPOLL 16384
#define MAX_ZOMBIES 256
#define PATH_LEN 512
#define CHUNK (8UL << 20)
#define SPARSE_WINDOW (1UL << 20)
#define SAVED_BLOCK 65536UL
#define SAVED_RECORD (SAVED_BLOCK + 2 * sizeof(uint64_t))
#define PM_PRESENT (1ULL << 63)
#define PM_SWAPPED (1ULL << 62)
#define PM_FILE (1ULL << 61)
// The restorer's own descriptors, which no saved process may hold (restorer_fd()). An app worker keeps its
// binder descriptors just above the highest one it is given (the trace), where nothing it fetches may land
// before find_worker_binders() moves them; a restored process keeps a spare one there (keep_other_binders()).
#define TRACE_FD 9980
#define STR_(x) #x
#define STR(x) STR_(x)
#define PIDMAP_FD 9997
#define BARRIER_FD 9998
#define OBJ_FD_BASE 10000
// The restorer's own descriptors, above every number a process may have had (a game's wineserver holds
// thousands) and above the objects
#define RESTORER_FD_BASE (OBJ_FD_BASE + 2 * MAX_OBJS + 64)
// Android's limit on an app's descriptors (RLIMIT_NOFILE, soft and hard): every number the restorer uses is below it
_Static_assert(RESTORER_FD_BASE + MAX_FDS + 128 <= 32768, "the restorer's descriptors exceed an app's limit");

/* ------------------------------------------------------------- raw calls */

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
#define rsys_pick(n, a, b, c, d, e, f, ...) rsys(n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
#define RS(...) rsys_pick(__VA_ARGS__, 0, 0, 0, 0, 0, 0, 0)
#undef syscall
#define syscall(...) RS(__VA_ARGS__)

/* ---------------------------------------------------------- the format */

enum vma_kind { VMA_ANON, VMA_FILE_PRIVATE, VMA_FILE_SHARED, VMA_SHARED_OBJ, VMA_VDSO, VMA_VVAR, VMA_SKIP, VMA_PRIVATE_OBJ };
enum fd_kind { FD_FILE, FD_OBJ, FD_NULL };
enum obj_kind { OBJ_PIPE, OBJ_UNIX, OBJ_SOCKET, OBJ_EVENTFD, OBJ_TIMERFD, OBJ_SIGNALFD, OBJ_EPOLL, OBJ_INOTIFY,
                OBJ_MEMFILE, OBJ_DEV, OBJ_PIDFD, OBJ_NULL };

struct snap_thread {
  int32_t tid, main;
  struct user_pt_regs regs;
  struct user_fpsimd_state fp;
  uint64_t tls, sigmask, robust_head, robust_len;
  uint64_t ctid;  // where glibc keeps the thread's own tid, 0 if unknown
  uint64_t cleartid;  // the word glibc has the kernel clear when the thread ends (pthread_join waits on it), 0 if unknown
  stack_t altstack;
  char comm[16];
};

struct snap_sigaction {
  uint64_t handler, flags, restorer, mask;
};

struct snap_vma {
  uint64_t start, end, offset;
  uint32_t prot, kind;
  int32_t obj;  // VMA_SHARED_OBJ: the object mapped
  int32_t pad;
  uint64_t run_first, run_count;
  char path[PATH_LEN];
};

struct snap_run {
  uint64_t addr, len, data_off;
};
// In data_off: the pages were in swap when the process was saved. A restore sends them back there, or the
// session comes back larger than it was (a game's by hundreds of megabytes) on a device that has no room.
#define RUN_SWAPPED (1ULL << 63)

struct snap_lock {
  uint64_t owner;
  int32_t thread, pad;
};

static int32_t seen_as(int32_t real);
static const struct pm_start *seen_starts;

struct snap_fd {
  int32_t fd, kind, obj, status_flags, cloexec, pad;
  int64_t pos;
  char path[PATH_LEN];
};

struct snap_obj {
  int32_t id, kind;
  uint64_t dev, ino;
  int32_t peer;           // OBJ_UNIX: the other end inside the set, -1 if none
  int32_t sotype, sodomain, listening, external;
  int32_t namelen;        // OBJ_UNIX: bound name for listeners
  char name[110];
  int32_t peer_namelen;   // OBJ_UNIX leaving the set: the server's name it is connected to
  char peer_name[110];
  uint64_t data_off, data_len;  // pending bytes for pipes and sockets, contents for memfiles
  uint64_t size;
  int64_t evcount;
  int32_t clockid, flags;
  struct itimerspec its;
  uint64_t sigmask;
  int32_t pidfd_vpid, deleted;
  int32_t sockproto, nodelay;  // OBJ_SOCKET: the socket's protocol (a netlink family), TCP_NODELAY
  int32_t holder, pad3;        // the process (index in the set) it was first met in through a descriptor, -1 if none
  char path[PATH_LEN];
};

struct snap_epoll {
  int32_t epoll_obj, owner, tfd, pad;
  uint32_t events, pad2;
  uint64_t data;
};

struct snap_proc {
  int32_t vpid, vppid, vpgid, vsid, parent;  // parent: index in the set, -1 when outside it
  int32_t nthreads, nvmas, nfds, nruns, umask_value;
  uint32_t limits_read, start_lo;  // field 22 in the two former padding words, zero in older snapshots
  uint64_t brk;
  // The memory layout the kernel keeps for /proc/<pid>/cmdline, environ and the heap's growth: start_code,
  // end_code, start_data, end_data, start_brk, start_stack, arg_start, arg_end, env_start, env_end.
  uint64_t layout[10];
  uint64_t auxv[64];
  uint32_t auxv_len, layout_read;
  uint64_t arm_addr[4];  // dd_pidmap_arm in each copy of the session preload this process loaded
  uint64_t rewatch_addr;  // the native hook's ddnatv_rewatch, which adds its inotify watches again
  uint64_t shift_addr;    // the native hook's ddh_clock_shift
  uint64_t curbrk_addr[4];  // __curbrk, glibc's cached break, in each libc the process loaded
  uint64_t vk_control;  // the Vulkan snapshot shim's control word, 0 when the process has no shim
  struct snap_sigaction act[65];
  struct rlimit limits[RLIM_NLIMITS];
  char cwd[PATH_LEN];
  char comm[16];
  int32_t cmdline_len;
  uint32_t start_hi;
  char cmdline[2048];  // its arguments, NUL-separated: the restorer runs with them, so /proc/<pid>/cmdline shows them
};

struct snap_zombie {
  int32_t vpid, vpgid, vsid, parent, status;
  char comm[16];
};

struct snap_set {
  uint64_t magic;
  int32_t nprocs, nobjs, nepoll, root;  // root: the process the session was started as, -1 if not named
  int64_t mono_ns, boot_ns;             // the monotonic and boot clocks as the session's programs read them
  int64_t shift_ns[2];                  // how far those were ahead of the kernel's (the session ran restored)
};

// A restored session keeps its timeline: its clocks go on from where they stopped, whatever the kernel's
// read by then (later after a long wait, days earlier after the device restarted). The native hook shifts
// the clocks in each of its processes (tools/nativeguest/hook/clockshift.c), by what this file holds for
// the programs started later.
#define CLOCK_SHIFT_FILE "/tmp/.dd-clock-shift"
static int64_t clock_shift[2];

static int64_t clock_ns(clockid_t clock) {
  struct timespec ts;
  if (clock_gettime(clock, &ts) != 0) return 0;
  return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void clock_shift_path(char *out, size_t size) {
  const char *root = getenv("DDNATV_ROOT");
  snprintf(out, size, "%s" CLOCK_SHIFT_FILE, root ? root : "");
}

static void read_clock_shift(int64_t shift[2]) {
  char path[PATH_LEN];
  clock_shift_path(path, sizeof(path));
  shift[0] = shift[1] = 0;
  long fd = syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
  if (fd < 0) return;
  if (syscall(SYS_read, fd, shift, 2 * sizeof(int64_t)) != (long)(2 * sizeof(int64_t))) shift[0] = shift[1] = 0;
  syscall(SYS_close, fd);
}

// A thread can stop in a call the native hook made for it with the deadline moved onto the kernel's clock,
// marked so the hook's filter lets it through (SHIFT_MARK in tools/nativeguest/hook/clockshift.c). Such a
// call is made again as it was after a restore (the kernel has rewound it to be repeated with the same
// arguments by the time the thread stops), so the restore moves its deadline from the old kernel's clock to
// the new one's. Left alone, after a device restart it waits out the hours the device had been up: the
// agent's 100 ms poll, Steam's job threads and the game's own waits among them, and with them its pad.
#define HOOK_SHIFT_MARK 0x000044c55ca1ab1eULL
#define SVC_0 0xd4000001u

// Where the deadline of such a call is, 0 for any other; *kind: its clock, 0 monotonic, 1 boot, -1 neither,
// -2 the clock of the timerfd in the call's first argument.
static uint64_t marked_deadline(const struct user_pt_regs *r, uint32_t insn, int *kind) {
  if (insn != SVC_0) return 0;
  uint64_t clock, at;
  if (r->regs[8] == 98) {  // futex(word, FUTEX_WAIT_BITSET or FUTEX_LOCK_PI2, value, deadline, mark, bits)
    if (r->regs[4] != HOOK_SHIFT_MARK || (r->regs[1] & 256 /* FUTEX_CLOCK_REALTIME */)) return 0;
    *kind = 0;
    return r->regs[3];
  }
  if (r->regs[5] != HOOK_SHIFT_MARK) return 0;
  if (r->regs[8] == 86 && (r->regs[1] & 1)) {  // timerfd_settime(fd, TFD_TIMER_ABSTIME, new, old): the timer's clock
    *kind = -2;
    return r->regs[2] + 16;  // new->it_value
  }
  if (r->regs[8] == 115 && (r->regs[1] & 1)) {  // clock_nanosleep(clock, TIMER_ABSTIME, deadline, remain)
    clock = r->regs[0];
    at = r->regs[2];
  } else if (r->regs[8] == 449) {  // futex_waitv(waiters, count, flags, deadline, clock)
    clock = r->regs[4];
    at = r->regs[3];
  } else {
    return 0;
  }
  *kind = clock == 1 || clock == 4 || clock == 6 ? 0 : clock == 7 || clock == 9 ? 1 : -1;
  return at;
}

static int waited_id(const struct user_pt_regs *r, uint32_t insn, int32_t *id) {
  if (insn != SVC_0) return -1;
  int at = r->regs[8] == SYS_wait4 ? 0 : r->regs[8] == SYS_waitid && (r->regs[0] == P_PID || r->regs[0] == P_PGID) ? 1 : -1;
  if (at < 0) return -1;
  *id = (int32_t)r->regs[at];
  return *id > 0 || (at == 0 && *id < -1 && *id != INT32_MIN) ? at : -1;
}

static void deadline_add(int64_t ts[2], int64_t ns) {
  int64_t total = ts[1] + ns % 1000000000LL;
  ts[0] += ns / 1000000000LL + total / 1000000000LL;
  ts[1] = total % 1000000000LL;
  if (ts[1] < 0) {
    ts[1] += 1000000000LL;
    ts[0]--;
  }
}

// The shift a restore gives the session: what its clocks read when it was saved, less what the kernel's
// read now.
static void plan_clock_shift(int64_t saved_mono, int64_t saved_boot) {
  int64_t mono = clock_ns(CLOCK_MONOTONIC), boot = clock_ns(CLOCK_BOOTTIME);
  clock_shift[0] = saved_mono ? saved_mono - mono : 0;
  clock_shift[1] = saved_boot ? saved_boot - boot : 0;
  char path[PATH_LEN];
  clock_shift_path(path, sizeof(path));
  unlink(path);
  if (!clock_shift[0] && !clock_shift[1]) return;
  int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0 || write(fd, clock_shift, sizeof(clock_shift)) != (ssize_t)sizeof(clock_shift))
    fprintf(stderr, "ddsnap: the clock shift could not be written: %s\n", strerror(errno));
  if (fd >= 0) close(fd);
  fprintf(stderr, "ddsnap: the session's clocks go on from where they stopped, %lld s %s the device's\n",
          (long long)((clock_shift[0] < 0 ? -clock_shift[0] : clock_shift[0]) / 1000000000LL),
          clock_shift[0] < 0 ? "behind" : "ahead of (it restarted)");
}

struct barrier {
  int32_t ready, go, failed, pad;
  int32_t children[MAX_PROCS];
};

static struct snap_set set;
static struct snap_proc *procs;
static struct snap_obj *objs;
static struct snap_epoll *epolls;
static struct snap_zombie zombies[MAX_ZOMBIES];
static int nzombies;

// The process being dumped or restored.
static struct snap_thread threads[MAX_THREADS];
static struct snap_vma *vmas;
static struct snap_run *runs;
static size_t runs_cap;
static struct snap_fd fds[MAX_FDS];
static int nthreads, nvmas, nfds, nruns;

/* --------------------------------------------------------------- output */

// A restoring process that fails says so on the barrier: its parent may be another restoring process,
// and the coordinator would otherwise wait for it forever.
static int32_t *restore_failed_word, *restore_ready_word;

// Processes whose Vulkan shim let the driver go for a save: a save that fails before it is committed has them
// build their GPU state again, or they would go on without it.
static pid_t vk_asked_pid[MAX_PROCS];
static uint64_t vk_asked_ctl[MAX_PROCS];
static int vk_nasked, dump_committed;
static volatile sig_atomic_t dump_cancelled;
static int pending_slot = -1;
static int queues_tainted;
static int drained_outstanding;
static const char *snapdir;
static void check_dump_cancelled(void);

static void cancel_dump(int sig) {
  (void)sig;
  dump_cancelled = 1;
}

// The threads the dump stopped, each traced by this process.
static int nseized;
static pid_t seized[MAX_PROCS * 64];

// A thread a step or an injected call stopped sits in a stop for its SIGTRAP: a tracer that exits without
// letting it go has the kernel deliver that SIGTRAP, which ends the process (a failed save killed the game
// and the Steam client this way). Called before giving a save up.
static void release_seized(void) {
  for (int i = 0; i < nseized; i++) ptrace(PTRACE_DETACH, seized[i], 0, 0);
  nseized = 0;
}

static int vk_lock = -1;

// Keeps ddspill from replacing memory of a process until this one exits, so that no request to a Vulkan shim is lost to it.
// A save takes it before its first request: from then on it can always ask for a rebuild.
static int vk_lock_take(void) {
  if (vk_lock < 0) {
    char path[PATH_LEN];
    const char *root = getenv("DDNATV_ROOT");
    snprintf(path, sizeof(path), "%s/tmp/.dd-zram.move", root ? root : "");
    vk_lock = open(path, O_RDONLY | O_CLOEXEC);
    if (vk_lock < 0) return errno == ENOENT ? 0 : -1;
  }
  for (int waited = 0; flock(vk_lock, LOCK_SH | LOCK_NB) != 0; waited++) {
    check_dump_cancelled();
    if ((errno != EWOULDBLOCK && errno != EINTR) || waited >= 2000) return -1;
    usleep(1000);
  }
  return 0;
}

// The tests run under an emulator that has no process_vm_writev.
#ifndef VK_WRITEV
#define VK_WRITEV(pid, local, remote) rsys(SYS_process_vm_writev, pid, (long)(local), 1, (long)(remote), 1, 0)
#endif

static long vk_ask(pid_t pid, uint64_t control, const int32_t req[2]) {
  struct iovec local = {(void *)req, 2 * sizeof(*req)}, remote = {(void *)(uintptr_t)control, 2 * sizeof(*req)};
  long wrote = VK_WRITEV(pid, &local, &remote);
  if (wrote != 2 * (long)sizeof(*req)) errno = wrote < 0 ? (int)-wrote : EIO;
  return wrote;
}

static void vk_rebuild_asked(void) {
  for (int i = 0; i < vk_nasked; i++) {
    // request 3: a rebuild in a process that was never stopped, with no broker; state 5: rebuilding, until
    // the shim reports 3 (or a failure)
    int32_t req[2] = {3, 5};
    if (vk_ask(vk_asked_pid[i], vk_asked_ctl[i], req) != sizeof(req))
      fprintf(stderr, "ddsnap: process %d could not be asked to rebuild: %s\n", vk_asked_pid[i], strerror(errno));
  }
}

static const char *unfinished_file;

// Retrying could capture temporary registers, signal state or incomplete socket queues.
#define EXIT_INCOMPLETE 77

static void abandon_dump(void) {
  if (unfinished_file) syscall(SYS_unlinkat, AT_FDCWD, unfinished_file, 0);
  if (dump_committed) return;
  // The parent may have renamed the directory and died before acknowledging it.
  if (pending_slot >= 0) syscall(SYS_unlinkat, pending_slot, "set", 0);
  if (vk_nasked) vk_rebuild_asked();
  release_seized();
}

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
  syscall(SYS_write, 2, line, n);
  syscall(SYS_write, TRACE_FD, line, n);
  abandon_dump();
  if (restore_failed_word) {
    __atomic_store_n(restore_failed_word, 1, __ATOMIC_RELEASE);
    syscall(SYS_futex, restore_ready_word, FUTEX_WAKE, 1, NULL, NULL, 0);
  }
  syscall(SYS_exit_group, (queues_tainted || drained_outstanding) && !dump_committed ? EXIT_INCOMPLETE : 1);
  __builtin_unreachable();
}

// A save given up before anything of the session was saved or ended: its processes run on as they were, and
// the app keeps the session (SessionSnapshots.kt knows the code).
#define EXIT_UNTOUCHED 75
// The same, for a session that cannot be saved however often it is tried: the app does not try again.
#define EXIT_REFUSED 76

static void give_up_with(int code, const char *fmt, va_list ap) {
  char line[512];
  int n = vsnprintf(line, sizeof(line) - 1, fmt, ap);
  if (n < 0) n = 0;
  if (n > (int)sizeof(line) - 2) n = (int)sizeof(line) - 2;
  line[n++] = '\n';
  syscall(SYS_write, 2, "ddsnap: ", 8);
  syscall(SYS_write, 2, line, n);
  syscall(SYS_write, TRACE_FD, line, n);
  abandon_dump();
  syscall(SYS_exit_group, (queues_tainted || drained_outstanding) ? EXIT_INCOMPLETE : code);
  __builtin_unreachable();
}

static void give_up(const char *fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  give_up_with(EXIT_UNTOUCHED, fmt, ap);
  va_end(ap);
}

static void check_dump_cancelled(void) {
  if (dump_cancelled && !dump_committed) give_up("save cancelled");
}

static void refuse(const char *fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  give_up_with(EXIT_REFUSED, fmt, ap);
  va_end(ap);
}

static void incomplete(const char *fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  give_up_with(EXIT_INCOMPLETE, fmt, ap);
  va_end(ap);
}

static int verbose = -1;

static void say(const char *fmt, ...) {
  if (verbose < 0) verbose = getenv("DDSNAP_VERBOSE") != NULL;
  if (!verbose) return;
  char line[512];
  struct timespec now;
  syscall(SYS_clock_gettime, CLOCK_MONOTONIC, &now);
  int n = snprintf(line, sizeof(line), "%ld.%03ld [%ld] ", (long)now.tv_sec, now.tv_nsec / 1000000, syscall(SYS_getpid));
  va_list ap;
  va_start(ap, fmt);
  int m = vsnprintf(line + n, sizeof(line) - (size_t)n - 1, fmt, ap);
  va_end(ap);
  if (m < 0) return;
  n += m;
  if (n > (int)sizeof(line) - 2) n = (int)sizeof(line) - 2;
  line[n++] = '\n';
  int fd = syscall(SYS_fcntl, TRACE_FD, F_GETFD) >= 0 ? TRACE_FD : 2;
  syscall(SYS_write, fd, line, n);
}

static void write_all(int fd, const void *buf, size_t len) {
  const char *p = buf;
  while (len > 0) {
    long n = syscall(SYS_write, fd, p, len);
    if (n == -EINTR) continue;
    if (n <= 0) die("write: %ld", n);
    p += n;
    len -= (size_t)n;
  }
}

static const char *reading_into = "";

static void read_all(int fd, void *buf, size_t len, off_t off) {
  char *p = buf;
  while (len > 0) {
    long n = syscall(SYS_pread64, fd, p, len, off);
    if (n == -EINTR) continue;
    if (n <= 0) die("read at %lld into %p: %ld%s", (long long)off, (void *)p, n, reading_into);
    p += n;
    off += n;
    len -= (size_t)n;
  }
}

// A restored process's pages, read straight into its memory where the filesystem allows: through the page
// cache every page is in memory twice while a process comes back, and gigabytes of that look like memory
// pressure to the system, whose low-memory killer then ends the session being restored.
static int pages_in_direct = -1;

// A game's gigabytes come back faster than the kernel frees the memory for them (page cache, mostly), which
// reads as critical pressure and has a device's low-memory killer end the session. Reading waits, briefly,
// while almost nothing is free.
#define PACE_EVERY (16u << 20)
#define PACE_FREE_MB 128

static long free_memory_mb(void) {
  static int fd = -2;
  if (fd == -2) {
    long opened = syscall(SYS_openat, AT_FDCWD, "/proc/meminfo", O_RDONLY | O_CLOEXEC, 0);
    fd = opened < 0 ? -1 : (int)syscall(SYS_fcntl, opened, F_DUPFD_CLOEXEC, RESTORER_FD_BASE + MAX_FDS + 96);
    if (opened >= 0) syscall(SYS_close, opened);
  }
  char text[192];
  long n = fd < 0 ? -1 : syscall(SYS_pread64, fd, text, sizeof(text) - 1, 0);
  if (n <= 0) return -1;
  text[n] = 0;
  const char *at = strstr(text, "MemFree:");
  return at ? atol(at + 8) / 1024 : -1;
}

static void pace_memory(size_t bytes) {
  static size_t since;
  since += bytes;
  if (since < PACE_EVERY) return;
  since = 0;
  for (int i = 0; i < 50; i++) {
    long mb = free_memory_mb();
    if (mb < 0 || mb >= PACE_FREE_MB) return;
    struct timespec nap = {0, 5000000};
    syscall(SYS_nanosleep, &nap, NULL);
  }
}

static void read_pages(int fd, void *buf, size_t len, off_t off) {
  char *p = buf;
  if (pages_in_direct >= 0 && !(((uintptr_t)p | len | (uint64_t)off) & 4095)) {
    while (len > 0) {
      size_t step = len > PACE_EVERY ? PACE_EVERY : len;
      pace_memory(step);
      long n = syscall(SYS_pread64, pages_in_direct, p, step, off);
      if (n == -EINTR) continue;
      if (n <= 0 || (n & 4095)) break;
      p += n;
      off += n;
      len -= (size_t)n;
    }
    if (len == 0) return;
  }
  read_all(fd, p, len, off);
  posix_fadvise(fd, off, (off_t)len, POSIX_FADV_DONTNEED);
}

static void *xcalloc(size_t n, size_t size) {
  void *p = calloc(n, size);
  if (!p) die("out of memory");
  return p;
}

// A process's pages, written without the page cache holding gigabytes of them dirty: each window is sent to
// storage as it fills and dropped from the cache once the next one has, so saving does not look like memory
// pressure to the system (whose low-memory killer would end the session being saved).
// Direct writes where the filesystem takes them (nothing of the pages passes through the cache at all).
#define FLUSH_WINDOW (16ULL << 20)
static uint64_t pages_written, pages_flushed;
static int pages_direct;

static int open_pages(const char *dir, const char *name) {
  char path[PATH_LEN + 64];
  snprintf(path, sizeof(path), "%s/%s", dir, name);
  pages_written = pages_flushed = 0;
  pages_direct = !getenv("DDSNAP_NO_DIRECT");
  int fd = pages_direct ? (int)syscall(SYS_openat, AT_FDCWD, path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_DIRECT, 0600) : -1;
  if (fd < 0) {
    pages_direct = 0;
    fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  }
  if (fd < 0) die("create %s: %d", path, fd);
  return fd;
}

static void write_pages(int fd, const void *buf, size_t len) {
  if (pages_direct) {
    long n = syscall(SYS_write, fd, buf, len);
    if (n == (long)len) {
      pages_written += len;
      return;
    }
    // refused for this file after all: the rest goes through the cache
    if (n > 0) die("short direct write: %ld of %zu", n, len);
    int flags = (int)syscall(SYS_fcntl, fd, F_GETFL);
    syscall(SYS_fcntl, fd, F_SETFL, flags & ~O_DIRECT);
    pages_direct = 0;
    pages_flushed = pages_written;
  }
  write_all(fd, buf, len);
  pages_written += len;
  while (pages_written - pages_flushed >= FLUSH_WINDOW) {
    syscall(SYS_sync_file_range, fd, (off_t)pages_flushed, (off_t)FLUSH_WINDOW,
            SYNC_FILE_RANGE_WAIT_BEFORE | SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER);
    posix_fadvise(fd, (off_t)pages_flushed, (off_t)FLUSH_WINDOW, POSIX_FADV_DONTNEED);
    pages_flushed += FLUSH_WINDOW;
  }
}

static int open_out(const char *dir, const char *name) {
  char path[PATH_LEN + 64];
  snprintf(path, sizeof(path), "%s/%s", dir, name);
  int fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) die("create %s: %d", path, fd);
  return fd;
}

static int open_in(const char *dir, const char *name) {
  char path[PATH_LEN + 64];
  snprintf(path, sizeof(path), "%s/%s", dir, name);
  int fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
  if (fd < 0) die("open %s: %d", path, fd);
  return fd;
}

// A process started in another mount namespace of the app sees its data directory through a mount that does
// not show it under its full name: its maps and links read "/files/linuxfs/tmp/x" or
// "/no_backup/guest-runtime/shm/y" for "/data/data/<package>/files/linuxfs/tmp/x" and so on, which no
// restorer can open. Where the full name does exist, it is the one to save.
static void heal_app_path(char *path, size_t cap) {
  static const char tail[] = "/files/linuxfs";
  const size_t tail_len = sizeof(tail) - 1;
  const char *root = getenv("DDNATV_ROOT");
  size_t r = root ? strlen(root) : 0;
  while (r > 1 && root[r - 1] == '/') r--;
  if (r <= tail_len || strncmp(root + r - tail_len, tail, tail_len) != 0 || path[0] != '/') return;
  size_t app = r - tail_len;
  if (strncmp(path, root, app) == 0 && (path[app] == '/' || path[app] == 0)) return;
  if (rsys(SYS_faccessat, AT_FDCWD, (long)path, F_OK, 0, 0, 0) != -ENOENT) return;
  char fixed[PATH_LEN];
  int n = snprintf(fixed, sizeof(fixed), "%.*s%s", (int)app, root, path);
  if (n <= 0 || (size_t)n >= sizeof(fixed) || (size_t)n >= cap) return;
  if (rsys(SYS_faccessat, AT_FDCWD, (long)fixed, F_OK, 0, 0, 0) != 0) return;
  static int told;
  if (told++ < 8) say("%s is seen without its directory: saved as %s", path, fixed);
  memcpy(path, fixed, (size_t)n + 1);
}

static int parent_dir(const char *path, char *out, size_t cap) {
  if (!path || !*path) return 0;
  size_t n = strlen(path);
  while (n > 1 && path[n - 1] == '/') n--;
  while (n > 0 && path[n - 1] != '/') n--;
  while (n > 1 && path[n - 1] == '/') n--;
  if (!n || n >= cap) return 0;
  memcpy(out, path, n);
  out[n] = 0;
  return 1;
}

static int rewrite_stage_under(const char *path, const char *base, int require_vk_dir, char *out, size_t cap) {
  size_t blen = base ? strlen(base) : 0;
  if (!blen || strncmp(path, base, blen) != 0 || path[blen] != '/') return 0;
  const char *rest = path + blen + 1;
  const char *s1 = strchr(rest, '/');
  if (!s1 || s1 == rest) return 0;
  size_t seg = (size_t)(s1 - rest);
  if ((seg == 1 && rest[0] == '.') || (seg == 2 && rest[0] == '.' && rest[1] == '.')) return 0;
  const char *file = NULL;
  int moved_aside = 0;
  if (!strncmp(s1, "/vk/", 4)) file = s1 + 4;
  else if (seg > 6 && !strncmp(s1 - 6, ".stage", 6)) {
    file = s1 + 1;
    moved_aside = 1;
  }
  if (!file || !*file || strchr(file, '/') || !strcmp(file, ".") || !strcmp(file, "..")) return 0;
  if (require_vk_dir && !moved_aside) {
    char vkdir[PATH_LEN], probe[2];
    int vn = snprintf(vkdir, sizeof(vkdir), "%s/vk", base);
    if (vn <= 0 || (size_t)vn >= sizeof(vkdir)) return 0;
    if (syscall(SYS_readlinkat, AT_FDCWD, vkdir, probe, 1) <= 0 &&
        syscall(SYS_faccessat, AT_FDCWD, vkdir, F_OK, 0) != 0)
      return 0;
  }
  int n = snprintf(out, cap, "%s/vk/%s", base, file);
  return n > 0 && (size_t)n < cap;
}

static int canonical_stage_path(const char *path, char *out, size_t cap) {
  char base[PATH_LEN];
  const char *root = getenv("DDNATV_ROOT");
  size_t r = root ? strlen(root) : 0;
  while (r > 1 && root[r - 1] == '/') r--;
  int n = r > 1 ? snprintf(base, sizeof(base), "%.*s/var/lib/droiddeck-snapshots", (int)r, root)
                : snprintf(base, sizeof(base), "/var/lib/droiddeck-snapshots");
  if (n > 0 && (size_t)n < sizeof(base) && rewrite_stage_under(path, base, 0, out, cap)) return 1;
  if (parent_dir(snapdir, base, sizeof(base)) && rewrite_stage_under(path, base, 1, out, cap)) return 1;
  return 0;
}

// The native guest hook rewrites the links libc reads back into guest paths; the restore opens host paths.
static ssize_t host_readlink(const char *path, char *buf, size_t len) {
  long n = syscall(SYS_readlinkat, AT_FDCWD, path, buf, len - 1);
  buf[n > 0 ? n : 0] = 0;
  if (n > 0) heal_app_path(buf, len);
  return n;
}

static int read_text(const char *path, char *buf, size_t len) {
  int fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
  if (fd < 0) return -1;
  size_t have = 0;
  long n;
  while (have < len - 1 && (n = syscall(SYS_read, fd, buf + have, len - 1 - have)) > 0) have += (size_t)n;
  syscall(SYS_close, fd);
  buf[have] = 0;
  return (int)have;
}

// Variables by which other programs tell what a process belongs to: its game, its prefix, its Proton. Without
// CONFIG_CHECKPOINT_RESTORE, as on Android, the kernel refuses PR_SET_MM_MAP and /proc/<pid>/environ goes on
// showing the environment the restorer was started with, so it is started with the saved process's values.
static int tells_the_owner(const char *entry) {
  static const char *const names[] = {"SteamAppId=", "SteamGameId=", "STEAM_COMPAT_", "PROTON_",
                                      "WINEPREFIX=", "DROIDDECK_EPIC_HIDDEN=", "DD_CDP_PORT="};
  for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++)
    if (!strncmp(entry, names[i], strlen(names[i]))) return strchr(entry, '=') != NULL;
  return 0;
}

static char owner_env[1 << 18];

// Read from /proc rather than from the saved memory: that leaves out a restorer's stack, which is where the
// kernel looks in a process loaded before.
static void save_owner_environment(const char *dir, int32_t vpid, pid_t target) {
  char path[64], name[64];
  snprintf(path, sizeof(path), "/proc/%d/environ", target);
  snprintf(name, sizeof(name), "p%d.env", vpid);
  int n = read_text(path, owner_env, sizeof(owner_env));
  int out = open_out(dir, name);
  for (char *e = owner_env; e < owner_env + n; e += strlen(e) + 1)
    if (tells_the_owner(e)) write_all(out, e, strlen(e) + 1);
  syscall(SYS_close, out);
}

static void take_owner_environment(const char *dir, int32_t vpid) {
  extern char **environ;
  // a restorer started by its parent's still has the parent's
  for (char **e = environ; *e;) {
    char *equals = tells_the_owner(*e) ? strchr(*e, '=') : NULL;
    char *variable = equals ? strndup(*e, (size_t)(equals - *e)) : NULL;
    if (!variable || unsetenv(variable) != 0) e++;
    free(variable);
  }
  char path[PATH_LEN + 64];
  snprintf(path, sizeof(path), "%s/p%d.env", dir, vpid);
  int n = read_text(path, owner_env, sizeof(owner_env));
  for (char *e = owner_env; e < owner_env + n;) {
    char *next = e + strlen(e) + 1, *equals = strchr(e, '=');
    if (equals) {
      *equals = 0;
      setenv(e, equals + 1, 1);
    }
    e = next;
  }
}

/* ----------------------------------------------- ELF symbol of a file */

// Address of a dynamic symbol in a library mapped at base (the start of its offset-0 mapping).
static uint64_t elf_symbol(const char *path, uint64_t base, const char *want) {
  int fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
  if (fd < 0) return 0;
  Elf64_Ehdr eh;
  uint64_t found = 0;
  if (syscall(SYS_pread64, fd, &eh, sizeof(eh), 0) != sizeof(eh) || memcmp(eh.e_ident, ELFMAG, SELFMAG)) goto out;
  Elf64_Shdr *sh = xcalloc(eh.e_shnum, sizeof(*sh));
  syscall(SYS_pread64, fd, sh, sizeof(*sh) * eh.e_shnum, eh.e_shoff);
  uint64_t lowest = ~0ULL;
  Elf64_Phdr ph;
  for (int i = 0; i < eh.e_phnum; i++) {
    syscall(SYS_pread64, fd, &ph, sizeof(ph), eh.e_phoff + (uint64_t)i * sizeof(ph));
    if (ph.p_type == PT_LOAD && (ph.p_vaddr & ~0xfffULL) < lowest) lowest = ph.p_vaddr & ~0xfffULL;
  }
  for (int i = 0; i < eh.e_shnum && !found; i++) {
    if (sh[i].sh_type != SHT_DYNSYM) continue;
    Elf64_Shdr *str = &sh[sh[i].sh_link];
    char *names = xcalloc(1, str->sh_size + 1);
    syscall(SYS_pread64, fd, names, str->sh_size, str->sh_offset);
    size_t n = sh[i].sh_size / sizeof(Elf64_Sym);
    Elf64_Sym *syms = xcalloc(n, sizeof(*syms));
    syscall(SYS_pread64, fd, syms, sh[i].sh_size, sh[i].sh_offset);
    for (size_t s = 0; s < n; s++)
      if (syms[s].st_name < str->sh_size && !strcmp(names + syms[s].st_name, want) && syms[s].st_value)
        found = base + syms[s].st_value - (lowest == ~0ULL ? 0 : lowest);
    free(names);
    free(syms);
  }
  free(sh);
out:
  syscall(SYS_close, fd);
  return found;
}

/* ================================================================ dump */

static pid_t target;
static int mem_fd = -1, pid_fd = -1;
static uint64_t svc_addr;

static int regs_get(pid_t tid, int type, void *buf, size_t len) {
  struct iovec iov = {buf, len};
  return (int)ptrace(PTRACE_GETREGSET, tid, (void *)(long)type, &iov);
}

static int regs_set(pid_t tid, int type, void *buf, size_t len) {
  struct iovec iov = {buf, len};
  return (int)ptrace(PTRACE_SETREGSET, tid, (void *)(long)type, &iov);
}

static long peek_mem(uint64_t addr, void *buf, size_t len) { return syscall(SYS_pread64, mem_fd, buf, len, addr); }

static const char *dump_dir;
static int objdata = -1;

// SessionSnapshots can retry an interrupted inspection until the first step or injected call.
static void begin_dump_changes(void) {
  if (objdata < 0) objdata = open_out(dump_dir, "objects.data");
}

// Runs one system call in a stopped thread and puts its registers back.
static long inject(pid_t tid, long nr, long a0, long a1, long a2, long a3) {
  struct user_pt_regs saved, regs;
  if (regs_get(tid, NT_PRSTATUS, &saved, sizeof(saved)) != 0) die("regs of %d", tid);
  regs = saved;
  regs.pc = svc_addr;
  regs.regs[8] = (uint64_t)nr;
  regs.regs[0] = (uint64_t)a0;
  regs.regs[1] = (uint64_t)a1;
  regs.regs[2] = (uint64_t)a2;
  regs.regs[3] = (uint64_t)a3;
  // A signal due to the thread stops the step before the call runs: it is set aside, the call made again, and
  // the signal queued back afterwards, so neither the call's result nor the signal is lost.
  siginfo_t held[8];
  int nheld = 0, stepped = 0;
  const char *failed = NULL;
  begin_dump_changes();
  for (int attempt = 0; attempt < 8 && !stepped; attempt++) {
    if (regs_set(tid, NT_PRSTATUS, &regs, sizeof(regs)) != 0) {
      failed = "set regs";
      break;
    }
    int status;
    stepped = step_stopped(tid, &status);
    if (stepped < 0) {
      failed = "single-step";
      break;
    }
    if (!stepped && ptrace(PTRACE_GETSIGINFO, tid, 0, &held[nheld]) == 0) nheld++;
  }
  struct user_pt_regs after;
  if (!failed && regs_get(tid, NT_PRSTATUS, &after, sizeof(after)) != 0) failed = "read regs";
  int error = errno;
  int regs_lost = regs_set(tid, NT_PRSTATUS, &saved, sizeof(saved)) != 0;
  if (regs_lost) error = errno;
  // A signal a kill or tgkill sent cannot be queued from another process with its siginfo; tgkill keeps it
  // pending, with this process named as its sender.
  for (int i = 0; i < nheld; i++)
    if (syscall(SYS_rt_tgsigqueueinfo, target, tid, held[i].si_signo, &held[i]) != 0 &&
        syscall(SYS_tgkill, target, tid, held[i].si_signo) != 0)
      say("thread %d: signal %d could not be given back: %s", tid, held[i].si_signo, strerror(errno));
  if (regs_lost || stepped == STEP_MASK_LOST)
    incomplete("thread %d: could not restore %s: %s", tid, regs_lost ? "registers" : "signal mask", strerror(error));
  if (failed) die("thread %d: could not %s during a call: %s", tid, failed, strerror(error));
  return stepped ? (long)after.regs[0] : -EINTR;
}

// A call whose result is saved: one that signals kept from being made would save an error in its place.
static long inject_saved(pid_t tid, long nr, long a0, long a1, long a2, long a3) {
  long r = inject(tid, nr, a0, a1, a2, a3);
  if (r == -EINTR) die("thread %d: signals kept arriving, call %ld could not be made in it", tid, nr);
  return r;
}

static int seized_has(pid_t tid) {
  for (int i = 0; i < nseized; i++)
    if (seized[i] == tid) return 1;
  return 0;
}

static int process_state(pid_t pid) {
  char path[64], text[512];
  snprintf(path, sizeof(path), "/proc/%d/stat", pid);
  if (read_text(path, text, sizeof(text)) <= 0) return 0;
  char *s = strrchr(text, ')');
  return s && s[1] == ' ' ? s[2] : 0;
}

static int read_zombie(pid_t pid, struct snap_zombie *z, pid_t *ppid) {
  char path[64], text[1024];
  snprintf(path, sizeof(path), "/proc/%d/stat", pid);
  if (read_text(path, text, sizeof(text)) <= 0) return 0;
  char *name = strchr(text, '('), *end = strrchr(text, ')');
  int pgid, sid;
  if (!name || !end || sscanf(end, ") Z %d %d %d", ppid, &pgid, &sid) != 3) return 0;
  char *last = strrchr(end, ' ');
  memset(z, 0, sizeof(*z));
  z->vpid = seen_as(pid);
  z->vpgid = seen_as(pgid);
  z->vsid = seen_as(sid);
  z->status = atoi(last + 1);
  snprintf(z->comm, sizeof(z->comm), "%.*s", (int)(end - name - 1), name + 1);
  return 1;
}

static int process_alive(pid_t pid) {
  int state = process_state(pid);
  return state && state != 'Z' && state != 'X';
}

static int task_alive(pid_t pid, pid_t tid) {
  char path[96], text[512];
  snprintf(path, sizeof(path), "/proc/%d/task/%d/stat", pid, tid);
  if (read_text(path, text, sizeof(text)) <= 0) return 0;
  char *s = strrchr(text, ')');
  return s && s[2] != 'Z' && s[2] != 'X';
}

// Returns the threads newly stopped, or -1 when the process exited before it could be stopped.
static int seize_process(pid_t pid) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/task", pid);
  DIR *d = opendir(path);
  if (!d) return process_alive(pid) ? (die("open %s", path), 0) : -1;
  int added = 0;
  struct dirent *e;
  while ((e = readdir(d))) {
    pid_t tid = (pid_t)atoi(e->d_name);
    if (tid <= 0 || seized_has(tid)) continue;
    if (nseized == (int)(sizeof(seized) / sizeof(seized[0]))) die("too many threads");
    // The kernel refuses exiting threads (EPERM) and threads in the middle of an exec for a moment.
    int ok = 0, err = 0;
    for (int tries = 0; tries < 40; tries++) {
      check_dump_cancelled();
      if (ptrace(PTRACE_SEIZE, tid, 0, 0) == 0) {
        ok = 1;
        break;
      }
      err = errno;
      if (err != EPERM && err != ESRCH) die("seize %d: %s", tid, strerror(err));
      if (err == ESRCH || !task_alive(pid, tid)) break;
      struct timespec t = {0, 50 * 1000000};
      nanosleep(&t, NULL);
    }
    if (!ok) {
      if (task_alive(pid, tid)) {
        char path[96], text[512] = "";
        snprintf(path, sizeof(path), "/proc/%d/task/%d/stat", pid, tid);
        read_text(path, text, sizeof(text));
        die("seize %d of %d: %s (%s)", tid, pid, strerror(err), text);
      }
      if (tid == pid) {
        closedir(d);
        return -1;
      }
      continue;
    }
    if (ptrace(PTRACE_INTERRUPT, tid, 0, 0) != 0) die("interrupt %d", tid);
    int status;
    if (waitpid(tid, &status, __WALL) != tid) die("wait %d", tid);
    seized[nseized++] = tid;
    added++;
  }
  closedir(d);
  return added;
}

// Lets go of a stopped process's threads.
static void release_process(pid_t pid) {
  for (int i = 0; i < nseized; i++) {
    char path[96];
    snprintf(path, sizeof(path), "/proc/%d/task/%d", pid, seized[i]);
    if (access(path, F_OK) != 0) continue;
    ptrace(PTRACE_DETACH, seized[i], 0, 0);
    seized[i--] = seized[--nseized];
  }
}

static int find_svc(void) {
  char path[64], line[1024];
  snprintf(path, sizeof(path), "/proc/%d/maps", target);
  FILE *f = fopen(path, "r");
  if (!f) die("open %s", path);
  uint32_t buf[4096];
  svc_addr = 0;
  while (!svc_addr && fgets(line, sizeof(line), f)) {
    uint64_t s, e;
    char perms[8];
    if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s", &s, &e, perms) != 3 || perms[2] != 'x' || perms[0] != 'r') continue;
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
  return svc_addr != 0;
}

static uint64_t status_field(const char *path, const char *key, int base) {
  char text[4096];
  if (read_text(path, text, sizeof(text)) < 0) return 0;
  char *p = strstr(text, key);
  return p ? strtoull(p + strlen(key), NULL, base) : 0;
}

static uint64_t status_hex(const char *path, const char *key) { return status_field(path, key, 16); }

#define CTID_WINDOW 4096

// glibc's struct pthread sits just below the thread pointer and holds the thread's tid; its distance
// from the thread pointer is the one at which the most threads' own tids are found. Not every thread has to be
// glibc's: one made with a bare clone has no such word. The main thread decides between equals.
static void assign_ctids(void) {
  static int32_t words[MAX_THREADS][CTID_WINDOW / 4];
  static int usable[MAX_THREADS];
  for (int t = 0; t < nthreads; t++) {
    // A main thread's block can lie in the first page of its mapping: what is before that page is not there.
    size_t before = threads[t].tls > CTID_WINDOW ? CTID_WINDOW - threads[t].tls % CTID_WINDOW : CTID_WINDOW;
    memset(words[t], 0, CTID_WINDOW);
    if (before < CTID_WINDOW) peek_mem(threads[t].tls - CTID_WINDOW, words[t], before);
    usable[t] = threads[t].tls > CTID_WINDOW && (before == CTID_WINDOW
                    ? peek_mem(threads[t].tls - CTID_WINDOW, words[t], CTID_WINDOW) == CTID_WINDOW
                    : peek_mem(threads[t].tls - CTID_WINDOW + before, (char *)words[t] + before, CTID_WINDOW - before) ==
                          (long)(CTID_WINDOW - before));
  }
  int found = -1, best = 0, known = 0;
  for (int i = CTID_WINDOW / 4 - 1; i >= 0; i--) {
    int votes = 0;
    for (int t = 0; t < nthreads; t++)
      if (usable[t] && words[t][i] == threads[t].tid) votes += threads[t].tid == target ? 3 : 2;
    if (votes > best) best = votes, found = i;
  }
  uint64_t delta = CTID_WINDOW - (uint64_t)found * 4;
  for (int t = 0; t < nthreads && found >= 0; t++) {
    if (!usable[t] || words[t][found] != threads[t].tid) continue;
    threads[t].ctid = threads[t].tls - delta;
    known++;
  }
  if (known < nthreads) say("glibc's own tid is known for %d of %d threads", known, nthreads);
}

// glibc has the kernel clear a word of its own when a thread ends, which need not be the one holding the tid
// (2.43 keeps a join state there): the distance from the thread pointer, read off the clone call of a thread a
// traced child of ours creates with the same libc. 0 when unknown.
static void *probe_thread(void *arg) { return arg; }

// The libc.so.6 a process maps, "" if none: its device and inode, as its path depends on where the process sees
// it mounted.
static void libc_of(pid_t pid, char out[64]) {
  char path[64], line[1024];
  out[0] = 0;
  snprintf(path, sizeof(path), "/proc/%d/maps", pid);
  FILE *f = fopen(path, "r");
  while (f && !out[0] && fgets(line, sizeof(line), f)) {
    char device[24], inode[24];
    if (strstr(line, "/libc.so.6") && sscanf(line, "%*s %*s %*s %23s %23s", device, inode) == 2)
      snprintf(out, 64, "%s %s", device, inode);
  }
  if (f) fclose(f);
}

static uint64_t cleartid_distance(void) {
  static int probed;
  static uint64_t distance;
  if (probed) return distance;
  probed = 1;
  pid_t child = fork();
  if (child == 0) {
    if (ptrace(PTRACE_TRACEME, 0, 0, 0) != 0) _exit(1);
    raise(SIGSTOP);
    pthread_t t;
    if (pthread_create(&t, NULL, probe_thread, NULL) == 0) pthread_join(t, NULL);
    _exit(0);
  }
  int status;
  if (child < 0 || waitpid(child, &status, 0) != child || !WIFSTOPPED(status)) return 0;
  ptrace(PTRACE_SETOPTIONS, child, 0, PTRACE_O_EXITKILL | PTRACE_O_TRACESYSGOOD);
  for (int stops = 0; stops < 4000; stops++) {
    if (ptrace(PTRACE_SYSCALL, child, 0, 0) != 0 || waitpid(child, &status, 0) != child || !WIFSTOPPED(status)) break;
    struct __ptrace_syscall_info info;
    if (ptrace(PTRACE_GET_SYSCALL_INFO, child, sizeof(info), &info) <= 0 || info.op != PTRACE_SYSCALL_INFO_ENTRY) continue;
    uint64_t tls = 0, clear = 0;
    if (info.entry.nr == SYS_clone && (info.entry.args[0] & CLONE_THREAD) && (info.entry.args[0] & CLONE_CHILD_CLEARTID)) {
      tls = info.entry.args[3];
      clear = info.entry.args[4];
    } else if (info.entry.nr == SYS_clone3) {
      struct clone_args_v0 {
        uint64_t flags, pidfd, child_tid, parent_tid, exit_signal, stack, stack_size, tls;
      } ca;
      struct iovec l = {&ca, sizeof(ca)}, r = {(void *)(uintptr_t)info.entry.args[0], sizeof(ca)};
      if (rsys(SYS_process_vm_readv, child, (long)&l, 1, (long)&r, 1, 0) == sizeof(ca) && (ca.flags & CLONE_THREAD) &&
          (ca.flags & CLONE_CHILD_CLEARTID)) {
        tls = ca.tls;
        clear = ca.child_tid;
      }
    } else {
      continue;
    }
    if (tls > clear && tls - clear < CTID_WINDOW) distance = tls - clear;
    break;
  }
  kill(child, SIGKILL);
  waitpid(child, &status, 0);
  say("glibc clears the word %llx below a thread's pointer when the thread ends", (unsigned long long)distance);
  return distance;
}

// The native hook's code in the process: where a thread can be between moving a deadline onto the kernel's
// clock and the call it is for.
static int hook_code(uint64_t ranges[][2], int max) {
  char path[64], line[1024 + PATH_LEN];
  int n = 0;
  snprintf(path, sizeof(path), "/proc/%d/maps", target);
  FILE *f = fopen(path, "r");
  while (f && n < max && fgets(line, sizeof(line), f)) {
    char perms[8];
    if (!strstr(line, "libddnatv-hook.so") ||
        sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s", &ranges[n][0], &ranges[n][1], perms) != 3 || perms[2] != 'x')
      continue;
    n++;
  }
  if (f) fclose(f);
  return n;
}

// A thread stopped in the hook short of such a call is stepped on to it (and stopped before it), so that the
// restore finds the deadline in the call's arguments and moves it (marked_deadline()). Left where it was, it
// would make the call after the restore with a deadline it worked out on the old kernel's clock. A thread
// that cannot be brought there gives the save up (give_up()): the session runs on, and pending signals are
// not part of a snapshot, so one the stepping took from the thread is given back first.
static void step_to_call(pid_t tid, struct user_pt_regs *r, uint64_t ranges[][2], int nranges) {
  int inside = 0;
  for (int i = 0; i < nranges; i++) inside |= r->pc >= ranges[i][0] && r->pc < ranges[i][1];
  if (!inside) return;
  for (int n = 0; n < 4096; n++) {
    uint32_t insn = 0;
    int status;
    if (peek_mem(r->pc, &insn, sizeof(insn)) != (long)sizeof(insn))
      give_up("thread %d: its code could not be read while stepping it to a call", tid);
    if (insn == SVC_0) {
      if (n) say("thread %d stepped %d instructions on to a call (nr %llu)", tid, n, (unsigned long long)r->regs[8]);
      return;
    }
    begin_dump_changes();
    int stepped = step_stopped(tid, &status);
    if (stepped == STEP_MASK_LOST) incomplete("thread %d: could not restore signal mask: %s", tid, strerror(errno));
    if (stepped < 0) give_up("thread %d could not be stepped to a call: %s", tid, strerror(errno));
    if (!stepped) {
      // let go of the thread with the signal it stopped for: delivered as it came, siginfo and all
      int sig = WSTOPSIG(status);
      if (ptrace(PTRACE_DETACH, tid, 0, (void *)(long)sig) != 0) {
        siginfo_t info;
        if ((ptrace(PTRACE_GETSIGINFO, tid, 0, &info) != 0 || syscall(SYS_rt_tgsigqueueinfo, target, tid, sig, &info) != 0) &&
            syscall(SYS_tgkill, target, tid, sig) != 0)
          say("thread %d: signal %d could not be given back: %s", tid, sig, strerror(errno));
      }
      give_up("thread %d took signal %d while being stepped to a call; the session runs on, try again", tid, sig);
    }
    if (regs_get(tid, NT_PRSTATUS, r, sizeof(*r)) != 0) give_up("thread %d: registers unreadable while stepping", tid);
  }
  give_up("thread %d did not come to a call within 4096 instructions; the session runs on, try again", tid);
}

// Every thread of the set stepped on before anything is saved: what a stepped thread writes (shared memory
// among it) must be in the snapshot of whichever process holds it.
static void step_all_to_calls(const pid_t *pids, int count) {
  for (int p = 0; p < count; p++) {
    check_dump_cancelled();
    char path[96];
    target = pids[p];
    snprintf(path, sizeof(path), "/proc/%d/mem", target);
    mem_fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
    if (mem_fd < 0) continue;
    uint64_t hook[8][2];
    int nhook = hook_code(hook, 8);
    for (int i = 0; nhook && i < nseized; i++) {
      struct user_pt_regs r;
      // the hook moves deadlines in its SIGSYS handler, which runs with SIGSYS blocked
      snprintf(path, sizeof(path), "/proc/%d/task/%d/status", target, seized[i]);
      if (!(status_hex(path, "SigBlk:") & (1ULL << (SIGSYS - 1)))) continue;
      if (regs_get(seized[i], NT_PRSTATUS, &r, sizeof(r)) == 0) step_to_call(seized[i], &r, hook, nhook);
    }
    syscall(SYS_close, mem_fd);
    mem_fd = -1;
  }
}

static void dump_threads(struct snap_proc *p, const pid_t *tids, int count) {
  nthreads = 0;
  for (int i = 0; i < count; i++) {
    check_dump_cancelled();
    pid_t tid = tids[i];
    char path[96];
    snprintf(path, sizeof(path), "/proc/%d/task/%d", target, tid);
    struct stat st;
    if (stat(path, &st) != 0) continue;
    if (nthreads == MAX_THREADS) die("too many threads in %d", target);
    struct snap_thread *t = &threads[nthreads++];
    memset(t, 0, sizeof(*t));
    t->tid = tid;
    t->main = tid == target;
    if (regs_get(tid, NT_PRSTATUS, &t->regs, sizeof(t->regs)) != 0) die("regs %d", tid);
    if (regs_get(tid, NT_PRFPREG, &t->fp, sizeof(t->fp)) != 0) die("fp regs %d", tid);
    if (regs_get(tid, NT_ARM_TLS, &t->tls, sizeof(t->tls)) != 0) die("tls %d", tid);
    snprintf(path, sizeof(path), "/proc/%d/task/%d/status", target, tid);
    t->sigmask = status_hex(path, "SigBlk:");
    struct robust_list_head *head = NULL;
    size_t len = 0;
    if (syscall(SYS_get_robust_list, tid, &head, &len) == 0) {
      t->robust_head = (uint64_t)head;
      t->robust_len = len;
    }
    uint64_t scratch = (t->regs.sp - 512) & ~15ULL;
    if (inject_saved(tid, SYS_sigaltstack, 0, (long)scratch, 0, 0) == 0) peek_mem(scratch, &t->altstack, sizeof(t->altstack));
    else t->altstack.ss_flags = SS_DISABLE;
    snprintf(path, sizeof(path), "/proc/%d/task/%d/comm", target, tid);
    read_text(path, t->comm, sizeof(t->comm));
    t->comm[strcspn(t->comm, "\n")] = 0;
    say("thread %d (%s) pc %llx lr %llx sp %llx", tid, t->comm, (unsigned long long)t->regs.pc,
        (unsigned long long)t->regs.regs[30], (unsigned long long)t->regs.sp);
  }
  assign_ctids();
  char own_libc[64], its_libc[64];
  libc_of(getpid(), own_libc);
  libc_of(target, its_libc);
  uint64_t clear = own_libc[0] && !strcmp(own_libc, its_libc) ? cleartid_distance() : 0;
  if (!clear) say("which word glibc clears when a thread ends is unknown (libc %s, ours %s)", its_libc, own_libc);
  for (int i = 0; i < nthreads && clear; i++)
    if (threads[i].ctid) threads[i].cleartid = threads[i].tls - clear;
  p->nthreads = nthreads;
}

static void dump_process_info(struct snap_proc *p) {
  struct user_pt_regs regs;
  regs_get(target, NT_PRSTATUS, &regs, sizeof(regs));
  uint64_t scratch = (regs.sp - 1024) & ~15ULL;
  for (int sig = 1; sig <= 64; sig++) {
    if (sig == SIGKILL || sig == SIGSTOP) continue;
    if (inject_saved(target, SYS_rt_sigaction, sig, 0, (long)scratch, 8) == 0) peek_mem(scratch, &p->act[sig], sizeof(p->act[sig]));
  }
  p->brk = (uint64_t)inject_saved(target, SYS_brk, 0, 0, 0, 0);
  char path[64], text[4096];
  snprintf(path, sizeof(path), "/proc/%d/stat", target);
  if (read_text(path, text, sizeof(text)) > 0) {
    char *s = strrchr(text, ')');
    int ppid = 0, pgid = 0, sid = 0;
    if (s) sscanf(s + 2, "%*c %d %d %d", &ppid, &pgid, &sid);
    p->vppid = seen_as(ppid);
    p->vpgid = seen_as(pgid);
    p->vsid = seen_as(sid);
    // fields 22, 26-28 and 45-51 of the line, counted from the state (field 3) after the name
    unsigned long long f[52] = {0};
    int n = 3;
    for (char *t = s ? s + 2 : NULL; t && *t && n < 52; n++) {
      f[n] = strtoull(t + 0, NULL, 10);
      t = strchr(t, ' ');
      if (t) t++;
    }
    if (n >= 52) {
      uint64_t start = pm_start_time(seen_starts, p->vpid, target, f[22]);
      p->start_lo = (uint32_t)start;
      p->start_hi = (uint32_t)(start >> 32);
      const int at[10] = {26, 27, 45, 46, 47, 28, 48, 49, 50, 51};
      for (int i = 0; i < 10; i++) p->layout[i] = f[at[i]];
      p->layout_read = 1;
    }
  }
  snprintf(path, sizeof(path), "/proc/%d/auxv", target);
  int auxv = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
  if (auxv >= 0) {
    long got = syscall(SYS_read, auxv, p->auxv, sizeof(p->auxv));
    p->auxv_len = got > 0 ? (uint32_t)got : 0;
    syscall(SYS_close, auxv);
  }
  snprintf(path, sizeof(path), "/proc/%d/cwd", target);
  host_readlink(path, p->cwd, sizeof(p->cwd));
  snprintf(path, sizeof(path), "/proc/%d/comm", target);
  read_text(path, p->comm, sizeof(p->comm));
  p->comm[strcspn(p->comm, "\n")] = 0;
  snprintf(path, sizeof(path), "/proc/%d/cmdline", target);
  int cmdline_len = read_text(path, p->cmdline, sizeof(p->cmdline));
  p->cmdline_len = cmdline_len > 0 ? cmdline_len : 0;
  for (int r = 0; r < RLIM_NLIMITS; r++)
    if (syscall(SYS_prlimit64, target, r, NULL, &p->limits[r]) == 0) p->limits_read |= 1u << r;
  snprintf(path, sizeof(path), "/proc/%d/status", target);
  p->umask_value = (int)status_field(path, "Umask:", 8);
}

// The files the saved processes had open or mapped (a game's data, the libraries). Their pages stay in the
// page cache after the processes are gone, and a restore would then have the kernel free gigabytes of them
// while it allocates as much: critical memory pressure to a device's low-memory killer. They are let go when
// the session has been saved, so that the memory is free before a restore asks for it.
static char **used_files;
static int nused, used_cap;
static uint32_t used_seen[1 << 15];

static void file_used(const char *path) {
  if (path[0] != '/' || !strncmp(path, "/dev/", 5) || !strncmp(path, "/proc/", 6) || !strncmp(path, "/sys/", 5)) return;
  uint32_t h = 2166136261u;
  for (const char *c = path; *c; c++) h = (h ^ (uint8_t)*c) * 16777619u;
  if (!h) h = 1;
  uint32_t mask = (uint32_t)(sizeof(used_seen) / sizeof(used_seen[0])) - 1;
  for (uint32_t at = h & mask, tries = 0; tries < 64; at = (at + 1) & mask, tries++) {
    if (used_seen[at] == h) return;
    if (!used_seen[at]) {
      used_seen[at] = h;
      break;
    }
  }
  if (nused == used_cap) {
    used_cap = used_cap ? used_cap * 2 : 1024;
    used_files = realloc(used_files, (size_t)used_cap * sizeof(*used_files));
    if (!used_files) die("out of memory");
  }
  used_files[nused++] = strdup(path);
}

static long meminfo_mb(const char *key) {
  char text[2048];
  int fd = open("/proc/meminfo", O_RDONLY | O_CLOEXEC);
  ssize_t n = fd < 0 ? -1 : read(fd, text, sizeof(text) - 1);
  if (fd >= 0) close(fd);
  if (n <= 0) return -1;
  text[n] = 0;
  const char *at = strstr(text, key);
  return at ? atol(at + strlen(key)) / 1024 : -1;
}

static void drop_file_cache(const int *pids, int count) {
  // their memory goes as they finish dying; pages still mapped are not let go
  for (int waited = 0; waited < 300; waited++) {
    int alive = 0;
    for (int i = 0; i < count && !alive; i++) {
      char path[64], text[32];
      snprintf(path, sizeof(path), "/proc/%d/statm", pids[i]);
      int fd = open(path, O_RDONLY | O_CLOEXEC);
      ssize_t n = fd < 0 ? -1 : read(fd, text, sizeof(text) - 1);
      if (fd >= 0) close(fd);
      if (n > 0 && text[0] != '0') alive = 1;
    }
    if (!alive) break;
    usleep(10000);
  }
  long before = meminfo_mb("Cached:");
  int dropped = 0;
  for (int i = 0; i < nused; i++) {
    int fd = open(used_files[i], O_RDONLY | O_CLOEXEC | O_NONBLOCK | O_NOCTTY);
    if (fd < 0) continue;
    struct stat st;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED) == 0) dropped++;
    close(fd);
  }
  fprintf(stderr, "ddsnap: page cache of %d files let go: %ld MB cached before, %ld MB after, %ld MB free\n",
          dropped, before, meminfo_mb("Cached:"), meminfo_mb("MemFree:"));
}

static int page_is_zero(const char *p, size_t size) {
  uint64_t first;
  memcpy(&first, p, sizeof(first));
  return first == 0 && memcmp(p, p + sizeof(first), size - sizeof(first)) == 0;
}

static int add_run(uint64_t addr, uint64_t len, uint64_t off) {
  if ((size_t)nruns == runs_cap) {
    runs_cap = runs_cap ? runs_cap * 2 : 4096;
    runs = realloc(runs, runs_cap * sizeof(*runs));
    if (!runs) die("out of memory");
  }
  runs[nruns++] = (struct snap_run){addr, len, off};
  return nruns - 1;
}

/* ------------------------------------------------------------- objects */

static int obj_find(uint64_t dev, uint64_t ino) {
  for (int i = 0; i < set.nobjs; i++)
    if (objs[i].dev == dev && objs[i].ino == ino) return i;
  return -1;
}

// eventfds, timerfds, signalfds, epoll sets and the like all share one anonymous inode, so the inode says
// nothing. flock locks belong to the open file description: with one description holding an exclusive lock
// on that shared inode, a non-blocking lock through another descriptor succeeds only if it is the same one.
static int anon_dups[MAX_OBJS];

// One call per candidate of the same kind: a wineserver holds thousands of timerfds.
static int anon_find(int ofd, const char *link) {
  if (flock(ofd, LOCK_EX | LOCK_NB) != 0) return -1;
  int found = -1;
  for (int i = 0; i < set.nobjs && found < 0; i++) {
    if (anon_dups[i] < 0 || strcmp(objs[i].path, link)) continue;
    if (flock(anon_dups[i], LOCK_EX | LOCK_NB) == 0) found = i;
  }
  flock(ofd, LOCK_UN);
  return found;
}

// held by the restorer until the restored program runs: a saved descriptor there would be lost
static int restorer_fd(int fd) { return fd == TRACE_FD || fd == PIDMAP_FD || fd == BARRIER_FD || fd >= OBJ_FD_BASE; }

static int anon_link(const char *link) { return !strncmp(link, "anon_inode:", 11); }

static int obj_new(int kind, uint64_t dev, uint64_t ino) {
  if (set.nobjs == MAX_OBJS) refuse("the session holds more than %d objects (descriptions, sockets, shared files)", MAX_OBJS);
  struct snap_obj *o = &objs[set.nobjs];
  memset(o, 0, sizeof(*o));
  o->id = set.nobjs;
  o->kind = kind;
  o->dev = dev;
  o->ino = ino;
  o->peer = -1;
  o->pidfd_vpid = 0;
  o->holder = -1;
  return set.nobjs++;
}

static uint64_t objdata_off;

static void obj_append(struct snap_obj *o, const void *buf, size_t len) {
  begin_dump_changes();
  if (o->data_len == 0) o->data_off = objdata_off;
  write_all(objdata, buf, len);
  o->data_len += len;
  objdata_off += len;
  // sent to storage and dropped from the cache as it grows, like the pages (see write_pages())
  static uint64_t flushed;
  while (objdata_off - flushed >= FLUSH_WINDOW) {
    syscall(SYS_sync_file_range, objdata, (off_t)flushed, (off_t)FLUSH_WINDOW,
            SYNC_FILE_RANGE_WAIT_BEFORE | SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER);
    posix_fadvise(objdata, (off_t)flushed, (off_t)FLUSH_WINDOW, POSIX_FADV_DONTNEED);
    flushed += FLUSH_WINDOW;
  }
}

#define MEMFILE_SPARSE 1  // OBJ_MEMFILE flags: its data is pieces, each an {offset, length} header and the bytes
#define MEMFILE_PARTIAL 2  // ... its data came from a private view of it, until a fuller source is met

static int all_zero(const char *p, size_t n) {
  size_t i = 0;
  for (; i + sizeof(uint64_t) <= n; i += sizeof(uint64_t))
    if (*(const uint64_t *)(p + i)) return 0;
  for (; i < n; i++)
    if (p[i]) return 0;
  return 1;
}

// Copies a memory file's contents through a descriptor that refers to it: only what holds data. A file can
// be far larger than what is in it (Wine reserves gigabytes of shared memory and touches a little).
static void save_contents(struct snap_obj *o, int fd) {
  struct stat st;
  if (fstat(fd, &st) != 0) return;
  o->size = (uint64_t)st.st_size;
  o->flags = MEMFILE_SPARSE;
  // fd can share the program's open file: its offset is put back for a save that is given up
  long pos = syscall(SYS_lseek, fd, 0L, SEEK_CUR);
  char *buf = malloc(CHUNK);
  for (uint64_t at = 0; at < o->size;) {
    long data = syscall(SYS_lseek, fd, (long)at, SEEK_DATA);
    if (data == -ENXIO) break;  // only holes from here
    if (data < 0) data = (long)at;  // no SEEK_DATA: everything counts
    long hole = syscall(SYS_lseek, fd, data, SEEK_HOLE);
    if (hole <= data || (uint64_t)hole > o->size) hole = (long)o->size;
    for (uint64_t off = (uint64_t)data; off < (uint64_t)hole;) {
      size_t step = (uint64_t)hole - off > CHUNK ? CHUNK : (uint64_t)hole - off;
      long n = syscall(SYS_pread64, fd, buf, step, off);
      if (n <= 0) break;
      if (!all_zero(buf, (size_t)n)) {
        uint64_t head[2] = {off, (uint64_t)n};
        obj_append(o, head, sizeof(head));
        obj_append(o, buf, (size_t)n);
      }
      off += (uint64_t)n;
    }
    at = (uint64_t)hole;
  }
  free(buf);
  if (pos >= 0) syscall(SYS_lseek, fd, pos, SEEK_SET);
  o->sigmask = (uint64_t)syscall(SYS_fcntl, fd, F_GET_SEALS);
}

static char *fdinfo_field(char *text, const char *key) {
  char *p = strstr(text, key);
  return p ? p + strlen(key) : NULL;
}

// Holds a dup of every socket so their queues can be drained and their peers found after all are known.
static int sock_dups[MAX_OBJS];

static int take_eventfd(int fd, uint64_t *got) {
  struct pollfd ready = {.fd = fd, .events = POLLIN};
  return poll(&ready, 1, 0) == 1 && syscall(SYS_read, fd, got, sizeof(*got)) == (long)sizeof(*got);
}

static int eventfd_semaphore(int fd, const char *reported, uint64_t count) {
  if (reported) return atoi(reported) == 1;
  if (count > UINT32_MAX) return 0;
  uint64_t add = 2, got = 0;
  if (syscall(SYS_write, fd, &add, sizeof(add)) != (long)sizeof(add)) return 0;
  if (!take_eventfd(fd, &got)) return 0;
  if (got == 1) {
    take_eventfd(fd, &got);
    return 1;
  }
  got = got > add ? got - add : 0;
  if (got) syscall(SYS_write, fd, &got, sizeof(got));
  return 0;
}

static int can_read(int fd) {
  long flags = syscall(SYS_fcntl, fd, F_GETFL);
  return flags >= 0 && !(flags & O_PATH) && (flags & O_ACCMODE) != O_WRONLY;
}

static int memfile_link(const char *link) {
  return strstr(link, "(deleted)") || !strncmp(link, "/memfd:", 7) || strstr(link, "/shm/");
}

// Returns the object a descriptor refers to, creating it on first sight; -1 for ordinary files.
static int classify(int ofd, const char *link, const char *info, int owner_index, int fdnum) {
  (void)fdnum;
  struct stat st;
  if (fstat(ofd, &st) != 0) return -1;
  int anon = anon_link(link);
  int existing = anon ? anon_find(ofd, link) : obj_find((uint64_t)st.st_dev, (uint64_t)st.st_ino);
  if (existing >= 0 && objs[existing].kind == OBJ_MEMFILE && (objs[existing].flags & MEMFILE_PARTIAL) && can_read(ofd)) {
    objs[existing].data_len = 0;
    save_contents(&objs[existing], ofd);  // first seen through a private view of it
  }
  if (existing >= 0) {
    if (objs[existing].holder < 0) objs[existing].holder = owner_index;
    return existing;
  }
  char text[8192];
  snprintf(text, sizeof(text), "%.8000s", info);  // the fields read here come first
  int kind = OBJ_NULL;
  if (S_ISFIFO(st.st_mode)) kind = OBJ_PIPE;
  else if (S_ISSOCK(st.st_mode)) kind = OBJ_UNIX;
  else if (!strcmp(link, "anon_inode:[eventfd]")) kind = OBJ_EVENTFD;
  else if (!strcmp(link, "anon_inode:[timerfd]")) kind = OBJ_TIMERFD;
  else if (!strcmp(link, "anon_inode:[signalfd]")) kind = OBJ_SIGNALFD;
  else if (!strcmp(link, "anon_inode:[eventpoll]")) kind = OBJ_EPOLL;
  else if (!strcmp(link, "anon_inode:inotify")) kind = OBJ_INOTIFY;
  else if (!strcmp(link, "anon_inode:[pidfd]")) kind = OBJ_PIDFD;
  else if (S_ISCHR(st.st_mode)) kind = OBJ_DEV;
  else if (S_ISREG(st.st_mode) && memfile_link(link))
    kind = OBJ_MEMFILE;
  else return -1;  // ordinary files are reopened by path per descriptor
  int id = obj_new(kind, anon ? 0 : (uint64_t)st.st_dev, anon ? 0 : (uint64_t)st.st_ino);
  if (anon) anon_dups[id] = (int)syscall(SYS_fcntl, ofd, F_DUPFD_CLOEXEC, 0);
  struct snap_obj *o = &objs[id];
  snprintf(o->path, sizeof(o->path), "%s", link);
  char *f;
  switch (kind) {
    case OBJ_PIPE: {
      // The pending data is copied, not read: ofd shares the program's open file, its flags and its data,
      // and a save that fails leaves the program running on them (a Wine client whose server pipe turned
      // nonblocking and empty ends with "wine client error ... read: Resource temporarily unavailable").
      char p2[64];
      snprintf(p2, sizeof(p2), "/proc/self/fd/%d", ofd);
      int r = (int)syscall(SYS_openat, AT_FDCWD, p2, O_RDONLY | O_NONBLOCK | O_CLOEXEC, 0);
      if (r < 0) break;
      int copy[2];
      if (pipe2(copy, O_CLOEXEC | O_NONBLOCK) == 0) {
        long size = syscall(SYS_fcntl, r, F_GETPIPE_SZ);
        if (size > 0) syscall(SYS_fcntl, copy[1], F_SETPIPE_SZ, size);
        char buf[65536];
        long n;
        if (tee(r, copy[1], SIZE_MAX, SPLICE_F_NONBLOCK) > 0)
          while ((n = syscall(SYS_read, copy[0], buf, sizeof(buf))) > 0) obj_append(o, buf, (size_t)n);
        close(copy[0]);
        close(copy[1]);
      }
      close(r);
      break;
    }
    case OBJ_UNIX: {
      int v = 0;
      socklen_t l = sizeof(v);
      getsockopt(ofd, SOL_SOCKET, SO_DOMAIN, &v, &l);
      o->sodomain = v;
      l = sizeof(v);
      getsockopt(ofd, SOL_SOCKET, SO_TYPE, &v, &l);
      o->sotype = v;
      l = sizeof(v);
      v = 0;
      getsockopt(ofd, SOL_SOCKET, SO_ACCEPTCONN, &v, &l);
      o->listening = v;
      if (o->sodomain != AF_UNIX) {
        // An IP socket keeps its own and its peer's address (raw sockaddr) in name and peer_name; a netlink
        // socket its address (the groups it listens to) and protocol.
        o->kind = OBJ_SOCKET;
        if (o->sodomain == AF_NETLINK) {
          l = sizeof(v);
          if (getsockopt(ofd, SOL_SOCKET, SO_PROTOCOL, &v, &l) == 0) o->sockproto = v;
          struct sockaddr_nl a;
          socklen_t al = sizeof(a);
          if (getsockname(ofd, (struct sockaddr *)&a, &al) == 0 && al <= sizeof(o->name)) {
            o->namelen = (int)al;
            memcpy(o->name, &a, al);
          }
          break;
        }
        if (o->sodomain != AF_INET && o->sodomain != AF_INET6) break;
        v = 0;
        l = sizeof(v);
        if (o->sotype == SOCK_STREAM && getsockopt(ofd, IPPROTO_TCP, TCP_NODELAY, &v, &l) == 0) o->nodelay = v;
        struct sockaddr_storage s;
        socklen_t sl = sizeof(s);
        if (getsockname(ofd, (struct sockaddr *)&s, &sl) == 0 && sl <= sizeof(o->name)) {
          o->namelen = (int)sl;
          memcpy(o->name, &s, sl);
        }
        sl = sizeof(s);
        if (!o->listening && getpeername(ofd, (struct sockaddr *)&s, &sl) == 0 && sl <= sizeof(o->peer_name)) {
          o->peer_namelen = (int)sl;
          memcpy(o->peer_name, &s, sl);
          if (o->sotype == SOCK_STREAM) sock_dups[id] = (int)syscall(SYS_fcntl, ofd, F_DUPFD_CLOEXEC, 0);
        }
        break;
      }
      struct sockaddr_un a;
      socklen_t al = sizeof(a);
      memset(&a, 0, sizeof(a));
      if (getsockname(ofd, (struct sockaddr *)&a, &al) == 0 && al > sizeof(sa_family_t)) {
        o->namelen = (int)(al - sizeof(sa_family_t));
        memcpy(o->name, a.sun_path, (size_t)o->namelen);
      }
      if (!o->listening) {
        al = sizeof(a);
        memset(&a, 0, sizeof(a));
        int connected = getpeername(ofd, (struct sockaddr *)&a, &al) == 0;
        // A peer with a name is a server; it is inside the set only if one of the set's listeners has that name.
        if (connected && al > sizeof(sa_family_t)) {
          o->external = 1;
          o->peer_namelen = (int)(al - sizeof(sa_family_t));
          memcpy(o->peer_name, a.sun_path, (size_t)o->peer_namelen);
        }
        if (!connected && o->sotype == SOCK_STREAM) o->external = 2;  // unconnected
      }
      int d = (int)syscall(SYS_fcntl, ofd, F_DUPFD_CLOEXEC, 0);
      sock_dups[id] = d;
      break;
    }
    case OBJ_EVENTFD:
      if ((f = fdinfo_field(text, "eventfd-count:"))) o->evcount = (int64_t)strtoull(f, NULL, 16);
      if (eventfd_semaphore(ofd, fdinfo_field(text, "eventfd-semaphore:"), (uint64_t)o->evcount)) o->flags = EFD_SEMAPHORE;
      break;
    case OBJ_TIMERFD: {
      if ((f = fdinfo_field(text, "clockid:"))) o->clockid = atoi(f);
      long long s1 = 0, n1 = 0, s2 = 0, n2 = 0;
      if ((f = fdinfo_field(text, "it_value:"))) sscanf(f, " (%lld, %lld)", &s1, &n1);
      if ((f = fdinfo_field(text, "it_interval:"))) sscanf(f, " (%lld, %lld)", &s2, &n2);
      o->its.it_value.tv_sec = s1;
      o->its.it_value.tv_nsec = n1;
      o->its.it_interval.tv_sec = s2;
      o->its.it_interval.tv_nsec = n2;
      if ((f = fdinfo_field(text, "ticks:"))) o->evcount = (int64_t)strtoull(f, NULL, 10);  // expired, not yet read
      break;
    }
    case OBJ_SIGNALFD:
      if ((f = fdinfo_field(text, "sigmask:"))) o->sigmask = strtoull(f, NULL, 16);
      break;
    case OBJ_PIDFD:
      if ((f = fdinfo_field(text, "Pid:"))) o->pidfd_vpid = seen_as(atoi(f));
      break;
    case OBJ_MEMFILE:
      o->deleted = strstr(link, "(deleted)") != NULL || !strncmp(link, "/memfd:", 7);
      save_contents(o, ofd);
      if (!can_read(ofd)) o->flags |= MEMFILE_PARTIAL;
      break;
    default:
      break;
  }
  o->holder = owner_index;
  return id;
}

static void dump_fds(struct snap_proc *p, int owner_index) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/fd", target);
  DIR *d = opendir(path);
  if (!d) die("open %s", path);
  struct dirent *e;
  nfds = 0;
  while ((e = readdir(d))) {
    check_dump_cancelled();
    if (e->d_name[0] == '.') continue;
    if (nfds == MAX_FDS) refuse("process %d holds more than %d descriptors", target, MAX_FDS);
    struct snap_fd *s = &fds[nfds];
    memset(s, 0, sizeof(*s));
    s->fd = atoi(e->d_name);
    if (restorer_fd(s->fd)) refuse("process %d holds descriptor %d, where a restore keeps its own", target, s->fd);
    s->obj = -1;
    char link[96];
    static char info[1 << 20];  // an epoll set lists every registration; a wineserver has hundreds
    snprintf(link, sizeof(link), "/proc/%d/fd/%d", target, s->fd);
    host_readlink(link, s->path, sizeof(s->path));
    snprintf(link, sizeof(link), "/proc/%d/fdinfo/%d", target, s->fd);
    read_text(link, info, sizeof(info));
    char *f;
    if ((f = fdinfo_field(info, "pos:"))) s->pos = strtoll(f, NULL, 10);
    int flags = 0;
    if ((f = fdinfo_field(info, "flags:"))) flags = (int)strtol(f, NULL, 8);
    s->status_flags = flags & ~O_CLOEXEC;
    s->cloexec = (flags & O_CLOEXEC) != 0;
    int ofd = (int)syscall(SYS_pidfd_getfd, pid_fd, s->fd, 0);
    if (ofd >= 0) {
      s->obj = classify(ofd, s->path, info, owner_index, s->fd);
      if (s->obj >= 0 && objs[s->obj].kind == OBJ_EPOLL) {
        // tfd: N events: E data: D pos:P ino:I sdev:S
        char *line = info;
        while ((line = strstr(line, "tfd:"))) {
          if (set.nepoll == MAX_EPOLL) refuse("the session holds more than %d epoll registrations", MAX_EPOLL);
          struct snap_epoll *ep = &epolls[set.nepoll++];
          memset(ep, 0, sizeof(*ep));
          ep->epoll_obj = s->obj;
          ep->owner = owner_index;
          unsigned long long data = 0;
          sscanf(line, "tfd: %d events: %x data: %llx", &ep->tfd, &ep->events, &data);
          ep->data = data;
          line += 4;
        }
      }
      syscall(SYS_close, ofd);
    }
    if (s->obj >= 0) s->kind = FD_OBJ;
    else if (s->path[0] == '/' && !strstr(s->path, "(deleted)")) s->kind = FD_FILE;
    else s->kind = FD_NULL;
    if (s->kind == FD_FILE) {
      file_used(s->path);
      char stage[PATH_LEN];
      if (canonical_stage_path(s->path, stage, sizeof(stage))) memcpy(s->path, stage, strlen(stage) + 1);
    }
    nfds++;
  }
  closedir(d);
  p->nfds = nfds;
}

// A shared memory segment's contents from a mapping of it: the file's when it can be opened, else what the
// mapping shows. A private view shows the file only where it was never written, and only its own range: an
// object filled from one is filled again from the first shared mapping or descriptor of the file met later.
static int gpu_mapping(const char *path) { return strstr(path, "kgsl-3d0") != NULL; }

// A dma-buf has no path a restore could open. Shared with a process whose Vulkan shim saves its GPU state,
// only its place is kept, as for the GPU's own memory: the shim rebuilds its buffers and exchanges them anew
// through the broker. Another user (a native game's GL buffers, a process without the shim) would come back
// to empty memory: that session is refused.
static int dmabuf_mapping(const char *path) { return !strncmp(path, "/dmabuf:", 8); }

static int held_descriptor(uint64_t dev, uint64_t ino);

static void memfile_fill(struct snap_obj *o, const struct snap_vma *v, char *buf, int shared) {
  char mp[96];
  snprintf(mp, sizeof(mp), "/proc/%d/map_files/%" PRIx64 "-%" PRIx64, target, v->start, v->end);
  int mf = (int)syscall(SYS_openat, AT_FDCWD, mp, O_RDONLY | O_CLOEXEC, 0);
  if (mf < 0) mf = held_descriptor(o->dev, o->ino);
  o->data_len = 0;
  if (mf >= 0) {
    save_contents(o, mf);
    syscall(SYS_close, mf);
    return;
  }
  // Shared memory is kept as the pieces that hold something: what was never written stays a hole in the
  // snapshot and in the memory a restore makes.
  o->flags = shared ? MEMFILE_SPARSE : MEMFILE_SPARSE | MEMFILE_PARTIAL;
  o->size = v->offset + (v->end - v->start);
  // GPU memory (the driver's buffers, most of them abandoned by now): only the pages the process has in its
  // page table. Reading the others would have the driver back them, with memory that cannot move and that a
  // device may be short of; what the GPU alone wrote is the shim's to save.
  int gpu = gpu_mapping(v->path);
  int pagemap = -1;
  if (gpu) {
    snprintf(mp, sizeof(mp), "/proc/%d/pagemap", target);
    pagemap = (int)syscall(SYS_openat, AT_FDCWD, mp, O_RDONLY | O_CLOEXEC, 0);
  }
  static uint64_t present[CHUNK / 4096];
  // Pages of the memory that were swapped out are brought back first (asking does not make absent ones
  // exist), so that what mincore() then reports absent was never written.
  int sparse = 0;
  uint64_t scratch = 0;
  struct user_pt_regs at;
  if (!gpu && svc_addr && v->end - v->start >= (1u << 20) && regs_get(target, NT_PRSTATUS, &at, sizeof(at)) == 0) {
    scratch = (at.sp - 2048) & ~15ULL;
    sparse = inject(target, SYS_madvise, (long)v->start, (long)(v->end - v->start), MADV_WILLNEED, 0) == 0;
  }
  for (uint64_t a = v->start; a < v->end; a += CHUNK) {
    check_dump_cancelled();
    size_t step = v->end - a > CHUNK ? CHUNK : v->end - a;
    if (gpu) {
      size_t pages = step / 4096;
      memset(buf, 0, step);
      if (pagemap >= 0 && (v->prot & PROT_READ) &&
          syscall(SYS_pread64, pagemap, present, pages * 8, (off_t)(a / 4096 * 8)) == (long)(pages * 8))
        for (size_t i = 0; i < pages;) {
          if (!(present[i] >> 63)) {
            i++;
            continue;
          }
          size_t j = i;
          while (j < pages && (present[j] >> 63)) j++;
          if (peek_mem(a + i * 4096, buf + i * 4096, (j - i) * 4096) != (long)((j - i) * 4096)) memset(buf + i * 4096, 0, (j - i) * 4096);
          i = j;
        }
    } else if (!(v->prot & PROT_READ)) {
      memset(buf, 0, step);
    } else if (sparse) {
      // Shared memory through a process's mapping: only the pages that exist. Reading a page that was never
      // written makes it exist, and a table mapped large and used little (the native hook's, 32 MB in every
      // process) then costs gigabytes while the session is saved.
      memset(buf, 0, step);
      for (size_t w = 0; w < step; w += SPARSE_WINDOW) {
        size_t wlen = step - w > SPARSE_WINDOW ? SPARSE_WINDOW : step - w, pages = wlen / 4096;
        unsigned char vec[SPARSE_WINDOW / 4096];
        if (inject(target, SYS_mincore, (long)(a + w), (long)wlen, (long)scratch, 0) != 0 ||
            peek_mem(scratch, vec, pages) != (long)pages)
          memset(vec, 1, pages);
        for (size_t i = 0; i < pages;) {
          if (!(vec[i] & 1)) {
            i++;
            continue;
          }
          size_t j = i;
          while (j < pages && (vec[j] & 1)) j++;
          if (peek_mem(a + w + i * 4096, buf + w + i * 4096, (j - i) * 4096) != (long)((j - i) * 4096))
            memset(buf + w + i * 4096, 0, (j - i) * 4096);
          i = j;
        }
      }
    } else if (peek_mem(a, buf, step) != (long)step) {
      memset(buf, 0, step);
    }
    for (size_t b = 0; b < step; b += SAVED_BLOCK) {
      size_t len = step - b > SAVED_BLOCK ? SAVED_BLOCK : step - b;
      if (all_zero(buf + b, len)) continue;
      uint64_t head[2] = {v->offset + (a - v->start) + b, len};
      obj_append(o, head, sizeof(head));
      obj_append(o, buf + b, len);
    }
  }
  if (pagemap >= 0) syscall(SYS_close, pagemap);
}

// Deleted files a process of the set holds open or maps shared: a save keeps those whole, from that
// descriptor or mapping, so a private view of one can come back as a view of it.
static struct shared_holder {
  uint64_t dev, ino;
  pid_t pid;
  int fd;
} *shared_files;
static int nshared_files, shared_files_room;

static int shared_file(uint64_t dev, uint64_t ino) {
  for (int i = 0; i < nshared_files; i++)
    if (shared_files[i].dev == dev && shared_files[i].ino == ino) return 1;
  return 0;
}

static void note_shared_file(uint64_t dev, uint64_t ino, pid_t pid, int fd) {
  int i = 0;
  while (i < nshared_files && (shared_files[i].dev != dev || shared_files[i].ino != ino)) i++;
  if (i < nshared_files && (shared_files[i].fd >= 0 || fd < 0)) return;
  if (i == shared_files_room) {
    int room = shared_files_room ? shared_files_room * 2 : 256;
    struct shared_holder *grown = realloc(shared_files, (size_t)room * sizeof(*grown));
    if (!grown && vk_nasked) die("out of memory");
    if (!grown) give_up("out of memory");
    shared_files = grown;
    shared_files_room = room;
  }
  shared_files[i].dev = dev;
  shared_files[i].ino = ino;
  shared_files[i].pid = pid;
  shared_files[i].fd = fd;
  if (i == nshared_files) nshared_files++;
}

static int held_descriptor(uint64_t dev, uint64_t ino) {
  for (int i = 0; i < nshared_files; i++) {
    if (shared_files[i].dev != dev || shared_files[i].ino != ino) continue;
    if (shared_files[i].fd < 0) return -1;
    int pidfd = (int)syscall(SYS_pidfd_open, shared_files[i].pid, 0);
    if (pidfd < 0) return -1;
    int fd = (int)syscall(SYS_pidfd_getfd, pidfd, shared_files[i].fd, 0);
    syscall(SYS_close, pidfd);
    struct stat st;
    if (fd >= 0 && fstat(fd, &st) == 0 && (uint64_t)st.st_dev == dev && (uint64_t)st.st_ino == ino) return fd;
    if (fd >= 0) syscall(SYS_close, fd);
    return -1;
  }
  return -1;
}

static void note_shared_files(const pid_t *pids, int count) {
  nshared_files = 0;
  char path[PATH_LEN + 64], link[PATH_LEN], line[1024 + PATH_LEN];
  for (int i = 0; i < count; i++) {
    snprintf(path, sizeof(path), "/proc/%d/fd", pids[i]);
    DIR *d = opendir(path);
    struct dirent *e;
    while (d && (e = readdir(d))) {
      if (e->d_name[0] == '.') continue;
      snprintf(path, sizeof(path), "/proc/%d/fd/%s", pids[i], e->d_name);
      ssize_t n = readlink(path, link, sizeof(link) - 1);
      struct stat st, held;
      if (n <= 0) continue;
      link[n] = 0;
      if (strstr(link, "(deleted)") && lstat(path, &held) == 0 && stat(path, &st) == 0 && S_ISREG(st.st_mode))
        note_shared_file((uint64_t)st.st_dev, (uint64_t)st.st_ino, pids[i], held.st_mode & S_IRUSR ? atoi(e->d_name) : -1);
    }
    if (d) closedir(d);
    snprintf(path, sizeof(path), "/proc/%d/maps", pids[i]);
    FILE *f = fopen(path, "r");
    while (f && fgets(line, sizeof(line), f)) {
      char perms[8], dev[16];
      unsigned long long ino;
      uint64_t start, end, offset;
      unsigned maj = 0, min = 0;
      if (!strstr(line, "(deleted)") ||
          sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %" SCNx64 " %15s %llu", &start, &end, perms, &offset, dev, &ino) < 6 ||
          perms[3] != 's' || sscanf(dev, "%x:%x", &maj, &min) != 2)
        continue;
      note_shared_file(makedev(maj, min), ino, pids[i], -1);
    }
    if (f) fclose(f);
  }
}

// A shared memory segment nobody holds a descriptor to, made an object from a mapping of it.
static int memfile_of_mapping(const struct snap_vma *v, uint64_t devno, unsigned long long ino, char *buf, int shared) {
  int id = obj_new(OBJ_MEMFILE, devno, ino);
  struct snap_obj *o = &objs[id];
  snprintf(o->path, sizeof(o->path), "%s", v->path);
  o->deleted = 1;
  memfile_fill(o, v, buf, shared);
  return id;
}

// A restored process still has its restorer's own memory mapped: the tool, its libraries (a second copy of
// the preloads among them), its heap. The restorer leaves a table of those mappings, in a mapping named
// OWN_NAME, and the next save leaves them out. Saved, they would grow the snapshot with every round, and
// the copies of the preloads would be taken for the program's.
#define OWN_NAME "ddsnap-own"
#define OWN_MAX 16384
static uint64_t own_ranges[2 * OWN_MAX], nown;

static void load_own_ranges(void) {
  char path[64], line[1024 + PATH_LEN];
  nown = 0;
  snprintf(path, sizeof(path), "/proc/%d/maps", target);
  FILE *f = fopen(path, "r");
  while (f && fgets(line, sizeof(line), f)) {
    if (!strstr(line, "[anon:" OWN_NAME "-table]")) continue;
    uint64_t at = strtoull(line, NULL, 16), count = 0;
    if (peek_mem(at, &count, sizeof(count)) != (long)sizeof(count) || count > OWN_MAX) break;
    if (peek_mem(at + 8, own_ranges, count * 16) == (long)(count * 16)) nown = count;
    break;
  }
  if (f) fclose(f);
}

// The mapping as the restorer left it: the same range, and still a file's, the heap, the first stack or
// memory under the restorer's name. A program's later mapping where the restorer freed one is none of these.
static int own_memory(uint64_t start, uint64_t end, const char *path) {
  for (uint64_t i = 0; i < nown; i++)
    if (start == own_ranges[2 * i] && end == own_ranges[2 * i + 1])
      return path[0] == '/' || !strcmp(path, "[heap]") || !strcmp(path, "[stack]") || !strncmp(path, "[anon:" OWN_NAME, 6 + sizeof(OWN_NAME) - 1);
  return 0;
}

#define MAX_LOCKS 4096
#define MUTEX_OWNER 2
#define MUTEX_WORDS 10
#define RWLOCK_WRITER 6
#define RWLOCK_WORDS 13
static struct snap_lock locks[MAX_LOCKS];
static int nlocks;

static int thread_holding(int32_t tid) {
  for (int t = 0; t < nthreads; t++)
    if (threads[t].ctid && threads[t].tid == tid) return t;
  return -1;
}

static int held_mutex(const int32_t *w) {
  int kind = w[4] & ~128;
  if ((w[0] != 1 && w[0] != 2) || w[3] < 1 || w[3] > nthreads) return -1;
  if (!(kind == PTHREAD_MUTEX_RECURSIVE && w[1] > 0) && !(kind == PTHREAD_MUTEX_ERRORCHECK && !w[1])) return -1;
  for (int i = 5; i < MUTEX_WORDS; i++)
    if (w[i]) return -1;
  return thread_holding(w[MUTEX_OWNER]);
}

static int written_rwlock(const int32_t *w) {
  if ((w[0] & 3) != 3 || (w[2] & ~2) != 1 || (w[3] & ~2) != 1 || w[4] || w[5] || (w[7] & ~1)) return -1;
  for (int i = 8; i < RWLOCK_WORDS - 1; i++)
    if (w[i]) return -1;
  if (w[12] < 0 || w[12] > 3) return -1;
  return thread_holding(w[RWLOCK_WRITER]);
}

static void note_locks(uint64_t at, const char *buf, size_t len) {
  for (size_t i = 0; i + 8 <= len; i += 8) {
    const int32_t *here = (const int32_t *)(buf + i);
    int mutex = here[0] == 1 || here[0] == 2, rwlock = (here[0] & 3) == 3;
    if (!mutex && !rwlock) continue;
    int32_t w[RWLOCK_WORDS];
    size_t need = (mutex ? MUTEX_WORDS : RWLOCK_WORDS) * sizeof(int32_t);
    if (i + need <= len) memcpy(w, here, need);
    else if (peek_mem(at + i, w, need) != (long)need) continue;
    int t = mutex ? held_mutex(w) : written_rwlock(w);
    if (t < 0) continue;
    if (nlocks == MAX_LOCKS) die("too many held locks");
    locks[nlocks++] = (struct snap_lock){at + i + (mutex ? MUTEX_OWNER : RWLOCK_WRITER) * sizeof(int32_t), t, 0};
  }
}

static int foreign_program(uint64_t at) {
  Elf64_Ehdr e;
  size_t need = offsetof(Elf64_Ehdr, e_version);
  return peek_mem(at, &e, need) == (long)need && !memcmp(e.e_ident, ELFMAG, SELFMAG) && e.e_machine != EM_AARCH64;
}

static void dump_memory(struct snap_proc *p, int data) {
  char path[64], line[1024 + PATH_LEN];
  snprintf(path, sizeof(path), "/proc/%d/maps", target);
  FILE *f = fopen(path, "r");
  snprintf(path, sizeof(path), "/proc/%d/pagemap", target);
  int pagemap = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
  if (!f || pagemap < 0) die("maps or pagemap of %d", target);
  long page = sysconf(_SC_PAGESIZE);
  uint64_t entries[512];
  char *buf = aligned_alloc(4096, CHUNK);  // aligned for direct writes
  uint64_t off = 0;
  nvmas = 0;
  nruns = 0;
  nlocks = 0;
  int foreign = 0;
  memset(p->arm_addr, 0, sizeof(p->arm_addr));
  load_own_ranges();
  int dmabuf_places = p->vk_control != 0;
  while (fgets(line, sizeof(line), f)) {
    check_dump_cancelled();
    if (nvmas == MAX_VMAS) die("too many mappings");
    struct snap_vma *v = &vmas[nvmas];
    memset(v, 0, sizeof(*v));
    v->obj = -1;
    char perms[8], dev[16];
    unsigned long long ino;
    int name = 0;
    if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %" SCNx64 " %15s %llu %n", &v->start, &v->end, perms, &v->offset, dev,
               &ino, &name) < 6)
      continue;
    char *nm = line + name;
    nm[strcspn(nm, "\n")] = 0;
    snprintf(v->path, sizeof(v->path), "%s", nm);
    heal_app_path(v->path, sizeof(v->path));
    if (own_memory(v->start, v->end, v->path)) continue;
    unsigned maj = 0, min = 0;
    sscanf(dev, "%x:%x", &maj, &min);
    uint64_t devno = makedev(maj, min);
    v->prot = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0) | (perms[2] == 'x' ? PROT_EXEC : 0);
    int shared = perms[3] == 's';
    int named_file = v->path[0] == '/' && ino != 0;
    if (!strcmp(v->path, "[vdso]")) v->kind = VMA_VDSO;
    else if (!strcmp(v->path, "[vvar]")) v->kind = VMA_VVAR;
    else if (shared && (gpu_mapping(v->path) || (dmabuf_places && dmabuf_mapping(v->path)))) {
      // The GPU's memory, mapped: only its place is kept, as plain memory the shim maps the new buffer over
      // and fills from its own copy. A game has thousands of these, a gigabyte and more.
      v->offset = 0;
      v->obj = -1;
      v->kind = VMA_ANON;
    } else if (shared && ino != 0) {
      v->obj = obj_find(devno, ino);
      if (v->obj < 0 && (strstr(v->path, "(deleted)") || !strncmp(v->path, "/memfd:", 7) || strstr(v->path, "/shm/") ||
                         !strncmp(v->path, "/dev/zero", 9)))
        v->obj = memfile_of_mapping(v, devno, ino, buf, 1);
      else if (v->obj >= 0 && objs[v->obj].kind == OBJ_MEMFILE && (objs[v->obj].flags & MEMFILE_PARTIAL))
        memfile_fill(&objs[v->obj], v, buf, 1);
      if (v->obj >= 0) v->kind = VMA_SHARED_OBJ;
      else if (!strncmp(v->path, "/dev/", 5)) v->kind = VMA_SKIP;
      else v->kind = VMA_FILE_SHARED;
    } else if (ino != 0 && (!strncmp(v->path, "/memfd:", 7) ||
                            (strstr(v->path, "(deleted)") && (strstr(v->path, "/shm/") || shared_file(devno, ino))))) {
      // A private view of shared memory (Wine maps its session memory so, read-only, from a deleted file in its
      // server directory): where it was never written it shows what the memory holds now, so it is mapped from
      // the memory again, its written pages on top. A copy would miss what wineserver writes there later, the
      // flag that a thread's X connection has input among it. Another deleted file (a library replaced while
      // it ran) stays a copy: nothing in the set holds it whole, and its views alone may not cover it.
      v->obj = obj_find(devno, ino);
      if (v->obj < 0) v->obj = memfile_of_mapping(v, devno, ino, buf, 0);
      v->kind = v->obj >= 0 && objs[v->obj].kind == OBJ_MEMFILE ? VMA_PRIVATE_OBJ : VMA_ANON;
      if (v->kind == VMA_ANON) v->obj = -1;
    } else if (named_file && !strstr(v->path, "(deleted)") && strncmp(v->path, "/dev/", 5)) {
      v->kind = VMA_FILE_PRIVATE;
      if (v->offset == 0 && strstr(v->path, "libddsession.so"))
        for (int a = 0; a < 4; a++)
          if (!p->arm_addr[a]) {
            p->arm_addr[a] = elf_symbol(v->path, v->start, "dd_pidmap_arm");
            break;
          }
      // the last copy found where no table tells them apart: a restorer's sit lower than the program's
      if (v->offset == 0 && strstr(v->path, "libddnatv-hook.so")) {
        p->rewatch_addr = elf_symbol(v->path, v->start, "ddnatv_rewatch");
        p->shift_addr = elf_symbol(v->path, v->start, "ddh_clock_shift");
      }
      if (v->offset == 0 && strstr(v->path, "/libc.so.6"))
        for (int a = 0; a < 4; a++)
          if (!p->curbrk_addr[a]) {
            p->curbrk_addr[a] = elf_symbol(v->path, v->start, "__curbrk");
            break;
          }
    } else if (!strncmp(v->path, "/dev/", 5) && strncmp(v->path, "/dev/zero", 9)) {
      v->kind = VMA_SKIP;
    } else {
      v->kind = VMA_ANON;  // also private mappings of deleted files: their pages are copied below
    }
    if (v->kind == VMA_FILE_PRIVATE || v->kind == VMA_FILE_SHARED) file_used(v->path);
    if (!foreign && v->kind == VMA_FILE_PRIVATE && !v->offset && (v->prot & PROT_READ)) foreign = foreign_program(v->start);
    v->run_first = (uint64_t)nruns;
    // A small file shared with others (a virtual input device's state, between Steam and the game) is kept
    // too: the app's per-session files are gone when the session is restored, and it comes back from these.
    if (v->kind == VMA_FILE_SHARED && v->end - v->start <= (4u << 20) && (v->prot & PROT_READ)) {
      uint64_t len = v->end - v->start;
      add_run(v->start, len, off);
      for (uint64_t done = 0; done < len;) {
        size_t step = len - done > CHUNK ? CHUNK : len - done;
        if (peek_mem(v->start + done, buf, step) != (long)step) memset(buf, 0, step);
        write_pages(data, buf, step);
        done += step;
      }
      off += len;
    }
    int place_only = shared && (gpu_mapping(v->path) || (dmabuf_places && dmabuf_mapping(v->path)));
    // A copy of a deleted file's private view takes every page: one never touched has no entry in the page
    // table, and would come back as zeros instead of the file's bytes.
    int file_copy = v->kind == VMA_ANON && ino != 0 && strstr(v->path, "(deleted)") && strncmp(v->path, "/dev/", 5) &&
                    (v->prot & PROT_READ);
    if (!place_only && (v->kind == VMA_ANON || v->kind == VMA_FILE_PRIVATE || v->kind == VMA_PRIVATE_OBJ)) {
      for (uint64_t a = v->start; a < v->end;) {
        check_dump_cancelled();
        uint64_t count = (v->end - a) / (uint64_t)page;
        if (count > 512) count = 512;
        if (syscall(SYS_pread64, pagemap, entries, count * 8, a / (uint64_t)page * 8) != (long)(count * 8)) die("pagemap");
        for (uint64_t i = 0; i < count;) {
#define WANT(e) (v->kind == VMA_ANON ? file_copy || ((e) & (PM_PRESENT | PM_SWAPPED)) != 0 : (((e) & PM_SWAPPED) || (((e) & PM_PRESENT) && !((e) & PM_FILE))))
          if (!WANT(entries[i])) {
            i++;
            continue;
          }
          uint64_t j = i;
          uint64_t swapped = v->kind == VMA_ANON && (entries[i] & PM_SWAPPED) ? RUN_SWAPPED : 0;
          while (j < count && WANT(entries[j]) && (!swapped) == !(v->kind == VMA_ANON && (entries[j] & PM_SWAPPED))) j++;
#undef WANT
          uint64_t from = a + i * (uint64_t)page, len = (j - i) * (uint64_t)page;
          // Plain memory comes back as zeros where nothing is kept, so its zero pages are not: a game has
          // hundreds of megabytes it only ever read, which share one page until a restore fills each in.
          int drop_zeros = v->kind == VMA_ANON;
          for (uint64_t done = 0; done < len;) {
            size_t step = len - done > CHUNK ? CHUNK : len - done;
            long got = (v->prot & PROT_READ) ? peek_mem(from + done, buf, step) : -1;
            if (got < 0) got = 0;
            // a short read (a view running past its file's end) keeps the pages it read; the rest go one by one
            for (size_t at = (size_t)got / (size_t)page * (size_t)page; got < (long)step && at < step; at += (size_t)page)
              if (!(v->prot & PROT_READ) || peek_mem(from + done + at, buf + at, (size_t)page) != page)
                memset(buf + at, 0, (size_t)page);
            size_t pages = step / (size_t)page;
            for (size_t k = 0; k < pages;) {
              if (drop_zeros && page_is_zero(buf + k * (size_t)page, (size_t)page)) {
                k++;
                continue;
              }
              size_t m = k + 1;
              while (m < pages && !(drop_zeros && page_is_zero(buf + m * (size_t)page, (size_t)page))) m++;
              uint64_t kept = (uint64_t)(m - k) * (uint64_t)page;
              add_run(from + done + k * (uint64_t)page, kept, off | swapped);
              write_pages(data, buf + k * (size_t)page, kept);
              if (!foreign && v->kind != VMA_PRIVATE_OBJ && (v->prot & PROT_WRITE))
                note_locks(from + done + k * (uint64_t)page, buf + k * (size_t)page, kept);
              off += kept;
              k = m;
            }
            done += step;
          }
          i = j;
        }
        a += count * (uint64_t)page;
      }
    }
    v->run_count = (uint64_t)nruns - v->run_first;
    nvmas++;
  }
  if (foreign) nlocks = 0;
  free(buf);
  syscall(SYS_close, pagemap);
  fclose(f);
  p->nvmas = nvmas;
  p->nruns = nruns;
}

struct queued_message {
  struct queued_message *next;
  int receiver, nfds;
  uint32_t size;
  unsigned char bytes[];
};

static int unix_candidate(int i) {
  struct snap_obj *o = &objs[i];
  if (o->kind != OBJ_UNIX || o->listening || o->external == 2 || sock_dups[i] < 0) return 0;
  if (o->external != 1) return 1;
  for (int j = 0; j < set.nobjs; j++)
    if (objs[j].kind == OBJ_UNIX && objs[j].listening && objs[j].namelen == o->peer_namelen &&
        !memcmp(objs[j].name, o->peer_name, (size_t)o->peer_namelen))
      return 1;
  return 0;
}

// Keep SCM_RIGHTS with the live queue. A cancelled save must return the data before detaching.
static void put_back_messages(struct queued_message *head) {
  for (struct queued_message *q = head; q; q = q->next) {
    int peer = objs[q->receiver].peer;
    struct iovec iov = {q->bytes, q->size};
    struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1};
    union {
      struct cmsghdr h;
      char space[CMSG_SPACE(sizeof(int) * 253)];
    } ctl;
    if (q->nfds) {
      m.msg_control = &ctl;
      m.msg_controllen = CMSG_SPACE(sizeof(int) * q->nfds);
      ctl.h = (struct cmsghdr){.cmsg_level = SOL_SOCKET, .cmsg_type = SCM_RIGHTS, .cmsg_len = CMSG_LEN(sizeof(int) * q->nfds)};
      memcpy(CMSG_DATA(&ctl.h), q->bytes + q->size, sizeof(int) * q->nfds);
    }
    if (peer < 0 || sendmsg(sock_dups[peer], &m, MSG_NOSIGNAL | MSG_DONTWAIT) != q->size) queues_tainted = 1;
    for (int k = 0; k < q->nfds; k++) close(((int *)CMSG_DATA(&ctl.h))[k]);
  }
}

// Pairs the unix sockets inside the set. sock_diag is closed to apps, so each socket whose peer may be in
// the set sends a token and the socket that receives it is the peer. Every queue was drained first.
// TCP connections pair by address: each end's own address is the other's peer.
static void pair_sockets(void) {
  for (int i = 0; i < set.nobjs; i++) {
    struct snap_obj *o = &objs[i];
    if (o->kind != OBJ_SOCKET || o->peer >= 0 || !o->peer_namelen || sock_dups[i] < 0) continue;
    for (int j = 0; j < set.nobjs; j++) {
      struct snap_obj *q = &objs[j];
      if (j == i || q->kind != OBJ_SOCKET || q->peer >= 0 || q->namelen != o->peer_namelen ||
          q->peer_namelen != o->namelen || memcmp(q->name, o->peer_name, (size_t)q->namelen) ||
          memcmp(q->peer_name, o->name, (size_t)o->namelen))
        continue;
      o->peer = j;
      q->peer = i;
      break;
    }
  }
  for (int i = 0; i < set.nobjs; i++) {
    struct snap_obj *o = &objs[i];
    if (o->kind == OBJ_SOCKET && o->peer >= 0 && sock_dups[i] >= 0) {
      int bytes = 0;
      if (ioctl(sock_dups[i], FIONREAD, &bytes) == 0 && bytes > 0) {
        char *buf = xcalloc(1, bytes);
        ssize_t n = recv(sock_dups[i], buf, bytes, MSG_PEEK | MSG_DONTWAIT);
        if (n > 0) obj_append(o, buf, (size_t)n);
        free(buf);
      }
    }
  }
  check_dump_cancelled();
  struct queued_message *head = NULL, **tail = &head;
  for (int i = 0; i < set.nobjs; i++) {
    struct snap_obj *o = &objs[i];
    if (!unix_candidate(i)) continue;
    for (;;) {
      int rights[253], nfds = 0;
      union {
        struct cmsghdr h;
        char space[CMSG_SPACE(sizeof(rights)) + CMSG_SPACE(sizeof(struct ucred))];
      } ctl;
      size_t size = 65536;
      if (o->sotype == SOCK_STREAM) {
        int pending;
        if (ioctl(sock_dups[i], FIONREAD, &pending) == 0 && pending >= 0) {
          if (!pending) break;
          if ((size_t)pending < size) size = (size_t)pending;
        }
      } else {
        ssize_t len = recv(sock_dups[i], NULL, 0, MSG_PEEK | MSG_TRUNC | MSG_DONTWAIT);
        if (len <= 0) break;
        size = (size_t)len;
      }
      struct queued_message *q = xcalloc(1, sizeof(*q) + size + sizeof(rights));
      struct iovec iov = {q->bytes, size};
      struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = &ctl, .msg_controllen = sizeof(ctl)};
      long n = recvmsg(sock_dups[i], &m, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
      if (m.msg_flags & MSG_CTRUNC) queues_tainted = 1;
      if (n <= 0) {
        free(q);
        break;
      }
      drained_outstanding = 1;
      for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
          nfds = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
          memcpy(rights, CMSG_DATA(c), sizeof(int) * nfds);
        }
      q->receiver = i;
      q->size = (uint32_t)n;
      q->nfds = nfds;
      memcpy(q->bytes + n, rights, sizeof(int) * nfds);
      struct queued_message *smaller = realloc(q, sizeof(*q) + n + sizeof(int) * nfds);
      *tail = smaller ? smaller : q;
      tail = &(*tail)->next;
    }
  }
  for (int i = 0; i < set.nobjs; i++) {
    struct snap_obj *o = &objs[i];
    if (!unix_candidate(i) || o->peer >= 0) continue;
    uint64_t token = 0x646473746f6b0000ULL | (uint64_t)i;
    ssize_t sent = send(sock_dups[i], &token, sizeof(token), MSG_DONTWAIT | MSG_NOSIGNAL);
    if (sent != sizeof(token)) {
      if (sent > 0) queues_tainted = 1;
      continue;
    }
    for (int j = 0; j < set.nobjs; j++) {
      if (j == i || objs[j].kind != OBJ_UNIX || objs[j].listening || sock_dups[j] < 0) continue;
      uint64_t got = 0;
      if (recv(sock_dups[j], &got, sizeof(got), MSG_PEEK | MSG_DONTWAIT) == sizeof(got) && got == token) {
        recv(sock_dups[j], &got, sizeof(got), MSG_DONTWAIT);
        o->peer = j;
        objs[j].peer = i;
        o->external = 0;
        objs[j].external = 0;
        break;
      }
    }
    if (o->peer < 0) queues_tainted = 1;
  }
  put_back_messages(head);
  drained_outstanding = 0;
  while (head) {
    struct queued_message *q = head;
    head = head->next;
    struct snap_obj *o = &objs[q->receiver];
    if (o->sotype != SOCK_STREAM) obj_append(o, &q->size, sizeof(q->size));
    obj_append(o, q->bytes, q->size);
    free(q);
  }
  for (int i = 0; i < set.nobjs; i++) {
    if (objs[i].kind == OBJ_UNIX && !objs[i].listening && objs[i].peer < 0 && objs[i].external == 0) objs[i].external = 3;
    if (objs[i].kind != OBJ_SOCKET && sock_dups[i] >= 0) close(sock_dups[i]);
  }
}

// Whether the shim's control thread runs in the process: a child forked from a GPU process has the shim's
// memory but not the thread (fork copies only the caller), so nothing there would ever answer.
static int has_vk_control_thread(pid_t pid) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/task", pid);
  DIR *d = opendir(path);
  struct dirent *e;
  int found = 0;
  while (d && !found && (e = readdir(d))) {
    if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
    char comm_path[96], comm[32] = "";
    snprintf(comm_path, sizeof(comm_path), "/proc/%d/task/%s/comm", pid, e->d_name);
    read_text(comm_path, comm, sizeof(comm));
    found = !strncmp(comm, "vkshim-control", 14);
  }
  if (d) closedir(d);
  return found;
}

// The Vulkan snapshot shim's control word in a running process: {request, state, generation, failures, memory}.
static uint64_t vk_control_of(pid_t pid) {
  if (!has_vk_control_thread(pid)) return 0;
  char path[64], line[1024 + PATH_LEN];
  snprintf(path, sizeof(path), "/proc/%d/maps", pid);
  FILE *f = fopen(path, "r");
  uint64_t found = 0;
  while (f && !found && fgets(line, sizeof(line), f)) {
    uint64_t s, e, off;
    char perms[8];
    int name = 0;
    if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %" SCNx64 " %*s %*s %n", &s, &e, perms, &off, &name) < 4 || !name) continue;
    char *nm = line + name;
    nm[strcspn(nm, "\n")] = 0;
    if (off == 0 && strstr(nm, "libvkshim.so")) found = elf_symbol(nm, s, "ddsnap_vk_control");
  }
  if (f) fclose(f);
  return found;
}

#define STORAGE_MARGIN (256ull << 20)

struct shared_file {
  uint64_t dev, ino, size, end, base, words, first;
  uint64_t *held;
  int partial;
};

struct shared_files {
  struct shared_file *at;
  int count, room, open;
};

static struct shared_file *shared_file_of(struct shared_files *files, uint64_t dev, uint64_t ino) {
  for (int i = 0; i < files->count; i++)
    if (files->at[i].dev == dev && files->at[i].ino == ino) return &files->at[i];
  if (files->count == files->room) {
    int room = files->room ? files->room * 2 : 256;
    void *grown = realloc(files->at, (size_t)room * sizeof(*files->at));
    if (!grown) give_up("out of memory");
    files->at = grown;
    files->room = room;
  }
  files->at[files->count] = (struct shared_file){.dev = dev, .ino = ino};
  return &files->at[files->count++];
}

static void add_open_files(struct shared_files *files, pid_t pid) {
  char path[320], link[PATH_LEN];
  snprintf(path, sizeof(path), "/proc/%d/fd", pid);
  DIR *d = opendir(path);
  if (!d) return;
  struct dirent *e;
  while ((e = readdir(d))) {
    struct stat st;
    snprintf(path, sizeof(path), "/proc/%d/fd/%s", pid, e->d_name);
    long n = syscall(SYS_readlinkat, AT_FDCWD, path, link, sizeof(link) - 1);
    if (n <= 0) continue;
    link[n] = 0;
    if (!memfile_link(link) || syscall(SYS_newfstatat, AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW) != 0 || !(st.st_mode & S_IRUSR)) continue;
    if (syscall(SYS_newfstatat, AT_FDCWD, path, &st, 0) != 0 || !S_ISREG(st.st_mode)) continue;
    struct shared_file *file = shared_file_of(files, st.st_dev, st.st_ino);
    file->size = (uint64_t)st.st_blocks * 512;
  }
  closedir(d);
}

static int saved_whole(const char *link, int private_view, uint64_t dev, uint64_t ino) {
  if (!private_view || !strncmp(link, "/memfd:", 7)) return 1;
  return strstr(link, "(deleted)") && (strstr(link, "/shm/") || shared_file(dev, ino));
}

static int copied_from_shared(const char *link, const char *perms, uint64_t length) {
  return perms[0] == 'r' && perms[3] == 's' && length <= (4u << 20) && strncmp(link, "/dev/", 5) && !gpu_mapping(link) && !dmabuf_mapping(link);
}

static int copied_from_deleted(const char *link, const char *perms) {
  return perms[0] == 'r' && perms[3] == 'p' && strstr(link, "(deleted)") && strncmp(link, "/dev/", 5);
}

static int hold_pages(struct shared_file *file, uint64_t first, const uint64_t *entries, uint64_t count) {
  uint64_t from = first / 64, to = (first + count + 63) / 64;
  if (file->words) {
    if (file->base < from) from = file->base;
    if (file->base + file->words > to) to = file->base + file->words;
  }
  if (to - from > file->words) {
    if (file->words && from == file->base && to - from < 2 * file->words) to = from + 2 * file->words;
    uint64_t *grown = calloc(to - from, sizeof(*grown));
    if (!grown) return 0;
    if (file->words) memcpy(grown + (file->base - from), file->held, file->words * sizeof(*grown));
    free(file->held);
    file->held = grown;
    file->base = from;
    file->words = to - from;
  }
  for (uint64_t i = 0; i < count; i++) {
    uint64_t at = first + i - file->base * 64;
    if (entries[i] & (PM_PRESENT | PM_SWAPPED)) file->held[at / 64] |= 1ull << at % 64;
  }
  return 1;
}

static int hold_view(struct shared_file *file, pid_t pid, uint64_t start, uint64_t length, uint64_t offset) {
  char path[64];
  uint64_t entries[512], page = (uint64_t)sysconf(_SC_PAGESIZE);
  snprintf(path, sizeof(path), "/proc/%d/pagemap", pid);
  int pagemap = open(path, O_RDONLY | O_CLOEXEC);
  if (pagemap < 0) return 0;
  int known = 1;
  for (uint64_t done = 0, pages = length / page; known && done < pages; done += 512) {
    uint64_t count = pages - done < 512 ? pages - done : 512;
    known = pread(pagemap, entries, count * 8, (off_t)((start / page + done) * 8)) == (ssize_t)(count * 8) &&
            hold_pages(file, offset / page + done, entries, count);
  }
  close(pagemap);
  return known;
}

static uint64_t object_size(const struct shared_file *file, int open) {
  if (open) return file->size;
  const uint64_t pages = SAVED_BLOCK / (uint64_t)sysconf(_SC_PAGESIZE);
  uint64_t blocks = 0;
  for (uint64_t shift = 0; shift < pages; shift++) {
    uint64_t found = 0, last = UINT64_MAX;
    for (uint64_t i = 0; i < file->words; i++)
      for (uint64_t left = file->held[i]; left; left &= left - 1) {
        uint64_t block = ((file->base + i) * 64 + (uint64_t)__builtin_ctzll(left) + shift) / pages;
        found += block != last;
        last = block;
      }
    if (found > blocks) blocks = found;
  }
  uint64_t size = file->size + blocks * SAVED_RECORD;
  return size > file->end ? file->end : size;
}

static void free_shared_files(struct shared_files *files) {
  for (int i = 0; i < files->count; i++) free(files->at[i].held);
  free(files->at);
}

static void add_mapped_files(struct shared_files *files, pid_t pid, const char *table, uint64_t *copies) {
  char path[320], line[1024 + PATH_LEN];
  snprintf(path, sizeof(path), "/proc/%d/%s", pid, table);
  FILE *f = fopen(path, "re");
  if (!f) return;
  struct shared_file *file = NULL;
  int counted = 0;
  unsigned long long kb;
  while (fgets(line, sizeof(line), f)) {
    char perms[8];
    unsigned major, minor;
    unsigned long long start, end, offset, ino;
    int name = 0;
    if (sscanf(line, "%llx-%llx %7s %llx %x:%x %llu %n", &start, &end, perms, &offset, &major, &minor, &ino, &name) < 7) {
      if (file && !counted && sscanf(line, "Rss: %llu", &kb) == 1) file->size += (kb << 10) / (uint64_t)sysconf(_SC_PAGESIZE) * SAVED_RECORD;
      if (file && sscanf(line, "Swap: %llu", &kb) == 1) file->size += counted ? kb << 10 : (kb << 10) / (uint64_t)sysconf(_SC_PAGESIZE) * SAVED_RECORD;
      continue;
    }
    file = NULL;
    if (!name || !ino) continue;
    const char *link = line + name;
    uint64_t length = end - start, held = UINT64_MAX;
    if (!memfile_link(link)) {
      if (copied_from_shared(link, perms, length)) *copies += length;
      continue;
    }
    struct stat st;
    snprintf(path, sizeof(path), "/proc/%d/map_files/%llx-%llx", pid, start, end);
    if (syscall(SYS_newfstatat, AT_FDCWD, path, &st, 0) == 0) held = (uint64_t)st.st_blocks * 512;
    if (!saved_whole(link, perms[3] == 'p', makedev(major, minor), ino)) {
      if (copied_from_deleted(link, perms)) *copies += held < length ? held : length;
      continue;
    }
    struct shared_file *seen = shared_file_of(files, makedev(major, minor), ino);
    if (seen - files->at < files->open) continue;
    if (held != UINT64_MAX) {
      free(seen->held);
      *seen = (struct shared_file){.dev = seen->dev, .ino = seen->ino, .size = held, .end = held};
      continue;
    }
    if (!seen->end) seen->partial = perms[3] == 'p';
    else if (seen->partial && !seen->first) seen->first = object_size(seen, 0);
    if (seen->partial && perms[3] == 's') {
      *copies += seen->first;
      seen->partial = 0;
    }
    if (seen->end < offset + length) seen->end = offset + length;
    file = seen;
    counted = hold_view(seen, pid, start, length, offset);
  }
  fclose(f);
}

static uint64_t shared_size(const pid_t *list, int count) {
  struct shared_files files = {0};
  uint64_t total = 0;
  note_shared_files(list, count);
  for (int i = 0; i < count; i++) add_open_files(&files, list[i]);
  files.open = files.count;
  for (int i = 0; i < count; i++) add_mapped_files(&files, list[i], "smaps", &total);
  for (int i = 0; i < files.count; i++) total += object_size(&files.at[i], i < files.open);
  free_shared_files(&files);
  return total;
}

static uint64_t save_size(const pid_t *list, const uint64_t *vk, int count) {
  uint64_t total = shared_size(list, count);
  for (int i = 0; i < count; i++) {
    char path[64], text[2048];
    snprintf(path, sizeof(path), "/proc/%d/smaps_rollup", list[i]);
    if (read_text(path, text, sizeof(text)) > 0) {
      static const char *const kept[] = {"\nAnonymous:", "\nSwap:"};
      for (int k = 0; k < 2; k++) {
        const char *at = strstr(text, kept[k]);
        if (at) total += strtoull(at + strlen(kept[k]), NULL, 10) << 10;
      }
    }
    uint64_t gpu = 0;
    struct iovec l = {&gpu, sizeof(gpu)}, r = {(void *)(uintptr_t)(vk[i] + 16), sizeof(gpu)};
    if (vk[i] && rsys(SYS_process_vm_readv, list[i], (long)&l, 1, (long)&r, 1, 0) == sizeof(gpu)) total += gpu;
  }
  return total;
}

static void refuse_without_room(const char *dir, uint64_t size) {
  struct statvfs fs;
  if (statvfs(dir, &fs) != 0) return;
  uint64_t room = (uint64_t)fs.f_bavail * fs.f_frsize, needed = size + STORAGE_MARGIN;
  say("the save takes about %llu MB, %llu MB free", (unsigned long long)(size >> 20), (unsigned long long)(room >> 20));
  if (room < needed)
    refuse("not enough storage to freeze: %llu MB free, %llu MB needed", (unsigned long long)(room >> 20), (unsigned long long)(needed >> 20));
}

static int32_t vk_settled(pid_t pid, uint64_t control) {
  int32_t now[2] = {0, 0};
  // A failed save before this one had the shim build its GPU state again: let that finish first.
  for (int waited = 0; waited < 60000; waited += 20) {
    check_dump_cancelled();
    struct iovec l = {now, sizeof(now)}, r = {(void *)(uintptr_t)control, sizeof(now)};
    if (rsys(SYS_process_vm_readv, pid, (long)&l, 1, (long)&r, 1, 0) != sizeof(now)) return 0;
    if (now[0] != 2 && now[0] != 3 && now[1] != 5) return now[1];
    struct timespec t = {0, 20000000};
    nanosleep(&t, NULL);
  }
  return -2;
}

static void end_without_gpu_state(const pid_t *list, const uint64_t *vk, int count) {
  for (int i = 0; i < count; i++) {
    int32_t state = vk[i] ? vk_settled(list[i], vk[i]) : 0;
    if (state == -1 || state == -2) die("process %d did not get its GPU state back after an earlier save", list[i]);
  }
}

// Asks the process's shim to wait for the GPU, save what lives only there and release the driver, while
// the process still runs; it answers state 2.
static int vk_request(pid_t pid, uint64_t control) {
  vk_settled(pid, control);
  int32_t req[2] = {1, 0};
  return vk_ask(pid, control, req) == sizeof(req) ? 0 : -1;
}

static void vk_lock_for_save(void) {
  if (!vk_nasked && vk_lock_take() != 0) give_up("the session's memory is being moved: %s", strerror(errno));
}

// Nothing of the session has changed until the first shim has been asked.
static void vk_not_asked(pid_t pid) {
  if (!vk_nasked) give_up("process %d's GPU state could not be asked for: %s", pid, strerror(errno));
  die("process %d's GPU state could not be asked for", pid);
}

static int32_t vk_state(pid_t pid, uint64_t control) {
  int32_t state = 0;
  struct iovec l = {&state, sizeof(state)}, r = {(void *)(uintptr_t)(control + 4), sizeof(state)};
  long n = rsys(SYS_process_vm_readv, pid, (long)&l, 1, (long)&r, 1, 0);
  if (n == sizeof(state)) return state;
  say("reading process %d's GPU state at %llx: %s", pid, (unsigned long long)control, n < 0 ? strerror((int)-n) : "short read");
  return -100;
}

// Says where a process's threads are: their names and the system call each waits in.
static void describe_threads(pid_t pid) {
  char path[64], comm[64] = "", text[256];
  snprintf(path, sizeof(path), "/proc/%d/comm", pid);
  read_text(path, comm, sizeof(comm));
  comm[strcspn(comm, "\n")] = 0;
  say("process %d (%s):", pid, comm);
  snprintf(path, sizeof(path), "/proc/%d/task", pid);
  DIR *d = opendir(path);
  struct dirent *e;
  while (d && (e = readdir(d))) {
    if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
    char tc[64] = "", sc[256] = "";
    snprintf(text, sizeof(text), "/proc/%d/task/%s/comm", pid, e->d_name);
    read_text(text, tc, sizeof(tc));
    tc[strcspn(tc, "\n")] = 0;
    snprintf(text, sizeof(text), "/proc/%d/task/%s/syscall", pid, e->d_name);
    read_text(text, sc, sizeof(sc));
    sc[strcspn(sc, "\n")] = 0;
    say("  %s %s: %.60s", e->d_name, tc, sc);
  }
  if (d) closedir(d);
}

// 2 for a process that listens on a Wayland socket (gamescope), 1 on an X11 one (Xwayland), 0 otherwise.
static int display_server_wave(pid_t pid) {
  // From the process's own descriptors: /proc/net/unix is closed to apps on newer Android.
  char dir[64], link[64];
  snprintf(dir, sizeof(dir), "/proc/%d/fd", pid);
  int pidfd = (int)syscall(SYS_pidfd_open, pid, 0);
  DIR *d = pidfd >= 0 ? opendir(dir) : NULL;
  int wave = 0;
  struct dirent *e;
  while (d && (e = readdir(d))) {
    char path[96];
    snprintf(path, sizeof(path), "%s/%s", dir, e->d_name);
    ssize_t n = readlink(path, link, sizeof(link) - 1);
    if (n <= 8 || strncmp(link, "socket:[", 8)) continue;
    int s = (int)syscall(SYS_pidfd_getfd, pidfd, atoi(e->d_name), 0);
    if (s < 0) continue;
    int listening = 0;
    socklen_t len = sizeof(listening);
    struct sockaddr_un name;
    socklen_t namelen = sizeof(name);
    memset(&name, 0, sizeof(name));
    if (getsockopt(s, SOL_SOCKET, SO_ACCEPTCONN, &listening, &len) == 0 && listening &&
        getsockname(s, (struct sockaddr *)&name, &namelen) == 0 && name.sun_family == AF_UNIX &&
        namelen > offsetof(struct sockaddr_un, sun_path) + 1) {
      char text[sizeof(name.sun_path) + 1];
      size_t used = namelen - offsetof(struct sockaddr_un, sun_path);
      int abstract = name.sun_path[0] == 0;
      memcpy(text, name.sun_path + abstract, used - (size_t)abstract);
      text[used - (size_t)abstract] = 0;
      const char *base = strrchr(text, '/') ? strrchr(text, '/') + 1 : text;
      if (!strncmp(base, "wayland-", 8) || !strncmp(base, "gamescope-", 10)) wave = 2;
      else if (strstr(text, ".X11-unix/") && wave < 1) wave = 1;
    }
    close(s);
  }
  if (d) closedir(d);
  if (pidfd >= 0) close(pidfd);
  if (wave) say("process %d is a display server (wave %d)", pid, wave);
  return wave;
}

// Processes whose shim let its driver go for this save (state 2).
static int vk_nreleased;

static void vk_await(const pid_t *list, uint64_t *controls, int count) {
  int refused = 0;
  static int unverified;
  for (int waited = 0;; waited += 20) {
    check_dump_cancelled();
    int pending = 0;
    for (int i = 0; i < count; i++) {
      if (!controls[i]) continue;
      int32_t s = vk_state(list[i], controls[i]);
      if (s == -3) {
        // It would not save before letting its driver go (it could not record everything): it runs on as it was.
        say("process %d's GPU state cannot be saved; its driver was left alone", list[i]);
        controls[i] = 0;
        refused++;
        continue;
      }
      if (s == -100) {
        // It exited, or ran another program since it was asked: nothing of its GPU state is left.
        char path[64], comm[32] = "";
        snprintf(path, sizeof(path), "/proc/%d/comm", list[i]);
        read_text(path, comm, sizeof(comm));
        comm[strcspn(comm, "\n")] = 0;
        say("process %d (%s) no longer has the GPU state it was asked for", list[i], comm);
        // Still running, it may have let its driver go before its answer became unreadable.
        if (process_alive(list[i])) unverified++;
        controls[i] = 0;
        continue;
      }
      if (s == 0) pending++;
      else if (s != 2) die("process %d's GPU state could not be saved (state %d)", list[i], s);
    }
    if (!pending) break;
    if (waited >= 90000) {
      for (int i = 0; i < count; i++)
        if (controls[i] && vk_state(list[i], controls[i]) == 0) describe_threads(list[i]);
      die("%d processes' GPU state was not saved in 90 seconds", pending);
    }
    struct timespec t = {0, 20000000};
    nanosleep(&t, NULL);
  }
  for (int i = 0; i < count; i++)
    if (controls[i]) {
      say("GPU state of %d saved", list[i]);
      vk_nreleased++;
    }
  if (refused && (vk_nreleased || unverified)) die("%d processes' GPU state cannot be saved", refused);
  if (refused) give_up("%d processes' GPU state cannot be saved; no process let its driver go", refused);
}

static pid_t parent_of(pid_t pid) {
  char path[64], text[512];
  snprintf(path, sizeof(path), "/proc/%d/stat", pid);
  if (read_text(path, text, sizeof(text)) <= 0) return 0;
  char *s = strrchr(text, ')');
  int ppid = 0;
  if (s) sscanf(s + 2, "%*c %d", &ppid);
  return ppid;
}

// This process and the ones named with --exclude stay out of a dump, with their descendants.
static pid_t excluded[17];
static int nexcluded;
static pid_t dump_root;  // --root: the process the session was started as (its real id, or the one a restore's coordinator names)

// A session that was restored before runs with new ids, while its programs go on seeing the ones they had
// (the preload's pid table). Those are the ids to save: restored under the kernel's, every id a program
// remembers (its own, its children's, an X client's) would name nobody.
static struct pm_entry *seen_ids;
static int32_t nseen_ids, seen_fresh;

static void load_seen_ids(void) {
  char path[PATH_LEN];
  const char *root = getenv("DDNATV_ROOT");
  snprintf(path, sizeof(path), "%s/tmp/.dd-pidmap", root ? root : "");
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return;
  struct pm_table *t = malloc(sizeof(*t));
  ssize_t len = t ? read(fd, t, sizeof(*t)) : -1;
  if (len >= (ssize_t)offsetof(struct pm_table, starts) && t->magic == PM_MAGIC) {
    nseen_ids = t->count < PM_ENTRIES ? t->count : PM_ENTRIES;
    if (len == sizeof(*t)) seen_starts = t->starts;
    seen_fresh = t->fresh;
    seen_ids = t->e;
    say("ids as the programs see them: %d from the last restore", nseen_ids);
  } else {
    free(t);
  }
  close(fd);
}

static int32_t seen_as(int32_t real) {
  if (real <= 0 || !seen_ids) return real;
  for (int32_t i = 0; i < nseen_ids; i++)
    if (seen_ids[i].real == real && seen_ids[i].virt) return seen_ids[i].virt;
  for (int32_t i = 0; i < nseen_ids; i++)
    if (seen_ids[i].virt == real) {
      // a new process with an id an old one is seen as: a fresh one, as the preload would give it
      if (nseen_ids >= PM_ENTRIES) return real;
      seen_ids[nseen_ids].real = real;
      seen_ids[nseen_ids].virt = PM_FRESH_BASE + seen_fresh++;
      return seen_ids[nseen_ids++].virt;
    }
  return real;
}
#define ROOT_NAME "ddroot:"  // a restore's coordinator, named after the restored root it stands for

// The session log's writer (including gnudd in older sessions) stays out too: a
// restored session's output goes to the restorer's log.
static int log_writer(pid_t pid) {
  char path[64], text[512] = "";
  snprintf(path, sizeof(path), "/proc/%d/comm", pid);
  read_text(path, text, sizeof(text));
  if (!strcmp(text, "gnudd\n")) return 1;
  snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
  int n = read_text(path, text, sizeof(text));
  for (int at = 0; n > 0 && at < n && at < 2048; at += (int)strlen(text + at) + 1)
    if (strstr(text + at, "/droiddeck-log-writer")) return 1;
  return 0;
}

// Chromium's GPU process (Steam's web helper) is left out too: its browser starts a new one when it finds it
// gone, which draws again where its restored GL state did not, and spares the dump its GPU memory.
static int rebuilt_by_its_parent(pid_t pid) {
  char path[64], text[4096];
  snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
  int n = read_text(path, text, sizeof(text));
  for (int at = 0; n > 0 && at < n; at += (int)strlen(text + at) + 1)
    if (!strcmp(text + at, "--type=gpu-process")) return 1;
  return 0;
}

// The Agent tab's programs (AgentHost.guest gives them DD_AGENT=1) run in the same userland and load the session
// preload too. They are not the session's: a save that took them would end the agent with it. is_excluded() asks
// this of every ancestor, so a program started with a cleared environment (env -i) is still the agent's.
static int agent_process(pid_t pid) {
  static char env[65536];
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/environ", pid);
  int n = read_text(path, env, sizeof(env));
  for (int at = 0; n > 0 && at < n; at += (int)strlen(env + at) + 1)
    if (!strcmp(env + at, "DD_AGENT=1")) return 1;
  return 0;
}

static int is_excluded(pid_t pid) {
  for (int depth = 0; pid > 1 && depth < 64; pid = parent_of(pid), depth++) {
    for (int i = 0; i < nexcluded; i++)
      if (pid == excluded[i]) return 1;
    if (log_writer(pid) || rebuilt_by_its_parent(pid) || agent_process(pid)) return 1;
  }
  return 0;
}

static void collect_set(pid_t *roots, int nroots, pid_t *list, int *count) {
  *count = 0;
  for (int i = 0; i < nroots; i++) list[(*count)++] = roots[i];
  for (int changed = 1; changed;) {
    changed = 0;
    DIR *d = opendir("/proc");
    struct dirent *e;
    while (d && (e = readdir(d))) {
      pid_t pid = (pid_t)atoi(e->d_name);
      if (pid <= 0) continue;
      int have = 0;
      for (int i = 0; i < *count; i++)
        if (list[i] == pid) have = 1;
      if (have || !process_alive(pid)) continue;  // a zombie has nothing left to save
      pid_t ppid = parent_of(pid);
      for (int i = 0; i < *count; i++)
        if (list[i] == ppid && *count < MAX_PROCS && !is_excluded(pid)) {
          list[(*count)++] = pid;
          changed = 1;
          break;
        }
    }
    if (d) closedir(d);
  }
}

static void collect_zombies(const pid_t *list, int count) {
  nzombies = 0;
  DIR *d = opendir("/proc");
  struct dirent *e;
  while (d && (e = readdir(d))) {
    pid_t pid = (pid_t)atoi(e->d_name), ppid;
    struct snap_zombie z;
    if (pid <= 0 || !read_zombie(pid, &z, &ppid)) continue;
    for (int i = 0; i < count; i++) {
      if (list[i] != ppid) continue;
      if (nzombies == MAX_ZOMBIES) {
        say("more than %d ended processes wait for their parents: %d is left out", MAX_ZOMBIES, pid);
        break;
      }
      z.parent = i;
      zombies[nzombies++] = z;
      break;
    }
  }
  if (d) closedir(d);
}

// A program's process the native hook keeps after it exited, so Android does not end its worker's cgroup with
// the daemon it left there (ddnatv_lingering in the hook). It is left out; its children start in workers of
// their own when restored.
static int lingering(pid_t pid) {
  char path[64], line[1024];
  snprintf(path, sizeof(path), "/proc/%d/maps", pid);
  FILE *f = fopen(path, "r");
  uint64_t flag = 0;
  while (f && !flag && fgets(line, sizeof(line), f)) {
    unsigned long long start, offset;
    char *lib = strstr(line, "/libddnatv-hook.so");
    if (!lib || sscanf(line, "%llx-%*x %*s %llx", &start, &offset) != 2 || offset) continue;
    char *file = strchr(line, '/');
    lib[strlen("/libddnatv-hook.so")] = 0;
    flag = elf_symbol(file, start, "ddnatv_lingering");
  }
  if (f) fclose(f);
  if (!flag) return 0;
  int32_t value = 0;
  struct iovec l = {&value, sizeof(value)}, r = {(void *)(uintptr_t)flag, sizeof(value)};
  return rsys(SYS_process_vm_readv, pid, (long)&l, 1, (long)&r, 1, 0) == sizeof(value) && value;
}

// Every guest process of the session (they all load the session preload) that is not excluded.
static int session_processes(pid_t *out, int max) {
  int n = 0;
  DIR *d = opendir("/proc");
  struct dirent *e;
  while (d && (e = readdir(d)) && n < max) {
    pid_t pid = (pid_t)atoi(e->d_name);
    if (pid <= 0 || is_excluded(pid) || !process_alive(pid)) continue;
    if (lingering(pid)) {
      say("%d has exited and only lingers: left out", pid);
      continue;
    }
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE *f = fopen(path, "r");
    if (!f) continue;
    char line[1024];
    int guest = 0;
    while (!guest && fgets(line, sizeof(line), f)) guest = strstr(line, "/libddsession.so") != NULL;
    fclose(f);
    if (guest) out[n++] = pid;
  }
  if (d) closedir(d);
  return n;
}

// The index of the session's root in list, by its real id: the app names it so, and so does the coordinator
// of a restore (ROOT_NAME carries the restored root's real id). The id its programs know it by is never
// looked at: it can be a real, unrelated process's.
static int find_root(const pid_t *list, int count) {
  for (int i = 0; i < count; i++)
    if (list[i] == dump_root) return i;
  return -1;
}

// Descriptors a restore could not place (dump_fds() checks the same), refused before the GPU state is let go:
// a save given up after that leaves the session to build it again.
static void refuse_unplaceable_fds(const pid_t *list, int count) {
  char path[64];
  for (int i = 0; i < count; i++) {
    snprintf(path, sizeof(path), "/proc/%d/fd", list[i]);
    DIR *d = opendir(path);
    struct dirent *e;
    int n = 0, bad = -1;
    while (d && (e = readdir(d))) {
      if (e->d_name[0] == '.') continue;
      n++;
      if (restorer_fd(atoi(e->d_name))) bad = atoi(e->d_name);
    }
    if (d) closedir(d);
    if (n > MAX_FDS) refuse("process %d holds more than %d descriptors", list[i], MAX_FDS);
    if (bad >= 0) refuse("process %d holds descriptor %d, where a restore keeps its own", list[i], bad);
  }
}

// A file a process has mapped that the restorer cannot open (a game in Steam's container sees its paths
// from inside it) makes a snapshot that could never be thawed: the save is given up while the session is
// still whole.
// vk: each process's shim control, as the dump will use it (dump_memory())
static void refuse_unreachable_mappings(const pid_t *list, const uint64_t *vk, int count) {
  char line[1024 + PATH_LEN], path[64];
  for (int i = 0; i < count; i++) {
    check_dump_cancelled();
    snprintf(path, sizeof(path), "/proc/%d/maps", list[i]);
    FILE *f = fopen(path, "r");
    if (!f) continue;
    while (fgets(line, sizeof(line), f)) {
      uint64_t start, end, offset;
      unsigned long long ino;
      char perms[8], dev[16];
      int name = 0;
      if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %" SCNx64 " %15s %llu %n", &start, &end, perms, &offset, dev, &ino, &name) < 6 || !ino)
        continue;
      char *file = line + name;
      file[strcspn(file, "\n")] = 0;
      heal_app_path(file, sizeof(line) - (size_t)name);
      if (file[0] != '/' || !strncmp(file, "/memfd:", 7) || !strncmp(file, "/dev/", 5)) continue;
      if (perms[3] == 's' && dmabuf_mapping(file) && vk[i]) continue;
      // the snapshot keeps a path in PATH_LEN bytes: a longer one is cut (a deleted file's loses its
      // "(deleted)" mark too), and the restore opens the cut one
      if (strlen(file) >= PATH_LEN) {
        fclose(f);
        refuse("process %d has a %zu byte path mapped, longer than a snapshot keeps (%d): this session cannot be frozen", list[i], strlen(file), PATH_LEN - 1);
      }
      if (strstr(file, "(deleted)")) continue;
      // shared memory the guest made is saved as an object and made again from memory, not reopened by name
      if (perms[3] == 's' && strstr(file, "/shm/")) continue;
      // opened as a restore opens it: a file that exists and cannot be opened that way fails the thaw too
      long probe = rsys(SYS_openat, AT_FDCWD, (long)file, (perms[3] == 's' && perms[1] == 'w' ? O_RDWR : O_RDONLY) | O_CLOEXEC, 0, 0, 0);
      if (probe >= 0) {
        rsys(SYS_close, probe, 0, 0, 0, 0, 0);
        continue;
      }
      char comm[32] = "";
      snprintf(path, sizeof(path), "/proc/%d/comm", list[i]);
      int fd = open(path, O_RDONLY | O_CLOEXEC);
      if (fd >= 0) {
        ssize_t got = read(fd, comm, sizeof(comm) - 1);
        comm[got > 0 ? strcspn(comm, "\n") : 0] = 0;
        close(fd);
      }
      fclose(f);
      refuse("process %d (%s) has %s mapped, which a restore could not open (%ld): this session cannot be frozen", list[i], comm, file, probe);
    }
    fclose(f);
  }
}

// The session's loop would start the next one, which the save would then hold: the file keeps it from that.
static void end_spill_job(void) {
  char path[PATH_LEN];
  const char *root = getenv("DDNATV_ROOT");
  snprintf(path, sizeof(path), "%s/tmp/.dd-zram.store.end", root ? root : "");
  int fd = open(path, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
  if (fd >= 0) close(fd);
}

// ddspill holds a web helper for milliseconds at a time, and only one tracer can: each one ends between two pieces.
static void end_spills(void) {
  struct timespec wait = {0, 30 * 1000000};
  end_spill_job();
  for (int tries = 0, quiet = 0; tries < 100 && quiet < 2; tries++) {
    check_dump_cancelled();
    int found = 0;
    DIR *d = opendir("/proc");
    struct dirent *e;
    while (d && (e = readdir(d))) {
      pid_t pid = (pid_t)atoi(e->d_name);
      char path[64], name[32] = "";
      snprintf(path, sizeof(path), "/proc/%d/comm", pid);
      if (pid <= 0 || read_text(path, name, sizeof(name)) <= 0 || strcmp(name, "ddspill\n") || !process_alive(pid)) continue;
      if (kill(pid, SIGTERM) == 0) found = 1;
    }
    if (d) closedir(d);
    quiet = found ? 0 : quiet + 1;
    nanosleep(&wait, NULL);
  }
}

enum dump_mode { DUMP_ONLY, KILL_AFTER, COMMIT_STDIN };

static void start_dump(enum dump_mode mode) {
  struct sigaction action = {.sa_handler = cancel_dump, .sa_flags = SA_RESTART};
  sigemptyset(&action.sa_mask);
  if (sigaction(SIGTERM, &action, NULL) || signal(SIGPIPE, SIG_IGN) == SIG_ERR) give_up("cannot handle cancellation");
  sigset_t term;
  sigemptyset(&term);
  sigaddset(&term, SIGTERM);
  if (sigprocmask(SIG_UNBLOCK, &term, NULL)) give_up("cannot unblock cancellation");
  if (mode == COMMIT_STDIN) fprintf(stderr, "ddsnap: cancellable\n");
}

static void finish_dump(const pid_t *list, int count, enum dump_mode mode) {
  if (mode == COMMIT_STDIN) {
    fprintf(stderr, "ddsnap: ready\n");
    struct pollfd input = {.fd = STDIN_FILENO, .events = POLLIN};
    for (;;) {
      // A queued commit takes precedence over a concurrent cancellation.
      int cancelled = dump_cancelled;
      int ready = poll(&input, 1, cancelled ? 0 : 100);
      if ((!ready && !cancelled) || (ready < 0 && errno == EINTR)) continue;
      char command;
      if (ready <= 0 || !(input.revents & POLLIN) || read(STDIN_FILENO, &command, 1) != 1 || command != 'K')
        give_up("save cancelled");
      dump_committed = 1;
      break;
    }
  } else {
    check_dump_cancelled();
    if (mode == DUMP_ONLY) return;
    dump_committed = 1;
  }
  // The killed processes' TCP connections end with a reset: one left in TIME_WAIT keeps its listener's
  // port from being bound again by the restore.
  for (int i = 0; i < set.nobjs; i++)
    if (objs[i].kind == OBJ_SOCKET && sock_dups[i] >= 0)
      setsockopt(sock_dups[i], SOL_SOCKET, SO_LINGER, &(struct linger){1, 0}, sizeof(struct linger));
  for (int i = 0; i < count; i++) kill(list[i], SIGKILL);
  for (int i = 0; i < set.nobjs; i++)
    if (objs[i].kind == OBJ_SOCKET && sock_dups[i] >= 0) close(sock_dups[i]);
}

static int cmd_dump(const char *dir, enum dump_mode mode, pid_t *roots, int nroots) {
  snapdir = dir;
  start_dump(mode);
  int kill_after = mode != DUMP_ONLY;
  int64_t began = clock_ns(CLOCK_MONOTONIC), stopped = 0, written = 0;
  procs = xcalloc(MAX_PROCS, sizeof(*procs));
  objs = xcalloc(MAX_OBJS, sizeof(*objs));
  epolls = xcalloc(MAX_EPOLL, sizeof(*epolls));
  vmas = xcalloc(MAX_VMAS, sizeof(*vmas));
  for (int i = 0; i < MAX_OBJS; i++) sock_dups[i] = anon_dups[i] = -1;
  long made = syscall(SYS_mkdirat, AT_FDCWD, dir, 0700);
  if (made != 0 && made != -EEXIST) die("mkdir %s: %ld", dir, made);
  if (mode == COMMIT_STDIN) {
    pending_slot = (int)syscall(SYS_openat, AT_FDCWD, dir, O_DIRECTORY | O_RDONLY | O_CLOEXEC, 0);
    if (pending_slot < 0) give_up("cannot open pending slot");
  }
  end_spills();
  pid_t list[MAX_PROCS];
  int count;
  collect_set(roots, nroots, list, &count);
  refuse_unplaceable_fds(list, count);
  // GPU state first, while every process still runs: each shim waits for its GPU and lets the driver go.
  // Letting go of a swapchain is a round trip to the display server, which answers only while its own
  // GPU calls are not held: clients go first, then the X servers, then the Wayland compositors. Within a
  // wave every process is asked before any is waited for.
  uint64_t vk_controls[MAX_PROCS] = {0};
  int waves[MAX_PROCS] = {0};
  for (int i = 0; i < count && !getenv("DDSNAP_NO_VK"); i++) {
    check_dump_cancelled();
    vk_controls[i] = vk_control_of(list[i]);
    if (vk_controls[i]) waves[i] = display_server_wave(list[i]);
  }
  end_without_gpu_state(list, vk_controls, count);
  refuse_unreachable_mappings(list, vk_controls, count);
  refuse_without_room(dir, save_size(list, vk_controls, count));
  for (int wave = 0; wave < 3; wave++) {
    check_dump_cancelled();
    uint64_t asked[MAX_PROCS] = {0};
    for (int i = 0; i < count; i++) {
      if (!vk_controls[i] || waves[i] != wave) continue;
      vk_lock_for_save();
      if (vk_request(list[i], vk_controls[i]) != 0) {
        if (process_alive(list[i])) vk_not_asked(list[i]);
        vk_controls[i] = 0;
        continue;
      }
      asked[i] = vk_controls[i];
      vk_asked_pid[vk_nasked] = list[i];
      vk_asked_ctl[vk_nasked++] = vk_controls[i];
    }
    vk_await(list, asked, count);
  }
  const int selected = count;
  // Stop everything before reading anything: the processes share objects. Processes keep forking and
  // exiting until they are stopped, so this repeats until the set holds still.
  for (int again = 1; again;) {
    again = 0;
    for (int i = 0; i < count; i++) {
      check_dump_cancelled();
      int r = seize_process(list[i]);
      if (r < 0) {
        say("process %d exited before it was stopped", list[i]);
        list[i--] = list[--count];
        // the slot freed at the end can take a process collect_set() adds, which has no shim asked
        vk_controls[i + 1] = vk_controls[count];
        vk_controls[count] = 0;
        continue;
      }
      if (r > 0) again = 1;
    }
    int before = count;
    collect_set(list, count, list, &count);
    if (count != before) again = 1;
  }
  // A process can start lingering after the roots were chosen; stopped, its flag is final.
  for (int i = 0; i < count; i++) {
    if (!lingering(list[i])) continue;
    say("%d has exited and only lingers: left out", list[i]);
    release_process(list[i]);
    list[i] = list[--count];
    vk_controls[i] = vk_controls[count];
    vk_controls[count] = 0;
    i--;
  }
  // Most of the session gone while it was being stopped (its game quit when the shims let go of the GPU,
  // say): what is left could never be thawed into a session, and writing it would end what remains.
  if (count * 2 < selected) refuse("%d of %d processes ended while the session was being stopped", selected - count, selected);
  // A process can have mapped something new since the first look, while the others were being stopped.
  refuse_unplaceable_fds(list, count);
  refuse_unreachable_mappings(list, vk_controls, count);
  // The session's root is gone: the session ended while it was being saved, and what was left of it (a few
  // helpers) would end the game if it were written and its originals killed. Before anything is drained.
  if (dump_root > 0 && find_root(list, count) < 0)
    refuse("the session's root %d is not among the processes saved: the session ended while it was being saved", dump_root);
  set.magic = SNAP_MAGIC;
  // as the session's programs read them, which is ahead of the kernel's in a session that runs shifted
  read_clock_shift(set.shift_ns);
  set.mono_ns = clock_ns(CLOCK_MONOTONIC) + set.shift_ns[0];
  set.boot_ns = clock_ns(CLOCK_BOOTTIME) + set.shift_ns[1];
  dump_dir = dir;
  step_all_to_calls(list, count);
  note_shared_files(list, count);
  stopped = clock_ns(CLOCK_MONOTONIC);
  for (int i = 0; i < count; i++) {
    check_dump_cancelled();
    struct snap_proc *p = &procs[i];
    target = list[i];
    char path[PATH_LEN + 32];
    snprintf(path, sizeof(path), "/proc/%d/mem", target);
    mem_fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDWR | O_CLOEXEC, 0);
    if (mem_fd < 0 && !process_alive(target)) {
      // killed while the session was being saved (Android's low-memory killer): the rest is still a session
      say("process %d ended while being saved: left out", target);
      list[i] = list[--count];
      vk_controls[i] = vk_controls[count];
      i--;
      continue;
    }
    if (mem_fd < 0) die("open %s: %s", path, strerror(-mem_fd));
    p->vpid = seen_as(target);
    p->vk_control = vk_controls[i];
    pid_fd = (int)syscall(SYS_pidfd_open, target, 0);
    if (pid_fd < 0) die("pidfd of %d", target);
    if (!find_svc()) {
      // its memory went with it (it ended after being listed)
      if (process_alive(target)) die("no svc instruction in %d", target);
      say("process %d ended while being saved: left out", target);
      close(mem_fd);
      close(pid_fd);
      list[i] = list[--count];
      vk_controls[i] = vk_controls[count];
      i--;
      continue;
    }
    pid_t tids[MAX_THREADS];
    int ntids = 0;
    snprintf(path, sizeof(path), "/proc/%d/task", target);
    DIR *d = opendir(path);
    struct dirent *e;
    while (d && (e = readdir(d))) {
      pid_t tid = (pid_t)atoi(e->d_name);
      if (tid <= 0) continue;
      if (ntids == MAX_THREADS) refuse("too many threads in %d", target);
      tids[ntids++] = tid;
    }
    if (d) closedir(d);
    dump_threads(p, tids, ntids);
    dump_process_info(p);
    save_owner_environment(dir, p->vpid, target);
    dump_fds(p, i);
    char name[64];
    snprintf(name, sizeof(name), "p%d.pages", p->vpid);
    int data = open_pages(dir, name);
    dump_memory(p, data);
    syscall(SYS_close, data);
    snprintf(name, sizeof(name), "p%d.idx", p->vpid);
    int idx = open_out(dir, name);
    for (int t = 0; t < nthreads; t++) {
      uint32_t insn = 0;
      int32_t id = 0;
      peek_mem(threads[t].regs.pc, &insn, sizeof(insn));
      int at = waited_id(&threads[t].regs, insn, &id);
      if (at >= 0) threads[t].regs.regs[at] = (uint64_t)(int64_t)(id > 0 ? seen_as(id) : -seen_as(-id));
      threads[t].tid = seen_as(threads[t].tid);
    }
    write_all(idx, threads, sizeof(threads[0]) * (size_t)nthreads);
    write_all(idx, vmas, sizeof(vmas[0]) * (size_t)nvmas);
    write_all(idx, runs, sizeof(runs[0]) * (size_t)nruns);
    write_all(idx, fds, sizeof(fds[0]) * (size_t)nfds);
    write_all(idx, locks, sizeof(locks[0]) * (size_t)nlocks);
    syscall(SYS_close, idx);
    syscall(SYS_close, mem_fd);
    syscall(SYS_close, pid_fd);
    say("dumped %d (%s): %d threads, %d mappings, %d fds, %d held locks", target, p->comm, nthreads, nvmas, nfds, nlocks);
    fprintf(stderr, "ddsnap: progress %d %d\n", i + 1, count);
  }
  set.nprocs = count;
  set.root = dump_root > 0 ? find_root(list, count) : -1;
  for (int i = 0; i < count; i++) {
    procs[i].parent = -1;
    for (int j = 0; j < count; j++)
      if (procs[j].vpid == procs[i].vppid) procs[i].parent = j;
  }
  collect_zombies(list, count);
  check_dump_cancelled();
  pair_sockets();
  begin_dump_changes();
  syscall(SYS_close, objdata);
  check_dump_cancelled();
  int out = open_out(dir, "set");
  write_all(out, &set, sizeof(set));
  write_all(out, procs, sizeof(procs[0]) * (size_t)set.nprocs);
  write_all(out, objs, sizeof(objs[0]) * (size_t)set.nobjs);
  write_all(out, epolls, sizeof(epolls[0]) * (size_t)set.nepoll);
  write_all(out, zombies, sizeof(zombies[0]) * (size_t)nzombies);
  syscall(SYS_close, out);
  int pairs = 0, external = 0, tcp_pairs = 0, ip = 0;
  for (int i = 0; i < set.nobjs; i++) {
    if (objs[i].kind == OBJ_UNIX && objs[i].peer > i) pairs++;
    if (objs[i].kind == OBJ_UNIX && objs[i].external) external++;
    if (objs[i].kind == OBJ_SOCKET && objs[i].peer > i) tcp_pairs++;
    if (objs[i].kind == OBJ_SOCKET) ip++;
  }
  fprintf(stderr,
          "ddsnap: saved %d processes, %d objects (%d socket pairs, %d sockets leaving the set, %d IP sockets, %d TCP "
          "connections inside the set), %d epoll entries, %d ended processes\n",
          set.nprocs, set.nobjs, pairs, external, ip, tcp_pairs, set.nepoll, nzombies);
  finish_dump(list, count, mode);
  written = clock_ns(CLOCK_MONOTONIC);
  if (kill_after) drop_file_cache(list, count);
  // where a slow save went: the programs' GPU state and stopping them, their memory, letting the cache go
  fprintf(stderr, "ddsnap: %lld ms to stop the session, %lld ms to write it, %lld ms after\n", (long long)((stopped - began) / 1000000),
          (long long)((written - stopped) / 1000000), (long long)((clock_ns(CLOCK_MONOTONIC) - written) / 1000000));
  if (!kill_after) {
    vk_rebuild_asked();
    release_seized();
  }
  return 0;
}

/* ============================================================= restore */

struct frame {
  uint64_t robust_head, robust_len;
  uint64_t go_addr, pad;
  siginfo_t info;
  ucontext_t uc;
};

long ddsnap_clone(unsigned long flags, void *stack, int *ptid, unsigned long tls, int *ctid);
void ddsnap_enter(void *frame_base) __attribute__((noreturn));

// New threads wait on the barrier's go word, set their robust list and return into their saved state.
__asm__(".text\n"
        ".global ddsnap_clone\n"
        ".type ddsnap_clone, %function\n"
        "ddsnap_clone:\n"
        "  mov x8, #220\n"
        "  svc #0\n"
        "  cbz x0, 1f\n"
        "  ret\n"
        "1:\n"
        "  mov x0, sp\n"
        ".global ddsnap_enter\n"
        ".type ddsnap_enter, %function\n"
        "ddsnap_enter:\n"
        "  mov sp, x0\n"
        "  ldr x9, [sp, #16]\n"
        "2:\n"
        "  ldr w1, [x9]\n"
        "  cbnz w1, 3f\n"
        "  mov x0, x9\n"
        "  mov x1, #0\n"  // FUTEX_WAIT (shared: the barrier lives in a memfd)
        "  mov x2, #0\n"
        "  mov x3, #0\n"
        "  mov x8, #98\n"
        "  svc #0\n"
        "  b 2b\n"
        "3:\n"
        "  ldr x0, [sp]\n"
        "  ldr x1, [sp, #8]\n"
        "  cbz x0, 4f\n"
        "  mov x8, #99\n"
        "  svc #0\n"
        "4:\n"
        "  add sp, sp, #32\n"
        "  mov x8, #139\n"
        "  svc #0\n"
        "  brk #0\n"
        ".size ddsnap_clone, . - ddsnap_clone\n");

static struct barrier *bar;
static char **self_argv;
static char self_path[PATH_LEN];  // see main()

static void build_frame(struct frame *f, const struct snap_thread *t) {
  memset(f, 0, sizeof(*f));
  f->robust_head = t->robust_head;
  f->robust_len = t->robust_len;
  f->go_addr = (uint64_t)&bar->go;
  mcontext_t *mc = &f->uc.uc_mcontext;
  for (int i = 0; i < 31; i++) mc->regs[i] = t->regs.regs[i];
  mc->sp = t->regs.sp;
  mc->pc = t->regs.pc;
  mc->pstate = t->regs.pstate;
  // The faults an old return address signature raises reach the session preload's handler (pacfix.c)
  // in every thread: a thread that blocks them (Mesa's block every signal) would be killed by the kernel.
  uint64_t mask = t->sigmask & ~((1ULL << (SIGILL - 1)) | (1ULL << (SIGSEGV - 1)) | (1ULL << (SIGBUS - 1)));
  memcpy(&f->uc.uc_sigmask, &mask, sizeof(mask));
  f->uc.uc_stack = t->altstack;
  f->uc.uc_stack.ss_flags &= ~SS_ONSTACK;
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

static int overlaps(uint64_t s1, uint64_t e1, uint64_t s2, uint64_t e2) { return s1 < e2 && s2 < e1; }

static uint64_t kernel_stack, kernel_stack_end;  // see leave_kernel_stack()
static int left_stack;

// Kernels built with CONFIG_MSEAL_SYSTEM_MAPPINGS seal the vdso and vvar: they cannot be moved to where the
// saved process had them (see stand_in_vdso()). Known before the raw calls start: the answer is cached.
static int sealed_specials = -1;

static int specials_sealed(void) {
  if (sealed_specials >= 0) return sealed_specials;
  sealed_specials = 0;
  FILE *f = fopen("/proc/self/smaps", "r");
  char line[1024];
  int in_vdso = 0;
  while (f && fgets(line, sizeof(line), f)) {
    if (strstr(line, "[vdso]")) {
      in_vdso = 1;
    } else if (in_vdso && !strncmp(line, "VmFlags:", 8)) {
      sealed_specials = strstr(line, " sl ") != NULL || strstr(line, " sl\n") != NULL;
      break;
    }
  }
  if (f) fclose(f);
  return sealed_specials;
}

static int collides(uint64_t *vdso, uint64_t *vdso_end, uint64_t *vvar, uint64_t *vvar_end) {
  int sealed = specials_sealed();
  FILE *f = fopen("/proc/self/maps", "r");
  char line[1024];
  int clash = 0;
  while (f && fgets(line, sizeof(line), f)) {
    uint64_t s, e;
    if (sscanf(line, "%" SCNx64 "-%" SCNx64, &s, &e) != 2) continue;
    if (left_stack && s == kernel_stack) continue;
    int is_vdso = strstr(line, "[vdso]") != NULL, is_vvar = strstr(line, "[vvar]") != NULL;
    if (is_vdso) {
      *vdso = s;
      *vdso_end = e;
    } else if (is_vvar) {
      *vvar = s;
      *vvar_end = e;
    }
    for (int i = 0; i < nvmas && !clash; i++) {
      if (vmas[i].kind == VMA_SKIP) continue;
      if (!overlaps(s, e, vmas[i].start, vmas[i].end)) continue;
      if (((is_vdso && vmas[i].kind == VMA_VDSO) || (is_vvar && vmas[i].kind == VMA_VVAR)) &&
          (!sealed || (s == vmas[i].start && e == vmas[i].end)))
        continue;
      clash = 1;
      line[strcspn(line, "\n")] = 0;
      say("restorer's %s is where the process has %llx-%llx", line, (unsigned long long)vmas[i].start,
          (unsigned long long)vmas[i].end);
    }
  }
  if (f) fclose(f);
  return clash;
}

static void load_set(void) {
  int in = open_in(snapdir, "set");
  read_all(in, &set, sizeof(set), 0);
  if (set.magic != SNAP_MAGIC) die("%s is not a snapshot", snapdir);
  if (set.nprocs < 1 || set.nprocs > MAX_PROCS) die("invalid snapshot process count %d", set.nprocs);
  if (set.nobjs < 0 || set.nobjs > MAX_OBJS) die("invalid snapshot object count %d", set.nobjs);
  if (set.nepoll < 0 || set.nepoll > MAX_EPOLL) die("invalid snapshot epoll registration count %d", set.nepoll);
  procs = xcalloc((size_t)set.nprocs, sizeof(*procs));
  objs = xcalloc((size_t)set.nobjs + 1, sizeof(*objs));
  epolls = xcalloc((size_t)set.nepoll + 1, sizeof(*epolls));
  off_t at = sizeof(set);
  read_all(in, procs, sizeof(procs[0]) * (size_t)set.nprocs, at);
  at += (off_t)(sizeof(procs[0]) * (size_t)set.nprocs);
  if (set.nobjs) read_all(in, objs, sizeof(objs[0]) * (size_t)set.nobjs, at);
  at += (off_t)(sizeof(objs[0]) * (size_t)set.nobjs);
  if (set.nepoll) read_all(in, epolls, sizeof(epolls[0]) * (size_t)set.nepoll, at);
  at += (off_t)(sizeof(epolls[0]) * (size_t)set.nepoll);
  struct stat whole;
  off_t left = fstat(in, &whole) == 0 && whole.st_size > at ? whole.st_size - at : 0;
  nzombies = (int)(left / (off_t)sizeof(zombies[0]));
  if (left % (off_t)sizeof(zombies[0]) || nzombies > MAX_ZOMBIES) die("%s ends in %lld bytes that are not its own", snapdir, (long long)left);
  if (nzombies) read_all(in, zombies, sizeof(zombies[0]) * (size_t)nzombies, at);
  syscall(SYS_close, in);
}

static void load_proc(int index) {
  struct snap_proc *p = &procs[index];
  char name[64];
  snprintf(name, sizeof(name), "p%d.idx", p->vpid);
  int in = open_in(snapdir, name);
  nthreads = p->nthreads;
  nvmas = p->nvmas;
  nfds = p->nfds;
  nruns = p->nruns;
  vmas = xcalloc((size_t)nvmas + 1, sizeof(*vmas));
  runs = xcalloc((size_t)nruns + 1, sizeof(*runs));
  off_t at = 0;
  read_all(in, threads, sizeof(threads[0]) * (size_t)nthreads, at);
  at += (off_t)(sizeof(threads[0]) * (size_t)nthreads);
  read_all(in, vmas, sizeof(vmas[0]) * (size_t)nvmas, at);
  at += (off_t)(sizeof(vmas[0]) * (size_t)nvmas);
  if (nruns) read_all(in, runs, sizeof(runs[0]) * (size_t)nruns, at);
  at += (off_t)(sizeof(runs[0]) * (size_t)nruns);
  if (nfds > MAX_FDS) die("process %d: %d descriptors in the snapshot, more than %d", p->vpid, nfds, MAX_FDS);
  read_all(in, fds, sizeof(fds[0]) * (size_t)nfds, at);
  at += (off_t)(sizeof(fds[0]) * (size_t)nfds);
  struct stat whole;
  off_t left = fstat(in, &whole) == 0 && whole.st_size > at ? whole.st_size - at : 0;
  nlocks = (int)(left / (off_t)sizeof(locks[0]));
  if (left % (off_t)sizeof(locks[0]) || nlocks > MAX_LOCKS) die("process %d ends in %lld bytes that are not its own", p->vpid, (long long)left);
  if (nlocks) read_all(in, locks, sizeof(locks[0]) * (size_t)nlocks, at);
  for (int i = 0; i < nlocks; i++)
    if (locks[i].thread < 0 || locks[i].thread >= nthreads) die("process %d: a lock held by no thread of its own", p->vpid);
  syscall(SYS_close, in);
  // an older dump kept these numbers, which a restore now keeps for itself
  for (int i = 0; i < nfds; i++)
    if (restorer_fd(fds[i].fd)) die("process %d's descriptor %d is where a restore keeps its own", p->vpid, fds[i].fd);
}

static const char *sockname(const char *name, int len) {
  static char out[2][128];
  static int which;
  char *o = out[which ^= 1];
  if (len <= 0) return "(unnamed)";
  if (len > 110) len = 110;
  if (name[0] == 0) {
    snprintf(o, 128, "@%.*s", len - 1, name + 1);
  } else {
    snprintf(o, 128, "%.*s", (int)strnlen(name, (size_t)len), name);
  }
  return o;
}

// Prints a snapshot's processes and the sockets that leave it.
// DDSNAP_INFO_PEERS=<pid>: that process's Unix sockets, each with the descriptors that hold its peer.
static void info_peers(int32_t vpid) {
  int who = -1;
  for (int i = 0; i < set.nprocs; i++)
    if (procs[i].vpid == vpid) who = i;
  if (who < 0) return;
  load_proc(who);
  int n = nfds;
  struct snap_fd *mine = xcalloc((size_t)n + 1, sizeof(*mine));
  memcpy(mine, fds, sizeof(*mine) * (size_t)n);
  free(vmas);
  free(runs);
  for (int f = 0; f < n; f++) {
    if (mine[f].kind != FD_OBJ || objs[mine[f].obj].kind != OBJ_UNIX) continue;
    struct snap_obj *o = &objs[mine[f].obj];
    printf("fd %d: object %d (%s) peer %d:", mine[f].fd, mine[f].obj, o->path, o->peer);
    for (int i = 0; i < set.nprocs && o->peer >= 0; i++) {
      load_proc(i);
      for (int g = 0; g < nfds; g++)
        if (fds[g].kind == FD_OBJ && fds[g].obj == o->peer) printf(" %s/%d fd %d", procs[i].comm, procs[i].vpid, fds[g].fd);
      free(vmas);
      free(runs);
    }
    printf("\n");
  }
  free(mine);
}

static int cmd_info(void) {
  load_set();
  if (getenv("DDSNAP_INFO_PEERS")) {
    info_peers(atoi(getenv("DDSNAP_INFO_PEERS")));
    return 0;
  }
  static const char *kinds[] = {"pipe", "unix", "socket", "eventfd", "timerfd", "signalfd", "epoll", "inotify", "memfile",
                                "dev", "pidfd", "null"};
  int counts[OBJ_NULL + 1] = {0};
  for (int i = 0; i < set.nobjs; i++)
    if (objs[i].kind >= 0 && objs[i].kind <= OBJ_NULL) counts[objs[i].kind]++;
  printf("%d processes, %d objects:", set.nprocs, set.nobjs);
  for (int k = 0; k <= OBJ_NULL; k++)
    if (counts[k]) printf(" %d %s", counts[k], kinds[k]);
  printf("\n");
  for (int i = 0; i < set.nprocs; i++) {
    struct snap_proc *p = &procs[i];
    load_proc(i);
    printf("%3d pid %-6d parent %-3d %-16s %3d threads %4d mappings %3d fds%s\n", i, p->vpid, p->parent, p->comm, p->nthreads,
           p->nvmas, p->nfds, p->vk_control ? " gpu" : "");
    for (int f = 0; f < nfds; f++) {
      if (fds[f].kind != FD_OBJ) continue;
      struct snap_obj *o = &objs[fds[f].obj];
      if (o->kind == OBJ_UNIX && o->external)
        printf("      fd %-5d -> %s%s\n", fds[f].fd, o->external == 1 ? sockname(o->peer_name, o->peer_namelen) : "",
               o->external == 2 ? "(unconnected)" : o->external == 3 ? "(peer outside, unnamed)" : "");
      if (o->kind == OBJ_SOCKET) printf("      fd %-5d -> network socket (domain %d)\n", fds[f].fd, o->sodomain);
      if (o->kind == OBJ_DEV) printf("      fd %-5d -> device %s\n", fds[f].fd, o->path);
    }
    free(vmas);
    free(runs);
  }
  return 0;
}

/* -------------------------------------------- the coordinator's objects */

static int obj_fd(int id) { return OBJ_FD_BASE + id; }

static void place(int fd, int id) {
  if (fd < 0) fd = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDWR, 0);
  if (fd != obj_fd(id)) {
    syscall(SYS_dup3, fd, obj_fd(id), 0);
    syscall(SYS_close, fd);
  }
}

static int open_named_pipe(const char *path, int ends[2], int32_t *read_outside) {
  if (path[0] != '/') return -1;
  long reader = syscall(SYS_openat, AT_FDCWD, path, O_WRONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC, 0);
  long both = syscall(SYS_openat, AT_FDCWD, path, O_RDWR | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC, 0);
  *read_outside = reader >= 0 && both >= 0;
  if (both < 0) {
    if (reader >= 0) syscall(SYS_close, reader);
    return -1;
  }
  struct stat st;
  ends[0] = ends[1] = -1;
  if (fstat((int)both, &st) == 0 && S_ISFIFO(st.st_mode)) {
    char self_fd[48];
    snprintf(self_fd, sizeof(self_fd), "/proc/self/fd/%ld", both);
    ends[0] = (int)syscall(SYS_openat, AT_FDCWD, self_fd, O_RDONLY, 0);
    ends[1] = (int)syscall(SYS_openat, AT_FDCWD, self_fd, O_WRONLY, 0);
  }
  syscall(SYS_close, both);
  if (reader >= 0) syscall(SYS_close, reader);
  if (ends[0] >= 0 && ends[1] >= 0) return 0;
  *read_outside = 0;
  for (int i = 0; i < 2; i++)
    if (ends[i] >= 0) syscall(SYS_close, ends[i]);
  return -1;
}

static int send_pending(int fd, struct snap_obj *o, int data) {
  int unread = 0;
  if (!o->data_len || (o->kind == OBJ_PIPE && ioctl(fd, FIONREAD, &unread) == 0 && unread)) return 1;
  int whole = 1;
  char *buf = malloc(o->data_len);
  read_all(data, buf, o->data_len, (off_t)o->data_off);
  if (o->kind == OBJ_PIPE) {
    if (syscall(SYS_fcntl, fd, F_SETPIPE_SZ, (long)(o->data_len + 65536)) < 0)
      syscall(SYS_fcntl, fd, F_SETPIPE_SZ, (long)o->data_len);
    long flags = syscall(SYS_fcntl, fd, F_GETFL), n = 1;
    syscall(SYS_fcntl, fd, F_SETFL, flags | O_NONBLOCK);
    uint64_t at = 0;
    while (at < o->data_len && ((n = syscall(SYS_write, fd, buf + at, o->data_len - at)) > 0 || n == -EINTR)) at += n > 0 ? (uint64_t)n : 0;
    syscall(SYS_fcntl, fd, F_SETFL, flags);
    whole = at == o->data_len;
    if (!whole) say("pipe %s took %llu of %llu saved bytes: %ld", o->path, (unsigned long long)at, (unsigned long long)o->data_len, n);
  } else if (o->sotype == SOCK_STREAM) {
    write_all(fd, buf, o->data_len);
  } else {
    for (uint64_t at = 0; at + 4 <= o->data_len;) {
      uint32_t len;
      memcpy(&len, buf + at, 4);
      at += 4;
      send(fd, buf + at, len, MSG_DONTWAIT | MSG_NOSIGNAL);
      at += len;
    }
  }
  free(buf);
  return whole;
}

// Creates every object once, at OBJ_FD_BASE + id, before any process is started.
// Servers outside the set whose protocol has no state across requests: a restored client is connected
// to the server of the new session under the same name. The DirectAudio relay's state is taken back after
// (resume_directaudio()). Every other connection out of the set comes back closed, which its client sees as
// the server going away.
static int reconnectable(const struct snap_obj *o) {
  static const char *names[] = {"/droiddeck-display-buffers", "/directaudio/relay.sock"};
  if (o->peer_namelen <= 0 || o->peer_name[0] == 0) return 0;
  for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
    size_t n = strlen(names[i]);
    size_t len = strnlen(o->peer_name, (size_t)o->peer_namelen);
    if (len >= n && !memcmp(o->peer_name + len - n, names[i], n)) return 1;
  }
  return 0;
}

static int reconnect(const struct snap_obj *o) {
  struct sockaddr_un a;
  memset(&a, 0, sizeof(a));
  a.sun_family = AF_UNIX;
  memcpy(a.sun_path, o->peer_name, (size_t)o->peer_namelen < sizeof(a.sun_path) ? (size_t)o->peer_namelen : sizeof(a.sun_path) - 1);
  // The new session's servers start beside the restore: one not listening yet is given a few seconds, once.
  static char gave_up[8][sizeof(a.sun_path)];
  static int ngave_up;
  int waited = 0;
  for (int i = 0; i < ngave_up; i++) waited |= !strcmp(gave_up[i], a.sun_path);
  int err = 0;
  for (int tries = 0; tries < (waited ? 1 : 30); tries++) {
    int fd = socket(AF_UNIX, o->sotype, 0);
    if (fd >= 0 && connect(fd, (struct sockaddr *)&a, sizeof(a)) == 0) {
      say("reconnected to %s", a.sun_path);
      return fd;
    }
    err = errno;
    if (fd >= 0) close(fd);
    if (err != ENOENT && err != ECONNREFUSED) break;
    if (tries + 1 < (waited ? 1 : 30)) usleep(100 * 1000);
  }
  if (!waited && ngave_up < 8) snprintf(gave_up[ngave_up++], sizeof(gave_up[0]), "%s", a.sun_path);
  say("could not reconnect to %s: %s", a.sun_path, strerror(err));
  int sv[2];
  if (socketpair(AF_UNIX, o->sotype, 0, sv) != 0) return -1;
  close(sv[1]);
  return sv[0];
}

// A listening or datagram IP socket bound again to its address; connections out of the set come back closed.
static int ip_rebind(const struct snap_obj *o) {
  if ((o->sodomain != AF_INET && o->sodomain != AF_INET6) || !o->namelen) return -1;
  int fd = socket(o->sodomain, o->sotype, 0);
  if (fd < 0) return -1;
  int one = 1;
  setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
  int ok = bind(fd, (const struct sockaddr *)o->name, (socklen_t)o->namelen) == 0 && (!o->listening || listen(fd, 128) == 0) &&
           (o->sotype != SOCK_DGRAM || !o->peer_namelen ||
            connect(fd, (const struct sockaddr *)o->peer_name, (socklen_t)o->peer_namelen) == 0);
  int err = errno;
  char addr[64] = "?";
  const struct sockaddr *sa = (const struct sockaddr *)o->name;
  if (sa->sa_family == AF_INET)
    snprintf(addr, sizeof(addr), "%s:%u", inet_ntoa(((const struct sockaddr_in *)sa)->sin_addr),
             ntohs(((const struct sockaddr_in *)sa)->sin_port));
  else if (sa->sa_family == AF_INET6)
    snprintf(addr, sizeof(addr), "[v6]:%u", ntohs(((const struct sockaddr_in6 *)sa)->sin6_port));
  say("IP socket %d (%s%s) at %s: %s", o->id, o->sotype == SOCK_DGRAM ? "datagram" : "stream", o->listening ? ", listening" : "",
      addr, ok ? "bound again" : strerror(err));
  if (ok) return fd;
  close(fd);
  return -1;
}

// Shared memory whose file was removed while in use (Chromium's) comes back as such a file, not as a memfd:
// Android's policy does not let an app open a memfd again, so no read-only descriptor of one can be made, and
// Chromium's new processes exit when a descriptor promised read-only is writable.
static int removed_shm_file(const char *path, int id) {
  const char *name = strrchr(path, '/');
  char fresh[PATH_LEN + 48];
  if (path[0] != '/' || !strstr(path, "/shm/")) return -1;
  snprintf(fresh, sizeof(fresh), "%.*s/.ddsnap-%d-%d", (int)(name - path), path, (int)getpid(), id);
  // the next save reads it back with " (deleted)" behind it
  if (strlen(fresh) + sizeof(" (deleted)") > PATH_LEN) return -1;
  int fd = (int)syscall(SYS_openat, AT_FDCWD, fresh, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW, 0600);
  if (fd >= 0) syscall(SYS_unlinkat, AT_FDCWD, fresh, 0);
  return fd;
}

static int write_at(int fd, const char *buf, size_t len, uint64_t off) {
  while (len > 0) {
    long n = syscall(SYS_pwrite64, fd, buf, len, (long)off);
    if (n == -EINTR) continue;
    if (n <= 0) return -1;
    buf += n;
    len -= (size_t)n;
    off += (uint64_t)n;
  }
  return 0;
}

static int fill_memfile(int fd, int data, const struct snap_obj *o) {
  if (syscall(SYS_ftruncate, fd, (long)o->size) != 0) return -1;
  int failed = 0;
  char *buf = malloc(CHUNK);
  if (o->flags & MEMFILE_SPARSE) {
    // pieces: the holes between them stay holes
    for (uint64_t at = 0; !failed && at + 16 <= o->data_len;) {
      uint64_t head[2];
      read_all(data, head, sizeof(head), (off_t)(o->data_off + at));
      at += sizeof(head);
      for (uint64_t done = 0; !failed && done < head[1]; done += CHUNK) {
        size_t step = head[1] - done > CHUNK ? CHUNK : head[1] - done;
        read_all(data, buf, step, (off_t)(o->data_off + at + done));
        failed = write_at(fd, buf, step, head[0] + done) != 0;
      }
      at += head[1];
    }
  } else {
    for (uint64_t at = 0; !failed && at < o->data_len; at += CHUNK) {
      size_t step = o->data_len - at > CHUNK ? CHUNK : o->data_len - at;
      read_all(data, buf, step, (off_t)(o->data_off + at));
      failed = write_at(fd, buf, step, at) != 0;
    }
  }
  free(buf);
  if (failed) return -1;
  return syscall(SYS_ftruncate, fd, (long)o->size) == 0 ? 0 : -1;
}

// Both ends of a TCP connection inside the set, as a new loopback connection: sv[0] for o, sv[1] for its peer.
static int tcp_pair(const struct snap_obj *o, int sv[2]) {
  struct sockaddr_storage a;
  memset(&a, 0, sizeof(a));
  socklen_t al;
  if (o->sodomain == AF_INET6) {
    struct sockaddr_in6 *s6 = (struct sockaddr_in6 *)&a;
    s6->sin6_family = AF_INET6;
    s6->sin6_addr = in6addr_loopback;
    al = sizeof(*s6);
  } else {
    struct sockaddr_in *s4 = (struct sockaddr_in *)&a;
    s4->sin_family = AF_INET;
    s4->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    al = sizeof(*s4);
  }
  int l = socket(o->sodomain, SOCK_STREAM, 0);
  if (l < 0) return -1;
  int ok = bind(l, (struct sockaddr *)&a, al) == 0 && listen(l, 1) == 0 && getsockname(l, (struct sockaddr *)&a, &al) == 0;
  sv[0] = ok ? socket(o->sodomain, SOCK_STREAM, 0) : -1;
  ok = sv[0] >= 0 && connect(sv[0], (struct sockaddr *)&a, al) == 0;
  sv[1] = ok ? accept(l, NULL, NULL) : -1;
  close(l);
  if (sv[1] >= 0) return 0;
  if (sv[0] >= 0) close(sv[0]);
  return -1;
}

// The app and the native hook know the table of handed-off programs (struct ddh_table, hook/handoff.c) by its
// name. Told by its contents: a session saved after an older version loaded it holds the table under another name.
static const char *memfile_name(int data, const struct snap_obj *o) {
  struct {
    uint64_t at, len;
    int32_t magic;
  } head = {0};
  size_t skip = o->flags & MEMFILE_SPARSE ? 0 : offsetof(__typeof__(head), magic);
  size_t want = offsetof(__typeof__(head), magic) + sizeof(head.magic) - skip;
  if (o->size != 64 + 1024 * 64 || o->data_len < want) return "ddsnap";
  read_all(data, (char *)&head + skip, want, (off_t)o->data_off);
  return !head.at && head.magic == 0x6464686f ? "ddnatv-handoff" : "ddsnap";
}

static void create_objects(void) {
  int data = open_in(snapdir, "objects.data");
  for (int i = 0; i < set.nobjs; i++) {
    struct snap_obj *o = &objs[i];
    int fd = -1;
    switch (o->kind) {
      case OBJ_PIPE: {
        int p[2];
        o->external = 0;
        int named = open_named_pipe(o->path, p, &o->external) == 0;
        if (named || syscall(SYS_pipe2, p, 0) == 0) {
          if (!o->external && !send_pending(p[1], o, data) && !named) die("pipe %s does not hold its saved bytes", o->path);
          // The read end and the write end share the object id; descriptors pick their end by access mode.
          syscall(SYS_dup3, p[1], OBJ_FD_BASE + MAX_OBJS + i, 0);
          syscall(SYS_close, p[1]);
          fd = p[0];
        }
        break;
      }
      case OBJ_UNIX:
        if (o->listening) {
          fd = socket(AF_UNIX, o->sotype, 0);
          struct sockaddr_un a;
          memset(&a, 0, sizeof(a));
          a.sun_family = AF_UNIX;
          memcpy(a.sun_path, o->name, (size_t)o->namelen);
          if (o->name[0]) unlink(a.sun_path);
          if (bind(fd, (struct sockaddr *)&a, (socklen_t)(sizeof(sa_family_t) + (size_t)o->namelen)) != 0 || listen(fd, 128) != 0)
            say("listener %s: %s", o->name[0] ? o->name : o->name + 1, strerror(errno));
        } else if (o->peer >= 0 && o->peer < i) {
          break;  // made with its peer
        } else if (o->peer < 0 && o->external == 1 && reconnectable(o)) {
          fd = reconnect(o);
        } else {
          int sv[2];
          if (socketpair(AF_UNIX, o->sotype, 0, sv) == 0) {
            if (o->peer > i) {
              send_pending(sv[0], &objs[o->peer], data);
              send_pending(sv[1], o, data);
              place(sv[1], o->peer);
            } else {
              send_pending(sv[1], o, data);
              syscall(SYS_close, sv[1]);  // the other end left the set: reads see end of file
            }
            fd = sv[0];
          }
        }
        break;
      case OBJ_SOCKET: {
        if (o->peer >= 0 && o->peer < i) break;  // made with its peer
        int sv[2];
        if (o->peer > i) say("TCP connection %d-%d made again", i, o->peer);
        if (o->peer > i && tcp_pair(o, sv) == 0) {
          send_pending(sv[0], &objs[o->peer], data);
          send_pending(sv[1], o, data);
          place(sv[1], o->peer);
          fd = sv[0];
          break;
        }
        if (o->sodomain == AF_NETLINK) {
          // listening to the kernel again (libusb's hotplug monitor); a stand-in would read as hung up
          fd = socket(AF_NETLINK, o->sotype | SOCK_CLOEXEC, o->sockproto);
          if (fd >= 0 && o->namelen >= (int)sizeof(struct sockaddr_nl)) {
            struct sockaddr_nl a;
            memcpy(&a, o->name, sizeof(a));
            a.nl_pid = 0;
            if (bind(fd, (struct sockaddr *)&a, sizeof(a)) != 0) say("netlink %d: bind: %s", o->sockproto, strerror(errno));
          }
          if (fd >= 0) break;
        }
        if ((o->listening || o->sotype == SOCK_DGRAM) && (fd = ip_rebind(o)) >= 0) break;
        if (socketpair(AF_UNIX, o->sotype == SOCK_DGRAM ? SOCK_DGRAM : SOCK_STREAM, 0, sv) == 0) {
          syscall(SYS_close, sv[1]);
          fd = sv[0];
        }
        break;
      }
      case OBJ_EVENTFD:
        fd = eventfd((unsigned)o->evcount, o->flags & EFD_SEMAPHORE);
        break;
      case OBJ_TIMERFD:
        fd = timerfd_create(o->clockid, 0);
        // A timer that expired while the session was held, its expiry not read yet, expires again at once: a
        // one-shot timer is armed again only by whoever reads it (gamescope's vblank, an event loop's timeout).
        if (fd >= 0 && o->evcount > 0) {
          struct itimerspec now = o->its;
          now.it_value.tv_sec = 0;
          now.it_value.tv_nsec = 1;
          timerfd_settime(fd, 0, &now, NULL);
        } else if (fd >= 0 && (o->its.it_value.tv_sec || o->its.it_value.tv_nsec || o->its.it_interval.tv_sec ||
                               o->its.it_interval.tv_nsec)) {
          // a disarmed timer keeps its interval: the session's ntsync preload names its objects by it
          timerfd_settime(fd, 0, &o->its, NULL);
        }
        break;
      case OBJ_SIGNALFD: {
        sigset_t m;
        sigemptyset(&m);
        memcpy(&m, &o->sigmask, sizeof(o->sigmask));
        fd = signalfd(-1, &m, 0);
        break;
      }
      case OBJ_EPOLL:
        fd = epoll_create1(0);
        break;
      case OBJ_INOTIFY:
        fd = inotify_init1(0);
        break;
      case OBJ_MEMFILE: {
        char *path = o->path, clean[PATH_LEN];
        snprintf(clean, sizeof(clean), "%s", path);
        char *del = strstr(clean, " (deleted)");
        if (del) {
          *del = 0;
          fd = removed_shm_file(clean, i);
          if (fd >= 0 && fill_memfile(fd, data, o) == 0) break;
          if (fd >= 0) {
            // the storage is full, say: a memfd needs none
            say("shared memory %d (%s): its file could not be written, a memfd takes its place", i, clean);
            syscall(SYS_close, fd);
          }
          fd = -1;
        }
        if (!o->deleted && clean[0] == '/') fd = (int)syscall(SYS_openat, AT_FDCWD, clean, O_RDWR | O_CREAT | O_TRUNC, 0600);
        if (fd < 0) fd = (int)syscall(SYS_memfd_create, memfile_name(data, o), MFD_ALLOW_SEALING);
        if (fd < 0) die("shared memory %d (%s) could not be recreated: %s", i, o->path, strerror(-fd));
        if (fill_memfile(fd, data, o) != 0) die("shared memory %d (%s) could not be written", i, o->path);
        break;
      }
      case OBJ_DEV: {
        char clean[PATH_LEN];
        snprintf(clean, sizeof(clean), "%s", o->path);
        // Binder comes back elsewhere. A GPU device is opened again: the Vulkan driver let go of its own
        // before the dump, so what is left is a compositor's or a buffer allocator's handle on the device.
        if (strstr(clean, "binder")) break;
        fd = (int)syscall(SYS_openat, AT_FDCWD, clean, O_RDWR, 0);
        if (fd < 0) fd = (int)syscall(SYS_openat, AT_FDCWD, clean, O_RDONLY, 0);
        break;
      }
      default:
        break;
    }
    if ((o->kind == OBJ_UNIX || o->kind == OBJ_SOCKET) && o->peer >= 0 && o->peer < i) continue;  // placed with its peer
    place(fd, i);
  }
  // Steam's client and its games exchange small messages over loopback TCP; with the option lost every
  // reply waits out a delayed acknowledgement
  for (int i = 0; i < set.nobjs; i++)
    if (objs[i].kind == OBJ_SOCKET && objs[i].nodelay)
      setsockopt(obj_fd(i), IPPROTO_TCP, TCP_NODELAY, &(int){1}, sizeof(int));
  syscall(SYS_close, data);
}

// A game's sound goes to the app's DirectAudio relay (tools/directaudio) through a shared ring the relay
// made, which the game holds and fills. A restored game keeps that ring, but no relay reads it: the ring
// fills, the game's mixer stops, and so does every clock the game takes from its sound (a video's). The
// relay keeps the game's hello past the ring's end (relay-resume.patch); the game's connection, made to the
// new session's relay again, gets it back under the resume magic with the ring attached.
#define DA_RING_MAGIC 0x44415247u
#define DA_HELLO_MAGIC 0x44414831u
#define DA_RESUME_MAGIC 0x44415231u
#define DA_RING_HEADER 76u  // struct da_ring before its samples
#define DA_HELLO_SIZE 376u  // struct da_hello

static void resume_directaudio(void) {
  for (int s = 0; s < set.nobjs; s++) {
    const struct snap_obj *so = &objs[s];
    if (so->kind != OBJ_UNIX || so->external != 1 || so->holder < 0 || !reconnectable(so) ||
        !strstr(so->peer_name, "/directaudio/"))
      continue;
    for (int r = 0; r < set.nobjs; r++) {
      if (objs[r].kind != OBJ_MEMFILE || objs[r].holder != so->holder) continue;
      uint32_t head[5], hello[DA_HELLO_SIZE / 4];
      if (pread(obj_fd(r), head, sizeof(head), 0) != (ssize_t)sizeof(head) || head[0] != DA_RING_MAGIC || head[1] != 1 || !head[2])
        continue;
      off_t at = (off_t)DA_RING_HEADER + (off_t)head[2] * 2 * sizeof(float);
      if (pread(obj_fd(r), hello, sizeof(hello), at) != (ssize_t)sizeof(hello) || hello[0] != DA_HELLO_MAGIC) continue;
      hello[0] = DA_RESUME_MAGIC;
      struct iovec iov = {hello, sizeof(hello)};
      char cbuf[CMSG_SPACE(sizeof(int))];
      memset(cbuf, 0, sizeof(cbuf));
      struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
      struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
      cm->cmsg_level = SOL_SOCKET;
      cm->cmsg_type = SCM_RIGHTS;
      cm->cmsg_len = CMSG_LEN(sizeof(int));
      int ring = obj_fd(r);
      memcpy(CMSG_DATA(cm), &ring, sizeof(int));
      // Nothing has run yet: a thaw that stops here leaves the slot as it was, to be thawed again. Going on, the
      // game's sound ring would fill with no reader and stop the game's mixer.
      if (sendmsg(obj_fd(s), &msg, MSG_NOSIGNAL) != (ssize_t)sizeof(hello))
        die("process %d's sound: the relay could not be given its ring: %s", procs[so->holder].vpid, strerror(errno));
      say("process %d's sound: the relay has its ring again", procs[so->holder].vpid);
      break;
    }
  }
}

/* ------------------------------------------------- one process's restore */

// Opens a file a process had open or mapped. The app's own native libraries move to a new directory with
// every install of it: one that is gone is looked for beside the current libddexec.so, which every guest
// process maps.
static long open_saved(const char *path, int flags) {
  long fd = syscall(SYS_openat, AT_FDCWD, path, flags, 0);
  if (fd == -ENOENT) {
    char stage[PATH_LEN];
    if (canonical_stage_path(path, stage, sizeof(stage)) && strcmp(stage, path) != 0)
      fd = syscall(SYS_openat, AT_FDCWD, stage, flags, 0);
  }
  if (fd != -ENOENT || strncmp(path, "/data/app/", 10) != 0 || !strstr(path, "/lib/")) return fd;
  const char *exec = getenv("DDNATV_EXEC");
  const char *dir_end = exec ? strrchr(exec, '/') : NULL;
  const char *base = strrchr(path, '/');
  if (!dir_end || !base) return fd;
  char moved[PATH_LEN];
  snprintf(moved, sizeof(moved), "%.*s%s", (int)(dir_end - exec), exec, base);
  return syscall(SYS_openat, AT_FDCWD, moved, flags, 0);
}

static int is_binder_fd(int fd) {
  char path[64], target[128];
  snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
  long n = syscall(SYS_readlinkat, AT_FDCWD, path, target, sizeof(target) - 1);
  if (n <= 0) return 0;
  target[n] = 0;
  return strstr(target, "binder") != NULL;
}

// An app worker keeps its binder descriptors open across its exec; they tie the process to the app, which
// kills a worker whose binder closes. A restored process takes the new worker's ones where it held its old
// worker's, and keeps the rest too.
static int worker_binders[8], worker_binder_at[8], nworker_binders, kept_binders[8], nkept_binders;

static void find_worker_binders(void) {
  nworker_binders = 0;
  // The worker places them above every descriptor it was given, which can be anywhere.
  int found[8], n = 0;
  DIR *d = opendir("/proc/self/fd");
  struct dirent *e;
  while (d && (e = readdir(d)) && n < 8) {
    int fd = atoi(e->d_name);
    if (e->d_name[0] >= '0' && e->d_name[0] <= '9' && fd != dirfd(d) && is_binder_fd(fd)) found[n++] = fd;
  }
  if (d) closedir(d);
  for (int i = 0; i < n; i++) {
    worker_binder_at[nworker_binders] = found[i];
    worker_binders[nworker_binders++] = (int)syscall(SYS_fcntl, found[i], F_DUPFD_CLOEXEC, RESTORER_FD_BASE);
  }
}

static int in_fd_table(int fd) {
  for (int i = 0; i < nfds; i++)
    if (fds[i].fd == fd) return 1;
  return 0;
}

static void keep_other_binders(int used) {
  nkept_binders = 0;
  for (int b = used; b < nworker_binders; b++) {
    int at = worker_binder_at[b];
    for (int fd = 900; in_fd_table(at); fd++) at = fd;
    if (syscall(SYS_dup3, worker_binders[b], at, 0) >= 0) kept_binders[nkept_binders++] = at;
  }
}

static long reopen_pidfd(int32_t vpid);

static void restore_fds(void) {
  static int temp[MAX_FDS];
  int next_binder = 0;
  for (int i = 0; i < nfds; i++) {
    struct snap_fd *s = &fds[i];
    long fd = -1;
    if (s->kind == FD_OBJ && s->obj >= 0 && objs[s->obj].kind == OBJ_DEV && strstr(objs[s->obj].path, "binder") &&
        next_binder < nworker_binders) {
      fd = syscall(SYS_fcntl, worker_binders[next_binder++], F_DUPFD_CLOEXEC, RESTORER_FD_BASE);
    } else if (s->kind == FD_OBJ && s->obj >= 0 && objs[s->obj].kind == OBJ_PIDFD) {
      fd = reopen_pidfd(objs[s->obj].pidfd_vpid);
      if (fd >= 0 && (s->status_flags & O_NONBLOCK)) syscall(SYS_fcntl, fd, F_SETFL, O_NONBLOCK);
    } else if (s->kind == FD_OBJ && s->obj >= 0) {
      int src = obj_fd(s->obj);
      if (objs[s->obj].kind == OBJ_PIPE && (s->status_flags & O_ACCMODE) == O_WRONLY) src = OBJ_FD_BASE + MAX_OBJS + s->obj;
      int both_ends = objs[s->obj].kind == OBJ_PIPE && (s->status_flags & O_ACCMODE) == O_RDWR;
      if (both_ends || (objs[s->obj].kind == OBJ_MEMFILE && (s->status_flags & O_ACCMODE) != O_RDWR)) {
        // a read-only view of shared memory (Chromium hands these to its children and checks the mode), or
        // a pipe held open both ways so that reading it never ends (bash sleeps on one)
        char self_fd[48];
        snprintf(self_fd, sizeof(self_fd), "/proc/self/fd/%d", src);
        long opened = syscall(SYS_openat, AT_FDCWD, self_fd, (s->status_flags & O_ACCMODE) | O_CLOEXEC, 0);
        if (opened >= 0) {
          fd = syscall(SYS_fcntl, opened, F_DUPFD_CLOEXEC, RESTORER_FD_BASE);
          syscall(SYS_close, opened);
        }
      } else {
        fd = -1;
      }
      if (fd < 0) fd = syscall(SYS_fcntl, src, F_DUPFD_CLOEXEC, RESTORER_FD_BASE);
      if (fd >= 0 && (s->status_flags & O_NONBLOCK)) syscall(SYS_fcntl, fd, F_SETFL, O_NONBLOCK);
    } else if (s->kind == FD_FILE) {
      int flags = (s->status_flags & ~(O_CREAT | O_TRUNC | O_EXCL | O_NOCTTY)) | O_CLOEXEC;
      fd = open_saved(s->path, flags);
      if (fd >= 0 && s->pos > 0) syscall(SYS_lseek, fd, s->pos, SEEK_SET);
    }
    if (fd < 0) fd = syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDWR | O_CLOEXEC, 0);
    temp[i] = (int)syscall(SYS_fcntl, fd, F_DUPFD_CLOEXEC, RESTORER_FD_BASE);
    syscall(SYS_close, fd);
  }
  for (int i = 0; i < nfds; i++) {
    if (syscall(SYS_dup3, temp[i], fds[i].fd, fds[i].cloexec ? O_CLOEXEC : 0) < 0) die("dup fd %d", fds[i].fd);
    syscall(SYS_close, temp[i]);
  }
  keep_other_binders(next_binder);
}

static void close_others(void) {
  for (int fd = 0; fd < RESTORER_FD_BASE + MAX_FDS + 128; fd++) {
    if (fd == TRACE_FD || fd == PIDMAP_FD || fd == BARRIER_FD) continue;
    int mine = 0;
    for (int i = 0; i < nkept_binders && !mine; i++)
      if (kept_binders[i] == fd) mine = 1;
    for (int i = 0; i < nfds && !mine; i++)
      if (fds[i].fd == fd) mine = 1;
    if (!mine) syscall(SYS_close, fd);
  }
}

static int epoll_disarmed(const struct snap_epoll *ep) {
  return (ep->events & EPOLLONESHOT) && !(ep->events & ~(uint32_t)(EPOLLONESHOT | EPOLLET | EPOLLWAKEUP));
}

static void add_disarmed(int epfd, int epoll_obj, int owner) {
  struct epoll_event got[64];
  unsigned char delivered[MAX_EPOLL / 8] = {0};
  for (int i = 0; i < set.nepoll; i++) {
    struct snap_epoll *ep = &epolls[i];
    if (ep->owner != owner || ep->epoll_obj != epoll_obj || !epoll_disarmed(ep)) continue;
    struct epoll_event ev = {.events = ep->events | EPOLLIN | EPOLLOUT, .data.u64 = (uint64_t)i};
    syscall(SYS_epoll_ctl, epfd, EPOLL_CTL_ADD, ep->tfd, &ev);
  }
  long n;
  while ((n = syscall(SYS_epoll_pwait, epfd, got, 64, 0, 0, 8)) > 0)
    for (long k = 0; k < n; k++) delivered[got[k].data.u64 / 8] |= (unsigned char)(1 << got[k].data.u64 % 8);
  for (int i = 0; i < set.nepoll; i++) {
    struct snap_epoll *ep = &epolls[i];
    if (ep->owner != owner || ep->epoll_obj != epoll_obj || !epoll_disarmed(ep) || (delivered[i / 8] & (1 << i % 8))) continue;
    struct epoll_event ev = {.events = ep->events, .data.u64 = ep->data};
    syscall(SYS_epoll_ctl, epfd, EPOLL_CTL_MOD, ep->tfd, &ev);
  }
}

// A shared epoll set shows the same registrations in every holder; the first holder in the set adds them,
// with the descriptor numbers they were registered under there.
static void restore_epolls(int index) {
  for (int i = 0; i < set.nepoll; i++) {
    struct snap_epoll *ep = &epolls[i];
    if (ep->owner != index) continue;
    int first = index;
    for (int j = 0; j < set.nepoll; j++)
      if (epolls[j].epoll_obj == ep->epoll_obj && epolls[j].owner < first) first = epolls[j].owner;
    if (first != index) continue;
    int epfd = -1;
    for (int f = 0; f < nfds; f++)
      if (fds[f].obj == ep->epoll_obj) epfd = fds[f].fd;
    if (epfd < 0) continue;
    int seen = 0;
    for (int j = 0; j < i && !seen; j++) seen = epolls[j].owner == index && epolls[j].epoll_obj == ep->epoll_obj;
    if (!seen) add_disarmed(epfd, ep->epoll_obj, index);
    if (epoll_disarmed(ep)) continue;
    struct epoll_event ev;
    ev.events = ep->events;
    ev.data.u64 = ep->data;
    syscall(SYS_epoll_ctl, epfd, EPOLL_CTL_ADD, ep->tfd, &ev);
  }
}

static void move_special(uint64_t from, uint64_t from_end, uint64_t to, uint64_t to_end) {
  if (!from || !to || from == to) return;
  if (from_end - from != to_end - to) die("vdso size changed: not the kernel that made the snapshot");
  if ((long)syscall(SYS_mremap, from, from_end - from, to_end - to, MREMAP_MAYMOVE | MREMAP_FIXED, to) < 0) die("move vdso");
}

// A sealed vdso stays where the kernel put this restorer's, but the saved process holds pointers into its old
// one (libc's resolved clock_gettime, a signal handler's return). A copy goes where that was, each function's
// entry branching to the same function of the live vdso: the copied code would read the clock data at a fixed
// distance from itself, where there is none. Shorter code (the signal return) runs as copied.
static void stand_in_vdso(uint64_t live, uint64_t live_end, const struct snap_vma *v) {
  uint64_t len = live_end - live;
  if (len != v->end - v->start) die("vdso size changed: not the kernel that made the snapshot");
  long got = syscall(SYS_mmap, v->start, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
  if (got != (long)v->start) die("a copy of the vdso at %llx: %ld", (unsigned long long)v->start, got);
  const unsigned char *img = (const unsigned char *)(uintptr_t)live;
  unsigned char *copy = (unsigned char *)(uintptr_t)v->start;
  memcpy(copy, img, len);
  const Elf64_Ehdr *eh = (const Elf64_Ehdr *)img;
  if (memcmp(eh->e_ident, ELFMAG, SELFMAG) || eh->e_phoff + (uint64_t)eh->e_phnum * sizeof(Elf64_Phdr) > len)
    die("the vdso is not an ELF image");
  const Elf64_Phdr *ph = (const Elf64_Phdr *)(img + eh->e_phoff);
  uint64_t bias = 0, dyn_at = 0, ndyn = 0;
  for (int i = 0; i < eh->e_phnum; i++) {
    if (ph[i].p_type == PT_LOAD && ph[i].p_offset == 0) bias = ph[i].p_offset - ph[i].p_vaddr;
    if (ph[i].p_type == PT_DYNAMIC && ph[i].p_offset + ph[i].p_filesz <= len) {
      dyn_at = ph[i].p_offset;
      ndyn = ph[i].p_filesz / sizeof(Elf64_Dyn);
    }
  }
  const Elf64_Dyn *dyn = (const Elf64_Dyn *)(img + dyn_at);
  uint64_t hash = 0, symtab = 0;
  for (uint64_t i = 0; i < ndyn && dyn[i].d_tag != DT_NULL; i++) {
    if (dyn[i].d_tag == DT_HASH) hash = dyn[i].d_un.d_ptr + bias;
    if (dyn[i].d_tag == DT_SYMTAB) symtab = dyn[i].d_un.d_ptr + bias;
  }
  if (!hash || !symtab || hash + 8 > len) die("the vdso has no symbol table");
  uint32_t nsyms;
  memcpy(&nsyms, img + hash + 4, sizeof(nsyms));
  if (symtab + (uint64_t)nsyms * sizeof(Elf64_Sym) > len) die("the vdso's symbol table is not in it");
  const Elf64_Sym *sym = (const Elf64_Sym *)(img + symtab);
  static const uint32_t jump[2] = {0x58000050 /* ldr x16, #8 */, 0xd61f0200 /* br x16 */};
  int entries = 0;
  for (uint32_t i = 0; i < nsyms; i++) {
    if (sym[i].st_shndx == SHN_UNDEF || ELF64_ST_TYPE(sym[i].st_info) != STT_FUNC || sym[i].st_size < 16) continue;
    uint64_t off = sym[i].st_value + bias, to = live + off;
    if (off + 16 > len) continue;
    memcpy(copy + off, jump, sizeof(jump));
    memcpy(copy + off + 8, &to, sizeof(to));
    entries++;
  }
  __builtin___clear_cache((char *)copy, (char *)copy + len);
  long r = rsys(SYS_mprotect, (long)v->start, (long)len, v->prot, 0, 0, 0);
  if (r != 0) die("protect the copy of the vdso: %s", strerror((int)-r));
  syscall(SYS_prctl, 0x53564d41 /* PR_SET_VMA */, 0 /* PR_SET_VMA_ANON_NAME */, v->start, len, "ddsnap-vdso");
  say("vdso sealed at %llx: a copy at %llx enters it through %d functions", (unsigned long long)live,
      (unsigned long long)v->start, entries);
}

static struct pm_table *pm_table;

static uint64_t live_start(void) {
  char text[1024];
  if (read_text("/proc/self/stat", text, sizeof(text)) <= 0) return 0;
  char *s = strrchr(text, ')');
  for (int field = 2; s && field < 22; field++) s = strchr(s + 1, ' ');
  return s ? strtoull(s + 1, NULL, 10) : 0;
}

static void pm_register(int32_t virt, int32_t real) {
  if (!pm_table) {
    long p = syscall(SYS_mmap, 0, sizeof(struct pm_table), PROT_READ | PROT_WRITE, MAP_SHARED, PIDMAP_FD, 0);
    if ((unsigned long)p > -4096UL) die("map the pid table");
    pm_table = (struct pm_table *)p;
  }
  int32_t i = __atomic_fetch_add(&pm_table->count, 1, __ATOMIC_ACQ_REL);
  if (i < PM_ENTRIES) {
    pm_table->e[i].real = real;
    __atomic_store_n(&pm_table->e[i].virt, virt, __ATOMIC_RELEASE);
  }
}

static void keep_fresh_clear(struct pm_table *pm, int32_t vpid) {
  if (vpid >= PM_FRESH_BASE && vpid - PM_FRESH_BASE + 65536 > pm->fresh) pm->fresh = vpid - PM_FRESH_BASE + 65536;
}

static int32_t restored_pid(int32_t vpid) {
  for (int waited = 0; waited < 20000; waited += 5) {
    int32_t n = __atomic_load_n(&pm_table->count, __ATOMIC_ACQUIRE);
    for (int32_t i = 0; i < n && i < PM_ENTRIES; i++)
      if (__atomic_load_n(&pm_table->e[i].virt, __ATOMIC_ACQUIRE) == vpid) return pm_table->e[i].real;
    struct timespec ms = {0, 5000000};
    nanosleep(&ms, NULL);
  }
  say("no restored process %d", vpid);
  return -1;
}

// A pidfd watches the restored process that stands for the one it watched (wine's processes watch the one
// that started them, and end when it does). That process registers its pid early in its own restore.
static int saved_id(int32_t vpid);

static long reopen_pidfd(int32_t vpid) {
  int in_set = saved_id(vpid);
  if (vpid > 0 && !in_set && set.root >= 0 && set.root < set.nprocs) {
    // Left out of the snapshot while it ran (a program that exited but lingers to keep its worker's cgroup):
    // it would have lasted as long as the session. Its number now belongs to whatever process got it, whose
    // end would tell the watcher (wine's processes) its parent is gone.
    say("pidfd of %d, which was left out: the session's root %d stands for it", vpid, procs[set.root].vpid);
    vpid = procs[set.root].vpid;
    in_set = 1;
  }
  if (!in_set || !pm_table) return syscall(SYS_pidfd_open, vpid, 0);
  int32_t real = restored_pid(vpid);
  return real > 0 ? syscall(SYS_pidfd_open, real, 0) : -1;
}

static int pc_in_code(uint64_t pc);

static int saved_id(int32_t vpid) {
  for (int i = 0; i < set.nprocs; i++)
    if (procs[i].vpid == vpid) return 1;
  for (int i = 0; i < nzombies; i++)
    if (zombies[i].vpid == vpid) return 1;
  return 0;
}

static int in_saved_vdso(uint64_t pc) {
  for (int i = 0; i < nvmas; i++)
    if (vmas[i].kind == VMA_VDSO && pc >= vmas[i].start && pc < vmas[i].end) return 1;
  return 0;
}

static void retarget_waits(void) {
  for (int t = 0; t < nthreads; t++) {
    struct user_pt_regs *r = &threads[t].regs;
    int32_t id = 0;
    // A thread stopped in the vdso was reading a clock, and the vdso is not back in its place yet.
    int at = pc_in_code(r->pc) && !in_saved_vdso(r->pc) ?waited_id(r, *(const uint32_t *)(uintptr_t)r->pc, &id) : -1;
    if (at < 0) continue;
    int32_t vpid = id > 0 ? id : -id;
    int32_t real = saved_id(vpid) ? restored_pid(vpid) : -1;
    if (real > 0) r->regs[at] = (uint64_t)(int64_t)(id > 0 ? real : -real);
  }
}

static void spawn_process(int index);
static void fetch_objects(int index);

// Becomes process `index`: maps its memory, places its descriptors, starts its threads at the barrier.
static void restore_process(int index) __attribute__((noreturn));
// The process keeps this restorer's kernel heap break, which is anywhere near its own heap: brk() calls made
// for its old break would map memory where nothing is, or unmap a neighbour. The break is raised above the
// saved heap while nothing else is there (overcommit makes the reservation free), the reservation unmapped
// again (the kernel keeps the break), and glibc told the new break. This restorer allocates with mmap only
// from here, so its own malloc never moves the break back.
static uint64_t kernel_break;

static void raise_break(const struct snap_proc *p) {
  mallopt(M_MMAP_THRESHOLD, 0);
  mallopt(M_TRIM_THRESHOLD, INT_MAX);
  mallopt(M_TOP_PAD, 0);
  const uint64_t page = 4096, room = 64ULL << 20;
  uint64_t now = (uint64_t)rsys(SYS_brk, 0, 0, 0, 0, 0, 0);
  uint64_t want = ((p->brk + page - 1) & ~(page - 1)) + room;
  kernel_break = now;
  if (want <= now) return;
  if ((uint64_t)rsys(SYS_brk, (long)want, 0, 0, 0, 0, 0) != want) {
    say("process %d: break not raised above its heap (%llx < %llx)", p->vpid, (unsigned long long)now,
        (unsigned long long)p->brk);
    return;
  }
  uint64_t from = (now + page - 1) & ~(page - 1);
  rsys(SYS_munmap, (long)from, (long)(want - from), 0, 0, 0, 0);
  kernel_break = want;
}

static void restore_in_place(int index) __attribute__((noreturn));

// The kernel puts this restorer's stack near the top of the address space, where an emulator that reserved
// most of it (FEX does) has mappings ASLR never misses: the restorer moves to a stack in a free place. The
// old one holds the environment the preloads keep pointers into, so it stays until only raw calls are left;
// the process's mappings over it go in then.
static int moved_index;

static int kernel_stack_clashes(void) {
  FILE *f = fopen("/proc/self/maps", "r");
  char line[1024];
  while (f && fgets(line, sizeof(line), f))
    if (strstr(line, "[stack]")) sscanf(line, "%" SCNx64 "-%" SCNx64, &kernel_stack, &kernel_stack_end);
  if (f) fclose(f);
  if (!kernel_stack) return 0;
  for (int i = 0; i < nvmas; i++)
    if (vmas[i].kind != VMA_SKIP && overlaps(kernel_stack, kernel_stack_end, vmas[i].start, vmas[i].end)) return 1;
  return 0;
}

static void continue_on_new_stack(void) __attribute__((noreturn));
static void continue_on_new_stack(void) {
  left_stack = 1;
  say("left the kernel's stack %llx-%llx", (unsigned long long)kernel_stack, (unsigned long long)kernel_stack_end);
  restore_in_place(moved_index);
}

// A mapping where the restorer's stack still is goes in elsewhere first, whole, and moves into place once
// the stack is gone.
#define MAX_DEFERRED 4096
static struct {
  int vma;
  uint64_t at;
} deferred[MAX_DEFERRED];
static int ndeferred;

// Maps v at `at` (its own address, or a reservation it replaces) with its saved contents.
static void map_vma(const struct snap_vma *v, long fd, int data, uint64_t at) {
  size_t len = v->end - v->start;
  long got;
  int prot = PROT_READ | PROT_WRITE;
  int place = at == v->start ? MAP_FIXED_NOREPLACE : MAP_FIXED;
  if (v->kind == VMA_SHARED_OBJ) {
    got = syscall(SYS_mmap, at, len, v->prot, MAP_SHARED | place, obj_fd(v->obj), v->offset);
  } else if (v->kind == VMA_PRIVATE_OBJ) {
    got = syscall(SYS_mmap, at, len, prot, MAP_PRIVATE | place, obj_fd(v->obj), v->offset);
  } else if (v->kind == VMA_FILE_PRIVATE || v->kind == VMA_FILE_SHARED) {
    int shared = v->kind == VMA_FILE_SHARED;
    // An executable one is mapped executable at once: made so after its saved pages are written, it is a
    // modified file mapping turning executable, which Android's policy refuses an app.
    got = syscall(SYS_mmap, at, len, shared ? (int)v->prot : prot | (int)(v->prot & PROT_EXEC),
                  (shared ? MAP_SHARED : MAP_PRIVATE) | place, fd, v->offset);
    syscall(SYS_close, fd);
  } else {
    got = syscall(SYS_mmap, at, len, prot, MAP_PRIVATE | MAP_ANONYMOUS | place, -1, 0);
  }
  if (got != (long)at)
    die("map %llx-%llx %s: %ld (kind %u, object %d, fd %d open %ld)", (unsigned long long)v->start,
        (unsigned long long)v->end, v->path, got, v->kind, v->obj, v->obj >= 0 ? obj_fd(v->obj) : -1,
        v->obj >= 0 ? syscall(SYS_fcntl, obj_fd(v->obj), F_GETFD) : -1L);
  if (v->kind != VMA_FILE_SHARED)
    for (uint64_t r = v->run_first; r < v->run_first + v->run_count; r++)
    {
      void *to = (void *)(uintptr_t)(runs[r].addr - v->start + at);
      static char what[400];
      snprintf(what, sizeof(what), " (mapping %llx-%llx kind %u prot %x offset %llx of %s)", (unsigned long long)v->start,
               (unsigned long long)v->end, v->kind, v->prot, (unsigned long long)v->offset, v->path);
      reading_into = what;
      read_pages(data, to, runs[r].len, (off_t)(runs[r].data_off & ~RUN_SWAPPED));
      if (runs[r].data_off & RUN_SWAPPED) syscall(SYS_madvise, to, runs[r].len, MADV_PAGEOUT);
    }
  long protected = v->kind == VMA_SHARED_OBJ || v->kind == VMA_FILE_SHARED ? 0 : rsys(SYS_mprotect, (long)at, (long)len, v->prot, 0, 0, 0);
  if (protected != 0)
    die("protect %llx-%llx to %x: %s (kind %u, %s)", (unsigned long long)v->start, (unsigned long long)v->end, v->prot,
        strerror((int)-protected), v->kind, v->path);
}

// Whether the restored process has [at, at + len) mapped with all of `prot`.
static int mapped_with(uint64_t at, uint64_t len, uint32_t prot) {
  for (int i = 0; i < nvmas; i++)
    if (vmas[i].kind != VMA_SKIP && at >= vmas[i].start && at + len <= vmas[i].end) return (vmas[i].prot & prot) == prot;
  return 0;
}

static int pc_in_code(uint64_t pc) { return mapped_with(pc, 4, PROT_READ | PROT_EXEC); }

// The clock of the restored process's timerfd at `fd`, as marked_deadline() counts clocks.
static int timerfd_kind(int fd) {
  for (int f = 0; f < nfds; f++) {
    if (fds[f].fd != fd || fds[f].kind != FD_OBJ || objs[fds[f].obj].kind != OBJ_TIMERFD) continue;
    int clock = objs[fds[f].obj].clockid;
    return clock == CLOCK_MONOTONIC ? 0 : clock == CLOCK_BOOTTIME || clock == CLOCK_BOOTTIME_ALARM ? 1 : -1;
  }
  return -1;
}
static int writable(uint64_t at, uint64_t len) { return mapped_with(at, len, PROT_READ | PROT_WRITE); }

static int32_t new_tids[MAX_THREADS];

static void hand_over_locks(void) {
  for (int i = 0; i < nlocks; i++)
    if (writable(locks[i].owner, sizeof(int32_t))) *(int32_t *)(uintptr_t)locks[i].owner = new_tids[locks[i].thread];
}

static void leave_kernel_stack(int index) __attribute__((noreturn));
static void leave_kernel_stack(int index) {
  const size_t size = 1 << 20;
  void *stack = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_STACK, -1, 0);
  if (stack == MAP_FAILED) die("map a stack");
  moved_index = index;
  uintptr_t top = ((uintptr_t)stack + size) & ~(uintptr_t)15;
  __asm__ volatile("mov x29, xzr\n mov sp, %0\n blr %1" ::"r"(top), "r"(continue_on_new_stack) : "memory");
  __builtin_unreachable();
}

static void restore_process(int index) {
  struct rlimit nofile;
  if (getrlimit(RLIMIT_NOFILE, &nofile) == 0 && nofile.rlim_cur < nofile.rlim_max) {
    nofile.rlim_cur = nofile.rlim_max;
    setrlimit(RLIMIT_NOFILE, &nofile);
  }
  fetch_objects(index);
  load_proc(index);
  if (kernel_stack_clashes()) leave_kernel_stack(index);
  restore_in_place(index);
}

struct stack_room {
  uint64_t start, end;
};

static int guest_mapping(uint64_t start, uint64_t end, struct stack_room room) {
  // The kernel can keep the restorer's [stack] label. The next save must include
  // the guest's extra stack pages even if they are a separate, unnamed mapping.
  if (overlaps(start, end, room.start, room.end)) return 1;
  for (int v = 0; v < nvmas; v++)
    if (overlaps(start, end, vmas[v].start, vmas[v].end)) return 1;
  return 0;
}

// Every mapping of this process that is not one of the saved process's is the restorer's own: listed for
// the next save (see load_own_ranges). No libc here beyond syscall(): the process's own is in place.
static void mark_own_memory(struct stack_room room) {
  size_t size = 16 + (size_t)OWN_MAX * 16;
  long at = syscall(SYS_mmap, 0, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if ((unsigned long)at > -4096UL) return;
  uint64_t *table = (uint64_t *)at, n = 0;
  long fd = syscall(SYS_openat, AT_FDCWD, "/proc/self/maps", O_RDONLY | O_CLOEXEC, 0);
  static char text[65536];
  size_t have = 0;
  while (fd >= 0) {
    long got = syscall(SYS_read, fd, text + have, sizeof(text) - have);
    if (got <= 0) break;
    have += (size_t)got;
    size_t line = 0;
    for (size_t i = 0; i < have; i++) {
      if (text[i] != 10) continue;
      uint64_t range[2] = {0, 0};
      int which = 0, file = 0;
      for (size_t c = line; c < i; c++) {
        char ch = text[c];
        if (which >= 2) file |= ch == '/';
        else if (ch >= '0' && ch <= '9') range[which] = range[which] * 16 + (uint64_t)(ch - '0');
        else if (ch >= 'a' && ch <= 'f') range[which] = range[which] * 16 + (uint64_t)(ch - 'a' + 10);
        else which++;
      }
      if (!guest_mapping(range[0], range[1], room) && n < OWN_MAX) {
        table[1 + 2 * n] = range[0];
        table[2 + 2 * n] = range[1];
        n++;
        // by name, so that what a program maps later where this was freed is not taken for it
        if (!file) syscall(SYS_prctl, 0x53564d41 /* PR_SET_VMA */, 0 /* PR_SET_VMA_ANON_NAME */, range[0], range[1] - range[0], OWN_NAME);
      }
      line = i + 1;
    }
    for (size_t i = line; i < have; i++) text[i - line] = text[i];
    have -= line;
    if (have == sizeof(text)) have = 0;
  }
  if (fd >= 0) syscall(SYS_close, fd);
  table[0] = n;
  syscall(SYS_prctl, 0x53564d41 /* PR_SET_VMA */, 0 /* PR_SET_VMA_ANON_NAME */, at, size, OWN_NAME "-table");
}

static void place_deferred(void) {
  if (!left_stack) return;
  rsys(SYS_munmap, (long)kernel_stack, (long)(kernel_stack_end - kernel_stack), 0, 0, 0, 0);
  for (int d = 0; d < ndeferred; d++) {
    struct snap_vma *v = &vmas[deferred[d].vma];
    long len = (long)(v->end - v->start);
    long got = rsys(SYS_mremap, (long)deferred[d].at, len, len, MREMAP_MAYMOVE | MREMAP_FIXED, (long)v->start, 0);
    if (got != (long)v->start) die("move %llx-%llx into place: %ld", (unsigned long long)v->start, (unsigned long long)v->end, got);
  }
}

static void wake_program(const struct snap_proc *p, struct stack_room extra) {
  place_deferred();
  // Before the session's library looks at the filters this process has.
  if (p->shift_addr) ((int (*)(int64_t, int64_t))p->shift_addr)(clock_shift[0], clock_shift[1]);
  for (int a = 0; a < 4 && p->arm_addr[a]; a++) {
    int (*arm)(int) = (int (*)(int))p->arm_addr[a];
    if (arm(PIDMAP_FD) != 0) say("pid translation not armed in %d", p->vpid);
  }
  if (p->rewatch_addr) ((void (*)(void))p->rewatch_addr)();
  mark_own_memory(extra);
  // glibc's own idea of the break, made the kernel's (raised above the saved heap at the start, see
  // raise_break()): its heap then grows from there as from a foreign sbrk, and shrinks only what it grew.
  if (kernel_break)
    for (int a = 0; a < 4 && p->curbrk_addr[a]; a++) *(uint64_t *)(uintptr_t)p->curbrk_addr[a] = kernel_break;
}

static void restore_zombie(const struct snap_zombie *z) {
  long pid = syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);
  if (pid < 0) die("ended process %d (%s) is not restored: %ld", z->vpid, z->comm, pid);
  if (pid == 0) {
    if (z->vsid == z->vpid) syscall(SYS_setsid);
    else if (z->vpgid == z->vpid) syscall(SYS_setpgid, 0, 0);
    syscall(SYS_prctl, PR_SET_NAME, z->comm);
    if (WIFSIGNALED(z->status)) {
      int ended_by = WTERMSIG(z->status);
      sigset_t only;
      sigemptyset(&only);
      sigaddset(&only, ended_by);
      setrlimit(RLIMIT_CORE, &(struct rlimit){0, 0});
      signal(ended_by, SIG_DFL);
      sigprocmask(SIG_UNBLOCK, &only, NULL);
      syscall(SYS_kill, syscall(SYS_getpid), ended_by);
    }
    for (;;) syscall(SYS_exit_group, WEXITSTATUS(z->status));
  }
  siginfo_t ended;
  while (syscall(SYS_waitid, P_PID, pid, &ended, WEXITED | WNOWAIT, 0) == -EINTR) {}
  pm_register(z->vpid, (int32_t)pid);
}

static int saved_group_leader(int32_t vpgid) {
  for (int i = 0; i < set.nprocs; i++)
    if (procs[i].vpid == vpgid) return procs[i].vpgid == vpgid;
  for (int i = 0; i < nzombies; i++)
    if (zombies[i].vpid == vpgid) return zombies[i].vpgid == vpgid;
  return 0;
}

static void join_saved_group(int32_t vpid, int32_t vpgid, const char *comm) {
  if (vpid == vpgid || !saved_group_leader(vpgid)) return;
  int32_t pid = restored_pid(vpid), leader = restored_pid(vpgid);
  if (leader < 0 || syscall(SYS_getpgid, pid) == leader) return;
  for (int waited = 0; waited < 20000 && syscall(SYS_getpgid, leader) != leader; waited += 5)
    nanosleep(&(struct timespec){0, 5000000}, NULL);
  long moved = syscall(SYS_setpgid, pid, leader);
  if (moved < 0) say("process %d (%s) is not in group %d: %ld", vpid, comm, vpgid, moved);
}

static int started_below(int32_t vpid, int index) {
  int at = -1;
  for (int i = 0; i < set.nprocs && at < 0; i++)
    if (procs[i].vpid == vpid) at = procs[i].parent;
  for (int i = 0; i < nzombies && at < 0; i++)
    if (zombies[i].vpid == vpid) at = zombies[i].parent;
  for (int up = 0; at >= 0 && at < set.nprocs && up < set.nprocs; up++, at = procs[at].parent)
    if (at == index) return 1;
  return 0;
}

static int ended_in_earlier_session(const struct snap_zombie *z, const struct snap_proc *parent) {
  return parent->vsid == parent->vpid && z->vsid != z->vpid && z->vsid != parent->vpid && !started_below(z->vsid, (int)(parent - procs));
}

static void restore_zombies(int index, int earlier_session) {
  for (int z = 0; z < nzombies; z++)
    if (zombies[z].parent == index && ended_in_earlier_session(&zombies[z], &procs[index]) == earlier_session) restore_zombie(&zombies[z]);
  for (int z = 0; z < nzombies; z++)
    if (zombies[z].parent == index && ended_in_earlier_session(&zombies[z], &procs[index]) == earlier_session)
      join_saved_group(zombies[z].vpid, zombies[z].vpgid, zombies[z].comm);
}

static int32_t session_at_fork(int index) {
  if (procs[index].vsid != procs[index].vpid) return procs[index].vsid;
  for (int c = 0; c < set.nprocs; c++) {
    int32_t needed = procs[c].parent == index ? session_at_fork(c) : 0;
    if (needed && needed != procs[index].vpid) return needed;
  }
  for (int z = 0; z < nzombies; z++)
    if (zombies[z].parent == index && ended_in_earlier_session(&zombies[z], &procs[index])) return zombies[z].vsid;
  return 0;
}

static void spawn_children(int index, int in_new_session) {
  const struct snap_proc *p = &procs[index];
  for (int c = 0; c < set.nprocs; c++) {
    if (procs[c].parent != index) continue;
    int32_t needed = session_at_fork(c);
    if ((p->vsid == p->vpid && (!needed || needed == p->vpid)) == in_new_session) spawn_process(c);
  }
}

static void restore_session_and_children(int index) {
  spawn_children(index, 0);
  restore_zombies(index, 1);
  if (procs[index].vsid == procs[index].vpid) syscall(SYS_setsid);
  spawn_children(index, 1);
}

static long make_again(const char *path, char *unfinished, size_t room) {
  char folder[PATH_LEN];
  snprintf(folder, sizeof(folder), "%s", path);
  for (char *end = strchr(folder + 1, '/'); end; end = strchr(end + 1, '/')) {
    *end = 0;
    syscall(SYS_mkdirat, AT_FDCWD, folder, 0700);
    *end = '/';
  }
  int folder_len = (int)(strrchr(path, '/') - path);
  long fd = -EEXIST;
  for (int i = 0; fd == -EEXIST && i < 1000; i++) {
    snprintf(unfinished, room, "%.*s/.ddsnap.%d.%d", folder_len, path, (int)getpid(), i);
    fd = syscall(SYS_openat, AT_FDCWD, unfinished, O_RDWR | O_CREAT | O_EXCL, 0600);
  }
  if (fd >= 0) unfinished_file = unfinished;
  return fd;
}

static void fill_file(int fd, const char *buf, size_t len, uint64_t off, const char *path) {
  while (len > 0) {
    long n = syscall(SYS_pwrite64, fd, buf, len, (long)off);
    if (n == -EINTR) continue;
    if (n <= 0) die("write %s: %ld", path, n);
    buf += n;
    off += (uint64_t)n;
    len -= (size_t)n;
  }
}

static void fill_saved(int fd, int data, const char *path, const char *unfinished) {
  uint64_t size = 0;
  for (int i = 0; i < nvmas; i++) {
    const struct snap_vma *v = &vmas[i];
    if (v->kind == VMA_FILE_SHARED && !strcmp(v->path, path) && v->offset + v->end - v->start > size)
      size = v->offset + v->end - v->start;
  }
  long sized = syscall(SYS_ftruncate, fd, (long)size);
  if (sized != 0) die("size %s: %ld", path, sized);
  char *buf = malloc(1 << 20);
  if (!buf) die("out of memory");
  for (int i = 0; i < nvmas; i++) {
    const struct snap_vma *v = &vmas[i];
    if (v->kind != VMA_FILE_SHARED || strcmp(v->path, path)) continue;
    for (uint64_t r = v->run_first; r < v->run_first + v->run_count; r++)
      for (uint64_t done = 0; done < runs[r].len;) {
        size_t step = runs[r].len - done > (1u << 20) ? (1u << 20) : runs[r].len - done;
        read_all(data, buf, step, (off_t)((runs[r].data_off & ~RUN_SWAPPED) + done));
        fill_file(fd, buf, step, v->offset + runs[r].addr - v->start + done, unfinished);
        done += step;
      }
  }
  free(buf);
}

static long rename_alone(const char *unfinished, const char *path) {
  char folder[PATH_LEN];
  int folder_len = (int)(strrchr(path, '/') - path);
  snprintf(folder, sizeof(folder), "%.*s", folder_len ? folder_len : 1, path);
  long dir = syscall(SYS_openat, AT_FDCWD, folder, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
  if (dir < 0) return dir;
  long placed;
  while ((placed = syscall(SYS_flock, dir, LOCK_EX)) == -EINTR) continue;
  struct stat there;
  if (placed == 0) placed = syscall(SYS_newfstatat, AT_FDCWD, path, &there, AT_SYMLINK_NOFOLLOW);
  if (placed == 0) placed = -EEXIST;
  if (placed == -ENOENT) placed = syscall(SYS_renameat, AT_FDCWD, unfinished, AT_FDCWD, path);
  syscall(SYS_close, dir);
  return placed;
}

static long put_in_place(int fd, const char *unfinished, const char *path) {
  long placed = syscall(SYS_renameat2, AT_FDCWD, unfinished, AT_FDCWD, path, RENAME_NOREPLACE);
  if (placed == -ENOSYS || placed == -EINVAL) placed = rename_alone(unfinished, path);
  unfinished_file = NULL;
  if (placed == 0) return fd;
  syscall(SYS_unlinkat, AT_FDCWD, unfinished, 0);
  syscall(SYS_close, fd);
  return placed == -EEXIST ? syscall(SYS_openat, AT_FDCWD, path, O_RDWR, 0) : placed;
}

static void restore_in_place(int index) {
  struct snap_proc *p = &procs[index];
  // while this process still has its own environment and libc: the shift is handed over after they are gone
  read_clock_shift(clock_shift);
  int keep_trace = getenv("DDSNAP_KEEP_TRACE") != NULL;
  uint64_t vdso = 0, vdso_end = 0, vvar = 0, vvar_end = 0;
  if (collides(&vdso, &vdso_end, &vvar, &vvar_end)) {
    int tries = getenv("DDSNAP_TRIES") ? atoi(getenv("DDSNAP_TRIES")) : 0;
    if (tries >= 64) die("no free layout for %d", p->vpid);
    char n[16], ix[16];
    snprintf(n, sizeof(n), "%d", tries + 1);
    snprintf(ix, sizeof(ix), "%d", index);
    setenv("DDSNAP_TRIES", n, 1);
    char *args[] = {self_path, "restore-proc", (char *)snapdir, ix, NULL};
    execv(self_path, args);
    die("re-exec: %s", strerror(errno));
  }
  raise_break(p);
  unsetenv("DDSNAP_TRIES");
  {
    // the objects this process uses that did not arrive
    char have[256];
    int n = 0;
    for (int i = 0; i < nfds && n < 200; i++) {
      int o = fds[i].kind == FD_OBJ ? fds[i].obj : -1;
      if (o >= 0 && objs[o].kind != OBJ_DEV && syscall(SYS_fcntl, obj_fd(o), F_GETFD) < 0)
        n += snprintf(have + n, sizeof(have) - (size_t)n, " %d", o);
    }
    have[n] = 0;
    say("process %d (%s) starts; objects missing:%s", p->vpid, p->comm, n ? have : " none");
  }
  find_worker_binders();
  bar = mmap(NULL, sizeof(struct barrier), PROT_READ | PROT_WRITE, MAP_SHARED, BARRIER_FD, 0);
  if (bar == MAP_FAILED) die("map the barrier");
  restore_failed_word = &bar->failed;
  restore_ready_word = &bar->ready;
  // Children are forked here, so the kernel sees the same parents.
  restore_session_and_children(index);
  int32_t real_pid = (int32_t)syscall(SYS_getpid);
  pm_register(p->vpid, real_pid);
  uint64_t saved_start = (uint64_t)p->start_hi << 32 | p->start_lo;
  if (saved_start) pm_table->starts[index] = (struct pm_start){p->vpid, real_pid, saved_start, live_start()};
  if (p->vsid != p->vpid && p->vpgid == p->vpid) syscall(SYS_setpgid, 0, 0);
  restore_zombies(index, 0);
  if (p->vsid != p->vpid) join_saved_group(p->vpid, p->vpgid, p->comm);

  struct frame *frames = aligned_alloc(16, sizeof(struct frame) * (size_t)nthreads);
  char *stacks = aligned_alloc(16, (size_t)(nthreads + 1) * 16384);
  if (!frames || !stacks) die("out of memory");
  char name[64];
  snprintf(name, sizeof(name), "p%d.pages", p->vpid);
  int data = open_in(snapdir, name);
  data = (int)syscall(SYS_fcntl, data, F_DUPFD_CLOEXEC, RESTORER_FD_BASE + MAX_FDS + 32);
  if (!getenv("DDSNAP_NO_DIRECT")) {
    char direct[PATH_LEN + 64];
    snprintf(direct, sizeof(direct), "%s/%s", snapdir, name);
    long d = syscall(SYS_openat, AT_FDCWD, direct, O_RDONLY | O_CLOEXEC | O_DIRECT, 0);
    if (d >= 0) {
      pages_in_direct = (int)syscall(SYS_fcntl, d, F_DUPFD_CLOEXEC, RESTORER_FD_BASE + MAX_FDS + 64);
      syscall(SYS_close, d);
    }
  }

  uint64_t t_vdso = 0, t_vdso_end = 0, t_vvar = 0, t_vvar_end = 0;
  for (int i = 0; i < nvmas; i++) {
    struct snap_vma *v = &vmas[i];
    if (v->kind == VMA_VDSO) {
      t_vdso = v->start;
      t_vdso_end = v->end;
      if (specials_sealed() && vdso && vdso != t_vdso) stand_in_vdso(vdso, vdso_end, v);
      continue;
    }
    if (v->kind == VMA_VVAR) {
      t_vvar = v->start;
      t_vvar_end = v->end;
      continue;
    }
    if (v->kind == VMA_SKIP) continue;
    long fd = -1;
    if (v->kind == VMA_FILE_PRIVATE || v->kind == VMA_FILE_SHARED) {
      int shared = v->kind == VMA_FILE_SHARED;
      fd = open_saved(v->path, shared && (v->prot & PROT_WRITE) ? O_RDWR : O_RDONLY);
      if (fd == -ENOENT && shared) {
        // A file shared with the app that a new session cleared (a virtual input device's ring): the
        // mapping comes back over a new one of its size, which the app finds again.
        char unfinished[PATH_LEN + 32];
        fd = make_again(v->path, unfinished, sizeof(unfinished));
        if (fd >= 0) {
          // what it held when saved; another process that maps it finds it in place
          fill_saved((int)fd, data, v->path, unfinished);
          fd = put_in_place((int)fd, unfinished, v->path);
          if (fd >= 0) say("%s was gone; made again as it was", v->path);
        }
      }
      if (fd < 0) die("open %s: %ld", v->path, fd);
    }
    uint64_t at = v->start;
    if (left_stack && overlaps(v->start, v->end, kernel_stack, kernel_stack_end)) {
      if (ndeferred == MAX_DEFERRED) die("too many mappings where the restorer's stack is");
      long spot = syscall(SYS_mmap, 0, v->end - v->start, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
      if (spot < 0 && spot > -4096) die("no room for %llx-%llx", (unsigned long long)v->start, (unsigned long long)v->end);
      at = (uint64_t)spot;
      deferred[ndeferred].vma = i;
      deferred[ndeferred++].at = at;
    }
    map_vma(v, fd, data, at);
  }
  syscall(SYS_close, data);
  // A thread stopped in the old vdso goes on in the live one, which has the same code. Stopped inside a
  // clock read, it may hold the old clock data's address in a register: the old range stays unmapped, so
  // that address moves to the live data too.
  if (specials_sealed() && vdso && t_vdso && vdso != t_vdso)
    for (int i = 0; i < nthreads; i++) {
      struct user_pt_regs *r = &threads[i].regs;
      if (r->pc >= t_vdso && r->pc < t_vdso_end) {
        r->pc += vdso - t_vdso;
        for (int x = 0; x < 30 && vvar && t_vvar && vvar_end - vvar == t_vvar_end - t_vvar; x++)
          if (r->regs[x] >= t_vvar && r->regs[x] < t_vvar_end) r->regs[x] += vvar - t_vvar;
      }
      if (r->regs[30] >= t_vdso && r->regs[30] < t_vdso_end) r->regs[30] += vdso - t_vdso;
    }
  if (pages_in_direct >= 0) syscall(SYS_close, pages_in_direct);
  pages_in_direct = -1;
  // The kernel's idea of the layout (the heap's break, where /proc/<pid>/cmdline and environ are read) is
  // still this restorer's: it is set to the saved process's, which an unprivileged process may do with
  // PR_SET_MM_MAP. Programs find their peers by command line.
  if (p->layout_read) {
    struct {
      uint64_t start_code, end_code, start_data, end_data, start_brk, brk, start_stack, arg_start, arg_end, env_start,
          env_end, auxv;
      uint32_t auxv_size, exe_fd;
    } map = {p->layout[0], p->layout[1], p->layout[2], p->layout[3], p->layout[4], kernel_break, p->layout[5],
             p->layout[6], p->layout[7], p->layout[8], p->layout[9], (uint64_t)(uintptr_t)p->auxv, p->auxv_len, (uint32_t)-1};
    long r = rsys(SYS_prctl, PR_SET_MM, 14 /* PR_SET_MM_MAP */, (long)&map, (long)sizeof(map), 0, 0);
    if (r != 0) say("process %d keeps the restorer's memory layout: %s", p->vpid, strerror((int)-r));
  }
  // The kernel grew the main thread's stack on demand; the restored one is an ordinary mapping of the size
  // it had, so the room it may still grow into is reserved below it (a child forked later would overflow it).
  struct stack_room extra = {0};
  for (int i = 0; i < nvmas; i++) {
    struct snap_vma *v = &vmas[i];
    if (v->kind != VMA_ANON || strcmp(v->path, "[stack]")) continue;
    uint64_t limit = 8ULL << 20;
    if ((p->limits_read & (1u << RLIMIT_STACK)) && p->limits[RLIMIT_STACK].rlim_cur != RLIM_INFINITY &&
        p->limits[RLIMIT_STACK].rlim_cur > (64ULL << 10))
      limit = p->limits[RLIMIT_STACK].rlim_cur;
    uint64_t have = v->end - v->start;
    for (uint64_t room = limit > have ? (limit - have) & ~4095ULL : 0; room >= (64ULL << 10); room /= 2) {
      long got = syscall(SYS_mmap, v->start - room, room, PROT_READ | PROT_WRITE,
                         MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0);
      if (got == (long)(v->start - room)) {
        extra = (struct stack_room){v->start - room, v->start};
        say("stack %llx-%llx may grow by %llu KB", (unsigned long long)v->start, (unsigned long long)v->end,
            (unsigned long long)(room >> 10));
        break;
      }
      if (got > 0 && (unsigned long)got < -4096UL) syscall(SYS_munmap, got, room);
      say("stack room %llx: %ld", (unsigned long long)(v->start - room), got);
    }
  }

  sigset_t all;
  sigfillset(&all);
  // not SIGSYS: once the clocks are shifted a trapped call is answered by its handler, and the kernel ends
  // a process that has it blocked
  sigdelset(&all, SIGSYS);
  // nor the faults: one in here is then reported by the process's own handler instead of ending it unseen
  sigdelset(&all, SIGSEGV);
  sigdelset(&all, SIGBUS);
  sigdelset(&all, SIGILL);
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, &all, NULL, 8);
  for (int sig = 1; sig <= 64; sig++) {
    if (sig == SIGKILL || sig == SIGSTOP) continue;
    // A process without the hook (a program being started, not yet its own image) had no handler for
    // SIGSYS, but it comes back under its parent's clock filter, whose first trapped call would end it:
    // the restorer's own hook goes on answering those.
    if (sig == SIGSYS && p->act[sig].handler <= 1) continue;
    syscall(SYS_rt_sigaction, sig, &p->act[sig], NULL, 8);
  }
  syscall(SYS_umask, p->umask_value);
  if (p->cwd[0]) syscall(SYS_chdir, p->cwd);
  retarget_waits();
  int main_index = 0;
  for (int i = 0; i < nthreads; i++) {
    build_frame(&frames[i], &threads[i]);
    if (threads[i].main) main_index = i;
  }
  restore_fds();
  restore_epolls(index);
  close_others();
  // after the descriptors: the restorer's own sit above a limit the process may have lowered
  for (int r = 0; r < RLIM_NLIMITS; r++)
    if (p->limits_read & (1u << r)) syscall(SYS_prlimit64, 0, r, &p->limits[r], NULL);
  if (p->vk_control) {
    // the shim's control thread rebuilds the GPU state once the process runs again
    volatile int32_t *ctl = (volatile int32_t *)(uintptr_t)p->vk_control;
    ctl[1] = 0;
    ctl[0] = 2;
  }
  say("process %d (%s) in place as %ld", p->vpid, p->comm, syscall(SYS_getpid));

  // Raw calls only from here: our own libc may still read the vdso address it cached.
  if (!specials_sealed()) {
    move_special(vvar, vvar_end, t_vvar, t_vvar_end);
    move_special(vdso, vdso_end, t_vdso, t_vdso_end);
  }
  wake_program(p, extra);
  for (int i = 0; i < nthreads; i++) {
    int kind = -1;
    const struct user_pt_regs *r = &threads[i].regs;
    if (!pc_in_code(r->pc)) continue;
    uint64_t at = marked_deadline(r, *(const uint32_t *)(uintptr_t)r->pc, &kind);
    if (kind == -2) kind = timerfd_kind((int)r->regs[0]);
    if (!at || kind < 0 || !writable(at, 2 * sizeof(int64_t))) continue;
    const int64_t *value = (const int64_t *)(uintptr_t)at;
    if (r->regs[8] == 86 && !value[0] && !value[1]) continue;  // a zero it_value disarms the timer: no deadline
    deadline_add((int64_t *)(uintptr_t)at, set.shift_ns[kind] - clock_shift[kind]);
  }
  for (int i = 0; i < nthreads; i++) {
    if (i == main_index) continue;
    struct snap_thread *t = &threads[i];
    char *top = stacks + (size_t)(i + 1) * 16384;
    struct frame *f = (struct frame *)(((uintptr_t)top - sizeof(struct frame)) & ~(uintptr_t)15);
    *f = frames[i];
    unsigned long flags = CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SIGHAND | CLONE_THREAD | CLONE_SYSVSEM | CLONE_SETTLS;
    // glibc's own raw calls use the real tid it keeps; the libc calls programs make translate.
    int *ptid = NULL, *ctid = NULL;
    if (t->ctid && t->cleartid) {
      flags |= CLONE_PARENT_SETTID | CLONE_CHILD_CLEARTID;
      ptid = (int *)t->ctid;
      ctid = (int *)t->cleartid;
    } else if (t->ctid) {
      flags |= CLONE_CHILD_SETTID | CLONE_CHILD_CLEARTID;
      ctid = (int *)t->ctid;
    }
    long r = ddsnap_clone(flags, f, ptid, t->tls, ctid);
    if (r < 0) die("thread: %ld", r);
    pm_register(t->tid, (int32_t)r);
    new_tids[i] = (int32_t)r;
    if (t->comm[0]) {
      char cp[64];
      snprintf(cp, sizeof(cp), "/proc/self/task/%ld/comm", r);
      long fd = syscall(SYS_openat, AT_FDCWD, cp, O_WRONLY, 0);
      if (fd >= 0) {
        syscall(SYS_write, fd, t->comm, strlen(t->comm));
        syscall(SYS_close, fd);
      }
    }
  }
  struct snap_thread *m = &threads[main_index];
  if (m->ctid && m->cleartid) {
    syscall(SYS_set_tid_address, m->cleartid);
    *(int *)m->ctid = (int)syscall(SYS_gettid);
  } else if (m->ctid) {
    *(int *)m->ctid = (int)syscall(SYS_set_tid_address, m->ctid);
  }
  new_tids[main_index] = (int32_t)syscall(SYS_gettid);
  hand_over_locks();
  if (p->comm[0]) syscall(SYS_prctl, PR_SET_NAME, p->comm);
  __atomic_add_fetch(&bar->ready, 1, __ATOMIC_ACQ_REL);
  syscall(SYS_futex, &bar->ready, FUTEX_WAKE, 1);
  if (!keep_trace) syscall(SYS_close, TRACE_FD);
  syscall(SYS_close, PIDMAP_FD);
  syscall(SYS_close, BARRIER_FD);
  __asm__ volatile("msr tpidr_el0, %0" ::"r"(m->tls));
  char *main_top = stacks + (size_t)(nthreads + 1) * 16384;
  struct frame *f = (struct frame *)(((uintptr_t)main_top - sizeof(struct frame)) & ~(uintptr_t)15);
  *f = frames[main_index];
  ddsnap_enter(f);
}

static void spawn_process(int index) {
  long pid = syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);
  if (pid < 0) die("fork: %ld", pid);
  if (pid == 0) {
    char ix[16];
    snprintf(ix, sizeof(ix), "%d", index);
    char *args[] = {self_path, "restore-proc", (char *)snapdir, ix, NULL};
    unsetenv("DDSNAP_FETCHED");  // the child fetches its own objects
    // A fresh image per process: the coordinator's heap holds every table.
    execv(self_path, args);
    die("exec: %s", strerror(errno));
  }
  __atomic_store_n(&bar->children[index], (int32_t)pid, __ATOMIC_RELEASE);
}

// A restored parent waits for go and cannot reap a child that died before ready.
// The coordinator cannot waitpid that child, and kill(pid, 0) succeeds for a zombie.
static int failed_restore_child(void) {
  for (int i = 0; i < set.nprocs; i++) {
    pid_t pid = __atomic_load_n(&bar->children[i], __ATOMIC_ACQUIRE);
    if (pid <= 0) continue;
    int state = process_state(pid);
    if (state == 'Z' || state == 'X' || (!state && kill(pid, 0) < 0 && errno == ESRCH)) return i;
  }
  return -1;
}

/* ------------------------------------------------------ dma-buf broker */

// The Vulkan shims of restored processes exchange dma-bufs through this: an exporter offers its new buffer
// under the old buffer's inode, an importer asks for it and may have to wait for the offer.
struct broker_msg {
  uint32_t op;     // 1 offer, 2 ask, 3 done offering, 4 makes this buffer itself, 5 has said what it makes;
                   // a reply to an ask is op 1 with a descriptor, or op 0
  uint32_t flags;  // an ask: 1 when a process rebuilding its GPU state asks (it offers nothing while it
                   // waits), 2 when it offers the buffer itself after making it anew; done: 1 when its
                   // rebuild failed
  uint64_t ino;
};

static int broker_listen(void) {
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  int n = snprintf(a.sun_path + 1, sizeof(a.sun_path) - 1, "ddsnap-vkbroker-%d", (int)getuid());
  if (s < 0 || bind(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + (size_t)n)) != 0 ||
      listen(s, 128) != 0) {
    say("broker: %s", strerror(errno));
    return -1;
  }
  return s;
}

static void broker_reply(int conn, int fd) {
  struct broker_msg m = {fd >= 0 ? 1u : 0u, 0, 0};
  struct iovec iov = {&m, sizeof(m)};
  char cbuf[CMSG_SPACE(sizeof(int))];
  struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1};
  if (fd >= 0) {
    mh.msg_control = cbuf;
    mh.msg_controllen = sizeof(cbuf);
    struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &fd, sizeof(int));
  }
  sendmsg(conn, &mh, MSG_NOSIGNAL);
  close(conn);
}

// Without a session root it serves until nothing has asked for a while; with one, as long as that
// process lives (a relay rebuilding a compositor connection later still finds its buffers).
// Pipes whose reader stayed out of the set (the session log's writer): their read ends, which the broker
// copies to the new session's log (DD_LOG) or this process's output, so writers neither block on a full
// pipe nor die of SIGPIPE.
#define MAX_ORPHANS 1024
static int orphan_pipes[MAX_ORPHANS];
static int norphans, orphan_out = 1;

static int keep_orphan_pipes(void) {
  const char *log = getenv("DD_LOG");
  if (log && log[0]) {
    int fd = open(log, O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC, 0600);
    if (fd >= 0) orphan_out = fd;
  }
  char *read_by = xcalloc((size_t)set.nobjs + 1, 1);
  int32_t *written_by = xcalloc((size_t)set.nobjs + 1, sizeof(int32_t));
  for (int i = 0; i < set.nprocs; i++) {
    load_proc(i);
    for (int f = 0; f < nfds; f++)
      if (fds[f].kind == FD_OBJ && objs[fds[f].obj].kind == OBJ_PIPE && (fds[f].status_flags & O_ACCMODE) != O_WRONLY)
        read_by[fds[f].obj] = 1;
      else if (fds[f].kind == FD_OBJ && objs[fds[f].obj].kind == OBJ_PIPE && written_by[fds[f].obj] == 0)
        written_by[fds[f].obj] = procs[i].vpid;
    free(vmas);
    free(runs);
  }
  for (int i = 0; i < set.nobjs && norphans < MAX_ORPHANS; i++) {
    if (objs[i].kind != OBJ_PIPE || read_by[i] || objs[i].external) continue;
    int fd = (int)syscall(SYS_fcntl, obj_fd(i), F_DUPFD_CLOEXEC, 3);
    if (fd < 0) continue;
    syscall(SYS_fcntl, fd, F_SETFL, O_NONBLOCK);
    if (norphans < 16) say("restore: pipe %d has no reader in the set; process %d writes it", i, written_by[i]);
    orphan_pipes[norphans++] = fd;
  }
  free(read_by);
  free(written_by);
  return norphans;
}

static void drain_orphans(struct pollfd *pfd) {
  for (int i = 0; i < norphans; i++) {
    if (orphan_pipes[i] < 0 || !(pfd[i].revents & (POLLIN | POLLHUP))) continue;
    char buf[65536];
    long n = read(orphan_pipes[i], buf, sizeof(buf));
    if (n > 0) {
      write_all(orphan_out, buf, (size_t)n);
    } else if (n == 0) {
      close(orphan_pipes[i]);
      orphan_pipes[i] = -1;
    }
  }
}

// Processes with GPU state to rebuild, which each say when they are done (op 3).
static int broker_gpu_processes = 1 << 30;

// Which process makes which buffer: told by the shims before they rebuild (op 4), and noted when an ask is
// answered with nothing, since that process then makes the buffer anew and offers it.
static struct { uint64_t ino; int pid; } broker_makers[8192];
static int broker_nmakers;
static struct { int pid, announced, done; } broker_peers[MAX_PROCS];
static int broker_npeers;

static int broker_peer(int pid) {
  for (int i = 0; i < broker_npeers; i++)
    if (broker_peers[i].pid == pid) return i;
  if (broker_npeers == MAX_PROCS) return 0;
  broker_peers[broker_npeers].pid = pid;
  broker_peers[broker_npeers].announced = broker_peers[broker_npeers].done = 0;
  return broker_npeers++;
}

static void broker_makes(uint64_t ino, int pid) {
  if (broker_nmakers == 8192) return;
  broker_makers[broker_nmakers].ino = ino;
  broker_makers[broker_nmakers++].pid = pid;
}

// Whether a process other than the asker, still rebuilding, makes this buffer.
static int broker_awaited(uint64_t ino, int asker) {
  for (int i = 0; i < broker_nmakers; i++)
    if (broker_makers[i].ino == ino && broker_makers[i].pid != asker && !broker_peers[broker_peer(broker_makers[i].pid)].done)
      return 1;
  return 0;
}

static int broker_all_announced(void) {
  int n = 0;
  for (int i = 0; i < broker_npeers; i++) n += broker_peers[i].announced || broker_peers[i].done;
  return n >= broker_gpu_processes;
}

static void broker_run(int ls, int rootfd) {
  if (ls < 0) return;
  static struct { uint64_t ino; int fd; } offers[4096];
  static struct { uint64_t ino; int conn, gpu, offers, pid; unsigned seq; } asks[4096];
  int noffers = 0, nasks = 0, quiet = 0, finished = 0, gpu_waiting = 0;
  unsigned seq = 0;
  while (rootfd >= 0 || quiet < 5 || nasks > 0) {
    struct pollfd pfd[2 + MAX_ORPHANS] = {{ls, POLLIN, 0}, {rootfd, POLLIN, 0}};
    for (int i = 0; i < norphans; i++) pfd[2 + i] = (struct pollfd){orphan_pipes[i], POLLIN, 0};
    int ready = poll(pfd, (nfds_t)(2 + norphans), 1000);
    if (rootfd >= 0 && (pfd[1].revents & POLLIN)) break;  // the session ended
    drain_orphans(pfd + 2);
    if (ready <= 0 || !(pfd[0].revents & POLLIN)) {
      if (rootfd < 0 && ++quiet >= 20) break;  // asks nobody answered in 20 seconds
      continue;
    }
    quiet = 0;
    int conn = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
    if (conn < 0) continue;
    struct broker_msg m;
    struct iovec iov = {&m, sizeof(m)};
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
    if (recvmsg(conn, &mh, MSG_CMSG_CLOEXEC) != sizeof(m)) {
      close(conn);
      continue;
    }
    struct ucred peer = {0};
    socklen_t peer_len = sizeof(peer);
    getsockopt(conn, SOL_SOCKET, SO_PEERCRED, &peer, &peer_len);
    static const char *const ops[] = {"?", "offer", "ask", "done", "makes", "announced"};
    say("broker: %s %llu from %d (%d of %d done, %d waiting)", m.op < 6 ? ops[m.op] : "?", (unsigned long long)m.ino,
        (int)peer.pid, finished, broker_gpu_processes, gpu_waiting);
    if (m.op == 1) {
      int fd = -1;
      struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
      if (c && c->cmsg_type == SCM_RIGHTS) memcpy(&fd, CMSG_DATA(c), sizeof(int));
      close(conn);
      if (fd < 0 || noffers == 4096) continue;
      offers[noffers].ino = m.ino;
      offers[noffers++].fd = fd;
    } else if (m.op == 2 && nasks < 4096) {
      // An ask again for the same buffer from the same process replaces the one it gave up waiting on: that
      // one is no second process waiting.
      for (int i = 0; i < nasks; i++)
        if (asks[i].pid == (int)peer.pid && asks[i].ino == m.ino) {
          close(asks[i].conn);
          gpu_waiting -= asks[i].gpu;
          asks[i--] = asks[--nasks];
        }
      asks[nasks++] = (typeof(asks[0])){m.ino, conn, m.flags & 1, m.flags & 2, (int)peer.pid, seq++};
      gpu_waiting += m.flags & 1;
    } else {
      close(conn);
      if (m.op == 3) {
        // Its Vulkan calls stay held after a failed rebuild, and an importer of its buffers would go on
        // without them: the restored session cannot run.
        if (m.flags & 1) die("process %d could not rebuild its GPU state; the restore failed", (int)peer.pid);
        finished++;
        broker_peers[broker_peer((int)peer.pid)].done = 1;
      } else if (m.op == 4) {
        broker_makes(m.ino, (int)peer.pid);
      } else if (m.op == 5) {
        broker_peers[broker_peer((int)peer.pid)].announced = 1;
      }
    }
    // An ask is answered with the buffer once it is offered. A rebuilding process's ask for a buffer that no
    // other process still rebuilding makes is answered with nothing at once: it makes the buffer anew, and
    // when it offers what it makes, is from then on the one the others asking for it wait for.
    int all = broker_all_announced();
    for (int i = 0; i < nasks;) {
      int fd = -1, answer = 0;
      for (int o = 0; o < noffers; o++)
        if (offers[o].ino == asks[i].ino) fd = offers[o].fd;
      if (fd >= 0) {
        answer = 1;
      } else if (asks[i].gpu && all && !broker_awaited(asks[i].ino, asks[i].pid)) {
        answer = 1;
        if (asks[i].offers) broker_makes(asks[i].ino, asks[i].pid);
      }
      if (!answer) {
        i++;
        continue;
      }
      broker_reply(asks[i].conn, fd);
      gpu_waiting -= asks[i].gpu;
      asks[i] = asks[--nasks];
    }
    // Every process that could still offer a buffer is done or itself waiting for one: the one that has
    // waited longest gets nothing and makes its buffer anew. One only, so that the others still get what
    // it goes on to offer.
    if (gpu_waiting && finished + gpu_waiting >= broker_gpu_processes) {
      int oldest = -1;
      for (int i = 0; i < nasks; i++)
        if (asks[i].gpu && (oldest < 0 || asks[i].seq < asks[oldest].seq)) oldest = i;
      say("broker: nobody left to offer %llu to %d", (unsigned long long)asks[oldest].ino, asks[oldest].pid);
      if (asks[oldest].offers) broker_makes(asks[oldest].ino, asks[oldest].pid);
      broker_reply(asks[oldest].conn, -1);
      gpu_waiting--;
      asks[oldest] = asks[--nasks];
    }
    if (finished >= broker_gpu_processes) {
      for (int i = 0; i < nasks; i++) broker_reply(asks[i].conn, -1);
      nasks = 0;
      gpu_waiting = 0;
    }
  }
  for (int i = 0; i < nasks; i++) broker_reply(asks[i].conn, -1);
  for (int i = 0; i < noffers; i++) close(offers[i].fd);
  close(ls);
  say("broker: %d buffers offered", noffers);
}

/* ------------------------------------------------- object service */

// Processes restored in app workers are not the coordinator's children, so they fetch their descriptors
// from it: a restore-proc connects, names its process, and gets every object its descriptors and shared
// mappings use, plus the barrier, the pid table and the trace log, in chunks of SCM_RIGHTS.
#define SLOT_TRACE (-2)
#define SLOT_PIDMAP (-3)
#define SLOT_BARRIER (-4)
#define SLOT_PIPE_WRITE 0x40000000
#define FETCH_CHUNK 60

struct fetch_msg {
  int32_t n;
  int32_t ids[FETCH_CHUNK];
};

static int coord_listen(char *name, size_t len) {
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  int n = snprintf(name, len, "ddsnap-restore-%d", (int)rsys(SYS_getpid, 0, 0, 0, 0, 0, 0));
  memcpy(a.sun_path + 1, name, (size_t)n);
  if (s < 0 || bind(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + (size_t)n)) != 0 ||
      listen(s, 128) != 0)
    die("object service: %s", strerror(errno));
  return s;
}

static int slot_fd(int32_t id) {
  if (id == SLOT_TRACE) return TRACE_FD;
  if (id == SLOT_PIDMAP) return PIDMAP_FD;
  if (id == SLOT_BARRIER) return BARRIER_FD;
  if (id & SLOT_PIPE_WRITE) return OBJ_FD_BASE + MAX_OBJS + (id & ~SLOT_PIPE_WRITE);
  return obj_fd(id);
}

static void send_chunk(int conn, struct fetch_msg *m) {
  int fds_out[FETCH_CHUNK];
  for (int i = 0; i < m->n; i++) fds_out[i] = slot_fd(m->ids[i]);
  char cbuf[CMSG_SPACE(sizeof(int) * FETCH_CHUNK)];
  struct iovec iov = {m, sizeof(*m)};
  struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1};
  if (m->n) {
    mh.msg_control = cbuf;
    mh.msg_controllen = CMSG_SPACE(sizeof(int) * (size_t)m->n);
    struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int) * (size_t)m->n);
    memcpy(CMSG_DATA(c), fds_out, sizeof(int) * (size_t)m->n);
  }
  if (sendmsg(conn, &mh, MSG_NOSIGNAL) != (ssize_t)sizeof(*m)) say("object service: send: %s", strerror(errno));
  m->n = 0;
}

static void offer_slot(int conn, struct fetch_msg *m, int32_t id, unsigned char *sent) {
  int key = id < 0 ? MAX_OBJS * 2 - id : (id & SLOT_PIPE_WRITE) ? MAX_OBJS + (id & ~SLOT_PIPE_WRITE) : id;
  if (sent[key] || syscall(SYS_fcntl, slot_fd(id), F_GETFD) < 0) return;
  sent[key] = 1;
  m->ids[m->n++] = id;
  if (m->n == FETCH_CHUNK) send_chunk(conn, m);
}

static void serve_objects(int conn) {
  int32_t index = -1;
  if (read(conn, &index, sizeof(index)) != sizeof(index) || index < 0 || index >= set.nprocs) {
    close(conn);
    return;
  }
  load_proc(index);
  static unsigned char sent[MAX_OBJS * 2 + 8];
  memset(sent, 0, sizeof(sent));
  struct fetch_msg m = {0};
  offer_slot(conn, &m, SLOT_TRACE, sent);
  offer_slot(conn, &m, SLOT_PIDMAP, sent);
  offer_slot(conn, &m, SLOT_BARRIER, sent);
  for (int i = 0; i < nfds; i++) {
    if (fds[i].kind != FD_OBJ || fds[i].obj < 0) continue;
    offer_slot(conn, &m, fds[i].obj, sent);
    if (objs[fds[i].obj].kind == OBJ_PIPE) offer_slot(conn, &m, fds[i].obj | SLOT_PIPE_WRITE, sent);
  }
  for (int i = 0; i < nvmas; i++)
    if ((vmas[i].kind == VMA_SHARED_OBJ || vmas[i].kind == VMA_PRIVATE_OBJ) && vmas[i].obj >= 0) offer_slot(conn, &m, vmas[i].obj, sent);
  if (m.n) send_chunk(conn, &m);
  send_chunk(conn, &m);  // n == 0: done
  free(vmas);
  free(runs);
  close(conn);
}

static void fetch_objects(int index) {
  const char *name = getenv("DDSNAP_COORD");
  if (!name || getenv("DDSNAP_FETCHED")) return;
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  size_t n = strlen(name);
  memcpy(a.sun_path + 1, name, n);
  if (s < 0 || connect(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) != 0)
    die("object service %s: %s", name, strerror(errno));
  int32_t ix = index;
  if (write(s, &ix, sizeof(ix)) != sizeof(ix)) die("object service: request");
  int got = 0;
  for (;;) {
    struct fetch_msg m;
    char cbuf[CMSG_SPACE(sizeof(int) * FETCH_CHUNK)];
    struct iovec iov = {&m, sizeof(m)};
    struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
    ssize_t r = recvmsg(s, &mh, MSG_CMSG_CLOEXEC | MSG_WAITALL);
    if (r != (ssize_t)sizeof(m)) die("object service: %zd", r);
    if (m.n == 0) break;
    struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
    if (!c || c->cmsg_type != SCM_RIGHTS || c->cmsg_len != CMSG_LEN(sizeof(int) * (size_t)m.n)) die("object service: no descriptors");
    int in[FETCH_CHUNK];
    memcpy(in, CMSG_DATA(c), sizeof(int) * (size_t)m.n);
    for (int i = 0; i < m.n; i++) {
      // Not close-on-exec: they have to survive the re-executions that look for a free layout.
      if (syscall(SYS_dup3, in[i], slot_fd(m.ids[i]), 0) < 0) die("place object %d", m.ids[i]);
      syscall(SYS_close, in[i]);
      got++;
    }
  }
  close(s);
  setenv("DDSNAP_FETCHED", "1", 1);
  say("fetched %d descriptors for process %d", got, index);
}

/* ------------------------------------------------- app workers */


static void json_str(char **at, char *end, const char *s) {
  char *o = *at;
  if (o < end) *o++ = '"';
  for (; *s && o + 7 < end; s++) {
    unsigned char ch = (unsigned char)*s;
    if (ch == '"' || ch == '\\') {
      *o++ = '\\';
      *o++ = (char)ch;
    } else if (ch < 0x20) {
      o += snprintf(o, (size_t)(end - o), "\\u%04x", ch);
    } else {
      *o++ = (char)ch;
    }
  }
  if (o < end) *o++ = '"';
  *at = o;
}

// Starts restore-proc for a process whose parent was outside the set in a fresh app worker, as the
// session starts its programs, so the app counts and stops it like any other.
static pid_t spawn_worker(int index) {
  const char *name = getenv("DD_SPAWN"), *session = getenv("DD_SPAWN_SESSION");
  if (!name || !session || !self_path[0]) return -1;
  extern char **environ;
  size_t cap = 1 << 20;
  char *buf = malloc(cap), *o = buf + 4, *end = buf + cap - 64;
  char ix[16];
  snprintf(ix, sizeof(ix), "%d", index);
  o += snprintf(o, (size_t)(end - o), "{\"argv\":[");
  // Debugging: a process named in DDSNAP_STRACE is restored under strace, its trace in /tmp/<name>.<pid>.strace.
  const char *traced = getenv("DDSNAP_STRACE");
  char st_out[64];
  int strace = traced && !strcmp(traced, procs[index].comm);
  snprintf(st_out, sizeof(st_out), "/tmp/%s.%d.strace", procs[index].comm, procs[index].vpid);
  const char *argv[] = {"/usr/bin/strace", "-f", "-tt", "-o", st_out, self_path, "restore-proc", snapdir, ix};
  int first_arg = strace ? 0 : 5;
  for (int i = first_arg; i < 9; i++) {
    if (i > first_arg) *o++ = ',';
    json_str(&o, end, argv[i]);
  }
  o += snprintf(o, (size_t)(end - o), "],\"file\":");
  json_str(&o, end, argv[first_arg]);
  o += snprintf(o, (size_t)(end - o), ",\"envlist\":[");
  int first = 1;
  for (char **e = environ; *e && o < end - 4096; e++) {
    if (!strncmp(*e, "DDH_", 4) || !strncmp(*e, "DDSNAP_FETCHED=", 15)) continue;
    if (!first) *o++ = ',';
    first = 0;
    json_str(&o, end, *e);
  }
  int trace = syscall(SYS_fcntl, TRACE_FD, F_GETFD) >= 0;
  o += snprintf(o, (size_t)(end - o), "],\"cwd\":\"/\",\"session\":%s,\"fds\":[0,1,2%s]}", session, trace ? "," STR(TRACE_FD) : "");
  uint32_t len = (uint32_t)(o - buf - 4);
  buf[0] = (char)(len >> 24);
  buf[1] = (char)(len >> 16);
  buf[2] = (char)(len >> 8);
  buf[3] = (char)len;

  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  size_t n = strlen(name);
  memcpy(a.sun_path + 1, name, n);
  if (s < 0 || connect(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) != 0) {
    say("spawn socket %s: %s", name, strerror(errno));
    free(buf);
    if (s >= 0) close(s);
    return -1;
  }
  int null = open("/dev/null", O_RDONLY | O_CLOEXEC);
  int out[4] = {null, 2, 2, TRACE_FD};
  char cbuf[CMSG_SPACE(sizeof(out))];
  struct iovec iov = {buf, (size_t)(o - buf)};
  struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = CMSG_SPACE(sizeof(int) * (trace ? 4 : 3))};
  struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
  c->cmsg_level = SOL_SOCKET;
  c->cmsg_type = SCM_RIGHTS;
  c->cmsg_len = CMSG_LEN(sizeof(int) * (trace ? 4 : 3));
  memcpy(CMSG_DATA(c), out, sizeof(int) * (trace ? 4 : 3));
  ssize_t w = sendmsg(s, &mh, MSG_NOSIGNAL);
  close(null);
  free(buf);
  if (w != (ssize_t)iov.iov_len) {
    say("spawn request: %s", strerror(errno));
    close(s);
    return -1;
  }
  char line[256];
  size_t got = 0;
  while (got < sizeof(line) - 1) {
    ssize_t r = read(s, line + got, 1);
    if (r <= 0 || line[got] == '\n') break;
    got++;
  }
  line[got] = 0;
  close(s);
  if (strncmp(line, "pid ", 4) != 0) {
    say("spawn of process %d refused: %s", index, line);
    return -1;
  }
  return (pid_t)atoi(line + 4);
}

// ddsnap's own faults, in its log: where it was and the frames above.
static void on_fault(int sig, siginfo_t *si, void *ctx) {
  ucontext_t *uc = ctx;
  char line[1024];
  int n = snprintf(line, sizeof(line), "ddsnap: signal %d at pc %llx lr %llx, address %p; frames:", sig,
                   (unsigned long long)uc->uc_mcontext.pc, (unsigned long long)uc->uc_mcontext.regs[30], si->si_addr);
  uint64_t *fp = (uint64_t *)(uintptr_t)uc->uc_mcontext.regs[29];
  for (int i = 0; i < 16 && fp && ((uintptr_t)fp & 7) == 0 && n < (int)sizeof(line) - 24; i++) {
    n += snprintf(line + n, sizeof(line) - (size_t)n, " %llx", (unsigned long long)(fp[1] & 0x7fffffffffULL));
    if ((uint64_t *)(uintptr_t)fp[0] <= fp) break;
    fp = (uint64_t *)(uintptr_t)fp[0];
  }
  line[n++] = '\n';
  syscall(SYS_write, 2, line, n);
  syscall(SYS_write, TRACE_FD, line, n);
  char maps[64];
  snprintf(maps, sizeof(maps), "/proc/%ld/maps", syscall(SYS_getpid));
  long m = syscall(SYS_openat, AT_FDCWD, maps, O_RDONLY, 0);
  // the mappings that hold ddsnap's code, the pc and the return address say where their offsets start
  static char buf[1 << 20];
  long have = 0, r;
  while (m >= 0 && have < (long)sizeof(buf) - 1 && (r = syscall(SYS_read, m, buf + have, sizeof(buf) - 1 - have)) > 0)
    have += r;
  buf[have > 0 ? have : 0] = 0;
  uint64_t want[2] = {uc->uc_mcontext.pc, uc->uc_mcontext.regs[30]};
  for (char *l = buf; *l;) {
    char *end = strchr(l, '\n');
    if (!end) end = l + strlen(l);
    uint64_t s = strtoull(l, NULL, 16), e = 0;
    char *dash = memchr(l, '-', (size_t)(end - l));
    if (dash) e = strtoull(dash + 1, NULL, 16);
    int show = (memmem(l, (size_t)(end - l), "/ddsnap", 7) && memmem(l, (size_t)(end - l), "r-xp", 4)) ||
               (want[0] >= s && want[0] < e) || (want[1] >= s && want[1] < e);
    if (show) {
      syscall(SYS_write, TRACE_FD, l, end - l);
      syscall(SYS_write, TRACE_FD, "\n", 1);
    }
    l = *end ? end + 1 : end;
  }
  syscall(SYS_exit_group, 128 + sig);
}

static void catch_faults(void) {
  struct sigaction sa;
  memset(&sa, 0, sizeof(sa));
  sa.sa_sigaction = on_fault;
  sa.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &sa, NULL);
  sigaction(SIGBUS, &sa, NULL);
  sigaction(SIGILL, &sa, NULL);
}

static void open_trace(void) {
  catch_faults();
  const char *log = getenv("DDSNAP_LOG");
  if (!log) return;
  int fd = open(log, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
  if (fd >= 0 && fd != TRACE_FD) {
    syscall(SYS_dup3, fd, TRACE_FD, 0);
    close(fd);
  }
}

static int cmd_restore(void) {
  load_set();
  plan_clock_shift(set.mono_ns, set.boot_ns);
  struct rlimit nofile;
  getrlimit(RLIMIT_NOFILE, &nofile);
  nofile.rlim_cur = nofile.rlim_max;
  setrlimit(RLIMIT_NOFILE, &nofile);
  char pmpath[PATH_LEN];
  const char *root = getenv("DDNATV_ROOT");
  snprintf(pmpath, sizeof(pmpath), "%s/tmp/.dd-pidmap", root ? root : "");
  // A new file put in place whole: processes that mapped an earlier table keep theirs intact.
  char pmnew[PATH_LEN + 8];
  snprintf(pmnew, sizeof(pmnew), "%s.new", pmpath);
  int pmfd = (int)syscall(SYS_openat, AT_FDCWD, pmnew, O_RDWR | O_CREAT | O_TRUNC, 0600);
  if (pmfd < 0) die("create %s", pmnew);
  struct pm_table *pm = calloc(1, sizeof(*pm));
  pm->magic = PM_MAGIC;
  // fresh ids handed out from here on stay clear of the ones the saved processes already have
  for (int i = 0; i < set.nprocs; i++) keep_fresh_clear(pm, procs[i].vpid);
  for (int i = 0; i < nzombies; i++) keep_fresh_clear(pm, zombies[i].vpid);
  write_all(pmfd, pm, sizeof(*pm));
  free(pm);
  if (syscall(SYS_renameat, AT_FDCWD, pmnew, AT_FDCWD, pmpath) != 0) die("put %s in place", pmpath);
  syscall(SYS_dup3, pmfd, PIDMAP_FD, 0);
  syscall(SYS_close, pmfd);
  int bfd = (int)syscall(SYS_memfd_create, "ddsnap-barrier", 0);
  if (bfd < 0 || syscall(SYS_ftruncate, bfd, (long)sizeof(struct barrier)) != 0) die("create the barrier");
  if (bfd != BARRIER_FD) {
    if (syscall(SYS_dup3, bfd, BARRIER_FD, 0) < 0) die("set the barrier fd");
    syscall(SYS_close, bfd);
  }
  bar = mmap(NULL, sizeof(struct barrier), PROT_READ | PROT_WRITE, MAP_SHARED, BARRIER_FD, 0);
  if (bar == MAP_FAILED) die("map the barrier");
  create_objects();
  resume_directaudio();
  int broker = broker_listen();
  for (int i = 0; i < set.nobjs; i++)
    say("object %d kind %d at %d: %ld (%s)", i, objs[i].kind, obj_fd(i), syscall(SYS_fcntl, obj_fd(i), F_GETFD), objs[i].path);
  say("restore: %d processes, %d objects", set.nprocs, set.nobjs);
  char coord[64];
  int service = coord_listen(coord, sizeof(coord));
  setenv("DDSNAP_COORD", coord, 1);
  unsetenv("DDSNAP_FETCHED");
  static pid_t workers[MAX_PROCS], roots_real[MAX_PROCS];
  int nworkers = 0;
  for (int i = 0; i < set.nprocs; i++) {
    if (procs[i].parent >= 0) continue;
    pid_t w = getenv("DDSNAP_NO_WORKERS") ? -1 : spawn_worker(i);
    roots_real[i] = w;
    if (w > 0) {
      workers[nworkers++] = w;
      say("process %d (%s) starts in worker %d", procs[i].vpid, procs[i].comm, w);
    } else {
      spawn_process(i);
    }
  }
  for (;;) {
    int ready = __atomic_load_n(&bar->ready, __ATOMIC_ACQUIRE);
    if (ready >= set.nprocs) break;
    if (__atomic_load_n(&bar->failed, __ATOMIC_ACQUIRE)) die("a process could not be restored (its reason is above)");
    struct pollfd pfd = {service, POLLIN, 0};
    int activity = poll(&pfd, 1, 200);
    if (activity > 0) {
      int conn = accept4(service, NULL, NULL, SOCK_CLOEXEC);
      if (conn >= 0) serve_objects(conn);
    } else if (!activity && ready == __atomic_load_n(&bar->ready, __ATOMIC_ACQUIRE)) {
      int child = failed_restore_child();
      if (child >= 0) die("child %d (%s) died while being restored", procs[child].vpid, procs[child].comm);
    }
    int status;
    if (waitpid(-1, &status, WNOHANG) > 0) die("a process died while being restored (status %x)", status);
    for (int i = 0; i < nworkers; i++)
      if (kill(workers[i], 0) != 0 && errno == ESRCH) die("worker %d died while being restored", workers[i]);
  }
  close(service);
  int orphans = keep_orphan_pipes();
  say("restore: all processes ready, starting them");
  __atomic_store_n(&bar->go, 1, __ATOMIC_RELEASE);
  syscall(SYS_futex, &bar->go, FUTEX_WAKE, 0x7fffffff);
  for (int fd = OBJ_FD_BASE; fd < OBJ_FD_BASE + 2 * MAX_OBJS; fd++) syscall(SYS_close, fd);
  if (orphans) say("restore: %d pipes nobody restored reads go to this output", orphans);
  // The app took this process for the session's own; it ends when the restored session's root does.
  int rootfd = -1;
  if (set.root >= 0 && set.root < set.nprocs && roots_real[set.root] > 0) {
    rootfd = (int)syscall(SYS_pidfd_open, roots_real[set.root], 0);
    say("restore: the session's root %d is %d now", procs[set.root].vpid, roots_real[set.root]);
    // The app knows this process as the session's root. The next save finds the real one in this name and
    // leaves this process out: restored, it would end at once and take the session with it.
    char name[16];
    snprintf(name, sizeof(name), ROOT_NAME "%d", roots_real[set.root]);
    prctl(PR_SET_NAME, name);
  }
  broker_gpu_processes = 0;
  for (int i = 0; i < set.nprocs; i++)
    if (procs[i].vk_control) {
      broker_gpu_processes++;
      say("broker: process %d (%s) rebuilds GPU state", procs[i].vpid, procs[i].comm);
    }
  broker_run(broker, rootfd);
  if (rootfd >= 0) {
    say("restore: the session's root ended");
    return 0;
  }
  // Stay as the parent of the processes whose parent was outside the set.
  int status = 0;
  pid_t ended;
  while ((ended = waitpid(-1, &status, 0)) > 0)
    say("restore: %d ended, %s %d", ended, WIFEXITED(status) ? "status" : "signal",
        WIFEXITED(status) ? WEXITSTATUS(status) : WTERMSIG(status));
  return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

// Raw calls see host paths; in a native guest the guest's root is a directory of the host.
static char *host_path(const char *path) {
  static char out[PATH_LEN];
  const char *root = getenv("DDNATV_ROOT");
  size_t r = root ? strlen(root) : 0;
  while (r > 1 && root[r - 1] == '/') r--;
  if (path[0] == '/' && r > 1 && strncmp(path, root, r) != 0) snprintf(out, sizeof(out), "%.*s%s", (int)r, root, path);
  else snprintf(out, sizeof(out), "%s", path);
  return strdup(out);
}

// A save outside the app's slots still needs the files its processes map. The session script reads this
// list before it removes what a killed Decky loader left in /tmp; it finds a slot's indexes only directly under the
// slots folder, in names without a leading dot. Entries end with a NUL, as a directory's name may hold a newline, and
// start with one, which closes what an append that failed halfway left. 0 when the save may go ahead.
static int note_outside_dump(const char *dir) {
  char *slots = host_path("/var/lib/droiddeck-snapshots"), *cwd = NULL, list[PATH_LEN + 16];
  size_t n = strlen(slots);
  // a relative name is listed in full, as the session script resolves it from another folder
  if (dir[0] != '/' && !(cwd = getcwd(NULL, 0))) {
    free(slots);
    return -1;
  }
  const char *full = cwd ? cwd : "";
  // The session script opens <listed name>/p<pid>.idx whole, which the kernel refuses past PATH_MAX.
  if (strlen(full) + 1 + strlen(dir) + sizeof("/p2147483647.idx") > PATH_MAX) {
    free(slots);
    free(cwd);
    return -1;
  }
  int slot = !strncmp(dir, slots, n) && dir[n] == '/' && dir[n + 1] && dir[n + 1] != '.' && !strchr(dir + n + 1, '/');
  if (!slot) mkdir(slots, 0700);
  snprintf(list, sizeof(list), "%s/.outside", slots);
  free(slots);
  FILE *f = slot ? NULL : fopen(list, "ae");
  int written = f && fputc(0, f) == 0 && fprintf(f, "%s%s%s", full, full[0] ? "/" : "", dir) > 0 && fputc(0, f) == 0;
  int closed = f && fclose(f) == 0;
  free(cwd);
  return slot || (written && closed) ? 0 : -1;
}

int main(int argc, char **argv) {
  self_argv = argv;
  // The session preload's pid translation would turn a real pid that happens to equal a saved one into
  // whatever now stands for that saved process.
  void (*pidmap_off)(void) = (void (*)(void))dlsym(RTLD_DEFAULT, "dd_pidmap_off");
  if (pidmap_off) pidmap_off();
  if (getenv("DDSNAP_PROC") && getenv("DDSNAP_DIR") && getenv("DDSNAP_SELF")) {
    // a restorer, running with the saved process's arguments (see restore-proc below)
    int persona = personality(0xffffffff);
    if (persona != -1) personality((unsigned long)persona & ~(unsigned long)ADDR_COMPAT_LAYOUT);
    snprintf(self_path, sizeof(self_path), "%s", getenv("DDSNAP_SELF"));
    snapdir = strdup(getenv("DDSNAP_DIR"));
    int index = atoi(getenv("DDSNAP_PROC"));
    unsetenv("DDSNAP_PROC");
    unsetenv("DDSNAP_DIR");
    unsetenv("DDSNAP_SELF");
    // the log arrives with the objects; a failure before then is written to it too
    if (syscall(SYS_fcntl, TRACE_FD, F_GETFD) < 0) open_trace();
    catch_faults();  // the process's own handlers replace this one before it runs
    load_set();
    restore_process(index);
  }
  // The guest's view of our own path, for app workers to start: started by the app through the glibc
  // loader, /proc/self/exe names the loader, so an absolute argv[0] comes first.
  if (argv[0][0] == '/') {
    snprintf(self_path, sizeof(self_path), "%s", argv[0]);
  } else {
    ssize_t sl = readlink("/proc/self/exe", self_path, sizeof(self_path) - 1);
    self_path[sl > 0 ? sl : 0] = 0;
  }
  if (argc >= 3) argv[2] = host_path(argv[2]);
  if (argc >= 4 && !strcmp(argv[1], "dump")) {
    enum dump_mode mode = DUMP_ONLY;
    int session = 0;
    pid_t roots[MAX_PROCS];
    int n = 0;
    excluded[nexcluded++] = (pid_t)rsys(SYS_getpid, 0, 0, 0, 0, 0, 0);  // the preload's getpid translates
    for (int i = 3; i < argc; i++) {
      if (!strcmp(argv[i], "--kill"))
        mode = KILL_AFTER;
      else if (!strcmp(argv[i], "--commit-stdin"))
        mode = COMMIT_STDIN;
      else if (!strcmp(argv[i], "--session"))
        session = 1;
      else if (!strcmp(argv[i], "--exclude") && i + 1 < argc && nexcluded < 17)
        excluded[nexcluded++] = (pid_t)atoi(argv[++i]);
      else if (!strcmp(argv[i], "--root") && i + 1 < argc)
        dump_root = (pid_t)atoi(argv[++i]);
      else if (n < MAX_PROCS)
        roots[n++] = (pid_t)atoi(argv[i]);
    }
    if (dump_root > 0) {
      char path[64], name[32] = "";
      snprintf(path, sizeof(path), "/proc/%d/comm", dump_root);
      int fd = open(path, O_RDONLY | O_CLOEXEC);
      if (fd >= 0) {
        ssize_t got = read(fd, name, sizeof(name) - 1);
        name[got > 0 ? got : 0] = 0;
        close(fd);
      }
      if (!strncmp(name, ROOT_NAME, strlen(ROOT_NAME)) && atoi(name + strlen(ROOT_NAME)) > 0 && nexcluded < 17) {
        excluded[nexcluded++] = dump_root;
        dump_root = (pid_t)atoi(name + strlen(ROOT_NAME));
      }
    }
    load_seen_ids();
    if (session) n = session_processes(roots, MAX_PROCS);
    if (!n) die("no processes to dump");
    // Every save is listed, whichever processes it takes and whether it ends them: those left running may exit later.
    if (note_outside_dump(argv[2]))
      die("the list of saves outside the app's slots was not updated: the next session could remove files this "
          "save needs, so nothing was saved");
    return cmd_dump(argv[2], mode, roots, n);
  }
  if (argc >= 4 && !strcmp(argv[1], "age")) {
    // makes a snapshot one of a session whose clocks read <seconds> later: what a device restart leaves, to try
    snapdir = argv[2];
    load_set();
    set.mono_ns += atoll(argv[3]) * 1000000000LL;
    set.boot_ns += atoll(argv[3]) * 1000000000LL;
    int out = open_out(snapdir, "set.aged");
    write_all(out, &set, sizeof(set));
    int in = open_in(snapdir, "set");
    char *rest = malloc(1 << 20);
    off_t at = sizeof(set);
    for (ssize_t n; rest && (n = pread(in, rest, 1 << 20, at)) > 0; at += n) write_all(out, rest, (size_t)n);
    close(out);
    char from[PATH_LEN + 16], to[PATH_LEN + 16];
    snprintf(from, sizeof(from), "%s/set.aged", snapdir);
    snprintf(to, sizeof(to), "%s/set", snapdir);
    return rename(from, to) == 0 ? 0 : 1;
  }
  if (argc >= 3 && !strcmp(argv[1], "info")) {
    snapdir = argv[2];
    return cmd_info();
  }
  if (argc >= 4 && !strcmp(argv[1], "vk")) {
    // one process's GPU state alone: "vk <pid> save" lets its driver go, "vk <pid> rebuild" builds it again
    pid_t pid = (pid_t)atoi(argv[2]);
    uint64_t control = vk_control_of(pid);
    if (!control) die("process %d has no Vulkan shim running", pid);
    int rebuild = !strcmp(argv[3], "rebuild");
    int32_t req[2] = {rebuild ? 3 : 1, 0};  // 3: the process was never stopped, and no broker runs
    if (vk_lock_take() != 0) die("the session's memory is being moved: %s", strerror(errno));
    if (vk_ask(pid, control, req) != sizeof(req)) die("ask %d", pid);
    for (int waited = 0; waited < 60000; waited += 20) {
      int32_t s = vk_state(pid, control);
      if (s != 0 && s != 5) {
        printf("%d: state %d after %d ms\n", pid, s, waited);
        return s == (rebuild ? 3 : 2) ? 0 : 1;
      }
      struct timespec t = {0, 20000000};
      nanosleep(&t, NULL);
    }
    die("process %d did not answer", pid);
  }
  if (argc >= 3 && !strcmp(argv[1], "restore")) {
    snapdir = argv[2];
    open_trace();
    return cmd_restore();
  }
  if (argc >= 4 && !strcmp(argv[1], "restore-proc")) {
    // The restorer's libraries and maps go bottom-up from a quarter of the address space, far from the top
    // where saved processes keep theirs. The layout is chosen at exec, so this execs once more, and with the
    // process's own arguments: /proc/<pid>/cmdline keeps showing the restorer's (the kernel refuses to move
    // it), where programs look for their peers.
    snapdir = argv[2];
    load_set();
    int index = atoi(argv[3]);
    int persona = personality(0xffffffff);
    if (persona != -1 && !(persona & ADDR_COMPAT_LAYOUT)) personality((unsigned long)persona | ADDR_COMPAT_LAYOUT);
    setenv("DDSNAP_PROC", argv[3], 1);
    setenv("DDSNAP_DIR", snapdir, 1);
    setenv("DDSNAP_SELF", self_path, 1);
    take_owner_environment(snapdir, procs[index].vpid);
    char *own[256];
    int n = 0;
    const struct snap_proc *p = &procs[index];
    for (int at = 0; at < p->cmdline_len && n < 255; at += (int)strlen(p->cmdline + at) + 1) own[n++] = (char *)p->cmdline + at;
    if (!n) own[n++] = (char *)p->comm;
    own[n] = NULL;
    execv(self_path, own);
    die("exec %s: %s", self_path, strerror(errno));
  }
  fprintf(stderr, "usage: ddsnap dump <dir> [--kill | --commit-stdin] [--root <pid>] (<pid>... | --session [--exclude <pid>]...) | ddsnap info <dir> | ddsnap restore <dir>\n");
  return 2;
}
