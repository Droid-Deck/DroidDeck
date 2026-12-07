#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define PATH_CACHE_SLOTS 256
#define PATH_CACHE_KEY_MAX 512
#define PATH_CACHE_TTL_NS 2000000000LL

enum { KIND_REALPATH, KIND_ACCESS };

struct entry {
  long long stamp;
  unsigned hash;
  int kind;
  int mode;
  int flags;
  char key[PATH_CACHE_KEY_MAX];
  char *value;
};

static struct entry table[PATH_CACHE_SLOTS];
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static void after_fork(void) {
  pthread_mutex_init(&lock, NULL);
  memset(table, 0, sizeof table);
}

__attribute__((constructor)) static void pathcache_init(void) { pthread_atfork(NULL, NULL, after_fork); }

static long long now_ns(void) {
  struct timespec t;

  clock_gettime(CLOCK_MONOTONIC_COARSE, &t);
  return (long long)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static int enabled(void) {
  static int cached = -1;
  const char *off;

  if (cached >= 0) return cached;
  off = getenv("DD_NO_PATH_CACHE");
  cached = strcmp(program_invocation_short_name, "steam") == 0 &&
           (strstr(program_invocation_name, "steamrtarm64") != NULL ||
            strstr(program_invocation_name, "steamrt64") != NULL) &&
           !(off != NULL && off[0] == '1');
  return cached;
}

static unsigned hash_of(const char *s, int kind, int mode, int flags) {
  unsigned h = 2166136261u ^ (unsigned)(kind * 31 + mode * 7 + flags);

  while (*s) h = (h ^ (unsigned char)*s++) * 16777619u;
  return h;
}

static int cacheable(const char *path) {
  return path != NULL && path[0] == '/' && strlen(path) < PATH_CACHE_KEY_MAX && enabled();
}

static struct entry *find(const char *path, int kind, int mode, int flags, unsigned h) {
  long long now = now_ns();

  for (int i = 0; i < PATH_CACHE_SLOTS; i++) {
    struct entry *e = &table[i];
    if (e->stamp == 0 || e->hash != h || e->kind != kind || e->mode != mode || e->flags != flags) continue;
    if (now - e->stamp > PATH_CACHE_TTL_NS || strcmp(e->key, path) != 0) continue;
    return e;
  }
  return NULL;
}

static void store(const char *path, int kind, int mode, int flags, unsigned h, const char *value) {
  struct entry *e = find(path, kind, mode, flags, h);
  long long now = now_ns();
  char *copy = value != NULL ? strdup(value) : NULL;

  if (value != NULL && copy == NULL) return;
  if (e == NULL) {
    e = &table[0];
    for (int i = 0; i < PATH_CACHE_SLOTS; i++) {
      if (table[i].stamp == 0 || now - table[i].stamp > PATH_CACHE_TTL_NS) {
        e = &table[i];
        break;
      }
      if (table[i].stamp < e->stamp) e = &table[i];
    }
  }
  free(e->value);
  e->value = copy;
  e->hash = h;
  e->kind = kind;
  e->mode = mode;
  e->flags = flags;
  memcpy(e->key, path, strlen(path) + 1);
  e->stamp = now;
}

__attribute__((visibility("hidden")))
char *dd_cached_realpath(const char *path, char *resolved, char *(*real)(const char *, char *)) {
  char out[PATH_MAX];
  unsigned h;
  struct entry *e;

  if (!cacheable(path)) return real(path, resolved);
  h = hash_of(path, KIND_REALPATH, 0, 0);
  pthread_mutex_lock(&lock);
  e = find(path, KIND_REALPATH, 0, 0, h);
  if (e != NULL && e->value != NULL) {
    size_t n = strlen(e->value) + 1;
    char *result = resolved != NULL ? resolved : malloc(n);
    if (result != NULL) memcpy(result, e->value, n);
    pthread_mutex_unlock(&lock);
    return result;
  }
  pthread_mutex_unlock(&lock);
  if (real(path, out) == NULL) return NULL;
  pthread_mutex_lock(&lock);
  store(path, KIND_REALPATH, 0, 0, h, out);
  pthread_mutex_unlock(&lock);
  if (resolved != NULL) {
    memcpy(resolved, out, strlen(out) + 1);
    return resolved;
  }
  return strdup(out);
}

int dd_dircache_absent(const char *path) __attribute__((weak, visibility("hidden")));

static int cached_access(const char *path, int mode, int flags, int (*check)(const char *, int, int)) {
  unsigned h;
  int hit;
  int result;

  if (!cacheable(path)) return check(path, mode, flags);
  h = hash_of(path, KIND_ACCESS, mode, flags);
  pthread_mutex_lock(&lock);
  hit = find(path, KIND_ACCESS, mode, flags, h) != NULL;
  pthread_mutex_unlock(&lock);
  if (hit) return 0;
  if (dd_dircache_absent && dd_dircache_absent(path)) {
    errno = ENOENT;
    return -1;
  }
  result = check(path, mode, flags);
  if (result == 0) {
    pthread_mutex_lock(&lock);
    store(path, KIND_ACCESS, mode, flags, h, NULL);
    pthread_mutex_unlock(&lock);
  }
  return result;
}

static int (*next_faccessat(void))(int, const char *, int, int) {
  static int (*real)(int, const char *, int, int);

  if (real == NULL) real = (int (*)(int, const char *, int, int))dlsym(RTLD_NEXT, "faccessat");
  return real;
}

__attribute__((visibility("hidden"))) int dd_binfmt_runnable(const char *path, int mode);
__attribute__((visibility("hidden"))) int dd_writable_access(int dirfd, const char *path, int mode, int flags);

static int writable_as_owner(int (*real)(int, const char *, int, int), int dirfd, const char *path, int mode, int flags) {
  if (!dd_writable_access(dirfd, path, mode, flags)) return -1;
  if ((mode & ~W_OK) == 0 || real(dirfd, path, mode & ~W_OK, flags) == 0) return 0;
  return -1;
}

static int check_cwd(const char *path, int mode, int flags) {
  int (*real)(int, const char *, int, int) = next_faccessat();
  int result;
  int err;

  if (real == NULL) {
    errno = ENOSYS;
    return -1;
  }
  result = real(AT_FDCWD, path, mode, flags);
  if (result == 0) return 0;
  err = errno;
  if (err == EACCES && dd_binfmt_runnable(path, mode)) return 0;
  errno = err;
  if (writable_as_owner(real, AT_FDCWD, path, mode, flags) == 0) return 0;
  errno = err;
  return result;
}

static int absolute(const char *path) {
  return path != NULL && path[0] == '/';
}

int access(const char *path, int mode) {
  return cached_access(path, mode, 0, check_cwd);
}

int euidaccess(const char *path, int mode) {
  return cached_access(path, mode, AT_EACCESS, check_cwd);
}

int eaccess(const char *path, int mode) {
  return cached_access(path, mode, AT_EACCESS, check_cwd);
}

int faccessat(int dirfd, const char *path, int mode, int flags) {
  int (*real)(int, const char *, int, int);
  int err;

  if (dirfd == AT_FDCWD || absolute(path)) {
    return cached_access(path, mode, flags, check_cwd);
  }
  real = next_faccessat();
  if (real == NULL) {
    errno = ENOSYS;
    return -1;
  }
  if (real(dirfd, path, mode, flags) == 0) return 0;
  err = errno;
  if (writable_as_owner(real, dirfd, path, mode, flags) == 0) return 0;
  errno = err;
  return -1;
}

int __xstat64(int version, const char *path, struct stat64 *out) {
  static int (*real)(int, const char *, struct stat64 *);

  if (dd_dircache_absent && dd_dircache_absent(path)) {
    errno = ENOENT;
    return -1;
  }
  if (real == NULL) real = (int (*)(int, const char *, struct stat64 *))dlsym(RTLD_NEXT, "__xstat64");
  if (real != NULL) return real(version, path, out);
  return stat64(path, out);
}
