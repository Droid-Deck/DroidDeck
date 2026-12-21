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
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "chown")) {
    for (int i = 2; i < argc; i++) printf("%d ", chown(argv[i], 0, 0) == 0 ? 0 : errno);
    printf("%d\n", fchown(1000, 0, 0) == 0 ? 0 : errno);
    return 0;
  }
  for (int i = 1; i < argc; i++) printf("%d ", access(argv[i], X_OK) == 0 ? 0 : errno);
  printf("\n");
  return 0;
}
"""


class NativeHookAccessTest(unittest.TestCase):
    """access(X_OK) without exec bits says yes only for what the hook starts anyway."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "program.c").write_text(PROGRAM)
        cls.program = tmp / "program"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.program), str(tmp / "program.c")], check=True)
        cls.root = tmp / "root"
        (cls.root / "usr/bin").mkdir(parents=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_program(self, *args):
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root)}
        cmd = list(self.prefix) + [a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v))] if self.prefix else []
        run_env = dict(os.environ) if self.prefix else {**os.environ, **env}
        return subprocess.run(cmd + [str(self.program), *args], env=run_env, capture_output=True, text=True, timeout=120)

    def test_chown_reports_files_that_are_not_there(self):
        own = self.root / "usr/bin/owned"
        own.write_text("x")
        result = self.run_program("chown", "/usr/bin/owned", "/usr/bin/missing")
        self.assertEqual(result.stdout.split(), ["0", "2", "9"], result)

    def test_files_without_exec_bits_in_bin(self):
        dynamic = self.root / "usr/bin/dynamic-no-x"
        shutil.copy(self.program, dynamic)
        dynamic.chmod(0o644)
        script = self.root / "usr/bin/script-no-x"
        script.write_text("#!/bin/sh\necho hi\n")
        script.chmod(0o644)
        data = self.root / "usr/bin/data-no-x"
        data.write_text("not a program\n")
        data.chmod(0o644)
        marked = self.root / "usr/bin/data-x"
        marked.write_text("not a program\n")
        marked.chmod(0o755)
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root)}
        cmd = list(self.prefix) + [a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v))] if self.prefix else []
        run_env = dict(os.environ) if self.prefix else {**os.environ, **env}
        result = subprocess.run(cmd + [str(self.program), "/usr/bin/dynamic-no-x", "/usr/bin/script-no-x", "/usr/bin/data-no-x", "/usr/bin/data-x"],
                                env=run_env, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout.split(), ["0", "0", "13", "0"], result)


if __name__ == "__main__":
    unittest.main()
