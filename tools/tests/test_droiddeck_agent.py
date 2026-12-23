import base64
import hashlib
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import tracemalloc

SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-agent"
loader = importlib.machinery.SourceFileLoader("droiddeck_agent", str(SCRIPT))
spec = importlib.util.spec_from_loader(loader.name, loader)
agent = importlib.util.module_from_spec(spec)
loader.exec_module(agent)


class FakeDevTools(threading.Thread):

    def __init__(self, answer):
        super().__init__(daemon=True)
        self.answer = answer
        self.server = socket.socket()
        self.server.bind(("127.0.0.1", 0))
        self.server.listen(4)
        self.port = self.server.getsockname()[1]
        self.seen = []

    def run(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.serve, args=(conn,), daemon=True).start()

    def serve(self, conn):
        head = b""
        while b"\r\n\r\n" not in head:
            head += conn.recv(4096)
        request = head.decode()
        if request.startswith("GET /json"):
            body = json.dumps([{"title": "SharedJSContext", "url": "https://steamloopback.host/", "type": "page",
                                "webSocketDebuggerUrl": "ws://127.0.0.1:%d/devtools/page/1" % self.port}]).encode()
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            conn.close()
            return
        key = [l.split(":", 1)[1].strip() for l in request.split("\r\n") if l.lower().startswith("sec-websocket-key")][0]
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        conn.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                      "Sec-WebSocket-Accept: %s\r\n\r\n" % accept).encode())
        b0, b1 = conn.recv(2)
        n = b1 & 0x7F
        if n == 126:
            n = struct.unpack(">H", conn.recv(2))[0]
        mask = conn.recv(4)
        data = b""
        while len(data) < n:
            data += conn.recv(n - len(data))
        message = json.loads(bytes(b ^ mask[i % 4] for i, b in enumerate(data)))
        self.seen.append(message)
        for reply in ({"method": "Runtime.consoleAPICalled", "params": {}}, dict(self.answer, id=message["id"])):
            payload = json.dumps(reply).encode()
            header = bytes([0x81, 126]) + struct.pack(">H", len(payload)) if len(payload) > 125 else bytes([0x81, len(payload)])
            conn.sendall(header + payload)
        time.sleep(0.2)
        conn.close()


class FakeSteamClient(threading.Thread):

    def __init__(self, showing):
        super().__init__(daemon=True)
        self.showing = showing
        self.server = socket.socket()
        self.server.bind(("127.0.0.1", 0))
        self.server.listen(4)
        self.port = self.server.getsockname()[1]
        self.seen = []
        self.conn = None
        self.lock = threading.Lock()

    def run(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.serve, args=(conn,), daemon=True).start()

    def send(self, conn, message):
        payload = json.dumps(message).encode()
        header = bytes([0x81, 126]) + struct.pack(">H", len(payload)) if len(payload) > 125 else bytes([0x81, len(payload)])
        with self.lock:
            conn.sendall(header + payload)

    def push(self, payload, name=None):
        self.send(self.conn, {"method": "Runtime.bindingCalled",
                              "params": {"name": name or agent.KEYBOARD_BINDING, "payload": payload}})

    def drop(self):
        self.conn.shutdown(socket.SHUT_RDWR)
        self.conn.close()

    def serve(self, conn):
        stream = conn.makefile("rb")
        head = b""
        while not head.endswith(b"\r\n\r\n"):
            head += stream.read(1)
        request = head.decode()
        if request.startswith("GET /json"):
            body = json.dumps([{"title": "Steam Big Picture Mode", "url": "https://steamloopback.host/routes/",
                                "webSocketDebuggerUrl": "ws://127.0.0.1:%d/devtools/page/2" % self.port},
                               {"title": "SharedJSContext", "url": "https://steamloopback.host/",
                                "webSocketDebuggerUrl": "ws://127.0.0.1:%d/devtools/page/1" % self.port}]).encode()
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            conn.close()
            return
        key = [l.split(":", 1)[1].strip() for l in request.split("\r\n") if l.lower().startswith("sec-websocket-key")][0]
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        conn.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                      "Sec-WebSocket-Accept: %s\r\n\r\n" % accept).encode())
        self.conn = conn
        try:
            while True:
                b0, b1 = stream.read(2)
                n = b1 & 0x7F
                if n == 126:
                    n = struct.unpack(">H", stream.read(2))[0]
                elif n == 127:
                    n = struct.unpack(">Q", stream.read(8))[0]
                mask = stream.read(4)
                data = stream.read(n)
                message = json.loads(bytes(b ^ mask[i % 4] for i, b in enumerate(data)))
                self.seen.append(message)
                self.push("true", name="unrelated")
                result = {"result": {"type": "boolean", "value": self.showing}} if message["method"] == "Runtime.evaluate" else {}
                self.send(conn, {"id": message["id"], "result": result})
        except (OSError, ValueError):
            conn.close()


def _has_signal(num):
    try:
        signal.getsignal(num)
        return True
    except (OSError, ValueError):
        return False


class AgentTest(unittest.TestCase):
    def setUp(self):
        if _has_signal(36):
            self.addCleanup(signal.signal, 36, signal.getsignal(36))
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.dir = Path(self.temp.name)
        (self.dir / "resp").mkdir()

    def ask(self, request):
        path = self.dir / "req.json"
        path.write_text(json.dumps(request))
        agent.answer(self.dir, path)
        self.assertFalse(path.exists(), "the request file is consumed")
        return json.loads((self.dir / "resp" / "req.json").read_text())

    def vr_helper(self, body):
        helper = self.dir / "droiddeck-steamvr"
        helper.write_text("#!/bin/sh\n" + body)
        old = os.environ.get("DROIDDECK_VR_HELPER")
        os.environ["DROIDDECK_VR_HELPER"] = str(helper)
        self.addCleanup(lambda: os.environ.pop("DROIDDECK_VR_HELPER") if old is None
                        else os.environ.__setitem__("DROIDDECK_VR_HELPER", old))
        return helper

    def test_quest_check_probes_only_the_selected_helpers_lifecycle(self):
        marker = self.dir / "started"
        req = {"kind": "vr", "action": "check-quest"}
        helper = self.vr_helper('case "$1" in lifecycle) echo ordered-v1 ;; *) touch "%s" ;; esac\n' % marker)
        result = self.ask(req)
        self.assertTrue(result["ok"])
        self.assertTrue(result["override"])
        self.assertFalse(result["compatible"])
        self.assertFalse(marker.exists())
        helper.write_text('test "$1" = lifecycle && echo ordered-v2\n')
        self.assertFalse(self.ask(req)["compatible"])
        helper.write_text('test "$1" = lifecycle && echo ordered-v3\n')
        result = self.ask(req)
        self.assertTrue(result["compatible"])
        self.assertEqual("ordered-v3", result["lifecycle"])
        with patch.object(agent, "VR_HELPER", str(helper)):
            self.assertFalse(self.ask(req)["override"])
            with patch.object(agent, "vr_lifecycle", side_effect=subprocess.TimeoutExpired("lifecycle", 3)):
                self.assertFalse(self.ask(req)["compatible"])
        helper.unlink()
        self.assertFalse(self.ask(req)["compatible"])

    def test_android_xr_uses_only_the_checked_driver_directory(self):
        helper = self.vr_helper('if [ "$1" = lifecycle ]; then echo ordered-v2; else echo "$@"; fi\n')
        req = {"kind": "vr", "action": "start-android-xr", "owner": "a" * 36}
        with patch.dict(os.environ, {"DROIDDECK_VR_DIR": ""}):
            self.assertEqual("UNAVAILABLE", self.ask(req)["error"]["code"])
            with patch.object(agent, "VR_HELPER", str(helper)):
                self.assertEqual("start-android-xr " + req["owner"], self.ask(req)["output"])
                self.assertEqual("start-android-xr " + req["owner"] + " 700", self.ask(dict(req, requestedAtNs=700))["output"])
                self.assertEqual("INVALID_REQUEST", self.ask(dict(req, requestedAtNs=-1))["error"]["code"])
                self.assertEqual("stop-android-xr " + req["owner"], self.ask(dict(req, action="stop-android-xr"))["output"])
                self.assertEqual("INVALID_REQUEST", self.ask(dict(req, owner=""))["error"]["code"])
                os.environ["DROIDDECK_VR_DIR"] = "/old/vr"
                self.assertEqual("UNAVAILABLE", self.ask(req)["error"]["code"])
                self.assertEqual("start", self.ask({"kind": "vr", "action": "start"})["output"])

    def test_vr_status_is_parsed(self):
        self.vr_helper('echo "installed=1 running=0 installing=0 driver=1"\n')
        answer = self.ask({"kind": "vr", "action": "status"})
        self.assertTrue(answer["ok"])
        self.assertEqual((True, False, False, True),
                         (answer["installed"], answer["running"], answer["installing"], answer["driver"]))

    def test_vr_status_reports_download_progress(self):
        self.vr_helper('echo "installed=0 running=0 installing=1 driver=1 downloaded=1234 size=571309057"\n')
        answer = self.ask({"kind": "vr", "action": "status"})
        self.assertEqual((True, 1234, 571309057), (answer["installing"], answer["downloaded"], answer["size"]))

    def test_vr_runs_only_its_own_actions(self):
        log = self.dir / "args"
        self.vr_helper('echo "$@" > %s\n' % log)
        self.assertTrue(self.ask({"kind": "vr", "action": "start"})["ok"])
        self.assertEqual("start", log.read_text().strip())
        answer = self.ask({"kind": "vr", "action": "rm -rf /"})
        self.assertFalse(answer["ok"])
        self.assertEqual("INVALID_REQUEST", answer["error"]["code"])

    def test_packaged_timed_start_refuses_an_unrecognized_lifecycle_response(self):
        log = self.dir / "launched"
        helper = self.vr_helper('if [ "$1" = start ]; then touch "%s"; fi\n' % log)
        with patch.object(agent, "VR_HELPER", str(helper)):
            answer = self.ask({"kind": "vr", "action": "start", "requestedAtNs": 123})
        self.assertEqual("UNAVAILABLE", answer["error"]["code"])
        self.assertFalse(log.exists())

    def test_custom_legacy_menu_accepts_empty_usage_and_timed_out_probes(self):
        log = self.dir / "actions"
        self.vr_helper('echo "$@" >> "%s"\n' % log)
        for index, probe in enumerate((b"", b"Usage: start|stop", subprocess.TimeoutExpired("lifecycle", 3))):
            def lifecycle(helper):
                if isinstance(probe, Exception):
                    raise probe
                return subprocess.CompletedProcess([helper, "lifecycle"], 0, stdout=probe)
            with self.subTest(index=index), patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(self.dir / str(index))}), \
                    patch.object(agent, "vr_lifecycle", side_effect=lifecycle), \
                    patch.object(agent, "legacy_runtime_predates", return_value=True):
                self.assertEqual(0, self.ask({"kind": "vr", "action": "start", "requestedAtNs": 100})["exitCode"])
                self.assertEqual(0, agent.main(["--steamvr-stop-before", "200"]))
                self.assertFalse(self.ask({"kind": "vr", "action": "check-quest"})["compatible"])
                self.assertEqual(["start", "stop"], log.read_text().splitlines())
                log.unlink()

    def test_custom_stop_keeps_the_start_lock_through_the_runtime_check(self):
        import fcntl
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        state.mkdir(parents=True)
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) flock -n "$XDG_RUNTIME_DIR/droiddeck-steamvr/start.lock" true ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), (state / "start.lock").open("a") as direct:
            def check(*args, **kwargs):
                with self.assertRaises(BlockingIOError):
                    fcntl.flock(direct, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return True
            with patch.object(agent, "legacy_runtime_predates", side_effect=check) as observed:
                self.assertEqual(0, agent.main(["--steamvr-stop-before", "123"]))
                observed.assert_called_once()

    def test_custom_legacy_stop_can_lock_and_only_commits_a_successful_stop(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        self.vr_helper('test "$1" = stop || exit 2\n'
                       'exec 9>"$XDG_RUNTIME_DIR/droiddeck-steamvr/start.lock"\n'
                       'flock -n 9 || exit 88\n'
                       'exec 8>"$XDG_RUNTIME_DIR/droiddeck-steamvr/menu.lock"\n'
                       'if flock -n 8; then exit 89; fi\n'
                       'exit "$STOP_CODE"\n')
        req = {"kind": "vr", "action": "stop-before", "requestedAtNs": 123}
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime), "STOP_CODE": "1"}), patch.object(
                agent, "legacy_runtime_predates", return_value=True):
            self.assertEqual(1, self.ask(req)["exitCode"])
            self.assertFalse((state / "stopped-ns").exists())
            os.environ["STOP_CODE"] = "0"
            self.assertEqual(0, self.ask(req)["exitCode"])
            self.assertEqual(123, int((state / "stopped-ns").read_text()))

    def test_vr_menu_requests_forward_only_valid_boot_clock_timestamps(self):
        self.vr_helper('if [ "$1" = lifecycle ]; then echo ordered-v1; else echo "$@"; fi\n')
        for action in ("start", "stop-before", "stop-if-started"):
            req = {"kind": "vr", "action": action}
            for value in (None, False, 0, -1, "1000", 1.2, 2**63):
                self.assertEqual("INVALID_REQUEST", self.ask(dict(req, requestedAtNs=value))["error"]["code"])
            self.assertEqual(action + " 123456789012345", self.ask(dict(req, requestedAtNs=123456789012345))["output"])

    def test_bundled_stop_preserves_the_selected_helper_with_a_stale_agent(self):
        marker = self.dir / "action"
        helper = self.vr_helper('if [ "$1" = lifecycle ]; then echo ordered-v2; else echo "$@" > "%s"; fi\n' % marker)
        stamp = str(time.clock_gettime_ns(time.CLOCK_BOOTTIME))
        request = {"kind": "exec", "argv": ["python3", "-I", "-", "--steamvr-stop-before", stamp],
                   "stdin": SCRIPT.read_text(), "env": {"XDG_RUNTIME_DIR": str(self.dir / "runtime")}}
        self.assertEqual(0, self.ask(request)["exitCode"])
        self.assertEqual("stop-before " + stamp, marker.read_text().strip())
        helper.write_text('case "$1" in lifecycle) exit 2 ;; stop) echo "$@" > "%s" ;; *) exit 2 ;; esac\n' % marker)
        self.assertEqual(0, self.ask(request)["exitCode"])
        self.assertEqual("stop", marker.read_text().strip())
        marker.unlink()
        (self.dir / "runtime/droiddeck-steamvr/active").touch()
        self.assertEqual(75, self.ask(request)["exitCode"])
        self.assertFalse(marker.exists())

    def test_pending_preference_restore_reports_idle_repair_without_modifying_the_backup(self):
        backup = self.dir / ".local/share/droiddeck/steamvr-quest-settings.json"
        backup.parent.mkdir(parents=True)
        with patch.dict(os.environ, {"HOME": str(self.dir)}), patch.object(agent, "log") as log:
            agent.report_pending_steamvr_restore()
            log.assert_not_called()
            backup.write_text("{")
            agent.report_pending_steamvr_restore()
            self.assertIn("droiddeck-steamvr restore-settings", log.call_args.args[0])
            self.assertIn("known-good copy", log.call_args.args[0])
            self.assertEqual("{", backup.read_text())

    def test_legacy_ignored_start_does_not_advance_ordering_but_reuse_does(self):
        runtime = self.dir / "runtime"
        started = runtime / "droiddeck-steamvr/started-ns"
        helper = self.vr_helper('case "$1" in lifecycle) exit 2 ;; start) echo "SteamVR start already in progress" ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(75, agent.main(["--steamvr-start", "200"]))
            self.assertFalse(started.exists())
            helper.write_text('case "$1" in lifecycle) exit 2 ;; start) echo "DroidDeck SteamVR is already running" ;; esac\n')
            self.assertEqual(0, agent.main(["--steamvr-start", "100"]))
            self.assertEqual("100", started.read_text().strip())

    def test_bundled_menu_passes_both_original_times_to_the_ordered_helper(self):
        marker = self.dir / "actions"
        self.vr_helper('if [ "$1" = lifecycle ]; then echo ordered-v2; else echo "$@" >> "%s"; fi\n' % marker)
        for action, stamp in (("start", "100"), ("stop-before", "200")):
            req = {"kind": "exec", "argv": ["python3", "-I", "-", "--steamvr-" + action, stamp],
                   "stdin": SCRIPT.read_text()}
            self.assertEqual(0, self.ask(req)["exitCode"])
        self.assertEqual(["start 100", "stop-before 200"], marker.read_text().splitlines())

    def test_legacy_menu_start_and_stop_preserve_request_order(self):
        actions = self.dir / "actions"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; *) echo "$@" >> "%s" ;; esac\n' % actions)
        runtime = self.dir / "runtime"
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), patch.object(
                agent, "legacy_runtime_predates", return_value=True):
            def menu(action, stamp):
                return self.ask({"kind": "vr", "action": action, "requestedAtNs": stamp})["exitCode"]

            self.assertEqual(0, menu("start", 200))
            self.assertEqual(0, menu("stop-before", 150))
            self.assertEqual(0, menu("stop-before", 300))
            self.assertEqual(75, menu("start", 250))
            self.assertEqual(0, menu("start", 400))
            self.assertEqual(["start", "stop", "start"], actions.read_text().splitlines())
            self.assertEqual(400, int((runtime / "droiddeck-steamvr/non-quest-started-ns").read_text()))

    def test_custom_legacy_menu_accepts_other_probe_rejections_without_enabling_xr(self):
        actions = self.dir / "actions"
        helper = self.vr_helper('case "$1" in lifecycle) exit "$PROBE_EXIT" ;; *) echo "$@" >> "%s" ;; esac\n' % actions)
        for code in ("1", "64"):
            env = {"XDG_RUNTIME_DIR": str(self.dir / code), "PROBE_EXIT": code}
            with self.subTest(code=code), patch.dict(os.environ, env), patch.object(
                    agent, "legacy_runtime_predates", return_value=True):
                for action, stamp in (("start", 200), ("stop-before", 150), ("stop-before", 300)):
                    result = self.ask({"kind": "vr", "action": action, "requestedAtNs": stamp})
                    self.assertEqual(0, result["exitCode"])
                self.assertFalse(self.ask({"kind": "vr", "action": "check-quest"})["compatible"])
                quest = {"kind": "vr", "action": "start-quest", "owner": "a" * 36, "requestedAtNs": 400, "claimedAtNs": 401}
                self.assertEqual("UNAVAILABLE", self.ask(quest)["error"]["code"])
                with patch.object(agent, "VR_HELPER", str(helper)):
                    result = self.ask({"kind": "vr", "action": "start", "requestedAtNs": 500})
                    self.assertEqual("UNAVAILABLE", result["error"]["code"])
                self.assertEqual(["start", "stop"], actions.read_text().splitlines())
                actions.unlink()

    def test_ordered_menu_stop_exposes_only_lock_timeouts_for_retry(self):
        self.vr_helper('case "$1" in lifecycle) echo ordered-v2 ;; stop-before) exit 76 ;; esac\n')
        req = {"kind": "vr", "action": "stop-before", "requestedAtNs": 123}
        self.assertTrue(self.ask(req)["lockTimedOut"])
        self.assertEqual(76, agent.main(["--steamvr-stop-before", "123"]))
        self.vr_helper('case "$1" in lifecycle) echo ordered-v2 ;; stop-before) exit 1 ;; esac\n')
        self.assertNotIn("lockTimedOut", self.ask(req))

    def test_legacy_override_can_cancel_its_own_blocking_start(self):
        self.check_blocking_start(worker_lock=False)

    def test_legacy_override_can_cancel_when_a_worker_holds_the_lock(self):
        self.check_blocking_start(worker_lock=True)

    def check_blocking_start(self, worker_lock):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                       'case "$1" in lifecycle) exit 2 ;; stop) touch "$state/cancel" ;; start)\n'
                       + ('(' if worker_lock else '') +
                       'exec 9>"$state/start.lock"; flock -n 9 || exit 89\n'
                       'touch "$state/active"\n'
                       'for i in $(seq 1 400); do test ! -e "$state/cancel" || exit 0; sleep 0.02; done\n'
                       'exit 1' + ('); exit $?' if worker_lock else '') + ' ;; esac\n')
        results = []
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            worker = threading.Thread(target=lambda: results.append(agent.main(["--steamvr-start", "200"])))
            worker.start()
            try:
                deadline = time.monotonic() + 4
                while not (state / "active").exists() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue((state / "active").exists())
                with (state / "start.lock").open("a") as lock:
                    leader = json.loads((state / "menu-starting").read_text())[2]
                    self.assertEqual(not worker_lock, agent.legacy_helper_holds_lock(leader, lock))
                    self.assertTrue(agent.legacy_launch_holds_lock(leader, lock, os.environ["DROIDDECK_VR_HELPER"], 300))
                self.assertEqual(0, agent.main(["--steamvr-stop-before", "100"]))
                self.assertFalse((state / "cancel").exists())
                self.assertEqual(0, agent.main(["--steamvr-stop-before", "300"]))
                self.assertTrue((state / "cancel").exists())
            finally:
                (state / "cancel").touch()
                worker.join(timeout=4)
        self.assertEqual([75], results)
        self.assertFalse((state / "started-ns").exists())
        self.assertEqual("300", (state / "stopped-ns").read_text())

    def test_completed_override_can_cancel_its_locked_worker(self):
        for mode in ("unset DROIDDECK_VR_MENU_START_NS;", "setsid", "unset DROIDDECK_VR_MENU_START_NS; setsid"):
            self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                           'case "$1" in lifecycle) exit 2 ;; stop) touch "$state/cancel" ;; start)\n'
                           'if test -e "$state/ready"; then echo "DroidDeck SteamVR is already running"; exit 0; fi\n'
                           + mode + ' sh -c \'exec 9>"$1/start.lock"; flock -n 9 || exit 1; '
                           'printf vrserver >/proc/self/comm; touch "$1/ready"; '
                           'for i in $(seq 1 200); do test ! -e "$1/cancel" || break; sleep 0.02; done; '
                           'touch "$1/done"\' worker "$state" >/dev/null 2>&1 &\n;; esac\n')
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as runtime, patch.dict(
                    os.environ, {"XDG_RUNTIME_DIR": runtime}):
                state = Path(runtime) / "droiddeck-steamvr"
                self.assertEqual(0, agent.main(["--steamvr-start", "200"]))
                try:
                    deadline = time.monotonic() + 3
                    while not (state / "ready").exists() and time.monotonic() < deadline:
                        time.sleep(0.01)
                    self.assertTrue((state / "ready").exists())
                    session = (state / "menu-override").read_text()
                    request = {"kind": "vr", "action": "start", "requestedAtNs": 250}
                    answer = self.ask(request)
                    self.assertEqual(0, answer["exitCode"])
                    self.assertEqual("DroidDeck SteamVR is already running", answer["output"])
                    self.assertEqual(session, (state / "menu-override").read_text())
                    self.assertEqual("200", (state / "menu-launch-ns").read_text())
                    self.assertEqual("250", (state / "started-ns").read_text())
                    self.assertEqual(0, agent.main(["--steamvr-stop-before", "240"]))
                    self.assertFalse((state / "cancel").exists())
                    self.assertEqual(0, agent.main(["--steamvr-stop-before", "300"]))
                    self.assertTrue((state / "cancel").exists())
                finally:
                    (state / "cancel").touch()
                    deadline = time.monotonic() + 3
                    while not (state / "done").exists() and time.monotonic() < deadline:
                        time.sleep(0.01)
                self.assertTrue((state / "done").exists())

    def test_skipped_stop_outlives_failed_pending_start(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        helper = self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                                'case "$1" in start) touch "$state/ready"; '
                                'for i in $(seq 1 250); do test ! -e "$state/fail" || exit 9; sleep 0.02; done ;; '
                                'stop) touch "$state/cancel" ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            results = []
            worker = threading.Thread(target=lambda: results.append(agent.legacy_menu_action(str(helper), "start", 300, 8)))
            worker.start()
            try:
                deadline = time.monotonic() + 4
                while not (state / "ready").exists() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue((state / "ready").exists())
                for stamp in (200, 150):
                    self.assertEqual(0, agent.legacy_menu_action(str(helper), "stop-before", stamp, 2)[0])
                server = self.dir / "proc/111"
                server.mkdir(parents=True)
                (server / "stat").write_text("111 (vrserver) S " + "0 " * 18 + "1 0")
                processes = agent.legacy_runtime_processes(server.parent)
                with patch.object(agent, "legacy_runtime_processes", return_value=processes):
                    self.assertIsNone(agent.legacy_menu_action(str(helper), "stop-before", 250, 2)[0])
                self.assertFalse((state / "cancel").exists())
            finally:
                (state / "fail").touch()
                worker.join(timeout=6)
            self.assertEqual([(9, "")], results)
            self.assertEqual("250", (state / "stopped-ns").read_text())
            self.assertEqual(75, agent.legacy_menu_action(str(helper), "start", 100, 1)[0])

    def test_stop_reports_busy_when_a_newer_pending_start_may_leave_an_old_runtime(self):
        import fcntl
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        helper = self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "$XDG_RUNTIME_DIR/stopped" ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(0, agent.main(["--steamvr-start", "100"]))
            with (state / "menu-start.lock").open("a") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                (state / "menu-starting").write_text(json.dumps([str(helper), 300, 9]))
                response = self.ask({"kind": "vr", "action": "stop-before", "requestedAtNs": 200})
                self.assertEqual(75, response["exitCode"])
                self.assertIn("Retry Stop", response["output"])
                self.assertEqual("200", (state / "stopped-ns").read_text())
                self.assertFalse((runtime / "stopped").exists())
            self.assertEqual(0, agent.main(["--steamvr-stop-before", "400"]))
            self.assertTrue((runtime / "stopped").exists())

    def test_failed_or_ignored_start_without_a_worker_does_not_block_delayed_stop(self):
        helper = self.vr_helper('case "$1" in start) test "$DROIDDECK_VR_MENU_START_NS" = 100 && exit 0\n'
                                'if test "$DROIDDECK_VR_MENU_START_NS" = 300; then exit 9; fi\n'
                                'echo "SteamVR start already in progress" ;; stop) touch "$XDG_RUNTIME_DIR/stopped" ;; esac\n')
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(0, agent.legacy_menu_action(str(helper), "start", 100, 3)[0])
            workers = state / "menu-workers"
            self.assertEqual(9, agent.legacy_menu_action(str(helper), "start", 300, 3)[0])
            self.assertEqual(75, agent.legacy_menu_action(str(helper), "start", 400, 3)[0])
            self.assertEqual([100, 300, 400], [stamp for stamp, _ in json.loads(workers.read_text())[1]])
            self.assertEqual(0, agent.legacy_menu_action(str(helper), "stop-before", 200, 3)[0])
            self.assertTrue((runtime / "stopped").exists())
            self.assertFalse((state / "menu-workers").exists())

    def test_failed_start_does_not_need_menu_lock_to_release_an_older_stop(self):
        import fcntl
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        helper = self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                                'case "$1" in stop) touch "$state/stopped" ;; start)\n'
                                'test "$DROIDDECK_VR_MENU_START_NS" = 100 && exit 0\n'
                                'touch "$state/ready"; for i in $(seq 1 200); do '
                                'test ! -e "$state/fail" || exit 9; sleep 0.01; done; exit 8 ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(0, agent.legacy_menu_action(str(helper), "start", 100, 3)[0])
            results = []
            launch = threading.Thread(target=lambda: results.append(agent.legacy_menu_action(str(helper), "start", 300, 3)))
            launch.start()
            try:
                deadline = time.monotonic() + 2
                while not (state / "ready").exists() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue((state / "ready").exists())
                with (state / "menu.lock").open("a") as lock:
                    fcntl.flock(lock, fcntl.LOCK_EX)
                    (state / "fail").touch()
                    launch.join(timeout=4)
                    self.assertEqual([(9, "")], results)
            finally:
                (state / "fail").touch()
                launch.join(timeout=4)
            self.assertEqual(0, agent.legacy_menu_action(str(helper), "stop-before", 200, 3)[0])
            self.assertTrue((state / "stopped").exists())
            self.assertFalse((state / "menu-failed").exists())

    def test_failed_start_with_a_live_worker_keeps_its_stop_protection(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        helper = self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                                'case "$1" in stop) touch "$state/cancel" ;; start)\n'
                                'setsid sh -c \'touch "$1/ready"; for i in $(seq 1 300); do '
                                'test ! -e "$1/cancel" || break; sleep 0.02; done; touch "$1/done"\' '
                                'worker "$state" >/dev/null 2>&1 &\n'
                                'for i in $(seq 1 100); do test ! -e "$state/ready" || exit 9; sleep 0.01; done; exit 8 ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            try:
                self.assertEqual(9, agent.legacy_menu_action(str(helper), "start", 300, 3)[0])
                self.assertIsNone(agent.legacy_menu_action(str(helper), "stop-before", 200, 3)[0])
                self.assertFalse((state / "cancel").exists())
                self.assertEqual(0, agent.legacy_menu_action(str(helper), "stop-before", 400, 3)[0])
                self.assertTrue((state / "cancel").exists())
            finally:
                (state / "cancel").touch()
                deadline = time.monotonic() + 3
                while not (state / "done").exists() and time.monotonic() < deadline:
                    time.sleep(0.01)

    def test_stop_does_not_cancel_a_newer_timed_out_worker(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        state.mkdir(parents=True)
        helper = self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "$XDG_RUNTIME_DIR/stopped" ;; esac\n')
        workers = state / "menu-workers"
        workers.write_text(json.dumps([str(helper), [[100, 8], [300, 9]]]))
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(75, agent.main(["--steamvr-stop-before", "200"]))
            self.assertFalse((runtime / "stopped").exists())
            self.assertFalse((state / "stopped-ns").exists())
            self.assertTrue(workers.exists())
            self.assertEqual(0, agent.main(["--steamvr-stop-before", "400"]))
            self.assertTrue((runtime / "stopped").exists())
            self.assertFalse(workers.exists())

    def test_timeout_without_a_worker_does_not_block_a_delayed_stop(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        helper = self.vr_helper('case "$1" in start) test "$DROIDDECK_VR_MENU_START_NS" = 100 || exec sleep 5 ;; '
                                'stop) touch "$XDG_RUNTIME_DIR/stopped" ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(0, agent.legacy_menu_action(str(helper), "start", 100, 2)[0])
            with self.assertRaises(subprocess.TimeoutExpired):
                agent.legacy_menu_action(str(helper), "start", 300, 0.3)
            self.assertEqual(0, agent.legacy_menu_action(str(helper), "stop-before", 200, 2)[0])
            self.assertTrue((runtime / "stopped").exists())
            self.assertFalse((state / "menu-workers").exists())
            self.assertFalse((state / "menu-failed").exists())

    def test_timeout_keeps_worker_identity_until_stop_succeeds(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        helper = self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                                'case "$1" in stop) test -e "$state/retry" || exit 9; touch "$state/cancel" ;; start)\n'
                                'setsid sh -c \'exec 9>"$1/start.lock"; flock -n 9 || exit 89; touch "$1/ready"; '
                                'for i in $(seq 1 300); do test ! -e "$1/cancel" || break; sleep 0.02; done; '
                                'touch "$1/done"\' worker "$state" >/dev/null 2>&1 &\nwait ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            try:
                with self.assertRaises(subprocess.TimeoutExpired):
                    agent.legacy_menu_action(str(helper), "start", 100, 1)
                self.assertTrue((state / "ready").exists())
                self.assertFalse((state / "started-ns").exists())
                self.assertIsNone(agent.legacy_menu_action(str(helper), "stop-before", 50, 2)[0])
                self.assertEqual(9, agent.legacy_menu_action(str(helper), "stop-before", 200, 2)[0])
                self.assertFalse((state / "stopped-ns").exists())
                (state / "retry").touch()
                self.assertEqual(0, agent.legacy_menu_action(str(helper), "stop-before", 300, 2)[0])
                self.assertTrue((state / "cancel").exists())
                self.assertFalse((state / "menu-workers").exists())
            finally:
                (state / "cancel").touch()
                deadline = time.monotonic() + 3
                while not (state / "done").exists() and time.monotonic() < deadline:
                    time.sleep(0.01)

    def test_legacy_start_reacquire_shares_the_request_deadline(self):
        import fcntl
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        state.mkdir(parents=True)
        helper = self.vr_helper('exit 0\n')
        original = subprocess.Popen.communicate

        with (state / "menu.lock").open("a") as other:
            def contend(child, **kwargs):
                result = original(child, **kwargs)
                fcntl.flock(other, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return result

            with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), patch.object(
                    subprocess.Popen, "communicate", contend):
                release = threading.Timer(3, lambda: fcntl.flock(other, fcntl.LOCK_UN))
                release.start()
                try:
                    self.assertEqual((None, ""), agent.legacy_menu_action(str(helper), "start", 100, 0.3))
                finally:
                    release.cancel()
                    release.join()
        self.assertFalse((state / "started-ns").exists())
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            self.assertEqual(75, agent.legacy_menu_action(str(helper), "start", 90, 1)[0])
        self.assertEqual("100", (state / "started-ns").read_text())
        self.assertEqual("100", (state / "menu-launch-ns").read_text())
        self.assertEqual([str(helper), 100], json.loads((state / "menu-override").read_text())[:2])
        self.assertFalse((state / "menu-accepted").exists())

    def test_deferred_start_cannot_override_a_successful_stop_or_newer_start(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        state.mkdir(parents=True)
        helper = self.vr_helper('exit 0\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}):
            for marker in ("stopped-ns", "started-ns"):
                (state / marker).write_text("200")
                (state / "menu-accepted").write_text(json.dumps([100, 100, [str(helper), 100, 99]]))
                self.assertEqual(75, agent.legacy_menu_action(str(helper), "start", 150, 1)[0])
                self.assertEqual("200", (state / marker).read_text())
                self.assertFalse((state / "menu-override").exists())
                self.assertFalse((state / "menu-accepted").exists())
                (state / marker).unlink()

    def test_bundled_stop_recognizes_the_old_agents_live_lock_holder(self):
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        state.mkdir(parents=True)
        helper = self.vr_helper('state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                                'case "$1" in lifecycle) exit 2 ;; stop) touch "$state/cancel" ;; start)\n'
                                'exec 9>"$state/start.lock"; flock -n 9 || exit 89; touch "$state/active"\n'
                                'for i in $(seq 1 400); do test ! -e "$state/cancel" || exit 0; sleep 0.02; done\n'
                                'exit 1 ;; esac\n')
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), subprocess.Popen(
                ["sh", str(helper), "start"]) as child:
            try:
                deadline = time.monotonic() + 4
                while not (state / "active").exists() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue((state / "active").exists())
                self.assertEqual(75, agent.main(["--steamvr-stop-before", "100"]))
                time.sleep(2 / os.sysconf("SC_CLK_TCK"))
                requested = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
                self.assertEqual(0, agent.main(["--steamvr-stop-before", str(requested)]))
                self.assertEqual(0, child.wait(timeout=3))
            finally:
                (state / "cancel").touch()

    def test_unidentified_legacy_lock_holder_requires_a_fresh_stop(self):
        import fcntl
        runtime = self.dir / "runtime"
        state = runtime / "droiddeck-steamvr"
        state.mkdir(parents=True)
        stopped = self.dir / "stopped"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "%s" ;; esac\n' % stopped)
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), (state / "start.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            (state / "active").touch()
            request = {"kind": "vr", "action": "stop-before", "requestedAtNs": 100}
            result = self.ask(request)
            self.assertEqual(75, result["exitCode"])
            self.assertNotIn("lockTimedOut", result)
            self.assertEqual(75, agent.main(["--steamvr-stop-before", "100"]))
            self.assertFalse(stopped.exists())
            self.assertFalse((state / "stopped-ns").exists())
            (state / "started-ns").write_text("200")
            fcntl.flock(lock, fcntl.LOCK_UN)
            self.assertEqual(0, self.ask(request)["exitCode"])
            self.assertFalse(stopped.exists())

    def test_packaged_legacy_menu_stop_holds_the_start_lock_and_spares_replacements(self):
        import fcntl
        stopped = self.dir / "stopped"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "%s" ;; *) exit 1 ;; esac\n' % stopped)
        req = {"kind": "vr", "action": "stop-before", "requestedAtNs": 123}
        runtime = self.dir / "runtime"
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), patch.object(
                agent, "VR_HELPER", os.environ["DROIDDECK_VR_HELPER"]), patch.object(
                agent, "legacy_runtime_predates", return_value=False) as older:
            self.assertEqual(75, self.ask(req)["exitCode"])
            older.assert_called_once_with(123, require_server=False, started=0, helper=None, launches=[])
            self.assertFalse(stopped.exists())
            older.return_value = True
            with (runtime / "droiddeck-steamvr/start.lock").open("a") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                busy = self.ask(dict(req, timeout=0.1))
                self.assertEqual(76, busy["exitCode"])
                self.assertTrue(busy["lockTimedOut"])
                with patch.object(agent, "steamvr", return_value=busy):
                    self.assertEqual(76, agent.main(["--steamvr-stop-before", "123"]))
                self.assertFalse(stopped.exists())
                with patch.object(agent.time, "sleep", side_effect=lambda _: fcntl.flock(lock, fcntl.LOCK_UN)):
                    self.assertEqual(0, self.ask(req)["exitCode"])
            self.assertTrue(stopped.exists())

    def test_packaged_legacy_helper_is_probed_before_xr_and_supports_idle_stop(self):
        stopped = self.dir / "stopped"
        helper = self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "%s" ;; *) exit 1 ;; esac\n' % stopped)
        runtime = self.dir / "runtime"
        proc = self.dir / "empty-proc"
        proc.mkdir()
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime), "DROIDDECK_VR_DIR": ""}), \
                patch.object(agent, "VR_HELPER", str(helper)):
            for action in ("start-android-xr", "start-quest"):
                req = {"kind": "vr", "action": action, "owner": "a" * 36, "requestedAtNs": 123, "claimedAtNs": 150}
                self.assertEqual("UNAVAILABLE", self.ask(req)["error"]["code"])
            original = agent.legacy_runtime_predates
            with patch.object(agent, "legacy_runtime_predates", side_effect=lambda stamp, **kw: original(stamp, proc, **kw)):
                req = {"kind": "vr", "action": "stop-before", "requestedAtNs": time.clock_gettime_ns(time.CLOCK_BOOTTIME)}
                self.assertEqual(0, self.ask(req)["exitCode"])
                self.assertTrue(stopped.exists())
                stopped.unlink()
                active = runtime / "droiddeck-steamvr/active"
                active.touch()
                os.utime(active, (time.time() + 60, time.time() + 60))
                self.assertEqual(75, self.ask(req)["exitCode"])
                self.assertFalse(stopped.exists())
                server = proc / "111"
                server.mkdir()
                (server / "stat").write_text("111 (vrserver) S " + "0 " * 18 + "1 0")
                self.assertEqual(0, self.ask(req)["exitCode"])
                self.assertTrue(stopped.exists())

    def test_legacy_stop_refuses_automatic_retry_during_handoff_and_spares_replacements(self):
        proc = self.dir / "proc"
        proc.mkdir()
        runtime = self.dir / "runtime"
        stopped = self.dir / "stopped"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "%s" ;; esac\n' % stopped)
        original = agent.legacy_runtime_predates
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), patch.object(
                agent, "legacy_runtime_predates", side_effect=lambda stamp, **kw: original(stamp, proc, **kw)):
            self.assertEqual(0, agent.main(["--steamvr-start", "100"]))
            (runtime / "droiddeck-steamvr/active").touch()
            stop = ["--steamvr-stop-before", "200"]
            self.assertEqual(75, agent.main(stop))
            pid = proc / "100"
            pid.mkdir()
            (pid / "stat").write_text("100 (vrstartup) S " + "0 " * 18 + "1 0")
            self.assertEqual(75, agent.main(stop))
            (pid / "stat").write_text("100 (vrserver) S " + "0 " * 18 + "1 0")
            (pid / "environ").write_bytes(b"DROIDDECK_VR_MENU_START_NS=300\0")
            self.assertEqual(75, agent.main(stop))
            self.assertFalse(stopped.exists())
            (pid / "environ").write_bytes(b"DROIDDECK_VR_MENU_START_NS=100\0")
            self.assertEqual(0, agent.main(stop))
            self.assertTrue(stopped.exists())

    def test_silent_repeat_start_keeps_the_original_launch_marker(self):
        self.check_reused_launch("")

    def test_reused_legacy_launch_keeps_original_marker_for_late_server(self):
        self.check_reused_launch("DroidDeck SteamVR is already running")

    def check_reused_launch(self, message):
        proc = self.dir / "proc"
        pid = proc / "100"
        pid.mkdir(parents=True)
        stopped = self.dir / "stopped"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; start) '
                       'if [ "$DROIDDECK_VR_MENU_START_NS" != 100 ]; then printf "%%s" "%s"; fi ;; '
                       'stop) touch "%s" ;; esac\n' % (message, stopped))
        original = agent.legacy_runtime_predates
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(self.dir / "runtime")}), patch.object(
                agent, "legacy_runtime_predates", side_effect=lambda stamp, **kw: original(stamp, proc, **kw)):
            for stamp in (100, 200, 300):
                self.assertEqual(0, agent.main(["--steamvr-start", str(stamp)]))
            (pid / "stat").write_text("100 (vrserver) S " + "0 " * 18 + "1 0")
            (pid / "environ").write_bytes(b"DROIDDECK_VR_MENU_START_NS=100\0")
            self.assertEqual(0, agent.main(["--steamvr-stop-before", "250"]))
            self.assertFalse(stopped.exists())
            self.assertEqual(0, agent.main(["--steamvr-stop-before", "400"]))
            self.assertTrue(stopped.exists())

    def test_unstamped_legacy_start_cannot_pass_a_stop_during_lock_handoff(self):
        runtime = self.dir / "runtime"
        actions = self.dir / "actions"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; *) echo "$1" >> "%s"; echo "$1" ;; esac\n' % actions)
        original = agent.subprocess.run
        def handoff(argv, **kwargs):
            if argv[-1] == "stop":
                blocked = agent.steamvr({"action": "start", "timeout": 0.1})
                self.assertTrue(blocked["lockTimedOut"])
                self.assertFalse(actions.exists())
            return original(argv, **kwargs)
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(runtime)}), patch.object(
                agent.subprocess, "run", side_effect=handoff):
            self.assertEqual(0, agent.steamvr({"action": "stop-before", "requestedAtNs": 100})["exitCode"])
            self.assertEqual("start", agent.steamvr({"action": "start"})["output"])
            self.assertEqual(0, agent.steamvr({"action": "stop-before", "requestedAtNs": 200})["exitCode"])
        self.assertEqual(["stop", "start"], actions.read_text().splitlines())

    def test_legacy_override_can_stop_its_delayed_unmarked_launch_once(self):
        proc = self.dir / "proc"
        pid = proc / "100"
        pid.mkdir(parents=True)
        stopped = self.dir / "stopped"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "%s" ;; esac\n' % stopped)
        original = agent.legacy_runtime_predates
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(self.dir / "runtime")}), patch.object(
                agent, "legacy_runtime_predates", side_effect=lambda stamp, **kw: original(stamp, proc, **kw)):
            self.assertEqual(0, agent.main(["--steamvr-start", "100"]))
            session = json.loads((self.dir / "runtime/droiddeck-steamvr/menu-override").read_text())[2]
            (pid / "stat").write_text("100 (vrserver) S " + "0 " * 18 + "1 0")
            (pid / "environ").write_bytes(b"PATH=/usr/bin\0")
            self.assertEqual(75, agent.main(["--steamvr-stop-before", "200"]))
            self.assertFalse(stopped.exists())
            (pid / "stat").write_text(f"100 (vrserver) S 1 1 {session} " + "0 " * 15 + "1 0")
            self.assertFalse(original(200, proc, started=100))
            self.assertEqual(0, self.ask({"kind": "vr", "action": "stop-before", "requestedAtNs": 200})["exitCode"])
            self.assertTrue(stopped.exists())
            stopped.unlink()
            self.assertEqual(75, agent.main(["--steamvr-stop-before", "200"]))
            self.assertFalse(stopped.exists())

    def test_bundled_stop_can_trace_an_older_agents_unmarked_launch_to_the_selected_helper(self):
        proc = self.dir / "proc"
        parent, pid = proc / "99", proc / "100"
        parent.mkdir(parents=True)
        pid.mkdir()
        stopped = self.dir / "stopped"
        helper = self.vr_helper('case "$1" in lifecycle) exit 2 ;; stop) touch "%s" ;; esac\n' % stopped)
        (parent / "stat").write_text("99 (sh) S " + "0 " * 18 + "1 0")
        (parent / "cmdline").write_bytes(b"sh\0" + os.fsencode(helper) + b"\0start\0")
        (pid / "stat").write_text("100 (vrserver) S 99 " + "0 " * 17 + "30000 0")
        (pid / "environ").write_bytes(b"PATH=/usr/bin\0")
        original = agent.legacy_runtime_predates
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(self.dir / "runtime")}), patch.object(
                agent, "legacy_runtime_predates", side_effect=lambda stamp, **kw: original(stamp, proc, **kw)):
            self.assertEqual(0, agent.main(["--steamvr-stop-before", "2000000000"]))
            self.assertTrue(stopped.exists())
            (parent / "cmdline").write_bytes(b"sh\0different-helper\0start\0")
            self.assertEqual(75, agent.main(["--steamvr-stop-before", "2000000000"]))

    def test_legacy_stop_recognizes_a_delayed_launch_but_not_a_replacement(self):
        proc = self.dir / "proc"
        pid = proc / "100"
        pid.mkdir(parents=True)
        stopped = self.dir / "stopped"
        self.vr_helper('case "$1" in lifecycle) exit 2 ;; '
                       'start) printf "DROIDDECK_VR_MENU_START_NS=%%s\\0" "$DROIDDECK_VR_MENU_START_NS" > "%s" ;; '
                       'stop) touch "%s" ;; esac\n' % (pid / "environ", stopped))
        original = agent.legacy_runtime_predates
        with patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(self.dir / "runtime")}), patch.object(
                agent, "legacy_runtime_predates", side_effect=lambda stamp, **kw: original(stamp, proc, **kw)):
            self.assertEqual(0, self.ask({"kind": "vr", "action": "start", "requestedAtNs": 100})["exitCode"])
            req = {"kind": "vr", "action": "stop-before", "requestedAtNs": 200}
            for name in ("vrstartup", "vrserver"):
                (pid / "stat").write_text(f"100 ({name}) S " + "0 " * 18 + "1 0")
                self.assertEqual(0, self.ask(req)["exitCode"])
                stopped.unlink()
            (pid / "environ").write_bytes(b"DROIDDECK_VR_MENU_START_NS=300\0")
            self.assertEqual(75, self.ask(req)["exitCode"])
            self.assertFalse(stopped.exists())

    def test_legacy_stop_allows_idle_and_late_compositor_but_spares_a_new_launcher(self):
        proc = self.dir / "proc"
        pid = proc / "100"
        pid.mkdir(parents=True)
        ticks = os.sysconf("SC_CLK_TCK")
        def stat(name, start):
            return "100 (%s) S %s%d 0" % (name, "0 " * 18, start)
        self.assertTrue(agent.legacy_runtime_predates(2_000_000_000, proc))
        (pid / "stat").write_text(stat("vrserver", ticks))
        self.assertTrue(agent.legacy_runtime_predates(2_000_000_000, proc))
        other = proc / "101"
        other.mkdir()
        (other / "stat").write_text(stat("vrcompositor", 2 * ticks))
        self.assertTrue(agent.legacy_runtime_predates(2_000_000_001, proc))
        (other / "stat").write_text(stat("vrstartup", 2 * ticks))
        self.assertFalse(agent.legacy_runtime_predates(2_000_000_001, proc))

    def test_quest_requires_owner_and_capable_helper_for_launch_and_cleanup(self):
        helper = self.vr_helper('if [ "$1" = lifecycle ]; then echo ordered-v1; else echo "$@"; fi\n')
        req = {"kind": "vr", "action": "start-quest", "owner": "a" * 36, "requestedAtNs": 123, "claimedAtNs": 150}
        stop = {"kind": "vr", "action": "stop-quest", "owner": req["owner"]}
        for action in (req, stop):
            self.assertEqual("INVALID_REQUEST", self.ask(dict(action, owner=""))["error"]["code"])
            self.assertEqual("UNAVAILABLE", self.ask(action)["error"]["code"])
        self.assertEqual("INVALID_REQUEST", self.ask(dict(req, requestedAtNs=0))["error"]["code"])
        helper.write_text('if [ "$1" = lifecycle ]; then echo ordered-v2; else echo "$@"; fi\n')
        self.assertEqual("UNAVAILABLE", self.ask(req)["error"]["code"])
        self.assertEqual("stop-quest " + req["owner"], self.ask(stop)["output"])
        helper.write_text('if [ "$1" = lifecycle ]; then echo ordered-v3; else echo "$@"; fi\n')
        self.assertEqual("INVALID_REQUEST", self.ask(dict(req, claimedAtNs=122))["error"]["code"])
        self.assertEqual("start-quest " + req["owner"] + " 123 150", self.ask(req)["output"])
        self.assertEqual("stop-quest " + req["owner"], self.ask(stop)["output"])

    def test_timed_out_quest_start_reports_uncertain_launch(self):
        helper = self.vr_helper('exit 0\n')
        with patch.object(agent, "VR_HELPER", str(helper)), patch.object(
                agent.subprocess, "run", side_effect=[subprocess.CompletedProcess([], 0, b"ordered-v3"),
                                                      subprocess.TimeoutExpired("start", 30)]):
            answer = self.ask({"kind": "vr", "action": "start-quest", "owner": "a" * 36, "requestedAtNs": 123, "claimedAtNs": 150})
        self.assertTrue(answer["ok"])
        self.assertEqual(124, answer["exitCode"])

    def test_vr_without_a_helper_is_unavailable(self):
        os.environ["DROIDDECK_VR_HELPER"] = str(self.dir / "missing")
        self.addCleanup(os.environ.pop, "DROIDDECK_VR_HELPER")
        answer = self.ask({"kind": "vr", "action": "status"})
        self.assertEqual("UNAVAILABLE", answer["error"]["code"])

    def fake_proc(self, pid, parent, comm, env):
        root = self.dir / "proc" / str(pid)
        root.mkdir(parents=True)
        (root / "comm").write_text(comm + "\n")
        (root / "stat").write_text("%d (%s) S %d 0 0" % (pid, comm, parent))
        (root / "environ").write_bytes(b"\0".join(b"%s=%s" % (k.encode(), v.encode()) for k, v in env.items()) + b"\0")

    def tag(self, wins, arch="arm64"):
        snap = {"displays": {":0": [], ":1": wins}}
        with patch.dict(os.environ, {"DISPLAY": ":0", "DD_STEAM_CLIENT_ARCH": arch}), \
                patch.object(agent.subprocess, "run") as run, patch.object(agent, "log"):
            run.return_value.returncode = 0
            tagged = agent.tag_game_windows(snap, proc=self.dir / "proc")
        return tagged, [call.args[0][-1] for call in run.call_args_list]

    def test_a_sandboxed_flatpak_window_is_tagged_with_its_shortcut(self):
        self.fake_proc(40, 1, "gjs", {"FLATPAK_ID": "com.github.tchx84.Flatseal", "SteamAppId": "2166984148"})
        win = {"window": 7, "map": "viewable", "class": "com.github.tchx84.Flatseal", "pid": None}
        self.assertEqual(self.tag([win]), (True, ["2166984148"]))

    def test_a_flatpak_window_named_after_the_app_is_matched(self):
        self.fake_proc(40, 1, "vacuumtube", {"FLATPAK_ID": "rocks.shy.VacuumTube", "SteamAppId": "3000000001"})
        win = {"window": 7, "map": "viewable", "class": "VacuumTube", "pid": None}
        self.assertEqual(self.tag([win]), (True, ["3000000001"]))

    def test_a_window_whose_process_has_no_app_id_falls_back_to_its_flatpak(self):
        self.fake_proc(40, 1, "bwrap", {"FLATPAK_ID": "com.github.tchx84.Flatseal", "SteamAppId": "2166984148"})
        self.fake_proc(41, 1, "gjs", {})
        win = {"window": 7, "map": "viewable", "class": "com.github.tchx84.Flatseal", "pid": 41}
        self.assertEqual(self.tag([win]), (True, ["2166984148"]))

    def test_a_flatpak_shared_by_two_shortcuts_is_not_guessed(self):
        self.fake_proc(40, 1, "gjs", {"FLATPAK_ID": "com.github.tchx84.Flatseal", "SteamAppId": "2166984148"})
        self.fake_proc(42, 1, "gjs", {"FLATPAK_ID": "com.github.tchx84.Flatseal", "SteamAppId": "3000000003"})
        win = {"window": 7, "map": "viewable", "class": "com.github.tchx84.Flatseal", "pid": None}
        self.assertEqual(self.tag([win]), (False, []))

    def test_a_window_outside_the_reaper_takes_its_process_app_id(self):
        self.fake_proc(30, 1, "proot", {})
        self.fake_proc(31, 30, "electron", {"SteamAppId": "3000000002"})
        win = {"window": 8, "map": "viewable", "class": "electron", "pid": 31}
        self.assertEqual(self.tag([win]), (True, ["3000000002"]))

    def test_windows_gamescope_already_resolves_are_left_alone(self):
        self.fake_proc(20, 1, "reaper", {})
        self.fake_proc(21, 20, "game", {"SteamAppId": "413150"})
        wins = [{"window": 9, "map": "viewable", "class": "game", "pid": 21},
                {"window": 10, "map": "viewable", "class": "tagged", "pid": None, "appId": 5},
                {"window": 11, "map": "viewable", "class": "other", "pid": None},
                {"window": 12, "map": "unmapped", "class": "game", "pid": 21},
                {"window": 13, "map": "viewable", "class": "steam_app_550", "pid": None}]
        self.assertEqual(self.tag(wins), (False, []))

    def test_a_proton_window_run_in_a_worker_takes_its_process_app_id(self):
        # a store game's Wine process handed to a worker: its parent is zygote, not the reaper
        self.fake_proc(50, 1, "SplinterCell.exe", {"SteamAppId": "2565121641", "SteamGameId": "11017113558390407168"})
        self.fake_proc(20, 1, "reaper", {})
        self.fake_proc(21, 20, "Bully.exe", {"SteamAppId": "12200"})
        wins = [{"window": 14, "map": "viewable", "class": "steam_app_2565121641", "pid": 50},
                {"window": 15, "map": "viewable", "class": "steam_app_12200", "pid": 21}]
        self.assertEqual(self.tag(wins), (True, ["2565121641"]))

    def test_property_batch_keeps_replies_aligned_across_events_errors_and_missing_atoms(self):
        x = object.__new__(agent.X)
        x.s, server = socket.socketpair()
        self.addCleanup(x.close)
        self.addCleanup(server.close)
        x.s.settimeout(2)
        server.settimeout(2)
        x.events = []
        x._atoms = {"bad": 3, "missing": 0, "title": 4, "empty": 5, "ids": 6}
        event = bytes([28]) + bytes(31)
        error = bytes(32)
        title = struct.pack("<BBHIIII12x4s", 1, 8, 2, 1, 31, 0, 3, b"abc\0")
        empty = bytes([1]) + bytes(31)
        ids = struct.pack("<BBHIIII12xII", 1, 32, 4, 2, 6, 0, 2, 15, 23)
        server.sendall(event + error + title + empty + ids)
        self.assertEqual(x.properties(9, x._atoms),
                         {"bad": None, "missing": None, "title": b"abc", "empty": None, "ids": [15, 23]})
        self.assertEqual(x.next_event(), event)
        expected = b"".join(struct.pack("<BBHIIIII", 20, 0, 6, 9, a, 0, 0, 1024) for a in (3, 4, 5, 6))
        x.s.shutdown(socket.SHUT_WR)
        with server.makefile("rb") as stream:
            self.assertEqual(stream.read(), expected)

    def test_unmapped_windows_only_need_full_properties_when_tagged(self):
        x = object.__new__(agent.X)
        x.root = 1
        x.children = lambda w: [2, 3]
        x.attributes = lambda w: (0, 0, 1)
        x.geometry = lambda w: None
        calls = []

        def properties(win, names):
            names = tuple(names)
            calls.append((win, names))
            return {name: [42] if win == 3 and name == "STEAM_GAME" else None for name in names}

        x.properties = properties
        self.assertEqual([(w["window"], w["appId"]) for w in agent.windows(x)], [(3, 42)])
        self.assertEqual(calls, [(2, ("STEAM_GAME",)), (3, ("STEAM_GAME",)),
                                 (3, tuple(n for n in agent.WINDOW_PROPS if n != "STEAM_GAME"))])

    def test_a_window_without_net_wm_pid_takes_its_client_pid_from_the_server(self):
        x = object.__new__(agent.X)
        sent = []

        def request(data):
            sent.append(data)
            if data[0] == 98:
                return struct.pack("<BxHIBBBB20x", 1, 1, 0, 1, 147, 0, 0)
            ids = struct.pack("<III", 0x600000, 1, 0) + struct.pack("<IIII", 0x600004, 2, 4, 18054)
            return struct.pack("<BxHII20x", 1, 2, len(ids) // 4, 2) + ids

        x.request = request
        x.root = 1
        x.children = lambda w: [0x600004]
        x.attributes = lambda w: (2, 0, 1)
        x.geometry = lambda w: (0, 0, 1280, 720)
        x.properties = lambda w, names: dict.fromkeys(names)
        self.assertEqual(18054, agent.windows(x)[0]["pid"])
        self.assertEqual((147, 4), (sent[-1][0], sent[-1][1]))
        self.assertEqual((1, 0x600004, 2), struct.unpack_from("<III", sent[-1], 4))

    def test_the_x86_client_still_tags_its_game_classes(self):
        win = {"window": 13, "map": "viewable", "class": "steam_app_550", "pid": None}
        self.assertEqual(self.tag([win], arch="x86_64"), (True, ["550"]))

    def test_exec_output_and_status(self):
        answer = self.ask({"kind": "exec", "argv": ["sh", "-c", "echo out; echo err >&2; exit 3"], "env": {"X": "1"}})
        self.assertTrue(answer["ok"])
        self.assertEqual(3, answer["exitCode"])
        self.assertEqual("out\n", answer["stdout"]["text"])
        self.assertEqual("err\n", answer["stderr"]["text"])
        self.assertFalse(answer["timedOut"])

    def test_exec_environment_stdin_and_cap(self):
        answer = self.ask({"kind": "exec", "argv": ["sh", "-c", "printf %s \"$X\"; cat"], "env": {"X": "a"}, "stdin": "b"})
        self.assertEqual("ab", answer["stdout"]["text"])
        big = self.ask({"kind": "exec", "argv": ["sh", "-c", "head -c 300000 /dev/zero"]})
        self.assertTrue(big["stdout"]["truncated"])
        self.assertEqual(agent.OUTPUT_CAP, len(big["stdout"]["text"]))

    def test_exec_timeout_kills_the_process_group(self):
        started = time.monotonic()
        answer = self.ask({"kind": "exec", "argv": ["sh", "-c", "sleep 30 & sleep 30"], "timeout": 0.5})
        self.assertTrue(answer["timedOut"])
        self.assertLess(time.monotonic() - started, 10)

    def test_exec_memory_is_bounded_while_draining_large_output(self):
        tracemalloc.start()
        try:
            answer = agent.run_exec({"argv": [sys.executable, "-c", "import os; [os.write(1, b'x' * 65536) for _ in range(1024)]"]})
            _, peak = tracemalloc.get_traced_memory()
        finally:
            tracemalloc.stop()
        self.assertEqual(0, answer["exitCode"])
        self.assertEqual(agent.OUTPUT_CAP, len(answer["stdout"]["text"]))
        self.assertTrue(answer["stdout"]["truncated"])
        self.assertLess(peak, 6 * 1024 * 1024)

    def test_exec_drains_both_streams_while_writing_stdin(self):
        program = "import os, sys; os.write(1, b'x' * 300000); print(len(sys.stdin.read()), file=sys.stderr)"
        answer = self.ask({"kind": "exec", "argv": [sys.executable, "-c", program], "stdin": "y" * 100000})
        self.assertFalse(answer["timedOut"])
        self.assertTrue(answer["stdout"]["truncated"])
        self.assertEqual("100000\n", answer["stderr"]["text"])

    def test_flooding_both_streams_still_times_out(self):
        program = "import os\nwhile True:\n os.write(1, b'o' * 65536)\n os.write(2, b'e' * 65536)"
        answer = self.ask({"kind": "exec", "argv": [sys.executable, "-c", program], "timeout": 0.5})
        self.assertTrue(answer["timedOut"])
        for name in ("stdout", "stderr"):
            self.assertEqual(agent.OUTPUT_CAP, len(answer[name]["text"]))
            self.assertTrue(answer[name]["truncated"])

    def test_timeout_applies_when_parent_exits_with_inherited_pipes(self):
        started = time.monotonic()
        answer = self.ask({"kind": "exec", "argv": ["sh", "-c", "sleep 30 & exit 0"], "timeout": 0.5})
        self.assertTrue(answer["timedOut"])
        self.assertLess(time.monotonic() - started, 5)

    def test_invalid_timeout_and_input_are_refused_before_exec(self):
        for value in (0, -1, 601, "NaN", "Infinity", "invalid"):
            answer = self.ask({"kind": "exec", "argv": ["true"], "timeout": value})
            self.assertEqual("INVALID_REQUEST", answer["error"]["code"])
        for fields in ({"stdin": 1}, {"env": []}, {"env": {"BAD=KEY": "value"}}, {"argv": ["true\0"]}):
            answer = self.ask({"kind": "exec", "argv": ["true"], **fields})
            self.assertEqual("INVALID_REQUEST", answer["error"]["code"])

    def test_errors_are_answers(self):
        self.assertEqual("INVALID_REQUEST", self.ask({"kind": "exec", "argv": []})["error"]["code"])
        self.assertEqual("EXEC_FAILED", self.ask({"kind": "exec", "argv": ["/no/such/program"]})["error"]["code"])
        self.assertEqual("UNKNOWN_REQUEST", self.ask({"kind": "nope"})["error"]["code"])
        self.assertEqual("INVALID_APP_ID", self.ask({"kind": "quit", "appId": "x"})["error"]["code"])
        (self.dir / "req.json").write_text("{not json")
        agent.answer(self.dir, self.dir / "req.json")
        self.assertEqual("INVALID_REQUEST", json.loads((self.dir / "resp" / "req.json").read_text())["error"]["code"])

    def test_a_request_listed_twice_keeps_its_first_answer(self):
        self.assertTrue(self.ask({"kind": "ping"})["ok"])
        agent.answer(self.dir, self.dir / "req.json")
        self.assertTrue(json.loads((self.dir / "resp" / "req.json").read_text())["ok"])

    def test_request_shape_and_size_are_bounded(self):
        self.assertEqual("INVALID_REQUEST", self.ask([])["error"]["code"])
        self.assertEqual("INVALID_REQUEST", self.ask({"kind": "ping", "unused": "x" * agent.REQUEST_CAP})["error"]["code"])

    def test_replies_are_owner_only_even_when_replacing_a_public_file(self):
        path = self.dir / "private.json"
        path.write_text("old")
        path.chmod(0o644)
        agent.write_json(path, {"ok": True})
        self.assertEqual(0o600, path.stat().st_mode & 0o777)

    def test_oversized_websocket_frames_are_refused_before_reading_payload(self):
        ws = agent.WebSocket.__new__(agent.WebSocket)
        ws.buffer = bytes([0x81, 127]) + struct.pack(">Q", agent.RESPONSE_CAP + 1)
        with self.assertRaises(agent.AgentError) as caught:
            ws.recv()
        self.assertEqual("RESPONSE_TOO_LARGE", caught.exception.code)

    def test_devtools_targets_cannot_connect_to_remote_hosts(self):
        for url in ("ws://example.com/devtools", "ws://127.0.0.1@example.com/devtools", "wss://127.0.0.1/devtools"):
            with patch.object(agent.socket, "create_connection") as connect:
                with self.assertRaises(agent.AgentError) as caught:
                    agent.WebSocket(url, 1)
                self.assertEqual("INVALID_TARGET", caught.exception.code)
                connect.assert_not_called()

    def test_one_shot_inspector_eval_prints_the_session_answer_without_a_launch_dir(self):
        import contextlib
        import io
        url = "ws://127.0.0.1:43117/0f8fad5b-d9cb-469f-a165-70867728950e"
        seen = {}

        def evaluate(agent_dir, expression, target=None, await_promise=True, timeout=15, inspector=None, command_line_api=False):
            seen.update(expression=expression, timeout=timeout, inspector=inspector, api=command_line_api)
            return {"target": "inspector", "type": "string", "value": "ok", "description": None}

        out = io.StringIO()
        with patch.dict(os.environ, {}, clear=False), patch.object(agent, "cdp_eval", evaluate), contextlib.redirect_stdout(out):
            os.environ.pop("DD_LAUNCH_DIR", None)
            self.assertEqual(0, agent.main(["--cdp-inspector", url, "12.5", "1 + 1"]))
        self.assertEqual({"target": "inspector", "type": "string", "value": "ok", "description": None, "ok": True}, json.loads(out.getvalue()))
        self.assertEqual({"expression": "1 + 1", "timeout": 12.5, "inspector": url, "api": True}, seen)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, agent.main(["--cdp-inspector", "ws://example.com:9229/x", "5", "1"]))
        self.assertEqual("INVALID_REQUEST", json.loads(out.getvalue())["error"]["code"])
        self.assertEqual(2, agent.main(["--cdp-inspector", url]))

    def test_a_devtools_endpoint_lost_while_sending_is_reported_as_gone(self):
        class Lost:
            def __init__(self, *args, **kwargs):
                pass

            def send(self, text):
                raise BrokenPipeError("closed")

            def close(self):
                pass

        with patch.object(agent, "WebSocket", Lost), patch.object(
                agent, "cdp_targets", return_value=[{"title": "SharedJSContext", "webSocketDebuggerUrl": "ws://127.0.0.1:1/x"}]):
            with self.assertRaises(agent.AgentError) as caught:
                agent.cdp_eval(str(self.dir), "1")
        self.assertEqual("DEVTOOLS_UNREACHABLE", caught.exception.code)

    def test_cdp_without_a_port(self):
        os.environ.pop("DD_CDP_PORT", None)
        self.assertEqual("NO_DEVTOOLS", self.ask({"kind": "cdp", "expression": "1"})["error"]["code"])

    def test_cdp_eval(self):
        server = FakeDevTools({"result": {"result": {"type": "number", "value": 42}}})
        server.start()
        self.addCleanup(server.server.close)
        (self.dir / "cdp-port").write_text("%d\n" % server.port)
        answer = self.ask({"kind": "cdp", "expression": "6 * 7"})
        self.assertTrue(answer["ok"], answer)
        self.assertEqual(42, answer["value"])
        self.assertEqual("SharedJSContext", answer["target"])
        self.assertEqual("Runtime.evaluate", server.seen[0]["method"])
        self.assertEqual("6 * 7", server.seen[0]["params"]["expression"])
        targets = self.ask({"kind": "cdp", "op": "targets"})
        self.assertEqual("SharedJSContext", targets["targets"][0]["title"])
        missing = self.ask({"kind": "cdp", "expression": "1", "target": "Nope"})
        self.assertEqual("NO_TARGET", missing["error"]["code"])

    def test_cdp_eval_on_a_secret_inspector_url(self):
        server = FakeDevTools({"result": {"result": {"type": "string", "value": "ok"}}})
        server.start()
        self.addCleanup(server.server.close)
        os.environ.pop("DD_CDP_PORT", None)
        url = "ws://127.0.0.1:%d/0f8fad5b-d9cb-469f-a165-70867728950e" % server.port
        answer = self.ask({"kind": "cdp", "expression": "require('electron')", "inspector": url, "commandLineApi": True})
        self.assertTrue(answer["ok"], answer)
        self.assertEqual("inspector", answer["target"])
        self.assertTrue(server.seen[0]["params"]["includeCommandLineAPI"])

    def test_cdp_refuses_inspector_urls_without_a_session_id(self):
        for url in ("ws://127.0.0.1:9229/", "ws://127.0.0.1:9229/json/list", "ws://10.0.0.2:9229/0f8fad5b-d9cb-469f-a165-70867728950e",
                    "ws://127.0.0.1:80/0f8fad5b-d9cb-469f-a165-70867728950e", "ws://127.0.0.1:9229/0f8fad5b-d9cb-469f-a165-70867728950e/x", 9229):
            self.assertEqual("INVALID_REQUEST", self.ask({"kind": "cdp", "expression": "1", "inspector": url})["error"]["code"])

    def test_steam_selection(self):
        with patch.object(agent, "cdp_eval", return_value={"value": "3180310"}) as evaluate:
            answer = self.ask({"kind": "steam-selection"})
        self.assertEqual(3180310, answer["appId"])
        self.assertIn("document.activeElement", evaluate.call_args.args[1])
        self.assertEqual("Steam Big Picture Mode", evaluate.call_args.kwargs["target"])

    def test_steam_selection_allows_no_highlight(self):
        with patch.object(agent, "cdp_eval", return_value={"value": None}):
            self.assertIsNone(self.ask({"kind": "steam-selection"})["appId"])

    def test_steam_selection_rejects_invalid_app_id(self):
        with patch.object(agent, "cdp_eval", return_value={"value": "4294967296"}):
            answer = self.ask({"kind": "steam-selection"})
        self.assertEqual("INVALID_SELECTION", answer["error"]["code"])

    def test_shortcut_cgameid_waits_for_exact_steam_overview_mapping(self):
        game_id = str((3551182975 << 32) | 0x02000000)
        self.assertEqual(3551182975, agent.steam_shortcut_app_id(game_id))
        self.assertIsNone(agent.steam_shortcut_app_id("413150"))
        self.assertIsNone(agent.steam_shortcut_app_id(str((3551182975 << 32) | 0x03000000)))
        clock = [0.0]
        with patch.object(agent, "cdp_eval", side_effect=[{"value": None}, {"value": "3551182975"}]) as evaluate, \
             patch.object(agent.time, "monotonic", side_effect=lambda: clock[0]), \
             patch.object(agent.time, "sleep", side_effect=lambda delay: clock.__setitem__(0, clock[0] + delay)):
            result = agent.wait_for_steam_shortcut_overview(self.dir, game_id, timeout=1)
        self.assertEqual({"supported": True, "ready": True, "appId": 3551182975}, result)
        expression = evaluate.call_args_list[0].args[1]
        self.assertIn("GetAppOverviewByGameID", expression)
        self.assertIn(json.dumps(game_id), expression)
        self.assertNotIn("RequestAppDetails", expression)
        self.assertFalse(evaluate.call_args_list[0].kwargs["await_promise"])

    def test_wrong_overview_app_id_keeps_shortcut_url_held_until_timeout(self):
        game_id = str((3537741571 << 32) | 0x02000000)
        clock = [0.0]
        with patch.object(agent, "cdp_eval", return_value={"value": "646570"}) as evaluate, \
             patch.object(agent.time, "monotonic", side_effect=lambda: clock[0]), \
             patch.object(agent.time, "sleep", side_effect=lambda delay: clock.__setitem__(0, clock[0] + delay)):
            with self.assertRaises(agent.AgentError) as raised:
                agent.wait_for_steam_shortcut_overview(self.dir, game_id, timeout=0.5)
        self.assertEqual("STEAM_OVERVIEW_TIMEOUT", raised.exception.code)
        self.assertGreater(evaluate.call_count, 0)
        self.assertTrue(all("RequestAppDetails" not in call.args[1] for call in evaluate.call_args_list))

    def test_normal_steam_ids_and_unknown_cgameids_skip_overview_wait(self):
        for game_id in ("413150", str((123456789 << 32) | 0x03000000), "18446744073709551616"):
            with self.subTest(game_id=game_id), patch.object(agent, "cdp_eval") as evaluate:
                result = agent.wait_for_steam_shortcut_overview(self.dir, game_id)
            self.assertFalse(result["supported"])
            evaluate.assert_not_called()

    def test_shortcut_state_tells_a_lost_shortcut_from_a_loading_library(self):
        game_id = str((3333273269 << 32) | 0x02000000)
        self.assertEqual("not-shortcut", agent.steam_shortcut_state(self.dir, "413150"))
        for values, wanted, calls in ((["loading", "ready"], "ready", 2), (["loading", "missing"], "missing", 3),
                                      ([None], "loading", 3)):
            clock = [0.0]
            replies = [{"value": v} for v in values] + [{"value": values[-1]}] * 10
            with self.subTest(values=values), patch.object(agent, "cdp_eval", side_effect=replies) as evaluate, \
                 patch.object(agent.time, "monotonic", side_effect=lambda: clock[0]), \
                 patch.object(agent.time, "sleep", side_effect=lambda delay: clock.__setitem__(0, clock[0] + delay)):
                self.assertEqual(wanted, agent.steam_shortcut_state(self.dir, game_id, timeout=1))
            self.assertEqual(calls, evaluate.call_count)
            self.assertIn("GetAppOverviewByGameID(%s)" % json.dumps(game_id), evaluate.call_args_list[0].args[1])

    def test_shortcut_state_waits_out_an_unreachable_client_but_not_other_errors(self):
        game_id = str((3333273269 << 32) | 0x02000000)
        clock = [0.0]
        with patch.object(agent, "cdp_eval", side_effect=agent.AgentError("NO_DEVTOOLS", "down")), \
             patch.object(agent.time, "monotonic", side_effect=lambda: clock[0]), \
             patch.object(agent.time, "sleep", side_effect=lambda delay: clock.__setitem__(0, clock[0] + delay)):
            self.assertEqual("loading", agent.steam_shortcut_state(self.dir, game_id, timeout=1))
        with patch.object(agent, "cdp_eval", side_effect=agent.AgentError("CDP_EXCEPTION", "boom")):
            with self.assertRaises(agent.AgentError):
                agent.steam_shortcut_state(self.dir, game_id, timeout=1)

    def test_shortcut_state_command_exits_with_the_state(self):
        game_id = str((3333273269 << 32) | 0x02000000)
        launch = self.dir.parent
        with patch.dict(os.environ, {"DD_LAUNCH_DIR": str(launch)}):
            for state, code in (("ready", 0), ("missing", 4), ("not-shortcut", 3), ("loading", 1)):
                with self.subTest(state=state), patch.object(agent, "steam_shortcut_state", return_value=state) as ask:
                    self.assertEqual(code, agent.main(["--steam-shortcut-state", game_id, "2"]))
                self.assertEqual((launch / "agent", game_id, "2"), ask.call_args.args)
            with patch.object(agent, "steam_shortcut_state", side_effect=agent.AgentError("CDP_EXCEPTION", "boom")):
                self.assertEqual(1, agent.main(["--steam-shortcut-state", game_id]))
            self.assertEqual(2, agent.main(["--steam-shortcut-state"]))

    def test_steam_ready_uses_steams_initialized_store(self):
        with patch.object(agent, "cdp_eval", return_value={"value": True}) as evaluate:
            self.assertTrue(agent.steam_ready(self.dir))
        self.assertIn("m_bIsInitialized", evaluate.call_args.args[1])
        with patch.object(agent, "cdp_eval", return_value={"value": False}):
            self.assertFalse(agent.steam_ready(self.dir))

    def test_pending_interstitial_is_continued_by_steam(self):
        with patch.object(agent, "cdp_eval", return_value={"value": True}) as evaluate:
            self.assertTrue(agent.steam_clear_pending_interstitial(self.dir, "3551182975"))
        expression = evaluate.call_args.args[1]
        self.assertIn("ContinueGameAction", expression)
        self.assertIn("ShowInterstitials", expression)
        self.assertIn('"3551182975"', expression)
        self.assertIn("await apps.GetActiveGameActions()", expression)
        with patch.object(agent, "cdp_eval", return_value={"value": False}):
            self.assertFalse(agent.steam_clear_pending_interstitial(self.dir, "3551182975"))
        with self.assertRaises(agent.AgentError):
            agent.steam_clear_pending_interstitial(self.dir, "0")

    def test_asleep_command_reports_steams_own_sleep_state(self):
        with patch.dict(os.environ, {"DD_LAUNCH_DIR": str(self.dir.parent)}):
            for value, code in (("yes", 0), ("no", 5), ("unknown", 1), (None, 1)):
                with self.subTest(value=value), patch.object(agent, "cdp_eval", return_value={"value": value}) as ask:
                    self.assertEqual(code, agent.main(["--steam-asleep"]))
                self.assertIn("m_bSuspending", ask.call_args.args[1])
                self.assertFalse(ask.call_args.kwargs["await_promise"])
            with patch.object(agent, "cdp_eval", side_effect=agent.AgentError("NO_DEVTOOLS", "down")):
                self.assertEqual(1, agent.main(["--steam-asleep"]))

    def test_supports_vr_command_separates_vr_flat_and_unknown_apps(self):
        with patch.dict(os.environ, {"DD_LAUNCH_DIR": str(self.dir.parent)}):
            for value, code in ((True, 0), (False, 5), (None, 1)):
                with self.subTest(value=value), patch.object(agent, "cdp_eval", return_value={"value": value}) as ask:
                    self.assertEqual(code, agent.main(["--steam-supports-vr", "204360"]))
                self.assertIn('GetAppOverviewByGameID?.("204360")', ask.call_args.args[1])
                self.assertIn("vr_supported", ask.call_args.args[1])
            with patch.object(agent, "cdp_eval", side_effect=agent.AgentError("NO_DEVTOOLS", "down")):
                self.assertEqual(1, agent.main(["--steam-supports-vr", "204360"]))
            for bad in ([], ["1;x"], ["-1"], ["1", "2"]):
                self.assertEqual(2, agent.main(["--steam-supports-vr"] + bad))

    def test_idle_inhibit_command_reports_whether_steam_reached_the_state(self):
        with patch.dict(os.environ, {"DD_LAUNCH_DIR": str(self.dir.parent)}):
            for value, code in ((True, 0), (False, 1), (None, 1)):
                with self.subTest(value=value), patch.object(agent, "cdp_eval", return_value={"value": value}) as ask:
                    self.assertEqual(code, agent.main(["--steam-idle-inhibit", "on"]))
                self.assertIn("toggle_idle_suspend_inhibit 1", ask.call_args.args[1])
                self.assertTrue(ask.call_args.args[1].rstrip().endswith("(true)"))
            with patch.object(agent, "cdp_eval", return_value={"value": True}) as ask:
                self.assertEqual(0, agent.main(["--steam-idle-inhibit", "off"]))
            self.assertTrue(ask.call_args.args[1].rstrip().endswith("(false)"))
            with patch.object(agent, "cdp_eval", side_effect=agent.AgentError("NO_DEVTOOLS", "down")):
                self.assertEqual(1, agent.main(["--steam-idle-inhibit", "on"]))
            self.assertEqual(2, agent.main(["--steam-idle-inhibit", "maybe"]))

    def test_idle_suspend_seconds_follow_the_power_source(self):
        vpower = self.dir / "ac_status"
        with patch.object(agent, "cdp_eval", return_value={"value": [3600, 900]}):
            vpower.write_text("Connected\n")
            self.assertEqual(3600, agent.steam_idle_suspend_seconds(self.dir, vpower))
            vpower.write_text("Disconnected\n")
            self.assertEqual(900, agent.steam_idle_suspend_seconds(self.dir, vpower))
        with patch.object(agent, "cdp_eval", return_value={"value": None}):
            self.assertIsNone(agent.steam_idle_suspend_seconds(self.dir, vpower))
        with patch.dict(os.environ, {"DD_LAUNCH_DIR": str(self.dir.parent)}), \
                patch.object(agent, "steam_idle_suspend_seconds", return_value=None):
            self.assertEqual(1, agent.main(["--steam-idle-suspend-seconds"]))

    def test_cdp_exception(self):
        server = FakeDevTools({"result": {"result": {"type": "object"}, "exceptionDetails": {
            "text": "Uncaught", "exception": {"description": "ReferenceError: SteamClient is not defined"}}}})
        server.start()
        self.addCleanup(server.server.close)
        (self.dir / "cdp-port").write_text(str(server.port))
        answer = self.ask({"kind": "cdp", "expression": "SteamClient"})
        self.assertEqual("JS_EXCEPTION", answer["error"]["code"])
        self.assertIn("ReferenceError", answer["error"]["message"])

    def test_request_scans_fall_back_to_short_poll_if_unavailable(self):
        with patch.object(agent, "request_watch", return_value=-1), patch.object(agent.time, "sleep") as sleep:
            scans = agent.request_scans(self.dir, 0.1)
            next(scans)
            sleep.assert_not_called()
            next(scans)
            sleep.assert_called_once_with(0.1)

    @unittest.skipUnless(sys.platform.startswith("linux"), "needs inotify")
    def test_request_watch_follows_publication_and_directory_replacement(self):
        req = self.dir / "req"
        req.mkdir()
        hello = self.dir / "hello.json"
        hello.touch()
        staged = req / "a.json.tmp"
        staged.write_text("{}")
        for publish in (lambda: staged.rename(req / "a.json"), hello.unlink,
                        lambda: req.rename(self.dir / "old"), lambda: (req / "b.json").write_text("{}")):
            req.mkdir(exist_ok=True)
            fd = agent.request_watch(self.dir)
            self.assertGreaterEqual(fd, 0)
            try:
                poll = agent.select.poll()
                poll.register(fd, agent.select.POLLIN)
                self.assertEqual([], poll.poll(0))
                publish()
                self.assertEqual([(fd, agent.select.POLLIN)], poll.poll(500))
            finally:
                os.close(fd)

    @unittest.skipUnless(sys.platform.startswith("linux"), "needs inotify")
    def test_request_scans_rearm_after_timeout_and_close_old_descriptor(self):
        (self.dir / "req").mkdir()
        with patch.object(agent.select, "poll") as poll:
            poll.return_value.poll.return_value = []
            scans = agent.request_scans(self.dir, 0.1)
            next(scans)
            poll.return_value.poll.assert_not_called()
            next(scans)
            poll.return_value.poll.assert_called_once_with(2000)
            self.assertEqual(2, poll.return_value.register.call_count)
            fd = poll.return_value.register.call_args.args[0]
            scans.close()
            with self.assertRaises(OSError):
                os.fstat(fd)

    def test_request_watch_checks_invalidation_after_variable_length_names(self):
        change = struct.pack("iIII16s", 1, 0x80, 1, 16, b"one.json")
        self.assertFalse(agent.watch_invalidated(change * 2))
        for mask in (agent.IN_DELETE_SELF, agent.IN_MOVE_SELF, agent.IN_Q_OVERFLOW, agent.IN_IGNORED):
            self.assertTrue(agent.watch_invalidated(change + struct.pack("iIII", 1, mask, 0, 0)))

    def test_serve_answers_request_files(self):
        server = subprocess.Popen([sys.executable, str(SCRIPT), "--no-focus"],
                                  env=dict(os.environ, DD_LAUNCH_DIR=str(self.dir)),
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        def stop_server():
            server.terminate()
            server.wait(timeout=5)
        self.addCleanup(stop_server)
        agent_dir = self.dir / "agent"
        for _ in range(100):
            if (agent_dir / "hello.json").exists():
                break
            time.sleep(0.02)
        hello = json.loads((agent_dir / "hello.json").read_text())
        self.assertEqual(server.pid, hello["pid"])
        self.assertTrue(hello["orderedVrMenu"])
        self.assertTrue(hello["ownedXr"])
        self.assertFalse(hello["focus"])
        (agent_dir / "req" / "a.json.tmp").write_text(json.dumps({"kind": "ping"}))
        os.replace(agent_dir / "req" / "a.json.tmp", agent_dir / "req" / "a.json")
        for _ in range(200):
            if (agent_dir / "resp" / "a.json").exists():
                break
            time.sleep(0.02)
        self.assertEqual(agent.VERSION, json.loads((agent_dir / "resp" / "a.json").read_text())["version"])

    def test_announcing_again_repairs_an_empty_devtools_port(self):
        server = subprocess.Popen([sys.executable, str(SCRIPT), "--no-focus"],
                                  env=dict(os.environ, DD_LAUNCH_DIR=str(self.dir), DD_CDP_PORT="9222"),
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        def stop_server():
            server.terminate()
            server.wait(timeout=5)
        self.addCleanup(stop_server)
        agent_dir = self.dir / "agent"
        for _ in range(100):
            if (agent_dir / "hello.json").exists():
                break
            time.sleep(0.02)
        # what a write that failed part way leaves, then a new session of the app adopting this one
        (agent_dir / "cdp-port").write_text("")
        (agent_dir / "hello.json").unlink()
        for _ in range(200):
            if (agent_dir / "hello.json").exists():
                break
            time.sleep(0.02)
        self.assertTrue((agent_dir / "hello.json").exists())
        self.assertEqual("9222", (agent_dir / "cdp-port").read_text().strip())

    def test_game_pids_reads_the_steam_environment(self):
        import subprocess
        if not Path("/proc").is_dir():
            self.skipTest("needs /proc")
        child = subprocess.Popen(["sleep", "30"], env=dict(os.environ, SteamAppId="424242"))
        self.addCleanup(lambda: (child.kill(), child.wait()))
        time.sleep(0.2)
        self.assertIn(child.pid, agent.game_pids(424242))


class SteamKeyboardTest(unittest.TestCase):
    def setUp(self):
        if _has_signal(36):
            self.addCleanup(signal.signal, 36, signal.getsignal(36))
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.dir = Path(self.temp.name)

    def state(self):
        try:
            return json.loads((self.dir / "keyboard.json").read_text())
        except (OSError, ValueError):
            return None

    def wait_for(self, check):
        for _ in range(200):
            if check():
                return
            time.sleep(0.02)
        self.fail("timed out; keyboard.json is %s" % self.state())

    def test_report_writes_only_changes(self):
        watcher = agent.KeyboardWatcher(self.dir)
        watcher.report(False)
        self.assertEqual({"steamKeyboard": False, "seq": 1}, self.state())
        watcher.report(False)
        watcher.report(True)
        self.assertEqual({"steamKeyboard": True, "seq": 2}, self.state())

    def test_follows_the_clients_keyboard_and_rechecks_while_idle(self):
        client = FakeSteamClient(False)
        client.start()
        self.addCleanup(client.server.close)
        (self.dir / "cdp-port").write_text(str(client.port))
        watcher = agent.KeyboardWatcher(self.dir)
        failure = []
        with patch.object(agent, "KEYBOARD_CHECK_SECONDS", 0.3):
            thread = threading.Thread(target=lambda: failure.append(self.capture(watcher.watch)), daemon=True)
            thread.start()
            self.wait_for(lambda: self.state() == {"steamKeyboard": False, "seq": 1})
            self.assertEqual("Runtime.addBinding", client.seen[0]["method"])
            self.assertEqual(agent.KEYBOARD_BINDING, client.seen[0]["params"]["name"])
            self.assertIn("IsShowingVirtualKeyboard", client.seen[1]["params"]["expression"])
            self.assertIn(agent.KEYBOARD_BINDING, client.seen[1]["params"]["expression"])
            self.assertNotIn("__BINDING__", client.seen[1]["params"]["expression"])
            client.push("true")
            self.wait_for(lambda: (self.state() or {}).get("steamKeyboard") is True)
            client.push("false")
            self.wait_for(lambda: (self.state() or {}).get("steamKeyboard") is False)
            client.showing = True
            self.wait_for(lambda: (self.state() or {}).get("steamKeyboard") is True)
            self.assertGreaterEqual(len([m for m in client.seen if m["method"] == "Runtime.evaluate"]), 2)
            client.drop()
            thread.join(5)
        self.assertFalse(thread.is_alive())
        self.assertIsInstance(failure[0], OSError)

    def test_any_loss_reports_the_keyboard_closed_and_backs_off(self):
        watcher = agent.KeyboardWatcher(self.dir)
        watcher.report(True)

        def attached_then_lost():
            watcher.attached = True
            raise OSError("DevTools closed the connection")

        steps = iter([agent.AgentError("NO_DEVTOOLS", "no port"), agent.AgentError("NO_DEVTOOLS", "no port"),
                      attached_then_lost, KeyError("SteamUIStore")])

        def watch():
            step = next(steps, None)
            if step is None:
                raise SystemExit
            if callable(step):
                step()
            raise step

        with patch.object(watcher, "watch", side_effect=watch), patch.object(agent.time, "sleep") as sleep, \
                patch.object(agent, "log") as log:
            with self.assertRaises(SystemExit):
                watcher.run()
        self.assertEqual({"steamKeyboard": False, "seq": 2}, self.state())
        self.assertEqual([2, 4, 2, 4], [c.args[0] for c in sleep.call_args_list])
        self.assertFalse(watcher.attached)
        self.assertEqual(3, log.call_count)

    def test_requests_and_route_files(self):
        watcher = agent.KeyboardWatcher(self.dir)
        watcher.request()
        watcher.request()
        self.assertEqual({"seq": 2}, json.loads((self.dir / "keyboard-request.json").read_text()))
        self.assertFalse(watcher.wanted_route())
        (self.dir / "keyboard-route").write_text("bottom")
        self.assertTrue(watcher.wanted_route())
        (self.dir / "keyboard-route").write_text("top")
        self.assertFalse(watcher.wanted_route())
        watcher.event({"method": "Runtime.bindingCalled", "params": {"name": agent.KEYBOARD_BINDING, "payload": "request"}})
        self.assertEqual({"seq": 3}, json.loads((self.dir / "keyboard-request.json").read_text()))
        self.assertIsNone(self.state())

    def test_dismissals_are_written_for_the_app(self):
        watcher = agent.KeyboardWatcher(self.dir)
        watcher.event({"method": "Runtime.bindingCalled", "params": {"name": agent.KEYBOARD_BINDING, "payload": "dismiss"}})
        watcher.event({"method": "Runtime.bindingCalled", "params": {"name": agent.KEYBOARD_BINDING, "payload": "dismiss"}})
        self.assertEqual({"seq": 2}, json.loads((self.dir / "keyboard-dismiss.json").read_text()))
        self.assertFalse((self.dir / "keyboard-request.json").exists())

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_page_script_reports_when_the_routed_field_loses_focus(self):
        harness = r"""
const assert = require('assert');
globalThis.window = globalThis;
const fs = require('fs');
const script = fs.readFileSync(process.argv[2], 'utf8');
const route = fs.readFileSync(process.argv[3], 'utf8');
const calls = [];
window.droiddeckSteamKeyboard = value => calls.push(value);
const open = { m_currentValue: false };
const vkm = {
  m_currentVirtualKeyboardRef: null,
  IsShowingVirtualKeyboard: { m_currentValue: false },
  m_bIsInlineVirtualKeyboardOpen: open,
  m_bIsVirtualKeyboardModal: { m_currentValue: false },
  BUseVRKeyboard: () => false,
  m_Instance: { IsDesktopOverlayWindow: () => false },
  SetActiveVirtualKeyboardTarget(ref, props) { this.m_currentVirtualKeyboardRef = ref; },
  SetVirtualKeyboardHidden() { open.m_currentValue = false; this.m_currentVirtualKeyboardRef = null; },
  ShowVirtualKeyboard(ref, props, modal) { this.m_currentVirtualKeyboardRef = ref; open.m_currentValue = true; },
};
globalThis.SteamUIStore = { WindowStore: { SteamUIWindows: [{ VirtualKeyboardManager: vkm }] } };
eval(script);
vkm.ShowVirtualKeyboard('a', {}, false);
eval(route.replace('__ROUTE__', 'true'));
assert.strictEqual(open.m_currentValue, false);
assert.strictEqual(vkm.m_currentVirtualKeyboardRef, 'a');
const wait = ms => new Promise(done => setTimeout(done, ms));
(async () => {
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), []);
  vkm.m_currentVirtualKeyboardRef = null;
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss']);
  vkm.ShowVirtualKeyboard('b', {}, false);
  assert.strictEqual(open.m_currentValue, false);
  vkm.m_currentVirtualKeyboardRef = null;
  await wait(160);
  vkm.ShowVirtualKeyboard('c', {}, false);
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss']);
  vkm.m_currentVirtualKeyboardRef = null;
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss', 'dismiss']);
  let focused = false;
  vkm.ShowVirtualKeyboard({ BIsElementValidForInput: () => focused }, {}, false);
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss', 'dismiss']);
  focused = true;
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss', 'dismiss']);
  focused = false;
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss', 'dismiss', 'dismiss']);
  const doc = { activeElement: { tagName: 'INPUT', type: 'text' } };
  vkm.m_ownerWindow = { document: doc };
  vkm.ShowVirtualKeyboard({ BIsElementValidForInput: () => false }, {}, false);
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss', 'dismiss', 'dismiss']);
  doc.activeElement = { tagName: 'DIV' };
  await wait(500);
  assert.deepStrictEqual(calls.filter(c => c === 'dismiss'), ['dismiss', 'dismiss', 'dismiss', 'dismiss']);
  clearInterval(window.__droiddeckKeyboard.timer);
})().catch(e => { console.error(e); process.exit(1); });
"""
        (self.dir / "keyboard.js").write_text(agent.KEYBOARD_JS)
        (self.dir / "route.js").write_text(agent.KEYBOARD_ROUTE_JS)
        (self.dir / "harness.js").write_text(harness)
        result = subprocess.run(["node", str(self.dir / "harness.js"), str(self.dir / "keyboard.js"), str(self.dir / "route.js")],
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_route_is_applied_once_per_change(self):
        watcher = agent.KeyboardWatcher(self.dir)
        sent = []
        with patch.object(watcher, "call", side_effect=lambda ws, method, params: sent.append(params["expression"]) or {}):
            watcher.apply_route(None)
            watcher.apply_route(None)
            (self.dir / "keyboard-route").write_text("bottom")
            watcher.apply_route(None)
            watcher.apply_route(None, force=True)
        self.assertEqual(3, len(sent))
        self.assertTrue(sent[0].rstrip().endswith("(false)"))
        self.assertTrue(sent[1].rstrip().endswith("(true)"))
        self.assertNotIn("__ROUTE__", sent[2])
        self.assertNotIn("__BINDING__", sent[2])

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_page_script_routes_the_keyboard_to_the_app(self):
        harness = r"""
const assert = require('assert');
globalThis.window = globalThis;
const fs = require('fs');
const script = fs.readFileSync(process.argv[2], 'utf8');
const route = fs.readFileSync(process.argv[3], 'utf8');
const calls = [];
window.droiddeckSteamKeyboard = value => calls.push(value);
const shown = [], targets = [];
const open = { m_currentValue: false };
const vkm = {
  IsShowingVirtualKeyboard: { m_currentValue: false },
  m_bIsInlineVirtualKeyboardOpen: open,
  m_bIsVirtualKeyboardModal: { m_currentValue: false },
  BUseVRKeyboard: () => false,
  m_Instance: { IsDesktopOverlayWindow: () => false },
  SetActiveVirtualKeyboardTarget(ref, props) { targets.push(ref); },
  SetVirtualKeyboardHidden() { open.m_currentValue = false; },
  ShowVirtualKeyboard(ref, props, modal) { shown.push(ref); open.m_currentValue = true; },
};
globalThis.SteamUIStore = { WindowStore: { SteamUIWindows: [{ VirtualKeyboardManager: vkm }] } };
eval(script);
vkm.ShowVirtualKeyboard('a', {}, false);
assert.deepStrictEqual(shown, ['a']);
assert.strictEqual(eval(route.replace('__ROUTE__', 'true')), true);
assert.strictEqual(open.m_currentValue, false);
assert.deepStrictEqual(calls.filter(c => c === 'request'), ['request']);
vkm.ShowVirtualKeyboard('b', {}, false);
assert.deepStrictEqual(shown, ['a']);
assert.deepStrictEqual(targets, ['b']);
assert.deepStrictEqual(calls.filter(c => c === 'request'), ['request', 'request']);
vkm.ShowVirtualKeyboard('c', {}, true);
assert.deepStrictEqual(shown, ['a', 'c']);
eval(script);
vkm.ShowVirtualKeyboard('d', {}, false);
assert.deepStrictEqual(targets, ['b', 'd']);
eval(route.replace('__ROUTE__', 'false'));
vkm.ShowVirtualKeyboard('e', {}, false);
assert.deepStrictEqual(shown, ['a', 'c', 'e']);
clearInterval(window.__droiddeckKeyboard.timer);
"""
        (self.dir / "keyboard.js").write_text(agent.KEYBOARD_JS)
        (self.dir / "route.js").write_text(agent.KEYBOARD_ROUTE_JS)
        (self.dir / "harness.js").write_text(harness)
        result = subprocess.run(["node", str(self.dir / "harness.js"), str(self.dir / "keyboard.js"), str(self.dir / "route.js")],
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_no_shared_context_yet(self):
        with patch.object(agent, "cdp_targets", return_value=[{"title": "Steam", "webSocketDebuggerUrl": "ws://127.0.0.1:1/x"}]):
            with self.assertRaises(agent.AgentError) as caught:
                agent.KeyboardWatcher(self.dir).watch()
        self.assertEqual("NO_TARGET", caught.exception.code)

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_page_script_watches_every_window_with_or_without_subscribe(self):
        harness = r"""
const assert = require('assert');
globalThis.window = globalThis;
const script = require('fs').readFileSync(process.argv[2], 'utf8');
const calls = [];
window.droiddeckSteamKeyboard = value => calls.push(value);
const tick = ms => new Promise(done => setTimeout(done, ms));
const value = subscribe => {
  const v = { m_currentValue: false, m_callbacks: [] };
  if (subscribe) v.Subscribe = cb => { v.m_callbacks.push(cb); return { Unsubscribe() {} }; };
  v.set = next => { v.m_currentValue = next; for (const cb of v.m_callbacks) cb(next); };
  return v;
};
(async () => {
  assert.strictEqual(eval(script), false);
  assert.deepStrictEqual(calls, ['false']);
  const main = value(true), overlay = value(false);
  globalThis.SteamUIStore = { WindowStore: { SteamUIWindows: [{ VirtualKeyboardManager: { IsShowingVirtualKeyboard: main } }] } };
  assert.strictEqual(eval(script), false);
  main.set(true);
  await tick(20);
  assert.deepStrictEqual(calls, ['false', 'true']);
  main.set(false);
  await tick(20);
  SteamUIStore.WindowStore.SteamUIWindows.push({}, { VirtualKeyboardManager: { IsShowingVirtualKeyboard: overlay } });
  overlay.m_currentValue = true;
  await tick(700);
  assert.deepStrictEqual(calls, ['false', 'true', 'false', 'true']);
  assert.strictEqual(eval(script), true);
  assert.strictEqual(main.m_callbacks.length, 1);
  clearInterval(window.__droiddeckKeyboard.timer);
})().catch(e => { console.error(e); process.exit(1); });
"""
        (self.dir / "keyboard.js").write_text(agent.KEYBOARD_JS)
        (self.dir / "harness.js").write_text(harness)
        result = subprocess.run(["node", str(self.dir / "harness.js"), str(self.dir / "keyboard.js")],
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)

    @staticmethod
    def capture(call):
        try:
            call()
        except Exception as e:
            return e


class FocusSnapshotTest(unittest.TestCase):
    def test_publication_failure_retries_unknown_and_recovers(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'focus.json'
            watcher = agent.FocusWatcher(path)
            watcher.publish({'focusedApp': 42})
            write_json = agent.write_json
            writes = []

            def write(path, value):
                writes.append(value)
                if len(writes) == 1:
                    raise OSError('unavailable')
                write_json(path, value)

            with patch.object(threading.Thread, 'start'), \
                 patch.object(watcher.changed, 'wait', side_effect=[True, True, True, StopIteration]), \
                 patch.object(agent, 'vr_scene_app', return_value=None), \
                 patch.object(agent, 'focus_snapshot', side_effect=[OSError('unavailable'), OSError('unavailable'), {'focusedApp': 42}]), \
                 patch.object(agent, 'write_json', side_effect=write), \
                 patch.object(agent.time, 'sleep'), \
                 patch.object(agent, 'log'):
                with self.assertRaises(StopIteration):
                    watcher.run()
            self.assertEqual(writes, [{'seq': 2}, {'seq': 2}, {'focusedApp': 42, 'seq': 3}])
            self.assertEqual(json.loads(path.read_text()), {'focusedApp': 42, 'seq': 3})

    def test_successful_snapshot_write_failure_retries(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'focus.json'
            watcher = agent.FocusWatcher(path)
            with patch.object(agent, 'write_json', side_effect=OSError('unavailable')), patch.object(agent, 'log'):
                watcher.publish({'focusedApp': 42})
            self.assertIsNone(watcher.last)
            self.assertEqual(watcher.seq, 0)
            self.assertTrue(watcher.changed.is_set())
            watcher.publish({'focusedApp': 42})
            self.assertEqual(json.loads(path.read_text()), {'focusedApp': 42, 'seq': 1})

    def test_collection_failure_invalidates_and_recovery_republishes(self):
        for error in (OSError('unavailable'), agent.AgentError('X', 'unavailable')):
            with self.subTest(error=type(error).__name__), tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / 'focus.json'
                watcher = agent.FocusWatcher(path)
                snapshot = {'focusedApp': 42, 't': 1}
                watcher.publish(snapshot)
                observed = []

                def collect():
                    observed.append(json.loads(path.read_text()))
                    if len(observed) == 1:
                        raise error
                    return dict(snapshot, t=2)

                with patch.object(threading.Thread, 'start'), \
                     patch.object(watcher.changed, 'wait', side_effect=[True, True, StopIteration]), \
                     patch.object(agent, 'vr_scene_app', return_value=None), \
                     patch.object(agent, 'focus_snapshot', side_effect=collect), \
                     patch.object(agent.time, 'sleep'), \
                     patch.object(agent, 'log'):
                    with self.assertRaises(StopIteration):
                        watcher.run()
                self.assertEqual(observed, [dict(snapshot, seq=1), {'seq': 2}])
                self.assertEqual(json.loads(path.read_text()), {'focusedApp': 42, 't': 2, 'seq': 3})

    def test_unchanged_successful_focus_stays_valid(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'focus.json'
            watcher = agent.FocusWatcher(path)
            watcher.publish({'focusedApp': 769, 't': 1})
            with patch.object(agent, 'write_json') as write:
                watcher.publish({'focusedApp': 769, 't': 100})
            write.assert_not_called()
            self.assertEqual(json.loads(path.read_text()), {'focusedApp': 769, 't': 1, 'seq': 1})


class VrFocusTest(unittest.TestCase):
    def test_scene_dashboard_and_external_focus_changes(self):
        focus = agent.VrSceneFocus()
        self.assertEqual(focus.order([9, 7], [7, 42], 42), [42, 9, 7])
        self.assertIsNone(focus.order([42, 9, 7], [7, 42], 42))
        self.assertEqual(focus.order([42, 9, 7], [7, 42], None), [9, 7])
        self.assertIsNone(focus.order([9, 7], [7], 42))
        self.assertEqual(focus.order([9, 7], [7, 42], 42), [42, 9, 7])
        self.assertIsNone(focus.order([123, 7], [7, 42], None))

    def test_scene_requires_live_server_and_game_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            state = root / 'scene.json'
            for pid in (100, 200):
                (root / str(pid)).mkdir()
            (root / '100/comm').write_text('vrserver\n')
            (root / '200/environ').write_bytes(b'SteamAppId=42\0Other=value\0')
            state.write_text(json.dumps(dict(serverPid=100, scenePid=200, dashboard=False)))
            self.assertEqual(agent.vr_scene_app(state, root), 42)
            state.write_text(json.dumps(dict(serverPid=100, scenePid=200, dashboard=True)))
            self.assertIsNone(agent.vr_scene_app(state, root))
            state.write_text(json.dumps(dict(serverPid=100, scenePid=200, dashboard=False)))
            (root / '100/comm').write_text('other\n')
            self.assertIsNone(agent.vr_scene_app(state, root))
            (root / '100/comm').unlink()
            self.assertIsNone(agent.vr_scene_app(state, root))

    @unittest.skipUnless(_has_signal(36), "host does not support signal 36")
    def test_ignore_profiler_signal_sets_sig_ign_for_signal_36(self):
        previous = signal.getsignal(36)
        self.addCleanup(signal.signal, 36, previous)
        signal.signal(36, signal.SIG_DFL)
        agent.ignore_profiler_signal()
        self.assertEqual(signal.SIG_IGN, signal.getsignal(36))


if __name__ == "__main__":
    unittest.main()
