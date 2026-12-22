import gzip
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from tools import session_efficiency as meter


def sample():
    logs = ["P 57 activeModeId=1", "Thermal Status: 0"] * 2
    for m in (0, 1):
        for uid, pid, tid, name, cpu, runs in (
            (10001, 1, 1, meter.HOST, 100, 15), (10001, 2, 2, "game", 200, 10),
            (10001, 3, 3, "linker64", 30, 4), (10001, 3, 4, "Xwayland:0", 10, 2),
            (10001, 5, 5, "steam", 20, 5), (10001, 6, 6, "libdirectaudior", 40, 6),
            (1000, 7, 7, "system_server", 70, 42),
        ):
            logs.append(f"T {m} {uid} {pid} {tid} 12 {m*10**9} {m*cpu*10**6} {runs*m} {name}")
    for i in range(17):
        logs.append(f"W {1000000000 + i*62500000} 5000000 1000000 0")
    for start in (8, 12, 16):
        logs.append("L 0")
        logs.extend(f"1 {t*100000000} 3" for t in range(start, start+7))
        logs.extend(("1 9223372036854775807 3", "L 1", "1 300000000 3"))
    return dict(build="abc", scene="title", hud="off", appid=42, uid=10001,
                layers=["live", "old"], game="game", seconds=1, trace="\n".join(logs))


class SessionEfficiencyTest(unittest.TestCase):
    def test_aligned_window(self):
        result = meter.analyze(sample())
        self.assertEqual(result["flags"], [])
        self.assertEqual(result["frames"], 10)
        self.assertEqual(result["p99_ms"], 100)
        self.assertAlmostEqual(result["usb_j"], 5)
        self.assertAlmostEqual(result["frames_per_usb_j"], 2)
        self.assertAlmostEqual(result["outside_core_pct"], 20)
        self.assertEqual(result["outside_dispatch_s"], 32)
        self.assertEqual(result["groups"]["display"]["core_pct"], 4)
        self.assertEqual(result["services"]["system_server"]["core_pct"], 7)

    def test_integrates_samples_not_mean_voltage_times_mean_current(self):
        record = sample()
        record["trace"] = record["trace"].replace("1000000000 5000000 1000000", "1000000000 4000000 2000000")
        self.assertAlmostEqual(meter.analyze(record)["usb_j"], 5 + 3 / 32)

    def test_phase_sensitivity_preserves_full_rate_result(self):
        record = sample()
        for i in range(0, 17, 4):
            stamp = 1000000000 + i * 62500000
            record["trace"] = record["trace"].replace(f"W {stamp} 5000000", f"W {stamp} 9000000")
        result = meter.analyze(record)
        self.assertAlmostEqual(result["usb_w"], 6)
        for actual, expected in zip(result["usb_w_4hz_by_phase"], [9, 5, 5, 5], strict=True):
            self.assertAlmostEqual(actual, expected)

    def test_rejects_unstable_counter_identities(self):
        for old, new in (("2 2 12", "2 2 99"), ("200000000 10 game", "-1 10 game")):
            record = sample()
            record["trace"] = record["trace"].replace(old, new, 1)
            with self.assertRaises(ValueError):
                meter.analyze(record)
        record = sample()
        record["trace"] += "\nT 0 10001 2 2 12 0 0 0 game"
        with self.assertRaises(ValueError):
            meter.analyze(record)

    def test_flags_conditions_and_preserves_cpu(self):
        for old, new in (("5000000 1000000 0", "5000000 1000000 1"),
                         ("5000000 1000000 0", "-1 1000000 0"),
                         ("P 57", "P 58"), ("Status: 0", "Status: 1"),
                         ("steam", "page-cache-list"), ("system_server", "rs.media.module")):
            record = sample()
            record["trace"] = record["trace"].replace(old, new, 1 if old.startswith("P") else -1)
            result = meter.analyze(record)
            self.assertTrue(result["flags"], old)
            self.assertIsNone(result["usb_w_4hz_by_phase"])
            self.assertIsNone(result["frames_per_usb_j"])
            self.assertEqual(result["frames"], 10)
            self.assertAlmostEqual(result["outside_core_pct"], 20)

    def test_no_frame_count_for_mixed_or_stale_layers(self):
        for old, new in (("1 300000000 3", "1 1200000000 3"),
                         ("L 0", "L 1"), ("L 1", "L 0"), ("L 0\n", "L 0\nL 0\n")):
            record = sample()
            record["trace"] = record["trace"].replace(old, new)
            result = meter.analyze(record)
            self.assertIsNone(result["frames"])
            self.assertIsNone(result["frames_per_usb_j"])
            self.assertTrue(result["flags"])

    def test_power_sample_loss(self):
        record = sample()
        record["trace"] = record["trace"].replace("W 1000000000", "missing")
        with self.assertRaises(ValueError):
            meter.analyze(record)

    def test_replay_without_device(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "trial.gz"
            for record in (sample(), dict(sample(), lab="experiment")):
                path.write_bytes(gzip.compress(json.dumps(record).encode()))
                out = subprocess.check_output([sys.executable, meter.__file__, "replay", path])
                self.assertEqual(json.loads(out)["frames"], 10)
                self.assertEqual(json.loads(out)["lab"], record.get("lab"))

    def test_capture_requires_lease(self):
        with patch.dict("os.environ", {}, clear=True), patch.object(meter, "ctl") as ctl:
            with self.assertRaises(ValueError):
                meter.capture(None)
            ctl.assert_not_called()

    def test_handoff_or_missing_focus_rejected(self):
        with patch.object(meter, "ctl") as ctl:
            for key in ("waiting", "handoffRequested"):
                ctl.return_value = json.dumps({"reservation": {key: True}})
                with self.assertRaisesRegex(ValueError, "handoff"):
                    meter.check_session(42)
            ctl.side_effect = [json.dumps({"reservation": {}}),
                               json.dumps({"session": {"phase": "READY", "focus": None}})]
            with self.assertRaisesRegex(ValueError, "in focus"):
                meter.check_session(42)

    def test_changed_session_or_layers_rejected(self):
        args = SimpleNamespace(appid=42, meter=Path(__file__), seconds=8, game="game", scene="title", hud="off")
        initial = ("abc", "alpha", "old")
        for last, layers in ((("abc", "alpha", "new"), ["live"]), (initial, ["replacement"]),
                             (("abc", "beta", "old"), ["live"])):
            with patch.dict("os.environ", ADB_SERIAL="device", DD_LEASE="lease"), \
                    patch.object(meter, "check_session", side_effect=[initial, last]), \
                    patch.object(meter, "game_layers", side_effect=[["live"], layers]), \
                    patch.object(meter, "shell") as shell:
                shell.side_effect = [f"package:{meter.PACKAGE} uid:10001", "trace\nDONE"]
                self.assertIn("changed", meter.capture(args)["endpoint_error"])
                self.assertEqual(shell.call_count, 2)
                command = shell.call_args.args[0]
                self.assertLess(command.index("trap "), command.index("base64 -d"))
                self.assertIn(hashlib.sha256(args.meter.read_bytes()).hexdigest(), command)
                self.assertNotIn("ddmeter-", command)

    def test_handoff_after_probe_preserves_unverified_trace(self):
        args = SimpleNamespace(appid=42, meter=Path(__file__), seconds=1, game="game", scene="title", hud="off")
        trace = sample()["trace"] + "\nDONE"
        with patch.dict("os.environ", ADB_SERIAL="device", DD_LEASE="lease"), \
                patch.object(meter, "check_session", side_effect=[("abc", None, "id"), ValueError("handoff")]), \
                patch.object(meter, "game_layers", return_value=["live", "old"]) as layers, \
                patch.object(meter, "shell", side_effect=[f"package:{meter.PACKAGE} uid:10001", trace]):
            record = meter.capture(args)
            layers.assert_called_once()
        self.assertEqual(record["trace"], trace)
        result = meter.analyze(json.loads(json.dumps(record)))
        self.assertIn("session endpoint unverified", result["flags"])
        self.assertIsNone(result["frames"])
        self.assertIsNone(result["frames_per_usb_j"])

    def test_alternate_package_record_survives_replay(self):
        package = "com.droiddeck.launcher.debug"
        args = SimpleNamespace(appid=42, meter=Path(__file__), seconds=8, game="game", scene="title", hud="off")
        with patch.dict("os.environ", ADB_SERIAL="d", DD_LEASE="lease", DROIDDECK_PACKAGE=package), \
                patch.object(meter, "check_session", return_value=("abc", None, "session")) as check, \
                patch.object(meter, "game_layers", return_value=["live"]) as layers, \
                patch.object(meter, "shell", side_effect=[f"package:{package} uid:10001", "trace\nDONE"]):
            record = meter.capture(args)
            check.assert_called_with(42, package)
            layers.assert_called_with(package)
        self.assertEqual(record["package"], package)
        record.update(uid=10001, seconds=1, layers=["a", "b"],
                      trace=sample()["trace"].replace(meter.HOST, package[-15:]))
        self.assertAlmostEqual(meter.analyze(record)["groups"]["host"]["core_pct"], 10)

    def test_layer_names_survive_requested_state_dump(self):
        view = f"3a8f479 SurfaceView[{meter.PACKAGE}/.SessionActivity](BLAST)#8188"
        game = "droiddeck_wayland_game#8197"
        for names, expected in [
                ([f"RequestedLayerState{{{game} parentId=8188 z=1}}",
                  f"RequestedLayerState{{{view} parentId=8187}}",
                  f"RequestedLayerState{{Background for {view} parentId=8187}}",
                  f"RequestedLayerState{{{view.replace(meter.PACKAGE, 'example.app')} parentId=8187}}",
                  f"RequestedLayerState{{{game}BackgroundColorLayer#8198 parentId=8197}}"], [view, game]),
                ([game, view.split(" ", 1)[1]], [view.split(" ", 1)[1], game])]:
            with self.subTest(names=names), patch.object(meter, "shell", return_value="\n".join(names)):
                self.assertEqual(expected, meter.game_layers(meter.PACKAGE))

    def test_display_mode_dump_formats(self):
        script = meter.script_for(b"unused", 10001, 8, ["surface"])
        condition = script[script.index("condition()"):script.index("sample_layers()")]
        for raw, mode in [("activeModeId=1\nactiveModeId=0", "activeModeId=1 activeModeId=0"),
                          ("  activeMode={id=12, hwcId=1, resolution=1080x1920, vsyncRate=120.00 Hz}", "activeModeId=12"),
                          ("activeMode={id=unknown, hwcId=1}", "")]:
            with self.subTest(raw=raw):
                mock = 'settings() { echo 57; }\ndumpsys() { echo "$1" | grep -q thermal && return 0; echo "$RAW"; }\n'
                result = subprocess.run(["sh", "-c", mock + condition + "\ncondition"], env={"RAW": raw},
                                        capture_output=True, text=True, check=True)
                self.assertEqual(("P 57 " + mode).strip(), result.stdout.strip())

    def test_new_probe_admitted_by_controller(self):
        with patch.object(subprocess, "Popen") as popen:
            proc = popen.return_value.__enter__.return_value
            proc.communicate.return_value = ('{"reservation":{"human":true}}', "")
            proc.returncode = 0
            meter.check_handoff()
            meter.ctl("state")
            meter.shell("measure")
            self.assertEqual([a.args[0][2:5] for a in popen.call_args_list],
                             [["reservation"], ["--new-work-seconds", "60", "state"],
                              ["--new-work-seconds", "60", "adb"]])

    @unittest.skipUnless(sys.platform.startswith("linux"), "requires Linux shell")
    def test_native_layer_reader(self):
        probe = b"""#!/bin/sh
if [ "$1" != --layers ]; then echo sample; exit 0; fi
[ "$#" = 4 ] && [ "$3" = "game's layer" ] && [ "$4" = 'view $1' ] || exit 2
echo "layers $2"
[ "$2" = 0 ] || [ "$FAIL" = no ]
"""
        demo = """stat() { echo 1021994; }
settings() { echo 57; }
dumpsys() {
    if [ "${2:-}" = --latency ]; then echo endpoint; fi
}
"""
        script = meter.script_for(probe, 10001, 8, ["game's layer", "view $1"]).replace("/dev/ddscan.", "./ddscan.")
        with tempfile.TemporaryDirectory() as folder:
            for fail in ("no", "yes"):
                result = subprocess.run(["sh", "-c", f"export FAIL={fail}\n" + demo + script], cwd=folder,
                                        timeout=4, capture_output=True, text=True)
                self.assertIn("READER binder", result.stdout)
                if fail == "no":
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertIn("layers 0\nlayers 9\n", result.stdout)
                    self.assertEqual(result.stdout.count("endpoint"), 2)
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn("DONE", result.stdout)
                self.assertFalse(list(Path(folder).glob("ddscan.*")))

    @unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("cc"), "requires Linux C compiler")
    def test_display_failure_reaps_running_meter(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            exe = path / "probe"
            subprocess.run(["cc", Path(meter.__file__).with_name("session_meter.c"), "-o", exe], check=True)
            script = meter.script_for(exe.read_bytes(), 10001, 8, ["surface"])
            self.assertLess(script.index('exec 3>"$tmp/sample"'), script.index('"$tmp/meter" 10001 8 >&3'))
            self.assertLess(script.index("stat -f -c %t /dev"), script.index("mktemp"))
            script = script.replace("/dev/ddscan.", "./ddscan.")
            demo = """stat() { echo 1021994; }
settings() { echo 57; }
dumpsys() {
    case "${2:-}" in
        --displays) echo activeModeId=1 ;;
        --latency) if [ -n "$pid" ]; then echo "$pid" > pid; return 1; fi ;;
        *) echo 'Thermal Status: 0' ;;
    esac
}
"""
            denied = subprocess.run(["sh", "-c", demo.replace("echo 1021994", "echo ef53") + script],
                                    cwd=path, timeout=4, capture_output=True)
            self.assertNotEqual(denied.returncode, 0)
            self.assertFalse((path / "pid").exists())
            self.assertFalse(list(path.glob("ddscan.*")))
            result = subprocess.run(["sh", "-c", demo + script], cwd=path, timeout=4, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"READER dumpsys", result.stdout)
            self.assertFalse(list(path.glob("ddscan.*")))
            self.assertFalse((Path("/proc") / (path / "pid").read_text().strip()).exists())

    def test_timeout_stops_only_the_controller_tree(self):
        with patch.object(subprocess, "Popen") as popen, patch.object(subprocess, "run") as run, \
                patch.object(meter.os, "killpg", create=True) as killpg:
            proc = popen.return_value.__enter__.return_value
            proc.pid = 1234
            proc.communicate.side_effect = subprocess.TimeoutExpired("controller", 1)
            with self.assertRaises(subprocess.TimeoutExpired):
                meter.ctl("adb", "shell", "true", timeout=1)
            proc.communicate.assert_called_once_with(timeout=61)
            if meter.os.name == "nt":
                self.assertEqual(run.call_args.args[0], ["taskkill.exe", "/F", "/T", "/PID", "1234"])
            else:
                self.assertTrue(popen.call_args.kwargs["start_new_session"])
                killpg.assert_called_once_with(1234, meter.signal.SIGKILL)
            proc.kill.assert_called_once()

    def test_invalid_history_keeps_cpu_for_replay(self):
        record = sample()
        record["trace"] = record["trace"].replace("1 1200000000 3", "1 0 3")
        record["trace"] = record["trace"].replace("1 1300000000 3", "1 0 3")
        record["trace"] = record["trace"].replace("1 1400000000 3", "1 0 3")
        result = meter.analyze(record)
        self.assertIsNone(result["fps"])
        self.assertTrue(result["flags"])
        self.assertEqual(result["outside_dispatch_s"], 32)

    @unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("cc"), "requires Linux C compiler")
    def test_native_probe_builds(self):
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "probe"
            subprocess.run(["cc", "-Wall", "-Wextra", "-Werror",
                            Path(meter.__file__).with_name("session_meter.c"), "-o", exe], check=True)
            self.assertNotEqual(subprocess.run([exe, "10001", "-1"]).returncode, 0)
