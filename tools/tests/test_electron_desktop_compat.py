import fcntl
import json
import os
from pathlib import Path
import runpy
import select
import shlex
import signal
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-electron-compat"
COMPAT = runpy.run_path(str(SCRIPT))
EXACT = "[17:17:FATAL:content/browser/zygote_host/zygote_host_impl_linux.cc:144] No usable sandbox!"


class ElectronCompatibility(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.sys = self.base/"share/applications"
        self.sys.mkdir(parents=True)
        self.user = self.base/"user/applications"
        self.app = self.base/"Bundle with spaces/main"
        self.app.parent.mkdir()
        self.app.write_text(
            "#!/usr/bin/env python3\nimport os,sys,json,time\n"
            "with open(os.environ['CAPTURE'], 'a') as f:\n"
            " print(json.dumps([sys.argv[1:],os.getenv('HOME'),os.getenv('CHANNEL')]), file=f)\n"
            "if '--no-sandbox' not in sys.argv:\n"
            " print(os.environ['DIAG'], file=sys.stderr, flush=True)\n"
            " time.sleep(float(os.getenv('TEST_EXIT_DELAY', '0')))\n"
            " sys.exit(int(os.getenv('STATUS','1')))\n"
        )
        self.app.chmod(0o755)
        (self.app.parent/"resources").mkdir()
        (self.app.parent/"resources/app.asar").touch()
        (self.app.parent/"icudtl.dat").touch()
        self.entry = '[Desktop Entry]\nType=Application\nName=A\nExec="' + str(self.app) + '" %U\n'
        self.log = self.base/"calls"
        self.cfg = self.base/"settings/droiddeck/electron-sandbox-compat"
        self.cfg.parent.mkdir(parents=True)
        self.cfg.write_text("auto\n")
        self.env = dict(os.environ, XDG_CONFIG_HOME=str(self.cfg.parents[1]), DDNATV_ROOT=str(self.base/"rootfs"),
                        CAPTURE=str(self.log), DIAG=EXACT, HOME="/root")
        (self.base/"rootfs/root").mkdir(parents=True)
        self.env.pop("ELECTRON_RUN_AS_NODE", None)

    def launches(self, argv=(), wrapper=(), **env):
        self.log.unlink(missing_ok=True)
        result = subprocess.run([sys.executable, str(getattr(self, "script", SCRIPT)), "run", *wrapper, str(self.app), *argv],
                                env={**self.env, **env}, capture_output=True, timeout=6)
        return result.returncode, [json.loads(s) for s in self.log.read_text().splitlines()]

    def test_specific_failure_retries_once_with_original_urls_and_native_home(self):
        url = "file:///tmp/a b?x=1"
        code, rows = self.launches([url], ["env", "CHANNEL=test"])
        self.assertEqual(code, 0)
        self.assertEqual(rows, [[[url], "/root", "test"], [["--no-sandbox", url], str(self.base/"rootfs/root"), "test"]])

    def prefer_prompt(self):
        self.cfg.write_text("ask\n")
        self.prompts = self.base / 'prompts'
        self.dialog = self.base / 'fixture-dialog'
        self.script = self.base / "fixture-compat"
        self.script.write_text(SCRIPT.read_text().replace(COMPAT['DIALOG'], str(self.dialog)))
        self.dialog.write_text(
            '#!/bin/sh\nprintf "%s\\n" "$@" >> "$PROMPTS"\n'
            'if [ -n "$DURING" ]; then printf "off\\n" > "$DURING"; fi\n'
            'if [ -n "$RESET" ]; then printf "ask\\n" > "$RESET.next"; mv "$RESET.next" "$RESET"; fi\n'
            'printf "%s\\n" "$CHOICE"\nexit "$ANSWER"\n'
        )
        self.dialog.chmod(0o755)
        self.env.update(PROMPTS=str(self.prompts), ANSWER="1", CHOICE="cancel")

    def test_prompt_mode_is_only_for_recognized_failed_starts(self):
        self.prefer_prompt()
        for kwargs in (dict(STATUS='0'), dict(DIAG='No usable sandbox'), dict(ELECTRON_RUN_AS_NODE='1')):
            self.assertEqual(len(self.launches(**kwargs)[1]), 1)
        for arg in ('--enable-sandbox', '--no-sandbox', '--type=renderer'):
            self.assertEqual(len(self.launches([arg])[1]), 1)
        self.assertFalse(self.prompts.exists())
        for answer in ('1', '2', '127'):
            code, rows = self.launches(ANSWER=answer, CHOICE="remember")
            self.assertEqual((code, len(rows)), (1, 1))
        for choice in ("cancel", "", "unknown"):
            self.assertEqual(len(self.launches(ANSWER="0", CHOICE=choice)[1]), 1)
        self.assertIn("--default\ncancel\n--menu", self.prompts.read_text())
        self.assertEqual(self.cfg.read_text(), 'ask\n')

    def test_clean_native_desktop_prepares_apps_without_configuration(self):
        desktop = SCRIPT.parents[5] / "linuxfs/desktop/droiddeck-desktop"
        text = desktop.read_text()
        block = text[text.index("skel_done="):].split("\nfi\n", 1)[0] + "\nfi\n"
        home = self.base / "home"
        skel = self.base / "skel"
        home.mkdir()
        skel.mkdir()
        helper = self.base / 'compat'
        helper.write_text('#!/bin/sh\nexec "$PY" "$HELPER" "$@"\n')
        helper.chmod(0o755)
        block = block.replace("/etc/skel", str(skel)).replace(COMPAT['HELPER'], str(helper))
        self.prefer_prompt()
        block = block.replace(COMPAT['DIALOG'], str(self.dialog))
        self.cfg.unlink()
        env = dict(self.env, HOME=str(home), PY=sys.executable, HELPER=str(SCRIPT),
                   XDG_DATA_HOME=str(self.user.parent), XDG_DATA_DIRS=str(self.sys.parent))
        (self.sys / "new.desktop").write_text(self.entry)
        def boot():
            subprocess.run(["bash", "-eu", "-c", block], env=env, check=True, capture_output=True)
        helper.write_text("#!/bin/sh\nexit 1\n")
        boot()
        self.assertFalse((home / ".local/share/droiddeck/skel-copied").exists())
        helper.write_text('#!/bin/sh\nexec "$PY" "$HELPER" "$@"\n')
        boot()
        self.assertEqual(self.cfg.read_text(), "ask\n")
        self.assertEqual((self.user / "new.desktop").read_text(), COMPAT["decorated"](self.entry, "copy"))
        self.assertFalse(self.prompts.exists())
        subprocess.run([sys.executable, str(SCRIPT), "disable"], check=True, env=env, capture_output=True)
        self.assertFalse((self.user / "new.desktop").exists())
        boot()
        self.assertEqual(self.cfg.read_text(), "off\n")
        self.cfg.unlink()
        boot()
        self.assertFalse(self.cfg.exists())

    def test_init_respects_existing_preferences_and_skips_non_native_sessions(self):
        env = dict(self.env, XDG_DATA_HOME=str(self.user.parent), XDG_DATA_DIRS=str(self.sys.parent))
        for mode in ("auto\n", "off\n", "ask\n" + "a" * 64 + "\n", "unknown\n"):
            self.cfg.write_text(mode)
            subprocess.run([sys.executable, str(SCRIPT), "init"], check=True, env=env, capture_output=True)
            self.assertEqual(self.cfg.read_text(), mode)
        self.cfg.unlink()
        result = subprocess.run([sys.executable, str(SCRIPT), "init"], env=dict(self.env, DDNATV_ROOT=""),
                                capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.cfg.exists())

    def test_init_resumes_interrupted_menu_setup_without_waiting_for_the_watcher(self):
        self.prefer_prompt()
        self.cfg.write_text("ask\n" + "a" * 64 + "\n")
        (self.sys / "new.desktop").write_text(self.entry)
        env = dict(self.env, XDG_DATA_HOME=str(self.user.parent), XDG_DATA_DIRS=str(self.sys.parent))
        subprocess.run([sys.executable, str(SCRIPT), "init"], check=True, env=env, capture_output=True)
        self.assertEqual((self.user / "new.desktop").read_text(), COMPAT["decorated"](self.entry, "copy"))
        self.assertEqual(self.cfg.read_text(), "ask\n" + "a" * 64 + "\n")

    def test_prompt_can_allow_once_without_saving_or_disclosing_arguments(self):
        self.prefer_prompt()
        self.assertEqual(len(self.launches(ANSWER="0", CHOICE="once", LANG="zh_CN.UTF-8")[1]), 2)
        self.assertIn("仅本次", self.prompts.read_text())
        self.assertEqual(len(self.launches()[1]), 1)
        self.assertEqual(len(self.launches(["/tmp/example"], ANSWER="0", CHOICE="remember")[1]), 1)
        self.assertEqual(self.cfg.read_text(), 'ask\n')

    def test_fresh_profiles_preserve_dbus_activation_and_only_wrap_the_exec_fallback(self):
        self.cfg.unlink()
        original = self.entry + 'DBusActivatable=true\n'
        source = self.sys / 'org.example.Editor.desktop'
        source.write_text(original)
        target = self.user / source.name
        with patch.dict(os.environ, self.env), patch.dict(COMPAT['sync'].__globals__,
                locations=lambda: (self.user, [self.sys]), packaged_entries=set):
            for action, activation in [('init', 'true'), ('enable', 'false'), ('ask', 'true')]:
                self.assertEqual(COMPAT['sync'](action), 1)
                content = target.read_text()
                self.assertIn('DBusActivatable=' + activation + '\n', content)
                self.assertIn("Exec=" + COMPAT['PREFIX'], content)
                self.assertEqual(COMPAT["plain"](content), original)
            self.assertEqual(COMPAT['sync']('disable'), 1)
        self.assertFalse(target.exists())
        self.assertEqual(source.read_text(), original)

    def test_first_setup_reports_a_failed_entry_and_retries_only_missing_work(self):
        self.cfg.unlink()
        for app in ("a.desktop", "b.desktop"):
            (self.sys / app).write_text(self.entry)
        def full(path, text):
            if path.name == "a.desktop":
                raise OSError("disk full")
            COMPAT["atomic"](path, text)
        ns = COMPAT["sync"].__globals__
        with patch.dict(os.environ, self.env), patch.dict(ns, locations=lambda: (self.user, [self.sys]),
                                                        packaged_entries=set):
            with patch.dict(ns, atomic=full), self.assertRaises(SystemExit):
                COMPAT["main"](["init"])
            self.assertFalse((self.user / "a.desktop").exists())
            self.assertTrue((self.user / "b.desktop").is_file())
            self.assertEqual(COMPAT["sync"]("init"), 1)
            self.assertTrue((self.user / "a.desktop").is_file())
            self.assertEqual(COMPAT["sync"]("init"), 0)

    def test_prompt_grant_applies_to_one_unchanged_launcher_only(self):
        self.prefer_prompt()
        self.assertEqual(len(self.launches(ANSWER="0", CHOICE="remember")[1]), 2)
        self.assertEqual(len(self.launches()[1]), 2)
        self.assertEqual(self.prompts.read_text().count('--menu'), 1)
        original = self.app
        self.app = self.app.with_name('other')
        self.app.write_bytes(original.read_bytes())
        self.app.chmod(0o755)
        self.assertEqual(len(self.launches()[1]), 1)
        self.app = original
        self.app.write_bytes(self.app.read_bytes() + b'\n')
        self.assertEqual(len(self.launches()[1]), 1)
        self.assertNotIn(str(self.app), self.cfg.read_text())

    def test_link_launch_never_reuses_or_saves_a_grant(self):
        self.prefer_prompt()
        private = 'https://example.invalid/?value=private'
        code, rows = self.launches([private], ANSWER="0", CHOICE="once")
        self.assertEqual((code, len(rows)), (0, 2))
        self.assertEqual(rows[-1][0], ['--no-sandbox', private])
        self.assertNotIn(private, self.prompts.read_text())
        self.assertNotIn("remember", self.prompts.read_text())
        self.assertEqual(self.cfg.read_text(), 'ask\n')
        self.assertEqual(len(self.launches(ANSWER="0", CHOICE="remember")[1]), 2)
        self.assertEqual(len(self.launches([private])[1]), 1)

    def test_disabled_during_prompt_does_not_retry(self):
        self.prefer_prompt()
        self.assertEqual(len(self.launches(ANSWER="0", CHOICE="remember", DURING=str(self.cfg))[1]), 1)
        self.assertEqual(self.cfg.read_text(), 'off\n')

    def test_reset_rejects_outstanding_decisions_even_if_mode_remains_ask(self):
        self.prefer_prompt()
        for choice in ("once", "remember"):
            self.assertEqual(len(self.launches(ANSWER="0", CHOICE=choice, RESET=str(self.cfg))[1]), 1)
            self.assertEqual(self.cfg.read_text(), 'ask\n')

    def test_forgetting_a_saved_choice_during_handoff_stops_the_inflight_retry(self):
        self.prefer_prompt()
        argv = [str(self.app)]
        self.cfg.write_text("ask\n" + COMPAT["identity"](argv) + "\n")
        def forget(_):
            COMPAT["atomic"](self.cfg, "ask\n")
        with patch.dict(os.environ, self.env), patch.object(os, 'geteuid', return_value=1000), \
                patch.object(os, 'execve') as execute, \
                patch.dict(COMPAT["start"].__globals__, first_attempt=lambda _: (1, True), write_stderr=forget):
            self.assertEqual(COMPAT["start"](argv), 1)
            self.assertEqual(self.cfg.read_text(), "ask\n")
            execute.assert_not_called()

    def test_confirmation_uses_the_desktop_provider(self):
        self.prefer_prompt()
        with patch.dict(os.environ, self.env), patch.object(subprocess, "run") as run:
            run.return_value = subprocess.CompletedProcess([], 1, stdout=b"")
            argv = [str(self.app)]
            self.assertFalse(COMPAT["confirm_retry"](argv, COMPAT["identity"](argv)))
            self.assertEqual("/usr/bin/kdialog", run.call_args.args[0][0])
            self.assertEqual("/usr/bin:/bin", run.call_args.kwargs["env"]["PATH"])

    def test_packaged_script_can_find_its_sibling_on_retry(self):
        self.prefer_prompt()
        backend = self.app.with_name("backend")
        self.app.rename(backend)
        self.app.write_text('#!/bin/sh\nexec "$(dirname "$0")/backend" "$@"\n')
        self.app.chmod(0o755)
        code, rows = self.launches(["file:///a b"], ANSWER="0", CHOICE="once")
        self.assertEqual(code, 0)
        self.assertEqual([r[0] for r in rows], [["file:///a b"], ["--no-sandbox", "file:///a b"]])

    def test_approved_program_uses_guest_path_and_regular_user_when_requested(self):
        self.prefer_prompt()
        argv = ["true"]
        with patch.dict(os.environ, self.env), patch.object(os, "execve") as execute:
            os.environ["PATH"] = "/usr/bin:/bin"
            for prefix in ([], ["/usr/local/bin/droiddeck-user"]):
                COMPAT["approved_exec"](argv, COMPAT["identity"](argv), prefix, COMPAT["revision"]())
                target, args, env = execute.call_args.args
                self.assertEqual(target, prefix[0] if prefix else "/usr/bin/true")
                self.assertEqual(args, [*prefix, "/usr/bin/true", "--no-sandbox"])
                self.assertEqual(env["DDNATV_ROOT"], self.env["DDNATV_ROOT"])

    def test_update_during_retry_preparation_aborts_before_guest_exec(self):
        argv = [str(self.app)]
        stamp = COMPAT["identity"](argv)
        def replace_before_exec():
            self.app.rename(self.app.with_name("previous"))
            self.app.write_text("replacement")
            self.app.chmod(0o755)
            return os.environ.copy()
        self.prefer_prompt()
        with patch.dict(os.environ, self.env), patch.object(os, "execve") as start, \
                patch.dict(COMPAT["approved_exec"].__globals__, retry_env=replace_before_exec):
            COMPAT["approved_exec"](argv, stamp, ["/usr/local/bin/droiddeck-user"], COMPAT["revision"]())
            start.assert_not_called()

    def test_interrupted_first_setup_does_not_leave_an_empty_preference(self):
        self.cfg.unlink()
        with patch.dict(os.environ, self.env), patch.object(os, "replace", side_effect=OSError("full")):
            with self.assertRaises(OSError):
                COMPAT['sync']("init")
        self.assertFalse(self.cfg.exists())

    def test_retry_is_bound_to_the_invoked_path_and_executable(self):
        self.prefer_prompt()
        self.assertEqual(len(self.launches(ANSWER="0", CHOICE="remember")[1]), 2)
        alias = self.app.with_name('different-launcher')
        alias.symlink_to(self.app)
        self.app = alias
        self.assertEqual(len(self.launches()[1]), 1)

    def test_non_root_path_can_succeed_without_relaxing_the_sandbox(self):
        self.prefer_prompt()
        with patch.dict(os.environ, self.env), patch.object(os, 'geteuid', return_value=0), \
                patch.object(os, 'access', return_value=True), \
                patch.dict(COMPAT['start'].__globals__, first_attempt=lambda command:
                           (0, False) if command[0].endswith('/droiddeck-user') else (1, True)):
            self.assertEqual(0, COMPAT['start']([str(self.app)]))
        self.assertFalse(self.prompts.exists())

    def test_gpu_game_keeps_one_gamescope_session_for_both_launches(self):
        tools = SCRIPT.parents[5]
        commands = self.base / "bin"
        commands.mkdir()
        gpu = commands / "droiddeck-gpu"
        gpu.write_text('#!/bin/sh\nexec bash "$TEST_GPU_SCRIPT" "$@"\n')
        gpu.chmod(0o755)
        gamescope = commands / "gamescope"
        gamescope.write_text(
            "#!/usr/bin/env python3\nimport json, os, sys\n"
            "args = sys.argv[sys.argv.index('--') + 1:]\n"
            "with open(os.environ['GAMESCOPE_CALLS'], 'a') as f:\n"
            "    print(json.dumps(args), file=f)\n"
            "window = args.index('/usr/local/bin/droiddeck-gpu-window')\n"
            "args[window:window + 1] = [sys.executable, os.environ['TEST_GPU_WINDOW']]\n"
            "os.execvp(args[0], args)\n"
        )
        gamescope.chmod(0o755)
        command = 'env CHANNEL=outer droiddeck-gpu env CHANNEL=game "' + str(self.app) + '" %U'
        entry = self.entry.replace('"' + str(self.app) + '" %U', command)
        (self.sys / "game.desktop").write_text(entry)
        reconcile = COMPAT["reconcile"]
        self.assertEqual(reconcile(self.user, [self.sys], set(), True), 1)
        launcher = (self.user / "game.desktop").read_text()
        exec_line = next(line[5:] for line in launcher.splitlines() if line.startswith("Exec="))
        argv = shlex.split(exec_line)
        self.assertEqual(argv[0], COMPAT["HELPER"])
        self.assertEqual(argv[-1], "%U")
        url = "file:///tmp/game save?slot=2"
        scope_log = self.base / "gamescope-calls"
        env = dict(self.env, PATH=os.pathsep.join([str(commands), self.env["PATH"]]),
                   TEST_GPU_SCRIPT=str(tools / "linuxfs/desktop/droiddeck-gpu"),
                   TEST_GPU_WINDOW=str(tools / "linuxfs/overlay/usr/local/bin/droiddeck-gpu-window"),
                   GAMESCOPE_CALLS=str(scope_log), DD_DEBUG_DIR=str(self.base),
                   DD_GAMESCOPE_BACKEND="wayland", WAYLAND_DISPLAY="wayland-0", DISPLAY="")
        result = subprocess.run([sys.executable, str(SCRIPT), *argv[1:-1], url],
                                env=env, capture_output=True, timeout=10)
        log = (self.base / "desktop.log").read_text()
        self.assertEqual(result.returncode, 0, log)
        self.assertEqual(len(scope_log.read_text().splitlines()), 1)
        self.assertEqual([json.loads(line) for line in self.log.read_text().splitlines()],
                         [[[url], "/root", "game"], [["--no-sandbox", url], str(self.base/"rootfs/root"), "game"]])
        self.assertEqual(log.count("retrying"), 1)
        self.assertNotIn(b"retrying", result.stderr)
        self.assertEqual(reconcile(self.user, [self.sys], set(), False), 1)
        self.assertFalse((self.user / "game.desktop").exists())

    def test_env_wrapper_can_select_node_mode(self):
        code, rows = self.launches(wrapper=["env", "ELECTRON_RUN_AS_NODE=1"])
        self.assertEqual((code, len(rows)), (1, 1))

    def test_env_wrapper_can_clear_inherited_node_mode(self):
        code, rows = self.launches(wrapper=["env", "-u", "ELECTRON_RUN_AS_NODE"],
                                   ELECTRON_RUN_AS_NODE="1")
        self.assertEqual(code, 0)
        self.assertEqual([row[0] for row in rows], [[], ["--no-sandbox"]])

    def test_failed_launcher_retries_while_a_reporter_still_holds_stderr(self):
        gate = self.base / "release-reporter"
        self.app.write_text(
            "#!/usr/bin/env python3\nimport os, subprocess, sys\n"
            "if '--no-sandbox' in sys.argv:\n"
            "    open(os.environ['CAPTURE'], 'a').write('retried\\n')\n"
            "    sys.exit(0)\n"
            "subprocess.Popen([sys.executable, '-c', "
            "\"import fcntl, os; fcntl.flock(open(os.environ['GATE']), fcntl.LOCK_SH)\"], "
            "stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)\n"
            "print(os.environ['DIAG'], file=sys.stderr, flush=True)\n"
            "sys.exit(23)\n"
        )
        with gate.open("w") as release, tempfile.TemporaryFile() as output:
            fcntl.flock(release, fcntl.LOCK_EX)
            with subprocess.Popen([sys.executable, str(SCRIPT), "run", str(self.app)],
                                  env=dict(self.env, GATE=str(gate)), stderr=output) as launcher:
                try:
                    self.assertEqual(launcher.wait(timeout=4), 0)
                    self.assertEqual(self.log.read_text(), "retried\n")
                    output.seek(0)
                    self.assertIn(EXACT.encode(), output.read())
                finally:
                    fcntl.flock(release, fcntl.LOCK_UN)

    def test_closed_stderr_sink_does_not_prevent_retry(self):
        reader, writer = os.pipe()
        os.close(reader)
        with os.fdopen(writer, "wb") as closed_sink:
            result = subprocess.run([sys.executable, str(SCRIPT), "run", str(self.app)],
                                    env=self.env, stderr=closed_sink, timeout=4)
        self.assertEqual(result.returncode, 0)
        calls = [json.loads(line)[0] for line in self.log.read_text().splitlines()]
        self.assertEqual(calls, [[], ["--no-sandbox"]])

    def test_late_application_exit_does_not_retry_an_early_diagnostic(self):
        run = ("import runpy, sys\n"
               "start = runpy.run_path(sys.argv[1])['start']\n"
               "start.__globals__['STARTUP_WINDOW'] = 0.15\n"
               "sys.exit(start(sys.argv[2:]))\n")
        result = subprocess.run([sys.executable, "-c", run, str(SCRIPT), str(self.app)],
                                env=dict(self.env, TEST_EXIT_DELAY="0.4"), capture_output=True, timeout=4)
        self.assertEqual(result.returncode, 1)
        self.assertIn(EXACT.encode(), result.stderr)
        self.assertEqual(len(self.log.read_text().splitlines()), 1)

    def test_successful_launcher_can_pass_stderr_to_its_background_app(self):
        self.app.write_text(
            "#!/usr/bin/env python3\nimport os\n"
            "read_end, write_end = os.pipe()\n"
            "if os.fork():\n    os._exit(0)\n"
            "os.close(write_end)\nos.read(read_end, 1)\n"
            "os.write(2, b'background application started\\n')\n"
        )
        result = subprocess.run([sys.executable, str(SCRIPT), "run", str(self.app)],
                                env=self.env, capture_output=True, timeout=4)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, b"background application started\n")

    def test_cancellation_ends_forwarding_when_a_background_app_retains_stderr(self):
        gate = self.base / "background.lock"
        self.app.write_text(
            "#!/usr/bin/env python3\nimport fcntl, os, signal, sys, time\n"
            "leader = os.getpid()\n"
            "if os.fork() == 0:\n"
            "    if os.environ['PHASE'] == 'detached':\n"
            "        while os.getppid() == leader:\n            time.sleep(0.01)\n"
            "        print('ready', flush=True)\n"
            "    with open(os.environ['GATE']) as gate:\n        fcntl.flock(gate, fcntl.LOCK_SH)\n"
            "    os._exit(0)\n"
            "if os.environ['PHASE'] == 'live':\n"
            "    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))\n"
            "    print('ready', flush=True)\n"
            "    while True:\n        signal.pause()\n"
        )
        cases = [("detached", sig) for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP)]
        cases.append(("live", signal.SIGTERM))
        for phase, sig in cases:
            with self.subTest(phase=phase, signal=sig), gate.open("w") as release:
                fcntl.flock(release, fcntl.LOCK_EX)
                with subprocess.Popen([sys.executable, str(SCRIPT), "run", str(self.app)],
                                      env=dict(self.env, GATE=str(gate), PHASE=phase),
                                      stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as launcher:
                    try:
                        self.assertTrue(select.select([launcher.stdout], [], [], 4)[0])
                        self.assertEqual(launcher.stdout.readline(), b"ready\n")
                        launcher.send_signal(sig)
                        self.assertEqual(launcher.wait(timeout=3), 0)
                    finally:
                        fcntl.flock(release, fcntl.LOCK_UN)
                        if launcher.poll() is None:
                            launcher.terminate()

    def test_cancellation_interrupts_a_full_log_pipe_with_its_reader_still_open(self):
        self.app.write_text(
            "#!/usr/bin/env python3\nimport os, signal, sys, time\n"
            "if os.environ['PHASE'] == 'detached':\n"
            "    leader = os.getpid()\n    if os.fork():\n        os._exit(0)\n"
            "    while os.getppid() == leader:\n        time.sleep(0.01)\n"
            "def finish(*unused):\n"
            "    for _ in range(16):\n        os.write(2, b'!' * 32768)\n"
            "    sys.exit(0)\n"
            "signal.signal(signal.SIGTERM, finish)\n"
            "print('ready', flush=True)\n"
            "try:\n"
            "    for _ in range(int(os.environ['CHUNKS'])):\n        os.write(2, b'x' * 32768)\n"
            "except BrokenPipeError:\n    pass\n"
            "if os.environ['PHASE'] == 'live':\n"
            "    while True:\n        signal.pause()\n"
        )
        for phase in ("live", "detached"):
            with self.subTest(phase=phase):
                reader, writer = os.pipe()
                with os.fdopen(reader, "rb", buffering=0) as sink, os.fdopen(writer, "wb", buffering=0) as log:
                    capacity = fcntl.fcntl(writer, fcntl.F_GETPIPE_SZ)
                    env = dict(self.env, PHASE=phase, CHUNKS=str(capacity // 32768 + 3))
                    with subprocess.Popen([sys.executable, str(SCRIPT), "run", str(self.app)],
                                          env=env, stdout=subprocess.PIPE, stderr=log) as launcher:
                        try:
                            self.assertTrue(select.select([launcher.stdout], [], [], 4)[0])
                            self.assertEqual(launcher.stdout.readline(), b"ready\n")
                            deadline = time.monotonic() + 4
                            while select.select([], [log], [], 0)[1] and time.monotonic() < deadline:
                                time.sleep(0.01)
                            self.assertFalse(select.select([], [log], [], 0)[1])
                            launcher.terminate()
                            self.assertEqual(launcher.wait(timeout=3), 0)
                        finally:
                            sink.close()
                            if launcher.poll() is None:
                                launcher.terminate()

    def test_draining_log_reader_receives_all_output(self):
        self.app.write_text(
            "#!/usr/bin/env python3\nimport sys\n"
            "for _ in range(64):\n    sys.stderr.buffer.write(b'01234567' * 2048)\n"
        )
        result = subprocess.run([sys.executable, str(SCRIPT), "run", str(self.app)],
                                env=self.env, capture_output=True, timeout=6)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, b"01234567" * (2048 * 64))

    def test_signal_immediately_after_a_log_write_preserves_child_status(self):
        self.app.write_text(
            "#!/usr/bin/env python3\nimport signal, sys\n"
            "signal.signal(signal.SIGTERM, lambda *_: sys.exit(42))\n"
            "print('ready', file=sys.stderr, flush=True)\n"
            "while True:\n    signal.pause()\n"
        )
        probe = textwrap.dedent("""\
            import runpy, signal, sys
            start = runpy.run_path(sys.argv[1])["start"]
            scope = start.__globals__
            attempt = scope["first_attempt"].__code__
            write = scope["write_stderr"]
            armed = False

            def arm_after_write(chunk):
                global armed
                write(chunk)
                armed = True

            def inject_at_boundary(frame, event, arg):
                global armed
                if armed and event == "line" and frame.f_code is attempt:
                    armed = False
                    signal.raise_signal(signal.SIGTERM)
                return inject_at_boundary

            scope["write_stderr"] = arm_after_write
            sys.settrace(inject_at_boundary)
            sys.exit(start(sys.argv[2:]))
        """)
        result = subprocess.run([sys.executable, "-c", probe, str(SCRIPT), str(self.app)],
                                env=self.env, capture_output=True, timeout=4)
        self.assertEqual(result.returncode, 42, result.stderr)
        self.assertEqual(result.stderr, b"ready\n")

    def test_closing_the_launcher_forwards_the_signal_and_suppresses_a_retry(self):
        self.app.write_text(
            "#!/usr/bin/env python3\nimport os, signal, sys, time\n"
            "signal.signal(signal.SIGTERM, lambda *_: sys.exit(42))\n"
            "print(os.environ['DIAG'], file=sys.stderr, flush=True)\n"
            "time.sleep(5)\n"
        )
        with subprocess.Popen([sys.executable, str(SCRIPT), "run", str(self.app)],
                              env=self.env, stderr=subprocess.PIPE) as launcher:
            try:
                self.assertTrue(select.select([launcher.stderr], [], [], 4)[0])
                self.assertEqual(launcher.stderr.readline().decode().strip(), EXACT)
                launcher.terminate()
                _, rest = launcher.communicate(timeout=3)
                self.assertEqual(launcher.returncode, 42)
                self.assertNotIn(b"retrying", rest)
            finally:
                if launcher.poll() is None:
                    launcher.kill()

    def test_ordinary_exit_unrelated_failure_and_copied_error_message_do_not_retry(self):
        for text, status in [(EXACT, "0"), ("bad profile", "1"), ("No usable sandbox!", "1")]:
            with self.subTest(text=text):
                code, rows = self.launches(DIAG=text, STATUS=status)
                self.assertEqual((code, len(rows)), (int(status), 1))

    def test_both_native_sandbox_diagnostics(self):
        for error in ("[18:ERROR:content/browser/zygote_host/zygote_host_impl_linux.cc:117] Running as root without --no-sandbox is not supported",
                      "[18:FATAL:setuid_sandbox_host.cc(169)] The SUID sandbox helper binary was found, but is not configured correctly."):
            self.assertEqual(len(self.launches(DIAG=error)[1]), 2)

    def test_explicit_sandbox_choice_children_node_and_disabled_installation(self):
        for args in (["--enable-sandbox"], ["--type=renderer"], ["--no-sandbox"]):
            self.assertEqual(len(self.launches(args)[1]), 1)
        self.assertEqual(len(self.launches(ELECTRON_RUN_AS_NODE="1")[1]), 1)
        self.cfg.unlink()
        self.assertEqual(len(self.launches()[1]), 1)

    def test_preserves_actions_quotes_translations_and_updates_removals(self):
        native = self.sys/"vendor.desktop"
        text = self.entry + 'Name[zh]=编辑器\nDBusActivatable=true\nActions=new;\n[Desktop Action new]\nExec="' + str(self.app)+'" --new %F\n'
        native.write_text(text)
        (self.sys/"calc.desktop").write_text("[Desktop Entry]\nType=Application\nExec=/bin/true\n")
        reconcile = COMPAT["reconcile"]
        self.assertEqual(reconcile(self.user, [self.sys], set(), True), 1)
        userfile = self.user/native.name
        wrapped = userfile.read_text()
        self.assertEqual(wrapped.count(COMPAT["PREFIX"]), 2)
        self.assertIn("DBusActivatable=false", wrapped)
        self.assertEqual(COMPAT["plain"](wrapped), text)
        self.assertFalse((self.user/"calc.desktop").exists())
        self.assertEqual(reconcile(self.user, [self.sys], set(), True), 0)
        native.write_text(text.replace("Name=A","Name=B"))
        self.assertEqual(reconcile(self.user, [self.sys], set(), True), 1)
        self.assertIn("Name=B", userfile.read_text())
        native.unlink()
        self.assertEqual(reconcile(self.user, [self.sys], set(), True), 1)
        self.assertFalse(userfile.exists())

    def test_user_entries_and_customized_generated_entries_round_trip(self):
        self.user.mkdir(parents=True)
        own = self.user/"mine.desktop"
        own.write_text(self.entry)
        own.chmod(0o750)
        reconcile = COMPAT["reconcile"]
        reconcile(self.user, [], set(), True)
        self.assertIn(COMPAT["MARK"]+"user", own.read_text())
        reconcile(self.user, [], set(), False)
        self.assertEqual((own.read_text(),own.stat().st_mode & 0o777), (self.entry,0o750))
        (self.sys/"new.desktop").write_text(self.entry)
        reconcile(self.user, [self.sys], set(), True)
        generated = self.user/"new.desktop"
        generated.write_text(generated.read_text().replace("Name=A","Name=My editor"))
        reconcile(self.user, [self.sys], set(), False)
        self.assertEqual(generated.read_text(), self.entry.replace("Name=A","Name=My editor"))

    def test_padded_desktop_headers_preserve_ownership_through_updates_and_disable(self):
        self.user.mkdir(parents=True)
        vendor = self.sys / "vendor.desktop"
        generated = self.user / vendor.name
        custom = self.user / "custom.desktop"
        reconcile = COMPAT["reconcile"]
        for padding in (" ", "\t", " \t "):
            with self.subTest(padding=padding):
                header = "[Desktop Entry]" + padding + "\n"
                original = "# Example: [Desktop Entry]\n" + self.entry.replace("[Desktop Entry]\n", header)
                vendor.write_text(original)
                custom.write_text(original)
                self.assertEqual(reconcile(self.user, [self.sys], set(), True), 2)
                self.assertIn(header + COMPAT["MARK"], generated.read_text())
                self.assertIn(header + COMPAT["MARK"] + "user\n", custom.read_text())
                self.assertEqual(reconcile(self.user, [self.sys], set(), True), 0)
                vendor.write_text(original.replace("Name=A", "Name=Updated"))
                self.assertEqual(reconcile(self.user, [self.sys], set(), True), 1)
                self.assertIn("Name=Updated", generated.read_text())
                self.assertEqual(reconcile(self.user, [self.sys], set(), False), 2)
                self.assertFalse(generated.exists())
                self.assertEqual(custom.read_text(), original)

    def test_disabling_recovers_an_unmarked_vendor_copy_from_the_old_helper(self):
        original = self.entry.replace("[Desktop Entry]\n", "[Desktop Entry] \t\n")
        original += '\n[Desktop Action new]\nExec="' + str(self.app) + '" --new\n'
        (self.sys / "legacy.desktop").write_text(original)
        (self.sys / "custom.desktop").write_text(original)
        self.user.mkdir(parents=True)
        legacy = self.user / "legacy.desktop"
        legacy.write_text(original.replace("\nExec=", "\nExec=" + COMPAT["PREFIX"]))
        custom = self.user / "custom.desktop"
        own = original.replace("\nExec=", "\nExec=" + COMPAT["PREFIX"], 1)
        custom.write_text(own)
        self.assertEqual(COMPAT["reconcile"](self.user, [self.sys], set(), False), 1)
        self.assertFalse(legacy.exists())
        self.assertEqual(custom.read_text(), own)

    def test_distro_wrapper_and_user_sandboxed_launcher(self):
        p = self.sys/"vendor.desktop"
        plain = "[Desktop Entry]\nType=Application\nExec=/usr/bin/vendor-wrapper %F\n"
        p.write_text(plain)
        self.assertTrue(COMPAT["eligible"](plain,p,{str(p)}))
        for command in ("flatpak run org.example.Foo", "sh -c 'echo test'", "pkexec editor",
                        "droiddeck-gpu env CHANNEL=game /usr/local/bin/droiddeck-flatpak-run org.example.Foo",
                        "droiddeck-gpu env --", "/usr/bin/true"):
            self.assertFalse(COMPAT["eligible"](plain.replace("/usr/bin/vendor-wrapper",command),p,{str(p)}))

    def test_unrelated_desktop_action_keeps_its_original_command(self):
        entry = self.entry + "\n[Desktop Action help]\nName=Help\nExec=/usr/bin/xdg-open %U\n"
        (self.sys / "editor.desktop").write_text(entry)
        self.assertEqual(COMPAT["reconcile"](self.user, [self.sys], set(), True), 1)
        wrapped = (self.user / "editor.desktop").read_text()
        self.assertIn("Exec=/usr/bin/xdg-open %U\n", wrapped)
        self.assertEqual(COMPAT["plain"](wrapped), entry)


if __name__ == "__main__":
    unittest.main()
