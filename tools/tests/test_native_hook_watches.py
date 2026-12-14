import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

# Stands in for libc's inotify_add_watch behind the hook. Armed, it acts as a snapshot restore landing
# after the kernel added the watch: the instance is made anew and empty, the hook replays what it noted.
# Raw system calls: the hook's syscall() hands inotify_add_watch back to the hook.
RESTORER = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <sys/inotify.h>
#include <sys/syscall.h>

static long raw(long nr, long a, long b, long c) {
  register long x8 __asm__("x8") = nr;
  register long x0 __asm__("x0") = a;
  register long x1 __asm__("x1") = b;
  register long x2 __asm__("x2") = c;
  __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
  return x0;
}

int dd_restore_after_add;

void dd_simulate_restore(int fd) {
  long fresh = raw(SYS_inotify_init1, IN_NONBLOCK, 0, 0);
  raw(SYS_dup3, fresh, fd, 0);
  raw(SYS_close, fresh, 0, 0);
  ((void (*)(void))dlsym(RTLD_DEFAULT, "ddnatv_rewatch"))();
}

int inotify_add_watch(int fd, const char *path, uint32_t mask) {
  long wd = raw(SYS_inotify_add_watch, fd, (long)path, mask);
  if (wd < 0) {
    errno = (int)-wd;
    return -1;
  }
  if (dd_restore_after_add) {
    dd_restore_after_add = 0;
    dd_simulate_restore(fd);
  }
  return (int)wd;
}
"""

PROBE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <unistd.h>

static int watches(int fd) {
  char path[64], text[4096];
  snprintf(path, sizeof(path), "/proc/self/fdinfo/%d", fd);
  int f = open(path, O_RDONLY);
  ssize_t n = read(f, text, sizeof(text) - 1);
  close(f);
  text[n > 0 ? n : 0] = 0;
  int count = 0;
  for (char *at = text; (at = strstr(at, "inotify wd:")); at++) count++;
  return count;
}

int main(int argc, char **argv) {
  char a[512], b[512], c[512], file[600];
  snprintf(a, sizeof(a), "%s/a", argv[2]);
  snprintf(b, sizeof(b), "%s/b", argv[2]);
  snprintf(c, sizeof(c), "%s/c", argv[2]);
  mkdir(a, 0755);
  mkdir(b, 0755);
  mkdir(c, 0755);
  void (*restore)(int) = (void (*)(int))dlsym(RTLD_DEFAULT, "dd_simulate_restore");
  int *armed = (int *)dlsym(RTLD_DEFAULT, "dd_restore_after_add");
  if (!strcmp(argv[1], "reuse")) {
    int fd = inotify_init1(0);
    inotify_add_watch(fd, a, IN_CREATE);
    inotify_add_watch(fd, b, IN_CREATE);
    close(fd);
    int again = inotify_init1(0);
    printf("same %d\n", again == fd);
    inotify_add_watch(again, c, IN_CREATE);
    restore(again);
    printf("watches %d\n", watches(again));
  } else {
    int fd = inotify_init1(IN_NONBLOCK);
    inotify_add_watch(fd, a, IN_CREATE);
    *armed = 1;
    int wd = inotify_add_watch(fd, b, IN_CREATE);
    printf("watches %d\n", watches(fd));
    snprintf(file, sizeof(file), "%s/new", b);
    close(open(file, O_CREAT | O_WRONLY, 0644));
    char events[4096] __attribute__((aligned(8)));
    ssize_t n = read(fd, events, sizeof(events));
    printf("event %d\n", n > 0 && ((struct inotify_event *)events)->wd == wd);
    restore(fd);
    printf("replayed %d\n", watches(fd));
  }
  return 0;
}
"""


class NativeHookWatchesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "restorer.c").write_text(RESTORER)
        cls.restorer = tmp / "restorer.so"
        subprocess.run([cls.cc, "-shared", "-fPIC", "-O1", "-o", str(cls.restorer), str(tmp / "restorer.c"), "-ldl"], check=True)
        (tmp / "probe.c").write_text(PROBE)
        cls.probe = tmp / "probe"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.probe), str(tmp / "probe.c"), "-ldl"], check=True)
        cls.root = tmp / "root"
        cls.root.mkdir()

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_probe(self, mode):
        with tempfile.TemporaryDirectory(dir=self.root) as dirs:
            dirs = "/" + Path(dirs).name  # as the program inside the root sees it
            hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": f"{self.hook}:{self.restorer}"}
            env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
            if self.prefix:
                cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
            else:
                cmd = []
                env.update(hook_env)
            out = subprocess.run(cmd + [str(self.probe), mode, dirs], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        return dict(line.split() for line in out.stdout.splitlines())

    def test_watches_of_a_closed_instance_are_not_replayed_onto_one_reusing_its_number(self):
        seen = self.run_probe("reuse")
        self.assertEqual("1", seen["same"])
        self.assertEqual("1", seen["watches"])

    def test_a_restore_between_the_kernel_add_and_its_note_keeps_the_watch(self):
        seen = self.run_probe("late")
        self.assertEqual({"watches": "2", "event": "1", "replayed": "2"}, seen)


if __name__ == "__main__":
    unittest.main()
