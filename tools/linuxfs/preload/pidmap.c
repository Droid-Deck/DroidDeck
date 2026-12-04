// Processes restored from a session snapshot keep their old pids and tids. The kernel cannot hand them out
// again, so the libc calls that carry a pid translate between the old ("virtual") ids and the real ones
// through a table the restore writes. Ids that are not in the table stand for themselves, so processes
// started after a restore see their real ids; one whose real id is someone's old id gets a fresh one.
// glibc's own raw calls keep using real ids, and each thread's tid word in glibc holds its real tid.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__aarch64__)

#define PM_MAGIC 0x70616d6469706464ULL  // "ddpidmap"
#define PM_ENTRIES 16384
#define PM_FRESH_BASE 0x400000
#ifndef PM_PATH
#define PM_PATH "/tmp/.dd-pidmap"
#endif

struct pm_entry {
  int32_t virt, real;
};

struct pm_table {
  uint64_t magic;
  int32_t count;
  int32_t fresh;
  struct pm_entry e[PM_ENTRIES];
};

static struct pm_table *pm;

static long pm_raw(long n, long a, long b, long c, long d, long e, long f) {
  register long x8 __asm__("x8") = n;
  register long x0 __asm__("x0") = a;
  register long x1 __asm__("x1") = b;
  register long x2 __asm__("x2") = c;
  register long x3 __asm__("x3") = d;
  register long x4 __asm__("x4") = e;
  register long x5 __asm__("x5") = f;
  __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
  return x0;
}

#define RAW(n, a, b, c, d, e, f, ...) pm_raw((long)(n), (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))
#define SYS(...) RAW(__VA_ARGS__, 0, 0, 0, 0, 0, 0)

static long pm_ret(long r) {
  if ((unsigned long)r > -4096UL) {
    errno = (int)-r;
    return -1;
  }
  return r;
}

static int32_t pm_to_real(int32_t v) {
  if (!pm || v <= 0) return v;
  int32_t n = __atomic_load_n(&pm->count, __ATOMIC_ACQUIRE);
  if (n > PM_ENTRIES) n = PM_ENTRIES;
  for (int32_t i = 0; i < n; i++)
    if (__atomic_load_n(&pm->e[i].virt, __ATOMIC_ACQUIRE) == v) return pm->e[i].real;
  return v;
}

static int pm_is_virtual(int32_t id) {
  int32_t n = __atomic_load_n(&pm->count, __ATOMIC_ACQUIRE);
  if (n > PM_ENTRIES) n = PM_ENTRIES;
  for (int32_t i = 0; i < n; i++)
    if (__atomic_load_n(&pm->e[i].virt, __ATOMIC_ACQUIRE) == id) return 1;
  return 0;
}

static int32_t pm_to_virtual(int32_t r) {
  if (!pm || r <= 0) return r;
  int32_t n = __atomic_load_n(&pm->count, __ATOMIC_ACQUIRE);
  if (n > PM_ENTRIES) n = PM_ENTRIES;
  for (int32_t i = 0; i < n; i++)
    if (pm->e[i].real == r && __atomic_load_n(&pm->e[i].virt, __ATOMIC_ACQUIRE)) return pm->e[i].virt;
  if (!pm_is_virtual(r)) return r;
  int32_t i = __atomic_fetch_add(&pm->count, 1, __ATOMIC_ACQ_REL);
  if (i >= PM_ENTRIES) return r;
  int32_t v = PM_FRESH_BASE + __atomic_fetch_add(&pm->fresh, 1, __ATOMIC_ACQ_REL);
  pm->e[i].real = r;
  __atomic_store_n(&pm->e[i].virt, v, __ATOMIC_RELEASE);
  return v;
}

static long pm_pid_arg(long pid) {
  if (pid > 0) return pm_to_real((int32_t)pid);
  if (pid < -1) return -(long)pm_to_real((int32_t)-pid);
  return pid;
}

static long pm_waited(long r, int *status) {
  (void)status;
  return r > 0 ? pm_to_virtual((int32_t)r) : r;
}

/* ------------------------------------------------- the interposed calls */

pid_t getpid(void) { return pm_to_virtual((int32_t)SYS(SYS_getpid)); }
pid_t gettid(void) { return pm_to_virtual((int32_t)SYS(SYS_gettid)); }
pid_t getppid(void) { return pm_to_virtual((int32_t)SYS(SYS_getppid)); }
int kill(pid_t pid, int sig) { return (int)pm_ret(SYS(SYS_kill, pm_pid_arg(pid), sig)); }
int killpg(pid_t pgrp, int sig) { return kill(-pgrp, sig); }
int tgkill(pid_t tgid, pid_t tid, int sig) { return (int)pm_ret(SYS(SYS_tgkill, pm_to_real(tgid), pm_to_real(tid), sig)); }

int sigqueue(pid_t pid, int sig, const union sigval value) {
  siginfo_t info;
  memset(&info, 0, sizeof(info));
  info.si_signo = sig;
  info.si_code = SI_QUEUE;
  info.si_pid = (pid_t)SYS(SYS_getpid);
  info.si_uid = getuid();
  info.si_value = value;
  return (int)pm_ret(SYS(SYS_rt_sigqueueinfo, pm_pid_arg(pid), sig, &info));
}

pid_t wait4(pid_t pid, int *status, int options, struct rusage *usage) {
  long r = pm_ret(SYS(SYS_wait4, pm_pid_arg(pid), status, options, usage));
  return (pid_t)pm_waited(r, status);
}
pid_t waitpid(pid_t pid, int *status, int options) { return wait4(pid, status, options, NULL); }
pid_t wait(int *status) { return wait4(-1, status, 0, NULL); }
pid_t wait3(int *status, int options, struct rusage *usage) { return wait4(-1, status, options, usage); }

int waitid(idtype_t idtype, id_t id, siginfo_t *info, int options) {
  long real = (idtype == P_PID || idtype == P_PGID) ? pm_to_real((int32_t)id) : (long)id;
  long r = pm_ret(SYS(SYS_waitid, idtype, real, info, options, 0));
  if (r == 0 && info && info->si_pid > 0) info->si_pid = pm_to_virtual(info->si_pid);
  return (int)r;
}

pid_t getpgid(pid_t pid) {
  long r = pm_ret(SYS(SYS_getpgid, pm_pid_arg(pid)));
  return r > 0 ? pm_to_virtual((int32_t)r) : (pid_t)r;
}
pid_t getpgrp(void) { return getpgid(0); }
pid_t getsid(pid_t pid) {
  long r = pm_ret(SYS(SYS_getsid, pm_pid_arg(pid)));
  return r > 0 ? pm_to_virtual((int32_t)r) : (pid_t)r;
}
int setpgid(pid_t pid, pid_t pgid) { return (int)pm_ret(SYS(SYS_setpgid, pm_pid_arg(pid), pm_pid_arg(pgid))); }

int sched_setaffinity(pid_t pid, size_t size, const cpu_set_t *set) {
  return (int)pm_ret(SYS(SYS_sched_setaffinity, pm_pid_arg(pid), size, set));
}
int sched_getaffinity(pid_t pid, size_t size, cpu_set_t *set) {
  long r = pm_ret(SYS(SYS_sched_getaffinity, pm_pid_arg(pid), size, set));
  if (r > 0 && (size_t)r < size) memset((char *)set + r, 0, size - (size_t)r);
  return r < 0 ? -1 : 0;
}
int sched_setscheduler(pid_t pid, int policy, const struct sched_param *param) {
  return (int)pm_ret(SYS(SYS_sched_setscheduler, pm_pid_arg(pid), policy, param));
}
int sched_getscheduler(pid_t pid) { return (int)pm_ret(SYS(SYS_sched_getscheduler, pm_pid_arg(pid))); }
int sched_setparam(pid_t pid, const struct sched_param *param) {
  return (int)pm_ret(SYS(SYS_sched_setparam, pm_pid_arg(pid), param));
}
int sched_getparam(pid_t pid, struct sched_param *param) {
  return (int)pm_ret(SYS(SYS_sched_getparam, pm_pid_arg(pid), param));
}
int setpriority(__priority_which_t which, id_t who, int prio) {
  long w = which == PRIO_PROCESS ? pm_pid_arg((long)who) : (long)who;
  return (int)pm_ret(SYS(SYS_setpriority, which, w, prio));
}
int getpriority(__priority_which_t which, id_t who) {
  long w = which == PRIO_PROCESS ? pm_pid_arg((long)who) : (long)who;
  long r = SYS(SYS_getpriority, which, w);
  if ((unsigned long)r > -4096UL) return (int)pm_ret(r);
  return 20 - (int)r;  // the kernel returns 20 - nice
}
int prlimit(pid_t pid, __rlimit_resource_t resource, const struct rlimit *new, struct rlimit *old) {
  return (int)pm_ret(SYS(SYS_prlimit64, pm_pid_arg(pid), resource, new, old));
}
int prlimit64(pid_t pid, __rlimit_resource_t resource, const struct rlimit64 *new, struct rlimit64 *old) {
  return (int)pm_ret(SYS(SYS_prlimit64, pm_pid_arg(pid), resource, new, old));
}
int pidfd_open(pid_t pid, unsigned int flags) { return (int)pm_ret(SYS(SYS_pidfd_open, pm_pid_arg(pid), flags)); }

// syscall() with a pid-carrying number, from the preload's own syscall() override.
int dd_pid_syscall(long number, const long *args, long *ret) __attribute__((visibility("hidden")));
int dd_pid_syscall(long number, const long *args, long *ret) {
  if (!pm) return 0;
  switch (number) {
    case SYS_getpid:
      *ret = getpid();
      return 1;
    case SYS_gettid:
      *ret = gettid();
      return 1;
    case SYS_getppid:
      *ret = getppid();
      return 1;
    case SYS_kill:
      *ret = kill((pid_t)args[0], (int)args[1]);
      return 1;
    case SYS_tgkill:
      *ret = tgkill((pid_t)args[0], (pid_t)args[1], (int)args[2]);
      return 1;
    case SYS_tkill:
      *ret = pm_ret(SYS(SYS_tkill, pm_to_real((int32_t)args[0]), args[1]));
      return 1;
    case SYS_rt_sigqueueinfo:
      *ret = pm_ret(SYS(SYS_rt_sigqueueinfo, pm_pid_arg(args[0]), args[1], args[2]));
      return 1;
    case SYS_rt_tgsigqueueinfo:
      *ret = pm_ret(SYS(SYS_rt_tgsigqueueinfo, pm_to_real((int32_t)args[0]), pm_to_real((int32_t)args[1]), args[2], args[3]));
      return 1;
    case SYS_wait4:
      *ret = wait4((pid_t)args[0], (int *)args[1], (int)args[2], (struct rusage *)args[3]);
      return 1;
    case SYS_waitid:
      *ret = waitid((idtype_t)args[0], (id_t)args[1], (siginfo_t *)args[2], (int)args[3]);
      return 1;
    case SYS_pidfd_open:
      *ret = pidfd_open((pid_t)args[0], (unsigned)args[1]);
      return 1;
    case SYS_sched_setaffinity:
    case SYS_sched_getaffinity:
    case SYS_sched_setscheduler:
    case SYS_sched_getscheduler:
    case SYS_sched_setparam:
    case SYS_sched_getparam:
    case SYS_prlimit64:
      *ret = pm_ret(pm_raw(number, pm_pid_arg(args[0]), args[1], args[2], args[3], args[4], args[5]));
      return 1;
  }
  return 0;
}

static int pm_map(int fd) {
  long p = SYS(SYS_mmap, 0, sizeof(struct pm_table), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if ((unsigned long)p > -4096UL) return -1;
  if (((struct pm_table *)p)->magic != PM_MAGIC) {
    SYS(SYS_munmap, p, sizeof(struct pm_table));
    return -1;
  }
  pm = (struct pm_table *)p;
  return 0;
}

// Called by the snapshot restore in each restored process before its threads start. Raw calls only:
// the restore has already closed the descriptors the rest of the preload relies on.
int dd_pidmap_arm(int fd) __attribute__((visibility("default")));
int dd_pidmap_arm(int fd) { return pm_map(fd); }

// A process started after a restore maps the same table.
__attribute__((constructor)) static void pm_init(void) {
  char path[256];
  const char *root = getenv("DDNATV_ROOT");
  size_t r = root && root[0] == '/' ? strlen(root) : 0;
  while (r > 1 && root[r - 1] == '/') r--;
  if (r + sizeof(PM_PATH) > sizeof(path)) return;
  if (r > 1) memcpy(path, root, r);
  else r = 0;
  memcpy(path + r, PM_PATH, sizeof(PM_PATH));
  long fd = SYS(SYS_openat, AT_FDCWD, path, O_RDWR | O_CLOEXEC, 0);
  if (fd < 0) return;
  pm_map((int)fd);
  SYS(SYS_close, fd);
}

#else  // snapshots are arm64 only

int dd_pid_syscall(long number, const long *args, long *ret) __attribute__((visibility("hidden")));
int dd_pid_syscall(long number, const long *args, long *ret) {
  (void)number;
  (void)args;
  (void)ret;
  return 0;
}

#endif
