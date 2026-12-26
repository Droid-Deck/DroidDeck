import json
import os
import runpy
import shutil
import subprocess
import tempfile
import time
import unittest
import unittest.mock
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))


class MachlatorToolTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        self.tools = self.tmp / "compatibilitytools.d"
        self.tools.mkdir()
        self.tool = self.tools / COMPAT["MAC_TOOL_DIR"]
        self.runtime = self.tmp / "runtime" / "machlator"
        self.runtime.parent.mkdir()

    def make_runtime(self, body="#!/bin/sh\nexit 0\n"):
        self.runtime.write_text(body)
        self.runtime.chmod(0o755)

    def test_registered_as_a_macos_tool_once_the_runtime_is_staged(self):
        self.make_runtime()
        self.assertTrue(COMPAT["build_mac_tool"](str(self.tool), str(self.runtime)))
        self.assertEqual(sorted(os.listdir(self.tool)), sorted(COMPAT["MAC_FILES"]))
        vdf = (self.tool / "compatibilitytool.vdf").read_text()
        self.assertIn('"from_oslist" "macos"', vdf)
        self.assertIn('"to_oslist" "linux"', vdf)
        self.assertIn('"/machlator-tool %verb%"', (self.tool / "toolmanifest.vdf").read_text())
        self.assertTrue(os.access(self.tool / COMPAT["MAC_LAUNCHER"], os.X_OK))

    def test_a_saved_proton_waits_while_the_macos_build_is_installed(self):
        mac = COMPAT["MAC_TOOL"]
        proton = {"name": "GE-Proton11-7", "display": "GE", "dir": "GE-Proton11-7", "valve": False}
        saved = {"10": {"valve": False, "dir": "GE-Proton11-7"}}
        state = {"tools": [proton], "games_applied": dict(saved), "mac": ["10"]}
        self.assertEqual(COMPAT["settle_game_requests"](saved, state, {"10": mac}, [proton]), (saved, False))
        requested = COMPAT["requested_games"](saved, [proton])
        self.assertEqual(COMPAT["mac_overrides"](state, ["10"], {"10": mac}, requested), {"10": mac})
        self.assertEqual(COMPAT["mac_overrides"](state, [], {"10": mac}, requested), {})
        self.assertEqual(COMPAT["mac_overrides"](state, [], {"10": mac}, {}), {"10": None})
        missing = COMPAT["requested_games"](saved, [])
        self.assertEqual(COMPAT["mac_overrides"](state, [], {"10": mac}, missing), {"10": None})

    def test_machlator_picked_in_steam_replaces_the_saved_proton(self):
        mac = COMPAT["MAC_TOOL"]
        proton = {"name": "GE-Proton11-7", "display": "GE", "dir": "GE-Proton11-7", "valve": False}
        saved = {"10": {"valve": False, "dir": "GE-Proton11-7"}}
        for state in ({"mac": []}, {"mac": ["11"]}, {}):
            state = dict(state, tools=[proton], games_applied=dict(saved))
            self.assertEqual(COMPAT["settle_game_requests"](saved, state, {"10": mac}, [proton]), ({}, True))
            self.assertEqual(COMPAT["settle_game_requests"](saved, state, {"10": mac}, [proton], mac=["10"]), (saved, False))

    def test_machlator_picked_in_steam_survives_registrations(self):
        mac = COMPAT["MAC_TOOL"]
        proton = {"name": "GE-Proton11-7", "display": "GE", "dir": "GE-Proton11-7", "valve": False}
        base = {"name": COMPAT["TOOL"], "display": "Proton", "dir": "", "valve": True}
        saved = {"10": {"valve": False, "dir": "GE-Proton11-7"}}
        config = self.tmp / "config" / "config.vdf"
        config.parent.mkdir()
        config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" {' + "".join(
            ' "%s" { "name" "%s" "config" "" "priority" "250" }' % row for row in (("0", COMPAT["TOOL"]), ("10", mac))) + " } } } } }")
        (self.tmp / "games.json").write_text(json.dumps({"version": 1, "games": saved}))
        (self.tmp / "state.json").write_text(json.dumps(
            {"default": COMPAT["TOOL"], "tools": [base, proton], "games_applied": saved, "picked": ["10"]}))
        for _ in range(3):
            COMPAT["register_default"](str(config), ["10"], default=COMPAT["TOOL"], catalog=[base, proton],
                                       directory=str(self.tmp), mac=[])
            self.assertEqual(COMPAT["read_config_mapping"](str(config))["10"], mac)
        self.assertEqual(json.loads((self.tmp / "games.json").read_text())["games"], {})

    def test_a_macos_build_the_state_never_recorded_keeps_its_saved_proton_at_startup(self):
        mac = COMPAT["MAC_TOOL"]
        proton = {"name": "GE-Proton11-7", "display": "GE", "dir": "GE-Proton11-7", "valve": False}
        base = {"name": COMPAT["TOOL"], "display": "Proton", "dir": "", "valve": True}
        app = str(0x80000010)
        saved = {app: {"valve": False, "dir": "GE-Proton11-7"}}
        config, listing = self.tmp / "config" / "config.vdf", self.tmp / "added.json"
        config.parent.mkdir()
        for marked in (True, False):
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" {' + "".join(
                ' "%s" { "name" "%s" "config" "" "priority" "250" }' % row for row in (("0", COMPAT["TOOL"]), (app, mac))) + " } } } } }")
            (self.tmp / "games.json").write_text(json.dumps({"version": 1, "games": saved}))
            (self.tmp / "state.json").write_text(json.dumps({"default": COMPAT["TOOL"], "tools": [base, proton], "games_applied": saved}))
            listing.write_text(json.dumps([{"appid": int(app), "exe": "/game", "mac": marked}]))
            with self.subTest(marked), mock.patch.dict(os.environ, DD_ADDED_GAMES=str(listing)):
                COMPAT["register_default"](str(config), [], default=COMPAT["TOOL"], catalog=[base, proton], directory=str(self.tmp))
                self.assertEqual(json.loads((self.tmp / "games.json").read_text())["games"], saved if marked else {})

    def test_steam_lists_it_with_the_staged_version(self):
        self.make_runtime()
        COMPAT["build_mac_tool"](str(self.tool), str(self.runtime))
        self.assertIn('"display_name" "Machlator macOS"', (self.tool / "compatibilitytool.vdf").read_text())
        (self.runtime.parent / "version").write_text("0.4.58-1 4f0c2a")
        COMPAT["build_mac_tool"](str(self.tool), str(self.runtime))
        self.assertIn('"display_name" "Machlator macOS 0.4.58-1"', (self.tool / "compatibilitytool.vdf").read_text())

    def test_taken_away_when_the_runtime_is_not_staged(self):
        self.tool.mkdir()
        (self.tool / "compatibilitytool.vdf").write_text("old")
        self.assertFalse(COMPAT["build_mac_tool"](str(self.tool), str(self.runtime)))
        self.assertFalse(self.tool.exists())

    def test_never_adopted_as_a_proton(self):
        self.make_runtime()
        COMPAT["build_mac_tool"](str(self.tool), str(self.runtime))
        before = (self.tool / "compatibilitytool.vdf").read_text()
        self.assertEqual(COMPAT["adopt_extras"](str(self.tools)), {})
        self.assertEqual((self.tool / "compatibilitytool.vdf").read_text(), before)
        self.assertFalse((self.tool / COMPAT["EXTRA_WRAPPER"]).exists())

    def test_a_build_that_does_not_know_machlator_leaves_it_alone(self):
        # Such a build's adopt_extras has no Machlator exemption; the dot folder is what keeps it out.
        self.make_runtime()
        COMPAT["place_mac_tool"](str(self.tools), str(self.runtime))
        before = (self.tool / "compatibilitytool.vdf").read_text()
        plain = self.tools / COMPAT["MAC_TOOL"]
        shutil.copytree(self.tool, plain)
        with mock.patch.dict(COMPAT["adopt_extras"].__globals__, MAC_TOOL="not-known-here"):
            self.assertEqual(set(COMPAT["adopt_extras"](str(self.tools)).values()), {COMPAT["MAC_TOOL"]})
        self.assertTrue((plain / COMPAT["EXTRA_WRAPPER"]).exists())
        self.assertEqual((self.tool / "compatibilitytool.vdf").read_text(), before)
        self.assertFalse((self.tool / COMPAT["EXTRA_WRAPPER"]).exists())
        self.assertIn('"from_oslist" "macos"', before)

    def test_a_game_on_the_adopted_plain_folder_keeps_machlator_after_the_move(self):
        self.make_runtime()
        state_dir = self.tmp / "state"
        state_dir.mkdir()
        adopted = {"name": COMPAT["MAC_TOOL"], "display": "machlator", "dir": COMPAT["MAC_TOOL"], "valve": False}
        valve = {"name": COMPAT["TOOL"], "display": "Proton Experimental ARM64", "dir": COMPAT["SOURCES"][0], "valve": True}
        config = self.tmp / "config" / "config.vdf"
        config.parent.mkdir()

        def run(with_tool):
            (state_dir / "state.json").write_text(json.dumps({"default": COMPAT["TOOL"], "tools": [valve, adopted]}))
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                              '"0" { "name" "%s" "config" "" "priority" "75" } '
                              '"1562430" { "name" "%s" "config" "" "priority" "250" } } } } } }'
                              % (COMPAT["TOOL"], COMPAT["MAC_TOOL"]))
            if with_tool:
                COMPAT["place_mac_tool"](str(self.tools), str(self.runtime))
            else:
                shutil.rmtree(self.tool, ignore_errors=True)
            with mock.patch.dict(COMPAT["register_default"].__globals__, steam_running=lambda: False):
                COMPAT["register_default"](str(config), ["1562430"], catalog=[valve], directory=str(state_dir))
            return COMPAT["read_config_mapping"](str(config)).get("1562430")

        self.assertEqual(run(with_tool=True), COMPAT["MAC_TOOL"])
        self.assertNotEqual(run(with_tool=False), COMPAT["MAC_TOOL"])

    def test_a_plain_machlator_folder_is_replaced_by_the_dot_folder(self):
        self.make_runtime()
        adopted = self.tools / COMPAT["MAC_TOOL"]
        adopted.mkdir()
        (adopted / "compatibilitytool.vdf").write_text('"from_oslist" "windows"')
        (adopted / COMPAT["EXTRA_WRAPPER"]).write_text("#!/bin/sh\n")
        self.assertTrue(COMPAT["place_mac_tool"](str(self.tools), str(self.runtime)))
        self.assertFalse(adopted.exists())
        self.assertEqual(sorted(os.listdir(self.tool)), sorted(COMPAT["MAC_FILES"]))

    def test_the_x86_64_client_does_not_mirror_it_as_a_proton(self):
        script = (BIN / "droiddeck-steam-x64").read_text()
        skip = next(line for line in script.splitlines() if "droiddeck-direct|droiddeck-fex" in line and "continue" in line)
        self.assertIn("|" + COMPAT["MAC_TOOL"] + ")", skip)

    def test_launcher_starts_the_runtime_with_the_titles_compatdata(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        out = self.tmp / "args"
        self.make_runtime('#!/bin/sh\nprintf "%%s\\n" "$@" > %s\nenv > %s.env\necho $$ > %s.pid\n'
                          'sed "s/.*) //" /proc/$$/stat | cut -d" " -f20 > %s.start\n' % (out, out, out, out))
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        compat = self.tmp / "compatdata" / "1562430"
        listed = self.tmp / "machlator-apps"
        cloud = self.tmp / "cloud"
        cloud.write_text('#!/bin/sh\necho "$* $(test -f %s && echo after || echo before)" >> %s.log\n' % (out, cloud))
        cloud.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(compat), SteamAppId="1562430", HOME=str(self.tmp),
                   DD_MACHLATOR_APPS=str(listed), DD_MACHLATOR_CLOUD=str(cloud))
        game = "/games/DREDGE/DREDGE.app"
        self.assertEqual(subprocess.run([str(launcher), "getcompatpath", game], env=env, capture_output=True,
                                        text=True).stdout, game + "\n")
        subprocess.run([str(launcher), "waitforexitandrun", game, "-arg"], env=env, check=True)
        self.assertEqual(out.read_text().split("\n")[:4], ["--data", str(compat / "machlator"), game, "-arg"])
        environment = (self.tmp / "args.env").read_text()
        self.assertNotIn("ENABLE_GAMESCOPE_WSI=0", environment)
        self.assertFalse((self.tmp / "cloud.log").exists())
        # The game's own pid and start time, not the launcher's or the launch's history.
        self.assertEqual(listed.read_text(), "1562430 %s %s\n" % ((self.tmp / "args.pid").read_text().strip(),
                                                                 (self.tmp / "args.start").read_text().strip()))
        self.assertIn("DISABLE_VK_LAYER_VALVE_steam_fossilize_1=1", environment)
        self.assertTrue((compat / "machlator" / "logs").is_dir())

    def store_launch(self, code, verb="waitforexitandrun"):
        """A shortcut of another store's game, whose store launcher answers with [code] before the game."""
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        steps = self.tmp / "steps"
        steps.unlink(missing_ok=True)
        self.make_runtime('#!/bin/sh\necho "game $3" >> %s\nexit 3\n' % steps)
        store = self.tmp / "store"
        store.write_text('#!/bin/sh\necho "$@" >> %s\n[ "$1" = --exited ] || exit %d\n' % (steps, code))
        store.chmod(0o755)
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compatdata/2968465441"), SteamAppId="0", HOME=str(self.tmp),
                   DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD="/nonexistent", DD_STORE_LAUNCH=str(store))
        done = subprocess.run([str(launcher), verb, "Game.app"], env=env)
        return done.returncode, steps.read_text().splitlines() if steps.exists() else []

    def test_a_store_games_saves_are_synced_around_it(self):
        self.assertEqual(self.store_launch(10), (3, ["Game.app", "game Game.app", "--exited --code 3 Game.app"]))
        # gamescope reports a shortcut by its compatdata folder's name, since Steam passes no app id.
        self.assertTrue((self.tmp / "apps").read_text().startswith("2968465441 "))

    def how_it_ended(self, script, stop=False, marker="echo playing\n"):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        self.make_runtime("#!/bin/sh\n" + marker + script)
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        log = self.tmp / "compatdata/1562430/machlator/logs/last-run.txt"
        log.unlink(missing_ok=True)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compatdata/1562430"), SteamAppId="1562430",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD="/nonexistent",
                   DD_STORE_LAUNCH="/nonexistent")
        run = subprocess.Popen([str(launcher), "waitforexitandrun", "Game.app"], env=env)
        if stop:
            for _ in range(200):
                if log.is_file() and "playing" in log.read_text():
                    break
                time.sleep(0.05)
            run.terminate()
        code = run.wait(timeout=30)
        return code, log.read_text().split("\n", 1)

    def test_the_run_log_says_how_the_game_ended(self):
        for script, code, line in (("exit 0\n", 0, "exit code 0"), ("exit 3\n", 3, "exit code 3"),
                                   ("kill -KILL $$\n", 137, "exit code 137 (signal 9 if it was killed)")):
            with self.subTest(line):
                self.assertEqual((code, ["playing", "\nmachlator: the game ended with %s\n" % line]), self.how_it_ended(script))

    def test_an_earlier_run_never_writes_into_the_log_of_a_later_one(self):
        self.overlapping_runs()

    def test_an_earlier_run_without_a_log_of_its_own_leaves_a_later_one_alone(self):
        self.overlapping_runs(staged=False)

    def test_a_later_run_without_a_log_of_its_own_leaves_the_running_one_alone(self):
        self.overlapping_runs(later_staged=False)

    def overlapping_runs(self, staged=True, later_staged=True):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        self.make_runtime('#!/bin/sh\nfor last; do :; done\necho "playing $last"\ntouch "$HOME/began-$last"\nwhile [ ! -e "$HOME/end-$last" ]; do sleep 0.05; done\n[ "$last" = one ] && exit 5\nexit 0\n')
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        first = self.tmp / "first-machlator-tool"
        text = launcher.read_text()
        self.assertIn("exec 8>> \"$log\"", text)
        first.write_text(text if staged else text.replace("exec 8>> \"$log\"", "exec 8>> /nonexistent/log"))
        first.chmod(0o755)
        if not later_staged:
            launcher.write_text(text.replace("exec 8>> \"$log\"", "exec 8>> /nonexistent/log"))
        log = self.tmp / "compatdata/1562430/machlator/logs/last-run.txt"
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compatdata/1562430"), SteamAppId="1562430",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD="/nonexistent",
                   DD_STORE_LAUNCH="/nonexistent")
        runs = []
        try:
            for name, tool in (("one", first), ("two", launcher)):
                runs.append(subprocess.Popen([str(tool), "waitforexitandrun", name], env=env))
                for _ in range(200):
                    if (self.tmp / ("began-" + name)).exists():
                        break
                    time.sleep(0.05)
            (self.tmp / "end-one").touch()
            self.assertEqual(5, runs[0].wait(timeout=30))
            ended = "\nmachlator: the game ended with exit code %d\n"
            self.assertEqual("playing two\n" if later_staged else "playing one\n" + ended % 5, log.read_text())
            (self.tmp / "end-two").touch()
            self.assertEqual(0, runs[1].wait(timeout=30))
            self.assertEqual("playing two\n" + ended % 0 if later_staged else "playing one\n" + ended % 5, log.read_text())
            self.assertEqual([log], list(log.parent.iterdir()))
        finally:
            for name in ("one", "two"):
                (self.tmp / ("end-" + name)).touch()
            for run in runs:
                run.wait(timeout=30)

    def test_a_log_that_cannot_be_made_does_not_stop_the_game(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        self.make_runtime('#!/bin/sh\necho playing\ntouch "$HOME/played"\nexit 3\n')
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        log = self.tmp / "compatdata/1562430/machlator/logs/last-run.txt"
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compatdata/1562430"), SteamAppId="1562430",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD="/nonexistent",
                   DD_STORE_LAUNCH="/nonexistent")
        log.parent.mkdir(parents=True)
        log.write_text("an earlier run\n")
        def play():
            run = subprocess.run([str(launcher), "waitforexitandrun", "Game.app"], env=env, timeout=30, capture_output=True, text=True)
            self.assertEqual(3, run.returncode)
            self.assertTrue((self.tmp / "played").is_file())
            (self.tmp / "played").unlink()
            return run.stdout

        with self.subTest("left behind"):
            gone = subprocess.Popen(["true"])
            gone.wait()
            left = log.parent / (".last-run.%d.7" % gone.pid)
            running = log.parent / (".last-run.%d.7" % os.getpid())
            left.write_text("a run that was killed\n")
            running.write_text("a run that still plays\n")
            play()
            self.assertFalse(left.exists())
            self.assertTrue(running.exists())
            running.unlink()
            log.write_text("an earlier run\n")
        with self.subTest("replaced"), log.open() as earlier:
            self.assertEqual("", play())
            self.assertEqual("playing\n\nmachlator: the game ended with exit code 3\n", log.read_text())
            self.assertEqual("an earlier run\n", earlier.read())
        with self.subTest("a folder in the log's place"):
            log.unlink()
            log.mkdir()
            self.assertEqual("playing\n\nmachlator: the game ended with exit code 3\n", play())
            self.assertEqual([log], list(log.parent.iterdir()))
            self.assertEqual([], list(log.iterdir()))
            log.rmdir()
        with self.subTest("no log can be opened"):
            text = launcher.read_text()
            self.assertIn("exec 8>> \"$log\"", text)
            launcher.write_text(text.replace("exec 8>> \"$log\"", "exec 8>> /nonexistent/log"))
            log.write_text("an earlier run\n")
            self.assertEqual("", play())
            self.assertEqual("playing\n\nmachlator: the game ended with exit code 3\n", log.read_text())
            log.unlink()
            log.mkdir()
            self.assertEqual("playing\n", play())
            log.rmdir()
        with self.subTest("a later run puts its log in place first"):
            tools = self.tmp / "tools"
            tools.mkdir()
            shim = tools / "mv"
            shim.write_text('#!/bin/sh\nfor last; do :; done\necho "a later run" > "$last.new"\n/bin/mv -fT "$last.new" "$last"\nexit 1\n')
            shim.chmod(0o755)
            launcher.write_text(text.replace("exec 8>> \"$log\"", "exec 8>> /nonexistent/log"))
            log.write_text("an earlier run\n")
            env["PATH"] = str(tools) + ":" + os.environ["PATH"]
            with log.open() as earlier:
                self.assertEqual("", play())
                self.assertEqual("a later run\n", log.read_text())
                self.assertEqual("playing\n\nmachlator: the game ended with exit code 3\n", earlier.read())
            env["PATH"] = os.environ["PATH"]
        with self.subTest("the log cannot be put in place"):
            self.assertIn("mv -fT", text)
            launcher.write_text(text.replace("mv -fT", "false"))
            log.write_text("an earlier run\n")
            self.assertEqual("playing\n\nmachlator: the game ended with exit code 3\n", play())
            self.assertEqual("an earlier run\n", log.read_text())
            self.assertEqual([log], list(log.parent.iterdir()))
        with self.subTest("the start cannot be reported"):
            self.assertIn("exec 7<> <(:)", text)
            launcher.write_text(text.replace("exec 7<> <(:)", "exec 7<> /nonexistent/pipe"))
            self.assertEqual("", play())
            self.assertEqual("playing\n\nmachlator: the game ended with exit code 3\n", log.read_text())

    STOP_THE_LAUNCHER = 'launcher=$(/bin/sed "s/.*) //" "/proc/$game/stat" | cut -d" " -f2)\n' \
                        'if grep -q machlator-tool "/proc/$launcher/cmdline"; then kill -TERM "$launcher"; sleep 0.3; fi\n'
    STOPPED_WHILE = {
        "the log is made": ("rm", '#!/bin/sh\ncase "$*" in *last-run*) kill -TERM $PPID ;; esac\nexec /bin/rm "$@"\n'),
        "the game is prepared": ("sed", '#!/bin/sh\ngame=${2#/proc/}\ngame=${game%/stat}\n' + STOP_THE_LAUNCHER + 'exec /bin/sed "$@"\n'),
    }

    def stopped_before_the_game(self, logs, app, listed=False, kept=None, **extra):
        tools = self.tmp / "tools"
        tools.mkdir(exist_ok=True)
        self.make_runtime('#!/bin/sh\ntouch "$HOME/played"\n')
        logs.mkdir(parents=True, exist_ok=True)
        launcher = self.tmp / "machlator-tool"
        text = COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime))
        launcher.write_text(text)
        launcher.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compatdata" / app), SteamAppId=app,
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_STORE_LAUNCH="/nonexistent",
                   PATH=str(tools) + ":" + os.environ["PATH"], **extra)
        for when, (tool, body) in self.STOPPED_WHILE.items():
            for before, staged in (("the run before\n", True), ("the run before\n", False), (None, True)):
                if kept and not staged:
                    continue
                with self.subTest(when=when, before=before, staged=staged):
                    launcher.write_text(text if staged else text.replace('exec 8>> "$log"', "exec 8>> /nonexistent/log"))
                    log = logs / "last-run.txt"
                    log.unlink(missing_ok=True)
                    if before:
                        log.write_text(before)
                    shim = tools / tool
                    shim.write_text(body)
                    shim.chmod(0o755)
                    result = subprocess.run([str(launcher), "waitforexitandrun", "Game.app"], env=env, timeout=30)
                    shim.unlink()
                    self.assertEqual(143, result.returncode)
                    self.assertFalse((self.tmp / "played").exists())
                    self.assertEqual(listed, (self.tmp / "apps").exists())
                    self.assertEqual(kept or before, log.read_text() if log.exists() else None)
                    self.assertEqual([], [entry.name for entry in logs.iterdir() if "last-run" in entry.name and entry != log])

    def test_a_stop_while_the_log_is_put_in_place_ends_a_started_launch(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        body = '#!/bin/sh\n/bin/mv "$@" || exit\ngame=$PPID\n' + self.STOP_THE_LAUNCHER
        with unittest.mock.patch.object(type(self), "STOPPED_WHILE", {"the log is put in place": ("mv", body)}):
            self.stopped_before_the_game(self.tmp / "compatdata/1562430/machlator/logs", "1562430", listed=True,
                                         kept="\nmachlator: the game ended with exit code 143 (signal 15 if it was killed) after a stop request\n",
                                         DD_MACHLATOR_CLOUD="/nonexistent")

    def test_a_stop_before_the_game_starts_keeps_it_from_starting(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        self.stopped_before_the_game(self.tmp / "compatdata/1562430/machlator/logs", "1562430", DD_MACHLATOR_CLOUD="/nonexistent")

    def test_a_launcher_killed_before_the_game_starts_starts_no_game(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        self.make_runtime('#!/bin/sh\ntouch "$HOME/played"\n')
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        for step in ("sed", "mv"):
            with self.subTest(step):
                self.launcher_killed_at(launcher, step)
                self.assertFalse((self.tmp / "played").exists())
                self.assertEqual(step == "mv", (self.tmp / "apps").exists())

    def launcher_killed_at(self, launcher, step):
        tools = self.tmp / ("tools-" + step)
        tools.mkdir()
        killed = self.tmp / ("killed-" + step)
        real = shutil.which(step)
        shim = tools / step
        if step == "sed":
            shim.write_text('#!/bin/sh\ngame=${2#/proc/}\ngame=${game%%/stat}\n'
                            'launcher=$("%s" "s/.*) //" "/proc/$game/stat" | cut -d" " -f2)\n'
                            'if [ "$game" = "$PPID" ] || grep -q machlator-tool "/proc/$launcher/cmdline"; then\n'
                            '  kill -KILL "$launcher"; sleep 0.3; touch "%s"\nfi\nexec "%s" "$@"\n' % (real, killed, real))
        else:
            shim.write_text('#!/bin/sh\n"%s" "$@"\nrc=$?\n'
                            'launcher=$(awk \'/^PPid:/ { print $2 }\' "/proc/$PPID/status")\n'
                            'if grep -q machlator-tool "/proc/$launcher/cmdline"; then\n'
                            '  kill -KILL "$launcher"; sleep 0.3; touch "%s"\nfi\nexit $rc\n' % (real, killed))
        shim.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compatdata/1562430"), SteamAppId="1562430",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_STORE_LAUNCH="/nonexistent",
                   DD_MACHLATOR_CLOUD="/nonexistent", PATH=str(tools) + ":" + os.environ["PATH"])
        result = subprocess.run([str(launcher), "waitforexitandrun", "Game.app"], env=env, timeout=30)
        self.assertEqual(-9, result.returncode)
        for _ in range(100):
            if killed.exists():
                break
            time.sleep(0.05)
        time.sleep(0.7)
        self.assertTrue(killed.exists())

    def test_a_stop_before_the_game_starts_leaves_no_saves_to_send(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        data = self.tmp / "compatdata/1091500/machlator-76561198000000001"
        (data / "windows-cloud").mkdir(parents=True)
        (data / "windows-cloud/account").write_text("76561198000000001")
        cloud = self.tmp / "cloud"
        cloud.write_text('#!/bin/sh\n[ "$1" != account ] || echo 76561198000000001\n[ "$1" != sync ] || echo sync >> "$HOME/syncs"\n')
        cloud.chmod(0o755)
        self.stopped_before_the_game(data / "logs", "1091500", DD_MACHLATOR_CLOUD=str(cloud), DD_LAUNCH_DIR=str(self.tmp))
        self.assertEqual([], list((data / "logs").glob("windows-cloud.playing.*")))
        self.assertFalse((self.tmp / "machlator-cloud-pending").exists())
        self.assertEqual(["sync"] * 6, (self.tmp / "syncs").read_text().split())

    def test_a_stop_after_the_game_ended_is_not_noted(self):
        text = COMPAT["MAC_LAUNCHER_SH"]
        ended = "    [ -n \"$woken\" ] || break\n"
        self.assertIn(ended, text)
        late = "    [ -z \"$woken\" ] || continue\n    kill -TERM $$\n    break\n"
        with unittest.mock.patch.dict(COMPAT, MAC_LAUNCHER_SH=text.replace(ended, late)):
            self.assertEqual((3, ["playing", "\nmachlator: the game ended with exit code 3\n"]), self.how_it_ended("exit 3\n"))

    def test_the_game_is_listed_for_touches_before_it_starts(self):
        self.assertEqual(0, self.how_it_ended('cat "$HOME/apps" > "$HOME/seen"\necho $$ > "$HOME/pid"\nsed "s/.*) //" /proc/$$/stat | cut -d" " -f20 > "$HOME/start"\n')[0])
        app, pid, start = (self.tmp / "seen").read_text().split()
        self.assertEqual(("1562430", (self.tmp / "pid").read_text().strip()), (app, pid))
        self.assertEqual((self.tmp / "start").read_text().strip(), start)

    def test_a_stop_reaches_the_game_and_is_noted(self):
        self.assertEqual((143, ["playing", "\nmachlator: the game ended with exit code 143 (signal 15 if it was killed) after a stop request\n"]),
                         self.how_it_ended("exec sleep 30\n", stop=True))

    def test_a_game_that_ends_itself_on_a_stop_keeps_its_exit_code(self):
        self.assertEqual((3, ["playing", "\nmachlator: the game ended with exit code 3 after a stop request\n"]),
                         self.how_it_ended("trap 'exit 3' TERM\necho playing\nwhile :; do sleep 0.02; done\n", stop=True, marker=""))

    def test_a_game_without_saves_to_sync_just_runs(self):
        self.assertEqual(self.store_launch(0), (3, ["Game.app", "game Game.app"]))
        self.assertEqual(self.store_launch(10, verb="run"), (3, ["game Game.app"]))

    def test_a_store_game_that_must_not_start_does_not(self):
        self.assertEqual(self.store_launch(12), (1, ["Game.app"]))

    def launch(self, **extra):
        self.make_runtime('#!/bin/sh\nprintf "%%s\\n" "$2" >> %s\n' % (self.tmp / "data-dirs"))
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        cloud = self.tmp / "cloud"
        cloud.write_text('#!/bin/sh\nif [ "$1" = account ]; then echo "${TEST_ID-76561198000000001}"; exit; fi\necho "$*" >> %s.log\n' % cloud)
        cloud.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compat"), SteamAppId="1091500",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD=str(cloud),
                   PATH=self.steam_helper(False), **extra)
        subprocess.run([str(launcher), "run", "/games/x.app"], env=env, check=True)
        return (self.tmp / "data-dirs").read_text().splitlines()[-1]

    def steam_helper(self, running):
        """A PATH whose pgrep answers whether the session's Steam helper runs, whatever runs on this host."""
        tools = self.tmp / "tools"
        tools.mkdir(exist_ok=True)
        (tools / "pgrep").write_text("#!/bin/sh\nexit %d\n" % (not running))
        (tools / "pgrep").chmod(0o755)
        return "%s%s%s" % (tools, os.pathsep, os.environ["PATH"])

    def test_each_steam_account_plays_in_a_folder_of_its_own(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        base = str(self.tmp / "compat" / "machlator")
        self.assertEqual(self.launch(), base + "-76561198000000001")
        self.assertEqual(self.launch(TEST_ID="76561198000000002"), base + "-76561198000000002")
        self.assertTrue(self.launch(TEST_ID="").startswith(base + "-offline-"))
        self.assertNotEqual(self.launch(TEST_ID="", SteamAppUser="one"), self.launch(TEST_ID="", SteamAppUser="two"))
        self.assertEqual(len((self.tmp / "cloud.log").read_text().splitlines()), 4)
        owner = Path(base) / "windows-cloud/account"
        owner.parent.mkdir(parents=True)
        owner.write_text("76561198000000001")
        self.assertEqual(self.launch(SteamAppUser="one"), base)
        self.assertEqual(self.launch(TEST_ID="", SteamAppUser="one"), base)
        self.assertTrue(self.launch(TEST_ID="", SteamAppUser="two").startswith(base + "-offline-"))

    def test_the_launcher_names_itself_while_the_game_runs_and_leaves_the_last_sync_to_the_steam_helper(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        data = self.tmp / "compat" / "machlator-76561198000000001"
        seen = self.tmp / "seen"
        self.make_runtime('#!/bin/sh\necho "$(cd %s/logs && echo windows-cloud.playing.*) $PPID" > %s\n' % (data, seen))
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        cloud = self.tmp / "cloud"
        cloud.write_text('#!/bin/sh\nif [ "$1" = account ]; then echo "${TEST_ID-76561198000000001}"; exit; fi\necho "$1 $2" >> %s.log\n' % cloud)
        cloud.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compat"), SteamAppId="1091500",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD=str(cloud))

        env["DD_LAUNCH_DIR"] = str(self.tmp)

        def play(helper_runs):
            subprocess.run([str(launcher), "run", "/games/x.app"], env=dict(env, PATH=self.steam_helper(helper_runs)),
                           check=True)
            name, parent = seen.read_text().split()
            self.assertEqual(name.split(".")[2], parent, "named after the launcher's pid")
            self.assertEqual(len(name.split(".")), 4, "and its start time")
            return (data / "logs" / name).exists(), len((self.tmp / "cloud.log").read_text().splitlines())

        # No Steam helper in this session: the launcher sends the saves itself and takes its file back.
        self.assertEqual(play(False), (False, 2))
        self.assertEqual((self.tmp / "cloud.log").read_text().splitlines(), ["sync --budget", "sync %s" % data])
        # The helper follows only folders whose account a sync wrote down: until then the launcher still syncs.
        self.assertEqual(play(True), (False, 4))
        (data / "windows-cloud").mkdir()
        (data / "windows-cloud" / "account").write_text("76561198000000001")
        self.assertEqual(play(True), (True, 5), "only the sync before the game; the file is the helper's to act on")
        self.assertEqual((self.tmp / "machlator-cloud-pending").read_text(), str(data))
        with self.subTest("the file cannot be made"):
            (self.tmp / "machlator-cloud-pending").unlink()
            text = launcher.read_text()
            self.assertIn('marker="$data/logs/', text)
            launcher.write_text(text.replace('marker="$data/logs/', 'marker="/nonexistent/'))
            self.make_runtime('#!/bin/sh\ntouch %s/played\n' % self.tmp)
            before = len((self.tmp / "cloud.log").read_text().splitlines())
            subprocess.run([str(launcher), "run", "/games/x.app"], env=dict(env, PATH=self.steam_helper(True)), check=True)
            self.assertTrue((self.tmp / "played").is_file())
            self.assertEqual(before + 2, len((self.tmp / "cloud.log").read_text().splitlines()))
            self.assertEqual(str(data), (self.tmp / "machlator-cloud-pending").read_text())
        with self.subTest("a stopped game whose files cannot be made"):
            text = launcher.read_text()
            for target in ('exec 8>> "$log"', 'exec 8>> "$last"'):
                self.assertEqual(1, text.count(target))
                text = text.replace(target, 'exec 8>> /nonexistent/log')
            launcher.write_text(text)
            self.make_runtime('#!/bin/sh\ntouch %s/played-again\nexec sleep 30\n' % self.tmp)
            before = len((self.tmp / "cloud.log").read_text().splitlines())
            run = subprocess.Popen([str(launcher), "run", "/games/x.app"], env=dict(env, PATH=self.steam_helper(True)))
            for _ in range(200):
                if (self.tmp / "played-again").exists():
                    break
                time.sleep(0.05)
            run.terminate()
            self.assertEqual(143, run.wait(timeout=30))
            self.assertEqual(before + 2, len((self.tmp / "cloud.log").read_text().splitlines()))

    def test_launcher_ends_with_the_games_exit_code(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        self.make_runtime("#!/bin/sh\nexit 3\n")
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compat"), SteamAppId="1562430",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD="/nonexistent")
        self.assertEqual(subprocess.run([str(launcher), "run", "/games/x.app"], env=env).returncode, 3)

    def test_a_stop_during_the_first_sync_ends_it_and_never_starts_the_game(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        ran = self.tmp / "ran"
        self.make_runtime("#!/bin/sh\ntouch %s\n" % ran)
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        helper_pid = self.tmp / "cloud.pid"
        cloud = self.tmp / "cloud"
        cloud.write_text("#!/bin/sh\nif [ \"$1\" = account ]; then echo 76561198000000001; exit; fi\necho $$ > %s.part\nmv %s.part %s\nexec sleep 30\n" % ((helper_pid,) * 3))
        cloud.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compat"), SteamAppId="1091500",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD=str(cloud))
        proc = subprocess.Popen([str(launcher), "run", "/games/x.app"], env=env)
        self.addCleanup(lambda: proc.poll() is not None or proc.kill())
        for _ in range(100):
            if helper_pid.exists():
                break
            time.sleep(0.05)
        pid = int(helper_pid.read_text())
        proc.terminate()
        self.assertEqual(proc.wait(timeout=10), 143)
        self.assertFalse(ran.exists())
        for _ in range(100):
            try:
                if Path("/proc/%d/stat" % pid).read_text().split(") ")[1][0] == "Z":
                    break
            except FileNotFoundError:
                break
            time.sleep(0.05)
        else:
            self.fail("the sync helper outlived the stopped launcher")

    def test_a_launch_waits_for_a_sync_steam_asked_for_and_tells_it_so(self):
        if shutil.which("bash") is None or shutil.which("flock") is None or os.name == "nt":
            self.skipTest("needs bash and flock")
        import fcntl
        ran = self.tmp / "ran"
        self.make_runtime("#!/bin/sh\ntouch %s\n" % ran)
        launcher = self.tmp / "machlator-tool"
        launcher.write_text(COMPAT["MAC_LAUNCHER_SH"].replace(COMPAT["MAC_RUNTIME"], str(self.runtime)))
        launcher.chmod(0o755)
        logs = self.tmp / "compat" / "machlator-76561198000000001" / "logs"
        logs.mkdir(parents=True)
        cloud = self.tmp / "cloud"
        cloud.write_text('#!/bin/sh\necho 76561198000000001\n')
        cloud.chmod(0o755)
        env = dict(os.environ, STEAM_COMPAT_DATA_PATH=str(self.tmp / "compat"), SteamAppId="1091500",
                   HOME=str(self.tmp), DD_MACHLATOR_APPS=str(self.tmp / "apps"), DD_MACHLATOR_CLOUD=str(cloud))
        with open(logs / "windows-cloud.lock", "a") as held:
            fcntl.flock(held, fcntl.LOCK_EX)
            proc = subprocess.Popen([str(launcher), "run", "/games/x.app"], env=env)
            self.addCleanup(lambda: proc.poll() is not None or proc.kill())
            waiting = logs / "windows-cloud.waiting"
            for _ in range(100):
                if waiting.exists() and waiting.read_text().strip():
                    break
                time.sleep(0.05)
            self.assertEqual(int(waiting.read_text()), proc.pid)
            time.sleep(0.3)
            self.assertFalse(ran.exists())
        self.assertEqual(proc.wait(timeout=10), 0)
        self.assertTrue(ran.exists())
        self.assertFalse(waiting.exists())

    def test_the_session_passes_touches_only_to_running_mac_games(self):
        if shutil.which("bash") is None or os.name == "nt":
            self.skipTest("needs bash")
        session = (BIN / "droiddeck-session").read_text().splitlines()
        start = next(i for i, line in enumerate(session) if line.strip() == "machlator_apps() {")
        end = next(i for i in range(start, len(session)) if session[i].strip() == "}")
        me = os.getpid()
        began = Path("/proc/%d/stat" % me).read_text().rsplit(") ", 1)[1].split()[19]
        listed = self.tmp / "machlator-apps"
        listed.write_text("1562430 %d %s\n"   # running
                          "620 999999999 1\n"  # gone
                          "730 %d %d\n"        # its pid now belongs to another process (another start time)
                          "840 %d\n" % (me, began, me, int(began) + 1, me))  # no start time
        shims = self.tmp / "shims"
        shims.mkdir()
        for tool in ("sed", "cut"):
            shim = shims / tool
            shim.write_text(f"#!/bin/sh\necho {tool}-forked >&2\nexit 99\n")
            shim.chmod(0o755)
        env = dict(os.environ, DD_MACHLATOR_APPS=str(listed), PATH=f"{shims}:/usr/bin:/bin")
        result = subprocess.run(["bash", "-c", "\n".join(session[start:end + 1]) + "\nmachlator_apps"],
                                env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stderr, "")
        self.assertEqual(result.stdout.split(), ["1562430"])

        # Fake /proc stat covering parenthesized/space/newline comm names without external forks
        fake_proc = self.tmp / "proc"
        (fake_proc / "4242").mkdir(parents=True)
        tail = " ".join(["S"] + ["0"] * 18 + ["777888", "999"])
        (fake_proc / "4242/stat").write_text(f"4242 (game (mac)\nname) {tail}\n")
        listed.write_text("1562430 4242 777888\n999 ../bad 777888\n")
        fn = "\n".join(session[start:end + 1]).replace("/proc/$pid/stat", f"{fake_proc}/$pid/stat")
        result2 = subprocess.run(["bash", "-c", fn + "\nmachlator_apps"],
                                 env=env, capture_output=True, text=True)
        self.assertEqual(result2.returncode, 0, result2.stderr)
        self.assertEqual(result2.stderr, "")
        self.assertEqual(result2.stdout.split(), ["1562430"])


if __name__ == "__main__":
    unittest.main()
