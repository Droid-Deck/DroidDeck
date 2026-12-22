import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest import mock


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
RUN = runpy.run_path(str(BIN / "droiddeck-proton-run"))["main"].__globals__
HINT = "SDL_GAMECONTROLLER_ALLOW_STEAM_VIRTUAL_GAMEPAD"


class SteamVirtualPadTest(unittest.TestCase):
    def environment(self, appid, inherited=None):
        target = RUN["Target"](appid, "/c/pfx", "/games/x", "/lib", "shortcut")
        return RUN["environment"](inherited or {}, target, "/tools/proton", "/steam")

    def test_games_started_without_steam_see_the_pads(self):
        self.assertEqual(self.environment(2601426752)[HINT], "1")
        self.assertEqual(self.environment(620)[HINT], "1")

    def test_a_value_the_player_set_is_kept(self):
        self.assertEqual(self.environment(2601426752, {HINT: "0"})[HINT], "0")

    def test_a_configured_ignore_list_keeps_working(self):
        ignored = {"SDL_GAMECONTROLLER_IGNORE_DEVICES": "0x28de/0x11ff"}
        self.assertNotIn(HINT, self.environment(2601426752, ignored))

    def test_an_ignore_list_in_the_launch_options_keeps_working(self):
        seen = {}

        def execve(entry, argv, env):
            seen.update(env)
            raise SystemExit(0)

        with tempfile.TemporaryDirectory() as tmp:
            target = RUN["Target"]("620", os.path.join(tmp, "compatdata"), tmp, tmp, "steam", tmp)
            with mock.patch.dict(RUN, {
                "steam_options": lambda app, root: "SDL_GAMECONTROLLER_IGNORE_DEVICES=0x28de/0x11ff %command%",
                "steam_launch": lambda app, root: (target, os.path.join(tmp, "game.exe"), []),
                "tools": lambda root: {},
                "startable": lambda root, available: {"Tool": (tmp, "droiddeck-proton-wrap")},
                "mapping": lambda root: {},
                "choose_tool": lambda appid, current, available: ("Tool", "test"),
            }), mock.patch("os.execve", execve), mock.patch("os.chdir"):
                with self.assertRaises(SystemExit):
                    RUN["main"](["--app", "620"])
        self.assertEqual(seen["SDL_GAMECONTROLLER_IGNORE_DEVICES"], "0x28de/0x11ff")
        self.assertNotIn(HINT, seen)


if __name__ == "__main__":
    unittest.main()
