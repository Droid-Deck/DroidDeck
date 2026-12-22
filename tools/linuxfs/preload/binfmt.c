#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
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

static int along_path(const char *file, int (*each)(const char *candidate, void *data), void *data);
static int stops_search(const char *candidate, void *data);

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

// Whether the caller may execute the file by its mode: storage mounted noexec does not count against it
static int may_execute(int fd, const char *path, const struct stat *st) {
  if (access_now(path) == 0) return 1;
  struct statvfs vfs;
  if (fstatvfs(fd, &vfs) != 0 || !(vfs.f_flag & ST_NOEXEC)) return 0;
  if (geteuid() == 0) return (st->st_mode & 0111) != 0;
  if (st->st_uid == geteuid()) return (st->st_mode & S_IXUSR) != 0;
  int member = st->st_gid == getegid();
  gid_t groups[256];
  int n = getgroups(256, groups);
  for (int i = 0; i < n && !member; i++) member = groups[i] == st->st_gid;
  return (st->st_mode & (member ? S_IXGRP : S_IXOTH)) != 0;
}

// "device:inode" of the file that was looked at
#define SEEN_SIZE 48

// Whether a program has the file open for writing: the kernel starts no such file (ETXTBSY). It gives a read lease
// under the same condition, and only to the file's owner.
static int being_written(int fd) {
  fcntl(fd, F_SETSIG, SIGURG);  // sent when the lease is broken: SIGIO, its default, would end this program
  if (fcntl(fd, F_SETLEASE, F_RDLCK) != 0) return errno == EAGAIN;
  fcntl(fd, F_SETLEASE, F_UNLCK);
  return 0;
}

// 1 for an AppImage, -1 for one that a program has open for writing, which the kernel would not start (ETXTBSY)
static int appimage_file(const char *path, int executable, char *seen) {
  if (!path || !routing_appimages() || !strcmp(path, APPIMAGE_HANDLER)) return 0;
  // nonblocking: a FIFO would wait for a writer before fstat could turn it away
  int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return 0;
  struct stat st;
  unsigned char head[sizeof(Elf64_Ehdr)];
  ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (!executable || may_execute(fd, path, &st)) ? read(fd, head, sizeof head) : -1;
  int found = n >= (ssize_t)sizeof head && !memcmp(head, ELFMAG, SELFMAG) && appimage(fd, head, n);
  if (found && executable && being_written(fd)) found = -1;
  if (found && seen) snprintf(seen, SEEN_SIZE, "%llu:%llu", (unsigned long long)st.st_dev, (unsigned long long)st.st_ino);
  close(fd);
  return found;
}

static int routed_appimage(const char *path, char *seen) {
  return appimage_file(path, 1, seen);
}

static int denied_appimage(const char *path, int error) {
  return error == EACCES && appimage_file(path, 0, NULL);
}

// Tells the app (SessionService's launch directory watch) that an AppImage may not run; the caller
// keeps its process and gets its error.
static void report_denied(const char *path) {
  int saved = errno;
  dprintf(2, "droiddeck-appimage-exec: %s has no permission to run\n", path);
  const char *dir = getenv("DD_LAUNCH_DIR");
  static int seq;
  char notice[PATH_MAX], tmp[PATH_MAX];
  if (dir && dir[0] == '/' &&
      snprintf(notice, sizeof notice, "%s/appimage-denied-%d-%d.notice", dir, (int)getpid(), __atomic_add_fetch(&seq, 1, __ATOMIC_RELAXED)) < (int)sizeof notice &&
      snprintf(tmp, sizeof tmp, "%s.tmp", notice) < (int)sizeof tmp) {
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd >= 0) {
      size_t n = strlen(path);
      int ok = write(fd, path, n) == (ssize_t)n && write(fd, "\n", 1) == 1;
      close(fd);
      if (!ok || rename(tmp, notice) != 0) unlink(tmp);
    }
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

// handler_of() for an AppImage that is being written: ETXTBSY
static const char busy[] = "";

// The handler for a path about to be run, NULL when it runs as it is. Asked once: the file may change meanwhile.
static const char *handler_of(const char *path, char *seen) {
  int routed = routed_appimage(path, seen);
  if (routed) return routed < 0 ? busy : APPIMAGE_HANDLER;
  return handing_off() && foreign(path, ENOEXEC) ? BINFMT_HANDLER : NULL;
}

static void handler_args(const char *handler, char **args, const char *path, const char *seen, char *const argv[], int n) {
  int i = 0;
  if (!strcmp(handler, APPIMAGE_HANDLER)) {
    args[i++] = "droiddeck-appimage-exec";
    args[i++] = "--seen";
    args[i++] = (char *)seen;
  } else {
    args[i++] = "droiddeck-open";
    args[i++] = "--exec";
  }
  args[i++] = (char *)path;
  for (int k = 1; k < n; k++) args[i++] = argv[k];
  args[i] = NULL;
}

// Returns only when it failed: 0, or -1 with the error the caller is to get
static int hand_off(const char *handler, const char *path, const char *seen, char *const argv[], char *const envp[]) {
  if (handler == busy) {
    errno = ETXTBSY;
    return -1;
  }
  static int (*real)(const char *, char *const[], char *const[]);
  if (!real) real = (int (*)(const char *, char *const[], char *const[]))dlsym(RTLD_NEXT, "execve");
  int n = count(argv);
  char *args[n + 6];
  handler_args(handler, args, path, seen, argv, n);
  real(handler, args, envp);
  return 0;
}

// The folder file actions have the child change to, kept in the part of them glibc leaves unused, which
// posix_spawn_file_actions_init() clears. NULL: none; unknown_dir: one that cannot be told from here.
static char unknown_dir[1];
#define CHILD_DIR(fa) (&(fa)->__pad[sizeof (fa)->__pad / sizeof *(fa)->__pad - 4])

// The descriptors the file actions open anew in the child, one bit each; the last bit stands for all from there on
#define REBOUND_FDS 256
static void rebinds(posix_spawn_file_actions_t *fa, int fd) {
  if (fd >= REBOUND_FDS) fd = REBOUND_FDS - 1;
  if (fd >= 0) fa->__pad[fd / 32] |= (int)(1u << fd % 32);
}

static int rebound(const posix_spawn_file_actions_t *fa, int fd) {
  if (fd >= REBOUND_FDS) fd = REBOUND_FDS - 1;
  return fd < 0 || ((unsigned)fa->__pad[fd / 32] >> fd % 32 & 1);
}

static char *child_dir(const posix_spawn_file_actions_t *fa) {
  char *dir;
  memcpy(&dir, CHILD_DIR(fa), sizeof dir);
  return dir;
}

static void set_child_dir(posix_spawn_file_actions_t *fa, char *dir) {
  char *before = child_dir(fa);
  if (before != unknown_dir) free(before);
  memcpy(CHILD_DIR(fa), &dir, sizeof dir);
}

static int add_chdir(const char *name, posix_spawn_file_actions_t *fa, const char *path) {
  int (*real)(posix_spawn_file_actions_t *, const char *) = (int (*)(posix_spawn_file_actions_t *, const char *))dlsym(RTLD_NEXT, name);
  int error = real ? real(fa, path) : ENOSYS;
  if (error) return error;
  char *before = child_dir(fa), *dir = NULL;
  if (*path == '/' || (*path && !before)) dir = strdup(path);
  else if (*path && before != unknown_dir && asprintf(&dir, "%s/%s", before, path) < 0) dir = NULL;
  set_child_dir(fa, dir ? dir : unknown_dir);
  return 0;
}

static int add_fchdir(const char *name, posix_spawn_file_actions_t *fa, int fd) {
  int (*real)(posix_spawn_file_actions_t *, int) = (int (*)(posix_spawn_file_actions_t *, int))dlsym(RTLD_NEXT, name);
  int error = real ? real(fa, fd) : ENOSYS;
  if (error) return error;
  char *dir = NULL;
  if (!rebound(fa, fd) && asprintf(&dir, "/proc/self/fd/%d", fd) < 0) dir = NULL;
  set_child_dir(fa, dir ? dir : unknown_dir);
  return 0;
}

int posix_spawn_file_actions_adddup2(posix_spawn_file_actions_t *fa, int fd, int newfd) {
  static int (*real)(posix_spawn_file_actions_t *, int, int);
  if (!real) real = (int (*)(posix_spawn_file_actions_t *, int, int))dlsym(RTLD_NEXT, "posix_spawn_file_actions_adddup2");
  int error = real(fa, fd, newfd);
  if (!error && fd != newfd) rebinds(fa, newfd);
  return error;
}

int posix_spawn_file_actions_addchdir_np(posix_spawn_file_actions_t *fa, const char *path) {
  return add_chdir("posix_spawn_file_actions_addchdir_np", fa, path);
}

int posix_spawn_file_actions_addfchdir_np(posix_spawn_file_actions_t *fa, int fd) {
  return add_fchdir("posix_spawn_file_actions_addfchdir_np", fa, fd);
}

// The same under their POSIX.1-2024 names, in newer versions of glibc
int posix_spawn_file_actions_addchdir(posix_spawn_file_actions_t *fa, const char *path) {
  return add_chdir("posix_spawn_file_actions_addchdir", fa, path);
}

int posix_spawn_file_actions_addfchdir(posix_spawn_file_actions_t *fa, int fd) {
  return add_fchdir("posix_spawn_file_actions_addfchdir", fa, fd);
}

int posix_spawn_file_actions_destroy(posix_spawn_file_actions_t *fa) {
  static int (*real)(posix_spawn_file_actions_t *);
  if (!real) real = (int (*)(posix_spawn_file_actions_t *))dlsym(RTLD_NEXT, "posix_spawn_file_actions_destroy");
  set_child_dir(fa, NULL);
  return real(fa);
}

// Where the file the child finds at `path` is from here, NULL when that is not known
static const char *from_here(const char *path, const posix_spawn_file_actions_t *fa, char *out) {
  char *dir = fa && path && path[0] != '/' ? child_dir(fa) : NULL;
  if (!dir) return path;
  return dir != unknown_dir && snprintf(out, PATH_MAX, "%s/%s", dir, path) < PATH_MAX ? out : NULL;
}

static int spawn_handler(const char *handler, pid_t *pid, const char *path, const char *seen, const posix_spawn_file_actions_t *fa,
                         const posix_spawnattr_t *attr, char *const argv[], char *const envp[], spawn_fn real) {
  if (handler == busy) {
    // the file actions are carried out as before any start; a name that is too long then never starts
    char never[PATH_MAX + 1];
    memset(never, 'x', PATH_MAX);
    never[PATH_MAX] = 0;
    int error = real(pid, never, fa, attr, argv, envp);
    return error == ENAMETOOLONG ? ETXTBSY : error;
  }
  int n = count(argv);
  char *args[n + 6];
  handler_args(handler, args, path, seen, argv, n);
  return real(pid, handler, fa, attr, args, envp);
}

__attribute__((visibility("hidden"))) int dd_binfmt_before(const char *path, char *const argv[], char *const envp[]) {
  char seen[SEEN_SIZE];
  const char *handler = handler_of(path, seen);
  return handler ? hand_off(handler, path, seen, argv, envp) : 0;
}

__attribute__((visibility("hidden"))) int dd_binfmt_retry(const char *path, char *const argv[], char *const envp[], int error) {
  if (wanted(path, error)) hand_off(BINFMT_HANDLER, path, NULL, argv, envp);
  else if (denied_appimage(path, error)) report_denied(path);
  errno = error;
  return -1;
}

__attribute__((visibility("hidden"))) int dd_binfmt_before_search(const char *file, char *const argv[], char *const envp[]) {
  char path[PATH_MAX], seen[SEEN_SIZE];
  if (file && *file && !strchr(file, '/') && routing_appimages()) {
    // the search may reach an AppImage after a program that cannot start (posix_spawnp below)
    const char *handler = along_path(file, stops_search, path) == 1 ? handler_of(path, seen) : NULL;
    return handler ? hand_off(handler, path, seen, argv, envp) : 0;
  }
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

__attribute__((visibility("hidden"))) int dd_binfmt_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa,
                                                          const posix_spawnattr_t *attr, char *const argv[], char *const envp[],
                                                          spawn_fn real) {
  char joined[PATH_MAX], seen[SEEN_SIZE];
  const char *here = from_here(path, fa, joined);
  const char *handler = handler_of(here, seen);
  if (handler) return spawn_handler(handler, pid, path, seen, fa, attr, argv, envp, real);
  int error = real(pid, path, fa, attr, argv, envp);
  if (error && wanted(here, error)) return spawn_handler(BINFMT_HANDLER, pid, path, NULL, fa, attr, argv, envp, real);
  if (error && denied_appimage(here, error)) report_denied(here);
  return error;
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
  char resolved[PATH_MAX];
  const char *path = dd_program_lookup(file, resolved, sizeof resolved) ? resolved : file;
  char *const *adjusted = dd_webhelper_argv(path, argv, envp);
  static int (*real)(const char *, char *const[], char *const[]);
  if (!real) real = (int (*)(const char *, char *const[], char *const[]))dlsym(RTLD_NEXT, "execvpe");
  if (dd_binfmt_before_search(file, (char *const *)adjusted, envp)) return -1;
  real(file, (char *const *)adjusted, envp);
  return dd_binfmt_after_search(file, (char *const *)adjusted, envp, errno);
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

// What execve() of a file would do, as posix_spawnp's search along PATH sees it: start it, fail so that the
// search goes on (no such file, no permission: ENOENT, EACCES and the like), or fail so that it ends there
// (ENOEXEC, ELIBBAD, ELOOP)
enum { RUN_STARTS, RUN_SKIPPED, RUN_ENDS };

static int how_it_runs(const char *path, int depth);

// Whether how_it_runs() looked at an interpreter whose name depends on the current folder
static __thread int relative_interpreter;

// What a file that cannot be started for `error` does to the search: glibc's posix_spawnp goes on after these
static int refused(int error) {
  switch (error) {
    case EACCES: case ENOENT: case ESTALE: case ENOTDIR: case ENODEV: case ETIMEDOUT: return RUN_SKIPPED;
    default: return RUN_ENDS;
  }
}

// RUN_STARTS when `path` is a file the caller may execute
static int executable_file(const char *path) {
  struct stat st;
  if (stat(path, &st) != 0) return refused(errno);
  if (!S_ISREG(st.st_mode)) return RUN_SKIPPED;  // EACCES
  return access_now(path) == 0 ? RUN_STARTS : refused(errno);
}

#if defined(__aarch64__)
#define NATIVE_MACHINE EM_AARCH64
#else
#define NATIVE_MACHINE EM_X86_64
#endif

// The kernel opens a "#!" line's interpreter, or an ELF program's PT_INTERP, and starts it in turn
static int interpreter_runs(const char *interp, int elf, int depth) {
  if (interp[0] != '/') relative_interpreter = 1;
  int found = executable_file(interp);
  if (found != RUN_STARTS) return found;
  if (!elf) return how_it_runs(interp, depth + 1);
  int fd = open(interp, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return RUN_STARTS;  // the kernel reads what the caller may not
  unsigned char magic[SELFMAG];
  ssize_t n = read(fd, magic, sizeof magic);
  close(fd);
  return n == SELFMAG && !memcmp(magic, ELFMAG, SELFMAG) ? RUN_STARTS : RUN_ENDS;  // ELIBBAD
}

static int how_it_runs(const char *path, int depth) {
  if (depth > 5) return RUN_ENDS;  // ELOOP, as the kernel counts nested interpreters
  int found = executable_file(path);
  if (found != RUN_STARTS) return found;
  int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return RUN_STARTS;  // execute-only: the kernel starts it all the same
  unsigned char head[256];
  ssize_t n = read(fd, head, sizeof head);
  char interp[PATH_MAX];
  int result = RUN_STARTS;
  if (n >= 2 && head[0] == '#' && head[1] == '!') {
    ssize_t at = 2, len = 0;
    while (at < n && (head[at] == ' ' || head[at] == '\t')) at++;
    while (at < n && head[at] && head[at] != ' ' && head[at] != '\t' && head[at] != '\n') interp[len++] = (char)head[at++];
    interp[len] = 0;
    // ENOEXEC: "#!" alone, or a name that goes on past the 256 bytes the kernel reads
    result = len == 0 || at == (ssize_t)sizeof head ? RUN_ENDS : interpreter_runs(interp, 0, depth);
  } else if (n >= (ssize_t)sizeof(Elf64_Ehdr) && !memcmp(head, ELFMAG, SELFMAG) && head[EI_CLASS] == ELFCLASS64) {
    Elf64_Ehdr eh;
    memcpy(&eh, head, sizeof eh);
    // the kernel reads the whole table, of 64K at most, before it looks for the interpreter
    size_t table = (size_t)eh.e_phnum * sizeof(Elf64_Phdr);
    char last;
    if (eh.e_machine != NATIVE_MACHINE || (eh.e_type != ET_EXEC && eh.e_type != ET_DYN) || eh.e_phentsize != sizeof(Elf64_Phdr) ||
        table == 0 || table > 65536 || pread(fd, &last, 1, (off_t)(eh.e_phoff + table - 1)) != 1) {
      close(fd);
      return RUN_ENDS;  // ENOEXEC
    }
    for (int i = 0; i < eh.e_phnum; i++) {
      Elf64_Phdr ph;
      if (pread(fd, &ph, sizeof ph, (off_t)(eh.e_phoff + (uint64_t)i * eh.e_phentsize)) != (ssize_t)sizeof ph) break;
      if (ph.p_type != PT_INTERP) continue;
      result = RUN_ENDS;  // ENOEXEC, EIO
      if (ph.p_filesz < 2 || ph.p_filesz > sizeof interp) break;
      if (pread(fd, interp, ph.p_filesz, (off_t)ph.p_offset) != (ssize_t)ph.p_filesz || interp[ph.p_filesz - 1]) break;
      result = interpreter_runs(interp, 1, depth);
      break;
    }
  }
  if (result == RUN_SKIPPED && being_written(fd)) result = RUN_ENDS;
  close(fd);
  return result;
}

// The candidate along PATH where the search of execvp and posix_spawnp stops, into `data` (PATH_MAX): the first
// that starts or that ends the search with its error (execvp gives one that is ENOEXEC to the shell). An AppImage
// DroidDeck routes starts through its handler, whatever interpreter it names.
static int stops_search(const char *candidate, void *data) {
  if (!routed_appimage(candidate, NULL) && how_it_runs(candidate, 0) == RUN_SKIPPED) return 0;
  snprintf((char *)data, PATH_MAX, "%s", candidate);
  return 1;
}

// Set, beside CHILD_DIR, in file actions that open a program for writing, or a relative path, which may be one in the
// child's folder: the child then has it open when it is to start.
#define WRITES_PROGRAM(fa) ((fa)->__pad[sizeof (fa)->__pad / sizeof *(fa)->__pad - 1])

int posix_spawn_file_actions_addopen(posix_spawn_file_actions_t *fa, int fd, const char *path, int flags, mode_t mode) {
  static int (*real)(posix_spawn_file_actions_t *, int, const char *, int, mode_t);
  if (!real) real = (int (*)(posix_spawn_file_actions_t *, int, const char *, int, mode_t))dlsym(RTLD_NEXT, "posix_spawn_file_actions_addopen");
  struct stat st;
  int saved = errno;
  if ((flags & O_ACCMODE) != O_RDONLY && routing_appimages() &&
      (path[0] != '/' || (stat(path, &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & 0111))))
    WRITES_PROGRAM(fa) = 1;
  errno = saved;
  int error = real(fa, fd, path, flags, mode);
  if (!error) rebinds(fa, fd);
  return error;
}

// stops_search() for a posix_spawnp with file actions: they may change the folder in which the child looks up a
// PATH entry or an interpreter that is not absolute, so that search is left to it (-1)
static int starts(const char *candidate, void *data) {
  if (candidate[0] != '/') return -1;
  relative_interpreter = 0;
  int found = stops_search(candidate, data);
  return relative_interpreter ? -1 : found;
}

// starts() for file actions that open a program for writing: ETXTBSY, if it is this one
static int starts_writing(const char *candidate, void *data) {
  int found = starts(candidate, data);
  return !found && executable_file(candidate) == RUN_STARTS ? -1 : found;
}

int posix_spawnp(pid_t *pid, const char *file, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr,
                 char *const argv[], char *const envp[]) {
  char path[PATH_MAX];
  int found = dd_program_lookup(file, path, sizeof path);
  char *const *adjusted = dd_webhelper_argv(found ? path : file, argv, envp);
  static spawn_fn real, spawn;
  if (!real) real = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawnp");
  if (!spawn) spawn = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
  // the search may reach an AppImage after a program that cannot start: it is routed when it is the one that
  // would start. Looked at, not tried: each try would carry out the file actions again (an O_EXCL open fails).
  char starting[PATH_MAX], joined[PATH_MAX], seen[SEEN_SIZE];
  const char *handler;
  int searching = found && routing_appimages() && !strchr(file, '/');
  if (searching && along_path(file, !fa ? stops_search : WRITES_PROGRAM(fa) ? starts_writing : starts, starting) == 1 && (handler = handler_of(starting, seen)))
    return spawn_handler(handler, pid, starting, seen, fa, attr, (char *const *)adjusted, envp, spawn);
  const char *here = found ? from_here(path, fa, joined) : NULL;
  if (found && !searching && !handing_off() && (handler = handler_of(here, seen)))
    return spawn_handler(handler, pid, path, seen, fa, attr, (char *const *)adjusted, envp, spawn);
  // only AppImages are routed: anything else keeps posix_spawnp's own search, which goes on along PATH past a program that fails
  if (!found || searching || !handing_off()) {
    int error = real(pid, file, fa, attr, (char *const *)adjusted, envp);
    if (error && found && denied_appimage(here, error)) report_denied(here);
    return error;
  }
  return dd_binfmt_spawn(pid, path, fa, attr, (char *const *)adjusted, envp, spawn);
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
