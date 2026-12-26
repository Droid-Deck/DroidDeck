import json
import os
from pathlib import Path
import resource
import runpy
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest import mock

from tools.tests.test_usr2_preload import runner

BWRAP = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-bwrap"
HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROBE = r"""
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
  printf("env\t%s\n", getenv("DROIDDECK_FDS") ? "set" : "-");
  for (int i = 1; i < argc; i++) {
    int fd = atoi(argv[i]);
    char buf[64];
    int flags = fcntl(fd, F_GETFD);
    ssize_t n = flags < 0 ? -1 : read(fd, buf, sizeof(buf) - 1);
    buf[n > 0 ? n : 0] = 0;
    printf("%d\t%s\t%s\n", fd, n > 0 ? buf : "-", flags < 0 ? "closed" : flags & FD_CLOEXEC ? "cloexec" : "kept");
  }
  return 0;
}
"""


def pipe_holding(data):
    read, write = os.pipe()
    os.write(write, data)
    os.close(write)
    return read


def serve(listener, fds, targets):
    conn, _ = listener.accept()
    with conn, listener:
        conn.sendmsg([",".join(map(str, targets)).encode()],
                     [(socket.SOL_SOCKET, socket.SCM_RIGHTS, struct.pack("%di" % len(fds), *fds))])


class FakeApp:
    def __init__(self, test, launch):
        self.name = "droiddeck-test-" + secrets.token_hex(8)
        self.listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.listener.bind("\0" + self.name)
        self.listener.listen(1)
        self.launch = launch
        self.request = None
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()
        test.addCleanup(self.listener.close)

    def run(self):
        conn, _ = self.listener.accept()
        with conn:
            head = conn.recv(5, socket.MSG_WAITALL)
            body = conn.recv(struct.unpack(">I", head[1:])[0], socket.MSG_WAITALL)
            self.request = json.loads(body)
            output, status = self.launch(self.request)
            for kind, payload in ((b"O", output), (b"X", str(status).encode())):
                conn.sendall(kind + struct.pack(">I", len(payload)) + payload)


def fetch(name):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
        conn.connect("\0" + name)
        text, fds, _, _ = socket.recv_fds(conn, 1024, 16)
    try:
        return text.decode(), [os.read(fd, 64) for fd in fds]
    finally:
        for fd in fds:
            os.close(fd)


class BwrapForwardsFdsTest(unittest.TestCase):
    def run_shim(self, launch, extra, pass_fds, user=None, deck_session=None):
        app = FakeApp(self, launch)
        env = {k: v for k, v in os.environ.items() if not k.startswith("DDNATV_")}
        if user:
            env["DDNATV_USER"] = user
        env.pop("DD_STEAM_DECK_SESSION", None)
        if deck_session:
            env["DD_STEAM_DECK_SESSION"] = deck_session
        env["DROIDDECK_BWRAP_SOCKET"] = app.name
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        out = subprocess.run([sys.executable, str(BWRAP), "--bind", work.name, "/mnt/elsewhere", *extra, "--",
                              "/nonexistent/program"], env=env, pass_fds=pass_fds, capture_output=True, timeout=30)
        self.assertEqual(0, out.returncode, out.stderr)
        return app.request, out.stdout

    def test_inherited_fds_are_offered_to_the_sandboxed_program(self):
        forwarded = pipe_holding(b"dbus peer")
        sync = pipe_holding(b"sync")
        self.addCleanup(os.close, forwarded)
        self.addCleanup(os.close, sync)
        got = {}

        def launch(request):
            got.update(zip(("targets", "data"), fetch(request["env"]["DROIDDECK_FDS"])))
            return b"", 0

        request, _ = self.run_shim(launch, ["--sync-fd", str(sync)], (forwarded, sync))
        self.assertEqual(str(forwarded), got["targets"])
        self.assertEqual([b"dbus peer"], got["data"])

    def test_the_offer_is_taken_once(self):
        forwarded = pipe_holding(b"once")
        self.addCleanup(os.close, forwarded)
        second = []

        def launch(request):
            fetch(request["env"]["DROIDDECK_FDS"])
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
                try:
                    conn.connect("\0" + request["env"]["DROIDDECK_FDS"])
                    second.append("connected")
                except OSError:
                    second.append("refused")
            return b"", 0

        self.run_shim(launch, [], (forwarded,))
        self.assertEqual(["refused"], second)

    def test_more_descriptors_than_can_be_passed_stop_the_launch(self):
        fds = [pipe_holding(b"x") for _ in range(254)]
        for fd in fds:
            self.addCleanup(os.close, fd)
        app = FakeApp(self, lambda request: (b"", 0))
        env = {k: v for k, v in os.environ.items() if not k.startswith("DDNATV_")}
        env["DROIDDECK_BWRAP_SOCKET"] = app.name
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        out = subprocess.run([sys.executable, str(BWRAP), "--bind", work.name, "/mnt/elsewhere", "--",
                              "/nonexistent/program"], env=env, pass_fds=fds, capture_output=True, timeout=30)
        self.assertNotEqual(0, out.returncode)
        self.assertIn(b"Too many inherited file descriptors", out.stderr)
        self.assertIsNone(app.request)

    def test_nothing_is_offered_without_inherited_fds(self):
        request, _ = self.run_shim(lambda request: (b"", 0), [], ())
        self.assertNotIn("DROIDDECK_FDS", request["env"])

    def test_the_sandbox_runs_as_the_session_user(self):
        for extra in ([], ["--clearenv"], ["--setenv", "DDNATV_USER", "root"], ["--unsetenv", "DDNATV_USER"]):
            with self.subTest(extra=extra):
                request, _ = self.run_shim(lambda request: (b"", 0), extra, (), user="app")
                self.assertEqual("app", request["env"]["DDNATV_USER"])

    def test_a_root_session_starts_the_sandbox_as_root(self):
        for extra in ([], ["--setenv", "DDNATV_USER", "app"]):
            with self.subTest(extra=extra):
                request, _ = self.run_shim(lambda request: (b"", 0), extra, ())
                self.assertNotIn("DDNATV_USER", request["env"])

    def test_sandbox_mount_selection_is_separate_from_the_child_environment(self):
        key = "DD_STEAM_DECK_SESSION"
        for caller in (None, "current"):
            for extra in ([], ["--clearenv"], ["--setenv", key, "other"], ["--unsetenv", key]):
                with self.subTest(caller=caller, extra=extra):
                    request, _ = self.run_shim(lambda request: (b"", 0), extra, (), deck_session=caller)
                    self.assertEqual(caller, request.get("deckSession"))
                    self.assertNotIn(key, request["env"])

    def test_no_remap_respects_cleared_session_for_regular_programs(self):
        key = "DD_STEAM_DECK_SESSION"
        for extra in (["--clearenv"], ["--unsetenv", key], ["--setenv", key, "other"]):
            with self.subTest(extra=extra):
                out = subprocess.run([sys.executable, str(BWRAP), *extra, "--", "/usr/bin/env"],
                                     env={key: "current"}, check=True, capture_output=True, timeout=10)
                self.assertNotIn(key + "=", out.stdout.decode())

    def test_root_exception_executes_the_checked_path_without_a_second_path_search(self):
        key = "DD_STEAM_DECK_SESSION"
        shim = runpy.run_path(str(BWRAP))
        root = str(BWRAP.with_name("droiddeck-root"))
        with mock.patch.dict(os.environ, {key: "current"}), mock.patch("shutil.which", return_value=root), \
                mock.patch("os.execvpe") as execute:
            shim["run_here"](shim["parse"](["--clearenv", "--", "droiddeck-root", "/bin/true"]))
        self.assertEqual(root, execute.call_args.args[0])
        self.assertEqual("current", execute.call_args.args[2][key])

    def test_no_remap_preserves_only_the_callers_deck_session_for_root(self):
        key = "DD_STEAM_DECK_SESSION"
        tools = tempfile.TemporaryDirectory()
        self.addCleanup(tools.cleanup)
        shim = Path(shutil.copy(BWRAP, tools.name))
        root = Path(shutil.copy(BWRAP.with_name("droiddeck-root"), tools.name))
        root.chmod(0o755)
        other = Path(tools.name) / "other"
        other.mkdir()
        (other / root.name).symlink_to("/usr/bin/env")
        out = subprocess.run([sys.executable, str(shim), "--clearenv", "--setenv", "PATH", str(other),
                              "--", root.name], env={key: "current"}, check=True, capture_output=True, timeout=10)
        self.assertNotIn(key + "=", out.stdout.decode())
        for caller in (None, "current"):
            for extra in ([], ["--clearenv"], ["--setenv", key, "other"], ["--unsetenv", key]):
                with self.subTest(caller=caller, extra=extra):
                    app = FakeApp(self, lambda request: (b"", 0))
                    env = {key: caller} if caller else {}
                    out = subprocess.run(
                        [sys.executable, str(shim), *extra, "--setenv", "DROIDDECK_ROOT_SOCKET", app.name,
                         "--setenv", "PATH", tools.name, "--", root.name if extra else str(root), "/bin/true"],
                        env=env, capture_output=True, timeout=10)
                    self.assertEqual(0, out.returncode, out.stderr)
                    self.assertEqual(caller, app.request["env"].get(key))


class NativeHookAdoptsFdsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "probe.c").write_text(PROBE)
        subprocess.run([cls.cc, "-O1", "-o", str(tmp / "probe"), str(tmp / "probe.c")], check=True)
        cls.probe_path = tmp / "probe"

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def offer(self, fds, targets):
        name = "droiddeck-test-" + secrets.token_hex(8)
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        listener.bind("\0" + name)
        listener.listen(1)
        listener.settimeout(60)
        threading.Thread(target=serve, args=(listener, fds, targets), daemon=True).start()
        self.addCleanup(listener.close)
        return name

    def run_probe(self, name, *wanted, fd_limit=None):
        hook_env = {"DROIDDECK_FDS": name, "LD_PRELOAD": str(self.hook)}
        env = {k: v for k, v in os.environ.items() if k != "LD_PRELOAD" and not k.startswith("DDNATV_")}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        limit = (lambda: resource.setrlimit(resource.RLIMIT_NOFILE, (fd_limit, fd_limit))) if fd_limit else None
        out = subprocess.run(cmd + [str(self.probe_path), *map(str, wanted)], env=env, capture_output=True,
                             text=True, timeout=120, preexec_fn=limit)
        self.assertEqual(0, out.returncode, out.stderr)
        return {line.split("\t")[0]: line.split("\t")[1:] for line in out.stdout.splitlines()}

    def held(self, *data):
        fds = [pipe_holding(d) for d in data]
        for fd in fds:
            self.addCleanup(os.close, fd)
        return fds

    def test_forwarded_fds_land_on_their_numbers_and_stay_inheritable(self):
        fds = self.held(b"peer", b"sync")
        got = self.run_probe(self.offer(fds, [22, 5]), 22, 5)
        self.assertEqual(["peer", "kept"], got["22"])
        self.assertEqual(["sync", "kept"], got["5"])
        self.assertEqual(["-"], got["env"])

    def test_targets_that_overlap_the_received_numbers_are_not_mixed_up(self):
        fds = self.held(b"first", b"second")
        got = self.run_probe(self.offer(fds, [4, 3]), 4, 3)
        self.assertEqual("first", got["4"][0])
        self.assertEqual("second", got["3"][0])

    def test_a_target_at_the_descriptor_limit_is_installed(self):
        fds = self.held(b"edge")
        got = self.run_probe(self.offer(fds, [255]), 255, fd_limit=256)
        self.assertEqual(["edge", "kept"], got["255"])

    def test_a_missing_offer_changes_nothing(self):
        got = self.run_probe("droiddeck-test-gone-" + secrets.token_hex(4), 22)
        self.assertEqual(["-", "closed"], got["22"])
        self.assertEqual(["-"], got["env"])


if __name__ == "__main__":
    unittest.main()
