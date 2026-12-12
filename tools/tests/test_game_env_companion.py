import contextlib
import io
import json
import runpy
import tempfile
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
MODULE = runpy.run_path(str(BIN / "droiddeck-game-env"))
companion_launch = MODULE["companion_launch"]
store_game_exe = MODULE["store_game_exe"]
engine_fixes = MODULE["engine_fixes"]


class CompanionLaunchTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        self.game = self.home / "common/Isaac"
        (self.game / "REPENTOGONLauncher").mkdir(parents=True)
        (self.game / "isaac-ng.exe").write_text("")
        self.command = ["/proton", "waitforexitandrun", str(self.game / "isaac-ng.exe"), "-steam"]

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, games):
        path = self.home / ".config/droiddeck/companions.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({"version": 1, "games": games}))

    def launch(self, app_id="250900"):
        with contextlib.redirect_stderr(io.StringIO()):
            return companion_launch(self.command, app_id, self.home)

    def test_no_file_leaves_the_command(self):
        self.assertEqual((self.command, {}), self.launch())

    def test_swaps_the_exe_and_appends_arguments(self):
        (self.game / "REPENTOGONLauncher/REPENTOGONLauncher.exe").write_text("")
        self.write({"250900": {"id": "isaacduo", "exe": {"replace": "ISAAC-NG.exe", "with": "REPENTOGONLauncher/REPENTOGONLauncher.exe"},
                               "args": ["--luadebug", "--stealth-mode"], "env": {"WINEDLLOVERRIDES": "dinput8=n,b"}}})
        command, env = self.launch()
        self.assertEqual(["/proton", "waitforexitandrun", str(self.game / "REPENTOGONLauncher/REPENTOGONLauncher.exe"),
                          "-steam", "--luadebug", "--stealth-mode"], command)
        self.assertEqual({"WINEDLLOVERRIDES": "dinput8=n,b"}, env)

    def test_game_fixes_still_see_the_game_exe(self):
        hades = self.home / "common/Hades II/Ship"
        (hades / "mod").mkdir(parents=True)
        (hades / "Hades2.exe").write_text("")
        (hades / "mod/loader.exe").write_text("")
        self.command = ["/proton", "waitforexitandrun", str(hades / "Hades2.exe")]
        self.write({"1145350": {"exe": {"replace": "Hades2.exe", "with": "mod/loader.exe"}}})
        command, _ = self.launch("1145350")
        self.assertEqual(str(hades / "mod/loader.exe"), command[2])
        self.assertEqual(str(hades / "Hades2.exe"), store_game_exe(command[2]))
        fixes, _, _ = engine_fixes(command[2], command[3:], "1145350")
        self.assertEqual("12_2", fixes.get("VKD3D_FEATURE_LEVEL"))

    def test_missing_replacement_starts_the_game_itself(self):
        self.write({"250900": {"exe": {"replace": "isaac-ng.exe", "with": "REPENTOGONLauncher/REPENTOGONLauncher.exe"}}})
        self.assertEqual(self.command, self.launch()[0])

    def test_replacement_cannot_leave_the_game_folder(self):
        (self.home / "common/evil.exe").write_text("")
        self.write({"250900": {"exe": {"replace": "isaac-ng.exe", "with": "../evil.exe"}}})
        self.assertEqual(self.command, self.launch()[0])

    def test_other_games_are_untouched(self):
        self.write({"250900": {"args": ["--luadebug"]}})
        self.assertEqual((self.command, {}), self.launch("12200"))

    def test_unreadable_file_is_ignored(self):
        path = self.home / ".config/droiddeck/companions.json"
        path.parent.mkdir(parents=True)
        path.write_text("{")
        self.assertEqual((self.command, {}), self.launch())


if __name__ == "__main__":
    unittest.main()
