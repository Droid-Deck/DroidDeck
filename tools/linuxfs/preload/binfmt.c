#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#ifndef BINFMT_HANDLER
#define BINFMT_HANDLER "/usr/local/bin/droiddeck-open"
#endif
#ifndef APPIMAGE_HANDLER
#define APPIMAGE_HANDLER "/usr/local/bin/droiddeck-appimage-exec"
#endif

typedef int (*spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *, const posix_spawnattr_t *,
                        char *const[], char *const[]);
__attribute__((visibility("hidden")))
char *const *dd_webhelper_argv(const char *path, char *const argv[], char *const envp[]);

__attribute__((visibility("hidden"))) int dd_program_lookup(const char *file, char *out, size_t size) {
  if (!file || !*file) return 0;
  if (strchr(file, '/')) return snprintf(out, size, "%s", file) < (int)size;
  const char *paths = getenv("PATH");
  if (!paths) paths = "/bin:/usr/bin";
  char candidate[PATH_MAX];
  int found = 0;
  for (const char *p = paths;; ) {
    const char *end = strchrnul(p, ':');
    int n = end > p ? snprintf(candidate, sizeof candidate, "%.*s/%s", (int)(end - p), p, file)
                    : snprintf(candidate, sizeof candidate, "%s", file);
    struct stat st;
    if (n > 0 && n < (int)sizeof candidate && n < (int)size && stat(candidate, &st) == 0 && S_ISREG(st.st_mode)) {
      int runs = access(candidate, X_OK) == 0;
      if (runs || !found) memcpy(out, candidate, (size_t)n + 1);
      found = 1;
      if (runs) return 1;
    }
    if (!*end) return found;
    p = end + 1;
  }
}

#if defined(__aarch64__) || defined(BINFMT_TEST)

typedef int (*exec_fn)(const char *, char *const[], char *const[]);

static int flag(const char *name) {
  const char *value = getenv(name);
  return value && value[0] == '1' && value[1] == 0;
}

static int handing_off(void) {
  return flag("DD_DESKTOP") || flag("DD_BINFMT");
}

static int routing_appimages(void) {
  return flag("DD_APPIMAGE_EXEC") && !handing_off();
}

static int watching(void) {
  return handing_off() || routing_appimages();
}

static int appimage(int fd, const unsigned char *head, ssize_t n) {
  Elf64_Ehdr eh;
  if (n < (ssize_t)sizeof eh || head[EI_CLASS] != ELFCLASS64 || memcmp(head + EI_ABIVERSION, "AI\x02", 3)) return 0;
  memcpy(&eh, head, sizeof eh);
  char magic[6];
  off_t at = (off_t)eh.e_shoff + (off_t)eh.e_shentsize * eh.e_shnum;
  return pread(fd, magic, sizeof magic, at) == (ssize_t)sizeof magic && (!memcmp(magic, "hsqs", 4) || !memcmp(magic, "DWARFS", 6));
}

// Whom a file is started for: the effective user, or the real one after POSIX_SPAWN_RESETIDS
enum starter { ANYONE, EFFECTIVE, REAL };

static uid_t user_of(enum starter who) { return who == REAL ? getuid() : geteuid(); }
static gid_t group_of(enum starter who) { return who == REAL ? getgid() : getegid(); }

// Whether `who` may execute `path` now: this library's own access() may answer from before (pathcache.c), and it judges
// the real user
static int access_now(const char *path, enum starter who) {
  static int (*real)(const char *, int), (*real_at)(int, const char *, int, int);
  if (who == REAL || (getuid() == geteuid() && getgid() == getegid())) {
    if (!real) real = (int (*)(const char *, int))dlsym(RTLD_NEXT, "access");
    return real(path, X_OK);
  }
  if (!real_at) real_at = (int (*)(int, const char *, int, int))dlsym(RTLD_NEXT, "faccessat");
  return real_at(AT_FDCWD, path, X_OK, AT_EACCESS);
}

struct acl_entry {
  uint16_t tag, perm;
  uint32_t id;
};

enum { ACL_USER = 0x02, ACL_GROUP_OBJ = 0x04, ACL_GROUP = 0x08, ACL_MASK = 0x10, ACL_OTHER = 0x20 };

static int has_group(gid_t gid, enum starter who, const gid_t *groups, int n) {
  if (gid == group_of(who)) return 1;
  for (int i = 0; i < n; i++)
    if (groups[i] == gid) return 1;
  return 0;
}

// As the kernel judges a file's mode and access list (posix_acl_permission)
static int list_allows(const struct stat *st, const struct acl_entry *list, int entries, enum starter who, const gid_t *groups, int n) {
  unsigned mask = 1;
  int member = 0;
  for (int i = 0; i < entries; i++)
    if (list[i].tag == ACL_MASK) mask = list[i].perm;
  for (int i = 0; i < entries; i++) {
    const struct acl_entry *entry = &list[i];
    if (entry->tag == ACL_USER && entry->id == user_of(who)) return entry->perm & mask & 1;
    if ((entry->tag == ACL_GROUP_OBJ && has_group(st->st_gid, who, groups, n)) || (entry->tag == ACL_GROUP && has_group(entry->id, who, groups, n))) {
      if (entry->perm & mask & 1) return 1;
      member = 1;
    }
    if (entry->tag == ACL_OTHER) return !member && (entry->perm & 1);
  }
  return 0;
}

// Whether `who` may execute the file: storage mounted noexec, where the kernel refuses every file, does not count against it
static int may_execute(int fd, const struct stat *st, enum starter who) {
  char path[32];
  snprintf(path, sizeof path, "/proc/self/fd/%d", fd);  // the open file: its name may lead to another by now
  if (access_now(path, who) == 0) return 1;
  struct statvfs vfs;
  if (fstatvfs(fd, &vfs) != 0 || !(vfs.f_flag & ST_NOEXEC)) return 0;
  if (user_of(who) == 0) return (st->st_mode & 0111) != 0;
  if (st->st_uid == user_of(who)) return (st->st_mode & S_IXUSR) != 0;
  int allowed = 0;
  // not malloc(): execve() may be called where another thread holds its lock for good
  size_t room = NGROUPS_MAX * sizeof(gid_t) + XATTR_SIZE_MAX;
  gid_t *groups = mmap(NULL, room, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (groups == MAP_FAILED) return 0;
  char *acl = (char *)(groups + NGROUPS_MAX);
  int n = getgroups(NGROUPS_MAX, groups);
  if (n >= 0) {
    ssize_t size = fgetxattr(fd, "system.posix_acl_access", acl, XATTR_SIZE_MAX);
    if (size >= 4) allowed = list_allows(st, (const struct acl_entry *)(acl + 4), (int)((size - 4) / (ssize_t)sizeof(struct acl_entry)), who, groups, n);
    else if (size < 0 && (errno == ENODATA || errno == EOPNOTSUPP)) allowed = (st->st_mode & (has_group(st->st_gid, who, groups, n) ? S_IXGRP : S_IXOTH)) != 0;
  }
  munmap(groups, room);
  return allowed;
}

// Whether a program has the file open for writing: the kernel starts no such file (ETXTBSY). It gives a read lease
// under the same condition, and only to the file's owner.
static int being_written(int fd) {
  fcntl(fd, F_SETSIG, SIGURG);  // sent when the lease is broken: SIGIO, its default, would end this program
  if (fcntl(fd, F_SETLEASE, F_RDLCK) != 0) return errno == EAGAIN;
  fcntl(fd, F_SETLEASE, F_UNLCK);
  return 0;
}

// Closing any descriptor of a file drops the locks (F_SETLK) this process holds on it, so one of a locked file stays open
// and is used again. A slot is never given up: another thread may be reading through it. pid: a vfork() child writes here too.
static struct { int fd; pid_t pid; } kept[4096];
static unsigned keeps;

static int open_file(int at, const char *path) {
  struct stat st, had;
  unsigned n = __atomic_load_n(&keeps, __ATOMIC_ACQUIRE), slots = sizeof kept / sizeof *kept;
  if (n && fstatat(at, path, &st, 0) == 0) {
    for (unsigned i = 0; i < n && i < slots; i++) {
      if (__atomic_load_n(&kept[i].pid, __ATOMIC_ACQUIRE) != getpid()) continue;
      int fd = kept[i].fd, flags = fcntl(fd, F_GETFL);
      // O_NONBLOCK on a regular file: still this library's, not one the program opened after closing everything
      if (flags >= 0 && (flags & O_NONBLOCK) && fstat(fd, &had) == 0 && st.st_dev == had.st_dev && st.st_ino == had.st_ino) return fd;
    }
  }
  // nonblocking: a FIFO would wait for a writer before fstat could turn it away
  return openat(at, path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
}

static int is_kept(int fd) {
  unsigned n = __atomic_load_n(&keeps, __ATOMIC_ACQUIRE), slots = sizeof kept / sizeof *kept;
  for (unsigned i = 0; i < n && i < slots; i++)
    if (__atomic_load_n(&kept[i].pid, __ATOMIC_ACQUIRE) == getpid() && kept[i].fd == fd) return 1;
  return 0;
}

// starting: the program is replaced next, and keeps its locks as long as the descriptor
static void close_file(int fd, int starting) {
  struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET};
  if (!is_kept(fd)) {
    if (fcntl(fd, F_OFD_GETLK, &lock) != 0 || lock.l_type == F_UNLCK) {
      close(fd);
      return;
    }
    unsigned slot = __atomic_fetch_add(&keeps, 1, __ATOMIC_ACQ_REL);
    if (slot < sizeof kept / sizeof *kept) {
      kept[slot].fd = fd;
      __atomic_store_n(&kept[slot].pid, getpid(), __ATOMIC_RELEASE);
    }
  }
  if (starting) fcntl(fd, F_SETFD, 0);
}

// An AppImage at `path` from the folder `at`, open; -1 when there is none. who: only one that they may execute.
static int open_appimage(int at, const char *path, enum starter who, int starting) {
  int fd = open_file(at, path);
  if (fd < 0) return -1;
  struct stat st;
  unsigned char head[sizeof(Elf64_Ehdr)];
  ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) ? pread(fd, head, sizeof head, 0) : -1;
  if (n >= (ssize_t)sizeof head && !memcmp(head, ELFMAG, SELFMAG) && appimage(fd, head, n) && (who == ANYONE || may_execute(fd, &st, who))) return fd;
  close_file(fd, starting);
  return -1;
}

// Whether a squashfs image ends before its filesystem does: it is still being copied. DwarFS states no size.
static int is_incomplete(int fd) {
  struct {
    char magic[4];
    unsigned char fields[36];
    uint64_t bytes_used;
  } super;
  Elf64_Ehdr eh;
  struct stat st;
  if (pread(fd, &eh, sizeof eh, 0) != (ssize_t)sizeof eh) return 1;
  uint64_t at = eh.e_shoff + (uint64_t)eh.e_shentsize * eh.e_shnum;
  ssize_t n = pread(fd, &super, sizeof super, (off_t)at);
  if (n < (ssize_t)sizeof super.magic || memcmp(super.magic, "hsqs", 4)) return 0;
  if (n < (ssize_t)sizeof super || fstat(fd, &st) != 0) return 1;
  return super.bytes_used > (uint64_t)st.st_size - at;
}

// Tells the app (SessionService's launch directory watch) that an AppImage may not run, by a link that leads to its path;
// the caller keeps its process and gets its error.
static void report_denied(int at, const char *path) {
  int saved = errno, fd = open_appimage(at, path, ANYONE, 0);
  const char *dir = getenv("DD_LAUNCH_DIR");
  static int seq;
  struct timespec now;
  char notice[PATH_MAX], tmp[PATH_MAX + 4], named[PATH_MAX];
  if (fd >= 0 && dir && dir[0] == '/' && clock_gettime(CLOCK_MONOTONIC, &now) == 0) {
    if (!strncmp(path, "/proc/", 6) || !strncmp(path, "/dev/", 5)) {
      char link[32];
      snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
      ssize_t n = readlink(link, named, sizeof named - 1);
      if (n > 0) named[n] = 0, path = named;
    }
    // a process has the same number after an exec, which starts seq anew
    if (snprintf(notice, sizeof notice, "%s/appimage-denied-%d-%lld%09ld-%d.notice", dir, (int)getpid(), (long long)now.tv_sec, now.tv_nsec,
                 __atomic_add_fetch(&seq, 1, __ATOMIC_RELAXED)) < (int)sizeof notice) {
      snprintf(tmp, sizeof tmp, "%s.tmp", notice);
      if (symlink(path, tmp) == 0 && rename(tmp, notice) != 0) unlink(tmp);
    }
  }
  if (fd >= 0) close_file(fd, 0);
  errno = saved;
}

static int foreign(int at, const char *path, int error) {
  if (!path || !strcmp(path, BINFMT_HANDLER)) return 0;
  // nonblocking: a FIFO would wait for a writer before fstat could turn it away
  int fd = openat(at, path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return 0;
  struct stat st;
  unsigned char head[sizeof(Elf64_Ehdr)];
  ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) ? read(fd, head, sizeof head) : -1;
  int kind = 0;
  if (n >= 20 && !memcmp(head, ELFMAG, SELFMAG)) {
    unsigned machine = head[EI_DATA] == ELFDATA2MSB ? (unsigned)head[18] << 8 | head[19] : head[18] | (unsigned)head[19] << 8;
    kind = machine == EM_X86_64 || machine == EM_386 || appimage(fd, head, n) || error == EACCES ? 1 : 0;
  } else if (n >= 2 && head[0] == 'M' && head[1] == 'Z') {
    kind = 2;
  } else if (n >= 2 && head[0] == '#' && head[1] == '!' && error == EACCES) {
    kind = 3;
  }
  struct statvfs vfs;
  int allowed = kind && (((st.st_mode & 0111) && error != EACCES) || (fstatvfs(fd, &vfs) == 0 && (vfs.f_flag & ST_NOEXEC)));
  close(fd);
  return allowed ? kind : 0;
}

static int wanted(int at, const char *path, int error) {
  return (error == ENOEXEC || error == ENOENT || error == EACCES) && handing_off() && foreign(at, path, error);
}

static int count(char *const argv[]) {
  int n = 0;
  while (argv && argv[n]) n++;
  return n;
}

static exec_fn real_execve(void) {
  static exec_fn real;
  if (!real) real = (exec_fn)dlsym(RTLD_NEXT, "execve");
  return real;
}

static void foreign_args(char **args, const char *path, char *const argv[], int n) {
  args[0] = "droiddeck-open";
  args[1] = "--exec";
  args[2] = (char *)path;
  int i = 3;
  for (int k = 1; k < n; k++) args[i++] = argv[k];
  args[i] = NULL;
}

// Returns only when the handler could not be started
static void open_foreign(const char *path, char *const argv[], char *const envp[]) {
  int n = count(argv);
  char *args[n + 4];
  foreign_args(args, path, argv, n);
  real_execve()(BINFMT_HANDLER, args, envp);
}

static int spawn_foreign(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr,
                         char *const argv[], char *const envp[], spawn_fn real) {
  int n = count(argv);
  char *args[n + 4];
  foreign_args(args, path, argv, n);
  return real(pid, BINFMT_HANDLER, fa, attr, args, envp);
}

struct spawn {
  pid_t *pid;
  const posix_spawn_file_actions_t *fa;
  const posix_spawnattr_t *attr;
  spawn_fn real;
};

static int ignored(int sig, const struct spawn *spawn) {
  struct sigaction now;
  short flags = 0;
  sigset_t defaults;
  if (sigaction(sig, NULL, &now) != 0 || now.sa_handler != SIG_IGN) return 0;
  return !spawn || !spawn->attr || posix_spawnattr_getflags(spawn->attr, &flags) != 0 || !(flags & POSIX_SPAWN_SETSIGDEF) ||
         posix_spawnattr_getsigdefault(spawn->attr, &defaults) != 0 || !sigismember(&defaults, sig);
}

// Starts the AppImage launcher for `path`. checked: the file this library looked at, which the launcher compares with the
// one it opens. Without it the launcher starts `path` itself, along `search` when it is a bare name, as only the new
// process sees what that leads to. Returns an errno.
static int start_launcher(const char *path, const struct stat *checked, const char *search, char *const argv[], char *const envp[],
                          const struct spawn *spawn) {
  int n = count(argv), vars = count(envp), i = 2;
  const char *name = n ? argv[0] : path;
  char *args[n + 3], *env[vars + 6];
  const char *preload = "";
  Dl_info own = {0};
  char own_name[strlen(name) + 32], look[(checked ? 128 : strlen(search)) + 32], signals[48];
  args[0] = "droiddeck-appimage-exec";
  args[1] = (char *)path;
  for (int k = 1; k < n; k++) args[i++] = argv[k];
  args[i] = NULL;
  i = 0;
  for (int k = 0; k < vars; k++)
    if (!strncmp(envp[k], "LD_PRELOAD=", 11)) preload = envp[k] + 11;
    else if (strncmp(envp[k], "DD_APPIMAGE_PRELOAD=", 20) && strncmp(envp[k], "DD_APPIMAGE_ARGV0=", 18) && strncmp(envp[k], "DD_APPIMAGE_CHECKED=", 20) && strncmp(envp[k], "DD_APPIMAGE_SEARCH=", 19) &&
        strncmp(envp[k], "DD_APPIMAGE_IGNORED=", 20)) env[i++] = envp[k];
  snprintf(own_name, sizeof own_name, "DD_APPIMAGE_ARGV0=%s", name);
  if (checked)
    snprintf(look, sizeof look, "DD_APPIMAGE_CHECKED=%llx:%llx:%lld:%lld:%lld", (unsigned long long)checked->st_dev, (unsigned long long)checked->st_ino,
             (long long)checked->st_size, checked->st_mtim.tv_sec * 1000000000LL + checked->st_mtim.tv_nsec,
             checked->st_ctim.tv_sec * 1000000000LL + checked->st_ctim.tv_nsec);
  else
    snprintf(look, sizeof look, "DD_APPIMAGE_SEARCH=%s", search);
  snprintf(signals, sizeof signals, "DD_APPIMAGE_IGNORED=%s%s", ignored(SIGPIPE, spawn) ? "SIGPIPE " : "", ignored(SIGXFSZ, spawn) ? "SIGXFSZ" : "");
  // the launcher looks for programs through this library, also where the program is not to have it
  if (!dladdr((void *)start_launcher, &own) || !own.dli_fname) own.dli_fname = "";
  char with_own[strlen(own.dli_fname) + strlen(preload) + 16], without[strlen(preload) + 24];
  int has = !*own.dli_fname || strstr(preload, own.dli_fname) != NULL;
  snprintf(with_own, sizeof with_own, "LD_PRELOAD=%s%s%s", has ? "" : own.dli_fname, has || !*preload ? "" : ":", preload);
  snprintf(without, sizeof without, "DD_APPIMAGE_PRELOAD=%s", preload);
  if (with_own[11]) env[i++] = with_own;
  if (!has) env[i++] = without;
  env[i++] = own_name;
  env[i++] = look;
  env[i++] = signals;
  env[i] = NULL;
  if (spawn) return spawn->real(spawn->pid, APPIMAGE_HANDLER, spawn->fa, spawn->attr, args, env);
  real_execve()(APPIMAGE_HANDLER, args, env);
  return errno;
}

// The descriptor of this process that `path` names or leads through; -1 when there is none
static int descriptor_in(const char *path) {
  char own[32];
  snprintf(own, sizeof own, "/proc/%d/fd/", (int)getpid());
  const char *folders[] = {"/proc/self/fd/", "/proc/thread-self/fd/", "/dev/fd/", own};
  for (int i = 0; i < 4; i++) {
    size_t n = strlen(folders[i]);
    char *end;
    if (strncmp(path, folders[i], n) || path[n] < '0' || path[n] > '9') continue;
    long fd = strtol(path + n, &end, 10);
    return (*end && *end != '/') || fd > INT_MAX ? -1 : (int)fd;
  }
  return -1;
}

static int quietly(void) {
  int cancel;
  pthread_setcancelstate(PTHREAD_CANCEL_DISABLE, &cancel);  // the looks at a file are no reason for execve() to be a cancellation point
  return cancel;
}

// Starts the AppImage at `path`. Returns 0 when there is none, or an errno.
static int exec_appimage(const char *path, char *const argv[], char *const envp[]) {
  int image = routing_appimages() && path ? open_appimage(AT_FDCWD, path, EFFECTIVE, 1) : -1;
  if (image < 0) return 0;
  struct stat st;
  int error = fstat(image, &st) != 0 ? errno : being_written(image) || is_incomplete(image) ? ETXTBSY : 0;
  close_file(image, !error);
  if (error) return error;
  int named = descriptor_in(path), flags = named >= 0 ? fcntl(named, F_GETFD) : -1;
  if (flags >= 0) fcntl(named, F_SETFD, flags & ~FD_CLOEXEC);
  error = start_launcher(path, &st, NULL, argv, envp, NULL);
  if (flags >= 0) fcntl(named, F_SETFD, flags);
  return error;
}

// -1 with errno when the program at `path` may not start, 0 when it is to start as it is
__attribute__((visibility("hidden"))) int dd_binfmt_before(const char *path, char *const argv[], char *const envp[]) {
  int cancel = quietly(), error = exec_appimage(path, argv, envp);
  if (!error && handing_off() && foreign(AT_FDCWD, path, ENOEXEC)) open_foreign(path, argv, envp);
  pthread_setcancelstate(cancel, NULL);
  if (error) errno = error;
  return error ? -1 : 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_retry(const char *path, char *const argv[], char *const envp[], int error) {
  int cancel = quietly();
  if (wanted(AT_FDCWD, path, error)) open_foreign(path, argv, envp);
  else if (error == EACCES && routing_appimages()) report_denied(AT_FDCWD, path);
  pthread_setcancelstate(cancel, NULL);
  errno = error;
  return -1;
}

static const char *search_path(void) {
  const char *paths = getenv("PATH");
  return paths ? paths : "/bin:/usr/bin";
}

// Calls `each` on the candidates for `file` along PATH, in order, until it returns nonzero; that value, or 0
static int along_path(const char *file, int (*each)(const char *candidate, void *data), void *data) {
  char candidate[PATH_MAX + NAME_MAX + 2];  // as execvp: a name too long for the kernel ends the search with its error
  for (const char *p = search_path();; ) {
    const char *end = strchrnul(p, ':');
    if (end - p < PATH_MAX) {
      if (end > p) snprintf(candidate, sizeof candidate, "%.*s/%s", (int)(end - p), p, file);
      else snprintf(candidate, sizeof candidate, "%s", file);
      int r = each(candidate, data);
      if (r) return r;
    }
    if (!*end) return 0;
    p = end + 1;
  }
}

static int goes_on(int error) {
  return error == EACCES || error == ENOENT || error == ESTALE || error == ENOTDIR || error == ENODEV || error == ETIMEDOUT;
}

struct search {
  char *const *argv, *const *envp;
  int error;     // of the last candidate
  int refused;   // one was, for its permission
  char *denied;  // PATH_MAX: the first AppImage that was
};

// Starts a candidate as execvp does: returns 0 when the search goes on after its error
static int try_candidate(const char *candidate, void *data) {
  struct search *search = data;
  if (dd_binfmt_before(candidate, search->argv, search->envp)) {
    search->error = errno;
    return 1;
  }
  real_execve()(candidate, search->argv, search->envp);
  if (errno == ENOEXEC) {
    int n = count(search->argv);
    char *args[n + 3];
    args[0] = "/bin/sh";
    args[1] = (char *)candidate;
    int i = 2;
    for (int k = 1; k < n; k++) args[i++] = search->argv[k];
    args[i] = NULL;
    real_execve()(args[0], args, search->envp);
  }
  search->error = errno;
  if (search->error == EACCES) {
    int cancel = quietly(), image = *search->denied ? -1 : open_appimage(AT_FDCWD, candidate, ANYONE, 0);
    if (image >= 0) {
      snprintf(search->denied, PATH_MAX, "%s", candidate);
      close_file(image, 0);
    }
    pthread_setcancelstate(cancel, NULL);
    search->refused = 1;
  }
  return !goes_on(search->error);
}

// execvp's search with every candidate really tried, so that an AppImage is routed when it is its turn
static int start_along_path(const char *file, char *const argv[], char *const envp[]) {
  char denied[PATH_MAX] = "";
  struct search search = {argv, envp, ENOENT, 0, denied};
  if (!along_path(file, try_candidate, &search) && search.refused) {
    search.error = EACCES;
    if (*denied) {
      int cancel = quietly();
      report_denied(AT_FDCWD, denied);
      pthread_setcancelstate(cancel, NULL);
    }
  }
  errno = search.error;
  return -1;
}

static int searched(const char *file) {
  return file && *file && !strchr(file, '/') && strlen(file) <= NAME_MAX;
}

__attribute__((visibility("hidden"))) int dd_binfmt_before_search(const char *file, char *const argv[], char *const envp[]) {
  if (searched(file) && routing_appimages()) return start_along_path(file, argv, envp);
  char path[PATH_MAX];
  return watching() && dd_program_lookup(file, path, sizeof path) ? dd_binfmt_before(path, argv, envp) : 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_after_search(const char *file, char *const argv[], char *const envp[], int error) {
  char path[PATH_MAX];
  if (watching() && dd_program_lookup(file, path, sizeof path)) return dd_binfmt_retry(path, argv, envp, error);
  errno = error;
  return -1;
}

__attribute__((visibility("hidden"))) int dd_binfmt_runnable(const char *path, int mode) {
  if (mode != X_OK || !handing_off()) return 0;
  int runs = foreign(AT_FDCWD, path, EACCES) != 0;
  errno = EACCES;
  return runs;
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
  char resolved[PATH_MAX];
  const char *path = dd_program_lookup(file, resolved, sizeof resolved) ? resolved : file;
  char *const *adjusted = dd_webhelper_argv(path, argv, envp);
  static exec_fn real;
  if (!real) real = (exec_fn)dlsym(RTLD_NEXT, "execvpe");
  if (dd_binfmt_before_search(file, (char *const *)adjusted, envp)) return -1;
  real(file, (char *const *)adjusted, envp);
  return dd_binfmt_after_search(file, (char *const *)adjusted, envp, errno);
}

// glibc's own reach its execve() directly
#define WITH_ARGUMENTS(call)                      \
  va_list list;                                   \
  int n = 1;                                      \
  va_start(list, arg);                            \
  while (n < INT_MAX && va_arg(list, char *)) n++; \
  va_end(list);                                   \
  char *argv[n + 1];                              \
  argv[0] = (char *)arg;                          \
  va_start(list, arg);                            \
  for (int i = 1; i <= n; i++) argv[i] = va_arg(list, char *); \
  call

int execl(const char *path, const char *arg, ...) {
  WITH_ARGUMENTS(va_end(list); return execv(path, argv);)
}

int execlp(const char *file, const char *arg, ...) {
  WITH_ARGUMENTS(va_end(list); return execvp(file, argv);)
}

int execle(const char *path, const char *arg, ...) {
  WITH_ARGUMENTS(char *const *envp = va_arg(list, char *const *); va_end(list); return execve(path, argv, envp);)
}

// glibc's file actions (posix/spawn_int.h), as in tools/nativeguest/hook/exec.c
struct action {
  enum { DO_CLOSE, DO_DUP2, DO_OPEN, DO_CHDIR, DO_FCHDIR, DO_CLOSEFROM, DO_TCSETPGRP } tag;
  union {
    struct { int fd, newfd; } dup2;  // fd: also of close, fchdir, closefrom and tcsetpgrp
    struct { int fd; char *path; int flags; mode_t mode; } open;
    struct { char *path; } chdir;
  };
};

static int actions_of(const posix_spawn_file_actions_t *fa, const struct action **actions) {
  *actions = fa ? (const struct action *)fa->__actions : NULL;
  return fa ? fa->__used : 0;
}

enum { UNSEEN = -2, MISSING = -3 };

// What `fd` is after the actions: itself, UNSEEN when they put another file there, or MISSING when they close it
static int descriptor_of_child(const struct action *a, int n, int fd) {
  int now = fd;
  for (int i = 0; i < n; i++) {
    if (a[i].tag == DO_CLOSEFROM ? fd >= a[i].dup2.fd : a[i].tag == DO_CLOSE && fd == a[i].dup2.fd) now = MISSING;
    else if (a[i].tag == DO_DUP2 ? fd == a[i].dup2.newfd && a[i].dup2.fd != fd : a[i].tag == DO_OPEN && fd == a[i].open.fd) now = UNSEEN;
  }
  return now;
}

static int changes_folder(const struct action *a, int n) {
  for (int i = 0; i < n; i++)
    if (a[i].tag == DO_CHDIR || a[i].tag == DO_FCHDIR) return 1;
  return 0;
}

static int in_own_folder(const char *path) {
  return !strncmp(path, "/proc/self/cwd", 14) || !strncmp(path, "/proc/thread-self/cwd", 21);
}

// The folder the child will be in, open or AT_FDCWD. UNSEEN: one that only the child knows, MISSING: it will fail to change to it.
static int folder_of_child(const struct action *a, int n) {
  int at = AT_FDCWD;
  for (int i = 0; i < n; i++) {
    if (a[i].tag != DO_CHDIR && a[i].tag != DO_FCHDIR) continue;
    int through = a[i].tag == DO_FCHDIR ? a[i].dup2.fd : descriptor_in(a[i].chdir.path);
    int from = through >= 0 ? descriptor_of_child(a, i, through) : 0;
    if (a[i].tag == DO_CHDIR && i && in_own_folder(a[i].chdir.path) && changes_folder(a, i)) from = UNSEEN;
    int next = from < 0 ? from : a[i].tag == DO_CHDIR ? openat(at, a[i].chdir.path, O_PATH | O_DIRECTORY | O_CLOEXEC)
                                                      : openat(a[i].dup2.fd, ".", O_PATH | O_DIRECTORY | O_CLOEXEC);
    if (at >= 0) close(at);
    if (next < 0) return next == UNSEEN ? UNSEEN : MISSING;
    at = next;
  }
  return at;
}

// Whether the child may write to the file at `path`, or put another in its place, before it is started
static int may_write(const struct action *a, int n, const struct stat *st, const char *path) {
  const char *name = strrchr(path, '/');
  name = name ? name + 1 : path;
  for (int i = 0; i < n; i++) {
    if (a[i].tag != DO_OPEN || ((a[i].open.flags & O_ACCMODE) == O_RDONLY && !(a[i].open.flags & (O_TRUNC | O_CREAT)))) continue;
    const char *opened = strrchr(a[i].open.path, '/');
    struct stat other;
    if (!strcmp(opened ? opened + 1 : a[i].open.path, name) || (a[i].open.path[0] != '/' && changes_folder(a, i)) || !strncmp(a[i].open.path, "/proc/", 6) ||
        !strncmp(a[i].open.path, "/dev/fd/", 8) || (stat(a[i].open.path, &other) == 0 && other.st_dev == st->st_dev && other.st_ino == st->st_ino))
      return 1;
  }
  return 0;
}

// Starts the AppImage `image`, which it closes. -1 when only the child sees what `path` leads to.
static int spawn_appimage(int image, const char *path, char *const argv[], char *const envp[], const struct spawn *spawn) {
  const struct action *a;
  struct stat st;
  int n = actions_of(spawn->fa, &a), error = fstat(image, &st) != 0 ? errno : 0;
  int unseen = !error && may_write(a, n, &st, path);
  if (!error && !unseen && (being_written(image) || is_incomplete(image))) error = ETXTBSY;
  close_file(image, 0);
  if (error || unseen) return error ? error : -1;
  int named = descriptor_in(path);
  if (named < 0) return start_launcher(path, &st, NULL, argv, envp, spawn);
  posix_spawn_file_actions_t with = {0};
  with.__actions = malloc(((size_t)n + 1) * sizeof *a);
  if (!with.__actions) return ENOMEM;
  if (n) memcpy(with.__actions, a, (size_t)n * sizeof *a);
  with.__used = with.__allocated = n;
  error = posix_spawn_file_actions_adddup2(&with, named, named);  // onto itself: it stays open in the program
  struct spawn inheriting = {spawn->pid, &with, spawn->attr, spawn->real};
  if (!error) error = start_launcher(path, &st, NULL, argv, envp, &inheriting);
  free(with.__actions);
  return error;
}

struct candidates {
  int at;
  enum starter who;
  int before;            // there is something before the first AppImage, which may start instead
  int image;             // that AppImage, open
  int denied, after;     // it may not run; there is something after it
  char path[PATH_MAX];
};

static int look_at_candidate(const char *candidate, void *data) {
  struct candidates *found = data;
  struct stat st;
  if (fstatat(found->at, candidate, &st, 0) != 0 && goes_on(errno) && errno != EACCES) return 0;
  if (found->denied) return found->after = 1;
  int image = open_appimage(found->at, candidate, ANYONE, 0);
  if (image < 0) {
    found->before = 1;
    return 0;
  }
  snprintf(found->path, sizeof found->path, "%s", candidate);
  close_file(image, 0);
  found->image = open_appimage(found->at, candidate, found->who, 0);
  found->denied = found->image < 0;
  return !found->denied || found->before;
}

static int relative_search(void) {
  for (const char *p = search_path();; p = strchrnul(p, ':') + 1) {
    if (*p != '/') return 1;
    if (!*strchrnul(p, ':')) return 0;
  }
}

static int route_spawn(const char *file, int search, char *const argv[], char *const envp[], const struct spawn *spawn) {
  const struct action *a;
  int n = actions_of(spawn->fa, &a), at = AT_FDCWD, error = -1;
  int through = search ? -1 : descriptor_in(file);
  if (through >= 0 && descriptor_of_child(a, n, through) < 0) at = descriptor_of_child(a, n, through);
  else if (!search && changes_folder(a, n) && in_own_folder(file)) at = UNSEEN;
  else if (search ? relative_search() : file[0] != '/') at = folder_of_child(a, n);
  short flags = 0;
  if (spawn->attr) posix_spawnattr_getflags(spawn->attr, &flags);
  struct candidates found = {.at = at, .who = flags & POSIX_SPAWN_RESETIDS ? REAL : EFFECTIVE, .image = -1};
  if (at == AT_FDCWD || at >= 0) {
    if (search) {
      along_path(file, look_at_candidate, &found);
    } else {
      found.image = open_appimage(at, file, found.who, 0);
      if (found.image < 0) found.denied = 1;
    }
  }
  int inside = at >= 0, n_args = count(argv);
  char *const named_by_path[] = {(char *)file, NULL};
  if (inside) close(at);  // the file actions may name its number, which was free
  int unseen = at == UNSEEN || (search && *found.path && (found.before || found.after));
  if (!unseen && found.image >= 0) {
    error = spawn_appimage(found.image, search ? found.path : file, argv, envp, spawn);
    unseen = error < 0;
  } else {
    if (found.image >= 0) close_file(found.image, 0);
    if (!unseen) {
      error = spawn->real(spawn->pid, file, spawn->fa, spawn->attr, argv, envp);
      if (error == EACCES && found.denied) {
        if (inside) at = folder_of_child(a, n);
        report_denied(at, search ? found.path : file);
        if (at >= 0) close(at);
      }
    }
  }
  if (unseen) {
    char here[strlen(file) + 3];  // a name without a slash is looked for along PATH, which posix_spawn() does not do
    snprintf(here, sizeof here, "%s%s", search || strchr(file, '/') ? "" : "./", file);
    error = start_launcher(here, NULL, search_path(), n_args ? argv : named_by_path, envp, spawn);
  }
  return error;
}

__attribute__((visibility("hidden"))) int dd_binfmt_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa,
                                                          const posix_spawnattr_t *attr, char *const argv[], char *const envp[],
                                                          spawn_fn real) {
  if (routing_appimages() && path) {
    struct spawn spawn = {pid, fa, attr, real};
    int cancel = quietly(), error = route_spawn(path, 0, argv, envp, &spawn);
    pthread_setcancelstate(cancel, NULL);
    return error;
  }
  if (!handing_off() || !path) return real(pid, path, fa, attr, argv, envp);
  const struct action *a;
  int n = actions_of(fa, &a), cancel = quietly(), error;
  int at = path[0] == '/' ? AT_FDCWD : folder_of_child(a, n);
  if (at == UNSEEN) at = AT_FDCWD;
  int inside = at >= 0, hand_over = at != MISSING && foreign(at, path, ENOEXEC);
  if (inside) close(at);  // the file actions may name its number, which was free
  error = hand_over ? 0 : real(pid, path, fa, attr, argv, envp);
  if (error && at != MISSING) {
    if (inside) at = folder_of_child(a, n);
    hand_over = wanted(at, path, error);
    if (inside && at >= 0) close(at);
  }
  if (hand_over) error = spawn_foreign(pid, path, fa, attr, argv, envp, real);
  pthread_setcancelstate(cancel, NULL);
  return error;
}

int posix_spawnp(pid_t *pid, const char *file, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr,
                 char *const argv[], char *const envp[]) {
  char path[PATH_MAX];
  int found = dd_program_lookup(file, path, sizeof path);
  char *const *adjusted = dd_webhelper_argv(found ? path : file, argv, envp);
  static spawn_fn real, spawn;
  if (!real) real = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawnp");
  if (!spawn) spawn = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
  if (handing_off() && found) return dd_binfmt_spawn(pid, path, fa, attr, (char *const *)adjusted, envp, spawn);
  int search = searched(file);
  if (!routing_appimages() || (!search && !strchr(file, '/'))) return real(pid, file, fa, attr, (char *const *)adjusted, envp);
  struct spawn how = {pid, fa, attr, real};
  int cancel = quietly(), error = route_spawn(file, search, (char *const *)adjusted, envp, &how);
  pthread_setcancelstate(cancel, NULL);
  return error;
}

#else

__attribute__((visibility("hidden"))) int dd_binfmt_runnable(const char *path, int mode) {
  (void)path, (void)mode;
  return 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_before(const char *path, char *const argv[], char *const envp[]) {
  (void)path, (void)argv, (void)envp;
  return 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_retry(const char *path, char *const argv[], char *const envp[], int error) {
  (void)path, (void)argv, (void)envp;
  errno = error;
  return -1;
}

__attribute__((visibility("hidden"))) int dd_binfmt_before_search(const char *file, char *const argv[], char *const envp[]) {
  (void)file, (void)argv, (void)envp;
  return 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_after_search(const char *file, char *const argv[], char *const envp[], int error) {
  (void)file, (void)argv, (void)envp;
  errno = error;
  return -1;
}

__attribute__((visibility("hidden"))) int dd_binfmt_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa,
                                                          const posix_spawnattr_t *attr, char *const argv[], char *const envp[],
                                                          spawn_fn real) {
  return real(pid, path, fa, attr, argv, envp);
}

#endif
