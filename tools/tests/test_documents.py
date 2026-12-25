import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

try:
    import gi
    gi.require_version("Gio", "2.0")
    from gi.repository import Gio, GLib
except ImportError:
    Gio = GLib = None

SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-documents"
NAME = "org.freedesktop.portal.Documents"
PATH = "/org/freedesktop/portal/documents"
REUSE_EXISTING = 1
PERSISTENT = 2
AS_NEEDED_BY_APP = 4
DIRECTORY = 8


@unittest.skipUnless(Gio and os.environ.get("DBUS_SESSION_BUS_ADDRESS"), "requires dbus-run-session and PyGObject")
class DocumentStoreTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.dir = Path(self.directory.name)
        self.file = self.dir / "picked.iso"
        self.file.write_text("data")
        self.proc = self.dir / "proc"
        self.sandbox = self.dir / "sandbox"
        (self.proc / "1234").mkdir(parents=True)
        (self.sandbox / self.dir.relative_to("/")).mkdir(parents=True)
        (self.sandbox / ".flatpak-info").write_text("[Application]\nname=org.example.App\n")
        (self.proc / "1234/root").symlink_to(self.sandbox)
        self.visible = self.share(self.file)
        self.saves = self.dir / "saves"
        self.saves.mkdir()
        (self.sandbox / self.saves.relative_to("/")).symlink_to(self.saves)
        self.bus = Gio.DBusConnection.new_for_address_sync(
            os.environ["DBUS_SESSION_BUS_ADDRESS"],
            Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
            None, None)
        self.alias = self.dir / "alias"
        self.shared = self.dir / "shared"
        self.alias.mkdir()
        (self.alias / "game.iso").write_text("data")
        self.share(self.alias / "game.iso", self.shared / "game.iso")
        (self.alias / "inside.iso").write_text("data")
        self.share(self.alias / "inside.iso")
        (self.alias / "private.iso").write_text("data")
        (self.dir / "rootfs").mkdir()
        self.share(self.alias / "private.iso", self.dir / "rootfs/alias/private.iso")
        env = dict(os.environ, DDNATV_ROOT=str(self.dir / "rootfs"),
                   DDNATV_BINDS="%s:%s|%s/rootfs/alias:%s" % (self.shared, self.alias, self.dir, self.alias))
        self.process = self.launch(env)
        self.session = self.dir / "session"
        (self.session / self.dir.relative_to("/")).mkdir(parents=True)
        (self.dir / "hidden.iso").write_text("data")
        os.link(self.dir / "hidden.iso", self.session / self.dir.relative_to("/") / "hidden.iso")
        (self.session / ".flatpak-info").write_text("[Application]\nname=org.example.App\n")
        for pid in (self.process.pid, 99):
            (self.proc / str(pid)).mkdir()
            (self.proc / str(pid) / "root").symlink_to(self.session)
        deadline = time.monotonic() + 10
        while not self.owned():
            self.assertIsNone(self.process.poll())
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.05)

    def launch(self, env):
        return subprocess.Popen(["/usr/bin/python3", str(SCRIPT), str(self.proc)], stdout=subprocess.DEVNULL, env=env)

    def share(self, source, name=None):
        seen = self.sandbox / (name or source).relative_to("/")
        seen.parent.mkdir(parents=True, exist_ok=True)
        os.link(source, seen)
        return seen

    def tearDown(self):
        self.process.terminate()
        self.process.wait(timeout=5)
        self.bus.close_sync(None)
        self.directory.cleanup()

    def owned(self, name=NAME):
        reply = self.bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                                   "NameHasOwner", GLib.Variant("(s)", (name,)), None,
                                   Gio.DBusCallFlags.NONE, -1, None)
        return reply.unpack()[0]

    def call(self, method, signature, args, paths=()):
        fds = Gio.UnixFDList.new()
        opened = [os.open(p, os.O_PATH | os.O_CLOEXEC) for p in paths]
        try:
            for fd in opened:
                fds.append(fd)
            reply, _ = self.bus.call_with_unix_fd_list_sync(
                NAME, PATH, NAME, method, GLib.Variant(signature, args), None, Gio.DBusCallFlags.NONE, -1,
                fds, None)
            return reply.unpack()
        finally:
            for fd in opened:
                os.close(fd)

    def error_of(self, *args, **kwargs):
        with self.assertRaises(GLib.Error) as caught:
            self.call(*args, **kwargs)
        return Gio.DBusError.get_remote_error(caught.exception)

    def test_a_picked_file_is_handed_back_in_place(self):
        got = self.call("AddFull", "(ahusas)", ([0], REUSE_EXISTING | PERSISTENT | AS_NEEDED_BY_APP, "org.example.App",
                                                ["read", "write"]), [self.file])
        self.assertEqual(([""], {}), got)

    def test_a_saved_file_name_is_handed_back_in_place(self):
        got = self.call("AddNamedFull", "(hayusas)", (0, b"new.txt\0", AS_NEEDED_BY_APP, "org.example.App", ["read"]),
                        [self.saves])
        self.assertEqual(("", {}), got)

    def test_a_picked_folder_needs_the_directory_flag(self):
        flags = REUSE_EXISTING | AS_NEEDED_BY_APP
        self.assertEqual(([""], {}), self.call("AddFull", "(ahusas)", ([0], flags | DIRECTORY, "", []), [self.dir]))
        self.assertEqual("org.freedesktop.portal.Error.InvalidArgument",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "", []), [self.dir]))
        self.assertEqual("org.freedesktop.portal.Error.InvalidArgument",
                         self.error_of("AddFull", "(ahusas)", ([0], flags | DIRECTORY, "", []), [self.file]))

    def test_a_file_the_application_cannot_reach_is_refused(self):
        flags = REUSE_EXISTING | PERSISTENT | AS_NEEDED_BY_APP
        hidden = self.dir / "hidden.iso"
        self.assertTrue((self.proc / "99/root" / hidden.relative_to("/")).exists())
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]), [hidden]))
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.Other", ["read"]), [self.file]))
        self.assertEqual(([""], {}), self.call("AddFull", "(ahusas)", ([0], flags, "", ["read"]), [hidden]))

    def test_a_file_seen_through_a_bound_folder_is_found_under_its_host_name(self):
        flags = REUSE_EXISTING | PERSISTENT | AS_NEEDED_BY_APP
        self.assertEqual(([""], {}), self.call("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]),
                                               [self.alias / "game.iso"]))
        self.assertEqual(([""], {}), self.call("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]),
                                               [self.alias / "inside.iso"]))
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]),
                                       [self.alias / "private.iso"]))
        (self.sandbox / self.shared.relative_to("/") / "game.iso").unlink()
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]),
                                       [self.alias / "game.iso"]))

    def test_a_file_inside_the_root_filesystem_is_judged_by_its_own_name(self):
        flags = REUSE_EXISTING | PERSISTENT | AS_NEEDED_BY_APP
        home = self.dir / "rootfs/home.iso"
        home.write_text("data")
        self.share(home)
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]), [home]))
        os.link(home, self.sandbox / "home.iso")
        self.assertEqual(([""], {}), self.call("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]), [home]))

    def test_a_different_file_at_the_same_name_is_refused(self):
        flags = REUSE_EXISTING | PERSISTENT | AS_NEEDED_BY_APP
        other = self.dir / "other.iso"
        other.write_text("data")
        (self.sandbox / other.relative_to("/")).write_text("data")
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]), [other]))

    @unittest.skipIf(os.getuid() == 0, "root reads every file")
    def test_a_location_the_application_cannot_use_as_asked_is_refused(self):
        flags = REUSE_EXISTING | PERSISTENT | AS_NEEDED_BY_APP
        self.visible.chmod(0)
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], flags, "org.example.App", ["read"]), [self.file]))
        self.saves.chmod(0o500)
        try:
            self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                             self.error_of("AddNamedFull", "(hayusas)",
                                           (0, b"new.txt\0", AS_NEEDED_BY_APP, "org.example.App", ["read", "write"]),
                                           [self.saves]))
        finally:
            self.saves.chmod(0o700)

    def test_documents_that_would_need_the_store_mount_are_refused(self):
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("AddFull", "(ahusas)", ([0], REUSE_EXISTING, "", []), [self.file]))
        self.assertEqual("org.freedesktop.portal.Error.NotAllowed",
                         self.error_of("Add", "(hbb)", (0, True, False), [self.file]))
        self.assertEqual("org.freedesktop.portal.Error.Failed", self.error_of("GetMountPoint", "()", ()))

    def test_a_missing_descriptor_is_refused(self):
        self.assertEqual("org.freedesktop.portal.Error.InvalidArgument",
                         self.error_of("AddFull", "(ahusas)", ([3], AS_NEEDED_BY_APP, "", []), [self.file]))

    def test_no_documents_are_listed(self):
        self.assertEqual(("",), self.call("Lookup", "(ay)", (str(self.file).encode() + b"\0",)))
        self.assertEqual(({},), self.call("List", "(s)", ("org.example.App",)))
        version = self.bus.call_sync(NAME, PATH, "org.freedesktop.DBus.Properties", "Get",
                                     GLib.Variant("(ss)", (NAME, "version")), None, Gio.DBusCallFlags.NONE, -1, None)
        self.assertEqual(5, version.unpack()[0])


class HostedByTheAgentTest(DocumentStoreTest):

    def launch(self, env):
        self.agent = self.dir / "agent"
        self.host("droiddeck-documents", str(self.proc))
        return subprocess.Popen(["/usr/bin/python3", str(SCRIPT.with_name("droiddeck-agent")), "--no-focus"],
                                env=dict(env, DD_LAUNCH_DIR=str(self.dir), DBUS_SYSTEM_BUS_ADDRESS=env["DBUS_SESSION_BUS_ADDRESS"]),
                                stdout=subprocess.DEVNULL)

    def request(self, name, **request):
        (self.agent / "req").mkdir(parents=True, exist_ok=True)
        (self.agent / "req/new.tmp").write_text(json.dumps(request))
        (self.agent / "req/new.tmp").replace(self.agent / "req" / (name + ".json"))

    def host(self, program, *argv):
        self.request(program, kind="host", program=program, argv=argv)

    def wait_until(self, condition):
        deadline = time.monotonic() + 10
        while not condition():
            self.assertIsNone(self.process.poll())
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.02)

    def assert_agent_answers(self):
        answer = self.agent / "resp/ping.json"
        answer.unlink(missing_ok=True)
        self.request("ping", kind="ping")
        self.wait_until(answer.exists)

    def test_a_blocked_answer_holds_up_neither_the_agent_nor_login1(self):
        self.host("droiddeck-login1")
        self.wait_until(lambda: self.owned("org.freedesktop.login1"))
        (self.proc / "77/root").mkdir(parents=True)
        stuck = self.proc / "77/root/.flatpak-info"
        os.mkfifo(stuck)
        fds = Gio.UnixFDList.new()
        fds.append(os.open(self.file, os.O_PATH | os.O_CLOEXEC))
        message = Gio.DBusMessage.new_method_call(NAME, PATH, NAME, "AddFull")
        message.set_unix_fd_list(fds)
        message.set_body(GLib.Variant("(ahusas)", ([0], AS_NEEDED_BY_APP, "org.example.App", ["read"])))
        self.bus.send_message(message, Gio.DBusSendMessageFlags.NONE)
        self.bus.flush_sync(None)
        writer = []

        def reading():
            try:
                writer.append(os.open(stuck, os.O_WRONLY | os.O_NONBLOCK))
            except OSError:
                return False
            return True
        self.wait_until(reading)
        try:
            for _ in range(5):
                started = time.monotonic()
                can = self.bus.call_sync("org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager",
                                         "CanSuspend", None, None, Gio.DBusCallFlags.NONE, 3000, None).unpack()
                self.assertTrue(can)
                self.assertLess(time.monotonic() - started, 1)
            self.assert_agent_answers()
            with self.assertRaises(GLib.Error):
                self.bus.call_sync(NAME, PATH, NAME, "Lookup", GLib.Variant("(ay)", (b"/x\0",)), None,
                                   Gio.DBusCallFlags.NONE, 200, None)
        finally:
            os.close(writer[0])
        self.assertEqual(("",), self.call("Lookup", "(ay)", (b"/x\0",)))

    def test_a_second_store_leaves_the_first_one_and_the_agent_running(self):
        second = subprocess.run(["/usr/bin/python3", str(SCRIPT)], timeout=10)
        self.assertEqual(second.returncode, 1)
        self.assertTrue(self.owned())
        self.assert_agent_answers()


@unittest.skipUnless(Gio and shutil.which("dbus-daemon"), "requires dbus-daemon and PyGObject")
class BusEndsTest(unittest.TestCase):

    def test_the_agent_outlives_the_session_bus(self):
        self.lose_the_bus("droiddeck-documents", NAME)

    def test_the_agent_outlives_the_system_bus(self):
        self.lose_the_bus("droiddeck-login1", "org.freedesktop.login1")

    def lose_the_bus(self, program, name):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bus = subprocess.Popen(["dbus-daemon", "--session", "--nofork", "--address=unix:path=%s/bus" % root],
                                   stdout=subprocess.DEVNULL)
            self.addCleanup(bus.wait)
            self.addCleanup(bus.kill)
            (root / "agent/req").mkdir(parents=True)
            (root / "agent/req/host.json").write_text(json.dumps({"kind": "host", "program": program, "argv": []}))
            deadline = time.monotonic() + 10
            while not (root / "bus").exists():
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.02)
            with (root / "log").open("w") as log:
                agent = subprocess.Popen(["/usr/bin/python3", str(SCRIPT.with_name("droiddeck-agent")), "--no-focus"], stdout=log,
                                         stderr=log, env=dict(os.environ, DD_LAUNCH_DIR=directory,
                                                              DBUS_SYSTEM_BUS_ADDRESS="unix:path=%s/bus" % root,
                                                              DBUS_SESSION_BUS_ADDRESS="unix:path=%s/bus" % root))
            self.addCleanup(agent.wait)
            self.addCleanup(agent.kill)
            client = Gio.DBusConnection.new_for_address_sync(
                "unix:path=%s/bus" % root,
                Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
            while not client.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "NameHasOwner",
                                       GLib.Variant("(s)", (name,)), None, Gio.DBusCallFlags.NONE, -1, None).unpack()[0]:
                self.assertLess(time.monotonic(), deadline, (root / "log").read_text())
                time.sleep(0.02)
            bus.kill()
            while program + " ended" not in (root / "log").read_text():
                self.assertIsNone(agent.poll())
                self.assertLess(time.monotonic(), deadline, (root / "log").read_text())
                time.sleep(0.02)
            # A signal raised in the helper's thread is handled when the main thread wakes, which can take two seconds.
            time.sleep(2.5)
            self.assertIsNone(agent.poll())


if __name__ == "__main__":
    unittest.main()
