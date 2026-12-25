#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/sysmacros.h>
#include <time.h>
#include <unistd.h>

/*
 * Wine looks for a file on a Windows drive by asking for the full path, then for each parent, opening it to
 * learn whether it folds case, then for the name with a '?' appended. On Android's shared storage each question
 * checks every folder of the path with MediaProvider again, 2-3 ms, and games ask for thousands of files that do
 * not exist. For a file that does, wineserver opens the full path and then resolves it twice, 20-30 ms. Folders
 * and their names are remembered here while inotify reports no change. A file is never answered from memory, only
 * its absence; what has to be asked is asked from the open folder, 0.3 ms. A drive that is the whole file tree
 * (z:) starts on internal storage, so there the first folder that is not begins what is remembered.
 */

#if __SIZEOF_POINTER__ == 8

#define FUSE_MAGIC 0x65735546
/* No IN_ONLYDIR: the native userland hook answers it for a missing folder by creating the folder. */
#define WATCHED (IN_CREATE | IN_DELETE | IN_MOVED_FROM | IN_MOVED_TO | IN_DELETE_SELF | IN_MOVE_SELF | \
                 IN_ATTRIB)
#define FRESH_NS 5000000000LL
#define SLOW_LOOKUPS_FIRST 64
#define MISSES_FIRST 2
#define MAX_CHANGES 16
#define MAX_DIRS 1024
#define BUCKETS 2048
#define WD_BUCKETS 1024
#define MAX_NAMES 8192
#define MAX_ALL_NAMES 262144
#define FOLDER_SIGNAL 63
#define WATCH_SIGNAL 62
#define MAX_OPEN 128
#define MOUNT_DEPTH 4
#define MAX_MOUNTS 16
#define INTERNAL_FOLDERS 64

struct dir {
  struct dir *next;
  struct dir *wd_next;
  char *path;
  char *letter;
  size_t len;
  uint64_t hash;
  struct stat st;
  struct stat link;
  long long checked;
  int wd;
  int fd;
  int root;
  int misses;
  int changes;
  int listed;
  int unlistable;
  char *real;
  uint64_t *names;
  size_t n;
  size_t mask;
};

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static struct dir *buckets[BUCKETS];
static struct dir *wd_buckets[WD_BUCKETS];
static int ndirs;
static int nopen;
static size_t all_names;
static int notify = -1;
static pid_t owner;
static int off = -1;
static int slow_lookups;
static uint64_t fast_drives[32];
static uint64_t whole_trees[32];
static unsigned nfast;
static uint64_t mounts[MAX_MOUNTS];
static unsigned nmounts;
static uint64_t internal_folders[INTERNAL_FOLDERS];

static int (*next_stat)(const char *, struct stat *);
static int (*next_lstat)(const char *, struct stat *);
static int (*next_fstatat)(int, const char *, struct stat *, int);
static int (*next_openat)(int, const char *, int, ...);

static void after_fork(void) { __atomic_store_n(&off, 1, __ATOMIC_RELAXED); }

__attribute__((constructor)) static void winelookup_init(void) {
  next_stat = (__typeof__(next_stat))dlsym(RTLD_NEXT, "stat");
  next_lstat = (__typeof__(next_lstat))dlsym(RTLD_NEXT, "lstat");
  next_fstatat = (__typeof__(next_fstatat))dlsym(RTLD_NEXT, "fstatat");
  next_openat = (__typeof__(next_openat))dlsym(RTLD_NEXT, "openat");
}

static long long now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC_COARSE, &t);
  return (long long)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static uint64_t hash_exact(const char *s, size_t n) {
  uint64_t h = 14695981039346656037ULL;
  for (size_t i = 0; i < n; i++) h = (h ^ (unsigned char)s[i]) * 1099511628211ULL;
  return h;
}

static inline uint64_t nonzero_hash(uint64_t h) { return h ? h : 1; }

static inline size_t wd_slot(int wd) { return (size_t)(unsigned int)wd % WD_BUCKETS; }

static uint64_t hash_folded(const char *s, size_t n) {
  uint64_t h = 14695981039346656037ULL;
  for (size_t i = 0; i < n; i++) {
    unsigned char c = (unsigned char)s[i];
    if (c >= 'A' && c <= 'Z') c |= 0x20;
    h = (h ^ c) * 1099511628211ULL;
  }
  return nonzero_hash(h);
}

static int hash_folded_entry(const char *s, uint64_t *out) {
  uint64_t h = 14695981039346656037ULL;
  const unsigned char *p = (const unsigned char *)s;
  while (*p) {
    unsigned char c = *p++;
    if (__builtin_expect(c >= 0x80, 0)) {
      /* The Kelvin sign and the long s fold to ASCII letters. */
      if ((c == 0xE2 && p[0] == 0x84 && p[1] == 0xAA) || (c == 0xC5 && p[0] == 0xBF)) return 0;
    } else if (c >= 'A' && c <= 'Z') {
      c |= 0x20;
    }
    h = (h ^ c) * 1099511628211ULL;
  }
  *out = nonzero_hash(h);
  return 1;
}

/* Length of "<prefix>/dosdevices/x:" when path lies below a drive, else 0. */
static size_t drive_length(const char *path) {
  const char *at = strstr(path, "/dosdevices/");
  if (at == NULL) return 0;
  at += 12;
  if (at[0] == 0 || at[1] != ':' || at[2] != '/' || at[3] == 0) return 0;
  return (size_t)(at + 2 - path);
}

/* The file system may find these names under another spelling. */
static int plain_name(const char *s, size_t n) {
  if (n == 0 || n > NAME_MAX || s[n - 1] == '.' || s[n - 1] == ' ') return 0;
  for (size_t i = 0; i < n; i++)
    if ((unsigned char)s[i] >= 0x80 || s[i] == '~') return 0;
  return 1;
}

static int well_formed(const char *rest) {
  while (*rest == '/') {
    size_t n = strcspn(++rest, "/");
    if (n == 0) return *rest == 0;
    if ((n == 1 && rest[0] == '.') || (n == 2 && rest[0] == '.' && rest[1] == '.')) return 0;
    rest += n;
  }
  return 1;
}

static void forget_names(struct dir *d) {
  all_names -= d->n;
  free(d->names);
  d->names = NULL;
  d->n = 0;
  d->mask = 0;
  d->listed = 0;
}

/* A program may close descriptors it did not open, and the number then names something else. */
static int still(int fd, int mark) { return fcntl(fd, F_GETSIG) == mark && fcntl(fd, F_GETOWN) == 0; }

static int still_folder(const struct dir *d) {
  struct statx x;
  if (!still(d->fd, FOLDER_SIGNAL)) return 0;
  if (statx(d->fd, "", AT_EMPTY_PATH | AT_STATX_DONT_SYNC, STATX_INO, &x) != 0) {
    struct stat st;
    return errno != EBADF && fstat(d->fd, &st) == 0 && st.st_ino == d->st.st_ino && st.st_dev == d->st.st_dev;
  }
  return x.stx_ino == d->st.st_ino && makedev(x.stx_dev_major, x.stx_dev_minor) == d->st.st_dev;
}

/* The next file a program opens gets the lowest free number, so a number up here is not soon its own. */
static int out_of_the_way(int fd, int mark) {
  int high = fd < 0 ? -1 : fcntl(fd, F_DUPFD_CLOEXEC, 512);
  if (high >= 0) {
    close(fd);
    fd = high;
  }
  if (fd >= 0 && fcntl(fd, F_SETSIG, mark) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

static void reset(void) {
  for (int i = 0; i < BUCKETS; i++) {
    while (buckets[i]) {
      struct dir *d = buckets[i];
      buckets[i] = d->next;
      forget_names(d);
      if (d->fd >= 0 && still_folder(d)) close(d->fd);
      free(d->path);
      free(d->letter);
      free(d->real);
      free(d);
    }
  }
  memset(wd_buckets, 0, sizeof(wd_buckets));
  ndirs = nopen = 0;
  if (notify >= 0 && still(notify, WATCH_SIGNAL)) close(notify);
  notify = -1;
}

static struct dir *watched_by(int wd) {
  if (wd < 0) return NULL;
  for (struct dir *d = wd_buckets[wd_slot(wd)]; d; d = d->wd_next)
    if (d->wd == wd) return d;
  return NULL;
}

static void pump(void) {
  char buf[4096] __attribute__((aligned(__alignof__(struct inotify_event))));
  while (notify >= 0) {
    if (!still(notify, WATCH_SIGNAL)) {
      reset();
      return;
    }
    ssize_t n = read(notify, buf, sizeof(buf));
    if (n < 0 && errno == EINTR) continue;
    if (n < 0 && errno == EAGAIN) return;
    if (n <= 0) {
      reset();
      return;
    }
    for (char *p = buf; p < buf + n;) {
      struct inotify_event *ev = (struct inotify_event *)p;
      p += sizeof(*ev) + ev->len;
      struct dir *match = (ev->mask & IN_Q_OVERFLOW) ? NULL : watched_by(ev->wd);
      if (!(ev->mask & IN_Q_OVERFLOW) && match == NULL) continue;
      if ((ev->mask & (IN_Q_OVERFLOW | IN_IGNORED | IN_DELETE_SELF | IN_MOVE_SELF)) ||
          ((ev->mask & IN_ISDIR) && (ev->mask & (IN_DELETE | IN_MOVED_FROM | IN_MOVED_TO)))) {
        reset();
        return;
      }
      for (struct dir *d = match; d; d = d->wd_next) {
        if (d->wd != ev->wd) continue;
        d->checked = 0;
        if (ev->mask & IN_ATTRIB) continue;
        forget_names(d);
        if (++d->changes >= MAX_CHANGES) d->unlistable = 1;
      }
    }
  }
}

static struct dir *find(const char *path, size_t len) {
  uint64_t h = hash_exact(path, len);
  for (struct dir *d = buckets[h % BUCKETS]; d; d = d->next)
    if (d->hash == h && d->len == len && memcmp(d->path, path, len) == 0) return d;
  return NULL;
}

/* 0 when everything known was dropped, d included. */
static int fresh(struct dir *d, long long now) {
  struct stat st;
  /* A drive can be pointed elsewhere at any time, and its watch follows the folder it named before. */
  if (d->root && (next_lstat(d->letter, &st) != 0 || st.st_ino != d->link.st_ino || st.st_dev != d->link.st_dev ||
                  st.st_ctim.tv_sec != d->link.st_ctim.tv_sec || st.st_ctim.tv_nsec != d->link.st_ctim.tv_nsec)) {
    reset();
    return 0;
  }
  if (d->checked && now - d->checked < FRESH_NS) return 1;
  if ((d->root ? next_stat : next_lstat)(d->path, &st) != 0 || st.st_dev != d->st.st_dev || st.st_ino != d->st.st_ino) {
    reset();
    return 0;
  }
  if (st.st_mtim.tv_sec != d->st.st_mtim.tv_sec || st.st_mtim.tv_nsec != d->st.st_mtim.tv_nsec ||
      st.st_ctim.tv_sec != d->st.st_ctim.tv_sec || st.st_ctim.tv_nsec != d->st.st_ctim.tv_nsec)
    forget_names(d);
  d->st = st;
  d->checked = now;
  return 1;
}

static int watch(const char *path, uint32_t what) {
  return still(notify, WATCH_SIGNAL) ? inotify_add_watch(notify, path, what) : -1;
}

static int on_shared_storage(const char *path, size_t len) {
  struct statfs fs;
  char inside[PATH_MAX];
  if (len + 3 > sizeof(inside)) return -1;
  memcpy(inside, path, len);
  /* The drive is a link, which that hook resolves only when more follows it. */
  memcpy(inside + len, "/.", 3);
  return statfs(inside, &fs) != 0 ? -1 : (unsigned long)fs.f_type == FUSE_MAGIC;
}

static int is_whole_tree(const char *path, size_t drive) {
  struct stat top, st;
  char inside[PATH_MAX];
  memcpy(inside, path, drive);
  memcpy(inside + drive, "/.", 3);
  return next_stat("/", &top) == 0 && next_stat(inside, &st) == 0 && st.st_ino == top.st_ino && st.st_dev == top.st_dev;
}

static struct dir *add(const char *path, size_t len, struct dir *parent, long long now) {
  struct dir *d;
  if (ndirs >= MAX_DIRS || all_names > MAX_ALL_NAMES) {
    reset();
    return NULL;
  }
  if (notify == -1 && (notify = out_of_the_way(inotify_init1(IN_NONBLOCK | IN_CLOEXEC), WATCH_SIGNAL)) < 0) {
    __atomic_store_n(&off, 1, __ATOMIC_RELAXED);
    return NULL;
  }
  d = calloc(1, sizeof(*d));
  if (d == NULL || (d->path = strndup(path, len)) == NULL) {
    free(d);
    return NULL;
  }
  d->len = len;
  d->fd = d->wd = -1;
  d->root = parent == NULL;
  if (d->root) {
    char inside[PATH_MAX];
    size_t drive = drive_length(path);
    if ((d->letter = strndup(path, drive)) == NULL || next_lstat(d->letter, &d->link) != 0) goto no;
    if (on_shared_storage(path, len) != 1) {
      uint64_t h = hash_exact(path, len);
      if (len == drive) {
        whole_trees[nfast % 32] = drive + 3 <= PATH_MAX && is_whole_tree(path, drive) ? h : 0;
        fast_drives[nfast++ % 32] = h;
      }
      for (int i = 0; i < MAX_MOUNTS; i++)
        if (mounts[i] == h) mounts[i] = 0;
      goto no;
    }
    memcpy(inside, path, len);
    memcpy(inside + len, "/.", 3);
    d->wd = watch(inside, WATCHED);
  } else {
    d->wd = watch(d->path, WATCHED | IN_DONT_FOLLOW);
  }
  if (d->wd < 0 || (d->root ? next_stat : next_lstat)(d->path, &d->st) != 0 || !S_ISDIR(d->st.st_mode) ||
      (parent && d->st.st_dev != parent->st.st_dev))
    goto no;
  d->hash = hash_exact(path, len);
  d->checked = now;
  d->next = buckets[d->hash % BUCKETS];
  buckets[d->hash % BUCKETS] = d;
  d->wd_next = wd_buckets[wd_slot(d->wd)];
  wd_buckets[wd_slot(d->wd)] = d;
  ndirs++;
  return d;
no:
  if (d->wd >= 0 && watched_by(d->wd) == NULL && still(notify, WATCH_SIGNAL)) inotify_rm_watch(notify, d->wd);
  free(d->path);
  free(d->letter);
  free(d);
  return NULL;
}

static int has(const uint64_t *hashes, int n, uint64_t h) {
  for (int i = 0; i < n; i++)
    if (hashes[i] == h) return 1;
  return 0;
}

static uint64_t *internal_folder(uint64_t h) {
  for (int i = 0; i < INTERNAL_FOLDERS; i++) {
    uint64_t *slot = &internal_folders[(h + i) % INTERNAL_FOLDERS];
    if (*slot == h || *slot == 0) return slot;
  }
  return &internal_folders[h % INTERNAL_FOLDERS];
}

static int parents_are_folders(const char *path, size_t drive, size_t end) {
  char folder[PATH_MAX];
  struct stat st;
  for (size_t at = drive + 1 + strcspn(path + drive + 1, "/"); at < end; at += 1 + strcspn(path + at + 1, "/")) {
    memcpy(folder, path, at);
    folder[at] = 0;
    if (next_lstat(folder, &st) != 0 || !S_ISDIR(st.st_mode)) return 0;
  }
  return 1;
}

/* Where shared storage begins in path: its drive, a folder of a drive that is the whole tree, or 0. */
static size_t beginning(const char *path, size_t drive, int look) {
  uint64_t h = hash_exact(path, drive);
  size_t end = drive;
  if (!has(fast_drives, 32, h)) return drive;
  if (!has(whole_trees, 32, h) || (!look && nmounts == 0)) return 0;
  for (int depth = 0; depth < MOUNT_DEPTH; depth++) {
    char folder[PATH_MAX];
    struct stat st;
    int shared;
    end += 1 + strcspn(path + end + 1, "/");
    if (path[end] == 0 || path[end + 1] == 0) return 0;
    h = hash_exact(path, end);
    if (has(mounts, MAX_MOUNTS, h)) return end;
    if (!look || *internal_folder(h) == h) continue;
    /* A link can be pointed elsewhere unnoticed; a mounted folder cannot be replaced. */
    memcpy(folder, path, end);
    folder[end] = 0;
    if (next_lstat(folder, &st) != 0 || !S_ISDIR(st.st_mode)) return 0;
    if ((shared = on_shared_storage(path, end)) < 0) return 0;
    if (shared) {
      if (!parents_are_folders(path, drive, end)) return 0;
      mounts[nmounts++ % MAX_MOUNTS] = h;
      return end;
    }
    *internal_folder(h) = h;
  }
  return 0;
}

static void list(struct dir *d) {
  size_t count = 0, cap = 0;
  uint64_t *raw = NULL;
  struct dirent *e;
  DIR *dir = opendir(d->path);
  if (d->names) forget_names(d);
  d->unlistable = 1;
  if (dir == NULL) return;
  for (;;) {
    uint64_t h;
    errno = 0;
    if ((e = readdir(dir)) == NULL) {
      if (errno == 0) d->unlistable = 0;
      break;
    }
    if (count >= MAX_NAMES || !hash_folded_entry(e->d_name, &h)) break;
    if (count == cap) {
      size_t more = cap ? cap * 2 : 64;
      uint64_t *next = realloc(raw, more * sizeof(*next));
      if (next == NULL) break;
      raw = next;
      cap = more;
    }
    raw[count++] = h;
  }
  closedir(dir);
  if (d->unlistable) {
    free(raw);
    return;
  }
  if (count > 0) {
    size_t tab_cap = 16;
    while (tab_cap < count * 2) tab_cap <<= 1;
    uint64_t *tab = calloc(tab_cap, sizeof(*tab));
    if (tab == NULL) {
      free(raw);
      d->unlistable = 1;
      return;
    }
    size_t mask = tab_cap - 1;
    for (size_t i = 0; i < count; i++) {
      uint64_t h = raw[i];
      size_t slot = (size_t)(h ^ (h >> 33)) & mask;
      while (tab[slot] != 0 && tab[slot] != h) slot = (slot + 1) & mask;
      tab[slot] = h;
    }
    free(raw);
    d->names = tab;
    d->mask = mask;
    d->n = count;
    all_names += count;
  } else {
    free(raw);
  }
  d->listed = 1;
}

static int lacks(const struct dir *d, const char *name, size_t n) {
  if (!d->listed || !plain_name(name, n)) return 0;
  if (d->n == 0) return 1;
  uint64_t h = hash_folded(name, n);
  size_t slot = (size_t)(h ^ (h >> 33)) & d->mask;
  while (d->names[slot] != 0) {
    if (d->names[slot] == h) return 0;
    slot = (slot + 1) & d->mask;
  }
  return 1;
}

/* The folder itself, open, or -1. */
static int folder(struct dir *d) {
  struct stat st;
  int fd;
  if (d->fd >= 0 && still_folder(d)) return d->fd;
  if (d->fd >= 0) {
    d->fd = -1;
    nopen--;
  }
  if (nopen >= MAX_OPEN) return -1;
  fd = out_of_the_way(next_openat(AT_FDCWD, d->path, O_RDONLY | O_DIRECTORY | O_CLOEXEC), FOLDER_SIGNAL);
  if (fd < 0) return -1;
  if (fstat(fd, &st) != 0 || st.st_dev != d->st.st_dev || st.st_ino != d->st.st_ino) {
    close(fd);
    return -1;
  }
  nopen++;
  return d->fd = fd;
}

static int last(const char *path, size_t end) { return path[end] == 0 || path[end + 1] == 0; }

enum { ASK, FOUND, ABSENT };

/* With ASK, *near is the known folder that would hold the file, if there is one. With FOUND, it is path itself. */
static int answer(const char *path, size_t drive, struct dir **near) {
  long long now = now_ns();
  struct dir *d;
  size_t at = beginning(path, drive, 0);
  if (at == 0) return ASK;
  pump();
  d = find(path, at);
  if (d == NULL || !fresh(d, now)) return ASK;
  for (;;) {
    size_t n = strcspn(path + at + 1, "/"), end = at + 1 + n;
    struct dir *child = find(path, end);
    if (child == NULL) {
      if (lacks(d, path + at + 1, n)) return ABSENT;
      if (path[end] == 0) *near = d;
      return ASK;
    }
    if (!fresh(child, now)) return ASK;
    if (last(path, end)) {
      *near = child;
      return FOUND;
    }
    d = child;
    at = end;
  }
}

enum { MISSING, FOLDER, PARENTS };

static void learn(const char *path, size_t drive, int what) {
  long long now = now_ns();
  size_t at = beginning(path, drive, 1);
  struct dir *d;
  if (at == 0 || ((d = find(path, at)) == NULL && (d = add(path, at, NULL, now)) == NULL)) return;
  while (path[at] && path[at + 1]) {
    size_t end = at + 1 + strcspn(path + at + 1, "/");
    struct dir *child;
    if (last(path, end) && what != FOLDER) break;
    child = find(path, end);
    if (child == NULL && (child = add(path, end, d, now)) == NULL) break;
    d = child;
    at = end;
  }
  if (what != MISSING || ndirs == 0 || d->listed || d->unlistable || ++d->misses < MISSES_FIRST) return;
  list(d);
  pump();
}

/* The headers declare path as never NULL, so a plain test for it is compiled away. */
static int absolute(const char *path) {
  __asm__("" : "+r"(path));
  return path != NULL && path[0] == '/';
}

/* Length of the drive when path is one to answer here, else 0. */
static size_t ours(const char *path, size_t *out_len) {
  size_t len, drive;
  if (!absolute(path) || (len = strnlen(path, PATH_MAX)) == PATH_MAX ||
      __atomic_load_n(&off, __ATOMIC_RELAXED) == 1 || (drive = drive_length(path)) == 0)
    return 0;
  if (off < 0) {
    const char *no = getenv("DD_NO_WINE_LOOKUP_CACHE");
    int stop = no && no[0] == '1';
    if (!stop) pthread_atfork(NULL, NULL, after_fork);
    owner = getpid();
    __atomic_store_n(&off, stop, __ATOMIC_RELAXED);
    if (stop) return 0;
  }
  if (owner != getpid() || !well_formed(path + drive)) return 0;
  if (out_len) *out_len = len;
  return drive;
}

static int worth_learning(int result, int error, const struct stat *st) {
  return result == 0 ? S_ISDIR(st->st_mode) : error == ENOENT;
}

static int lookup(int dirfd, const char *path, struct stat *out, int use_fstatat) {
  size_t drive = ours(path, NULL);
  int result = 0, error = errno, answered = 0;

  /* Never wait: Windows programs suspend threads, and one of them may hold the lock. */
  if (drive && __atomic_load_n(&slow_lookups, __ATOMIC_RELAXED) >= SLOW_LOOKUPS_FIRST &&
      pthread_mutex_trylock(&lock) == 0) {
    struct dir *near = NULL;
    int verdict = answer(path, drive, &near), fd;
    if (verdict == FOUND) {
      *out = near->st;
      answered = 1;
    } else if (verdict == ABSENT) {
      result = -1;
      error = ENOENT;
      answered = 1;
    } else if (near && (fd = folder(near)) >= 0) {
      result = next_fstatat(fd, path + near->len + 1, out, 0);
      if (result != 0) error = errno;
      if (worth_learning(result, error, out)) learn(path, drive, result == 0 ? FOLDER : MISSING);
      answered = 1;
    }
    pthread_mutex_unlock(&lock);
  }
  if (answered) {
    errno = error;
    return result;
  }
  errno = error;
  result = use_fstatat ? next_fstatat(dirfd, path, out, 0) : next_stat(path, out);
  if (drive == 0) return result;
  error = errno;
  if (worth_learning(result, error, out)) {
    if (__atomic_load_n(&slow_lookups, __ATOMIC_RELAXED) < SLOW_LOOKUPS_FIRST) {
      if (result != 0) __atomic_add_fetch(&slow_lookups, 1, __ATOMIC_RELAXED);
    } else if (pthread_mutex_trylock(&lock) == 0) {
      learn(path, drive, result == 0 ? FOLDER : MISSING);
      pthread_mutex_unlock(&lock);
    }
  }
  errno = error;
  return result;
}

static int slow_enough(void) {
  if (__atomic_load_n(&slow_lookups, __ATOMIC_RELAXED) >= SLOW_LOOKUPS_FIRST) return 1;
  __atomic_add_fetch(&slow_lookups, 1, __ATOMIC_RELAXED);
  return 0;
}

static int known(const char *path, size_t drive, int is_folder, struct dir **near) {
  int verdict = answer(path, drive, near);
  if (verdict != ASK || *near) return verdict;
  learn(path, drive, is_folder ? FOLDER : PARENTS);
  return answer(path, drive, near);
}

/* Opens what exists already from its known folder, or gives -2 to open it by its path. */
__attribute__((visibility("hidden"))) int dd_winelookup_open(const char *path, int flags) {
  size_t drive, path_len = 0;
  int fd = -2, saved = errno;
  if ((flags & (O_CREAT | O_PATH)) || (flags & O_TMPFILE) == O_TMPFILE || (drive = ours(path, &path_len)) == 0 || !slow_enough())
    return -2;
  if (pthread_mutex_trylock(&lock) == 0) {
    struct dir *near = NULL;
    int at, verdict = known(path, drive, (flags & O_DIRECTORY) || path[path_len - 1] == '/', &near);
    if (verdict == ABSENT) {
      fd = -1;
      saved = ENOENT;
    } else if (near && (at = folder(near)) >= 0 && (verdict != FOUND || (flags & O_ACCMODE) == O_RDONLY)) {
      fd = next_openat(at, verdict == FOUND ? "." : path + near->len + 1, flags);
      if (fd < 0) fd = -2;
    }
    pthread_mutex_unlock(&lock);
  }
  errno = saved;
  return fd;
}

/* The real path of something known not to be a link, or NULL to resolve it. */
static char *resolve(const char *path, size_t path_len, size_t drive, char *resolved, char *(*real)(const char *, char *)) {
  struct dir *near = NULL, *root;
  struct stat st;
  size_t head, begin, rest;
  int verdict = known(path, drive, path[path_len - 1] == '/', &near), fd;
  char *out;
  if (verdict == ASK && (near == NULL || (fd = folder(near)) < 0 ||
                         next_fstatat(fd, path + near->len + 1, &st, AT_SYMLINK_NOFOLLOW) != 0 || S_ISLNK(st.st_mode)))
    return NULL;
  if (verdict == ABSENT || (begin = beginning(path, drive, 0)) == 0 || (root = find(path, begin)) == NULL) return NULL;
  if (root->real == NULL) {
    char inside[PATH_MAX];
    memcpy(inside, path, begin);
    memcpy(inside + begin, "/.", 3);
    if ((root->real = real(inside, NULL)) == NULL) return NULL;
  }
  rest = path_len > begin ? path_len - begin : 0;
  if (rest > 0 && path[begin + rest - 1] == '/') rest--;
  head = strlen(root->real);
  if (head + rest >= PATH_MAX || (out = resolved ? resolved : malloc(head + rest + 1)) == NULL) return NULL;
  memcpy(out, root->real, head);
  memcpy(out + head, path + begin, rest);
  out[head + rest] = 0;
  return out;
}

__attribute__((visibility("hidden"))) char *dd_winelookup_realpath(const char *path, char *resolved,
                                                                   char *(*real)(const char *, char *)) {
  size_t path_len = 0, drive = ours(path, &path_len);
  int saved = errno;
  char *out = NULL;
  if (drive == 0 || !slow_enough()) return real(path, resolved);
  if (pthread_mutex_trylock(&lock) == 0) {
    out = resolve(path, path_len, drive, resolved, real);
    pthread_mutex_unlock(&lock);
  }
  errno = saved;
  return out ? out : real(path, resolved);
}

int stat(const char *path, struct stat *out) {
  if (next_stat == NULL) winelookup_init();
  return lookup(AT_FDCWD, path, out, 0);
}

int fstatat(int dirfd, const char *path, struct stat *out, int flags) {
  if (next_fstatat == NULL) winelookup_init();
  if (flags != 0 || !absolute(path)) return next_fstatat(dirfd, path, out, flags);
  return lookup(dirfd, path, out, 1);
}

_Static_assert(sizeof(struct stat) == sizeof(struct stat64), "stat layouts differ");

int stat64(const char *path, struct stat64 *out) { return stat(path, (struct stat *)out); }

int fstatat64(int dirfd, const char *path, struct stat64 *out, int flags) {
  return fstatat(dirfd, path, (struct stat *)out, flags);
}

#else

__attribute__((visibility("hidden"))) int dd_winelookup_open(const char *path, int flags) {
  (void)path;
  (void)flags;
  return -2;
}

__attribute__((visibility("hidden"))) char *dd_winelookup_realpath(const char *path, char *resolved,
                                                                   char *(*real)(const char *, char *)) {
  return real(path, resolved);
}

#endif
