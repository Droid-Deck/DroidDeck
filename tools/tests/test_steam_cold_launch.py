import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"
SOURCE = SESSION.read_text()
START = SOURCE.index("    steam_hold_launch() {")
END = SOURCE.index('    if [ -s "$HOME/.dd-autolaunch" ]; then', START)
assert START >= 0
LAUNCH_BLOCK = textwrap.dedent(SOURCE[START:END])
SHORTCUT = str((3551182975 << 32) | 0x02000000)


class SteamColdLaunchTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.launch_dir = self.root / "session"
        self.launch_dir.mkdir()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.agent_args = self.root / "agent-args"
        self.sleep_args = self.root / "sleep-args"
        self.agent_count = self.root / "agent-count"
        self.focus_count = self.root / "focus-count"

        xprop = self.bin / "xprop"
        xprop.write_text(
            "#!/bin/sh\n"
            "n=$(cat \"$FOCUS_COUNT\" 2>/dev/null || echo 0); n=$((n + 1)); echo $n > \"$FOCUS_COUNT\"\n"
            "[ ! -f \"$HOME/overview-focus\" ] || { echo \"GAMESCOPE_FOCUSED_APP(CARDINAL) = $(cat \"$HOME/overview-focus\")\"; exit; }\n"
            "i=0; last=769\n"
            "for f in $FOCUS; do i=$((i + 1)); last=$f; [ \"$i\" -eq \"$n\" ] && break; done\n"
            "echo \"GAMESCOPE_FOCUSED_APP(CARDINAL) = $last\"\n")
        xprop.chmod(0o755)
        agent = self.bin / "droiddeck-agent"
        agent.write_text(
            "#!/bin/sh\n"
            "printf '%s\n' \"$@\" > \"$AGENT_ARGS\"\n"
            "echo \"$*\" >> \"$HOME/agent-calls\"\n"
            "n=$(cat \"$AGENT_COUNT\" 2>/dev/null || echo 0); n=$((n + 1)); echo $n > \"$AGENT_COUNT\"\n"
            "[ \"$1\" = --steam-ready ] && exit \"${READY_STATUS:-0}\"\n"
            "if [ \"$1\" = --wait-steam-shortcut-overview ] && [ -n \"$OVERVIEW_FOCUS\" ]; then echo \"$OVERVIEW_FOCUS\" > \"$HOME/overview-focus\"; fi\n"
            "[ -z \"$AGENT_FAIL_AFTER\" ] || [ \"$n\" -le \"$AGENT_FAIL_AFTER\" ] || exit 1\n"
            "exit \"$AGENT_STATUS\"\n")
        agent.chmod(0o755)
        sleep = self.bin / "sleep"
        sleep.write_text("#!/bin/sh\nprintf '%s\n' \"$@\" >> \"$SLEEP_ARGS\"\n")
        sleep.chmod(0o755)
        pgrep = self.bin / "pgrep"
        pgrep.write_text(
            "#!/bin/sh\n"
            "printf '%s\\n' \"$@\" > \"$HOME/pgrep-args\"\n"
            "n=$(cat \"$HOME/pgrep-count\" 2>/dev/null || echo 0); n=$((n + 1)); echo $n > \"$HOME/pgrep-count\"\n"
            "[ \"$n\" -ge \"${RUNNING_AFTER:-999}\" ]\n")
        pgrep.chmod(0o755)
        self.block = LAUNCH_BLOCK.replace("/usr/local/bin/droiddeck-agent", str(agent))

    def run_launch(self, target, focus="769", helper_status=0, running_after=999, ready_status=0, overview_focus="", fail_after=""):
        env = dict(os.environ, HOME=str(self.root), DD_LAUNCH_DIR=str(self.launch_dir),
                   PATH=str(self.bin) + os.pathsep + os.environ["PATH"],
                   AGENT_ARGS=str(self.agent_args), SLEEP_ARGS=str(self.sleep_args),
                   AGENT_COUNT=str(self.agent_count), AGENT_STATUS=str(helper_status),
                   FOCUS=focus, FOCUS_COUNT=str(self.focus_count), RUNNING_AFTER=str(running_after),
                   READY_STATUS=str(ready_status), OVERVIEW_FOCUS=overview_focus, AGENT_FAIL_AFTER=str(fail_after))
        script = self.block + "\nprintf 'ARG:%s\n' \"$@\"\nwait\n"
        url = target if target.startswith("steam://") else "steam://rungameid/" + target
        result = subprocess.run(["bash", "-c", script, "cold-launch", url],
                                env=env, text=True, capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        return result

    def hand_offs(self, result):
        return [l for l in result.stdout.splitlines() if "launching the requested game" in l]

    def test_a_shortcut_that_takes_focus_is_handed_over_once_without_waiting_for_the_overview(self):
        result = self.run_launch(SHORTCUT, focus="769 4242")
        self.assertEqual(SHORTCUT, (self.launch_dir / "steam-game").read_text().strip())
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertEqual(["--steam-ready"], self.agent_args.read_text().splitlines())
        self.assertFalse(self.sleep_args.exists())

    def test_a_shortcut_that_never_takes_focus_is_handed_over_again_after_the_overview_wait(self):
        result = self.run_launch(SHORTCUT, focus="769", helper_status=0)
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertIn("clearing the pending launch interstitial", result.stdout)
        self.assertEqual(["--steam-clear-pending-interstitial", "3551182975"], self.agent_args.read_text().splitlines())
        self.assertEqual(["1"] * 120, self.sleep_args.read_text().split())

    def test_a_timed_out_overview_still_gets_one_more_hand_off(self):
        result = self.run_launch(SHORTCUT, focus="769", helper_status=1)
        self.assertEqual(2, len(self.hand_offs(result)), result.stdout)
        self.assertIn("overview status 1", result.stdout)
        self.assertIn("launching the requested game again", result.stdout)

    def test_a_steam_that_never_reports_ready_still_gets_the_launch(self):
        result = self.run_launch("413150", ready_status=1)
        self.assertEqual("413150", (self.launch_dir / "steam-game").read_text().strip())
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertEqual(["1"] * 150, self.sleep_args.read_text().split())

    def test_a_focus_change_does_not_end_the_readiness_wait(self):
        result = self.run_launch("413150", focus="769 4242", ready_status=1)
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertEqual(["1"] * 30, self.sleep_args.read_text().split())

    def test_a_game_still_starting_without_a_window_is_not_launched_twice(self):
        result = self.run_launch(SHORTCUT, running_after=1)
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertEqual(["--steam-clear-pending-interstitial", "3551182975"], self.agent_args.read_text().splitlines())
        self.assertEqual(["-f", "reaper SteamLaunch AppId=3551182975( |$)"],
                         (self.root / "pgrep-args").read_text().splitlines())
        self.assertIn("already starting", result.stdout)

    def test_a_game_starting_during_the_overview_wait_is_not_launched_twice(self):
        result = self.run_launch(SHORTCUT, running_after=2)
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertTrue(self.agent_args.exists())
        self.assertIn("started while waiting", result.stdout)

    def test_a_game_that_takes_focus_during_the_overview_wait_is_not_started_twice(self):
        result = self.run_launch(SHORTCUT, helper_status=0, overview_focus="4242")
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertNotIn("clearing the pending launch interstitial", result.stdout)
        self.assertNotIn("launching the requested game again", result.stdout)

    def test_native_app_id_recovers_pending_steps_without_relaunching(self):
        result = self.run_launch("413150")
        self.assertEqual("413150", (self.launch_dir / "steam-game").read_text().strip())
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertEqual(["1"] * 120, self.sleep_args.read_text().split())
        self.assertEqual(["--steam-clear-pending-interstitial", "413150"], self.agent_args.read_text().splitlines())
        self.assertEqual(121, int(self.agent_count.read_text()))

    def test_native_app_recovery_does_not_stop_for_an_install_script_or_repeat_a_failed_launch(self):
        result = self.run_launch("413150", helper_status=1, running_after=1)
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertEqual(121, int(self.agent_count.read_text()))
        self.assertEqual(["--steam-clear-pending-interstitial", "413150"], self.agent_args.read_text().splitlines())

    def test_a_continued_step_is_not_followed_by_a_second_launch_when_a_later_probe_fails(self):
        result = self.run_launch(SHORTCUT, focus="769", helper_status=0, fail_after=2)
        self.assertIn("continued a pending launch step", result.stdout)
        self.assertEqual(1, len(self.hand_offs(result)), result.stdout)
        self.assertNotIn("launching the requested game again", result.stdout)

    def test_only_the_shortcut_fallback_answers_interstitials(self):
        for target, expected in ((SHORTCUT, 1), ("413150", 0)):
            (self.root / "agent-calls").unlink(missing_ok=True)
            self.focus_count.unlink(missing_ok=True)
            self.agent_count.unlink(missing_ok=True)
            self.run_launch(target)
            calls = (self.root / "agent-calls").read_text().splitlines()
            with self.subTest(target=target):
                self.assertEqual(expected, sum(call.endswith("--answer-interstitials") for call in calls))

    def test_a_restart_for_a_game_uses_the_same_hand_off(self):
        loop = SOURCE[SOURCE.index('      if [ -s "$HOME/.dd-restart-game" ]; then'):SOURCE.index('      if [ -f "$HOME/.dd-restart-once" ]; then')]
        self.assertIn('steam_hold_launch "$_dd_again" &', loop)
        self.assertNotIn("set -- \"steam://rungameid/", loop)
        script = self.block + '\nsteam_hold_launch "%s"\n' % SHORTCUT
        env = dict(os.environ, HOME=str(self.root), DD_LAUNCH_DIR=str(self.launch_dir),
                   PATH=str(self.bin) + os.pathsep + os.environ["PATH"],
                   AGENT_ARGS=str(self.agent_args), SLEEP_ARGS=str(self.sleep_args),
                   AGENT_COUNT=str(self.agent_count), AGENT_STATUS="1",
                   FOCUS="769", FOCUS_COUNT=str(self.focus_count))
        result = subprocess.run(["bash", "-c", script, "restart"], env=env, text=True, capture_output=True, timeout=10, check=True)
        self.assertEqual(SHORTCUT, (self.launch_dir / "steam-game").read_text().strip(), result.stdout)
        self.assertEqual(2, len(self.hand_offs(result)), result.stdout)

    def test_non_game_steam_urls_remain_on_the_original_startup_arguments(self):
        url = "steam://open/library"
        result = self.run_launch(url)
        self.assertIn("ARG:" + url, result.stdout)
        self.assertFalse((self.launch_dir / "steam-game").exists())
        self.assertFalse(self.agent_args.exists())


if __name__ == "__main__":
    unittest.main()
