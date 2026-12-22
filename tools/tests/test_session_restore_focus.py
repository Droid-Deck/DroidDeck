from pathlib import Path
import re
import subprocess
import unittest


SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"


class RestoreGameWindowTest(unittest.TestCase):
    def restore(self, app, focused, game_display=None):
        function = re.search(r"^dd_restore_game_window\(\) \{\n.*?^\}\n", SESSION.read_text(encoding="utf-8"), re.M | re.S).group(0)
        script = f"""
set -u
DISPLAY=:0
xprop() {{
  case "$*" in
    *-set*) echo "$DISPLAY ${{*: -2}}" ;;
    *) echo "GAMESCOPE_FOCUSED_APP(CARDINAL) = {focused}" ;;
  esac
}}
{f'STEAM_GAME_DISPLAY_0={game_display}' if game_display else ''}
{function}
dd_restore_game_window {app}
"""
        result = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=10)
        self.assertEqual("", result.stderr)
        return result.returncode, result.stdout.strip()

    def test_only_the_games_display_is_asked(self):
        self.assertEqual((0, ":1 GAMESCOPE_RESTORE_FOCUS_WINDOW 1"), self.restore(570, 570, ":1"))

    def test_one_xwayland_is_asked_itself(self):
        self.assertEqual((0, ":0 GAMESCOPE_RESTORE_FOCUS_WINDOW 1"), self.restore(570, 570))

    def test_nothing_is_asked_after_the_game_lost_the_focus(self):
        self.assertEqual((1, ""), self.restore(570, 769, ":1"))
        self.assertEqual((1, ""), self.restore(570, "", ":1"))


if __name__ == "__main__":
    unittest.main()
