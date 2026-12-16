import re
import shutil
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

LINUXFS = Path(__file__).resolve().parents[1] / "linuxfs"
SESSION = LINUXFS / "overlay/usr/local/bin/droiddeck-session"
HELPER = LINUXFS / "overlay/usr/local/bin/droiddeck-session-bus"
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

FAILING_DAEMON = """#!/bin/sh
exit 1
"""


class SessionBusHelperTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, True)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.runtime = self.root / "run"
        self.runtime.mkdir()

    def daemon(self, text):
        daemon = self.bin / "dbus-daemon"
        daemon.write_text(text)
        daemon.chmod(0o755)
        return daemon

    def run_helper(self, *command, path=None):
        env = {"PATH": path or "%s:/usr/bin:/bin" % self.bin, "XDG_RUNTIME_DIR": str(self.runtime)}
        return subprocess.run([str(HELPER), "--", *command], env=env, capture_output=True, text=True, timeout=30)

    def wait_for(self, path):
        for _ in range(200):
            if path.exists():
                return True
            time.sleep(0.02)
        return False

    def test_command_gets_a_bus_at_a_socket_path_not_an_inherited_fd(self):
        daemon = self.daemon(HANDED_OFF_DAEMON)
        result = self.run_helper("sh", "-c", 'echo "ADDRESS=$DBUS_SESSION_BUS_ADDRESS"; '
                                 '[ -S "${DBUS_SESSION_BUS_ADDRESS#unix:path=}" ] && echo LISTENING; exit 7')
        self.assertEqual(7, result.returncode, result.stderr)
        address = re.search(r"^ADDRESS=unix:path=(.*)$", result.stdout, re.M)
        self.assertIsNotNone(address, result.stdout)
        self.assertEqual(self.runtime, Path(address.group(1)).parent)
        self.assertIn("LISTENING", result.stdout)
        args = (self.bin / "dbus-daemon.args").read_text().split()
        self.assertIn("--session", args)
        self.assertIn("--nofork", args)
        self.assertTrue(self.wait_for(daemon.with_name("dbus-daemon.stopped")))
        self.assertFalse(Path(address.group(1)).exists())

    def test_bus_that_does_not_start_stops_before_the_command(self):
        self.daemon(FAILING_DAEMON)
        marker = self.root / "ran"
        result = self.run_helper("touch", str(marker))
        self.assertEqual(127, result.returncode)
        self.assertIn("session bus did not start", result.stderr)
        self.assertFalse(marker.exists())
        self.assertEqual([], list(self.runtime.iterdir()))

    def test_without_dbus_daemon_the_command_runs_without_a_bus(self):
        for tool in ("sh", "env"):
            (self.bin / tool).symlink_to(shutil.which(tool))
        result = self.run_helper("sh", "-c", 'echo "ADDRESS=${DBUS_SESSION_BUS_ADDRESS-none}"; exit 3', path=str(self.bin))
        self.assertEqual(3, result.returncode, result.stderr)
        self.assertIn("ADDRESS=none", result.stdout)

    def test_session_bus_callers_do_not_use_the_print_address_pipe(self):
        for caller in CALLERS:
            text = caller.read_text()
            self.assertNotIn("dbus-run-session", text, caller)
            self.assertIn("droiddeck-session-bus", text, caller)

    def test_helper_is_handed_off_and_other_daemons_still_are(self):
        handoff = re.search(r"DD_HANDOFF=\$\{DD_HANDOFF-([^}]*)\}", SESSION.read_text()).group(1).split(":")
        self.assertIn("droiddeck-session-bus", handoff)
        self.assertIn("dbus-daemon+--nofork", handoff)


if __name__ == "__main__":
    unittest.main()
