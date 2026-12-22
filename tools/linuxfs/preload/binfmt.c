#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <spawn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/wait.h>
#include <sys/xattr.h>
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
int close_range(unsigned int first, unsigned int last, int flags);  // ntsync.c; in glibc's headers only since 2.34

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

// access(X_OK) as it is now: this library's own access() may answer from before (pathcache.c)
static int access_now(const char *path) {
  static int (*real)(const char *, int);
  if (!real) real = (int (*)(const char *, int))dlsym(RTLD_NEXT, "access");
  return real(path, X_OK);
}

struct acl_entry {
  uint16_t tag, perm;
  uint32_t id;
};

enum { ACL_USER = 0x02, ACL_GROUP_OBJ = 0x04, ACL_GROUP = 0x08, ACL_MASK = 0x10, ACL_OTHER = 0x20 };

static int has_group(gid_t gid, const gid_t *groups, int n) {
  if (gid == getegid()) return 1;
  for (int i = 0; i < n; i++)
    if (groups[i] == gid) return 1;
  return 0;
}

// As the kernel judges a file's mode and access list (posix_acl_permission)
static int list_allows(const struct stat *st, const struct acl_entry *list, int entries, const gid_t *groups, int n) {
  unsigned mask = 1;
  int member = 0;
  for (int i = 0; i < entries; i++)
    if (list[i].tag == ACL_MASK) mask = list[i].perm;
  for (int i = 0; i < entries; i++) {
    const struct acl_entry *entry = &list[i];
    if (entry->tag == ACL_USER && entry->id == geteuid()) return entry->perm & mask & 1;
    if ((entry->tag == ACL_GROUP_OBJ && has_group(st->st_gid, groups, n)) || (entry->tag == ACL_GROUP && has_group(entry->id, groups, n))) {
      if (entry->perm & mask & 1) return 1;
      member = 1;
    }
    if (entry->tag == ACL_OTHER) return !member && (entry->perm & 1);
  }
  return 0;
}

// Whether the caller may execute the file: storage mounted noexec, where the kernel refuses every file, does not count against it
static int may_execute(int fd, const struct stat *st) {
  char path[32];
  snprintf(path, sizeof path, "/proc/self/fd/%d", fd);  // the open file: its name may lead to another by now
  if (access_now(path) == 0) return 1;
  struct statvfs vfs;
  if (fstatvfs(fd, &vfs) != 0 || !(vfs.f_flag & ST_NOEXEC)) return 0;
  if (geteuid() == 0) return (st->st_mode & 0111) != 0;
  if (st->st_uid == geteuid()) return (st->st_mode & S_IXUSR) != 0;
  int allowed = 0;
  gid_t *groups = malloc(NGROUPS_MAX * sizeof *groups);
  char *acl = malloc(XATTR_SIZE_MAX);
  int n = groups && acl ? getgroups(NGROUPS_MAX, groups) : -1;
  if (n >= 0) {
    ssize_t size = fgetxattr(fd, "system.posix_acl_access", acl, XATTR_SIZE_MAX);
    if (size >= 4) allowed = list_allows(st, (const struct acl_entry *)(acl + 4), (int)((size - 4) / (ssize_t)sizeof(struct acl_entry)), groups, n);
    else if (size < 0 && (errno == ENODATA || errno == EOPNOTSUPP)) allowed = (st->st_mode & (has_group(st->st_gid, groups, n) ? S_IXGRP : S_IXOTH)) != 0;
  }
  free(groups);
  free(acl);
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

// An AppImage at `path`, open; -1 when there is none. executable: only one the caller may execute.
static int open_appimage(const char *path, int executable) {
  if (!path || !routing_appimages() || !strcmp(path, APPIMAGE_HANDLER)) return -1;
  // nonblocking: a FIFO would wait for a writer before fstat could turn it away
  int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return -1;
  struct stat st;
  unsigned char head[sizeof(Elf64_Ehdr)];
  ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (!executable || may_execute(fd, &st)) ? read(fd, head, sizeof head) : -1;
  if (n >= (ssize_t)sizeof head && !memcmp(head, ELFMAG, SELFMAG) && appimage(fd, head, n)) return fd;
  close(fd);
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

static int is_appimage(const char *path) {
  int fd = open_appimage(path, 0);
  if (fd >= 0) close(fd);
  return fd >= 0;
}

// Tells the app (SessionService's launch directory watch) that an AppImage may not run, by a link that leads to its path;
// the caller keeps its process and gets its error.
static void report_denied(const char *path) {
  int saved = errno;
  const char *dir = getenv("DD_LAUNCH_DIR");
  static int seq;
  char notice[PATH_MAX], tmp[PATH_MAX];
  if (dir && dir[0] == '/' &&
      snprintf(notice, sizeof notice, "%s/appimage-denied-%d-%d.notice", dir, (int)getpid(), __atomic_add_fetch(&seq, 1, __ATOMIC_RELAXED)) < (int)sizeof notice &&
      snprintf(tmp, sizeof tmp, "%s.tmp", notice) < (int)sizeof tmp) {
    unlink(tmp);
    if (symlink(path, tmp) == 0 && rename(tmp, notice) != 0) unlink(tmp);
  }
  errno = saved;
}

static int foreign(const char *path, int error) {
  if (!path || !strcmp(path, BINFMT_HANDLER)) return 0;
  // nonblocking: a FIFO would wait for a writer before fstat could turn it away
  int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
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

static int wanted(const char *path, int error) {
  return (error == ENOEXEC || error == ENOENT || error == EACCES) && handing_off() && foreign(path, error);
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

// Both return only when the handler could not be started

static void open_foreign(const char *path, char *const argv[], char *const envp[]) {
  int n = count(argv);
  char *args[n + 4];
  args[0] = "droiddeck-open";
  args[1] = "--exec";
  args[2] = (char *)path;
  int i = 3;
  for (int k = 1; k < n; k++) args[i++] = argv[k];
  args[i] = NULL;
  real_execve()(BINFMT_HANDLER, args, envp);
}

// The handler is given the file that was checked, open: `path` may lead to another by then, or be closed by the start
static void start_appimage(int image, const char *path, char *const argv[], char *const envp[]) {
  int held = fcntl(image, F_DUPFD, 10);  // above those a shell script uses by number
  if (held < 0) return;
  int n = count(argv), vars = count(envp);
  char *args[n + 3], *env[vars + 2], number[32];
  args[0] = "droiddeck-appimage-exec";
  args[1] = (char *)path;
  int i = 2;
  for (int k = 1; k < n; k++) args[i++] = argv[k];
  args[i] = NULL;
  snprintf(number, sizeof number, "DD_APPIMAGE_FD=%d", held);
  i = 0;
  for (int k = 0; k < vars; k++)
    if (strncmp(envp[k], "DD_APPIMAGE_FD=", 15)) env[i++] = envp[k];
  env[i++] = number;
  env[i] = NULL;
  real_execve()(APPIMAGE_HANDLER, args, env);
  close(held);
}

// -1 with errno when the program at `path` may not start, 0 when it is to start as it is
__attribute__((visibility("hidden"))) int dd_binfmt_before(const char *path, char *const argv[], char *const envp[]) {
  int image = open_appimage(path, 1);
  if (image >= 0) {
    int busy = being_written(image) || is_incomplete(image);
    if (!busy) start_appimage(image, path, argv, envp);
    close(image);
    if (busy) errno = ETXTBSY;
    return busy ? -1 : 0;
  }
  if (handing_off() && foreign(path, ENOEXEC)) open_foreign(path, argv, envp);
  return 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_retry(const char *path, char *const argv[], char *const envp[], int error) {
  if (wanted(path, error)) open_foreign(path, argv, envp);
  else if (error == EACCES && is_appimage(path)) report_denied(path);
  errno = error;
  return -1;
}

// Calls `each` on the candidates for `file` along PATH, in order, until it returns nonzero; that value, or 0
static int along_path(const char *file, int (*each)(const char *candidate, void *data), void *data) {
  const char *paths = getenv("PATH");
  if (!paths) paths = "/bin:/usr/bin";
  char candidate[PATH_MAX];
  for (const char *p = paths;; ) {
    const char *end = strchrnul(p, ':');
    int n = end > p ? snprintf(candidate, sizeof candidate, "%.*s/%s", (int)(end - p), p, file)
                    : snprintf(candidate, sizeof candidate, "%s", file);
    if (n > 0 && n < (int)sizeof candidate) {
      int r = each(candidate, data);
      if (r) return r;
    }
    if (!*end) return 0;
    p = end + 1;
  }
}

struct search {
  char *const *argv, *const *envp;
  int shell;     // a file that is no program is given to the shell, as execvp does and posix_spawnp does not
  int error;     // of the last candidate
  int refused;   // one was, for its permission
  char *denied;  // PATH_MAX: the first AppImage that was
};

// Starts a candidate as execvp and posix_spawnp do: returns 0 when the search goes on after its error
static int try_candidate(const char *candidate, void *data) {
  struct search *search = data;
  if (dd_binfmt_before(candidate, search->argv, search->envp)) {
    search->error = errno;
    return 1;
  }
  real_execve()(candidate, search->argv, search->envp);
  if (errno == ENOEXEC && search->shell) {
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
  switch (search->error) {
    case EACCES:
      search->refused = 1;
      if (!*search->denied && is_appimage(candidate)) snprintf(search->denied, PATH_MAX, "%s", candidate);
      return 0;
    case ENOENT: case ESTALE: case ENOTDIR: case ENODEV: case ETIMEDOUT: return 0;
    default: return 1;
  }
}

// execvp's search with every candidate really tried, so that an AppImage is routed when it is its turn
static int start_along_path(const char *file, char *const argv[], char *const envp[], int shell) {
  char denied[PATH_MAX] = "";
  struct search search = {argv, envp, shell, ENOENT, 0, denied};
  if (!along_path(file, try_candidate, &search) && search.refused) {
    search.error = EACCES;
    if (*denied) report_denied(denied);
  }
  errno = search.error;
  return -1;
}

static int searched(const char *file) {
  return file && *file && !strchr(file, '/') && strlen(file) <= NAME_MAX;
}

__attribute__((visibility("hidden"))) int dd_binfmt_before_search(const char *file, char *const argv[], char *const envp[]) {
  if (searched(file) && routing_appimages()) return start_along_path(file, argv, envp, 1);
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
  int runs = foreign(path, EACCES) != 0;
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

// glibc's file actions (posix/spawn_int.h), as in tools/nativeguest/hook/exec.c
struct action {
  enum { DO_CLOSE, DO_DUP2, DO_OPEN, DO_CHDIR, DO_FCHDIR, DO_CLOSEFROM, DO_TCSETPGRP } tag;
  union {
    struct { int fd, newfd; } dup2;  // fd: also of close, fchdir, closefrom and tcsetpgrp
    struct { int fd; char *path; int flags; mode_t mode; } open;
    struct { char *path; } chdir;
  };
};

#ifndef POSIX_SPAWN_SETSID
#define POSIX_SPAWN_SETSID 0x80
#endif
#define KNOWN_FLAGS (POSIX_SPAWN_RESETIDS | POSIX_SPAWN_SETPGROUP | POSIX_SPAWN_SETSIGDEF | POSIX_SPAWN_SETSIGMASK | \
                     POSIX_SPAWN_SETSCHEDPARAM | POSIX_SPAWN_SETSCHEDULER | POSIX_SPAWN_USEVFORK | POSIX_SPAWN_SETSID)

static int actions_of(const posix_spawn_file_actions_t *fa, const struct action **actions) {
  *actions = fa ? (const struct action *)fa->__actions : NULL;
  return fa ? fa->__used : 0;
}

static int known_spawn(const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr) {
  const struct action *a;
  int n = actions_of(fa, &a);
  for (int i = 0; i < n; i++)
    if ((unsigned)a[i].tag > DO_TCSETPGRP) return 0;
  short flags = 0;
  return !attr || (posix_spawnattr_getflags(attr, &flags) == 0 && !(flags & ~KNOWN_FLAGS));
}

static int names_descriptor(const struct action *a, int n, int fd) {
  for (int i = 0; i < n; i++) {
    if (a[i].tag == DO_CHDIR || a[i].tag == DO_CLOSEFROM) continue;
    if (a[i].dup2.fd == fd || (a[i].tag == DO_DUP2 && a[i].dup2.newfd == fd)) return 1;
  }
  return 0;
}

// Moves the pipe's end to a descriptor that no file action names; -1 when there is none
static int out_of_the_way(int fd, const struct action *a, int n) {
  int moved = -1;
  for (int from = 1000; from >= 0 && moved < 0; from = from == 1000 ? 3 : -1) {
    moved = fcntl(fd, F_DUPFD_CLOEXEC, from);
    while (moved >= 0 && names_descriptor(a, n, moved)) {
      int next = fcntl(fd, F_DUPFD_CLOEXEC, moved + 1), error = errno;
      close(moved);
      errno = error;
      moved = next;
    }
  }
  if (moved < 0 && !names_descriptor(a, n, fd)) return fd;
  if (moved >= 0) close(fd);
  return moved;
}

// close_range() where the system may refuse it: what is open is closed one by one then
static int close_between(unsigned first, unsigned last) {
  if (first > last || close_range(first, last, 0) == 0) return 0;
  DIR *open_now = opendir("/proc/self/fd");
  struct rlimit limit;
  if (!open_now && errno == EMFILE && getrlimit(RLIMIT_NOFILE, &limit) == 0) {
    unsigned fd = first;
    while (fd <= last && fd < limit.rlim_cur && close((int)fd) != 0) fd++;
    open_now = opendir("/proc/self/fd");
  }
  if (!open_now) return -1;
  int closed;
  do {
    closed = 0;
    rewinddir(open_now);
    for (struct dirent *entry; (entry = readdir(open_now));) {
      char *end;
      unsigned long fd = strtoul(entry->d_name, &end, 10);
      if (end == entry->d_name || *end || fd < first || fd > last || fd == (unsigned long)dirfd(open_now)) continue;
      close((int)fd);
      closed = 1;
    }
  } while (closed);
  closedir(open_now);
  return 0;
}

// What glibc's child does before its exec (posix/spawni.c); the errno of what failed, or 0
static int prepare_child(const struct action *a, int n, const posix_spawnattr_t *attr, const sigset_t *caller, int report) {
  short flags = 0;
  if (attr) posix_spawnattr_getflags(attr, &flags);
  sigset_t defaults, mask = *caller;
  sigemptyset(&defaults);
  if (flags & POSIX_SPAWN_SETSIGDEF) posix_spawnattr_getsigdefault(attr, &defaults);
  if (flags & POSIX_SPAWN_SETSIGMASK) posix_spawnattr_getsigmask(attr, &mask);
  for (int sig = 1; sig < _NSIG; sig++) {
    struct sigaction now, reset = {.sa_handler = SIG_DFL};
    if (sig == SIGKILL || sig == SIGSTOP || sigaction(sig, NULL, &now) != 0) continue;
    // SIGSYS keeps the handler that carries out system calls Android refuses, until the exec
    int caught = now.sa_handler != SIG_IGN && now.sa_handler != SIG_DFL && sig != SIGSYS;
    if (caught || (now.sa_handler == SIG_IGN && sigismember(&defaults, sig) == 1)) sigaction(sig, &reset, NULL);
  }
  struct sched_param param;
  int policy;
  if (flags & (POSIX_SPAWN_SETSCHEDPARAM | POSIX_SPAWN_SETSCHEDULER)) {
    posix_spawnattr_getschedparam(attr, &param);
    posix_spawnattr_getschedpolicy(attr, &policy);
    if (((flags & POSIX_SPAWN_SETSCHEDULER) ? sched_setscheduler(0, policy, &param) : sched_setparam(0, &param)) == -1) return errno;
  }
  if ((flags & POSIX_SPAWN_SETSID) && setsid() < 0) return errno;
  pid_t group = 0;
  if (flags & POSIX_SPAWN_SETPGROUP) posix_spawnattr_getpgroup(attr, &group);
  if ((flags & POSIX_SPAWN_SETPGROUP) && setpgid(0, group) != 0) return errno;
  if ((flags & POSIX_SPAWN_RESETIDS) && (seteuid(getuid()) != 0 || setegid(getgid()) != 0)) return errno;
  for (int i = 0; i < n; i++) {
    int fd = a[i].dup2.fd, done = 0;
    switch (a[i].tag) {
      case DO_CLOSE: close(fd); break;
      case DO_DUP2:
        // onto itself: it stays open in the program
        done = fd != a[i].dup2.newfd ? dup2(fd, a[i].dup2.newfd) : fcntl(fd, F_GETFD);
        if (done >= 0 && fd == a[i].dup2.newfd) done = fcntl(fd, F_SETFD, done & ~FD_CLOEXEC);
        break;
      case DO_OPEN: {
        close(fd);
        int opened = done = open(a[i].open.path, a[i].open.flags, a[i].open.mode);
        if (opened >= 0 && opened != fd) {
          done = dup2(opened, fd);
          int error = errno;
          close(opened);
          errno = error;
        }
        break;
      }
      case DO_CHDIR: done = chdir(a[i].chdir.path); break;
      case DO_FCHDIR: done = fchdir(fd); break;
      case DO_CLOSEFROM:
        if (fd < report) done = close_between((unsigned)fd, (unsigned)report - 1);
        if (done == 0) done = close_between((unsigned)(fd > report ? fd : report + 1), ~0u);
        break;
      case DO_TCSETPGRP: done = tcsetpgrp(fd, getpgrp()); break;
    }
    if (done < 0) return errno;
  }
  sigprocmask(SIG_SETMASK, &mask, NULL);
  return 0;
}

// posix_spawn with the start carried out by this library in the child, once its file actions are done: what a path leads
// to there, and whether it may start, is only known there
static int spawn_here(pid_t *pid, const char *file, int search, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr,
                      char *const argv[], char *const envp[]) {
  const struct action *a;
  int n = actions_of(fa, &a), cancel, ends[2], error = 0;
  sigset_t all, caller;
  real_execve();
  pthread_setcancelstate(PTHREAD_CANCEL_DISABLE, &cancel);
  if (pipe2(ends, O_CLOEXEC) != 0) {
    error = errno;
    pthread_setcancelstate(cancel, NULL);
    return error;
  }
  sigfillset(&all);
  pthread_sigmask(SIG_SETMASK, &all, &caller);
  pid_t child = fork();
  if (child == 0) {
    close(ends[0]);
    int report = out_of_the_way(ends[1], a, n);
    if (report < 0) {
      error = errno;
      report = ends[1];
    } else {
      error = prepare_child(a, n, attr, &caller, report);
    }
    if (!error) {
      if (search) {
        start_along_path(file, argv, envp, 0);
      } else if (!dd_binfmt_before(file, argv, envp)) {
        real_execve()(file, argv, envp);
        dd_binfmt_retry(file, argv, envp, errno);
      }
      error = errno;
    }
    while (write(report, &error, sizeof error) < 0 && errno == EINTR) {}
    _exit(127);
  }
  if (child < 0) error = errno;
  pthread_sigmask(SIG_SETMASK, &caller, NULL);
  close(ends[1]);
  ssize_t got = 0;
  if (child > 0) {
    while ((got = read(ends[0], &error, sizeof error)) < 0 && errno == EINTR) {}
    if (got > 0) while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
  }
  close(ends[0]);
  if (!error && pid) *pid = child;
  pthread_setcancelstate(cancel, NULL);
  return error;
}

static int ours(const char *path, void *unused) {
  (void)unused;
  return is_appimage(path) || (handing_off() && (foreign(path, ENOEXEC) || foreign(path, EACCES)));
}

// Whether a spawn may start a file this library starts. File actions can change what a path leads to: only the child sees it.
static int may_be_ours(const char *file, int search, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr) {
  const struct action *a;
  if (!watching() || !file || !known_spawn(fa, attr)) return 0;
  return actions_of(fa, &a) > 0 || (search ? along_path(file, ours, NULL) : ours(file, NULL));
}

__attribute__((visibility("hidden"))) int dd_binfmt_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa,
                                                          const posix_spawnattr_t *attr, char *const argv[], char *const envp[],
                                                          spawn_fn real) {
  return may_be_ours(path, 0, fa, attr) ? spawn_here(pid, path, 0, fa, attr, argv, envp) : real(pid, path, fa, attr, argv, envp);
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
  if (routing_appimages() && (search || strchr(file, '/')) && may_be_ours(file, search, fa, attr))
    return spawn_here(pid, file, search, fa, attr, (char *const *)adjusted, envp);
  return real(pid, file, fa, attr, (char *const *)adjusted, envp);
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
