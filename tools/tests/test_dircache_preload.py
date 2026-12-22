import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

FAKE = r"""
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/inotify.h>
#include <unistd.h>

int real_opendirs;
int real_accesses;
int real_stats;

static void coarse(const char *path, struct stat *st) {
  if (getenv("COARSE") && strstr(path, "/fuse/") && S_ISDIR(st->st_mode)) {
    st->st_mtim = st->st_ctim = (struct timespec){1, 0};
    st->st_size = 4096;
    st->st_nlink = 1;
  }
}

static const char *fold_case(const char *path, char *folded, size_t size) {
  const char *fold = getenv("FOLD");
  const char *upper = fold ? strstr(path, "/STEAMAPPS") : NULL;
  if (!upper && fold && !strcmp(fold, "all")) upper = strcasestr(path, "/steamapps/");
  if (!upper || strlen(path) >= size) return path;
  strcpy(folded, path);
  memcpy(folded + (upper - path) + 1, "steamapps", 9);
  if (!strcmp(fold, "all"))
    for (char *c = folded + (upper - path); *c; c++) if (*c >= 'A' && *c <= 'Z') *c += 'a' - 'A';
  return folded;
}

static int fold_stat(const char *name, const char *path, struct stat *st) {
  int (*next)(const char *, struct stat *) = dlsym(RTLD_NEXT, name);
  char folded[4096];
  if (strstr(path, "/fuse/")) real_stats++;
  int r = next(path, st);
  if (r != 0) r = next(fold_case(path, folded, sizeof(folded)), st);
  return r;
}

int stat(const char *path, struct stat *st) {
  int r = fold_stat("stat", path, st);
  if (r == 0) coarse(path, st);
  return r;
}

int lstat(const char *path, struct stat *st) {
  return fold_stat("lstat", path, st);
}

int __xstat64(int version, const char *path, struct stat64 *st) {
  static int (*next)(int, const char *, struct stat64 *);
  if (!next) next = dlsym(RTLD_NEXT, "__xstat64");
  if (strstr(path, "/fuse/")) real_stats++;
  return next ? next(version, path, st) : stat64(path, st);
}

int fstat(int fd, struct stat *st) {
  static int (*next)(int, struct stat *);
  if (!next) next = dlsym(RTLD_NEXT, "fstat");
  char link[64], path[4096];
  snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
  ssize_t n = readlink(link, path, sizeof(path) - 1);
  path[n > 0 ? n : 0] = 0;
  int r = next(fd, st);
  if (r == 0) coarse(path, st);
  return r;
}

int fstatfs(int fd, struct statfs *out) {
  static int (*next)(int, struct statfs *);
  if (!next) next = dlsym(RTLD_NEXT, "fstatfs");
  char link[64], path[4096];
  snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
  ssize_t n = readlink(link, path, sizeof(path) - 1);
  path[n > 0 ? n : 0] = 0;
  int r = next(fd, out);
  if (r == 0 && strstr(path, "/fuse/")) out->f_type = 0x65735546;
  return r;
}

int inotify_add_watch(int fd, const char *path, uint32_t mask) {
  static int (*next)(int, const char *, uint32_t);
  if (!next) next = dlsym(RTLD_NEXT, "inotify_add_watch");
  if (getenv("NOFOLLOW_FAIL") && (mask & IN_DONT_FOLLOW)) {
    errno = ENOSPC;
    return -1;
  }
  if (getenv("NESTED") && (mask & IN_ONLYDIR)) {
    static DIR *(*uncounted)(const char *);
    if (!uncounted) uncounted = dlsym(RTLD_NEXT, "opendir");
    mkdir(path, 0755);
    DIR *d = uncounted("/proc/self/fd");
    while (d && readdir(d)) {}
    if (d) closedir(d);
  }
  return next(fd, path, mask);
}

int remove(const char *path) {
  static int (*next)(const char *);
  if (!next) next = dlsym(RTLD_NEXT, "remove");
  if (!getenv("NESTED")) return next(path);
  if (unlink(path) == 0) return 0;
  return errno == EISDIR ? rmdir(path) : -1;
}

int statfs(const char *path, struct statfs *out) {
  static int (*next)(const char *, struct statfs *);
  if (!next) next = dlsym(RTLD_NEXT, "statfs");
  int r = next(path, out);
  if (r == 0 && strstr(path, "/fuse/")) out->f_type = 0x65735546;
  return r;
}

DIR *opendir(const char *path) {
  static DIR *(*next)(const char *);
  if (!next) next = dlsym(RTLD_NEXT, "opendir");
  if (getenv("FASTPATH")) {
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
    DIR *d = fd < 0 ? NULL : fdopendir(fd);
    if (d == NULL && fd >= 0) close(fd);
    return d;
  }
  real_opendirs++;
  return next(path);
}

int faccessat(int dirfd, const char *path, int mode, int flags) {
  static int (*next)(int, const char *, int, int);
  if (!next) next = dlsym(RTLD_NEXT, "faccessat");
  if (strstr(path, "/fuse/")) real_accesses++;
  return next(dirfd, path, mode, flags);
}

DIR *fdopendir(int fd) {
  static DIR *(*next)(int);
  if (!next) next = dlsym(RTLD_NEXT, "fdopendir");
  real_opendirs++;
  return next(fd);
}
"""

PROGRAM = r"""
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static int by_name(const void *a, const void *b) { return strcmp(*(char *const *)a, *(char *const *)b); }

static void print(char **names, int n) {
  qsort(names, n, sizeof(*names), by_name);
  for (int i = 0; i < n; i++) printf("%s%s", i ? "," : "", names[i]);
  printf("\n");
}

static void list(const char *dir) {
  char *names[256];
  int n = 0;
  DIR *d = opendir(dir);
  struct dirent *e;
  while (d && (e = readdir(d)))
    if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..")) names[n++] = strdup(e->d_name);
  if (d) closedir(d);
  print(names, n);
}

static void raw(const char *dir) {
  char buf[8192], *names[256];
  int n = 0, fd = open(dir, O_RDONLY | O_DIRECTORY);
  long k;
  while ((k = syscall(SYS_getdents64, fd, buf, sizeof(buf))) > 0) {
    for (long off = 0; off < k;) {
      struct dirent64 *e = (struct dirent64 *)(buf + off);
      if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..")) names[n++] = strdup(e->d_name);
      off += e->d_reclen;
    }
  }
  close(fd);
  print(names, n);
}

static const char *stress_dir;
static int stop;
static int taken = -1;

static void *reader(void *arg) {
  (void)arg;
  while (!__atomic_load_n(&stop, __ATOMIC_ACQUIRE)) {
    DIR *d = opendir(stress_dir);
    struct dirent *e;
    while (d && (e = readdir(d)))
      if (e->d_reclen == 0) abort();
    if (d) closedir(d);
  }
  return NULL;
}

static void stress(const char *dir) {
  pthread_t t[4];
  char a[4096], b[4096];
  stress_dir = dir;
  for (int i = 0; i < 4; i++) pthread_create(&t[i], NULL, reader, NULL);
  for (int i = 0; i < 300; i++) {
    snprintf(a, sizeof(a), "%s/s%d", dir, i);
    snprintf(b, sizeof(b), "%s/t%d", dir, i);
    close(open(a, O_WRONLY | O_CREAT, 0644));
    rename(a, b);
    if (i % 3 == 0) unlink(b);
  }
  __atomic_store_n(&stop, 1, __ATOMIC_RELEASE);
  for (int i = 0; i < 4; i++) pthread_join(t[i], NULL);
}

int main(int argc, char **argv) {
  int *opens = dlsym(RTLD_DEFAULT, "real_opendirs");
  int *accesses = dlsym(RTLD_DEFAULT, "real_accesses");
  int *stats = dlsym(RTLD_DEFAULT, "real_stats");
  for (int i = 1; i < argc; i++) {
    const char *op = argv[i], *a = argv[i + 1];
    if (!strcmp(op, "list")) { list(a); i++; }
    else if (!strcmp(op, "raw")) { raw(a); i++; }
    else if (!strcmp(op, "create")) { close(open(a, O_WRONLY | O_CREAT, 0644)); i++; }
    else if (!strcmp(op, "sneak")) { close((int)syscall(SYS_openat, AT_FDCWD, a, O_WRONLY | O_CREAT, 0644)); i++; }
    else if (!strcmp(op, "sneak-unlink")) { syscall(SYS_unlinkat, AT_FDCWD, a, 0); i++; }
    else if (!strcmp(op, "sneak-rename")) { syscall(SYS_renameat, AT_FDCWD, a, AT_FDCWD, argv[i + 2]); i += 2; }
    else if (!strcmp(op, "sneak-mkdir")) { syscall(SYS_mkdirat, AT_FDCWD, a, 0755); i++; }
    else if (!strcmp(op, "pause")) {
      char line[16];
      printf("ready\n");
      fflush(stdout);
      if (!fgets(line, sizeof(line), stdin)) return 1;
    }
    else if (!strcmp(op, "unlink")) { unlink(a); i++; }
    else if (!strcmp(op, "remove")) { remove(a); i++; }
    else if (!strcmp(op, "mkdir")) { mkdir(a, 0755); i++; }
    else if (!strcmp(op, "rmdir")) { rmdir(a); i++; }
    else if (!strcmp(op, "rename")) { rename(a, argv[i + 2]); i += 2; }
    else if (!strcmp(op, "half")) {
      DIR *d = opendir(a);
      readdir(d);
      closedir(d);
      i++;
    }
    else if (!strcmp(op, "rewind")) {
      DIR *d = opendir(a);
      int n = 0, m = 0;
      while (readdir(d)) n++;
      rewinddir(d);
      while (readdir(d)) m++;
      struct stat st;
      printf("%d %d %d\n", n, m, fstat(dirfd(d), &st) == 0 && S_ISDIR(st.st_mode));
      closedir(d);
      i++;
    }
    else if (!strcmp(op, "seek")) {
      DIR *d = opendir(a);
      readdir(d);
      readdir(d);
      long at = telldir(d);
      char want[256];
      snprintf(want, sizeof(want), "%s", readdir(d)->d_name);
      readdir(d);
      seekdir(d, at);
      int back = strcmp(readdir(d)->d_name, want) == 0;
      seekdir(d, at + 1);
      struct dirent *e = readdir(d);
      printf("%d %d\n", back, e != NULL && e->d_reclen > 0);
      closedir(d);
      i++;
    }
    else if (!strcmp(op, "stress")) { stress(a); i++; }
    else if (!strcmp(op, "drain")) {
      DIR *d = opendir(a);
      int rounds = 0, n;
      do {
        struct dirent *e;
        n = 0;
        while ((e = readdir(d)))
          if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..") && unlinkat(dirfd(d), e->d_name, 0) == 0) n++;
        rewinddir(d);
      } while (n > 0 && ++rounds < 50);
      closedir(d);
      printf("%d\n", rounds);
      i++;
    }
    else if (!strcmp(op, "fork")) {
      pid_t child = fork();
      if (child == 0) {
        DIR *d = opendir(a);
        while (d && readdir(d)) {}
        if (d) closedir(d);
        close((int)syscall(SYS_openat, AT_FDCWD, argv[i + 2], O_WRONLY | O_CREAT, 0644));
        DIR *e = opendir(a);
        while (e && readdir(e)) {}
        if (e) closedir(e);
        _exit(0);
      }
      waitpid(child, NULL, 0);
      i += 2;
    }
    else if (!strcmp(op, "access")) {
      int r = access(a, F_OK);
      printf("%d %d\n", r, r ? errno : 0);
      i++;
    }
    else if (!strcmp(op, "accessat")) {
      int r = faccessat(STDIN_FILENO, a, F_OK, 0);
      printf("%d %d\n", r, r ? errno : 0);
      i++;
    }
    else if (!strcmp(op, "xstat")) {
      int (*old)(int, const char *, struct stat64 *) = dlsym(RTLD_DEFAULT, "__xstat64");
      struct stat64 st;
      int r = old ? old(0, a, &st) : -2;
      printf("%d %d\n", r, r ? errno : 0);
      i++;
    }
    else if (!strcmp(op, "inode")) {
      DIR *d = opendir(a);
      struct dirent *e;
      while (d && (e = readdir(d)))
        if (!strcmp(e->d_name, argv[i + 2])) printf("%llu\n", (unsigned long long)e->d_ino);
      if (d) closedir(d);
      i += 2;
    }
    else if (!strcmp(op, "takeover") || !strcmp(op, "drivewatch")) {
      int ends[2], drives = !strcmp(op, "drivewatch");
      char link[64], target[64];
      for (int fd = 3; fd < 1024; fd++) {
        snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
        ssize_t n = readlink(link, target, sizeof(target) - 1);
        if (n <= 0) continue;
        target[n] = 0;
        if (!strstr(target, "inotify")) continue;
        if (drives) {
          ends[0] = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
          if (dup2(ends[0], fd) != fd || fcntl(fd, F_SETSIG, 62)) return 1;
        } else if (pipe(ends) || write(ends[1], "mine", 4) != 4 || dup2(ends[0], fd) != fd) return 1;
        taken = fd;
      }
      printf("%s\n", taken < 0 ? "no watch" : "taken");
    }
    else if (!strcmp(op, "waiting")) {
      int waiting = -1;
      ioctl(taken, FIONREAD, &waiting);
      printf("%d\n", waiting);
    }
    else if (!strcmp(op, "stats")) printf("%d\n", stats ? *stats : -1);
    else if (!strcmp(op, "accesses")) printf("%d\n", accesses ? *accesses : -1);
    else if (!strcmp(op, "opens")) printf("%d\n", opens ? *opens : -1);
  }
  return 0;
}
"""


@unittest.skipUnless(shutil.which("cc"), "needs a C compiler")
class DirCachePreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dir = Path(tempfile.mkdtemp())
        build = cls.dir / "build"
        build.mkdir()
        (build / "fake.c").write_text(FAKE)
        (build / "program.c").write_text(PROGRAM)
        cls.cache = build / "libddsession.so"
        cls.fake = build / "fake.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-Wall", "-pthread", "-o", str(cls.cache),
                        *map(str, sorted(PRELOAD.glob("*.c"))), "-ldl"], check=True)
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-o", str(cls.fake), str(build / "fake.c"), "-ldl"], check=True)
        cls.steam = cls.dir / "steamrtarm64/steam"
        cls.steam.parent.mkdir()
        subprocess.run(["cc", "-O2", "-pthread", "-o", str(cls.steam), str(build / "program.c"), "-ldl"], check=True)
        cls.other = build / "steamwebhelper"
        shutil.copy(cls.steam, cls.other)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.dir, True)

    def setUp(self):
        self.lib = Path(tempfile.mkdtemp(dir=self.dir)) / "fuse/steamapps"
        self.staging = self.lib / "downloading/4992280"
        self.staging.mkdir(parents=True)
        for name in ("a.bundle", "b.bundle"):
            (self.staging / name).touch()

    def environment(self, env):
        environment = dict(os.environ, LD_PRELOAD="%s:%s" % (self.cache, self.fake))
        environment.update(env or {})
        return environment

    def run_program(self, *args, program=None, env=None, timeout=60):
        result = subprocess.run([str(program or self.steam), *map(str, args)], env=self.environment(env),
                                capture_output=True, text=True, check=True, timeout=timeout)
        return result.stdout.splitlines()

    def run_paused(self, *args, between, env=None):
        probe = subprocess.Popen([str(self.steam), *map(str, args)], env=self.environment(env), text=True,
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        timer = threading.Timer(60, probe.kill)
        timer.start()
        try:
            before = []
            for line in probe.stdout:
                if line == "ready\n":
                    break
                before.append(line.rstrip("\n"))
            else:
                self.fail("the probe stopped before it was ready")
            between()
            after, _ = probe.communicate("go\n", timeout=60)
        finally:
            timer.cancel()
            if probe.poll() is None:
                probe.kill()
            probe.communicate()
        self.assertEqual(0, probe.returncode)
        return before + after.splitlines()

    def test_repeated_listings_read_the_directory_once(self):
        out = self.run_program("list", self.staging, "list", self.staging, "list", self.staging, "opens")
        self.assertEqual(["a.bundle,b.bundle"] * 3 + ["1"], out)

    def test_own_changes_keep_the_listing_exact(self):
        s = self.staging
        out = self.run_program(
            "list", s,
            "create", s / "c.bundle", "list", s, "raw", s,
            "create", s / "a.bundle", "list", s, "raw", s,
            "mkdir", s / "sub", "list", s, "raw", s,
            "rename", s / "c.bundle", s / "d.bundle", "list", s, "raw", s,
            "unlink", s / "a.bundle", "list", s, "raw", s,
            "rmdir", s / "sub", "list", s, "raw", s,
            "remove", s / "b.bundle", "list", s, "raw", s,
            "opens")
        self.assertEqual(out[2:15:2], out[1:15:2])
        self.assertEqual("d.bundle", out[-2])
        self.assertEqual("1", out[-1])

    def test_moves_between_directories_update_both(self):
        common = self.lib / "common/Game"
        common.mkdir(parents=True)
        s = self.staging
        out = self.run_program("list", s, "list", common,
                               "rename", s / "a.bundle", common / "a.bundle",
                               "list", s, "raw", s, "list", common, "raw", common, "opens")
        self.assertEqual(["b.bundle", "b.bundle", "a.bundle", "a.bundle", "2"], out[2:])

    def test_changes_made_around_the_cache_are_noticed(self):
        s = self.staging
        out = self.run_program("list", s, "sneak", s / "x.bundle", "list", s,
                               "sneak-unlink", s / "a.bundle", "list", s, "opens")
        self.assertEqual(["a.bundle,b.bundle", "a.bundle,b.bundle,x.bundle", "b.bundle,x.bundle", "3"], out)

    def test_changes_are_noticed_when_directory_times_are_coarse(self):
        s = self.staging
        out = self.run_program("list", s, "sneak", s / "x.bundle", "list", s,
                               "sneak-unlink", s / "a.bundle", "list", s,
                               "create", s / "c.bundle", "list", s, "raw", s, env={"COARSE": "1"})
        self.assertEqual(["a.bundle,b.bundle", "a.bundle,b.bundle,x.bundle", "b.bundle,x.bundle"], out[:3])
        self.assertEqual(out[4], out[3])
        self.assertEqual("b.bundle,c.bundle,x.bundle", out[3])

    def test_own_changes_stay_cached_when_directory_times_are_coarse(self):
        s = self.staging
        out = self.run_program("list", s, "create", s / "c.bundle", "rename", s / "c.bundle", s / "d.bundle",
                               "unlink", s / "a.bundle", "list", s, "raw", s, "opens", env={"COARSE": "1"})
        self.assertEqual(["b.bundle,d.bundle", "b.bundle,d.bundle", "1"], out[1:])

    def test_rewinddir_sees_what_changed_since(self):
        s = self.staging
        out = self.run_program("list", s, "drain", s, "list", s, "raw", s, env={"COARSE": "1"})
        self.assertEqual(["1", "", ""], out[1:])

    def test_directories_opened_through_fdopendir_underneath(self):
        s = self.staging
        out = self.run_program("list", s, "list", s, "sneak", s / "x.bundle", "list", s, "rewind", s,
                               "create", s / "c.bundle", "list", s, "raw", s, "opens",
                               env={"FASTPATH": "1", "COARSE": "1"})
        self.assertEqual(["a.bundle,b.bundle", "a.bundle,b.bundle", "a.bundle,b.bundle,x.bundle"], out[:3])
        self.assertEqual(out[5], out[4])
        self.assertEqual("a.bundle,b.bundle,c.bundle,x.bundle", out[4])
        self.assertEqual("2", out[-1])

    def test_a_forked_child_leaves_the_parent_cache_alone(self):
        s = self.staging
        out = self.run_program("list", s, "fork", s, s / "f.bundle", "list", s, "raw", s, env={"COARSE": "1"})
        self.assertEqual("a.bundle,b.bundle,f.bundle", out[1])
        self.assertEqual(out[2], out[1])

    def test_another_process_changing_the_directory_is_noticed(self):
        s = self.staging
        first = self.run_program("list", s)
        (s / "y.bundle").touch()
        self.assertEqual(["a.bundle,b.bundle"], first)
        self.assertEqual(["a.bundle,b.bundle,y.bundle"], self.run_program("list", s))

    def test_a_listing_read_halfway_is_not_kept(self):
        out = self.run_program("half", self.staging, "list", self.staging, "list", self.staging, "opens")
        self.assertEqual(["a.bundle,b.bundle", "a.bundle,b.bundle", "2"], out)

    def test_rewind_and_dirfd_work_on_a_cached_listing(self):
        out = self.run_program("list", self.staging, "rewind", self.staging, "opens")
        self.assertEqual(["4 4 1", "1"], out[1:])

    def test_seekdir_returns_to_a_told_position(self):
        for name in ("c.bundle", "d.bundle", "e.bundle"):
            (self.staging / name).touch()
        out = self.run_program("list", self.staging, "seek", self.staging, "opens")
        self.assertEqual(["1 1", "1"], out[1:])

    def test_readers_and_changes_on_other_threads(self):
        s = self.staging
        out = self.run_program("list", s, "stress", s, "list", s, "raw", s)
        self.assertEqual(out[-1], out[-2])
        self.assertEqual(202, len(out[-1].split(",")))

    def test_only_the_client_and_only_fuse_steamapps(self):
        other = self.run_program("list", self.staging, "list", self.staging, "opens", program=self.other)
        self.assertEqual("2", other[-1])
        native = Path(tempfile.mkdtemp(dir=self.dir)) / "steamapps/downloading/1"
        native.mkdir(parents=True)
        self.assertEqual("2", self.run_program("list", native, "list", native, "opens")[-1])
        outside = self.lib.parent / "elsewhere"
        outside.mkdir()
        self.assertEqual("2", self.run_program("list", outside, "list", outside, "opens")[-1])

    def test_missing_names_are_answered_from_the_listing(self):
        s = self.staging
        out = self.run_program("list", s, "access", s / "x.bundle", "access", s / "y/z.bundle",
                               "access", s / "c.bundle", "accesses", "access", s / "a.bundle", "accesses", "opens")
        self.assertEqual(["-1 2", "-1 2", "-1 2", "1", "0 0", "2", "1"], out[1:])

    def test_a_name_that_differs_only_in_case_is_asked_of_the_filesystem(self):
        s = self.staging
        out = self.run_program("list", s, "access", s / "A.BUNDLE", "accesses")
        self.assertEqual(["-1 2", "1"], out[1:])

    def test_misses_before_the_client_lists_a_directory_reach_the_filesystem(self):
        s = self.staging
        out = self.run_program("access", s / "x.bundle", "access", s / "y.bundle", "accesses", "opens")
        self.assertEqual(["-1 2", "-1 2", "2", "0"], out)

    def test_names_created_after_a_miss_are_found(self):
        s = self.staging
        out = self.run_program("list", s, "access", s / "x.bundle", "create", s / "x.bundle", "access", s / "x.bundle",
                               "access", s / "y.bundle", "sneak", s / "y.bundle", "access", s / "y.bundle",
                               "rename", s / "y.bundle", s / "w.bundle", "access", s / "w.bundle",
                               "mkdir", s / "sub", "access", s / "sub",
                               env={"COARSE": "1"})
        self.assertEqual(["-1 2", "0 0", "-1 2", "0 0", "0 0", "0 0"], out[1:])

    def test_a_differently_cased_directory_reaches_the_filesystem_when_case_matters(self):
        s = self.staging
        upper = Path(str(s).replace("downloading", "DOWNLOADING"))
        out = self.run_program("list", s, "access", upper / "x.bundle", "accesses")
        self.assertEqual(["-1 2", "1"], out[1:])

    def test_a_differently_cased_directory_uses_the_listing_when_the_filesystem_folds_case(self):
        s = self.staging
        upper = Path(str(s).replace("downloading", "DOWNLOADING"))
        out = self.run_program("list", s, "access", upper / "x.bundle", "access", upper / "A.BUNDLE", "accesses",
                               env={"FOLD": "all"})
        self.assertEqual(["-1 2", "-1 2", "1"], out[1:])

    def test_a_case_sensitive_folder_below_a_folding_steamapps_reaches_the_filesystem(self):
        s = self.staging
        upper = self.lib / "DOWNLOADING" / s.name
        upper.mkdir(parents=True)
        (upper / "x.bundle").write_bytes(b"")
        out = self.run_program("list", s, "access", upper / "x.bundle", "access", upper / "y.bundle", "accesses",
                               env={"FOLD": "1"})
        self.assertEqual(["0 0", "-1 2", "2"], out[1:])

    def test_a_differently_cased_folder_above_steamapps_reaches_the_filesystem(self):
        s = self.staging
        top = self.lib.parent.parent
        other = top.parent / top.name.swapcase() / s.relative_to(top)
        self.assertNotEqual(top.name, top.name.swapcase())
        other.mkdir(parents=True)
        (other / "x.bundle").write_bytes(b"")
        out = self.run_program("list", s, "access", other / "x.bundle", "accesses", env={"FOLD": "all"})
        self.assertEqual(["0 0", "1"], out[1:])

    def test_a_differently_cased_sibling_of_a_folded_listing_reaches_the_filesystem(self):
        s = self.staging
        (self.lib.parent / "STEAMAPPS").symlink_to("steamapps")
        (self.lib / "DOWNLOADING").symlink_to("downloading")
        other = self.lib / "Downloading" / s.name
        other.mkdir(parents=True)
        (other / "x.bundle").touch()
        out = self.run_program("list", s, "access", other / "x.bundle", "accesses")
        self.assertEqual("0 0", out[1])

    def test_a_listing_is_dropped_when_a_folder_above_it_is_renamed(self):
        s = self.staging
        parent = s.parent
        moved = parent.parent / "downloading.old"
        out = self.run_program("list", s, "rename", parent, moved, "mkdir", parent, "mkdir", s,
                               "sneak", s / "x.bundle", "access", s / "x.bundle", "accesses")
        self.assertEqual(["0 0", "1"], out[1:])

    def test_a_listing_is_dropped_when_another_process_renames_a_folder_above_it(self):
        s = self.staging
        parent = s.parent

        def swap():
            parent.rename(parent.parent / "downloading.old")
            s.mkdir(parents=True)
            (s / "x.bundle").touch()

        out = self.run_paused("list", s, "pause", "access", s / "x.bundle", "accesses", between=swap)
        self.assertEqual(["0 0", "1"], out[1:])

    def test_a_listing_is_dropped_when_another_process_renames_the_library_above_steamapps(self):
        s = self.staging
        root = self.lib.parent

        def swap():
            root.rename(root.parent / "fuse.old")
            s.mkdir(parents=True)
            (s / "x.bundle").touch()

        out = self.run_paused("list", s, "pause", "access", s / "x.bundle", "accesses", between=swap)
        self.assertEqual(["0 0", "1"], out[1:])

    def test_a_repointed_symlink_above_a_listing_does_not_hide_files(self):
        s = self.staging
        real = self.lib / "dl-a"
        s.parent.rename(real)
        s.parent.symlink_to(real.name)
        other = self.lib / "dl-b" / s.name
        other.mkdir(parents=True)
        (other / "x.bundle").touch()

        def repoint():
            link = self.lib / "downloading.new"
            link.symlink_to("dl-b")
            link.replace(s.parent)

        out = self.run_paused("list", s, "pause", "access", s / "x.bundle", between=repoint)
        self.assertEqual("0 0", out[1])

    def test_a_symlink_check_that_cannot_be_watched_does_not_hide_files(self):
        s = self.staging
        real = self.lib / "dl-a"
        s.parent.rename(real)
        s.parent.symlink_to(real.name)
        other = self.lib / "dl-b" / s.name
        other.mkdir(parents=True)
        (other / "x.bundle").touch()

        def repoint():
            link = self.lib / "downloading.new"
            link.symlink_to("dl-b")
            link.replace(s.parent)

        out = self.run_paused("list", s, "pause", "access", s / "x.bundle", between=repoint, env={"NOFOLLOW_FAIL": "1"})
        self.assertEqual("0 0", out[1])

    def test_an_unreadable_folder_above_steamapps_does_not_hide_files(self):
        s = self.staging
        root = self.lib.parent
        moved = root.parent / "fuse.old"
        root.chmod(0o311)
        self.addCleanup(lambda: moved.chmod(0o755) if moved.exists() else root.chmod(0o755))
        if os.access(root, os.R_OK):
            self.skipTest("folder permissions are not enforced here")

        def swap():
            root.rename(moved)
            s.mkdir(parents=True)
            (s / "x.bundle").touch()

        out = self.run_paused("list", s, "pause", "access", s / "x.bundle", between=swap)
        self.assertEqual("0 0", out[1])

    def test_a_listing_is_dropped_when_another_process_removes_a_folder_above_it(self):
        deep = self.staging / "deep"
        deep.mkdir()
        parent = self.staging.parent

        def swap():
            self.staging.rename(self.lib / "moved")
            parent.rmdir()
            deep.mkdir(parents=True)
            (deep / "x.bundle").touch()

        out = self.run_paused("list", deep, "pause", "access", deep / "x.bundle", "accesses", between=swap)
        self.assertEqual(["", "0 0", "1"], out)

    def test_a_listing_is_dropped_when_a_folder_above_it_is_renamed_around_the_cache(self):
        s = self.staging
        parent = s.parent
        out = self.run_program("list", s, "sneak-rename", parent, parent.parent / "downloading.old",
                               "sneak-mkdir", parent, "sneak-mkdir", s, "sneak", s / "x.bundle",
                               "access", s / "x.bundle", "accesses")
        self.assertEqual(["0 0", "1"], out[1:])

    def test_changes_in_a_cached_folder_above_keep_the_listing_below(self):
        s = self.staging
        parent = s.parent

        def churn():
            (parent / "z").touch()
            (parent / "z").unlink()
            (parent / "sibling").mkdir()
            (parent / "sibling").rmdir()

        out = self.run_paused("list", parent, "list", s, "pause", "list", parent, "list", s,
                              "access", s / "x.bundle", "accesses", "opens", between=churn)
        self.assertEqual([s.name, "a.bundle,b.bundle", s.name, "a.bundle,b.bundle", "-1 2", "0", "3"], out)

    def test_a_name_this_program_deleted_or_moved_is_missing_at_once(self):
        s = self.staging
        (s / "sub").mkdir()
        (s / "tree").mkdir()
        (s / "tree/leaf").touch()
        for env in (None, {"DD_NO_DIR_CACHE": "1"}):
            for change, path in ((("unlink", s / "a.bundle"), s / "a.bundle"), (("remove", s / "b.bundle"), s / "b.bundle"),
                                 (("rmdir", s / "sub"), s / "sub"), (("rename", s / "tree", s / "moved"), s / "tree/leaf")):
                with self.subTest(change=change[0], env=env):
                    out = self.run_program("access", path, *change, "access", path, env=env)
                    self.assertEqual(["0 0", "-1 2"], out)
            for name in ("a.bundle", "b.bundle"):
                (s / name).touch()
            (s / "sub").mkdir()
            (s / "moved").rename(s / "tree")

    def test_absolute_paths_checked_against_a_descriptor_are_answered_from_the_listing(self):
        s = self.staging
        out = self.run_program("list", s, "accessat", s / "x.bundle", "accessat", s / "y.bundle", "accesses",
                               "accessat", s / "a.bundle", "accessat", s / "a.bundle", "accesses",
                               "create", s / "x.bundle", "accessat", s / "x.bundle")
        self.assertEqual(["-1 2", "-1 2", "0", "0 0", "0 0", "1", "0 0"], out[1:])

    def test_absolute_paths_checked_against_a_descriptor_elsewhere_reach_the_filesystem(self):
        s = self.staging
        other = self.run_program("list", s, "accessat", s / "x.bundle", "accessat", s / "x.bundle", "accesses",
                                 program=self.other)
        self.assertEqual(["-1 2", "-1 2", "2"], other[1:])
        off = self.run_program("list", s, "accessat", s / "x.bundle", "accessat", s / "x.bundle", "accesses",
                               env={"DD_NO_DIR_CACHE": "1", "DD_NO_PATH_CACHE": "1"})
        self.assertEqual(["-1 2", "-1 2", "2"], off[1:])

    def test_missing_names_asked_through_the_old_stat_entry_are_answered_from_the_listing(self):
        s = self.staging
        out = self.run_program("list", s, "stats", "xstat", s / "x.bundle", "stats", "xstat", s / "a.bundle", "stats",
                               "create", s / "x.bundle", "xstat", s / "x.bundle")
        self.assertEqual(["-1 2", out[1], "0 0", str(int(out[1]) + 1), "0 0"], out[2:])
        other = self.run_program("list", s, "stats", "xstat", s / "z.bundle", "stats", program=self.other)
        self.assertEqual(["-1 2", str(int(other[1]) + 1)], other[2:])

    def test_folders_that_differ_only_in_case_stay_cached_together(self):
        s = self.staging
        names = ["Content/Data", "content/data", "Content/Characters", "content/characters"]
        for name in names:
            (s / name).mkdir(parents=True)
        checks = [op for name in names for op in ("access", s / name)]
        out = self.run_program(*checks, "accesses", *checks, *checks, "accesses")
        self.assertEqual(out[4], out[-1])

    def test_a_cached_listing_is_served_without_asking_the_filesystem(self):
        s = self.staging
        out = self.run_program("list", s, "stats", "list", s, "list", s, "access", s / "x.bundle", "stats", "opens")
        self.assertEqual(out[1], out[-2])
        self.assertEqual("1", out[-1])

    def test_own_changes_in_a_cached_folder_do_not_ask_the_filesystem(self):
        s = self.staging
        out = self.run_program(
            "list", s, "stats",
            "create", s / "c.bundle", "rename", s / "c.bundle", s / "d.bundle", "unlink", s / "a.bundle", "stats",
            "list", s, "raw", s, "opens")
        self.assertEqual(out[1], out[2])
        self.assertEqual(["b.bundle,d.bundle", "b.bundle,d.bundle", "1"], out[3:])

    def test_own_changes_in_a_folder_never_listed_do_not_ask_the_filesystem(self):
        s = self.staging
        out = self.run_program("stats", "create", s / "c.bundle", "rename", s / "c.bundle", s / "d.bundle",
                               "unlink", s / "d.bundle", "stats", "list", s, "raw", s)
        self.assertEqual(out[0], out[1])
        self.assertEqual(["a.bundle,b.bundle", "a.bundle,b.bundle"], out[2:])

    def test_a_differently_cased_folder_is_checked_once(self):
        s = self.staging
        upper = Path(str(s).replace("downloading", "DOWNLOADING"))
        out = self.run_program("list", s, "access", upper / "x.bundle", "stats",
                               "access", upper / "y.bundle", "access", upper / "z.bundle", "stats", "accesses",
                               env={"FOLD": "all"})
        self.assertEqual(out[2], out[5])
        self.assertEqual("0", out[-1])

    def test_a_folder_reached_through_a_link_follows_the_link(self):
        s = self.staging
        other = self.lib / "elsewhere" / s.name
        other.mkdir(parents=True)
        (other / "x.bundle").touch()
        link = self.lib / "DOWNLOADING"
        link.symlink_to("downloading")

        def repoint():
            link.unlink()
            link.symlink_to("elsewhere")

        out = self.run_paused("list", s, "access", link / s.name / "x.bundle", "pause",
                              "access", link / s.name / "x.bundle", between=repoint, env={"FOLD": "all"})
        self.assertEqual(["-1 2", "0 0"], out[1:])

    def test_a_linked_last_component_follows_the_link(self):
        s = self.staging
        other = self.lib / "elsewhere" / s.name
        other.mkdir(parents=True)
        (other / "x.bundle").touch()
        twin = self.lib / "DOWNLOADING"
        twin.mkdir()
        link = twin / s.name
        link.symlink_to(s)

        def repoint():
            link.unlink()
            link.symlink_to(other)

        out = self.run_paused("list", s, "access", link / "x.bundle", "pause",
                              "access", link / "x.bundle", between=repoint, env={"FOLD": "all"})
        self.assertEqual(["-1 2", "0 0"], out[1:])

    def test_a_folder_reached_through_a_parent_step_is_checked_each_time(self):
        s = self.staging
        other = self.lib / "elsewhere"
        (other / "branch").mkdir(parents=True)
        (other / s.parent.name / s.name).mkdir(parents=True)
        (other / s.parent.name / s.name / "x.bundle").touch()
        (self.lib / "branch").mkdir()
        twin = self.lib / "BRANCH"
        twin.mkdir()
        listed = self.lib / "branch" / ".." / s.parent.name / s.name
        through = twin / ".." / s.parent.name / s.name

        def repoint():
            twin.rmdir()
            twin.symlink_to(other / "branch")

        out = self.run_paused("list", listed, "access", through / "x.bundle", "pause",
                              "access", through / "x.bundle", between=repoint, env={"FOLD": "all"})
        self.assertEqual(["-1 2", "0 0"], out[1:])

    def test_a_permission_change_on_the_folder_or_above_it_is_noticed(self):
        s = self.staging
        for target in (s, s.parent):
            with self.subTest(target=target.name):
                out = self.run_paused("list", s, "opens", "pause", "list", s, "opens",
                                      between=lambda: target.chmod(0o700))
                self.assertEqual(int(out[1]) + 1, int(out[3]))

    def test_a_permission_change_on_a_file_keeps_the_listing(self):
        s = self.staging
        out = self.run_paused("list", s, "opens", "pause", "list", s, "opens",
                              between=lambda: (s / "a.bundle").chmod(0o600))
        self.assertEqual(out[1], out[3])

    def test_opening_an_existing_link_keeps_its_entry(self):
        s = self.staging
        (s / "l.bundle").symlink_to("a.bundle")
        out = self.run_program("list", s, "create", s / "l.bundle", "inode", s, "l.bundle", "raw", s)
        self.assertEqual(str((s / "l.bundle").lstat().st_ino), out[1])

    def test_changes_made_around_the_cache_after_own_changes_are_noticed(self):
        s = self.staging
        out = self.run_program("list", s, "create", s / "c.bundle", "sneak", s / "y.bundle", "list", s, "raw", s,
                               "access", s / "y.bundle")
        self.assertEqual(out[1], out[2])
        self.assertIn("y.bundle", out[1])
        self.assertEqual("0 0", out[3])

    def test_misses_outside_the_client_or_fuse_steamapps_reach_the_filesystem(self):
        s = self.staging
        other = self.run_program("list", s, "access", s / "x.bundle", "access", s / "y.bundle", "accesses",
                                 program=self.other)
        self.assertEqual(["-1 2", "-1 2", "2"], other[1:])
        outside = self.lib.parent / "elsewhere"
        outside.mkdir()
        out = self.run_program("list", outside, "access", outside / "x", "access", outside / "y", "accesses")
        self.assertEqual(["-1 2", "-1 2", "2"], out[1:])

    def test_misses_reach_the_filesystem_when_turned_off(self):
        s = self.staging
        out = self.run_program("list", s, "access", s / "x.bundle", "access", s / "y.bundle", "accesses",
                               env={"DD_NO_DIR_CACHE": "1"})
        self.assertEqual(["-1 2", "-1 2", "2"], out[1:])

    def test_a_preload_below_calling_back_while_a_folder_is_watched_does_not_hang(self):
        common = self.lib / "common/Game"
        common.mkdir(parents=True)
        (common / "game.exe").touch()
        out = self.run_program("list", self.staging, "list", common, "list", common, "opens",
                               env={"NESTED": "1"}, timeout=20)
        self.assertEqual(["a.bundle,b.bundle", "game.exe", "game.exe", "2"], out)

    def test_a_preload_below_removing_through_unlink_does_not_hang(self):
        s = self.staging
        out = self.run_program("list", s, "remove", s / "a.bundle", "list", s, "raw", s, "opens",
                               env={"NESTED": "1"}, timeout=20)
        self.assertEqual(["a.bundle,b.bundle", "b.bundle", "b.bundle", "1"], out)

    def test_a_program_reusing_the_watch_number_keeps_its_data_and_sees_new_files(self):
        s = self.staging
        out = self.run_program("list", s, "takeover", "sneak", s / "c.bundle", "access", s / "c.bundle", "list", s,
                               "waiting", env={"COARSE": "1"}, timeout=20)
        self.assertEqual(["a.bundle,b.bundle", "taken", "0 0", "a.bundle,b.bundle,c.bundle", "4"],
                         [line for line in out if line])

    def test_the_drive_lookup_taking_the_watch_number_does_not_hide_new_files(self):
        s = self.staging
        out = self.run_program("list", s, "drivewatch", "sneak", s / "c.bundle", "list", s,
                               env={"COARSE": "1"}, timeout=20)
        self.assertEqual(["a.bundle,b.bundle", "taken", "a.bundle,b.bundle,c.bundle"], [line for line in out if line])

    def test_can_be_turned_off(self):
        out = self.run_program("list", self.staging, "list", self.staging, "opens", env={"DD_NO_DIR_CACHE": "1"})
        self.assertEqual("2", out[-1])

    def test_indexed_large_directory_absent_lookups_and_mutations(self):
        s = self.staging
        for i in range(60):
            (s / f"Item_{i:03d}.pak").touch()
        out = self.run_program(
            "list", s,
            "access", s / "missing_001.pak",
            "access", s / "missing_002.pak",
            "accesses",
            "access", s / "ITEM_042.PAK",
            "accesses",
            "create", s / "new_001.pak",
            "access", s / "new_001.pak",
            "rename", s / "Item_011.pak", s / "moved_011.pak",
            "access", s / "Item_011.pak",
            "access", s / "moved_011.pak",
            "unlink", s / "Item_010.pak",
            "access", s / "Item_010.pak",
            "accesses",
            "opens",
            env={"COARSE": "1"},
        )
        # Missing names answered from the indexed listing without filesystem calls;
        # case-variant ITEM_042.PAK, newly created new_001.pak, and renamed moved_011.pak reach the filesystem (3 real accesses),
        # while removed/renamed-away Item_011.pak and Item_010.pak are answered ENOENT directly from dircache.
        self.assertEqual("-1 2", out[1])
        self.assertEqual("-1 2", out[2])
        self.assertEqual("0", out[3])
        self.assertEqual("-1 2", out[4])
        self.assertEqual("1", out[5])
        self.assertEqual("0 0", out[6])
        self.assertEqual("-1 2", out[7])
        self.assertEqual("0 0", out[8])
        self.assertEqual("-1 2", out[9])
        self.assertEqual("3", out[10])
        self.assertEqual("1", out[11])


INDEX_HARNESS_C = r"""
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "dircache.c"

struct dirent64 *dd_pid_dirent(DIR *d, struct dirent64 *e) { (void)d; return e; }
int dd_descriptor_unlink(const char *p, int (*r)(const char *)) { return r(p); }
int dd_descriptor_rmdir(const char *p, int (*r)(const char *)) { return r(p); }
int dd_descriptor_remove(const char *p, int (*r)(const char *)) { return r(p); }
int dd_descriptor_rename(const char *a, const char *b, int (*r)(const char *, const char *)) { return r(a, b); }
int dd_link_lock(const char *a, const char *b, int r) { (void)a; (void)b; return r; }

int main(void) {
  struct listing *l = calloc(1, sizeof(*l));
  assert(l != NULL);

  /* Below IDX_MIN_ENTRIES: linear hash-filtered lookup without allocating idx */
  for (int i = 0; i < 8; i++) {
    char name[32];
    snprintf(name, sizeof(name), "Small_%d", i);
    assert(push(l, (ino_t)(i + 1), DT_REG, name) == 0);
  }
  size_t nl; int asc; uint32_t h;
  h = folded_hash_len("small_5", &nl, &asc);
  assert(asc && named(l, "small_5", nl, h) == 1);
  assert(l->idx == NULL);
  h = folded_hash_len("small_99", &nl, &asc);
  assert(asc && named(l, "small_99", nl, h) == 0);

  /* Grow well past IDX_MIN_ENTRIES and across multiple rehash thresholds, including case-variant twins and UTF-8 */
  assert(push(l, 9001, DT_REG, "CaseTwin") == 0);
  assert(push(l, 9002, DT_REG, "casetwin") == 0);
  assert(push(l, 9003, DT_REG, "caf\xc3\xa9.dat") == 0);
  for (int i = 0; i < 600; i++) {
    char name[48];
    snprintf(name, sizeof(name), "Shader_%04d.bin", i);
    size_t exact, folded;
    find_entry(l, name, 1, &exact, &folded);
    assert(exact == l->n && folded == l->n);
    assert(push(l, (ino_t)(10000 + i), DT_REG, name) == 0);
    if (l->idx != NULL) {
      size_t budget = IDX_MAX_INSERT_PROBES;
      if (!l->e[l->n - 1].ascii || l->n * 2 > l->idx_mask + 1) idx_reset(l);
      else if (!idx_insert_bounded(l->idx, l->idx_mask, l->e[l->n - 1].hash, (uint32_t)l->n, &budget)) {
        idx_reset(l);
        l->idx_disabled = 1;
      }
    }
  }

  /* Verify indexed lookups for exact, case-folded, missing, and twin entries */
  h = folded_hash_len("SHADER_0599.BIN", &nl, &asc);
  assert(asc && named(l, "SHADER_0599.BIN", nl, h) == 1);
  assert(l->idx != NULL && l->idx_non_ascii == 1);
  h = folded_hash_len("SHADER_9999.BIN", &nl, &asc);
  assert(asc && named(l, "SHADER_9999.BIN", nl, h) == 0);

  size_t exact, folded;
  find_entry(l, "casetwin", 0, &exact, &folded);
  assert(exact < l->n && strcmp(l->e[exact].name, "casetwin") == 0);
  find_entry(l, "CASETWIN", 0, &exact, &folded);
  assert(exact == l->n && folded < l->n && strcasecmp(l->e[folded].name, "casetwin") == 0);
  find_entry(l, "caf\xc3\xa9.dat", 0, &exact, &folded);
  assert(exact < l->n && strcmp(l->e[exact].name, "caf\xc3\xa9.dat") == 0);

  /* Verify records() layout, names, offsets, and zeroed alignment padding */
  assert(records(l) == 0);
  size_t off = 0, count = 0;
  while (off < l->len) {
    const struct dirent64 *r = (const struct dirent64 *)(l->recs + off);
    assert(r->d_ino == l->e[count].ino);
    assert(r->d_type == l->e[count].type);
    assert(strcmp(r->d_name, l->e[count].name) == 0);
    size_t used = offsetof(struct dirent64, d_name) + strlen(r->d_name) + 1;
    assert(r->d_reclen >= used && (r->d_reclen & 7) == 0);
    for (size_t z = used; z < r->d_reclen; z++) assert(((const char *)r)[z] == 0);
    off += r->d_reclen;
    assert((size_t)r->d_off == off);
    count++;
  }
  assert(count == l->n && off == l->len);

  /* Verify removal invalidates idx and subsequent lookup rebuilds cleanly */
  find_entry(l, "Shader_0250.bin", 0, &exact, &folded);
  assert(exact < l->n);
  free(l->e[exact].name);
  memmove(&l->e[exact], &l->e[exact + 1], (l->n - exact - 1) * sizeof(l->e[0]));
  l->n--;
  idx_reset(l);
  h = folded_hash_len("Shader_0250.bin", &nl, &asc);
  assert(named(l, "Shader_0250.bin", nl, h) == 0);
  h = folded_hash_len("Shader_0251.bin", &nl, &asc);
  assert(named(l, "Shader_0251.bin", nl, h) == 1);

  /* Pathological same-fold cluster exhausts idx_ensure budget and falls back cleanly without quadratic work */
  struct listing *clustered = calloc(1, sizeof(*clustered));
  assert(clustered != NULL);
  for (int mask = 0; mask < 128; mask++) {
    char variant[8];
    for (int bit = 0; bit < 7; bit++) variant[bit] = (mask & (1 << bit)) ? (char)('A' + bit) : (char)('a' + bit);
    variant[7] = '\0';
    assert(push(clustered, (ino_t)(20000 + mask), DT_REG, variant) == 0);
  }
  h = folded_hash_len("abcdefg", &nl, &asc);
  assert(named(clustered, "abcdefg", nl, h) == 1);
  assert(clustered->idx == NULL && clustered->idx_disabled == 1);
  h = folded_hash_len("zzzzzzz", &nl, &asc);
  assert(named(clustered, "zzzzzzz", nl, h) == 0);
  destroy(clustered);

  destroy(l);
  return 0;
}
"""


@unittest.skipUnless(shutil.which("cc") and sys.maxsize > 2**32, "needs a 64-bit C compiler")
class DirCacheIndexTest(unittest.TestCase):
    def compile_and_run(self, extra_flags=(), probe_flags=()):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            probe = root / "ptr8.c"
            probe.write_text("#if __SIZEOF_POINTER__ != 8\n#error not 64-bit\n#endif\n")
            if subprocess.run(["cc", "-E", str(probe)], capture_output=True).returncode != 0:
                self.skipTest("dircache index requires a 64-bit C compiler target")
            if probe_flags:
                san_src = root / "san_probe.c"
                san_bin = root / "san_probe"
                san_src.write_text("int main(void) { return 0; }\n")
                san_probe = subprocess.run(["cc", *probe_flags, str(san_src), "-o", str(san_bin)],
                                           capture_output=True, text=True)
                if san_probe.returncode != 0:
                    self.skipTest(f"sanitizer toolchain unavailable: {san_probe.stderr.strip()}")
            harness = root / "harness.c"
            binary = root / "harness"
            harness.write_text(INDEX_HARNESS_C)
            flags = ["-O2", "-Wall", "-Wextra", "-Werror", *extra_flags, "-I", str(PRELOAD),
                     str(harness), "-o", str(binary), "-pthread", "-ldl"]
            build = subprocess.run(["cc", *flags], capture_output=True, text=True)
            if build.returncode != 0:
                self.fail(build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stderr)

    def test_hash_index_semantics_and_records_padding(self):
        self.compile_and_run()

    def test_hash_index_sanitizers(self):
        san_flags = ("-fsanitize=address,undefined", "-fno-sanitize-recover=undefined")
        self.compile_and_run(extra_flags=san_flags, probe_flags=san_flags)


if __name__ == "__main__":
    unittest.main()
