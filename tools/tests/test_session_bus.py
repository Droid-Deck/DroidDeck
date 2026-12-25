import importlib.machinery
import importlib.util
import re
import shutil
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

LINUXFS = Path(__file__).resolve().parents[1] / "linuxfs"
SESSION = LINUXFS / "overlay/usr/local/bin/droiddeck-session"
HELPER = LINUXFS / "overlay/usr/local/bin/droiddeck-session-bus"
TEGRA = LINUXFS / "overlay/usr/local/bin/droiddeck-tegra-xwayland"
CALLERS = [LINUXFS / "desktop/droiddeck-desktop"] + [
    LINUXFS / "overlay/usr/local/bin" / name
    for name in ("droiddeck-script-run", "droiddeck-appimage-run", "droiddeck-flatpak-run", "droiddeck-tegra-xwayland")]

FAKE_DAEMON = """#!/usr/bin/env python3
import socket, sys, time
address = next(a for a in sys.argv if a.startswith("--address="))
path = address.split("unix:path=", 1)[1]
open(sys.argv[0] + ".args", "w").write(" ".join(sys.argv[1:]))
s = socket.socket(socket.AF_UNIX)
s.bind(path)
time.sleep(5)
"""


class SessionBusTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, True)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.runtime = self.root / "run"
        self.runtime.mkdir()
        daemon = self.bin / "dbus-daemon"
        daemon.write_text(FAKE_DAEMON)
        daemon.chmod(0o755)

    def run_block(self, env_address=""):
        match = re.search(r'^ *if \[ -z "\$\{DBUS_SESSION_BUS_ADDRESS:-\}" \]; then\n.*?^ *fi\n *fi\n',
                          SESSION.read_text(), re.M | re.S)
        self.assertIsNotNone(match)
        spawn = re.search(r'^dd_spawn\(\) \{\n.*?^\}\n', SESSION.read_text(), re.M | re.S)
        self.assertIsNotNone(spawn)
        script = ("nap() { sleep \"$1\"; }\n" + spawn.group(0) + match.group(0) +
                  'echo "ADDRESS=$DBUS_SESSION_BUS_ADDRESS"\nkill $dd_spawned 2>/dev/null\n')
        env = {"PATH": "%s:/usr/bin:/bin" % self.bin, "XDG_RUNTIME_DIR": str(self.runtime)}
        if env_address:
            env["DBUS_SESSION_BUS_ADDRESS"] = env_address
        return subprocess.run(["bash", "-c", script], env=env, capture_output=True, text=True, timeout=30).stdout

    def test_steam_mode_exports_its_own_session_bus(self):
        out = self.run_block()
        self.assertIn("ADDRESS=unix:path=%s/bus" % self.runtime, out)
        self.assertIn("--session", (self.bin / "dbus-daemon.args").read_text())

    def test_an_existing_session_bus_is_kept(self):
        out = self.run_block("unix:path=/somewhere/else")
        self.assertIn("ADDRESS=unix:path=/somewhere/else", out)
        self.assertFalse((self.bin / "dbus-daemon.args").exists())

    def test_steam_mode_finds_a_bus_whose_socket_has_another_name(self):
        for name, text in (("dbus-daemon", REMAPPED_DAEMON), ("dbus-send", REMAPPED_DBUS_SEND)):
            (self.bin / name).write_text(text)
            (self.bin / name).chmod(0o755)
        (self.root / "tmp").mkdir(exist_ok=True)
        out = self.run_block()
        self.assertIn("ADDRESS=unix:path=%s/bus-" % self.runtime, out)
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_a_stalled_bus_delays_steam_by_no_more_than_five_seconds(self):
        for name, text in (("dbus-daemon", REMAPPED_DAEMON), ("dbus-send", "#!/bin/sh\nexec sleep 60\n")):
            (self.bin / name).write_text(text)
            (self.bin / name).chmod(0o755)
        started = time.monotonic()
        out = self.run_block()
        self.assertLess(time.monotonic() - started, 6.5)
        self.assertGreater(time.monotonic() - started, 4.5)
        self.assertIn("session bus did not come up", out)

    def test_a_failed_steam_setup_ends_the_bus_and_nothing_else(self):
        functions = "".join(re.search(r"^%s\(\) \{\n.*?^\}\n" % name, SESSION.read_text(), re.M | re.S).group(0)
                            for name in ("stop_session_bus", "steam_setup_failed"))
        script = functions + """
"$1" 30 & pid=$! session_bus_pid=$! _dd_bus=$2
until read -r comm < /proc/$pid/comm && [ "$comm" = "${1##*/}" ]; do sleep 0.01; done
trap 'sleep 0.1; jobs -pr | grep -qx $pid && echo alive || echo ended; kill -9 $pid' EXIT
steam_setup_failed 3
"""
        for name, expected in (("dbus-daemon", "ended"), ("other", "alive")):
            program, bus = self.bin / name, self.runtime / "bus-1"
            shutil.copy(shutil.which("sleep"), program)
            bus.touch()
            result = subprocess.run(["bash", "-c", script, "x", str(program), str(bus)], capture_output=True, text=True,
                                    env={"PATH": "/usr/bin:/bin"}, timeout=30)
            self.assertEqual((3, expected), (result.returncode, result.stdout.split()[-1]), result.stderr)
            self.assertFalse(bus.exists())

    def test_a_tegra_session_is_left_to_start_its_own_bus(self):
        block = re.search(r'^if \[ "\$mode" = steam \].*then\n(?=  if \[ -z "\$\{DBUS_SESSION_BUS_ADDRESS:-\}" \]; then\n)',
                          SESSION.read_text(), re.M)
        self.assertIsNotNone(block)
        for tegra, expected in (("0", "starts"), ("1", "")):
            out = subprocess.run(["bash", "-c", "mode=steam\n" + block.group(0) + "echo starts\nfi"], text=True, capture_output=True,
                                 env={"PATH": "/usr/bin:/bin", "DD_TEGRA_XWAYLAND": tegra}).stdout.strip()
            self.assertEqual(expected, out)


HANDED_OFF_DAEMON = """#!/usr/bin/env python3
import os, signal, socket, sys, time
if any(a.startswith("--print-address") for a in sys.argv[1:]):
    sys.exit(1)
os.closerange(3, 1024)
address = next(a for a in sys.argv if a.startswith("--address="))
path = address.split("unix:path=", 1)[1]
open(sys.argv[0] + ".args", "w").write(" ".join(sys.argv[1:]))
def stop(*_):
    open(sys.argv[0] + ".stopped", "w").write("")
    sys.exit(0)
signal.signal(signal.SIGTERM, stop)
s = socket.socket(socket.AF_UNIX)
s.bind(path)
s.listen(1)
time.sleep(30)
"""

LATE_LISTENING_DAEMON = """#!/usr/bin/env python3
import socket, sys, time
address = next(a for a in sys.argv if a.startswith("--address="))
path = address.split("unix:path=", 1)[1]
s = socket.socket(socket.AF_UNIX)
s.bind(path)
time.sleep(0.5)
s.listen(8)
time.sleep(30)
"""

EARLY_EXITING_DAEMON = """#!/usr/bin/env python3
import os, socket, sys
address = next(a for a in sys.argv if a.startswith("--address="))
open(sys.argv[0] + ".pid", "w").write(str(os.getpid()))
s = socket.socket(socket.AF_UNIX)
s.bind(address.split("unix:path=", 1)[1])
s.listen(8)
s.accept()
"""

FAILING_DAEMON = """#!/bin/sh
exit 1
"""

FAKE_DBUS_SEND = """#!/usr/bin/env python3
import socket, sys
address = next(a for a in sys.argv if a.startswith("--bus="))
s = socket.socket(socket.AF_UNIX)
try:
    s.connect(address.split("unix:path=", 1)[1])
except OSError:
    sys.exit(1)
"""

STALLED_DBUS_SEND = """#!/usr/bin/env python3
import socket, sys, time
address = next(a for a in sys.argv if a.startswith("--bus="))
open(sys.argv[0] + ".args", "a").write(" ".join(sys.argv[1:]) + "\\n")
s = socket.socket(socket.AF_UNIX)
s.connect(address.split("unix:path=", 1)[1])
time.sleep(60)
"""

REMAP = """
import hashlib, os, socket, sys
def remapped(path):
    root = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(sys.argv[0]))), "tmp")
    os.makedirs(root, exist_ok=True)
    return os.path.join(root, ".ctx_sock_" + hashlib.sha256(path.encode()).hexdigest()[:16])
"""

REMAPPED_DAEMON = "#!/usr/bin/env python3" + REMAP + """
import time
address = next(a for a in sys.argv if a.startswith("--address="))
s = socket.socket(socket.AF_UNIX)
s.bind(remapped(address.split("unix:path=", 1)[1]))
s.listen(8)
time.sleep(30)
"""

REMAPPED_DBUS_SEND = "#!/usr/bin/env python3" + REMAP + """
address = next(a for a in sys.argv if a.startswith("--bus="))
s = socket.socket(socket.AF_UNIX)
try:
    s.connect(remapped(address.split("unix:path=", 1)[1]))
except OSError:
    sys.exit(1)
"""

CONNECT = """import os, socket
s = socket.socket(socket.AF_UNIX)
s.connect(os.environ["DBUS_SESSION_BUS_ADDRESS"].split("unix:path=", 1)[1])
print("CONNECTED")
"""


def load_tegra():
    loader = importlib.machinery.SourceFileLoader("droiddeck_tegra_xwayland", str(TEGRA))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


class SessionBusHelperTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, True)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.runtime = self.root / "run"
        self.runtime.mkdir()
        self.tool("dbus-send", FAKE_DBUS_SEND)

    def tool(self, name, text):
        tool = self.bin / name
        tool.write_text(text)
        tool.chmod(0o755)
        return tool

    def daemon(self, text):
        daemon = self.bin / "dbus-daemon"
        daemon.write_text(text)
        daemon.chmod(0o755)
        return daemon

    def env(self, path=None, extra=None):
        return {"PATH": path or "%s:/usr/bin:/bin" % self.bin, "XDG_RUNTIME_DIR": str(self.runtime), **(extra or {})}

    def run_helper(self, *command, path=None, extra=None):
        return subprocess.run([str(HELPER), "--", *command], env=self.env(path, extra), capture_output=True,
                              text=True, timeout=30)

    def only_bin(self, *tools):
        for tool in tools:
            (self.bin / tool).symlink_to(shutil.which(tool))
        return str(self.bin)

    def wait_for(self, path):
        for _ in range(200):
            if path.exists():
                return True
            time.sleep(0.02)
        return False

    def test_command_gets_a_bus_at_a_socket_path_not_an_inherited_fd(self):
        daemon = self.daemon(HANDED_OFF_DAEMON)
        result = self.run_helper("sh", "-c", 'bus=${DBUS_SESSION_BUS_ADDRESS#unix:path=}; '
                                 'echo "ADDRESS=$DBUS_SESSION_BUS_ADDRESS"; echo "MODE=$(stat -c %a "${bus%/*}")"; '
                                 '[ -S "$bus" ] && echo LISTENING; exit 7')
        self.assertEqual(7, result.returncode, result.stderr)
        address = re.search(r"^ADDRESS=unix:path=(.*)$", result.stdout, re.M)
        self.assertIsNotNone(address, result.stdout)
        bus = Path(address.group(1))
        self.assertEqual("bus", bus.name)
        self.assertEqual(self.runtime, bus.parent.parent)
        self.assertIn("MODE=700", result.stdout)
        self.assertIn("LISTENING", result.stdout)
        args = (self.bin / "dbus-daemon.args").read_text().split()
        self.assertIn("--session", args)
        self.assertIn("--nofork", args)
        self.assertTrue(self.wait_for(daemon.with_name("dbus-daemon.stopped")))
        self.assertFalse(bus.parent.exists())
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_a_foreign_socket_at_a_predictable_path_is_not_used(self):
        self.daemon(FAILING_DAEMON)
        marker = self.root / "ran"
        helper = subprocess.Popen(["sh", "-c", 'read go; exec "$0" -- "$@"', str(HELPER), "touch", str(marker)],
                                  env=self.env(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True)
        foreign = self.runtime / ("bus.%d" % helper.pid)
        listener = socket.socket(socket.AF_UNIX)
        self.addCleanup(listener.close)
        listener.bind(str(foreign))
        listener.listen(8)
        _, stderr = helper.communicate("go\n", timeout=30)
        self.assertEqual(127, helper.returncode, stderr)
        self.assertIn("session bus did not start", stderr)
        self.assertFalse(marker.exists())
        self.assertEqual([foreign], list(self.runtime.iterdir()))

    def test_command_waits_until_the_bus_accepts_connections(self):
        self.daemon(LATE_LISTENING_DAEMON)
        result = self.run_helper(shutil.which("python3"), "-c", CONNECT)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("CONNECTED", result.stdout)

    def test_a_bus_that_never_answers_is_given_up_within_the_startup_budget(self):
        daemon = self.daemon(HANDED_OFF_DAEMON)
        dbus_send = self.tool("dbus-send", STALLED_DBUS_SEND)
        marker = self.root / "ran"
        started = time.monotonic()
        result = self.run_helper("touch", str(marker))
        self.assertLess(time.monotonic() - started, 8)
        self.assertEqual(127, result.returncode, result.stderr)
        self.assertIn("session bus did not start", result.stderr)
        self.assertFalse(marker.exists())
        timeouts = [int(t) for t in re.findall(r"--reply-timeout=(\d+)", dbus_send.with_name("dbus-send.args").read_text())]
        self.assertTrue(timeouts)
        self.assertTrue(all(0 < t <= 5000 for t in timeouts), timeouts)
        self.assertTrue(self.wait_for(daemon.with_name("dbus-daemon.stopped")))
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_a_bus_reachable_only_through_a_remapped_socket_still_runs_the_command(self):
        self.daemon(REMAPPED_DAEMON)
        self.tool("dbus-send", REMAPPED_DBUS_SEND)
        result = self.run_helper("sh", "-c", 'bus=${DBUS_SESSION_BUS_ADDRESS#unix:path=}; '
                                 '[ -e "$bus" ] || echo NO_LITERAL_ENTRY; exit 5')
        self.assertEqual(5, result.returncode, result.stderr)
        self.assertIn("NO_LITERAL_ENTRY", result.stdout)
        self.assertTrue(list((self.root / "tmp").iterdir()))
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_without_dbus_send_a_listening_socket_is_enough(self):
        (self.bin / "dbus-send").unlink()
        self.daemon(HANDED_OFF_DAEMON)
        path = self.only_bin("sh", "env", "python3", "mktemp", "rm", "rmdir", "sleep")
        result = self.run_helper("sh", "-c", 'echo "ADDRESS=$DBUS_SESSION_BUS_ADDRESS"; exit 4', path=path)
        self.assertEqual(4, result.returncode, result.stderr)
        self.assertIn("ADDRESS=unix:path=%s/bus." % self.runtime, result.stdout)

    def test_stopping_the_tegra_session_lets_the_helper_remove_the_bus(self):
        daemon = self.daemon(HANDED_OFF_DAEMON)
        tegra = load_tegra()
        running = self.root / "running"
        client = subprocess.Popen([str(HELPER), "--", "sh", "-c", 'touch "$0"; exec sleep 30', str(running)],
                                  env=self.env(), start_new_session=True)
        self.addCleanup(tegra.stop, client, True)
        self.assertTrue(self.wait_for(running))
        bus = next(self.runtime.iterdir()) / "bus"
        self.assertTrue(bus.exists())
        started = time.monotonic()
        tegra.stop(client, group=True)
        self.assertLess(time.monotonic() - started, 2)
        self.assertEqual(143, client.returncode)
        self.assertTrue(self.wait_for(daemon.with_name("dbus-daemon.stopped")))
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_a_daemon_that_exits_first_is_not_signalled_after_the_command(self):
        daemon = self.daemon(EARLY_EXITING_DAEMON)
        result = subprocess.run(["bash", "-x", str(HELPER), "--", "sh", "-c",
                                 'pid=$(cat "$0"); while kill -0 "$pid" 2>/dev/null; do sleep 0.02; done; exit 6',
                                 str(daemon.with_name("dbus-daemon.pid"))],
                                env=self.env(), capture_output=True, text=True, timeout=30)
        self.assertEqual(6, result.returncode, result.stderr)
        pid = daemon.with_name("dbus-daemon.pid").read_text()
        self.assertIn("jobs -pr", result.stderr)
        self.assertNotRegex(result.stderr, r"(?m)^\++ kill %s$" % pid)
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_tegra_starts_the_helper_in_its_own_group_and_stops_that_group(self):
        text = TEGRA.read_text()
        self.assertRegex(text, r"droiddeck-session-bus'\)\), '--', session, \*arguments\],\s*env=env, start_new_session=True\)")
        self.assertIn("stop(client, group=True)", text)
        self.assertIn("stop(server)\n", text)

    def test_bus_that_does_not_start_stops_before_the_command(self):
        self.daemon(FAILING_DAEMON)
        marker = self.root / "ran"
        result = self.run_helper("touch", str(marker))
        self.assertEqual(127, result.returncode)
        self.assertIn("session bus did not start", result.stderr)
        self.assertFalse(marker.exists())
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_without_dbus_daemon_the_command_runs_without_a_bus(self):
        path = self.only_bin("sh", "env")
        stale = "unix:path=%s" % (self.runtime / "stale-bus")
        result = self.run_helper("sh", "-c", 'echo "ADDRESS=${DBUS_SESSION_BUS_ADDRESS-none}"; exit 3', path=path,
                                 extra={"DBUS_SESSION_BUS_ADDRESS": stale})
        self.assertEqual(3, result.returncode, result.stderr)
        self.assertIn("ADDRESS=none", result.stdout)
        self.assertNotIn(stale, result.stdout)

    def test_session_bus_callers_do_not_use_the_print_address_pipe(self):
        for caller in CALLERS:
            text = caller.read_text()
            self.assertNotIn("dbus-run-session", text, caller)
            self.assertIn("droiddeck-session-bus", text, caller)

    def test_steam_bus_starts_after_the_handoff_list_is_exported(self):
        # A bus started before it, and the services it activates, are counted by Android.
        text = SESSION.read_text()
        self.assertNotRegex(text, r"(?m)^\s*exec dbus-run-session")
        self.assertLess(text.index("export DD_HANDOFF=${DD_HANDOFF-"),
                        text.index('dd_spawn dbus-daemon --session --address="unix:path=$_dd_bus"'))

    def test_each_steam_launch_has_a_bus_socket_of_its_own(self):
        # A new session may start while the last one's bus is still ending.
        self.assertRegex(SESSION.read_text(), r"(?m)^    _dd_bus=.*/bus-[$][$]$")

    def test_helper_is_handed_off_and_other_daemons_still_are(self):
        handoff = re.search(r"DD_HANDOFF=\$\{DD_HANDOFF-([^}]*)\}", SESSION.read_text()).group(1).split(":")
        self.assertIn("droiddeck-session-bus", handoff)
        self.assertIn("dbus-daemon+--nofork", handoff)


if __name__ == "__main__":
    unittest.main()
