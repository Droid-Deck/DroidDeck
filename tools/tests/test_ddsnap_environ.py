from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main

int main(int argc, char **argv) {
  extern char **environ;
  int vpid = atoi(argv[3]);
  if (!strcmp(argv[1], "save")) {
    save_owner_environment(argv[2], vpid, getpid());
    return 0;
  }
  take_owner_environment(argv[2], vpid);
  for (char **e = environ; *e; e++) write_all(1, *e, strlen(*e) + 1);
  return 0;
}
"""

OWNER = {
    "SteamAppId": "413150",
    "SteamGameId": "413150",
    "STEAM_COMPAT_DATA_PATH": "/games/a=b",
    "STEAM_COMPAT_TOOL_PATHS": "/tools/proton:/tools/runtime",
    "PROTON_NO_ESYNC": "1",
    "WINEPREFIX": "/games/pfx",
    "DROIDDECK_EPIC_HIDDEN": "",
}


class DdsnapEnvironTest(unittest.TestCase):
    def setUp(self):
        cc, self.prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.dir = Path(folder.name)
        source = self.dir / "environ.c"
        source.write_text(PROGRAM)
        self.exe = self.dir / "environ"
        subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, source, "-o", self.exe], check=True)

    def run_with(self, env, action, vpid):
        done = subprocess.run([*self.prefix, self.exe, action, self.dir, str(vpid)], env=env, check=True,
                              capture_output=True, timeout=60)
        return dict(entry.split("=", 1) for entry in done.stdout.decode().split("\0") if entry)

    def test_a_restorer_starts_with_the_variables_that_tell_whose_the_process_is(self):
        self.run_with({"HOME": "/saved", "DDH_TABLE": "800:1:2:3", "SteamAppIdOther": "1", **OWNER}, "save", 100)
        restorer = {"HOME": "/restorer", "PROTON_LOG": "1"}
        loaded = self.run_with(restorer, "load", 100)
        self.assertEqual({"HOME": "/restorer", **OWNER}, loaded)

        # saved again after the load, when /proc shows the restorer's environment
        self.run_with(loaded, "save", 100)
        self.assertEqual({"HOME": "/restorer", **OWNER}, self.run_with(restorer, "load", 100))

    def test_a_process_does_not_keep_the_game_of_the_one_that_started_it(self):
        self.run_with({"HOME": "/saved", "DD_CDP_PORT": "8080"}, "save", 101)
        self.run_with({}, "save", 102)
        game = {"HOME": "/restorer", **OWNER}
        self.assertEqual({"HOME": "/restorer", "DD_CDP_PORT": "8080"}, self.run_with(game, "load", 101))
        self.assertEqual({"HOME": "/restorer"}, self.run_with(game, "load", 102))


if __name__ == "__main__":
    unittest.main()
