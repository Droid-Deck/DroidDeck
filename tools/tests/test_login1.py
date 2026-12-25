from contextlib import contextmanager
import json
import os
from pathlib import Path
import subprocess
import signal
import shutil
import tempfile
import time
import unittest

try:
    import gi
    gi.require_version("Gio", "2.0")
    from gi.repository import Gio, GLib
except ImportError:
    Gio = GLib = None

SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-login1"
NAME = "org.freedesktop.login1"
ROOT = "/org/freedesktop/login1"
IFACE = NAME + ".Manager"


@unittest.skipUnless(Gio and os.environ.get("DBUS_SESSION_BUS_ADDRESS"), "requires dbus-run-session and PyGObject")
class SleepHandshakeTest(unittest.TestCase):
    ARGS = []
    AGENT_EXIT = None

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.dir = Path(self.directory.name)
        self.signals = []
        self.bus = Gio.DBusConnection.new_for_address_sync(
            os.environ["DBUS_SESSION_BUS_ADDRESS"],
            Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
            None, None)
        self.subscription = self.bus.signal_subscribe(
            NAME, IFACE, "PrepareForSleep", ROOT, None, Gio.DBusSignalFlags.NONE,
            lambda bus, sender, path, interface, name, body: self.signals.append(body.unpack()[0]))
        env = dict(os.environ, DD_LAUNCH_DIR=str(self.dir),
                   DBUS_SYSTEM_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"])
        script = SCRIPT
        if self.AGENT_EXIT is not None:
            bin_dir = self.dir / "bin"
            bin_dir.mkdir()
            script = bin_dir / SCRIPT.name
            script.write_text(SCRIPT.read_text())
            agent = bin_dir / "droiddeck-agent"
            agent.write_text("#!/bin/sh\necho \"$@\" >> \"%s\"\nexit %d\n" % (self.dir / "agent-calls", self.AGENT_EXIT))
            agent.chmod(0o755)
        self.process = self.launch(script, env)
        self.wait_for(lambda: (self.dir / "steam-sleep-ready").exists())

    def launch(self, script, env):
        return subprocess.Popen(["/usr/bin/python3", str(script), *self.ARGS], env=env, stdout=subprocess.DEVNULL)

    def tearDown(self):
        os.kill(self.process.pid, signal.SIGCONT)
        self.process.terminate()
        self.process.wait(timeout=5)
        self.bus.signal_unsubscribe(self.subscription)
        self.bus.close_sync(None)
        self.directory.cleanup()

    def wait_for(self, condition, timeout=8):
        deadline = time.monotonic() + timeout
        while not condition():
            while GLib.MainContext.default().pending():
                GLib.MainContext.default().iteration(False)
            if time.monotonic() >= deadline:
                self.fail("timed out waiting for login1")
            time.sleep(0.01)

    def call(self, interface, method, args=None):
        return self.bus.call_sync(NAME, ROOT, interface, method, args, None,
                                  Gio.DBusCallFlags.NONE, 2000, None).unpack()

    def preparing(self):
        return self.call("org.freedesktop.DBus.Properties", "Get",
                         GLib.Variant("(ss)", (IFACE, "PreparingForSleep")))[0]

    def suspend(self):
        (self.dir / "steam-sleep").unlink(missing_ok=True)
        self.call(IFACE, "Suspend", GLib.Variant("(b)", (True,)))
        self.wait_for(lambda: (self.dir / "steam-sleep").exists())
        self.wait_for(lambda: self.signals == [True])
        return (self.dir / "steam-sleep").read_text().strip()

    def state(self, token, state):
        staged = self.dir / "steam-sleep-state.tmp"
        staged.write_text(token + ":" + state + "\n")
        staged.replace(self.dir / "steam-sleep-state")

    def test_resume_and_second_sleep(self):
        self.assertEqual(self.call(IFACE, "CanSuspend"), ("yes",))
        token = self.suspend()
        self.assertTrue(self.preparing())
        self.state(token, "paused")
        self.state("0" * 32, "awake")
        time.sleep(0.1)
        self.assertTrue(self.preparing())
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())
        self.signals.clear()
        second = self.suspend()
        self.assertNotEqual(token, second)
        self.state(second, "awake")
        self.wait_for(lambda: self.signals == [True, False])

    def test_missing_host_recovers(self):
        self.suspend()
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())
        self.assertFalse((self.dir / "steam-sleep").exists())

    def test_wake_after_service_was_frozen_past_ack_timeout(self):
        token = self.suspend()
        self.state(token, "paused")
        os.kill(self.process.pid, signal.SIGSTOP)
        time.sleep(6)
        self.state(token, "awake")
        os.kill(self.process.pid, signal.SIGCONT)
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())

    def test_suspend_after_service_was_frozen(self):
        os.kill(self.process.pid, signal.SIGSTOP)
        time.sleep(0.1)
        os.kill(self.process.pid, signal.SIGCONT)
        token = self.suspend()
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())

    def test_legacy_upower_suspend_uses_the_same_wake_handshake(self):
        self.bus.call_sync("org.freedesktop.UPower", "/org/freedesktop/UPower",
                           "org.freedesktop.UPower", "Suspend", None, None,
                           Gio.DBusCallFlags.NONE, 2000, None)
        self.wait_for(lambda: (self.dir / "steam-sleep").exists())
        self.wait_for(lambda: self.signals == [True])
        token = (self.dir / "steam-sleep").read_text().strip()
        self.assertTrue(self.preparing())
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())

    def request_wake(self):
        staged = self.dir / "steam-wake.tmp"
        staged.write_text("wake\n")
        staged.replace(self.dir / "steam-wake")

    def request_native(self, token="1" * 32, idle=False):
        staged = self.dir / "steam-native-sleep.tmp"
        staged.write_text(token + (" idle" if idle else "") + "\n")
        staged.replace(self.dir / "steam-native-sleep")
        return token

    def test_native_sleep_prepares_before_host_can_freeze(self):
        started = time.monotonic()
        token = self.request_native()
        self.wait_for(lambda: self.signals == [True])
        self.assertTrue(self.preparing())
        self.assertFalse((self.dir / "steam-native-ready").exists())
        self.assertFalse((self.dir / "steam-sleep").exists())
        self.wait_for(lambda: (self.dir / "steam-native-ready").exists())
        self.assertGreaterEqual(time.monotonic() - started, 1.4)
        self.assertEqual((self.dir / "steam-native-ready").read_text().strip(), token)
        self.state(token, "paused")
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())

    def test_return_during_native_preparation_cancels_late_pause(self):
        token = self.request_native()
        self.wait_for(lambda: self.signals == [True])
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        time.sleep(1.7)
        self.assertFalse((self.dir / "steam-native-ready").exists())
        self.assertFalse(self.preparing())

    def test_native_request_cancelled_before_helper_reads_it(self):
        os.kill(self.process.pid, signal.SIGSTOP)
        token = self.request_native()
        self.state(token, "awake")
        os.kill(self.process.pid, signal.SIGCONT)
        self.wait_for(lambda: not (self.dir / "steam-native-sleep").exists())
        time.sleep(1.7)
        self.assertFalse((self.dir / "steam-native-ready").exists())
        self.assertFalse(self.preparing())
        self.assertEqual(self.signals, [])

    def test_second_native_sleep_cannot_receive_first_preparation_callback(self):
        first = self.request_native()
        self.wait_for(lambda: self.signals == [True])
        self.state(first, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.signals.clear()
        second = self.request_native("2" * 32)
        self.wait_for(lambda: (self.dir / "steam-native-ready").exists())
        self.assertEqual((self.dir / "steam-native-ready").read_text().strip(), second)
        self.state(second, "awake")
        self.wait_for(lambda: self.signals == [True, False])

    def test_native_sleep_with_missing_host_recovers(self):
        self.request_native()
        self.wait_for(lambda: self.signals == [True, False], timeout=9)
        self.assertFalse(self.preparing())
        self.assertFalse((self.dir / "steam-native-ready").exists())

    def test_host_resume_recovers_without_a_sleep_request(self):
        self.assertFalse(self.preparing())
        self.request_wake()
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse((self.dir / "steam-wake").exists())

    def test_host_wake_survives_frozen_service(self):
        token = self.suspend()
        self.state(token, "paused")
        os.kill(self.process.pid, signal.SIGSTOP)
        self.request_wake()
        os.kill(self.process.pid, signal.SIGCONT)
        self.wait_for(lambda: self.signals == [True, False])
        self.assertFalse(self.preparing())

    def test_failed_pause_recovers_and_duplicate_is_rejected(self):
        token = self.suspend()
        with self.assertRaises(GLib.Error):
            self.call(IFACE, "Suspend", GLib.Variant("(b)", (True,)))
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        with self.assertRaises(GLib.Error):
            self.call(IFACE, "PowerOff", GLib.Variant("(b)", (True,)))


class FakeAgentCase(unittest.TestCase):
    ARGS = []
    setUp = SleepHandshakeTest.setUp
    launch = SleepHandshakeTest.launch
    tearDown = SleepHandshakeTest.tearDown
    wait_for = SleepHandshakeTest.wait_for
    call = SleepHandshakeTest.call
    suspend = SleepHandshakeTest.suspend
    state = SleepHandshakeTest.state
    request_wake = SleepHandshakeTest.request_wake
    request_native = SleepHandshakeTest.request_native

    def asked(self):
        path = self.dir / "agent-calls"
        return path.read_text().split() if path.exists() else []


@unittest.skipUnless(Gio and os.environ.get("DBUS_SESSION_BUS_ADDRESS"), "requires dbus-run-session and PyGObject")
class AwakeSteamTest(FakeAgentCase):
    AGENT_EXIT = 5

    def test_resuming_an_awake_steam_sends_no_sleep_wake_pair(self):
        self.request_wake()
        self.wait_for(lambda: self.asked())
        deadline = time.monotonic() + 1.5
        while time.monotonic() < deadline:
            self.wait_for(lambda: True)
            time.sleep(0.05)
        self.assertEqual([], self.signals)
        self.assertEqual(["--steam-asleep"], self.asked())

    def test_a_pending_sleep_still_wakes_without_asking_steam(self):
        token = self.suspend()
        self.state(token, "paused")
        self.request_wake()
        self.wait_for(lambda: self.signals == [True, False])
        self.assertNotIn("--steam-asleep", self.asked())


@unittest.skipUnless(Gio and os.environ.get("DBUS_SESSION_BUS_ADDRESS"), "requires dbus-run-session and PyGObject")
class AsleepSteamTest(FakeAgentCase):
    AGENT_EXIT = 0

    def test_resuming_a_sleeping_steam_replays_the_pair(self):
        self.request_wake()
        self.wait_for(lambda: self.signals == [True, False])
        self.assertEqual(["--steam-asleep"], self.asked())

    def test_steam_sleep_request_holds_idle_sleep_before_the_host_pauses(self):
        token = self.suspend()
        self.assertEqual(["--steam-idle-inhibit", "on"], self.asked())
        self.state(token, "paused")
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.wait_for(lambda: self.asked()[-1:] == ["off"])
        self.assertEqual(["--steam-idle-inhibit", "on", "--steam-idle-suspend-seconds",
                          "--steam-idle-inhibit", "off"], self.asked())

    def test_idle_pause_holds_idle_sleep_without_a_sleep_wake_pair(self):
        token = self.request_native("2" * 32 + " idle").split()[0]
        self.wait_for(lambda: (self.dir / "steam-native-ready").exists())
        self.assertEqual(token, (self.dir / "steam-native-ready").read_text().strip())
        self.assertEqual(["--steam-idle-inhibit", "on"], self.asked())
        self.state(token, "paused")
        self.state(token, "awake")
        self.wait_for(lambda: self.asked()[-1:] == ["off"])
        self.assertEqual([], self.signals)
        self.assertEqual(["--steam-idle-inhibit", "on", "--steam-idle-suspend-seconds",
                          "--steam-idle-inhibit", "off"], self.asked())

    def test_a_failed_release_is_tried_again(self):
        failed = self.dir / "release-failed"
        (self.dir / "bin/droiddeck-agent").write_text(
            "#!/bin/sh\necho \"$@\" >> \"%s\"\n"
            "if [ \"$2\" = off ] && [ ! -e \"%s\" ]; then : > \"%s\"; exit 1; fi\nexit 0\n"
            % (self.dir / "agent-calls", failed, failed))
        token = self.suspend()
        self.state(token, "paused")
        self.state(token, "awake")
        self.wait_for(lambda: self.asked().count("off") == 2)
        time.sleep(2.5)
        self.assertEqual(["--steam-idle-inhibit", "on", "--steam-idle-suspend-seconds",
                          "--steam-idle-inhibit", "off", "--steam-idle-inhibit", "off"], self.asked())

    def test_a_hold_steam_did_not_confirm_is_still_released(self):
        (self.dir / "bin/droiddeck-agent").write_text(
            "#!/bin/sh\necho \"$@\" >> \"%s\"\n[ \"$2\" = on ] && exit 1\nexit 0\n" % (self.dir / "agent-calls"))
        token = self.suspend()
        self.state(token, "paused")
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False])
        self.wait_for(lambda: self.asked()[-1:] == ["off"])
        self.assertEqual(["--steam-idle-inhibit", "on", "--steam-idle-suspend-seconds",
                          "--steam-idle-inhibit", "off"], self.asked())


@unittest.skipUnless(Gio and os.environ.get("DBUS_SESSION_BUS_ADDRESS"), "requires dbus-run-session and PyGObject")
class NativePrepareTest(FakeAgentCase):
    AGENT_EXIT = 0

    def prepare_agent(self, delay, fail_first_wake=False, gated=False):
        script = self.dir / "bin/droiddeck-agent"
        prepare = f'sleep {delay}'
        failed_wake = ':'
        if gated:
            prepare = f'while [ ! -f "{self.dir / "release-prepare"}" ]; do sleep 0.025; done'
            failed_wake = f'while [ ! -f "{self.dir / "release-wake"}" ]; do sleep 0.025; done'
        script.write_text(
            f'#!/bin/sh\necho "$@" >> "{self.dir / "agent-calls"}"\n'
            f'case "$1" in --steam-prepare-native-suspend) {prepare}; echo prepared;;\n'
            '--steam-wake-native-suspend)\n'
            f'    if [ "{int(fail_first_wake)}" -eq 1 ] && [ ! -f "{self.dir / "wake-tried"}" ]; then\n'
            f'        touch "{self.dir / "wake-tried"}"; {failed_wake}; echo uncertain; exit 1; fi\n'
            '    echo ack;; esac\n'
            "exit 0\n"
        )

    @contextmanager
    def gated_agent(self, fail_first_wake=False):
        self.prepare_agent(0, fail_first_wake=fail_first_wake, gated=True)
        release_prepare = self.dir / "release-prepare"
        release_wake = self.dir / "release-wake"
        try:
            yield release_prepare, release_wake
        finally:
            release_prepare.touch()
            release_wake.touch()

    def test_native_prepare_precedes_real_sleep_and_normal_wake_does_not_call_recovery(self):
        with self.gated_agent() as (release_prepare, _):
            token = self.request_native()
            self.wait_for(lambda: "--steam-prepare-native-suspend" in self.asked())
            self.assertEqual(self.signals, [])
            release_prepare.touch()
            self.wait_for(lambda: self.signals == [True])
            self.wait_for(lambda: (self.dir / "steam-native-ready").exists())
            self.state(token, "paused")
            self.state(token, "awake")
            self.wait_for(lambda: self.signals == [True, False])
            self.assertNotIn("--steam-wake-native-suspend", self.asked())

    def test_awake_during_rpc_never_notifies_or_publishes_a_stale_pause(self):
        with self.gated_agent() as (release_prepare, _):
            token = self.request_native()
            self.wait_for(lambda: "--steam-prepare-native-suspend" in self.asked())
            self.state(token, "awake")
            self.wait_for(lambda: "unsignaled" in self.asked())
            release_prepare.touch()
            time.sleep(0.6)
            self.assertFalse((self.dir / "steam-native-ready").exists())
            self.assertEqual(self.signals, [])
            subsequent = self.request_native("3" * 32)
            self.wait_for(lambda: (self.dir / "steam-native-ready").exists())
            self.assertEqual((self.dir / "steam-native-ready").read_text().strip(), subsequent)
            self.state(subsequent, "awake")
            self.wait_for(lambda: self.signals == [True, False])

    def test_ambiguous_wake_retries_transient_discovery_with_same_token(self):
        with self.gated_agent(fail_first_wake=True) as (release_prepare, release_wake):
            token = self.request_native()
            self.wait_for(lambda: "--steam-prepare-native-suspend" in self.asked())
            self.state(token, "awake")
            self.wait_for(lambda: (self.dir / "wake-tried").exists())
            release_prepare.touch()
            release_wake.touch()
            self.wait_for(lambda: self.asked().count("--steam-wake-native-suspend") == 2)
            time.sleep(0.8)
        calls = (self.dir / "agent-calls").read_text().splitlines()
        wakes = [call.split() for call in calls if call.startswith("--steam-wake-native-suspend ")]
        self.assertEqual(len(wakes), 2)
        self.assertEqual(wakes[0], wakes[1])
        self.assertEqual(wakes[0][1:3], [token, "unsignaled"])
        prepare = next(call.split() for call in calls if call.startswith("--steam-prepare-native-suspend "))
        self.assertEqual(wakes[0][3], prepare[3])
        self.assertEqual(self.signals, [])

    def test_new_sleep_request_cancels_retry_of_older_wake(self):
        with self.gated_agent(fail_first_wake=True) as (release_prepare, release_wake):
            first = self.request_native()
            self.wait_for(lambda: "--steam-prepare-native-suspend" in self.asked())
            self.state(first, "awake")
            self.wait_for(lambda: (self.dir / "wake-tried").exists())
            second = self.request_native("3" * 32)
            self.wait_for(lambda: second in self.asked())
            release_prepare.touch()
            release_wake.touch()
            time.sleep(0.9)
            self.assertEqual(self.asked().count("--steam-wake-native-suspend"), 1)
            self.state(second, "awake")

    def test_idle_request_preserves_retry_of_older_wake(self):
        with self.gated_agent(fail_first_wake=True) as (release_prepare, release_wake):
            first = self.request_native()
            self.wait_for(lambda: "--steam-prepare-native-suspend" in self.asked())
            self.state(first, "awake")
            self.wait_for(lambda: (self.dir / "wake-tried").exists())
            release_prepare.touch()
            idle = self.request_native("3" * 32, idle=True)
            ready = self.dir / "steam-native-ready"
            self.wait_for(lambda: ready.exists() and ready.read_text().strip() == idle)
            self.state(idle, "paused")
            self.state(idle, "awake")
            release_wake.touch()
            self.wait_for(lambda: self.asked().count("--steam-wake-native-suspend") == 2)
        wakes = [call for call in (self.dir / "agent-calls").read_text().splitlines()
                 if call.startswith("--steam-wake-native-suspend ")]
        self.assertEqual(wakes[0], wakes[1])
        self.assertEqual(wakes[0].split()[1:3], [first, "unsignaled"])
        self.assertEqual(self.asked().count("--steam-prepare-native-suspend"), 1)
        self.assertEqual(self.signals, [])

    def test_timed_out_rpc_allows_sleep_and_wake_recovers_that_token(self):
        self.prepare_agent(6)
        token = self.request_native()
        self.wait_for(lambda: self.signals == [True], timeout=3.0)
        self.wait_for(lambda: (self.dir / "steam-native-ready").exists(), timeout=2.0)
        self.state(token, "paused")
        self.state(token, "awake")
        self.wait_for(lambda: self.signals == [True, False] and "uncertain" in self.asked())
        self.assertIn(token, self.asked())


class WithNetworkManagerTest(SleepHandshakeTest):
    ARGS = ["--with-netmanager"]

    def owner(self, name):
        return self.bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                                  "GetConnectionUnixProcessID", GLib.Variant("(s)", (name,)), None,
                                  Gio.DBusCallFlags.NONE, 2000, None).unpack()[0]

    def test_one_process_owns_login1_and_networkmanager(self):
        self.wait_for(lambda: self.bus.call_sync(
            "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "NameHasOwner",
            GLib.Variant("(s)", ("org.freedesktop.NetworkManager",)), None,
            Gio.DBusCallFlags.NONE, 2000, None).unpack()[0])
        self.assertEqual(self.owner("org.freedesktop.NetworkManager"), self.process.pid)
        self.assertEqual(self.owner(NAME), self.process.pid)


class HostedByTheAgentTest(WithNetworkManagerTest):

    def launch(self, script, env):
        requests = self.dir / "agent/req"
        requests.mkdir(parents=True)
        (requests / "droiddeck-login1.json").write_text(
            json.dumps({"kind": "host", "program": "droiddeck-login1", "argv": self.ARGS}))
        env.pop("DISPLAY", None)
        return subprocess.Popen(["/usr/bin/python3", str(script.with_name("droiddeck-agent")), "--no-focus"], env=env,
                                stdout=subprocess.DEVNULL)


@unittest.skipUnless(Gio, "requires PyGObject")
class DeferredAsyncioTest(unittest.TestCase):

    def run_with_login1(self, code):
        load = ("import runpy, sys\nlogin1 = runpy.run_path(%r)\nGLib = login1['GLib']\n" % str(SCRIPT))
        done = subprocess.run(["/usr/bin/python3", "-c", load + code], stdout=subprocess.PIPE, text=True, timeout=20)
        self.assertEqual(done.returncode, 0)
        return done.stdout.split()

    def test_the_loop_runs_without_asyncio_or_openssl(self):
        self.assertEqual(self.run_with_login1(
            "loop = GLib.MainLoop()\nGLib.idle_add(loop.quit)\ngetattr(super(GLib.MainLoop, loop), 'run', loop.run)()\n"
            "print('asyncio.events' in sys.modules, 'ssl' in sys.modules)\n"), ["False", "False"])

    def test_a_program_that_wants_asyncio_gets_the_real_one(self):
        self.assertEqual(self.run_with_login1(
            "import asyncio\nasync def answer():\n    await asyncio.sleep(0)\n    return 42\n"
            "print(asyncio.run(answer()), 'asyncio.events' in sys.modules)\n"), ["42", "True"])


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class NativeSleepLeaseTest(unittest.TestCase):
    def test_wake_and_prepare_ordering_in_the_renderer(self):
        result = subprocess.run(["node", "-e", NATIVE_LEASE_CASES, str(SCRIPT.with_name("droiddeck-agent"))],
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("PASS nine native preparation lease sequences", result.stdout)


NATIVE_LEASE_CASES = r'''const assert = require("node:assert/strict");
const fs = require("node:fs");
const text = fs.readFileSync(process.argv[1], "utf8").match(/NATIVE_SUSPEND_JS = r"""([\s\S]*?)"""/)[1];
const call = eval("(" + text + ")");
const run = (op, token, value) => call(op, token, value, token === a ? "100" : "200");
const a = "1".repeat(32);
const b = "2".repeat(32);
const future = () => Date.now() + 5000;
let invoked, resumes, result;
function setup() {
    delete globalThis.__droiddeckNativeSleep;
    globalThis.SuspendResumeStore = { m_bSuspending: false };
    invoked = resumes = 0;
    globalThis.SteamClient = { User: {
        PrepareForSystemSuspend() { invoked++; return new Promise(resolve => { result = resolve; }); },
        ResumeSuspendedGames(kick) { assert.equal(kick, false); resumes++; return Promise.resolve({ result: 1 }); }
    }};
}
(async () => {
    setup();
    assert.equal(await run("prepare", a, Date.now() - 1), "expired");
    assert.equal(await run("wake", a, "unsignaled"), "miss");
    assert.equal(await run("prepare", a, future()), "expired");
    assert.equal(invoked, 0);

    setup();
    let prep = run("prepare", a, future());
    result({result: 1});
    assert.equal(await prep, "prepared");
    await run("wake", a, "signaled");
    assert.equal(resumes, 0);

    setup();
    prep = run("prepare", a, future());
    await run("wake", a, "unsignaled");
    result({result: 1});
    assert.equal(await prep, "prepared");
    await run("wake", a, "unsignaled");
    assert.equal(resumes, 1);

    setup();
    prep = run("prepare", a, future());
    result({result: 1});
    await prep;
    await run("wake", a, "uncertain");
    assert.equal(resumes, 1);

    setup();
    prep = run("prepare", a, future());
    await run("wake", a, "unsignaled");
    assert.equal(await run("prepare", b, future()), "coalesced");
    result({result: 1});
    await prep;
    assert.equal(invoked, 1);
    assert.equal(resumes, 0);
    await run("wake", b, "uncertain");
    assert.equal(resumes, 1);

    setup();
    prep = run("prepare", a, future());
    await run("wake", a, "unsignaled");
    globalThis.SuspendResumeStore.m_bSuspending = true;
    result({result: 1});
    await prep;
    assert.equal(resumes, 0);
    assert.equal(await run("prepare", b, future()), "steam-busy");
    assert.equal(invoked, 1);
    setup();
    prep = run("prepare", a, future());
    assert.equal(await run("wake", a, "uncertain"), "ack");
    assert.equal(await run("prepare", b, Date.now() - 1), "coalesced");
    assert.equal(await run("wake", a, "uncertain"), "miss");
    assert.equal(await run("prepare", a, future()), "expired");
    result({result: 1});
    await prep;
    assert.equal(invoked, 1);
    assert.equal(resumes, 0);
    await run("wake", b, "uncertain");
    assert.equal(resumes, 1);

    setup();
    prep = run("prepare", a, future());
    assert.equal(await run("wake", b, "uncertain"), "ack");
    assert.equal(await run("prepare", b, future()), "expired");
    result({result: 1});
    await prep;
    assert.equal(invoked, 1);
    assert.equal(resumes, 1);

    setup();
    prep = run("prepare", a, future());
    result({result: 1});
    await prep;
    assert.equal(await run("wake", a, "uncertain"), "ack");
    assert.equal(await run("wake", a, "uncertain"), "ack");
    assert.equal(resumes, 1);
    console.log("PASS nine native preparation lease sequences");
})().catch(error => { console.error(error); process.exitCode = 1; });
'''


if __name__ == "__main__":
    unittest.main()
