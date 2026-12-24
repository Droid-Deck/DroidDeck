import errno
import os
import resource
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

# Counts the questions that reach the file system and presents everything below /fuse/ as shared storage.
FAKE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/statfs.h>

int asked;
int asked_absolute_fstatat;

/* As the native userland hook does: a folder watch creates a missing folder, a drive link is not resolved. */
int inotify_add_watch(int fd, const char *path, uint32_t mask) {
  int (*next)(int, const char *, uint32_t) = dlsym(RTLD_NEXT, "inotify_add_watch");
  size_t n = strlen(path);
  if (n > 2 && !strcmp(path + n - 2, "s:")) {
    errno = ENOENT;
    return -1;
  }
  int wd = next(fd, path, mask);
  if (wd < 0 && errno == ENOENT && (mask & IN_ONLYDIR) && mkdir(path, 0755) == 0) wd = next(fd, path, mask);
  return wd;
}

int stat(const char *path, struct stat *st) {
  int (*next)(const char *, struct stat *) = dlsym(RTLD_NEXT, "stat");
  if (strstr(path, "/dosdevices/")) asked++;
  return next(path, st);
}

int lstat(const char *path, struct stat *st) {
  int (*next)(const char *, struct stat *) = dlsym(RTLD_NEXT, "lstat");
  /* The drive link itself is on internal storage. */
  if (strstr(path, "/dosdevices/") && path[strlen(path) - 1] != ':') asked++;
  return next(path, st);
}

int fstatat(int dirfd, const char *path, struct stat *st, int flags) {
  int (*next)(int, const char *, struct stat *, int) = dlsym(RTLD_NEXT, "fstatat");
  if (path[0] != '/' || strstr(path, "/dosdevices/")) asked++;
  if (path[0] == '/' && strstr(path, "/dosdevices/")) asked_absolute_fstatat++;
  return next(dirfd, path, st, flags);
}

int statfs(const char *path, struct statfs *out) {
  int (*next)(const char *, struct statfs *) = dlsym(RTLD_NEXT, "statfs");
  int r = next(path, out);
  const char *tree = strstr(path, "/dosdevices/z:");
  if (r == 0 && (strstr(path, "/dosdevices/s:") || (tree && strstr(tree, "/library")))) out->f_type = 0x65735546;
  return r;
}
"""

OPEN = """
#define _GNU_SOURCE
int dd_winelookup_open(const char *, int) __attribute__((visibility("hidden")));
int try_open(const char *path, int flags) { return dd_winelookup_open(path, flags); }

#include <dlfcn.h>
#include <stdlib.h>
char *dd_winelookup_realpath(const char *, char *, char *(*)(const char *, char *))
    __attribute__((visibility("hidden")));
int resolved;
static char *counted(const char *path, char *out) {
  resolved++;
  return ((char *(*)(const char *, char *))dlsym(RTLD_NEXT, "realpath"))(path, out);
}
char *try_realpath(const char *path) { return dd_winelookup_realpath(path, 0, counted); }
"""

# One command per line on stdin, one answer per line on stdout.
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
#include <signal.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static int ask(const char *path, struct stat *st) {
  return fstatat(AT_FDCWD, path, st, 0);
}

static const char *busy_dir;
static int stop, wrong;

static void *asker(void *arg) {
  char path[4096];
  struct stat st;
  (void)arg;
  while (!__atomic_load_n(&stop, __ATOMIC_ACQUIRE)) {
    snprintf(path, sizeof(path), "%s/never", busy_dir);
    if (ask(path, &st) == 0) __atomic_store_n(&wrong, 1, __ATOMIC_RELEASE);
    if (ask(busy_dir, &st) != 0) __atomic_store_n(&wrong, 1, __ATOMIC_RELEASE);
  }
  return NULL;
}

int main(void) {
  int *asked = dlsym(RTLD_DEFAULT, "asked");
  int *asked_absolute = dlsym(RTLD_DEFAULT, "asked_absolute_fstatat");
  char line[8192];
  struct stat st;
  setvbuf(stdout, NULL, _IOLBF, 0);
  while (fgets(line, sizeof(line), stdin)) {
    char *path = line + 2;
    line[strcspn(line, "\n")] = 0;
    int before = *asked;
    if (line[0] == 'a' || line[0] == 's' || line[0] == 'i') {
      int *count = line[0] == 'i' ? asked_absolute : asked;
      before = *count;
      errno = 0;
      int r = line[0] == 's' ? stat64(path, (struct stat64 *)&st) : ask(path, &st);
      if (r == 0) printf("%s %lu %d\n", S_ISDIR(st.st_mode) ? "dir" : "file", (unsigned long)st.st_ino, *count - before);
      else printf("%s - %d\n", errno == ENOENT ? "missing" : "error", *count - before);
    } else if (line[0] == 'o') {
      int (*folder)(const char *, int) = dlsym(RTLD_DEFAULT, "try_open");
      int fd = folder(path, O_RDONLY | O_NONBLOCK), again = folder(path, O_RDONLY);
      if (fd < 0) {
        printf("no - %d\n", *asked - before);
      } else {
        struct dirent *e;
        DIR *d = fdopendir(again);
        int entries[2] = {0, 0};
        fstat(fd, &st);
        printf("open %lu %d", (unsigned long)st.st_ino, *asked - before);
        for (int i = 0; i < 2; i++) {
          while ((e = readdir(d))) entries[i]++;
          closedir(d);
          if (i == 0) d = fdopendir(fd);
        }
        printf(" %d %d\n", entries[0], entries[1]);
      }
    } else if (line[0] == 'r') {
      char *(*real)(const char *) = dlsym(RTLD_DEFAULT, "try_realpath");
      int *resolved = dlsym(RTLD_DEFAULT, "resolved"), asked_real = *resolved;
      char *out = real(path);
      printf("%s %d\n", out ? out : "-", *resolved - asked_real);
      free(out);
    } else if (line[0] == 'w') {
      int (*opener)(const char *, int) = dlsym(RTLD_DEFAULT, "try_open");
      int fd = opener(path, O_RDWR);
      char byte = 0;
      int fine = fd >= 0 && read(fd, &byte, 1) == 1 && write(fd, "y", 1) == 1;
      if (fd < 0) printf("%s\n", fd == -1 && errno == ENOENT ? "missing" : "no");
      else printf("%s %c\n", fine ? "both" : "broken", byte);
      if (fd >= 0) close(fd);
    } else if (line[0] == 'x') {
      int closed = 0;
      for (int fd = 3; fd < 700; fd++) {
        char name[64], target[4096];
        snprintf(name, sizeof(name), "/proc/self/fd/%d", fd);
        ssize_t n = readlink(name, target, sizeof(target) - 1);
        if (n <= 0) continue;
        target[n] = 0;
        if (strstr(target, "steamapps") == NULL) continue;
        close(fd);
        dup2(open(path, O_RDONLY | O_DIRECTORY), fd);
        closed++;
      }
      printf("%d\n", closed);
    } else if (line[0] == 'n') {
      int fd = -1;
      for (int i = 3; i < 700; i++) {
        char name[64], target[64];
        snprintf(name, sizeof(name), "/proc/self/fd/%d", i);
        ssize_t n = readlink(name, target, sizeof(target) - 1);
        if (n > 0 && (target[n] = 0, strcmp(target, "anon_inode:inotify") == 0)) fd = i;
      }
      dup2(open(path, O_RDONLY), fd);
      printf("%d\n", fd);
    } else if (line[0] == 'k') {
      pid_t child = syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);
      if (child == 0) {
        struct stat other;
        syscall(SYS_exit_group, stat(line + 2, &other) == 0);
      }
      int status = 0;
      int ended = child > 0 && waitpid(child, &status, 0) == child && WIFEXITED(status);
      printf("%d\n", ended ? WEXITSTATUS(status) : -1);
    } else if (line[0] == 'd') {
      char *to = strchr(path, ' ');
      int from = -1, onto = -1;
      *to++ = 0;
      for (int i = 3; i < 700; i++) {
        char name[64], target[4096];
        snprintf(name, sizeof(name), "/proc/self/fd/%d", i);
        ssize_t n = readlink(name, target, sizeof(target) - 1);
        if (n <= 0) continue;
        target[n] = 0;
        if (strcmp(target, path) == 0) from = i;
        if (strcmp(target, to) == 0) onto = i;
      }
      printf("%d\n", from >= 0 && onto >= 0 ? dup2(from, onto) : -1);
    } else if (strchr("yz23q", line[0])) {
      static int own[64], n_own, was;
      char name[64], target[4096];
      if (line[0] != 'q') {
        for (int i = 3; i < 700; i++) {
          snprintf(name, sizeof(name), "/proc/self/fd/%d", i);
          ssize_t n = readlink(name, target, sizeof(target) - 1);
          if (n <= 0) continue;
          target[n] = 0;
          int is_notify = strcmp(target, "anon_inode:inotify") == 0;
          if (is_notify ? line[0] != 'y' : line[0] == 'y' || strstr(target, "steamapps") == NULL) continue;
          if (line[0] == 'y' || line[0] == 'z') close(i);
          int fd = is_notify ? inotify_init1(IN_NONBLOCK) : open(target, O_RDONLY | O_DIRECTORY);
          if (is_notify) was = inotify_add_watch(fd, path, IN_CREATE);
          if (fd != i) {
            if (line[0] == '3') dup3(fd, i, O_CLOEXEC);
            else dup2(fd, i);
            close(fd);
          }
          own[n_own++] = i;
        }
        printf("%d\n", n_own);
      } else {
        int lost = 0, events = -1;
        char buf[4096];
        for (int i = 0; i < n_own; i++) {
          snprintf(name, sizeof(name), "/proc/self/fd/%d", own[i]);
          ssize_t n = readlink(name, target, sizeof(target) - 1);
          if (n <= 0) { lost++; continue; }
          target[n] = 0;
          if (was && strcmp(target, "anon_inode:inotify") == 0) events = read(own[i], buf, sizeof(buf)) > 0;
        }
        printf("%d %d\n", lost, events);
      }
    } else if (line[0] == 'v') {
      char name[64], text[256];
      int watches = 0;
      for (int i = 3; i < 700; i++) {
        snprintf(name, sizeof(name), "/proc/self/fdinfo/%d", i);
        FILE *info = fopen(name, "r");
        while (info && fgets(text, sizeof(text), info)) watches += strncmp(text, "inotify wd", 10) == 0;
        if (info) fclose(info);
      }
      printf("%d\n", watches);
    } else if (line[0] == 'e') {
      struct stat got;
      printf("%d\n", stat(path, &got) == 0 ? 0 : errno);
    } else if (line[0] == 'm') {
      struct stat got;
      printf("%ld\n", stat(path, &got) == 0 ? (long)got.st_mtime : -1L);
    } else if (line[0] == 'c') {
      close(open(path, O_CREAT | O_WRONLY, 0644));
      printf("%s\n", ask(path, &st) == 0 ? "seen" : "unseen");
    } else if (line[0] == 'f') {
      pid_t pid = fork();
      if (pid == 0) _exit(ask(path, &st) == 0 ? 0 : 1);
      int status;
      waitpid(pid, &status, 0);
      printf("%d\n", WEXITSTATUS(status));
    } else if (line[0] == 't') {
      pthread_t t[4];
      busy_dir = path;
      for (int i = 0; i < 4; i++) pthread_create(&t[i], NULL, asker, NULL);
      for (int i = 0; i < 500; i++) {
        char name[4096];
        snprintf(name, sizeof(name), "%s/t%d", path, i);
        close(open(name, O_CREAT | O_WRONLY, 0644));
        if (ask(name, &st) != 0) wrong = 1;
        unlink(name);
        if (ask(name, &st) == 0) wrong = 1;
      }
      __atomic_store_n(&stop, 1, __ATOMIC_RELEASE);
      for (int i = 0; i < 4; i++) pthread_join(t[i], NULL);
      printf("%s\n", wrong ? "wrong" : "right");
    }
  }
  return 0;
}
"""


HARD_LIMIT = resource.getrlimit(resource.RLIMIT_NOFILE)[1] if sys.platform == "linux" else 0
LIMITS = [n for n in (512, 1024) if HARD_LIMIT == resource.RLIM_INFINITY or n <= HARD_LIMIT]
needs_file_limit = unittest.skipUnless(LIMITS, "needs a hard file limit of 512 or more")


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux and a C compiler")
class WineLookupTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.build = tempfile.TemporaryDirectory()
        at = Path(cls.build.name)
        (at / "fake.c").write_text(FAKE)
        (at / "program.c").write_text(PROGRAM)
        (at / "open.c").write_text(OPEN)
        shared = ["cc", "-shared", "-fPIC", "-O2", "-Wall", "-Werror"]
        subprocess.run([*shared, "-o", at / "fake.so", at / "fake.c", "-ldl"], check=True)
        subprocess.run([*shared, "-o", at / "lookup.so", PRELOAD / "winelookup.c", at / "open.c",
                        "-ldl", "-lpthread"], check=True)
        subprocess.run(["cc", "-O1", "-o", at / "program", at / "program.c", "-ldl", "-lpthread"], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.build.cleanup()

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(dir="/tmp")
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name).resolve()
        self.library = root / "library"
        self.game = self.library / "steamapps/common/Game"
        (self.game / "hl2/materials").mkdir(parents=True)
        (self.game / "hl2/Pak.vpk").write_text("x")
        self.devices = root / "pfx/dosdevices"
        self.devices.mkdir(parents=True)
        (self.devices / "s:").symlink_to(self.library)
        (self.devices / "c:").symlink_to(self.library)
        (self.devices / "z:").symlink_to(os.path.relpath("/", self.devices))
        self.drive = f"{self.devices}/s:/steamapps/common/Game"

    def start(self, files=None, **env):
        at = Path(self.build.name)
        limit = (lambda: resource.setrlimit(resource.RLIMIT_NOFILE, (files, files))) if files else None
        self.process = subprocess.Popen(
            [at / "program"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
            preexec_fn=limit,
            env={**os.environ, "LD_PRELOAD": f"{at / 'lookup.so'} {at / 'fake.so'}", **env},
        )
        self.addCleanup(self.process.stdout.close)
        self.addCleanup(self.process.wait)
        self.addCleanup(self.process.stdin.close)

    def tell(self, command, path):
        self.process.stdin.write(f"{command} {path}\n")
        self.process.stdin.flush()
        return self.process.stdout.readline().split()

    def ask(self, path, command="a"):
        kind, inode, asked = self.tell(command, path)
        return kind, inode, int(asked)

    def warm(self, drive=None):
        drive = drive or self.drive
        for i in range(70):
            self.assertEqual(self.ask(f"{drive}/hl2/none{i}")[0], "missing")

    def test_absent_files_and_known_folders_cost_nothing(self):
        self.start()
        self.warm()
        self.assertEqual(self.ask(f"{self.drive}/hl2/other.vmt"), ("missing", "-", 0))
        self.assertEqual(self.ask(f"{self.drive}/hl2/other/deeper/file.vmt"), ("missing", "-", 0))
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials?"), ("missing", "-", 0))
        kind, inode, asked = self.ask(f"{self.drive}/hl2")
        self.assertEqual((kind, int(inode), asked), ("dir", (self.game / "hl2").stat().st_ino, 0))
        self.assertEqual(self.ask(f"{self.drive}/hl2", "s")[2], 0)

    def test_a_known_folder_opens_without_its_path(self):
        self.start()
        self.warm()
        inode = str((self.game / "hl2").stat().st_ino)
        self.assertEqual(self.tell("o", f"{self.drive}/hl2"), ["open", inode, "0", "4", "4"])
        self.assertEqual(self.tell("o", f"{self.drive}/hl2/")[:2], ["open", inode])
        self.assertEqual(self.tell("o", f"{self.drive}/hl2/other")[0], "no")
        (self.game / "hl2").rename(self.game / "gone")
        self.assertEqual(self.tell("o", f"{self.drive}/hl2")[0], "no")

    def test_an_existing_file_opens_from_its_folder(self):
        self.start()
        self.warm()
        self.assertEqual(self.tell("w", f"{self.drive}/hl2/Pak.vpk"), ["both", "x"])
        self.assertEqual((self.game / "hl2/Pak.vpk").read_text(), "xy")
        self.assertEqual(self.tell("w", f"{self.drive}/hl2/other"), ["missing"])
        self.assertEqual(self.tell("w", f"{self.drive}/hl2"), ["no"])
        self.assertEqual(self.tell("w", f"{self.drive}/hl2/materials/Pak.vpk"), ["no"])

    def test_a_folder_the_program_closed_is_opened_again(self):
        self.start()
        self.warm()
        (self.library / "steamapps/common/Other").mkdir()
        self.assertEqual(self.ask(f"{self.drive}/hl2/Pak.vpk")[0], "file")
        self.assertEqual(self.tell("x", str(self.library / "steamapps/common/Other")), ["1"])
        self.assertEqual(self.ask(f"{self.drive}/hl2/Pak.vpk")[0], "file")
        self.assertEqual(self.tell("w", f"{self.drive}/hl2/Pak.vpk"), ["both", "x"])

    def test_a_known_folder_put_on_the_number_of_another_is_not_taken_for_it(self):
        self.start()
        self.warm()
        (self.game / "hl2/save.sav").write_text("a")
        (self.game / "hl2/materials/save.sav").write_text("b")
        self.assertEqual(self.ask(f"{self.drive}/hl2/save.sav")[0], "file")
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[0], "dir")
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials/save.sav")[0], "file")
        self.assertGreaterEqual(int(self.tell("d", f"{self.game}/hl2 {self.game}/hl2/materials")[0]), 0)
        self.assertEqual(self.tell("w", f"{self.drive}/hl2/materials/save.sav"), ["both", "b"])
        self.assertEqual((self.game / "hl2/save.sav").read_text(), "a")

    def test_a_known_folder_put_on_the_number_of_the_watch_stays_open(self):
        self.start()
        self.warm()
        self.assertEqual(self.ask(f"{self.drive}/hl2/Pak.vpk")[0], "file")
        fd = int(self.tell("d", f"{self.game}/hl2 anon_inode:inotify")[0])
        self.assertGreaterEqual(fd, 0)
        self.assertEqual(self.ask(f"{self.drive}/hl2/other")[0], "missing")
        self.assertEqual(os.readlink(f"/proc/{self.process.pid}/fd/{fd}"), str(self.game / "hl2"))

    def test_real_paths_match_the_system(self):
        self.start()
        self.warm()
        (self.game / "hl2/link").symlink_to(self.game / "hl2/Pak.vpk")
        (self.game / "hl2/linked").symlink_to(self.game / "hl2/materials")
        (self.game / "hl2/materials/a.vmt").write_text("x")
        self.assertEqual(self.tell("r", f"{self.drive}/hl2/Pak.vpk"), [str(self.game / "hl2/Pak.vpk"), "1"])
        for name, asked in (("Pak.vpk", "0"), ("materials", "0"), ("materials/", "0"), ("materials/a.vmt", "0"),
                            ("link", "1"), ("linked", "1"), ("linked/a.vmt", "1")):
            want = str((self.game / "hl2" / name).resolve())
            self.assertEqual(self.tell("r", f"{self.drive}/hl2/{name}"), [want, asked], name)
        self.assertEqual(self.tell("r", f"{self.drive}/hl2/other")[0], "-")

    def test_a_folder_time_set_by_another_process(self):
        self.start()
        self.warm()
        os.utime(self.game / "hl2", (1000, 1000))
        self.assertEqual(self.tell("m", f"{self.drive}/hl2"), ["1000"])

    def test_names_and_paths_that_are_too_long(self):
        self.start()
        self.warm()
        self.assertEqual(self.tell("e", f"{self.drive}/hl2/" + "a" * 255), [str(errno.ENOENT)])
        self.assertEqual(self.tell("e", f"{self.drive}/hl2/" + "a" * 256), [str(errno.ENAMETOOLONG)])
        self.assertEqual(self.tell("e", f"{self.drive}/hl2/none" + "/abcdefg" * 520), [str(errno.ENAMETOOLONG)])

    @needs_file_limit
    def test_a_program_that_reuses_the_watch_descriptor_keeps_its_file(self):
        (self.game / "own").write_text("")
        for files in LIMITS:
            with self.subTest(files=files):
                self.start(files)
                self.warm()
                fd = int(self.tell("n", str(self.game / "own"))[0])
                self.assertEqual(fd >= 512, files > 512, "a number the program is not given next")
                self.assertEqual(self.ask(f"{self.drive}/hl2/Pak.vpk")[0], "file")
                self.assertEqual(self.ask(f"{self.drive}/hl2/other")[0], "missing")
                self.assertEqual(os.readlink(f"/proc/{self.process.pid}/fd/{fd}"), str(self.game / "own"))

    @needs_file_limit
    def test_folders_the_program_opened_at_a_reused_number_stay_open(self):
        for files in LIMITS:
            for how in ("z", "2", "3"):
                with self.subTest(files=files, how=how):
                    self.start(files)
                    self.warm()
                    (self.game / "gone").mkdir()
                    self.assertEqual(self.ask(f"{self.drive}/hl2/Pak.vpk")[0], "file")
                    self.assertEqual(self.ask(f"{self.drive}/gone")[0], "dir")
                    self.assertGreaterEqual(int(self.tell(how, str(self.game))[0]), 1)
                    (self.game / "gone").rmdir()
                    self.ask(f"{self.drive}/hl2/other")
                    self.assertEqual(self.tell("q", "-")[0], "0")

    @needs_file_limit
    def test_a_watch_the_program_opened_at_a_reused_number_keeps_its_events(self):
        for files in LIMITS:
            with self.subTest(files=files):
                self.start(files)
                self.warm()
                self.assertEqual(self.tell("y", str(self.game)), ["1"])
                (self.game / "made").write_text("")
                self.ask(f"{self.drive}/hl2/other")
                self.assertEqual(self.tell("q", "-"), ["0", "1"])
                (self.game / "made").unlink()

    def test_a_child_forked_without_the_library_leaves_the_changes_to_its_parent(self):
        self.start()
        self.warm()
        self.assertEqual(self.ask(f"{self.drive}/hl2/new.dat")[0], "missing")
        (self.game / "hl2/new.dat").write_text("x")
        self.assertEqual(self.tell("k", f"{self.drive}/hl2/other"), ["0"])
        self.assertEqual(self.ask(f"{self.drive}/hl2/new.dat")[0], "file")

    def test_a_drive_pointed_elsewhere_is_followed_at_once(self):
        self.start()
        self.warm()
        self.assertEqual(self.tell("r", f"{self.drive}/hl2/Pak.vpk")[0], str(self.game / "hl2/Pak.vpk"))
        other = self.library / "steamapps/common/Second"
        (other / "hl2").mkdir(parents=True)
        (other / "hl2/Pak.vpk").write_text("second")
        link = Path(self.drive)
        while not link.name.endswith(":"):
            link = link.parent
        old = os.readlink(link)
        inside = Path(self.drive).relative_to(link)
        new = self.library.parent / "moved"
        (new / inside).parent.mkdir(parents=True)
        (new / inside).symlink_to(other)
        link.unlink()
        link.symlink_to(new)
        self.assertNotEqual(old, str(new))
        self.assertEqual(self.tell("w", f"{self.drive}/hl2/Pak.vpk")[0], "no")
        self.assertEqual(self.tell("r", f"{self.drive}/hl2/Pak.vpk")[0], str(other / "hl2/Pak.vpk"))
        self.assertEqual((self.game / "hl2/Pak.vpk").read_text(), "x")

    def test_a_file_named_as_a_folder_leaves_no_watch(self):
        self.start()
        self.warm()
        before = self.tell("v", "/")
        for i in range(8):
            (self.game / f"hl2/file{i}").write_text("")
            self.assertEqual(self.tell("r", f"{self.drive}/hl2/file{i}/")[0], "-")
        self.assertEqual(self.tell("v", "/"), before)

    def test_a_link_below_the_drive_does_not_move_the_drive(self):
        self.start()
        self.warm()
        far = self.library / "far/s"
        far.mkdir(parents=True)
        (far / "x").write_text("")
        (self.game / "s").symlink_to(far)
        self.assertEqual(self.tell("r", f"{self.drive}/s/x")[0], str(far / "x"))
        self.assertEqual(self.tell("r", f"{self.drive}/hl2/Pak.vpk")[0], str(self.game / "hl2/Pak.vpk"))

    def test_a_trailing_slash_means_the_folder(self):
        self.start()
        self.warm()
        self.assertEqual(self.ask(f"{self.drive}/hl2/other/"), ("missing", "-", 0))
        self.assertEqual(self.ask(f"{self.drive}/hl2/")[::2], ("dir", 0))
        self.assertEqual(self.ask(f"{self.drive}/hl2/Pak.vpk/")[0], "error")
        self.assertEqual(self.ask(f"{self.drive}/hl2//Pak.vpk")[0], "file")

    def test_looking_for_missing_folders_creates_none(self):
        self.start()
        self.warm()
        for i in range(5):
            self.assertEqual(self.ask(f"{self.drive}/hl2/materials/gone/deeper{i}/file")[0], "missing")
        self.assertEqual(list((self.game / "hl2/materials").iterdir()), [])

    def test_an_existing_file_is_always_asked_for(self):
        self.start()
        self.warm()
        for name in ("Pak.vpk", "Pak.vpk"):
            kind, _, asked = self.ask(f"{self.drive}/hl2/{name}")
            self.assertEqual((kind, asked), ("file", 1))
        # Another spelling may exist on storage that folds case.
        self.assertEqual(self.ask(f"{self.drive}/hl2/PAK.VPK")[2], 1)

    def test_names_storage_may_match_differently_are_asked_for(self):
        self.start()
        self.warm()
        for name in ("PAKFIL~1.VPK", "other.", "other ", "\u00e9t\u00e9"):
            self.assertGreaterEqual(self.ask(f"{self.drive}/hl2/{name}")[2], 1, name)

    def test_changes_by_this_and_other_processes_are_seen_at_once(self):
        self.start()
        self.warm()
        self.assertEqual(self.tell("c", f"{self.drive}/hl2/save.sav"), ["seen"])
        self.assertEqual(self.ask(f"{self.drive}/hl2/late.txt")[0], "missing")
        (self.game / "hl2/late.txt").write_text("x")
        self.assertEqual(self.ask(f"{self.drive}/hl2/late.txt")[0], "file")
        (self.game / "hl2/late.txt").unlink()
        self.assertEqual(self.ask(f"{self.drive}/hl2/late.txt")[0], "missing")
        (self.game / "hl2/new/inner").mkdir(parents=True)
        self.assertEqual(self.ask(f"{self.drive}/hl2/new/inner")[0], "dir")

    def test_a_renamed_or_deleted_folder_is_gone_with_all_below(self):
        self.start()
        self.warm()
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[0], "dir")
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[2], 0)
        self.game.rename(self.game.with_name("Moved"))
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[0], "missing")
        self.game.with_name("Moved").rename(self.game)
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[0], "dir")
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[0], "dir")
        (self.game / "hl2/materials").rmdir()
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials")[0], "missing")

    def test_a_folder_replaced_by_another_answers_for_the_new_one(self):
        self.start()
        self.warm()
        self.ask(f"{self.drive}/hl2/materials")
        (self.game / "fresh").mkdir()
        (self.game / "fresh/only-here").write_text("x")
        (self.game / "hl2/materials").rename(self.game / "old")
        (self.game / "fresh").rename(self.game / "hl2/materials")
        self.assertEqual(int(self.ask(f"{self.drive}/hl2/materials")[1]), (self.game / "hl2/materials").stat().st_ino)
        self.assertEqual(self.ask(f"{self.drive}/hl2/materials/only-here")[0], "file")

    def test_other_drives_and_other_paths_are_left_alone(self):
        self.start()
        self.warm()
        drive = f"{self.devices}/c:/steamapps/common/Game"
        self.warm(drive)
        self.assertEqual(self.ask(f"{drive}/hl2/other"), ("missing", "-", 1))
        self.assertEqual(self.ask(f"{drive}/hl2")[2], 1)
        self.assertEqual(self.ask(f"{self.drive}/hl2/../hl2/materials")[0], "dir")

    def test_a_child_process_asks_the_disk(self):
        self.start()
        self.warm()
        self.assertEqual(self.tell("f", f"{self.drive}/hl2/Pak.vpk"), ["0"])
        self.assertEqual(self.ask(f"{self.drive}/hl2/other"), ("missing", "-", 0))

    def test_threads_never_get_a_stale_answer(self):
        self.start()
        self.warm()
        self.assertEqual(self.tell("t", f"{self.drive}/hl2"), ["right"])

    def test_a_folder_the_game_keeps_writing_to_is_not_listed_forever(self):
        self.start()
        self.warm()
        for i in range(20):
            self.assertEqual(self.tell("c", f"{self.drive}/hl2/log{i}"), ["seen"])
        for _ in range(4):
            result = self.ask(f"{self.drive}/hl2/other")
        self.assertEqual(result, ("missing", "-", 1))

    def test_it_can_be_switched_off(self):
        self.start(DD_NO_WINE_LOOKUP_CACHE="1")
        self.warm()
        self.assertEqual(self.ask(f"{self.drive}/hl2/other"), ("missing", "-", 1))


class WholeTreeTest(WineLookupTest):
    def setUp(self):
        super().setUp()
        self.drive = f"{self.devices}/z:{self.game}"

    def test_internal_folders_of_the_same_drive_are_left_alone(self):
        self.start()
        self.warm()
        inside = f"{self.devices}/z:{self.devices.parent}"
        self.warm(inside)
        # The randomly named prefix can collide in the mount-discovery cache,
        # causing extra ancestor lstats. Require one real full-path lookup anyway.
        self.assertEqual(self.ask(f"{inside}/other", "i"), ("missing", "-", 1))
        self.assertEqual(self.ask(f"{self.drive}/hl2/other"), ("missing", "-", 0))

    def test_internal_folders_do_not_push_each_other_out(self):
        self.start()
        self.warm()
        folders = [self.devices.parent / f"internal{i}" for i in range(40)]
        for folder in folders:
            folder.mkdir()
            self.ask(f"{self.devices}/z:{folder}/other")
        for folder in folders:
            self.assertEqual(self.ask(f"{self.devices}/z:{folder}/other"), ("missing", "-", 1))

    def test_a_link_to_shared_storage_is_followed_at_once(self):
        link = self.library.parent / "library-link"
        link.symlink_to(self.library)
        self.start()
        game = f"{self.devices}/z:{link}/steamapps/common/Game"
        self.warm(game)
        self.assertEqual(self.ask(f"{game}/hl2/other")[0], "missing")
        other = self.library.parent / "library-other"
        (other / "steamapps/common/Game/hl2").mkdir(parents=True)
        (other / "steamapps/common/Game/hl2/other").write_text("x")
        link.unlink()
        link.symlink_to(other)
        self.assertEqual(self.ask(f"{game}/hl2/other")[0], "file")
        self.assertEqual(self.ask(f"{game}/hl2/Pak.vpk")[0], "missing")

    def test_an_internal_folder_that_became_a_link_is_followed_at_once(self):
        swapped = self.library.parent / "swapped"
        (swapped / "inside").mkdir(parents=True)
        self.start()
        self.warm(f"{self.devices}/z:{swapped}/inside")
        shutil.rmtree(swapped)
        swapped.symlink_to(self.library.parent)
        game = f"{self.devices}/z:{swapped}/{self.library.name}/steamapps/common/Game"
        self.warm(game)
        self.assertEqual(self.ask(f"{game}/hl2/other")[0], "missing")
        other = self.library.parent / "other"
        (other / self.library.name / "steamapps/common/Game/hl2").mkdir(parents=True)
        (other / self.library.name / "steamapps/common/Game/hl2/other").write_text("x")
        swapped.unlink()
        swapped.symlink_to(other)
        self.assertEqual(self.ask(f"{game}/hl2/other")[0], "file")

    def test_shared_storage_found_after_internal_folders(self):
        self.start()
        inside = f"{self.devices}/z:{self.devices.parent}"
        self.warm(inside)
        for _ in range(4):
            self.assertEqual(self.ask(f"{self.drive}/hl2/other")[0], "missing")
        self.assertEqual(self.ask(f"{self.drive}/hl2/other"), ("missing", "-", 0))


INDEX_HARNESS_C = r"""
#define _GNU_SOURCE
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "winelookup.c"

static void make_file(const char *dir, const char *name) {
  char path[PATH_MAX];
  snprintf(path, sizeof(path), "%s/%s", dir, name);
  int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
  assert(fd >= 0);
  close(fd);
}

int main(int argc, char **argv) {
  assert(argc == 2);
  const char *root = argv[1];
  uint64_t h1 = 0, h2 = 0;

  assert(hash_folded_entry("Shader_ABC.bin", &h1) == 1);
  assert(h1 == hash_folded("shader_abc.bin", 14));
  assert(hash_folded_entry("file\xE2\x84\xAA.txt", &h2) == 0);
  assert(hash_folded_entry("file\xC5\xBF.txt", &h2) == 0);
  assert(hash_folded_entry("caf\xC3\xA9.dat", &h2) == 1);
  assert(hash_folded_entry("trail\xE2", &h2) == 1);
  assert(hash_folded_entry("trail\xE2\x84", &h2) == 1);
  assert(hash_folded_entry("trail\xC5", &h2) == 1);
  assert(nonzero_hash(0) == 1);

  char large_dir[PATH_MAX];
  snprintf(large_dir, sizeof(large_dir), "%s/large", root);
  assert(mkdir(large_dir, 0755) == 0);
  for (int i = 0; i < 300; i++) {
    char name[48];
    snprintf(name, sizeof(name), "Asset_%04d.pak", i);
    make_file(large_dir, name);
  }
  make_file(large_dir, "CaseTwin");
  make_file(large_dir, "casetwin");

  struct dir *d = calloc(1, sizeof(*d));
  assert(d != NULL);
  d->path = strdup(large_dir);
  d->len = strlen(large_dir);
  d->wd = 17;
  d->fd = -1;
  list(d);
  assert(d->listed == 1 && d->unlistable == 0 && d->n >= 302 && d->names != NULL);
  assert(lacks(d, "asset_0150.pak", 14) == 0);
  assert(lacks(d, "ASSET_0299.PAK", 14) == 0);
  assert(lacks(d, "CASETWIN", 8) == 0);
  assert(lacks(d, "missing_999.pak", 15) == 1);
  assert(lacks(d, "bad~1.pak", 9) == 0);

  char special_dir[PATH_MAX];
  snprintf(special_dir, sizeof(special_dir), "%s/special", root);
  assert(mkdir(special_dir, 0755) == 0);
  make_file(special_dir, "kelvin_\xE2\x84\xAA.dat");
  struct dir *ds = calloc(1, sizeof(*ds));
  assert(ds != NULL);
  ds->path = strdup(special_dir);
  ds->len = strlen(special_dir);
  ds->wd = 18;
  ds->fd = -1;
  list(ds);
  assert(ds->listed == 0 && ds->unlistable == 1 && ds->names == NULL);

  notify = out_of_the_way(inotify_init1(IN_NONBLOCK | IN_CLOEXEC), WATCH_SIGNAL);
  assert(notify >= 0);
  int wd_large = watch(large_dir, WATCHED);
  int wd_special = watch(special_dir, WATCHED);
  assert(wd_large >= 0 && wd_special >= 0 && wd_large != wd_special);

  d->wd = wd_large;
  d->checked = 12345;
  ds->wd = wd_special;
  ds->checked = 12345;

  struct dir *alias = calloc(1, sizeof(*alias));
  assert(alias != NULL);
  alias->path = strdup(large_dir);
  alias->len = strlen(large_dir);
  alias->wd = wd_large;
  alias->fd = -1;
  alias->checked = 12345;
  list(alias);
  assert(alias->listed == 1 && alias->names != NULL);

  d->hash = hash_exact(d->path, d->len);
  alias->hash = hash_exact("alias", 5);
  d->next = buckets[d->hash % BUCKETS];
  buckets[d->hash % BUCKETS] = d;
  alias->next = buckets[alias->hash % BUCKETS];
  buckets[alias->hash % BUCKETS] = alias;
  ds->hash = hash_exact(ds->path, ds->len);
  ds->next = buckets[ds->hash % BUCKETS];
  buckets[ds->hash % BUCKETS] = ds;

  d->wd_next = wd_buckets[wd_slot(d->wd)];
  wd_buckets[wd_slot(d->wd)] = d;
  alias->wd_next = wd_buckets[wd_slot(alias->wd)];
  wd_buckets[wd_slot(alias->wd)] = alias;
  ds->wd_next = wd_buckets[wd_slot(ds->wd)];
  wd_buckets[wd_slot(ds->wd)] = ds;
  ndirs = 3;

  assert(watched_by(-1) == NULL);
  assert(watched_by(99999) == NULL);
  int seen_large = 0;
  for (struct dir *cur = watched_by(wd_large); cur; cur = cur->wd_next)
    if (cur->wd == wd_large) seen_large++;
  assert(seen_large == 2);
  assert(watched_by(wd_special) == ds);

  make_file(large_dir, "late_trigger.pak");
  pump();
  assert(d->checked == 0 && d->listed == 0 && d->names == NULL && d->changes == 1);
  assert(alias->checked == 0 && alias->listed == 0 && alias->names == NULL && alias->changes == 1);
  assert(ds->checked == 12345 && ds->changes == 0);

  reset();
  assert(watched_by(wd_large) == NULL);
  assert(watched_by(wd_special) == NULL);
  assert(all_names == 0 && ndirs == 0);
  return 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and sys.maxsize > 2**32,
                     "needs Linux and a 64-bit C compiler")
class WineLookupIndexTest(unittest.TestCase):
    def compile_and_run(self, extra_flags=(), probe_flags=()):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            probe = root / "ptr8.c"
            probe.write_text("#if __SIZEOF_POINTER__ != 8\n#error not 64-bit\n#endif\n")
            if subprocess.run(["cc", "-E", str(probe)], capture_output=True).returncode != 0:
                self.skipTest("winelookup index requires a 64-bit C compiler target")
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
            work = root / "work"
            work.mkdir()
            harness.write_text(INDEX_HARNESS_C)
            flags = ["-O2", "-Wall", "-Wextra", "-Werror", *extra_flags, "-I", str(PRELOAD),
                     str(harness), "-o", str(binary), "-pthread", "-ldl"]
            build = subprocess.run(["cc", *flags], capture_output=True, text=True)
            if build.returncode != 0:
                self.fail(build.stderr)
            run = subprocess.run([str(binary), str(work)], capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stderr)

    def test_wd_index_and_name_hash_set(self):
        self.compile_and_run()

    def test_wd_index_and_name_hash_set_sanitizers(self):
        san_flags = ("-fsanitize=address,undefined", "-fno-sanitize-recover=undefined")
        self.compile_and_run(extra_flags=san_flags, probe_flags=san_flags)


if __name__ == "__main__":
    unittest.main()
