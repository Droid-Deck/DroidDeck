#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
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

static int appimage_file(const char *path, int executable) {
  if (!path || !routing_appimages() || !strcmp(path, APPIMAGE_HANDLER)) return 0;
  // nonblocking: a FIFO would wait for a writer before fstat could turn it away
  int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return 0;
  struct stat st;
  unsigned char head[sizeof(Elf64_Ehdr)];
  ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (!executable || (st.st_mode & 0111)) ? read(fd, head, sizeof head) : -1;
  int found = n >= (ssize_t)sizeof head && !memcmp(head, ELFMAG, SELFMAG) && appimage(fd, head, n);
  close(fd);
  return found;
}

static int routed_appimage(const char *path) {
  return appimage_file(path, 1);
}

static int denied_appimage(const char *path, int error) {
  return error == EACCES && appimage_file(path, 0);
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

static const char *handler_args(char **args, const char *path, char *const argv[], int n) {
  int i = 0;
  const char *handler = BINFMT_HANDLER;
  if (routed_appimage(path)) {
    handler = APPIMAGE_HANDLER;
    args[i++] = "droiddeck-appimage-exec";
  } else {
    args[i++] = "droiddeck-open";
    args[i++] = "--exec";
  }
  args[i++] = (char *)path;
  for (int k = 1; k < n; k++) args[i++] = argv[k];
  args[i] = NULL;
  return handler;
}

static void hand_off(const char *path, char *const argv[], char *const envp[]) {
  static int (*real)(const char *, char *const[], char *const[]);
  if (!real) real = (int (*)(const char *, char *const[], char *const[]))dlsym(RTLD_NEXT, "execve");
  int n = count(argv);
  char *args[n + 4];
  real(handler_args(args, path, argv, n), args, envp);
}

static int spawn_handler(pid_t *pid, const char *path, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr,
                         char *const argv[], char *const envp[], spawn_fn real) {
  int n = count(argv);
  char *args[n + 4];
  const char *handler = handler_args(args, path, argv, n);
  return real(pid, handler, fa, attr, args, envp);
}

__attribute__((visibility("hidden"))) void dd_binfmt_before(const char *path, char *const argv[], char *const envp[]) {
  if (routed_appimage(path) || (handing_off() && foreign(path, ENOEXEC))) hand_off(path, argv, envp);
}

__attribute__((visibility("hidden"))) int dd_binfmt_retry(const char *path, char *const argv[], char *const envp[], int error) {
  if (wanted(path, error)) hand_off(path, argv, envp);
  else if (denied_appimage(path, error)) report_denied(path);
  errno = error;
  return -1;
}

__attribute__((visibility("hidden"))) void dd_binfmt_before_search(const char *file, char *const argv[], char *const envp[]) {
  char path[PATH_MAX];
  if (watching() && dd_program_lookup(file, path, sizeof path)) dd_binfmt_before(path, argv, envp);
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
  if (routed_appimage(path) || (handing_off() && foreign(path, ENOEXEC))) return spawn_handler(pid, path, fa, attr, argv, envp, real);
  int error = real(pid, path, fa, attr, argv, envp);
  if (error && wanted(path, error)) return spawn_handler(pid, path, fa, attr, argv, envp, real);
  if (error && denied_appimage(path, error)) report_denied(path);
  return error;
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
  char resolved[PATH_MAX];
  const char *path = dd_program_lookup(file, resolved, sizeof resolved) ? resolved : file;
  char *const *adjusted = dd_webhelper_argv(path, argv, envp);
  static int (*real)(const char *, char *const[], char *const[]);
  if (!real) real = (int (*)(const char *, char *const[], char *const[]))dlsym(RTLD_NEXT, "execvpe");
  dd_binfmt_before_search(file, (char *const *)adjusted, envp);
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

static int is_appimage_candidate(const char *candidate, void *data) {
  (void)data;
  return routed_appimage(candidate);
}

struct path_spawn {
  pid_t *pid;
  const posix_spawn_file_actions_t *fa;
  const posix_spawnattr_t *attr;
  char *const *argv, *const *envp;
  spawn_fn spawn;
  int error;
};

static int spawn_candidate(const char *candidate, void *data) {
  struct path_spawn *s = data;
  int error = dd_binfmt_spawn(s->pid, candidate, s->fa, s->attr, (char *const *)s->argv, (char *const *)s->envp, s->spawn);
  switch (error) {
  case 0:
    return 1;
  case EACCES:
    s->error = EACCES;
    return 0;
  // the errors glibc's posix_spawnp goes on along PATH after
  case ENOENT: case ESTALE: case ENOTDIR: case ENODEV: case ETIMEDOUT:
    return 0;
  default:
    s->error = error;
    return -1;
  }
}

int posix_spawnp(pid_t *pid, const char *file, const posix_spawn_file_actions_t *fa, const posix_spawnattr_t *attr,
                 char *const argv[], char *const envp[]) {
  char path[PATH_MAX];
  int found = dd_program_lookup(file, path, sizeof path);
  char *const *adjusted = dd_webhelper_argv(found ? path : file, argv, envp);
  static spawn_fn real, spawn;
  if (!real) real = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawnp");
  if (!spawn) spawn = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
  // an AppImage anywhere along PATH, where the search may reach it after a program that fails: the search is done
  // here, the way posix_spawnp does it, so that the AppImage is routed
  if (found && routing_appimages() && !strchr(file, '/') && along_path(file, is_appimage_candidate, NULL)) {
    struct path_spawn s = { pid, fa, attr, adjusted, envp, spawn, ENOENT };
    return along_path(file, spawn_candidate, &s) > 0 ? 0 : s.error;
  }
  // only AppImages are routed: anything else keeps posix_spawnp's own search, which goes on along PATH past a program that fails
  if (!found || !watching() || (!handing_off() && !routed_appimage(path))) {
    int error = real(pid, file, fa, attr, (char *const *)adjusted, envp);
    if (error && found && denied_appimage(path, error)) report_denied(path);
    return error;
  }
  return dd_binfmt_spawn(pid, path, fa, attr, (char *const *)adjusted, envp, spawn);
}

#else

__attribute__((visibility("hidden"))) int dd_binfmt_runnable(const char *path, int mode) {
  (void)path, (void)mode;
  return 0;
}

__attribute__((visibility("hidden"))) void dd_binfmt_before(const char *path, char *const argv[], char *const envp[]) {
  (void)path, (void)argv, (void)envp;
}

__attribute__((visibility("hidden"))) int dd_binfmt_retry(const char *path, char *const argv[], char *const envp[], int error) {
  (void)path, (void)argv, (void)envp;
  errno = error;
  return -1;
}

__attribute__((visibility("hidden"))) void dd_binfmt_before_search(const char *file, char *const argv[], char *const envp[]) {
  (void)file, (void)argv, (void)envp;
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
