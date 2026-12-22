import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"
NAMESPACES = shutil.which("unshare") is not None and subprocess.run(
    ["unshare", "-Urm", "true"], capture_output=True).returncode == 0

PROBE = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

int main(int argc, char **argv) {
  char buf[PATH_MAX];
  if (fchdir(atoi(argv[1])) != 0) return 2;
  syscall(SYS_getcwd, buf, sizeof(buf));
  printf("%s\n", buf);
  printf("%s\n", getcwd(buf, sizeof(buf)) ? buf : strerror(errno));
  char *own = getcwd(NULL, 0);
  printf("%s\n", own ? own : strerror(errno));
  errno = 0;
  own = getcwd(buf, 5);
  int small = errno == ERANGE;
  printf("%s %d\n", own ? own : "none", small);
  return 0;
}
"""


class NativeHookGetcwdTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "probe.c").write_text(PROBE)
        cls.probe = tmp / "probe"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.probe), str(tmp / "probe.c")], check=True)
        cls.root = tmp / "root"
        (cls.root / "bin").mkdir(parents=True)
        cls.game = tmp / "card/steamapps/common/Game"
        cls.game.mkdir(parents=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def ask(self, *wrap, before="true", hook=True, **more):
        env = {**os.environ, "DDNATV_ROOT": str(self.root), "DDNATV_HOOK": str(self.hook), **more}
        fd = os.open(self.game, os.O_RDONLY | os.O_DIRECTORY)
        try:
            preload = f"LD_PRELOAD={self.hook if hook else ''}"
            command = [*self.prefix, *(["-E", preload] if self.prefix else ["env", preload]), str(self.probe), str(fd)]
            out = subprocess.run([*wrap, "sh", "-c", before + ' && exec "$@"', "sh", *command], env=env, pass_fds=[fd],
                                 capture_output=True, text=True, timeout=30)
        finally:
            os.close(fd)
        self.assertEqual(out.returncode, 0, out.stderr)
        return out.stdout.splitlines()

    def test_a_folder_of_this_process(self):
        self.assertEqual(self.ask(), [str(self.game)] * 3 + ["none 1"])

    @unittest.skipUnless(NAMESPACES, "no user namespaces")
    def test_a_folder_another_mount_namespace_opened(self):
        raw, *rest = self.ask("unshare", "-Urm")
        self.assertEqual(raw, f"(unreachable){self.game}")
        self.assertEqual(rest, [str(self.game)] * 2 + ["none 1"])

    @unittest.skipUnless(NAMESPACES, "no user namespaces")
    def test_a_path_that_is_another_folder_here_is_not_the_answer(self):
        raw, *rest = self.ask("unshare", "-Urm", before=f"mount -t tmpfs none {self.game}")
        self.assertEqual(raw, f"(unreachable){self.game}")
        self.assertNotEqual(rest[0], str(self.game))

    @unittest.skipUnless(NAMESPACES, "no user namespaces")
    def test_a_mounted_folder_gets_its_guest_name(self):
        card = self.game.parents[2]
        binds = f"{card}:/mnt/card"
        self.assertEqual(self.ask("unshare", "-Urm", DDNATV_BINDS=binds)[1:3], ["/mnt/card/steamapps/common/Game"] * 2)

    @unittest.skipUnless(NAMESPACES, "no user namespaces")
    def test_a_guest_name_that_another_mount_covers_is_not_given(self):
        card = self.game.parents[2]
        other = card.parent / "other"
        other.mkdir()
        binds = f"{card}:/mnt/card|{other}:/mnt/card/steamapps"
        plain = self.ask("unshare", "-Urm", hook=False)[1:3]
        self.assertEqual(self.ask("unshare", "-Urm", DDNATV_BINDS=binds)[1:3], plain)
