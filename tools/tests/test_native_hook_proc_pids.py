import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

# The session preload's pid map (tools/linuxfs/preload/pidmap.c), from DD_TEST_PIDS="old=real;...":
# qemu's -E splits a value at commas.
PIDMAP = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

static int lookup(int id, int to_real) {
  const char *map = getenv("DD_TEST_PIDS");
  while (map && *map) {
    char *end;
    int old = (int)strtol(map, &end, 10);
    int real = (int)strtol(end + 1, &end, 10);
    if (to_real ? old == id : real == id) return to_real ? real : old;
    map = *end == ';' ? end + 1 : end;
  }
  return id;
}

int dd_pid_translating(void) {
  const char *map = getenv("DD_TEST_PIDS");
  return map && *map;
}
int dd_pid_real(int old) { return lookup(old, 1); }
int dd_pid_virtual(int real) { return lookup(real, 0); }

// The hook's raw system calls pass here: with DD_TEST_NO_MEMFD_OPEN a memfd cannot be opened again, as under
// the policy of some Android versions.
int dd_pid_translate_syscall(long number, const long *args, long *ret) {
  const char *path = (const char *)args[1];
  char target[256];
  if (number != SYS_openat || !getenv("DD_TEST_NO_MEMFD_OPEN") || strncmp(path, "/proc/thread-self/fd/", 21)) return 0;
  ssize_t n = readlink(path, target, sizeof(target) - 1);
  if (n <= 0 || strncmp(target, "/memfd:", 7)) return 0;
  errno = EACCES;
  *ret = -1;
  return 1;
}
"""

PROBE = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef CLOSE_RANGE_UNSHARE
#define CLOSE_RANGE_UNSHARE (1U << 1)
#endif

static void show(const char *what, int fd) {
  printf("%s\t", what);
  if (fd < 0) {
    printf("-\n");
    return;
  }
  if ((fcntl(fd, F_GETFL) & O_ACCMODE) != O_RDONLY) {
    fprintf(stderr, "%s: expected a read-only descriptor\n", what);
    exit(6);
  }
  unsigned char buf[4096];
  ssize_t n;
  int any = 0;
  while ((n = read(fd, buf, sizeof(buf))) > 0) {
    for (ssize_t i = 0; i < n; i++) printf("%02x", buf[i]);
    any = 1;
  }
  printf("%s\n", any ? "" : "-");
  close(fd);
}

static void show_at(char *what, char *path, char *bar) {
  *bar = 0;
  int dir = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
  int fd = dir >= 0 ? openat(dir, bar + 1, O_RDONLY | O_CLOEXEC) : -1;
  *bar = '|';
  show(what, fd);
  if (dir >= 0) close(dir);
}

static int slot;

static void *split_status(void *arg) {
  char *path = arg, *bar = strchr(path, '|');
  if (syscall(SYS_close_range, slot, slot, CLOSE_RANGE_UNSHARE) < 0) {
    if (errno != ENOSYS && errno != EINVAL && errno != EPERM) exit(7);
    printf("unsupported\t-\n");
    return NULL;
  }
  if (bar) show_at(path, path + 6, bar);
  else show(path, open(path + 6, O_RDONLY));
  return NULL;
}

int main(int argc, char **argv) {
  for (int i = 1; i < argc; i++) {
    char *bar = strchr(argv[i], '|');
    if (strncmp(argv[i], "self:", 5) == 0) {
      char map[32];
      snprintf(map, sizeof(map), "%s=%d", argv[i] + 5, (int)getpid());
      setenv("DD_TEST_PIDS", map, 1);
    } else if (strncmp(argv[i], "split:", 6) == 0) {
      pthread_t thread;
      slot = bar ? open("/proc/self", O_RDONLY | O_DIRECTORY) : open("/dev/null", O_RDONLY);
      if (slot < 0 || pthread_create(&thread, NULL, split_status, argv[i])) return 7;
      if (pthread_join(thread, NULL)) return 8;
      if (close(slot)) {
        // The close_range fallback can close slot without unsharing the table.
        if (errno != EBADF) return 8;
        printf("unsupported\t-\n");
      }
    } else if (strncmp(argv[i], "readonly:", 9) == 0) {
      close(STDIN_FILENO);
      int spare = dup(STDERR_FILENO);
      if (spare != STDIN_FILENO) return 1;
      close(spare);
      int flags[] = {O_RDONLY, O_RDONLY | O_CLOEXEC, O_RDONLY | O_NONBLOCK | O_CLOEXEC};
      for (size_t n = 0; n < sizeof(flags) / sizeof(*flags); n++) {
        int fd = open(argv[i] + 9, flags[n]);
        if (fd != spare || (fcntl(fd, F_GETFL) & (O_ACCMODE | O_NONBLOCK)) != (flags[n] & O_NONBLOCK) ||
            (fcntl(fd, F_GETFD) & FD_CLOEXEC) != ((flags[n] & O_CLOEXEC) ? FD_CLOEXEC : 0)) {
          fprintf(stderr, "%s: expected read-only fd %d, got %d, flags=%x\n", argv[i], spare, fd, flags[n]);
          return 1;
        }
        int copy = dup(fd);
        char c;
        if (copy < 0 || (fcntl(copy, F_GETFL) & O_ACCMODE) != O_RDONLY ||
            write(copy, "x", 1) != -1 || errno != EBADF || read(fd, &c, 1) != 1) return 2;
        close(copy);
        close(fd);
        int next = dup(STDERR_FILENO);
        if (next != spare) return 3;
        close(next);
      }
    } else if (strncmp(argv[i], "lastfd:", 7) == 0) {
      int dir = bar ? open("/proc", O_RDONLY | O_DIRECTORY) : AT_FDCWD;
      if (bar && dir < 0) return 3;
      struct rlimit limit;
      if (getrlimit(RLIMIT_NOFILE, &limit) < 0) return 3;
      limit.rlim_cur = 32;
      if (setrlimit(RLIMIT_NOFILE, &limit) < 0) return 4;
      int spare = -1, next;
      while ((next = dup(STDERR_FILENO)) >= 0) spare = next;
      if (spare < 0 || errno != EMFILE) return 4;
      close(spare);
      int fd = bar ? openat(dir, bar + 1, O_RDONLY | O_NONBLOCK) : open(argv[i] + 7, O_RDONLY);
      if (fd != spare || (fcntl(fd, F_GETFL) & (O_ACCMODE | O_NONBLOCK)) != (bar ? O_NONBLOCK : 0) ||
          fcntl(fd, F_GETFD) != 0) {
        fprintf(stderr, "expected read-only fd %d, got %d: %s\n", spare, fd, strerror(errno));
        return 5;
      }
      show(argv[i], fd);
    } else if (strncmp(argv[i], "at:", 3) == 0 && bar) {
      show_at(argv[i], argv[i] + 3, bar);
    } else if (strncmp(argv[i], "fopen:", 6) == 0) {
      FILE *file = fopen(argv[i] + 6, "re");
      show(argv[i], file ? dup(fileno(file)) : -1);
      if (file) fclose(file);
    } else {
      show(argv[i], open(argv[i], O_RDONLY | O_CLOEXEC));
    }
  }
  return 0;
}
"""

SLEEPER = r"""
#include <stdio.h>
#include <unistd.h>
int main(void) {
  puts("ready");
  fflush(stdout);
  sleep(60);
  return 0;
}
"""


def unused_pid():
    pid = 30000
    while Path(f"/proc/{pid}").exists():
        pid += 1
    return pid


class NativeHookProcPidsTest(unittest.TestCase):
    """A restored session's old pids, as /proc shows them through the hook (tools/nativeguest/hook/procpids.c)."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "pidmap.c").write_text(PIDMAP)
        cls.pidmap = tmp / "pidmap.so"
        subprocess.run([cls.cc, "-shared", "-fPIC", "-O1", "-o", str(cls.pidmap), str(tmp / "pidmap.c")], check=True)
        for name, source in (("probe", PROBE), ("sleeper", SLEEPER)):
            (tmp / f"{name}.c").write_text(source)
            subprocess.run([cls.cc, "-O1", "-pthread", "-o", str(tmp / name), str(tmp / f"{name}.c")], check=True)
        # process monitors are shown root's ids in status files
        cls.ps = tmp / "bin/ps"
        cls.ps.parent.mkdir()
        shutil.copy(tmp / "probe", cls.ps)
        cls.long_name = "a-file-with-a-name-long-enough-to-overflow-a-small-buffer-0123456789"
        for name in ("session", "sandbox"):
            root = tmp / name
            (root / "etc").mkdir(parents=True)
            (root / "etc/os-release").write_text(name)
            (root / "etc" / cls.long_name).write_text(name + " long")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def start(self, root=None):
        env = {k: v for k, v in os.environ.items() if k != "LD_PRELOAD" and not k.startswith("DDNATV_")}
        if root:
            env.update({"DDNATV_ROOT": str(Path(self.tmp.name) / root), "DDNATV_BINDS": "/proc:/proc"})
        child = subprocess.Popen(list(self.prefix) + [str(Path(self.tmp.name) / "sleeper")], env=env,
                                 stdout=subprocess.PIPE, text=True)
        self.addCleanup(child.stdout.close)
        self.addCleanup(child.wait)
        self.addCleanup(child.kill)
        self.assertEqual("ready", child.stdout.readline().strip())
        return child.pid

    def probe(self, pids, *paths, program=None, extra=None):
        hook_env = {"DDNATV_ROOT": str(Path(self.tmp.name) / "session"), "DDNATV_BINDS": "/proc:/proc",
                    "LD_PRELOAD": f"{self.hook}:{self.pidmap}",
                    "DD_TEST_PIDS": ";".join(f"{old}={real}" for old, real in pids), **(extra or {})}
        env = {k: v for k, v in os.environ.items() if k != "LD_PRELOAD" and not k.startswith("DDNATV_")}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        out = subprocess.run(cmd + [str(program or Path(self.tmp.name) / "probe"), *paths], env=env,
                             capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        return {name: value if value == "-" else bytes.fromhex(value).decode()
                for name, value in (line.split("\t") for line in out.stdout.splitlines())}

    @staticmethod
    def field(status, key):
        return next(line.split(":", 1)[1].split() for line in status.splitlines() if line.startswith(key + ":"))

    def test_status_and_stat_read_relative_to_a_process_directory_give_old_ids(self):
        real = self.start("session")
        old = unused_pid()
        paths = (f"/proc/{old}/status", f"at:/proc/{old}|status", f"at:/proc|{old}/status",
                 f"at:/proc/{old}/task|{old}/status", f"fopen:/proc/{old}/status")
        got = self.probe([(old, real)], *paths, f"at:/proc/{old}|stat", f"/proc/{old}/stat")
        for path in paths:
            self.assertEqual([str(old)], self.field(got[path], "Pid"), path)
        self.assertTrue(got[f"at:/proc/{old}|stat"].startswith(f"{old} ("))
        self.assertEqual(got[f"/proc/{old}/stat"].split(" ")[0], got[f"at:/proc/{old}|stat"].split(" ")[0])

    def test_a_task_below_a_process_directory_is_named_by_its_old_id(self):
        real = self.start("session")
        old = unused_pid()
        got = self.probe([(old, real)], f"at:/proc/{old}|task/{old}/status", f"at:/proc/{old}|task/{old}/stat")
        self.assertEqual([str(old)], self.field(got[f"at:/proc/{old}|task/{old}/status"], "Pid"))
        self.assertTrue(got[f"at:/proc/{old}|task/{old}/stat"].startswith(f"{old} ("))

    def test_a_task_below_proc_self_is_named_by_its_old_id(self):
        old = unused_pid()
        status, stat = f"/proc/self/task/{old}/status", f"/proc/self/task/{old}/stat"
        paths = (status, f"fopen:{status}", f"at:/proc/self|task/{old}/status")
        got = self.probe([], f"self:{old}", *paths, stat)
        for path in paths:
            self.assertEqual([str(old)], self.field(got[path], "Pid"), path)
        self.assertTrue(got[stat].startswith(f"{old} ("))

    def test_translated_files_keep_read_only_access_when_duplicated(self):
        real = self.start("session")
        old = unused_pid()
        self.probe([(old, real)], f"readonly:/proc/{old}/status", f"readonly:/proc/{old}/stat",
                   f"readonly:/proc/{real}/status")

    def test_old_ids_are_given_where_a_memfd_cannot_be_opened_again(self):
        real = self.start("session")
        old = unused_pid()
        shm = Path(self.tmp.name) / "session/tmp/shm"  # where the hook keeps /dev/shm
        shm.mkdir(parents=True, exist_ok=True)
        refused = {"DD_TEST_NO_MEMFD_OPEN": "1"}
        stat, status = f"/proc/{old}/stat", f"/proc/{old}/status"
        got = self.probe([(old, real), (old + 1, os.getpid())], stat, status, extra=refused)
        self.assertTrue(got[stat].startswith(f"{old} ("))
        self.assertEqual([str(old)], self.field(got[status], "Pid"))
        self.probe([(old, real)], f"readonly:{stat}", f"readonly:{status}", extra=refused)
        self.assertEqual([], os.listdir(shm))

    def test_reopen_uses_the_worker_descriptor_table(self):
        real = self.start("session")
        old = unused_pid()
        paths = (f"split:/proc/{old}/status", f"split:/proc/{old}|status", f"split:/proc/{old}|stat")
        got = self.probe([(old, real)], *paths)
        if "unsupported" in got:
            self.skipTest("the runner cannot unshare a worker's file table")
        for path in paths[:2]:
            self.assertIn("Pid:", got[path])
            self.assertEqual([str(old)], self.field(got[path], "Pid"), path)
        self.assertTrue(got[paths[2]].startswith(f"{old} ("))

    def test_reopen_without_a_spare_fd_falls_back_to_the_kernel_file(self):
        real = self.start("session")
        old = unused_pid()
        for reader in (None, self.ps):
            for path in (f"lastfd:/proc/{old}/status", f"lastfd:/proc|{old}/status"):
                with self.subTest(reader=reader, path=path):
                    got = self.probe([(old, real)], path, program=reader)
                    self.assertEqual([str(real)], self.field(got[path], "Pid"))

    def test_monitor_status_without_pid_translation_is_read_only(self):
        real = self.start("session")
        path = f"/proc/{real}/status"
        got = self.probe([], f"readonly:{path}", path, f"at:/proc/{real}|status", program=self.ps)
        self.assertEqual([str(real)], self.field(got[path], "Pid"))
        self.assertEqual(["0"] * 4, self.field(got[path], "Uid"))

    def test_monitor_resolves_the_worker_directory_without_pid_translation(self):
        real = self.start("session")
        path = f"split:/proc/{real}|status"
        got = self.probe([], path, program=self.ps)
        if "unsupported" in got:
            self.skipTest("the runner cannot unshare a worker's file table")
        self.assertEqual([str(real)], self.field(got[path], "Pid"))
        self.assertEqual(["0"] * 4, self.field(got[path], "Uid"))

    def test_a_process_monitor_is_shown_root_ids_with_old_pids(self):
        if os.getuid() == 0:
            self.skipTest("the app's ids are root's already")
        real = self.start("session")
        old = unused_pid()
        paths = (f"/proc/{old}/status", f"at:/proc/{old}|status", f"fopen:/proc/{old}/status")
        monitor = self.probe([(old, real)], *paths, program=self.ps)
        other = self.probe([(old, real)], *paths)
        for path in paths:
            self.assertEqual([str(old)], self.field(monitor[path], "Pid"), path)
            self.assertEqual(["0"] * 4, self.field(monitor[path], "Uid"), path)
            self.assertEqual(["0"] * 4, self.field(monitor[path], "Gid"), path)
            self.assertEqual([str(os.getuid())] * 4, self.field(other[path], "Uid"), path)

    def test_a_root_descriptor_opened_by_old_id_keeps_that_process_view(self):
        sandboxed = self.start("sandbox")
        other = self.start("session")
        old = unused_pid()
        # the old id names `sandboxed`, whose real id is another restored process's old one
        pids = [(old, sandboxed), (sandboxed, other)]
        at, path = f"at:/proc/{old}/root|etc/os-release", f"/proc/{old}/root/etc/os-release"
        got = self.probe(pids, at, path)
        self.assertEqual("sandbox", got[path])
        self.assertEqual("sandbox", got[at])

    def test_a_long_path_below_an_old_id_is_translated(self):
        # a program without the hook: the kernel resolves its root, by its real id only
        real = self.start()
        old = unused_pid()
        path = f"/proc/{old}/root{self.tmp.name}/sandbox/etc/{self.long_name}"
        got = self.probe([(old, real)], path, f"fopen:{path}")
        self.assertEqual("sandbox long", got[path])
        self.assertEqual("sandbox long", got[f"fopen:{path}"])


if __name__ == "__main__":
    unittest.main()
