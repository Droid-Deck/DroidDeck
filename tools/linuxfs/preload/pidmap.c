// Processes restored from a session snapshot keep their old pids and tids. The kernel cannot hand them out
// again, so the libc calls that carry a pid translate between the old ("virtual") ids and the real ones
// through a table the restore writes. Ids that are not in the table stand for themselves, so processes
// started after a restore see their real ids; one whose real id is someone's old id gets a fresh one.
// glibc's own raw calls keep using real ids, and each thread's tid word in glibc holds its real tid.
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__aarch64__)

#include "pidmap.h"
#ifndef PM_PATH
#define PM_PATH "/tmp/.dd-pidmap"
#endif

static struct pm_table *pm;
static int pm_has_starts;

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
  // A variadic syscall can pass a negative pid_t in the low 32 bits with zeroes above it.
  pid = (int32_t)pid;
  if (pid > 0) return pm_to_real((int32_t)pid);
  if (pid < -1 && pid != INT32_MIN) return -(long)pm_to_real((int32_t)-pid);
  return pid;
}

static long pm_waited(long r, int *status) {
  (void)status;
  return r > 0 ? pm_to_virtual((int32_t)r) : r;
}

/* ------------------------------------------------- parked cores */

#ifndef PM_ONLINE
#define PM_ONLINE "/sys/devices/system/cpu/online"
#endif

static void pm_cpu_list(const char *path, const char *field, cpu_set_t *cpus) {
  char text[8192];
  long have = 0, n;
  CPU_ZERO(cpus);
  const int fd = (int)SYS(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return;
  while (have < (long)sizeof(text) - 1 &&
         ((n = SYS(SYS_read, fd, text + have, sizeof(text) - 1 - (size_t)have)) > 0 || n == -EINTR))
    if (n > 0) have += n;
  SYS(SYS_close, fd);
  text[have] = 0;
  const char *at = field ? strstr(text, field) : text;
  if (!at) return;
  if (field) at += strlen(field);
  while (*at == ' ' || *at == '\t') at++;
  while (*at >= '0' && *at <= '9') {
    char *end;
    unsigned long first = strtoul(at, &end, 10), last = first;
    if (*end == '-') last = strtoul(end + 1, &end, 10);
    for (; first <= last && first < CPU_SETSIZE; first++) CPU_SET(first, cpus);
    if (*end != ',') return;
    at = end + 1;
  }
}

// The kernel leaves cores Android has parked for the moment out of its answer. Wine's server gives a game's
// first thread that answer back as its cores, and every later thread takes them over: the game would stay
// off the cores that happened to be parked when it started, often the fastest ones.
static void pm_add_parked(long real, size_t size, cpu_set_t *set) {
  char path[48];
  cpu_set_t allowed, online;
  if (real > 0) snprintf(path, sizeof(path), "/proc/%ld/status", real);
  pm_cpu_list(real > 0 ? path : "/proc/thread-self/status", "\nCpus_allowed_list:", &allowed);
  pm_cpu_list(PM_ONLINE, NULL, &online);
  for (size_t cpu = 0; cpu < CPU_SETSIZE && cpu < size * 8; cpu++)
    if (CPU_ISSET(cpu, &allowed) && CPU_ISSET(cpu, &online)) CPU_SET_S(cpu, size, set);
}

/* ------------------------------------------------- the interposed calls */

// Each call translates its ids and goes on to the next definition, libc's. The calls the native hook
// emulates for programs handed off to app workers (kill, killpg, getppid and the waits) are not here: the
// hook works in the ids programs see, and its own system calls are translated where they reach the
// kernel (dd_pid_translate_syscall).
#define NEXT(name)                                                     \
  static __typeof__(&name) next_##name;                                \
  if (!next_##name) next_##name = (__typeof__(&name))dlsym(RTLD_NEXT, #name)

// Nothing else emulates these, and a next definition that calls them again would come back here and
// translate a translated id: straight to the kernel.
pid_t getpid(void) { return pm_to_virtual((int32_t)SYS(SYS_getpid)); }
pid_t gettid(void) { return pm_to_virtual((int32_t)SYS(SYS_gettid)); }
int tgkill(pid_t tgid, pid_t tid, int sig) {
  NEXT(tgkill);
  return next_tgkill(pm_to_real(tgid), pm_to_real(tid), sig);
}
int sigqueue(pid_t pid, int sig, const union sigval value) {
  NEXT(sigqueue);
  return next_sigqueue((pid_t)pm_pid_arg(pid), sig, value);
}

pid_t getpgid(pid_t pid) {
  NEXT(getpgid);
  pid_t r = next_getpgid((pid_t)pm_pid_arg(pid));
  return pm && r > 0 ? pm_to_virtual(r) : r;
}
pid_t getpgrp(void) {
  NEXT(getpgrp);
  pid_t r = next_getpgrp();
  return pm && r > 0 ? pm_to_virtual(r) : r;
}
pid_t getsid(pid_t pid) {
  NEXT(getsid);
  pid_t r = next_getsid((pid_t)pm_pid_arg(pid));
  return pm && r > 0 ? pm_to_virtual(r) : r;
}
int setpgid(pid_t pid, pid_t pgid) {
  NEXT(setpgid);
  return next_setpgid((pid_t)pm_pid_arg(pid), (pid_t)pm_pid_arg(pgid));
}

int sched_setaffinity(pid_t pid, size_t size, const cpu_set_t *set) {
  NEXT(sched_setaffinity);
  return next_sched_setaffinity((pid_t)pm_pid_arg(pid), size, set);
}
int sched_getaffinity(pid_t pid, size_t size, cpu_set_t *set) {
  NEXT(sched_getaffinity);
  const long real = pm_pid_arg(pid);
  const int r = next_sched_getaffinity((pid_t)real, size, set);
  if (r == 0) pm_add_parked(real, size, set);
  return r;
}
int sched_setscheduler(pid_t pid, int policy, const struct sched_param *param) {
  NEXT(sched_setscheduler);
  return next_sched_setscheduler((pid_t)pm_pid_arg(pid), policy, param);
}
int sched_getscheduler(pid_t pid) {
  NEXT(sched_getscheduler);
  return next_sched_getscheduler((pid_t)pm_pid_arg(pid));
}
int sched_setparam(pid_t pid, const struct sched_param *param) {
  NEXT(sched_setparam);
  return next_sched_setparam((pid_t)pm_pid_arg(pid), param);
}
int sched_getparam(pid_t pid, struct sched_param *param) {
  NEXT(sched_getparam);
  return next_sched_getparam((pid_t)pm_pid_arg(pid), param);
}
int setpriority(__priority_which_t which, id_t who, int prio) {
  NEXT(setpriority);
  return next_setpriority(which, which == PRIO_PROCESS ? (id_t)pm_pid_arg((long)who) : who, prio);
}
int getpriority(__priority_which_t which, id_t who) {
  NEXT(getpriority);
  return next_getpriority(which, which == PRIO_PROCESS ? (id_t)pm_pid_arg((long)who) : who);
}
int prlimit(pid_t pid, __rlimit_resource_t resource, const struct rlimit *new, struct rlimit *old) {
  NEXT(prlimit);
  return next_prlimit((pid_t)pm_pid_arg(pid), resource, new, old);
}
int prlimit64(pid_t pid, __rlimit_resource_t resource, const struct rlimit64 *new, struct rlimit64 *old) {
  NEXT(prlimit64);
  return next_prlimit64((pid_t)pm_pid_arg(pid), resource, new, old);
}
ssize_t process_vm_readv(pid_t pid, const struct iovec *local, unsigned long liovcnt, const struct iovec *remote,
                         unsigned long riovcnt, unsigned long flags) {
  NEXT(process_vm_readv);
  return next_process_vm_readv((pid_t)pm_pid_arg(pid), local, liovcnt, remote, riovcnt, flags);
}

// A pid argument for the kernel, for the preload's other overrides (vmwrite.c).
long dd_pid_arg(long pid) __attribute__((visibility("hidden")));
long dd_pid_arg(long pid) { return pm_pid_arg(pid); }

int pidfd_open(pid_t pid, unsigned int flags) {
  NEXT(pidfd_open);
  return next_pidfd_open((pid_t)pm_pid_arg(pid), flags);
}

// syscall() with a pid-carrying number, from the preload's own syscall() override.
int dd_pid_syscall(long number, const long *args, long *ret) __attribute__((visibility("hidden")));
int dd_pid_syscall(long number, const long *args, long *ret) {
  if (!pm) return 0;
  // A raw syscall() stays raw, translated: the native hook makes these itself, and going through the libc
  // calls above would come back here.
  switch (number) {
    case SYS_getpid:
      *ret = pm_to_virtual((int32_t)SYS(SYS_getpid));
      return 1;
    case SYS_gettid:
      *ret = pm_to_virtual((int32_t)SYS(SYS_gettid));
      return 1;
    case SYS_getppid:
      *ret = pm_to_virtual((int32_t)SYS(SYS_getppid));
      return 1;
    case SYS_kill:
      *ret = pm_ret(SYS(SYS_kill, pm_pid_arg(args[0]), args[1]));
      return 1;
    case SYS_tgkill:
      *ret = pm_ret(SYS(SYS_tgkill, pm_to_real((int32_t)args[0]), pm_to_real((int32_t)args[1]), args[2]));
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
      *ret = pm_waited(pm_ret(SYS(SYS_wait4, pm_pid_arg(args[0]), args[1], args[2], args[3])), (int *)args[1]);
      return 1;
    case SYS_waitid: {
      long id = (args[0] == P_PID || args[0] == P_PGID) ? pm_to_real((int32_t)args[1]) : args[1];
      siginfo_t *info = (siginfo_t *)args[2];
      *ret = pm_ret(SYS(SYS_waitid, args[0], id, info, args[3], args[4]));
      if (*ret == 0 && info && info->si_pid > 0) info->si_pid = pm_to_virtual(info->si_pid);
      return 1;
    }
    case SYS_pidfd_open:
      *ret = pm_ret(SYS(SYS_pidfd_open, pm_pid_arg(args[0]), args[1]));
      return 1;
    case SYS_sched_setaffinity:
    case SYS_sched_getaffinity:
    case SYS_sched_setscheduler:
    case SYS_sched_getscheduler:
    case SYS_sched_setparam:
    case SYS_sched_getparam:
    case SYS_sched_setattr:
    case SYS_sched_getattr:
    case SYS_sched_rr_get_interval:
    case SYS_prlimit64:
    case SYS_process_vm_readv:
    case SYS_process_vm_writev:
    case SYS_get_robust_list:
    case SYS_getpgid:
    case SYS_getsid:
      *ret = pm_ret(pm_raw(number, pm_pid_arg(args[0]), args[1], args[2], args[3], args[4], args[5]));
      return 1;
    case SYS_setpgid:
      *ret = pm_ret(pm_raw(number, pm_pid_arg(args[0]), pm_pid_arg(args[1]), args[2], args[3], args[4], args[5]));
      return 1;
    case SYS_ptrace:
      *ret = pm_ret(pm_raw(number, args[0], pm_pid_arg(args[1]), args[2], args[3], args[4], args[5]));
      return 1;
  }
  return 0;
}

// For the native hook's raw system calls (its call_orig_syscall), which reach the kernel past this
// preload's syscall().
int dd_pid_translate_syscall(long number, const long *args, long *ret) __attribute__((visibility("default")));
int dd_pid_translate_syscall(long number, const long *args, long *ret) { return dd_pid_syscall(number, args, ret); }

// /proc names processes by their real ids. The native hook asks these to show it in old ids, so that a
// program finding its peers there sees the ones it remembers (Steam asks lsof who connects to it).
int dd_pid_translating(void) __attribute__((visibility("default")));
int dd_pid_translating(void) { return pm && __atomic_load_n(&pm->count, __ATOMIC_ACQUIRE) > 0; }
int dd_pid_virtual(int real) __attribute__((visibility("default")));
int dd_pid_virtual(int real) { return pm_to_virtual(real); }
int dd_pid_real(int virt) __attribute__((visibility("default")));
int dd_pid_real(int virt) { return pm_to_real(virt); }
long dd_pid_start(int virt, long live) __attribute__((visibility("default")));
long dd_pid_start(int virt, long live) {
  if (!pm || !pm_has_starts || live <= 0) return live;
  return (long)pm_start_time(pm->starts, virt, pm_to_real(virt), (uint64_t)live);
}

// A /proc listing (of processes, or of a process's threads) entry with its id in old ids.
struct dirent64 *dd_pid_dirent(DIR *d, struct dirent64 *e) __attribute__((visibility("hidden")));
struct dirent64 *dd_pid_dirent(DIR *d, struct dirent64 *e) {
  if (!e || e->d_name[0] < '1' || e->d_name[0] > '9' || !dd_pid_translating()) return e;
  char *end;
  long real = strtol(e->d_name, &end, 10);
  if (*end || real <= 0 || real > INT32_MAX) return e;
  char link[48], dir[64];
  snprintf(link, sizeof(link), "/proc/self/fd/%d", dirfd(d));
  long n = SYS(SYS_readlinkat, AT_FDCWD, link, dir, sizeof(dir) - 1);
  if (n <= 0) return e;
  dir[n] = 0;
  const char *rest = strncmp(dir, "/proc", 5) == 0 ? dir + 5 : NULL;
  if (!rest || (*rest && !(rest[0] == '/' && rest[1] >= '1' && rest[1] <= '9' && strstr(rest, "/task") &&
                           !strcmp(strstr(rest, "/task"), "/task"))))
    return e;
  int32_t v = pm_to_virtual((int32_t)real);
  if (v == real) return e;
  static __thread struct dirent64 shown;
  memcpy(&shown, e, offsetof(struct dirent64, d_name));
  snprintf(shown.d_name, sizeof(shown.d_name), "%d", (int)v);
  shown.d_reclen = sizeof(shown);
  return &shown;
}

static int pm_map(int fd) {
  struct stat st;
  if (SYS(SYS_fstat, fd, &st) || st.st_size < (off_t)offsetof(struct pm_table, starts)) return -1;
  long p = SYS(SYS_mmap, 0, sizeof(struct pm_table), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if ((unsigned long)p > -4096UL) return -1;
  if (((struct pm_table *)p)->magic != PM_MAGIC) {
    SYS(SYS_munmap, p, sizeof(struct pm_table));
    return -1;
  }
  pm_has_starts = st.st_size >= (off_t)sizeof(struct pm_table);
  pm = (struct pm_table *)p;
  return 0;
}

// Called by the snapshot restore in each restored process before its threads start. Raw calls only:
// the restore has already closed the descriptors the rest of the preload relies on.
int dd_pidmap_arm(int fd) __attribute__((visibility("default")));
int dd_pidmap_arm(int fd) { return pm_map(fd); }

// The snapshot tool works with real ids only: one that equals a restored process's old id is still its own.
void dd_pidmap_off(void) __attribute__((visibility("default")));
void dd_pidmap_off(void) { __atomic_store_n(&pm, NULL, __ATOMIC_RELEASE); }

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

long dd_pid_arg(long pid) __attribute__((visibility("hidden")));
long dd_pid_arg(long pid) { return pid; }

int dd_pid_syscall(long number, const long *args, long *ret) __attribute__((visibility("hidden")));
int dd_pid_syscall(long number, const long *args, long *ret) {
  (void)number;
  (void)args;
  (void)ret;
  return 0;
}

struct dirent64 *dd_pid_dirent(DIR *d, struct dirent64 *e) __attribute__((visibility("hidden")));
struct dirent64 *dd_pid_dirent(DIR *d, struct dirent64 *e) {
  (void)d;
  return e;
}

#endif
