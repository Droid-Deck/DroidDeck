from pathlib import Path
import runpy
import unittest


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


if __name__ == "__main__":
    unittest.main()
