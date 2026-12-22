import base64
import configparser
import hashlib
import json
import os
from pathlib import Path
import shutil
import socketserver
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
OVERLAY = ROOT / "tools/linuxfs/overlay"
SCRIPT = OVERLAY / "usr/bin/steamos-add-to-steam"
DESKTOP = ROOT / "tools/linuxfs/desktop"
ELF = b"\x7fELF" + bytes(60)


class DevTools(socketserver.ThreadingTCPServer):
    """The two DevTools calls the helper makes, answered as the client's SharedJSContext would."""
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self):
        super().__init__(("127.0.0.1", 0), Page)
        self.port = self.server_address[1]
        self.ready = True
        self.answer = 3000000001
        self.lose_answer = False
        self.delay = 0
        self.added = []
        self.active = self.most_active = 0
        self.guard = threading.Lock()

    def evaluate(self, expression):
        if "AddShortcut" not in expression:
            return {"result": {"value": self.ready}}
        with self.guard:
            self.active += 1
            self.most_active = max(self.most_active, self.active)
        time.sleep(self.delay)
        with self.guard:
            self.active -= 1
            self.added.append(expression)
        if self.answer is None:
            return {"result": {}, "exceptionDetails": {"text": "Uncaught (in promise)"}}
        return {"result": {"value": self.answer}}


class Page(socketserver.StreamRequestHandler):
    def frame(self):
        size = self.rfile.read(2)[1] & 0x7F
        if size == 126:
            size = struct.unpack(">H", self.rfile.read(2))[0]
        mask = self.rfile.read(4)
        return bytes(b ^ mask[i % 4] for i, b in enumerate(self.rfile.read(size)))

    def handle(self):
        path = self.rfile.readline().split()[1]
        headers = {}
        while (line := self.rfile.readline().strip()):
            key, _, value = line.partition(b":")
            headers[key.lower()] = value.strip()
        if path == b"/json":
            body = json.dumps([{"title": "SharedJSContext", "webSocketDebuggerUrl":
                                "ws://127.0.0.1:%d/page" % self.server.port}]).encode()
            self.wfile.write(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            return
        accept = base64.b64encode(hashlib.sha1(
            headers[b"sec-websocket-key"] + b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest())
        self.wfile.write(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                         b"Sec-WebSocket-Accept: " + accept + b"\r\n\r\n")
        expression = json.loads(self.frame())["params"]["expression"]
        result = self.server.evaluate(expression)
        if self.server.lose_answer and "AddShortcut" in expression:
            return
        data = json.dumps({"id": 1, "result": result}).encode()
        self.wfile.write(b"\x81\x7e" + struct.pack(">H", len(data)) + data)


class AddToSteamTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, True)
        self.home = self.root / "home"
        self.home.mkdir()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        for name in ("droiddeck-open", "droiddeck-agent"):
            shutil.copy(OVERLAY / "usr/local/bin" / name, self.bin / name)
        self.notices = self.root / "notices"
        self.command("notify-send", '#!/bin/sh\nshift 4\nprintf "%%s|%%s\\n" "$@" >> "%s"\n' % self.notices)
        self.launched = self.root / "launched"
        self.command("droiddeck-steam-launch", '#!/bin/sh\necho "$@" >> "%s"\nexit 69\n' % self.launched)
        self.script = self.root / "steamos-add-to-steam"
        self.script.write_text(SCRIPT.read_text().replace('BIN = "/usr/local/bin"', 'BIN = "%s"' % self.bin))
        self.env = {"HOME": str(self.home), "PATH": "%s:%s" % (self.bin, os.environ["PATH"]), "DD_DESKTOP": "1",
                    "DBUS_SESSION_BUS_ADDRESS": "unix:path=/nonexistent", "PYTHONDONTWRITEBYTECODE": "1"}
        self.steam = DevTools()
        self.addCleanup(self.steam.server_close)
        self.addCleanup(self.steam.shutdown)
        threading.Thread(target=self.steam.serve_forever, args=(0.02,), daemon=True).start()

    def command(self, name, body):
        path = self.bin / name
        path.write_text(body)
        path.chmod(0o755)

    def start_steam(self, home=None):
        process = subprocess.Popen(["sleep", "60"], env={"PATH": os.environ["PATH"],
                                                         "DD_CDP_PORT": str(self.steam.port)})
        self.addCleanup(process.wait)
        self.addCleanup(process.kill)
        folder = (home or self.home) / ".steam"
        folder.mkdir(parents=True)
        os.mkfifo(folder / "steam.pipe")
        (folder / "steam.pid").write_text("%d\n" % process.pid)

    def file(self, name, data, mode=0o755):
        path = self.root / "files" / name
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(data)
        path.chmod(mode)
        return path

    def run_script(self, *args):
        return subprocess.run([sys.executable, str(self.script), "-ui", *map(str, args)], env=self.env,
                              capture_output=True, text=True, timeout=60)

    def notice(self):
        return self.notices.read_text().splitlines()[-1] if self.notices.exists() else ""

    def test_every_supported_kind_goes_to_the_running_client_by_its_own_path(self):
        self.start_steam()
        files = [self.file("Tool.desktop", b"[Desktop Action new]\nName=New\n[Desktop Entry]\nType=Application\nName[de]=Werkzeug\nName = My Tool\nExec=tool\n", 0o644),
                 self.file("setup.exe", b"MZ" + bytes(62), 0o644),
                 self.file("game", ELF),
                 self.file("App.AppImage", ELF[:8] + b"AI\x02" + bytes(53)),
                 self.file("start.sh", b"echo hi\n")]
        for path in files:
            with self.subTest(path.name):
                result = self.run_script(path)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(json.dumps(str(path)), self.steam.added[-1])
                self.assertEqual(self.notice(), "Added to Steam|" + ("My Tool" if path.suffix == ".desktop" else path.name))
        self.assertEqual(len(self.steam.added), len(files))
        self.assertFalse(self.launched.exists())

    def test_a_file_steam_cannot_start_is_refused_before_steam_is_asked(self):
        self.start_steam()
        cases = [(self.file("notes.txt", b"hello\n"), "Unsupported file type."),
                 (self.file("d3d11.dll", b"MZ" + bytes(62)), "Unsupported file type."),
                 (self.file("setup.msi", b"\xd0\xcf\x11\xe0"), "Unsupported file type."),
                 (self.file("fake.desktop", b"hello\n"), "Unsupported file type."),
                 (self.file("locked", ELF, 0o644), "The file is not executable."),
                 (self.root / "files/missing", "File not found."),
                 (self.root / "files", "Unsupported file type.")]
        for path, reason in cases:
            with self.subTest(path.name):
                self.assertEqual(self.run_script(path).returncode, 1)
                self.assertEqual(self.notice(), "Could not add %s to Steam|%s" % (path.name, reason))
        self.assertEqual(self.steam.added, [])

    def test_a_file_name_that_is_not_text_is_refused(self):
        self.start_steam()
        path = os.fsencode(self.root) + b"/bad\xff.sh"
        with open(path, "wb"):
            pass
        os.chmod(path, 0o755)
        result = subprocess.run([sys.executable, str(self.script), path], env=self.env, capture_output=True, timeout=60)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("Steam cannot read this file name.", self.notice())
        self.assertEqual(self.steam.added, [])

    @unittest.skipUnless(shutil.which("node"), "needs node")
    def test_steam_receives_special_characters_unchanged(self):
        self.start_steam()
        path = self.file("a 'b' \"c\" `d` ${e} \\ %20 é\u2028\n.sh", b"echo\n")
        self.assertEqual(self.run_script(path).returncode, 0)
        script = ("globalThis.appStore={m_bIsInitialized:%s};let seen=null;"
                  "globalThis.SteamClient={Apps:{AddShortcut:async(...a)=>{seen=a;return 7}}};"
                  "(%s).then(r=>console.log(JSON.stringify([r,seen])))")
        run = lambda ready: json.loads(subprocess.run(
            ["node", "-"], input=script % (ready, self.steam.added[0]), capture_output=True, text=True, check=True).stdout)
        self.assertEqual(run("true"), [7, [path.stem, str(path), "", ""]])
        self.assertEqual(run("false"), ["not ready", None])

    def test_two_additions_at_once_are_both_added_one_after_the_other(self):
        self.start_steam()
        self.steam.delay = 0.3
        files = [self.file("one.sh", b"echo\n"), self.file("two.sh", b"echo\n")]
        jobs = [subprocess.Popen([sys.executable, str(self.script), str(path)], env=self.env,
                                 stderr=subprocess.DEVNULL) for path in files]
        self.assertEqual([job.wait(60) for job in jobs], [0, 0])
        self.assertEqual(self.steam.most_active, 1)
        for path in files:
            self.assertEqual(sum(json.dumps(str(path)) in sent for sent in self.steam.added), 1)

    def test_steam_is_started_when_it_is_closed_and_asked_once_it_is_ready(self):
        self.steam.ready = False
        helper = self.root / "start.py"
        helper.write_text("import os, sys, time\nfolder = sys.argv[1]\nos.makedirs(folder)\n"
                          "os.mkfifo(folder + '/steam.pipe')\n"
                          "open(folder + '/steam.pid', 'w').write(str(os.getpid()))\ntime.sleep(20)\n")
        self.command("droiddeck-steam-launch", '#!/bin/sh\necho "$@" >> "%s"\nexport DD_CDP_PORT=%d\nexec "%s" "%s" "%s"\n'
                     % (self.launched, self.steam.port, sys.executable, helper, self.home / ".steam"))
        path = self.file("game.sh", b"echo\n")
        job = subprocess.Popen([sys.executable, str(self.script), str(path)], env=self.env, stderr=subprocess.DEVNULL)
        pid_file = self.home / ".steam/steam.pid"
        deadline = time.monotonic() + 20
        while not (pid_file.exists() and pid_file.read_text()) and time.monotonic() < deadline:
            time.sleep(0.05)
        self.addCleanup(os.kill, int(pid_file.read_text()), 9)
        time.sleep(1.5)
        self.assertIsNone(job.poll())
        self.assertEqual(self.steam.added, [])
        self.assertEqual(self.notice(), "Waiting for Steam|game.sh will be added when Steam is ready.")
        self.steam.ready = True
        self.assertEqual(job.wait(30), 0)
        self.assertEqual(len(self.steam.added), 1)
        self.assertEqual(self.launched.read_text(), "desktop\n")

    def test_steam_that_does_not_start_is_reported(self):
        self.assertEqual(self.run_script(self.file("game.sh", b"echo\n")).returncode, 1)
        self.assertEqual(self.notice(), "Could not add game.sh to Steam|Steam did not start.")

    def test_outside_the_desktop_steam_is_never_started(self):
        self.env.pop("DD_DESKTOP")
        self.assertEqual(self.run_script(self.file("game.sh", b"echo\n")).returncode, 1)
        self.assertEqual(self.notice(), "Could not add game.sh to Steam|Steam is not running.")
        self.assertFalse(self.launched.exists())

    def test_a_refusal_is_reported(self):
        self.start_steam()
        self.steam.answer = None
        self.assertEqual(self.run_script(self.file("game.sh", b"echo\n")).returncode, 1)
        self.assertEqual(self.notice(), "Could not add game.sh to Steam|Steam could not add it.")

    def test_a_lost_answer_is_never_sent_again(self):
        self.start_steam()
        self.steam.lose_answer = True
        self.assertEqual(self.run_script(self.file("game.sh", b"echo\n")).returncode, 1)
        self.assertIn("Check your library before trying again.", self.notice())
        self.assertEqual(len(self.steam.added), 1)

    def test_the_x86_64_client_is_found_in_its_own_home(self):
        self.env.update(DD_STEAM_CLIENT_ARCH="x86_64", DD_X64_HOME=str(self.root / "x64"))
        self.start_steam(self.root / "x64")
        self.assertEqual(self.run_script(self.file("game.sh", b"echo\n")).returncode, 0)
        self.assertEqual(len(self.steam.added), 1)


class MenuTest(unittest.TestCase):
    def entry(self, name):
        parser = configparser.ConfigParser(interpolation=None)
        parser.optionxform = str
        parser.read(DESKTOP / name)
        return parser

    def test_files_and_menu_entries_offer_the_same_action(self):
        for name in ("droiddeck-add-to-steam-files.desktop", "droiddeck-add-to-steam-menu.desktop"):
            entry = self.entry(name)
            self.assertEqual(entry["Desktop Entry"]["Actions"], "addToSteam")
            self.assertEqual(dict(entry["Desktop Action addToSteam"]), {
                "Name": "Add to Steam", "Icon": "steam", "Exec": "/usr/bin/steamos-add-to-steam -ui %f"})

    def test_the_app_ships_and_installs_them(self):
        sys.path.insert(0, str(ROOT / "tools/release"))
        self.addCleanup(sys.path.remove, str(ROOT / "tools/release"))
        import check_session_assets
        shipped = check_session_assets.helper_assets()
        source = (ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt").read_text()
        for path, target in (
                (DESKTOP / "droiddeck-add-to-steam-files.desktop", "usr/share/kio/servicemenus/droiddeck-add-to-steam.desktop"),
                (DESKTOP / "droiddeck-add-to-steam-menu.desktop", "usr/share/plasma/kickeractions/droiddeck-add-to-steam.desktop"),
                (SCRIPT, "usr/bin/steamos-add-to-steam")):
            self.assertEqual(shipped[path], "assets/linuxfs/" + target)
            self.assertIn('"%s" to "%s"' % (target, target), source)


if __name__ == "__main__":
    unittest.main()
