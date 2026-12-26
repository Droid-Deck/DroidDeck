#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define MAX_HANDLES 4096
#define HANDLE_BUCKETS 8192
#ifndef F_DUPFD_QUERY
#define F_DUPFD_QUERY 1027
#endif
#define PVR_HANDLE_BIT UINT32_C(0x80000000)

_Static_assert((HANDLE_BUCKETS & (HANDLE_BUCKETS - 1)) == 0, "HANDLE_BUCKETS must be a power of two");
_Static_assert(MAX_HANDLES < UINT16_MAX, "1-based handle slot index must fit in uint16_t");

struct gem_close {
  uint32_t handle;
  uint32_t pad;
};
#define GEM_CLOSE _IOW('d', 0x09, struct gem_close)

struct handle_entry {
  uint32_t handle;
  int dma_fd;
  int drm_fd;
  int owned_drm_fd; /* PowerVR: pin the open file description, not its reusable fd number. */
  int powervr;
};

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static struct handle_entry handle_entries[MAX_HANDLES];
static uint16_t handle_buckets[HANDLE_BUCKETS];
static uint16_t handle_next[MAX_HANDLES];
static uint16_t free_next[MAX_HANDLES];
static uint16_t free_head;
static int high_water;
static unsigned int active_handles;
static uint32_t next_handle = 1;
static uint32_t next_pvr_handle = PVR_HANDLE_BIT;
static dev_t kgsl_dev;
static int kgsl_state;

static inline uint32_t handle_bucket(uint32_t handle) {
  return (handle ^ (handle >> 19)) & (HANDLE_BUCKETS - 1);
}

static int is_kgsl(int fd) {
  struct stat st;
  int state = __atomic_load_n(&kgsl_state, __ATOMIC_ACQUIRE);
  if (state < 0) return 0;
  pthread_mutex_lock(&lock);
  state = __atomic_load_n(&kgsl_state, __ATOMIC_RELAXED);
  if (state == 0) {
    const char *standin = getenv("DD_DRM_STANDIN");
    state = stat("/dev/kgsl-3d0", &st) == 0 || (standin && *standin && stat(standin, &st) == 0) ? 1 : -1;
    if (state > 0) kgsl_dev = st.st_rdev;
    __atomic_store_n(&kgsl_state, state, __ATOMIC_RELEASE);
  }
  dev_t dev = kgsl_dev;
  pthread_mutex_unlock(&lock);
  if (state <= 0 || fstat(fd, &st) != 0 || !S_ISCHR(st.st_mode)) return 0;
  if (st.st_rdev == dev) return 1;
  /* The device's number is given out at boot: a session restored after a restart finds another one. */
  struct stat node;
  const char *standin = getenv("DD_DRM_STANDIN");
  if ((stat("/dev/kgsl-3d0", &node) != 0 && !(standin && *standin && stat(standin, &node) == 0)) || node.st_rdev != st.st_rdev) return 0;
  pthread_mutex_lock(&lock);
  kgsl_dev = node.st_rdev;
  pthread_mutex_unlock(&lock);
  return 1;
}

/* Keep the opt-in separate from GPU detection: manual ICDs must retain native DRM behavior. */
struct dd_drm_version {
  int major, minor, patch;
  size_t name_len;
  char *name;
  size_t date_len;
  char *date;
  size_t desc_len;
  char *desc;
};
#define DD_DRM_VERSION _IOWR('d', 0x00, struct dd_drm_version)

static int is_powervr(int fd) {
  const char *enabled = getenv("DD_POWERVR_DRM_HANDLES");
  if (!enabled || strcmp(enabled, "1")) return 0;
  const char *path = getenv("DD_POWERVR_RENDER_NODE");
  if (!path || !*path) return 0;
  struct stat node, candidate;
  if (stat(path, &node) || fstat(fd, &candidate) ||
      !S_ISCHR(candidate.st_mode) || !S_ISCHR(node.st_mode) ||
      candidate.st_rdev != node.st_rdev) return 0;
  char name[16] = {0};
  struct dd_drm_version version = {.name_len = sizeof(name) - 1, .name = name};
  /* Bypass the preload's ioctl dispatcher to avoid recursively entering this hook. */
  return syscall(SYS_ioctl, fd, DD_DRM_VERSION, &version) == 0 &&
      version.name_len == 3 && !memcmp(name, "pvr", 3);
}

static void *real(const char *name) {
  void *fn = dlsym(RTLD_NEXT, name);
  if (!fn) {
    errno = ENOSYS;
  }
  return fn;
}

static int same_by_flock(int a, int b) {
  struct stat sa, sb;
  if (fstat(a, &sa) || fstat(b, &sb) || sa.st_dev != sb.st_dev || sa.st_ino != sb.st_ino ||
      flock(a, LOCK_EX | LOCK_NB)) {
    return 0;
  }
  int same = flock(b, LOCK_EX | LOCK_NB) == 0;
  flock(a, LOCK_UN);
  return same;
}

static int same_file_description(int a, int b) {
  if (a == b) {
    return 1;
  }
  int saved_errno = errno;
  int ret = -1;
#ifdef SYS_kcmp
  static int kcmp_missing;
  if (!kcmp_missing) {
    long k = syscall(SYS_kcmp, getpid(), getpid(), 0, a, b);
    if (k >= 0) {
      ret = k == 0;
    } else if (errno == ENOSYS || errno == EPERM) {
      kcmp_missing = 1;
    } else {
      ret = 0;
    }
  }
#endif
  if (ret < 0) {
    const char *standin = getenv("DD_DRM_STANDIN");
    ret = standin && *standin ? same_by_flock(a, b) : 0;
  }
  errno = saved_errno;
  return ret;
}

/*
 * Android kernels before 6.10 have no F_DUPFD_QUERY, while the app seccomp policy blocks kcmp.
 * F_SETOWN_EX updates the open file description, so a duplicate observes a temporary owner marker
 * and an independent open of the same render node does not. Restore the original owner before
 * returning; no signal is armed because these DRM descriptors do not have O_ASYNC set.
 */
static int same_owner_description(int owned, int fd) {
  struct f_owner_ex original_owned, original_fd, observed;
  if (fcntl(owned, F_GETOWN_EX, &original_owned) < 0 ||
      fcntl(fd, F_GETOWN_EX, &original_fd) < 0) {
    return -1;
  }
  const struct f_owner_ex candidates[] = {
      {.type = F_OWNER_TID, .pid = getpid()},
      {.type = F_OWNER_PID, .pid = getpid()},
      {.type = F_OWNER_PGRP, .pid = getpgrp()},
  };
  const struct f_owner_ex *marker = NULL;
  for (size_t i = 0; i < sizeof(candidates) / sizeof(candidates[0]); i++) {
    if (candidates[i].type != original_fd.type || candidates[i].pid != original_fd.pid) {
      marker = &candidates[i];
      break;
    }
  }
  if (!marker || fcntl(owned, F_SETOWN_EX, marker) < 0) return -1;
  int observed_result = fcntl(fd, F_GETOWN_EX, &observed);
  int observed_errno = errno;
  int restore_result = fcntl(owned, F_SETOWN_EX, &original_owned);
  int restore_errno = errno;
  if (restore_result < 0) {
    errno = restore_errno;
    return -1;
  }
  if (observed_result < 0) {
    errno = observed_errno;
    return -1;
  }
  return observed.type == marker->type && observed.pid == marker->pid;
}

static int same_owned_description(int owned, int fd) {
  int saved_errno = errno;
  int result = fcntl(owned, F_DUPFD_QUERY, fd);
  if (result >= 0) {
    errno = saved_errno;
    return result == 1;
  }
#ifdef SYS_kcmp
  long compared = syscall(SYS_kcmp, getpid(), getpid(), 0 /* KCMP_FILE */, owned, fd);
  if (compared >= 0) {
    errno = saved_errno;
    return compared == 0;
  }
#endif
  int owner_match = same_owner_description(owned, fd);
  errno = saved_errno;
  return owner_match == 1;
}

static int find_handle_locked(int fd, uint32_t handle) {
  if (handle == 0 || active_handles == 0) {
    return -1;
  }
  for (uint16_t cur = handle_buckets[handle_bucket(handle)]; cur; cur = handle_next[cur - 1]) {
    int i = (int)(cur - 1);
    if (handle_entries[i].handle == handle &&
        (handle_entries[i].powervr
          ? same_owned_description(handle_entries[i].owned_drm_fd, fd)
          : same_file_description(handle_entries[i].drm_fd, fd))) {
      return i;
    }
  }
  return -1;
}

static int handle_in_use_locked(uint32_t candidate) {
  for (uint16_t cur = handle_buckets[handle_bucket(candidate)]; cur; cur = handle_next[cur - 1]) {
    if (handle_entries[cur - 1].handle == candidate) {
      return 1;
    }
  }
  return 0;
}

static int alloc_slot_locked(void) {
  if (free_head) {
    int slot = (int)(free_head - 1);
    free_head = free_next[slot];
    free_next[slot] = 0;
    return slot;
  }
  if (high_water < MAX_HANDLES) {
    return high_water++;
  }
  return -1;
}

static uint32_t alloc_handle_locked(int powervr) {
  for (int tries = 0; tries <= MAX_HANDLES; tries++) {
    uint32_t candidate;
    if (powervr) {
      candidate = next_pvr_handle++;
      if (!(next_pvr_handle & PVR_HANDLE_BIT)) next_pvr_handle = PVR_HANDLE_BIT;
    } else {
      candidate = next_handle++;
      if (next_handle == PVR_HANDLE_BIT) next_handle = 1;
    }
    if (candidate == 0) {
      continue;
    }
    if (!handle_in_use_locked(candidate)) {
      return candidate;
    }
  }
  return 0;
}

int drmPrimeFDToHandle(int fd, int prime_fd, uint32_t *handle) {
  int kgsl = is_kgsl(fd);
  int powervr = !kgsl && is_powervr(fd);
  if (!kgsl) {
    int (*fn)(int, int, uint32_t *) = (int (*)(int, int, uint32_t *)) real("drmPrimeFDToHandle");
    if (!fn) return -ENOSYS;
    int result = fn(fd, prime_fd, handle);
    if (!result || !powervr || errno != EINVAL) return result;
  }
  if (!handle) { errno = EINVAL; return -EINVAL; }
  int owner = -1;
  if (powervr) {
    owner = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (owner < 0) return -errno;
    /* The old-kernel owner probe mutates shared OFD state briefly; serialize it with lookups. */
    pthread_mutex_lock(&lock);
    int owner_matches = same_owned_description(owner, fd);
    pthread_mutex_unlock(&lock);
    if (!owner_matches) {
      close(owner);
      errno = EOPNOTSUPP;
      return -EOPNOTSUPP;
    }
  }
  int dup_fd = fcntl(prime_fd, F_DUPFD_CLOEXEC, 0);
  if (dup_fd < 0) {
    int error = errno;
    if (owner >= 0) close(owner);
    errno = error;
    return -error;
  }
  int ret = -ENOMEM;
  pthread_mutex_lock(&lock);
  int slot = alloc_slot_locked();
  if (slot >= 0) {
    uint32_t token = alloc_handle_locked(powervr);
    if (token) {
      uint32_t bucket = handle_bucket(token);
      handle_entries[slot].handle = token;
      handle_entries[slot].dma_fd = dup_fd;
      handle_entries[slot].drm_fd = fd;
      handle_entries[slot].owned_drm_fd = owner;
      handle_entries[slot].powervr = powervr;
      handle_next[slot] = handle_buckets[bucket];
      handle_buckets[bucket] = (uint16_t)(slot + 1);
      __atomic_store_n(&active_handles, active_handles + 1, __ATOMIC_RELEASE);
      *handle = token;
      ret = 0;
    } else {
      free_next[slot] = free_head;
      free_head = (uint16_t)(slot + 1);
    }
  }
  pthread_mutex_unlock(&lock);
  if (ret) {
    close(dup_fd);
    if (owner >= 0) close(owner);
    errno = -ret;
  }
  return ret;
}

int drmPrimeHandleToFD(int fd, uint32_t handle, uint32_t flags, int *prime_fd) {
  int kgsl = is_kgsl(fd);
  int ret = -EINVAL;
  int index = -1;
  if (handle != 0 && __atomic_load_n(&active_handles, __ATOMIC_ACQUIRE) != 0) {
    pthread_mutex_lock(&lock);
    index = find_handle_locked(fd, handle);
    if (index >= 0) {
      if (!prime_fd || (handle_entries[index].powervr && (flags & ~(O_CLOEXEC | O_RDWR)))) {
        errno = EINVAL;
      } else {
        int command = handle_entries[index].powervr && !(flags & O_CLOEXEC) ? F_DUPFD : F_DUPFD_CLOEXEC;
        *prime_fd = fcntl(handle_entries[index].dma_fd, command, 0);
        ret = *prime_fd < 0 ? -errno : 0;
      }
    }
    pthread_mutex_unlock(&lock);
  }
  if (index >= 0 || kgsl) return ret;
  /* Unknown handles (including real PowerVR GEM handles) retain kernel semantics. */
  int (*fn)(int, uint32_t, uint32_t, int *) =
      (int (*)(int, uint32_t, uint32_t, int *)) real("drmPrimeHandleToFD");
  return fn ? fn(fd, handle, flags, prime_fd) : -ENOSYS;
}

static int release_handle(int fd, uint32_t handle) {
  if (handle == 0 || __atomic_load_n(&active_handles, __ATOMIC_ACQUIRE) == 0) {
    return 0;
  }
  int found = 0;
  pthread_mutex_lock(&lock);
  uint16_t *prev = &handle_buckets[handle_bucket(handle)];
  while (*prev) {
    int i = (int)(*prev - 1);
    if (handle_entries[i].handle == handle &&
        (handle_entries[i].powervr
          ? same_owned_description(handle_entries[i].owned_drm_fd, fd)
          : same_file_description(handle_entries[i].drm_fd, fd))) {
      *prev = handle_next[i];
      handle_next[i] = 0;
      close(handle_entries[i].dma_fd);
      if (handle_entries[i].powervr) close(handle_entries[i].owned_drm_fd);
      handle_entries[i] = (struct handle_entry){0};
      free_next[i] = free_head;
      free_head = (uint16_t)(i + 1);
      __atomic_store_n(&active_handles, active_handles - 1, __ATOMIC_RELEASE);
      found = 1;
      break;
    }
    prev = &handle_next[i];
  }
  pthread_mutex_unlock(&lock);
  return found;
}

int drmCloseBufferHandle(int fd, uint32_t handle) {
  if (release_handle(fd, handle)) return 0;
  if (is_kgsl(fd)) { errno = EINVAL; return -EINVAL; }
  int (*fn)(int, uint32_t) = (int (*)(int, uint32_t)) real("drmCloseBufferHandle");
  return fn ? fn(fd, handle) : -ENOSYS;
}

__attribute__((visibility("hidden"))) int dd_drm_gem_close(int fd, unsigned long request, void *arg, int *rc) {
  if (request != GEM_CLOSE || !arg) {
    return 0;
  }
  if (release_handle(fd, ((struct gem_close *) arg)->handle)) {
    *rc = 0;
  } else if (is_kgsl(fd)) {
    errno = EINVAL;
    *rc = -1;
  } else {
    return 0;
  }
  return 1;
}

static void drm_lock_before_fork(void) { pthread_mutex_lock(&lock); }
static void drm_unlock_after_fork(void) { pthread_mutex_unlock(&lock); }
static void drm_reset_after_fork(void) { pthread_mutex_init(&lock, NULL); }

__attribute__((constructor)) static void install_drm_fork_handlers(void) {
  pthread_atfork(drm_lock_before_fork, drm_unlock_after_fork, drm_reset_after_fork);
}
