import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static const char *folder;
static pthread_barrier_t together;
static void *set_owner(void *group) {
  char name[64];
  long failed = 0;
  for (int i = 0; i < 800; i++) {
    snprintf(name, sizeof(name), "%s/f%d", folder, i);
    pthread_barrier_wait(&together);
    failed += (group ? chown(name, -1, 5678) : chown(name, 1234, -1)) != 0;
  }
  return (void *)failed;
}

int main(int argc, char **argv) {
  if (argc > 2 && !strcmp(argv[2], "loop")) {
    char name[64];
    int failed = 0;
    for (int i = 0; i < atoi(argv[3]); i++) {
      snprintf(name, sizeof(name), "%s/%d-%d", argv[1], (int)getpid(), i);
      int fd = open(name, O_WRONLY | O_CREAT, 0644);
      failed += fd < 0;
      if (fd >= 0) close(fd);
      failed += unlink(name) != 0;
    }
    printf("%d\n", failed);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "watch")) {
    struct stat st;
    long other = 0, looks = 0;
    for (time_t end = time(NULL) + 4; time(NULL) < end; looks++) other += stat(argv[1], &st) != 0 || (st.st_mode & 07777) != 0555;
    printf("%ld %d\n", other, looks > 1000);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "chown")) {
    pthread_t group;
    long failed = 0;
    void *other;
    folder = argv[1];
    pthread_barrier_init(&together, NULL, 2);
    pthread_create(&group, NULL, set_owner, (void *)1);
    failed = (long)set_owner(NULL);
    pthread_join(group, &other);
    printf("%ld\n", failed + (long)other);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "owners")) {
    char name[64];
    struct stat st;
    for (int i = 0; i < 800; i++) {
      snprintf(name, sizeof(name), "%s/f%d", argv[1], i);
      if (stat(name, &st) || st.st_uid != 1234 || st.st_gid != 5678) printf("%s %d:%d ", name, st.st_uid, st.st_gid);
    }
    return 0;
  }
  if (chdir(argv[1]) != 0) return 1;
  int fd = open("made", O_WRONLY | O_CREAT, 0644);
  printf("%d ", fd >= 0 ? 0 : errno);
  if (fd >= 0) close(fd);
  printf("%d ", unlink("old") == 0 ? 0 : errno);
  printf("%d ", mkdir("dir", 0755) == 0 ? 0 : errno);
  printf("%d\n", rename("made", "renamed") == 0 ? 0 : errno);
  return 0;
}
"""


class NativeHookDirRightsTest(unittest.TestCase):
    """The programs are root: a read-only directory of the app's takes their names, and keeps its mode."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        if os.getuid() != 0 or not shutil.which("setpriv"):
            raise unittest.SkipTest("needs root, to run the program as another user")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name).resolve()
        tmp.chmod(0o755)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        cls.hook.chmod(0o755)
        (tmp / "program.c").write_text(PROGRAM)
        cls.program = tmp / "program"
        subprocess.run([cls.cc, "-O1", "-pthread", "-o", str(cls.program), str(tmp / "program.c")], check=True)
        cls.root = tmp / "root"
        cls.root.mkdir(mode=0o755)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def folder(self, name):
        folder = self.root / name
        folder.mkdir()
        os.chown(folder, 65534, 65534)
        (self.root / "var/lib").mkdir(parents=True, exist_ok=True)
        os.chown(self.root / "var/lib", 65534, 65534)
        return folder

    def start(self, *args):
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root)}
        cmd = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"]
        cmd += [*self.prefix, *(a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v)))] if self.prefix else ["env", *("%s=%s" % e for e in env.items())]
        return subprocess.Popen([*cmd, str(self.program), *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)

    def test_programs_that_use_a_read_only_directory_at_once_all_can_and_it_keeps_its_mode(self):
        folder = self.folder("shared")
        folder.chmod(0o555)
        watching = self.start("/shared", "watch")
        loops = [self.start("/shared", "loop", "300") for _ in range(6)]
        self.assertEqual([p.communicate(timeout=60)[0] for p in loops], ["0\n"] * 6)
        self.assertEqual(watching.communicate(timeout=60)[0], "0 1\n")
        self.assertEqual(folder.stat().st_mode & 0o7777, 0o555)

    def test_a_killed_program_does_not_leave_a_directory_writable(self):
        folder = self.folder("killed")
        folder.chmod(0o555)
        left = 0
        for i in range(40):
            loop = self.start("/killed", "loop", "1000000")
            time.sleep(0.15 + i % 7 / 100)
            loop.kill()
            loop.communicate()
            left += folder.stat().st_mode & 0o7777 != 0o555
            if left:
                break
        self.assertEqual(self.start("/killed", "loop", "1").communicate(timeout=60)[0], "0\n")
        self.assertEqual(folder.stat().st_mode & 0o7777, 0o555)

    def test_a_user_and_a_group_set_at_once_are_both_kept(self):
        folder = self.folder("owned")
        for i in range(800):
            (folder / ("f%d" % i)).write_text("x")
            os.chown(folder / ("f%d" % i), 65534, 65534)
            (folder / ("f%d" % i)).chmod(0o444 if i % 2 else 0o000)
        self.assertEqual(self.start("/owned", "chown").communicate(timeout=60)[0], "0\n")
        self.assertEqual(self.start("/owned", "owners").communicate(timeout=60)[0], "")
        self.assertEqual({(folder / ("f%d" % i)).stat().st_mode & 0o7777 for i in range(800)}, {0o444, 0o000})

    def test_a_read_only_directory_keeps_its_mode(self):
        folder = self.folder("photos")
        (folder / "old").write_text("x")
        os.chown(folder / "old", 65534, 65534)
        folder.chmod(0o555)
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root)}
        cmd = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"]
        if self.prefix:
            cmd += list(self.prefix) + [a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v))]
            env = dict(os.environ)
        else:
            env = {**os.environ, **env}
        result = subprocess.run(cmd + [str(self.program), "/photos"], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout, "0 0 0 0\n", result)
        self.assertEqual(sorted(p.name for p in folder.iterdir()), ["dir", "renamed"])
        self.assertEqual(folder.stat().st_mode & 0o7777, 0o555)


if __name__ == "__main__":
    unittest.main()
