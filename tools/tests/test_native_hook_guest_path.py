import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROBE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>

int main(int argc, char **argv) {
  const char *(*guest_path)(const char *, char *, size_t) =
      (const char *(*)(const char *, char *, size_t))dlsym(RTLD_DEFAULT, "ddnatv_guest_path");
  if (!guest_path) {
    puts("missing");
    return 0;
  }
  char buf[4096];
  for (int i = 1; i < argc; i++) {
    const char *out = guest_path(argv[i], buf, sizeof(buf));
    printf("%s\n", out ? out : "(none)");
  }
  const char *small = guest_path(argv[1], buf, 4);
  printf("%s\n", small ? small : "(none)");
  return 0;
}
"""


class NativeHookGuestPathTest(unittest.TestCase):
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
        subprocess.run([cls.cc, "-O1", "-o", str(cls.probe), str(tmp / "probe.c"), "-ldl"], check=True)
        cls.root = tmp / "root"
        cls.root.mkdir()
        cls.card = tmp / "card"
        (cls.card / "games").mkdir(parents=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def guest_paths(self, *hosts):
        hook_env = {"DDNATV_ROOT": str(self.root), "DDNATV_BINDS": f"{self.card}:/mnt/droiddeck-sd",
                    "LD_PRELOAD": str(self.hook)}
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT", "DDNATV_BINDS")}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        out = subprocess.run(cmd + [str(self.probe), *hosts], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        return out.stdout.splitlines()

    def test_rootfs_and_mounted_files_get_the_paths_the_guest_knows_them_by(self):
        game = f"{self.root}/root/.local/share/Steam/steamapps/common/rocketleague/Binaries/Win64/RocketLeague.exe"
        seen = self.guest_paths(
            game,
            f"{self.root}/usr/lib/libgone.so (deleted)",
            f"{self.card}/games/Game.exe",
            "/apex/com.android.runtime/lib64/bionic/libc.so",
            "/memfd:wine-mapping (deleted)",
        )
        self.assertEqual([
            "/root/.local/share/Steam/steamapps/common/rocketleague/Binaries/Win64/RocketLeague.exe",
            "/usr/lib/libgone.so (deleted)",
            "/mnt/droiddeck-sd/games/Game.exe",
            "(none)",
            "(none)",
            "(none)",
        ], seen)


if __name__ == "__main__":
    unittest.main()
