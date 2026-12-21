import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

int main(int argc, char **argv) {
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
        subprocess.run([cls.cc, "-O1", "-o", str(cls.program), str(tmp / "program.c")], check=True)
        cls.root = tmp / "root"
        cls.root.mkdir(mode=0o755)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_a_read_only_directory_keeps_its_mode(self):
        folder = self.root / "photos"
        folder.mkdir()
        (folder / "old").write_text("x")
        os.chown(folder, 65534, 65534)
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
