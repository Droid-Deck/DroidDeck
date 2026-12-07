#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

#if defined(__aarch64__) || defined(NOEXEC_TEST)

#include <linux/futex.h>

static int in_fex(void) {
  static int known = -1;
  if (known < 0) {
    char exe[512];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
    exe[n > 0 ? n : 0] = 0;
    const char *name = strrchr(exe, '/');
    name = name ? name + 1 : exe;
    known = !strcmp(name, "FEX") || !strcmp(name, "FEXInterpreter") || !strcmp(name, "FEXLoader");
  }
  return known;
}

__attribute__((visibility("hidden"))) int dd_noexec_retry(int prot, int flags, int fd) {
  int error = errno;
  struct statvfs vfs;
  int retry = (error == EACCES || error == EPERM) && (prot & PROT_EXEC) && fd >= 0 && !(flags & MAP_ANONYMOUS) &&
              in_fex() && fstatvfs(fd, &vfs) == 0 && (vfs.f_flag & ST_NOEXEC);
  errno = error;
  return retry;
}

static int (*real_mprotect)(void *, size_t, int);
static int (*real_sigaction)(int, const struct sigaction *, struct sigaction *);

struct span {
  uintptr_t lo, hi;
  int prot;
};

#define RECENT_COPIES 64
#define RETRIED_FAULTS 16

static struct {
  _Atomic uintptr_t lo, hi;
} recent[RECENT_COPIES];
static struct {
  atomic_int tid;
  atomic_uint generation;
  _Atomic uintptr_t addr;
} retried[RETRIED_FAULTS];
static atomic_uint copying, generation, retried_next;
static atomic_flag guard_lock = ATOMIC_FLAG_INIT;
static _Atomic uintptr_t guard_owner;
static int guard_depth;
static struct sigaction chained;
static atomic_uint registration;

static void guard_enter(uint64_t *saved) {
  uint64_t all = ~0ULL;
  uintptr_t self = (uintptr_t)pthread_self();
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, &all, saved, sizeof all);
  if (atomic_load(&guard_owner) == self) {
    guard_depth++;
    return;
  }
  while (atomic_flag_test_and_set(&guard_lock)) syscall(SYS_sched_yield);
  atomic_store(&guard_owner, self);
  guard_depth = 1;
}

static void guard_leave(const uint64_t *saved) {
  if (!--guard_depth) {
    atomic_store(&guard_owner, 0);
    atomic_flag_clear(&guard_lock);
  }
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, saved, NULL, sizeof *saved);
}

static unsigned registered(struct sigaction *action) {
  for (;;) {
    unsigned seen = atomic_load(&registration);
    if (!(seen & 1)) {
      *action = chained;
      if (atomic_load(&registration) == seen) return seen;
    }
    syscall(SYS_sched_yield);
  }
}

static void reregister(const struct sigaction *action) {
  for (;;) {
    unsigned seen = atomic_load(&registration);
    if (!(seen & 1) && atomic_compare_exchange_strong(&registration, &seen, seen + 1)) {
      chained = *action;
      atomic_store(&registration, seen + 2);
      return;
    }
    syscall(SYS_sched_yield);
  }
}

static int consume(unsigned seen) {
  uint64_t all = ~0ULL, saved;
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, &all, &saved, sizeof all);
  int claimed = atomic_compare_exchange_strong(&registration, &seen, seen + 1);
  if (claimed) {
    chained.sa_flags &= ~SA_SIGINFO;
    chained.sa_handler = SIG_DFL;
    atomic_store(&registration, seen + 2);
  }
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, &saved, NULL, sizeof saved);
  return claimed;
}

static int copied(unsigned slot, uintptr_t addr) {
  return addr >= atomic_load(&recent[slot].lo) && addr < atomic_load(&recent[slot].hi);
}

static int absorb(uintptr_t addr) {
  unsigned active, slot = 0, now = atomic_load(&generation);
  int waited = 0;
  while ((active = atomic_load(&copying)) && copied(active - 1, addr)) {
    syscall(SYS_futex, &copying, FUTEX_WAIT, active, NULL, NULL, 0);
    waited = 1;
  }
  if (waited) return 1;
  while (slot < RECENT_COPIES && !copied(slot, addr)) slot++;
  if (slot == RECENT_COPIES) return 0;
  int tid = (int)syscall(SYS_gettid);
  for (slot = 0; slot < RETRIED_FAULTS; slot++)
    if (atomic_load(&retried[slot].tid) == tid && atomic_load(&retried[slot].addr) == addr && atomic_load(&retried[slot].generation) == now) {
      atomic_store(&retried[slot].tid, 0);
      return 0;
    }
  slot = atomic_fetch_add(&retried_next, 1) % RETRIED_FAULTS;
  atomic_store(&retried[slot].tid, 0);
  atomic_store(&retried[slot].addr, addr);
  atomic_store(&retried[slot].generation, now);
  atomic_store(&retried[slot].tid, tid);
  return 1;
}

static void on_fault(int sig, siginfo_t *info, void *context) {
  int error = errno;
  int handled = info->si_code == SEGV_ACCERR && absorb((uintptr_t)info->si_addr);
  errno = error;
  if (handled) return;
  struct sigaction action;
  uintptr_t handler;
  int flags, sent = info->si_code <= 0;
  for (;;) {
    unsigned seen = registered(&action);
    flags = action.sa_flags;
    handler = (flags & SA_SIGINFO) ? (uintptr_t)action.sa_sigaction : (uintptr_t)action.sa_handler;
    if (!(flags & SA_RESETHAND) || handler == (uintptr_t)SIG_DFL || handler == (uintptr_t)SIG_IGN || consume(seen)) break;
  }
  if (handler == (uintptr_t)SIG_IGN && sent) return;
  if (handler == (uintptr_t)SIG_DFL || handler == (uintptr_t)SIG_IGN) {
    struct sigaction fallback;
    memset(&fallback, 0, sizeof fallback);
    fallback.sa_handler = SIG_DFL;
    real_sigaction(SIGSEGV, &fallback, NULL);
    if (sent) syscall(SYS_tgkill, getpid(), syscall(SYS_gettid), SIGSEGV);
    errno = error;
    return;
  }
  if (flags & SA_SIGINFO)
    ((void (*)(int, siginfo_t *, void *))handler)(sig, info, context);
  else
    ((void (*)(int))handler)(sig);
}

static int guarding(void) {
  struct sigaction current;
  return !real_sigaction(SIGSEGV, NULL, &current) && (current.sa_flags & SA_SIGINFO) && current.sa_sigaction == on_fault;
}

static int guard(const struct sigaction *next) {
  struct sigaction mine = *next;
  mine.sa_sigaction = on_fault;
  mine.sa_flags = (next->sa_flags | SA_SIGINFO) & ~SA_RESETHAND;
  struct sigaction before;
  registered(&before);
  reregister(next);
  if (!real_sigaction(SIGSEGV, &mine, NULL)) return 0;
  reregister(&before);
  return -1;
}

static int held(int prot, int guarded) {
  return guarded ? (prot | PROT_READ) & ~PROT_WRITE : prot | PROT_READ;
}

static size_t private_range(uintptr_t start, uintptr_t end, struct span *spans, size_t cap) {
  char buf[4096];
  size_t used = 0, count = 0;
  uintptr_t covered = start;
  int file_backed = 0;
  int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
  if (fd < 0) return 0;
  for (;;) {
    if (used >= sizeof buf - 1) used = 0;
    ssize_t n = read(fd, buf + used, sizeof buf - 1 - used);
    if (n <= 0) break;
    used += (size_t)n;
    buf[used] = 0;
    char *line = buf, *nl;
    while ((nl = strchr(line, '\n'))) {
      *nl = 0;
      char *p = line;
      uintptr_t lo = strtoull(p, &p, 16), hi = strtoull(p + 1, &p, 16);
      char perms[5] = {0};
      int inode = 0;
      if (*p == ' ') {
        memcpy(perms, p + 1, 4);
        char *field = p + 5;
        strtoull(field, &field, 16);
        inode = *field && (field = strchr(field + 1, ' ')) && strtoull(field, NULL, 10);
      }
      line = nl + 1;
      if (hi <= covered || lo >= end) continue;
      if (lo > covered || perms[3] != 'p' || count == cap) {
        close(fd);
        return 0;
      }
      spans[count].lo = covered;
      spans[count].hi = hi < end ? hi : end;
      file_backed |= inode;
      spans[count].prot = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0) | (perms[2] == 'x' ? PROT_EXEC : 0);
      covered = spans[count++].hi;
      if (covered >= end) {
        close(fd);
        return file_backed ? count : 0;
      }
    }
    used = strlen(line);
    memmove(buf, line, used);
  }
  close(fd);
  return 0;
}

static void restore(const struct span *spans, size_t count, int guarded) {
  for (size_t i = 0; i < count; i++)
    if (held(spans[i].prot, guarded) != spans[i].prot) real_mprotect((void *)spans[i].lo, spans[i].hi - spans[i].lo, spans[i].prot);
}

static int replace(void *addr, size_t size, int prot, const struct span *spans, size_t count, int guarded) {
  size_t opened = 0;
  int fd = memfd_create("noexec-image", MFD_CLOEXEC);
  if (fd < 0) return -1;
  if (ftruncate(fd, (off_t)size)) {
    close(fd);
    return -1;
  }
  void *copy = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (copy == MAP_FAILED) {
    close(fd);
    return -1;
  }
  while (opened < count && (held(spans[opened].prot, guarded) == spans[opened].prot ||
                            !real_mprotect((void *)spans[opened].lo, spans[opened].hi - spans[opened].lo, held(spans[opened].prot, guarded))))
    opened++;
  struct iovec local = {copy, size}, remote = {addr, size};
  if (opened < count || process_vm_readv(getpid(), &local, 1, &remote, 1, 0) != (ssize_t)size || real_mprotect(copy, size, prot)) {
    restore(spans, opened, guarded);
    munmap(copy, size);
    close(fd);
    return -1;
  }
  int result = mmap(addr, size, prot, MAP_PRIVATE | MAP_FIXED, fd, 0) == addr ? 0 : -1;
  if (result) restore(spans, count, guarded);
  munmap(copy, size);
  close(fd);
  return result;
}

static int copy_to_anonymous(void *addr, size_t len, int prot) {
  uintptr_t page = (uintptr_t)sysconf(_SC_PAGESIZE);
  uintptr_t start = (uintptr_t)addr, end = (start + len + page - 1) & ~(page - 1);
  struct span spans[64];
  struct sigaction current;
  size_t count = 0;
  uint64_t saved;
  if (start & (page - 1) || end <= start) return -1;
  guard_enter(&saved);
  if (!(count = private_range(start, end, spans, sizeof spans / sizeof *spans))) {
    guard_leave(&saved);
    return -1;
  }
  int guarded = guarding() || (!real_sigaction(SIGSEGV, NULL, &current) && !guard(&current));
  unsigned slot = atomic_fetch_add(&generation, 1) % RECENT_COPIES;
  if (guarded) {
    atomic_store(&recent[slot].hi, 0);
    atomic_store(&recent[slot].lo, start);
    atomic_store(&recent[slot].hi, end);
    atomic_store(&copying, slot + 1);
  }
  int result = replace(addr, end - start, prot, spans, count, guarded);
  if (guarded) {
    atomic_store(&copying, 0);
    syscall(SYS_futex, &copying, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);
  }
  guard_leave(&saved);
  return result;
}

static uint64_t fork_saved;

static void fork_prepare(void) {
  uint64_t saved;
  guard_enter(&saved);
  fork_saved = saved;
}

static void fork_done(void) {
  uint64_t saved = fork_saved;
  guard_leave(&saved);
}

__attribute__((constructor)) static void noexec_init(void) {
  static atomic_flag registered = ATOMIC_FLAG_INIT;
  if (!atomic_flag_test_and_set(&registered)) pthread_atfork(fork_prepare, fork_done, fork_done);
  real_mprotect = (int (*)(void *, size_t, int))dlsym(RTLD_NEXT, "mprotect");
  real_sigaction = (int (*)(int, const struct sigaction *, struct sigaction *))dlsym(RTLD_NEXT, "sigaction");
}

__attribute__((visibility("hidden"))) int dd_fault_sigaction(const struct sigaction *act, struct sigaction *old) {
  if (!real_sigaction) noexec_init();
  uint64_t saved;
  guard_enter(&saved);
  int result;
  if (!guarding()) {
    result = real_sigaction(SIGSEGV, act, old);
  } else {
    struct sigaction previous;
    registered(&previous);
    result = act ? guard(act) : 0;
    if (!result && old) *old = previous;
  }
  guard_leave(&saved);
  return result;
}

int mprotect(void *addr, size_t len, int prot) {
  if (!real_mprotect) noexec_init();
  int result = real_mprotect(addr, len, prot);
  if (result && errno == EACCES && (prot & PROT_EXEC)) {
    result = in_fex() ? real_mprotect(addr, len, prot & ~PROT_EXEC) : copy_to_anonymous(addr, len, prot);
    if (result) errno = EACCES;
  }
  return result;
}

#else

__attribute__((visibility("hidden"))) int dd_noexec_retry(int prot, int flags, int fd) {
  (void)prot, (void)flags, (void)fd;
  return 0;
}

__attribute__((visibility("hidden"))) int dd_fault_sigaction(const struct sigaction *act, struct sigaction *old) {
  static int (*real)(int, const struct sigaction *, struct sigaction *);
  if (!real) real = (int (*)(int, const struct sigaction *, struct sigaction *))dlsym(RTLD_NEXT, "sigaction");
  return real(SIGSEGV, act, old);
}

#endif
