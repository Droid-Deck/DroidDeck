import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROBE = r"""
#include <stdio.h>
#include <unistd.h>

int main(int argc, char **argv) {
  for (int i = 1; i < argc; i++) printf("%s\n", access(argv[i], F_OK) == 0 ? "found" : "missing");
  return 0;
}
"""

PATHS = ["/sdcard/marker", "/storage/emulated/0/marker", "/storage/self/primary/marker", "/storage/ABCD-1234/marker",
         "/root/Storage/Games/Added/marker", "/storage//emulated/0/marker", "/storage/./emulated//0/marker"]


class NativeHookSharedStorageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "probe.c").write_text(PROBE)
        cls.probe = tmp / "probe"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.probe), str(tmp / "probe.c")], check=True)
        cls.root = tmp / "root"
        for path in PATHS[:4]:
            (cls.root / path.lstrip("/")).parent.mkdir(parents=True, exist_ok=True)
            (cls.root / path.lstrip("/")).write_text("rootfs")
        cls.added = tmp / "added"
        cls.added.mkdir()
        (cls.added / "marker").write_text("game")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def access(self, binds):
        hook_env = {"DDNATV_ROOT": str(self.root), "DDNATV_BINDS": "|".join(binds), "LD_PRELOAD": str(self.hook)}
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT", "DDNATV_BINDS")}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        out = subprocess.run(cmd + [str(self.probe), *PATHS], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        return out.stdout.splitlines()

    def test_internal_storage_stays_in_the_rootfs_when_it_is_not_mounted(self):
        seen = self.access([f"{self.added}:/root/Storage/Games/Added"])
        self.assertEqual(["found", "found", "found", "missing", "found", "found", "found"], seen)

    def test_a_mounted_folder_inside_internal_storage_does_not_show_the_rest(self):
        seen = self.access(["/storage/emulated/0/Scripts:/storage/emulated/0/Scripts"])
        self.assertEqual(["found", "found", "found", "missing", "missing", "found", "found"], seen)

    def test_internal_storage_is_android_s_own_when_it_is_mounted(self):
        seen = self.access(["/storage/emulated/0:/storage/emulated/0", "/storage/emulated/0:/root/Storage"])
        self.assertEqual(["missing"] * 7, seen)


if __name__ == "__main__":
    unittest.main()
