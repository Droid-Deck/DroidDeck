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

#define PATH_CACHE_SETS 64
#define PATH_CACHE_WAYS 4
#define PATH_CACHE_SLOTS (PATH_CACHE_SETS * PATH_CACHE_WAYS)
#define PATH_CACHE_KEY_MAX 512
#define PATH_CACHE_TTL_NS 2000000000LL

enum { KIND_REALPATH, KIND_ACCESS };

struct entry {
  long long stamp;
  char *value;
  size_t key_len;
  size_t value_len;
  unsigned hash;
  unsigned generation;
  int kind;
  int mode;
  int flags;
  char key[PATH_CACHE_KEY_MAX];
};

static struct entry table[PATH_CACHE_SLOTS];
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static unsigned generation;

__attribute__((visibility("hidden")))
void dd_pathcache_changed(void) { __atomic_add_fetch(&generation, 1, __ATOMIC_RELEASE); }

static unsigned current_generation(void) { return __atomic_load_n(&generation, __ATOMIC_ACQUIRE); }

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

static int prepare_key(const char *path, int kind, int mode, int flags, unsigned *hash_out, size_t *len_out) {
  unsigned h;
  size_t len = 0;

  if (path == NULL || path[0] != '/' || !enabled()) return 0;
  h = 2166136261u ^ (unsigned)(kind * 31 + mode * 7 + flags);
  while (path[len] != '\0') {
    if (len + 1 >= PATH_CACHE_KEY_MAX) return 0;
    h = (h ^ (unsigned char)path[len]) * 16777619u;
    len++;
  }
  *hash_out = h;
  *len_out = len;
  return 1;
}

static struct entry *set_for(unsigned h) {
  return &table[((h ^ (h >> 16)) & (PATH_CACHE_SETS - 1)) * PATH_CACHE_WAYS];
}

static struct entry *find(const char *path, size_t key_len, int kind, int mode, int flags, unsigned h) {
  struct entry *set = set_for(h);
  long long now = 0;
  int have_now = 0;
  unsigned current = current_generation();

  for (int i = 0; i < PATH_CACHE_WAYS; i++) {
    struct entry *e = &set[i];
    if (e->stamp == 0 || e->generation != current || e->hash != h || e->key_len != key_len || e->kind != kind ||
        e->mode != mode || e->flags != flags || memcmp(e->key, path, key_len) != 0) continue;
    if (!have_now) {
      now = now_ns();
      have_now = 1;
    }
    if (now - e->stamp > PATH_CACHE_TTL_NS) continue;
    return e;
  }
  return NULL;
}

static void store(const char *path, size_t key_len, int kind, int mode, int flags, unsigned h,
                  unsigned seen, const char *value, size_t value_len) {
  struct entry *set = set_for(h);
  struct entry *victim = &set[0];
  struct entry *slot = NULL;
  long long now = now_ns();
  char *copy = NULL;

  if (value != NULL) {
    copy = malloc(value_len + 1);
    if (copy == NULL) return;
    memcpy(copy, value, value_len + 1);
  }
  for (int i = 0; i < PATH_CACHE_WAYS; i++) {
    struct entry *e = &set[i];
    if (e->stamp != 0 && e->hash == h && e->key_len == key_len && e->kind == kind &&
        e->mode == mode && e->flags == flags && memcmp(e->key, path, key_len) == 0) {
      slot = e;
      break;
    }
    if (slot == NULL && (e->stamp == 0 || now - e->stamp > PATH_CACHE_TTL_NS)) slot = e;
    if (e->stamp < victim->stamp) victim = e;
  }
  if (slot == NULL) slot = victim;
  free(slot->value);
  slot->value = copy;
  slot->value_len = value != NULL ? value_len : 0;
  slot->hash = h;
  slot->generation = seen;
  slot->kind = kind;
  slot->mode = mode;
  slot->flags = flags;
  slot->key_len = key_len;
  memcpy(slot->key, path, key_len + 1);
  slot->stamp = now;
}

__attribute__((visibility("hidden")))
char *dd_cached_realpath(const char *path, char *resolved, char *(*real)(const char *, char *)) {
  char out[PATH_MAX];
  unsigned h;
  size_t key_len;
  size_t out_len;
  unsigned seen;
  struct entry *e;

  if (!prepare_key(path, KIND_REALPATH, 0, 0, &h, &key_len)) return real(path, resolved);
  pthread_mutex_lock(&lock);
  e = find(path, key_len, KIND_REALPATH, 0, 0, h);
  if (e != NULL && e->value != NULL) {
    size_t n = e->value_len + 1;
    char *result = resolved != NULL ? resolved : malloc(n);
    if (result != NULL) memcpy(result, e->value, n);
    pthread_mutex_unlock(&lock);
    return result;
  }
  pthread_mutex_unlock(&lock);
  seen = current_generation();
  if (real(path, out) == NULL) return NULL;
  out_len = strlen(out);
  pthread_mutex_lock(&lock);
  store(path, key_len, KIND_REALPATH, 0, 0, h, seen, out, out_len);
  pthread_mutex_unlock(&lock);
  if (resolved != NULL) {
    memcpy(resolved, out, out_len + 1);
    return resolved;
  }
  {
    char *dup = malloc(out_len + 1);
    if (dup != NULL) memcpy(dup, out, out_len + 1);
    return dup;
  }
}

int dd_dircache_absent(const char *path) __attribute__((weak, visibility("hidden")));

static int cached_access(const char *path, int mode, int flags, int (*check)(const char *, int, int)) {
  unsigned h;
  size_t key_len;
  unsigned seen;
  int hit;
  int result;

  if (!prepare_key(path, KIND_ACCESS, mode, flags, &h, &key_len)) return check(path, mode, flags);
  pthread_mutex_lock(&lock);
  hit = find(path, key_len, KIND_ACCESS, mode, flags, h) != NULL;
  pthread_mutex_unlock(&lock);
  if (hit) return 0;
  if (dd_dircache_absent && dd_dircache_absent(path)) {
    errno = ENOENT;
    return -1;
  }
  seen = current_generation();
  result = check(path, mode, flags);
  if (result == 0) {
    pthread_mutex_lock(&lock);
    store(path, key_len, KIND_ACCESS, mode, flags, h, seen, NULL, 0);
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
