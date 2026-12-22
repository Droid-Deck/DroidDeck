"""Exercise the text bridge through a real X11 client and Xutf8LookupString."""
import ctypes
import ctypes.util
import locale
import os
import runpy
import select
import shutil
import signal
import socket
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from types import SimpleNamespace

HELPER = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-text-input"
XVFB = shutil.which("Xvfb")
FOCUS_PROPERTY = b"GAMESCOPE_KEYBOARD_FOCUS_DISPLAY"
SAMPLE = "中文ABC123，。é😀"
MAX_TEXT = 65536
ACK_OK = b"\x01"
ACK_FAILED = b"\x00"
ACK_PARTIAL = b"\x02"

KEY_PRESS_MASK = 1 << 0
KEY_RELEASE_MASK = 1 << 1
STRUCTURE_NOTIFY_MASK = 1 << 17
KEY_PRESS = 2
KEY_RELEASE = 3
MAP_NOTIFY = 19
MAPPING_NOTIFY = 34
REVERT_TO_PARENT = 2
PROPERTY_REPLACE = 0
INPUT_STYLE = 0x0408  # XIMPreeditNothing | XIMStatusNothing
LC_ALL = 6  # glibc
CODESET = 14  # glibc
KEYSYM_BACKSPACE = 0xff08
KEYSYM_RETURN = 0xff0d

_X11 = None


class XKeyEvent(ctypes.Structure):
    _fields_ = [
        ("type", ctypes.c_int),
        ("serial", ctypes.c_ulong),
        ("send_event", ctypes.c_int),
        ("display", ctypes.c_void_p),
        ("window", ctypes.c_ulong),
        ("root", ctypes.c_ulong),
        ("subwindow", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("x", ctypes.c_int),
        ("y", ctypes.c_int),
        ("x_root", ctypes.c_int),
        ("y_root", ctypes.c_int),
        ("state", ctypes.c_uint),
        ("keycode", ctypes.c_uint),
        ("same_screen", ctypes.c_int),
    ]


class XModifierKeymap(ctypes.Structure):
    _fields_ = [
        ("max_keypermod", ctypes.c_int),
        ("modifiermap", ctypes.POINTER(ctypes.c_ubyte)),
    ]


def _load_x11():
    lib = ctypes.CDLL(ctypes.util.find_library("X11") or "libX11.so.6")
    lib.XInitThreads.restype = ctypes.c_int
    lib.XInitThreads()  # the consumer reads events in its own thread
    lib.XOpenDisplay.argtypes = [ctypes.c_char_p]
    lib.XOpenDisplay.restype = ctypes.c_void_p
    lib.XCloseDisplay.argtypes = [ctypes.c_void_p]
    lib.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
    lib.XDefaultRootWindow.restype = ctypes.c_ulong
    lib.XCreateSimpleWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                                        ctypes.c_uint, ctypes.c_uint, ctypes.c_uint, ctypes.c_ulong,
                                        ctypes.c_ulong]
    lib.XCreateSimpleWindow.restype = ctypes.c_ulong
    lib.XDestroyWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
    lib.XSelectInput.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_long]
    lib.XMapWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
    lib.XSetInputFocus.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
    lib.XSync.argtypes = [ctypes.c_void_p, ctypes.c_int]
    lib.XPending.argtypes = [ctypes.c_void_p]
    lib.XPending.restype = ctypes.c_int
    lib.XNextEvent.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    lib.XConnectionNumber.argtypes = [ctypes.c_void_p]
    lib.XConnectionNumber.restype = ctypes.c_int
    lib.XSetLocaleModifiers.argtypes = [ctypes.c_char_p]
    lib.XOpenIM.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
    lib.XOpenIM.restype = ctypes.c_void_p
    lib.XCreateIC.restype = ctypes.c_void_p
    lib.XDestroyIC.argtypes = [ctypes.c_void_p]
    lib.XCloseIM.argtypes = [ctypes.c_void_p]
    lib.Xutf8LookupString.argtypes = [ctypes.c_void_p, ctypes.POINTER(XKeyEvent),
                                      ctypes.POINTER(ctypes.c_char), ctypes.c_int,
                                      ctypes.POINTER(ctypes.c_ulong),
                                      ctypes.POINTER(ctypes.c_int)]
    lib.Xutf8LookupString.restype = ctypes.c_int
    lib.XDisplayKeycodes.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_int),
                                     ctypes.POINTER(ctypes.c_int)]
    lib.XRefreshKeyboardMapping.argtypes = [ctypes.c_void_p]
    lib.XGetKeyboardMapping.argtypes = [ctypes.c_void_p, ctypes.c_ubyte, ctypes.c_int,
                                        ctypes.POINTER(ctypes.c_int)]
    lib.XGetKeyboardMapping.restype = ctypes.POINTER(ctypes.c_ulong)
    lib.XQueryKeymap.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    lib.XFree.argtypes = [ctypes.c_void_p]
    lib.XGetModifierMapping.argtypes = [ctypes.c_void_p]
    lib.XGetModifierMapping.restype = ctypes.POINTER(XModifierKeymap)
    lib.XFreeModifiermap.argtypes = [ctypes.POINTER(XModifierKeymap)]
    lib.XFreeModifiermap.restype = ctypes.c_int
    lib.XInternAtom.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int]
    lib.XInternAtom.restype = ctypes.c_ulong
    lib.XChangeProperty.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong,
                                    ctypes.c_int, ctypes.c_int, ctypes.c_void_p, ctypes.c_int]
    return lib


def libx11():
    global _X11
    if _X11 is None:
        _X11 = _load_x11()
    return _X11


class XTextConsumer:
    """An ordinary X11 client: it owns a focused window and keeps reading the key events the
    bridge injects, converting each one through its own input context."""

    def __init__(self, lib, display):
        self.lib = lib
        self.lock = threading.Lock()
        self._text = b""
        self._presses = []
        self._releases = []
        self._keysyms = []
        self._stopped = threading.Event()
        self._thread = None
        self._im = None
        self._ic = None
        self._dpy = lib.XOpenDisplay(display.encode())
        if not self._dpy:
            raise RuntimeError("the test client cannot open X display " + display)
        try:
            self._window = lib.XCreateSimpleWindow(self._dpy, lib.XDefaultRootWindow(self._dpy),
                                                   0, 0, 200, 100, 0, 0, 0)
            lib.XSelectInput(self._dpy, self._window,
                             KEY_PRESS_MASK | KEY_RELEASE_MASK | STRUCTURE_NOTIFY_MASK)
            lib.XMapWindow(self._dpy, self._window)
            self._wait_for_map(display)
            lib.XSetInputFocus(self._dpy, self._window, REVERT_TO_PARENT, 0)
            lib.XSync(self._dpy, False)
            self.snapshot = self.keymap()
            self._open_input_context()
        except Exception:
            self.close()
            raise

    def _wait_for_map(self, display):
        event = ctypes.create_string_buffer(192)
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            if self.lib.XPending(self._dpy):
                self.lib.XNextEvent(self._dpy, ctypes.cast(event, ctypes.c_void_p))
                if ctypes.cast(event, ctypes.POINTER(XKeyEvent)).contents.type == MAP_NOTIFY:
                    return
            else:
                select.select([self.lib.XConnectionNumber(self._dpy)], [], [], 0.05)
        raise RuntimeError("the test client window never became viewable on " + display)

    def _open_input_context(self):
        locale.setlocale(locale.LC_CTYPE, "C.UTF-8")
        self.lib.XSetLocaleModifiers(b"@im=none")
        self._im = self.lib.XOpenIM(self._dpy, None, None, None)
        if not self._im:
            raise RuntimeError("Xlib has no input method here, so Xutf8LookupString cannot run")
        self._ic = self.lib.XCreateIC(ctypes.c_void_p(self._im),
                                      ctypes.c_char_p(b"inputStyle"), ctypes.c_ulong(INPUT_STYLE),
                                      ctypes.c_char_p(b"clientWindow"), ctypes.c_ulong(self._window),
                                      ctypes.c_char_p(b"focusWindow"), ctypes.c_ulong(self._window),
                                      ctypes.c_void_p(0))
        if not self._ic:
            raise RuntimeError("Xlib refused an input context for Xutf8LookupString")
        self.lib.XSync(self._dpy, False)

    def start(self):
        self._thread = threading.Thread(target=self._pump, daemon=True)
        self._thread.start()

    def _pump(self):
        event = ctypes.create_string_buffer(192)
        raw = ctypes.cast(event, ctypes.c_void_p)
        fd = self.lib.XConnectionNumber(self._dpy)
        while not self._stopped.is_set():
            try:
                pending = self.lib.XPending(self._dpy)
            except (OSError, ValueError):
                return
            if not pending:
                try:
                    readable, _, _ = select.select([fd], [], [], 0.05)
                except (OSError, ValueError):
                    return
                if not readable:
                    continue
            while self.lib.XPending(self._dpy):
                self.lib.XNextEvent(self._dpy, raw)
                if ctypes.cast(event, ctypes.POINTER(ctypes.c_int)).contents.value == MAPPING_NOTIFY:
                    self.lib.XRefreshKeyboardMapping(raw)
                    continue
                key = ctypes.cast(event, ctypes.POINTER(XKeyEvent))
                if key.contents.type == KEY_PRESS:
                    self._press(key)
                elif key.contents.type == KEY_RELEASE:
                    with self.lock:
                        self._releases.append(key.contents.keycode)

    def _press(self, key):
        buffer = ctypes.create_string_buffer(64)
        keysym = ctypes.c_ulong(0)
        status = ctypes.c_int(0)
        count = self.lib.Xutf8LookupString(ctypes.c_void_p(self._ic), key, buffer, len(buffer),
                                           ctypes.byref(keysym), ctypes.byref(status))
        with self.lock:
            self._presses.append(key.contents.keycode)
            self._keysyms.append(keysym.value)
            if count > 0:
                self._text += buffer.raw[:count]

    def wait_for(self, count, timeout=10):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            with self.lock:
                if len(self._presses) >= count and len(self._releases) >= count:
                    return True
            time.sleep(0.01)
        with self.lock:
            return len(self._presses) >= count and len(self._releases) >= count

    def counts(self):
        with self.lock:
            return len(self._presses), len(self._releases)

    def press_count(self):
        with self.lock:
            return len(self._presses)

    def press_keycodes(self):
        with self.lock:
            return sorted(self._presses)

    def release_keycodes(self):
        with self.lock:
            return sorted(self._releases)

    def keysyms(self):
        with self.lock:
            return list(self._keysyms)

    def text(self):
        with self.lock:
            raw = self._text
        try:
            return raw.decode("utf-8")
        except UnicodeDecodeError as error:
            raise AssertionError("the X11 client derived %r, which is not UTF-8: %s" % (raw, error))

    def keymap(self):
        first = ctypes.c_int(0)
        maximum = ctypes.c_int(0)
        self.lib.XDisplayKeycodes(self._dpy, ctypes.byref(first), ctypes.byref(maximum))
        count = maximum.value - first.value + 1
        per = ctypes.c_int(0)
        symbols = self.lib.XGetKeyboardMapping(self._dpy, first.value, count, ctypes.byref(per))
        if not symbols:
            raise RuntimeError("XGetKeyboardMapping returned nothing")
        values = [symbols[index] for index in range(count * per.value)]
        self.lib.XFree(ctypes.cast(symbols, ctypes.c_void_p))
        return (first.value, per.value, values)

    def modifier_codes(self):
        """Keycodes the server treats as modifiers; they are never replaceable."""
        mapping = self.lib.XGetModifierMapping(self._dpy)
        if not mapping:
            return set()
        try:
            width = mapping.contents.max_keypermod
            keys = mapping.contents.modifiermap
            return {keys[index] for index in range(8 * width) if keys[index]}
        finally:
            self.lib.XFreeModifiermap(mapping)

    def pressed_keys(self):
        keys = ctypes.create_string_buffer(32)
        self.lib.XQueryKeymap(self._dpy, ctypes.cast(keys, ctypes.c_void_p))
        return [index * 8 + bit for index in range(32) for bit in range(8)
                if keys.raw[index] >> bit & 1]

    def close(self):
        self._stopped.set()
        if self._thread is not None:
            self._thread.join(5)
            self._thread = None
        if self._ic:
            self.lib.XDestroyIC(ctypes.c_void_p(self._ic))
            self._ic = None
        if self._im:
            self.lib.XCloseIM(ctypes.c_void_p(self._im))
            self._im = None
        if self._dpy:
            if getattr(self, "_window", None):
                self.lib.XDestroyWindow(self._dpy, self._window)
            self.lib.XCloseDisplay(self._dpy)
            self._dpy = None


class XRoot:
    """Publishes the session properties the bridge reads from the main display's root window."""

    def __init__(self, lib, display):
        self.lib = lib
        self._dpy = lib.XOpenDisplay(display.encode())
        if not self._dpy:
            raise RuntimeError("the test client cannot open X display " + display)
        self.root = lib.XDefaultRootWindow(self._dpy)

    def set_string(self, name, value):
        data = ctypes.create_string_buffer(value, len(value))
        self.lib.XChangeProperty(self._dpy, self.root, self._atom(name), self._atom(b"STRING"),
                                 8, PROPERTY_REPLACE, ctypes.cast(data, ctypes.c_void_p), len(value))
        self.lib.XSync(self._dpy, False)

    def set_packed_cardinals(self, name, value):
        # gamescope 3.16.29 stores the display string's bytes packed into CARDINALs, little endian.
        padded = value + b"\0" * (-len(value) % 4)
        words = [int.from_bytes(padded[start:start + 4], "little") for start in range(0, len(padded), 4)]
        data = (ctypes.c_ulong * len(words))(*words)
        self.lib.XChangeProperty(self._dpy, self.root, self._atom(name), self._atom(b"CARDINAL"),
                                 32, PROPERTY_REPLACE, ctypes.cast(data, ctypes.c_void_p), len(words))
        self.lib.XSync(self._dpy, False)

    def _atom(self, name):
        return self.lib.XInternAtom(self._dpy, name, 0)

    def close(self):
        if self._dpy:
            self.lib.XCloseDisplay(self._dpy)
            self._dpy = None


LAUNCHER = (
    "import subprocess, sys, time\n"
    "child = subprocess.Popen([sys.executable, sys.argv[1], sys.argv[2]])\n"
    "open(sys.argv[3], 'w').write(str(child.pid))\n"
    "time.sleep(120)\n"
)


@unittest.skipUnless(XVFB, "Xvfb is not installed")
class TextInputTest(unittest.TestCase):
    maxDiff = 8000

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.dir = Path(self.temp.name)
        self.log = self.dir / "helper.log"
        self.bin = self.dir / "bin"
        self.bin.mkdir()
        try:
            self.lib = libx11()
        except OSError as error:
            self.fail("libX11 is missing, so no X11 client can check the bridge: %s" % error)

    def start_display(self):
        for number in range(90, 140):
            path = Path("/tmp/.X11-unix/X%d" % number)
            if path.exists():
                continue
            process = subprocess.Popen(
                [XVFB, ":%d" % number, "-screen", "0", "320x240x24", "-nolisten", "tcp"],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            self.addCleanup(self.stop_display, process)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                if path.exists():
                    return ":%d" % number
                if process.poll() is not None:
                    break
                time.sleep(0.02)
        self.fail("no Xvfb display could be started")

    @staticmethod
    def stop_display(process):
        if process.poll() is not None:
            return
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)

    def consume(self, display):
        try:
            consumer = XTextConsumer(self.lib, display)
        except RuntimeError as error:
            self.fail(str(error))
        self.addCleanup(consumer.close)
        consumer.start()
        return consumer

    def start_helper(self, socket_path, display, game_display=None):
        self.assertTrue(HELPER.is_file(),
                        "the text bridge %s does not exist; the helper never started" % HELPER)
        env = dict(os.environ)
        env["DISPLAY"] = display
        # The helper finds xclip through PATH; each test decides whether it exists.
        env["PATH"] = str(self.bin)
        env.pop("STEAM_GAME_DISPLAY_0", None)
        if game_display is not None:
            env["STEAM_GAME_DISPLAY_0"] = game_display
        stream = open(self.log, "wb")
        self.addCleanup(stream.close)
        process = subprocess.Popen([sys.executable, str(HELPER), str(socket_path)], env=env,
                                   stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT)
        self.addCleanup(self.stop_helper, process)
        self.wait_for_socket(process, socket_path)
        return process

    @staticmethod
    def stop_helper(process):
        if process.poll() is not None:
            return
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)

    def wait_for_socket(self, process, socket_path, timeout=10):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if process.poll() is not None:
                self.fail("the text bridge exited with %s before serving %s; output: %r"
                          % (process.returncode, socket_path.name, self.output()))
            if self.listening(socket_path):
                return
            time.sleep(0.02)
        self.fail("the text bridge never listened on %s; output: %r"
                  % (socket_path.name, self.output()))

    @staticmethod
    def listening(socket_path):
        try:
            info = socket_path.lstat()
        except OSError:
            return False
        if not stat.S_ISSOCK(info.st_mode):
            return False
        probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            probe.settimeout(0.5)
            probe.connect(str(socket_path))
        except OSError:
            return False
        finally:
            probe.close()
        return True

    def output(self):
        try:
            return self.log.read_text(errors="replace")[-2000:]
        except OSError:
            return ""

    def output_bytes(self):
        try:
            return self.log.read_bytes()
        except OSError:
            return b""

    def frame(self, socket_path, payload, timeout=15, shutdown=False):
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(client.close)
        client.settimeout(timeout)
        client.connect(str(socket_path))
        client.sendall(payload)
        if shutdown:
            client.shutdown(socket.SHUT_WR)
        ack = b""
        while len(ack) < 1:
            try:
                chunk = client.recv(1)
            except socket.timeout:
                self.fail("the bridge did not answer within %s seconds" % timeout)
            if not chunk:
                break
            ack += chunk
        try:
            tail = client.recv(1)
        except socket.timeout:
            self.fail("the bridge kept the connection open after answering %r" % ack)
        self.assertEqual(b"", tail, "the bridge sent more than its one answer")
        return ack

    def commit(self, socket_path, text, timeout=15):
        payload = text if isinstance(text, bytes) else text.encode()
        return self.frame(socket_path, struct.pack(">I", len(payload)) + payload, timeout)

    def test_exact_unicode_reaches_a_real_x11_client(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        self.assertEqual(ACK_OK, self.commit(socket_path, SAMPLE), "the bridge did not accept the text")
        self.assertTrue(consumer.wait_for(len(SAMPLE)),
                        "the X11 client saw %d presses and %d releases of the %d key pairs the text needs"
                        % (consumer.counts() + (len(SAMPLE),)))
        self.assertEqual(SAMPLE, consumer.text())
        self.assertEqual(consumer.press_keycodes(), consumer.release_keycodes(),
                         "a key was pressed without its release")
        self.stop_helper(process)
        self.assertEqual([], consumer.pressed_keys(), "the bridge left keys held down")
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "the bridge did not restore the keyboard map")
        self.assertNotIn(SAMPLE.encode(), self.output_bytes(), "the bridge logged the text it typed")

    def provide_xclip(self, output):
        # Absolute interpreter path: the helper's PATH holds only this folder,
        # so a shell script could not find cat (or anything else).
        script = self.bin / "xclip"
        script.write_text("#!%s\nimport sys\nopen(%r, 'wb').write(sys.stdin.buffer.read())\n"
                          "open(%r, 'w').write(' '.join(sys.argv[1:]))\n"
                          % (sys.executable, str(output), str(output) + ".args"))
        script.chmod(0o755)

    def test_non_ascii_text_is_pasted_into_an_x11_client(self):
        display = self.start_display()
        consumer = self.consume(display)
        clipboard = self.dir / "clipboard.txt"
        self.provide_xclip(clipboard)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        self.assertEqual(ACK_OK, self.commit(socket_path, SAMPLE))
        self.assertTrue(consumer.wait_for(2),
                        "the X11 client saw no Ctrl+V for the pasted text")
        self.assertEqual([37, 55], consumer.press_keycodes(),
                         "the text must be pasted with Ctrl+V, not typed as keysyms")
        self.assertEqual([37, 55], consumer.release_keycodes(),
                         "a key was pressed without its release")
        self.assertEqual(SAMPLE, clipboard.read_text(),
                         "the text was not published on the CLIPBOARD selection")
        self.stop_helper(process)
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "the bridge changed the keyboard map")
        self.assertEqual([], consumer.pressed_keys(), "the bridge left keys held down")

    def test_forward_delete_stays_on_the_keycode_path(self):
        display = self.start_display()
        consumer = self.consume(display)
        clipboard = self.dir / "clipboard.txt"
        self.provide_xclip(clipboard)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        self.assertEqual(ACK_OK, self.commit(socket_path, "\x7f"),
                         "the bridge did not accept Forward Delete")
        self.assertTrue(consumer.wait_for(1),
                        "the X11 client saw no key press for Forward Delete")
        self.assertEqual([0xffff], consumer.keysyms(),
                         "Forward Delete must still reach the client as XK_Delete")
        self.assertFalse(clipboard.exists(),
                         "Forward Delete must not be published on the clipboard")
        self.stop_helper(process)

    def test_controls_in_a_mixed_frame_still_arrive_as_keys(self):
        display = self.start_display()
        consumer = self.consume(display)
        clipboard = self.dir / "clipboard.txt"
        self.provide_xclip(clipboard)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        self.assertEqual(ACK_OK, self.commit(socket_path, "中文\r"),
                         "the bridge did not accept a mixed frame")
        self.assertTrue(consumer.wait_for(3),
                        "the X11 client saw no Ctrl+V and Return for the mixed frame")
        self.assertEqual("中文", clipboard.read_text(),
                         "only the text run of the frame belongs on the clipboard")
        self.assertEqual(KEYSYM_RETURN, consumer.keysyms()[-1],
                         "the newline in a mixed frame must still arrive as XK_Return")
        self.stop_helper(process)

    def test_adjacent_commits_reach_the_client_in_order(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        for text in ("中文", " ", "abc"):
            self.assertEqual(ACK_OK, self.commit(socket_path, text),
                             "the bridge did not accept %r" % text)
        expected = "中文 abc"
        self.assertTrue(consumer.wait_for(len(expected)),
                        "the X11 client saw %d presses and %d releases of the %d key pairs the text needs"
                        % (consumer.counts() + (len(expected),)))
        self.assertEqual(expected, consumer.text())
        self.stop_helper(process)
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "the bridge did not restore the keyboard map")
        self.assertEqual([], consumer.pressed_keys(), "the bridge left keys held down")

    def test_chinese_then_backspace_then_return_are_real_keysyms(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        for text in ("中文", "\b", "\r"):
            self.assertEqual(ACK_OK, self.commit(socket_path, text),
                             "the bridge did not accept %r" % text)
        self.assertTrue(consumer.wait_for(4),
                        "the X11 client saw %d presses and %d releases of the 4 key pairs the text needs"
                        % consumer.counts())
        self.assertEqual([0x01000000|ord("中"),0x01000000|ord("文"),KEYSYM_BACKSPACE,KEYSYM_RETURN],
                         consumer.keysyms(),
                         "the soft controls must reach the client as real keysyms after the text")
        self.assertEqual("中文\b\r", consumer.text(),
                         "Xutf8LookupString is a raw lookup, not an editor; the controls stay literal")
        self.assertEqual(consumer.press_keycodes(), consumer.release_keycodes(),
                         "a key was pressed without its release")
        self.stop_helper(process)
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "the bridge did not restore the keyboard map")
        self.assertEqual([], consumer.pressed_keys(), "the bridge left keys held down")

    def test_malformed_frames_are_refused_and_the_next_text_still_works(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        frames = {
            "invalid utf8": (struct.pack(">I", 2) + b"\xff\xfe", False),
            "surrogate": (struct.pack(">I", 3) + b"\xed\xa0\x80", False),
            "nul": (struct.pack(">I", 3) + b"a\x00b", False),
            "empty text": (struct.pack(">I", 0), False),
            "over the size limit": (struct.pack(">I", MAX_TEXT + 1), False),
            "little endian length": (struct.pack("<I", 5) + b"hello", False),
            "truncated body": (struct.pack(">I", 10) + b"abc", True),
        }
        for name, (payload, shutdown) in frames.items():
            with self.subTest(name):
                self.assertEqual(ACK_FAILED, self.frame(socket_path, payload, shutdown=shutdown),
                                 "%s must be refused with ACK 0" % name)
        time.sleep(0.3)
        self.assertEqual(0, consumer.press_count(), "a refused request still injected keys")
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "a refused request changed the keyboard map")
        self.assertEqual(ACK_OK, self.commit(socket_path, SAMPLE))
        self.assertTrue(consumer.wait_for(len(SAMPLE)),
                        "the bridge stopped serving after refusing a request")
        self.assertEqual(SAMPLE, consumer.text())
        self.stop_helper(process)
        self.assertEqual([], consumer.pressed_keys())
        self.assertEqual(consumer.snapshot, consumer.keymap())

    def test_stable_mappings_survive_a_delayed_consumer(self):
        display = self.start_display()
        try:
            consumer = XTextConsumer(self.lib, display)
        except RuntimeError as error:
            self.fail(str(error))
        self.addCleanup(consumer.close)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        later = "更多"
        self.assertEqual(ACK_OK, self.commit(socket_path, SAMPLE),
                         "the bridge did not accept the first frame")
        self.assertEqual(ACK_OK, self.commit(socket_path, later),
                         "the bridge did not accept the second frame")
        # Delay event lookup until both commits have been acknowledged.
        consumer.start()
        expected = SAMPLE + later
        self.assertTrue(consumer.wait_for(len(expected)),
                        "the X11 client saw %d presses and %d releases of the %d key pairs the text needs"
                        % (consumer.counts() + (len(expected),)))
        self.assertEqual(expected, consumer.text(),
                         "a delayed consumer must read every character exactly once, in order")
        self.assertEqual(consumer.press_keycodes(), consumer.release_keycodes(),
                         "a key was pressed without its release")
        self.stop_helper(process)
        self.assertEqual([], consumer.pressed_keys(), "the bridge left keys held down")
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "the bridge did not restore the keyboard map")

    def test_a_frame_larger_than_the_empty_keymap_is_refused(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        lowest, width, values = consumer.snapshot
        modifiers = consumer.modifier_codes()
        empty = 0
        for index in range(len(values) // width):
            keycode = lowest + index
            if keycode < 8 or keycode > 255 or keycode in modifiers:
                continue
            if not any(values[index * width:(index + 1) * width]):
                empty += 1
        self.assertLessEqual(empty, 248,
                             "the keycodes 8..255 alone cap every session at 248 slots")
        flood = "".join(chr(0x4E00 + offset) for offset in range(empty + 1))
        self.assertEqual(ACK_FAILED, self.commit(socket_path, flood),
                         "a frame needing more distinct keysyms than empty rows must be refused")
        time.sleep(0.5)
        self.assertEqual(0, consumer.press_count(), "a refused frame still injected keys")
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "a refused frame changed the keyboard map")
        self.assertEqual(ACK_OK, self.commit(socket_path, "中文"),
                         "the refusal consumed the slots it merely measured")
        self.assertTrue(consumer.wait_for(2), "the next short text was never typed")
        self.assertEqual("中文", consumer.text())
        self.stop_helper(process)
        self.assertEqual([], consumer.pressed_keys())
        self.assertEqual(consumer.snapshot, consumer.keymap())

    def test_a_mixed_frame_that_does_not_fit_is_refused_before_any_key(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        lowest, width, values = consumer.snapshot
        modifiers = consumer.modifier_codes()
        empty = 0
        for index in range(len(values) // width):
            keycode = lowest + index
            if keycode < 8 or keycode > 255 or keycode in modifiers:
                continue
            if not any(values[index * width:(index + 1) * width]):
                empty += 1
        flood = "\r".join(chr(0x4E00 + offset) for offset in range(empty + 1))
        self.assertEqual(ACK_FAILED, self.commit(socket_path, flood),
                         "a frame whose runs need more keysyms than empty rows must be refused")
        time.sleep(0.5)
        self.assertEqual(0, consumer.press_count(),
                         "a refused frame injected keys for its early runs")
        self.assertEqual(consumer.snapshot, consumer.keymap(),
                         "a refused frame changed the keyboard map")
        self.stop_helper(process)

    def assert_routing(self, publish):
        main = self.start_display()
        game = self.start_display()
        main_consumer = self.consume(main)
        game_consumer = self.consume(game)
        root = XRoot(self.lib, main)
        self.addCleanup(root.close)
        publish(root, game.encode())
        socket_path = self.dir / "text-input.sock"
        self.start_helper(socket_path, main, game_display=game)
        self.assertEqual(ACK_OK, self.commit(socket_path, SAMPLE))
        self.assertTrue(game_consumer.wait_for(len(SAMPLE)),
                        "the display named by %s received no text" % FOCUS_PROPERTY.decode())
        self.assertEqual(SAMPLE, game_consumer.text())
        time.sleep(0.3)
        self.assertEqual(0, main_consumer.press_count(), "the text went to both displays")

    def test_two_displays_route_to_the_format8_property(self):
        self.assert_routing(lambda root, display: root.set_string(FOCUS_PROPERTY, display))

    def test_two_displays_route_to_the_gamescope_format32_property(self):
        self.assert_routing(lambda root, display: root.set_packed_cardinals(FOCUS_PROPERTY, display))

    def test_two_displays_paste_publishes_on_the_focused_display(self):
        main = self.start_display()
        game = self.start_display()
        main_consumer = self.consume(main)
        game_consumer = self.consume(game)
        root = XRoot(self.lib, main)
        self.addCleanup(root.close)
        root.set_string(FOCUS_PROPERTY, game.encode())
        clipboard = self.dir / "clipboard.txt"
        self.provide_xclip(clipboard)
        socket_path = self.dir / "text-input.sock"
        self.start_helper(socket_path, main, game_display=game)
        self.assertEqual(ACK_OK, self.commit(socket_path, SAMPLE))
        self.assertTrue(game_consumer.wait_for(2), "the focused display saw no Ctrl+V")
        args = Path(str(clipboard) + ".args").read_text().split()
        self.assertEqual(game, args[args.index("-display") + 1],
                         "the selection must be published where Ctrl+V lands")
        time.sleep(0.3)
        self.assertEqual(0, main_consumer.press_count(), "Ctrl+V went to both displays")

    def test_ambiguous_routing_injects_nothing(self):
        main = self.start_display()
        game = self.start_display()
        main_consumer = self.consume(main)
        game_consumer = self.consume(game)
        root = XRoot(self.lib, main)
        self.addCleanup(root.close)
        socket_path = self.dir / "text-input.sock"
        self.start_helper(socket_path, main, game_display=game)
        self.assertEqual(ACK_FAILED, self.commit(socket_path, SAMPLE),
                         "a missing focus property must not be guessed")
        root.set_string(FOCUS_PROPERTY, b":177")
        self.assertEqual(ACK_FAILED, self.commit(socket_path, SAMPLE),
                         "an unknown display must not be used")
        root.set_string(FOCUS_PROPERTY, b"\xff\xfe")
        self.assertEqual(ACK_FAILED, self.commit(socket_path, SAMPLE),
                         "unparseable property bytes must not be used")
        time.sleep(0.3)
        self.assertEqual((0, 0), (main_consumer.press_count(), game_consumer.press_count()),
                         "a refused route still injected keys")

    def test_sigterm_exits_and_removes_only_its_own_socket(self):
        display = self.start_display()
        socket_path = self.dir / "text-input.sock"
        process = self.start_helper(socket_path, display)
        foreign = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(foreign.close)
        foreign_path = self.dir / "someone-else.sock"
        foreign.bind(str(foreign_path))
        process.send_signal(signal.SIGTERM)
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.fail("the text bridge ignored SIGTERM")
        self.assertFalse(socket_path.exists(), "the bridge left its own socket behind")
        self.assertTrue(foreign_path.exists(), "the bridge removed a socket it does not own")

    def test_exits_when_the_session_that_started_it_dies(self):
        display = self.start_display()
        socket_path = self.dir / "text-input.sock"
        self.assertTrue(HELPER.is_file(),
                        "the text bridge %s does not exist; the helper never started" % HELPER)
        pid_file = self.dir / "bridge.pid"
        launcher = subprocess.Popen([sys.executable, "-c", LAUNCHER, str(HELPER), str(socket_path),
                                     str(pid_file)],
                                    env=dict(os.environ, DISPLAY=display), stdin=subprocess.DEVNULL,
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.addCleanup(self.stop_helper, launcher)
        pid = 0
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            text = pid_file.read_text() if pid_file.exists() else ""
            if text.strip().isdigit():
                pid = int(text)
                break
            time.sleep(0.02)
        self.assertTrue(pid, "the launching session never reported the bridge pid")
        self.addCleanup(self.kill_pid, pid)
        self.wait_for_socket(launcher, socket_path)
        launcher.kill()
        launcher.wait(timeout=10)
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline and self.pid_alive(pid):
            time.sleep(0.05)
        self.assertFalse(self.pid_alive(pid), "the bridge outlived the session that started it")
        self.assertFalse(socket_path.exists(), "the bridge left its socket behind")

    def test_a_held_target_keycode_is_not_acknowledged_as_delivered(self):
        helper = runpy.run_path(str(HELPER))
        bridge = helper["XBridge"].__new__(helper["XBridge"])
        bridge.held_keys = lambda handle: {12}
        self.assertFalse(bridge._tap(None, 12),
                         "a tap suppressed for a held key was acknowledged as delivered")

    def test_a_failed_release_keeps_the_delivered_key_down(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        bridge = bridge_type.__new__(bridge_type)
        bridge.held_keys = lambda handle: set()
        calls = []

        class FakeXtst:
            def XTestFakeKeyEvent(self, handle, keycode, pressed, delay):
                calls.append((keycode, pressed))
                return pressed == 1  # the first release fails; the finally retry also fails

        bridge.xtst = FakeXtst()
        bridge.lib = SimpleNamespace(XSync=lambda handle, flags: 0)
        self.assertIsNone(bridge._tap(None, 9),
                          "an unresolved release was reported as a clean tap")
        self.assertEqual([(9, 1), (9, 0), (9, 0)], calls,
                         "the failed release was not retried and no second key was tapped")

    def test_a_recipient_change_stops_before_the_next_character(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            expected = Path(directory) / "text-input-expected"
            current = Path(directory) / "text-input-generation"
            expected.write_text("7\n")
            current.write_text("7\n")

            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    if keycode == 1:
                        current.write_text("8\n")
                    return True

            bridge = FakeBridge()
            self.assertFalse(bridge_type.type_text(bridge, bridge.state(None), "ab"))
            self.assertTrue(bridge.partial_delivery)
            self.assertEqual([1], taps, "a character was typed after the guest recipient changed")

    def test_a_changed_recipient_refuses_the_frame_before_any_tap(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "text-input-expected").write_text("7\n")
            (Path(directory) / "text-input-generation").write_text("8\n")

            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1})

                def held_keys(self, handle):
                    return set()

                def empty_rows(self, display, reserved):
                    raise AssertionError("a stale recipient must refuse before reserving rows")

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    return True

            bridge = FakeBridge()
            self.assertFalse(bridge_type.type_text(bridge, bridge.state(None), "ab"))
            self.assertFalse(bridge.partial_delivery)
            self.assertEqual([], taps)

    def test_a_tagged_frame_uses_its_captured_generation_not_the_sidecar(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "text-input-expected").write_text("7\n")
            (Path(directory) / "text-input-generation").write_text("8\n")

            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    return True

            self.assertTrue(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "ab",
                                                  recipient_tagged=True, recipient_generation=8))
            self.assertEqual([1, 2], taps)
            taps.clear()
            self.assertFalse(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "a",
                                                   recipient_tagged=True, recipient_generation=9))
            self.assertEqual([], taps,
                             "a frame whose captured generation moved must not tap")

    def test_a_tagged_v3_frame_aborts_if_its_generation_record_disappears(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            generation = Path(directory) / "text-input-generation"
            generation.write_text("4\n")

            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    if keycode == 1:
                        generation.unlink()
                    return True

            self.assertFalse(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "ab",
                                                   recipient_tagged=True, recipient_generation=4))
            self.assertEqual([1], taps)

    def test_a_tagged_v3_frame_does_not_require_a_published_generation_file(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    return True

            self.assertTrue(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "a",
                                                  recipient_tagged=True, recipient_generation=4))
            self.assertEqual([1], taps)

    def test_an_untagged_frame_ignores_a_stale_expected_sidecar(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "text-input-expected").write_text("7\n")
            (Path(directory) / "text-input-generation").write_text("8\n")

            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    return True

            self.assertTrue(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "ab",
                                                  recipient_tagged=False))
            self.assertEqual([1, 2], taps,
                             "an unpublished legacy frame must not be refused by another frame's sidecar")

    def test_an_untagged_frame_still_stops_when_the_generation_moves(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            generation = Path(directory) / "text-input-generation"
            (Path(directory) / "text-input-expected").write_text("7\n")
            generation.write_text("8\n")

            class FakeBridge:
                type_text = bridge_type.type_text
                control_dir = directory

                def state(self, name):
                    return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    if keycode == 1:
                        generation.write_text("9\n")
                    return True

            self.assertFalse(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "ab",
                                                   recipient_tagged=False))
            self.assertEqual([1], taps,
                             "an untagged frame must still stop after the generation changes mid-frame")

    def test_an_x11_focus_change_stops_before_the_next_character(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        focus = [10]

        class FakeBridge:
            type_text = bridge_type.type_text

            def state(self, name):
                return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

            def held_keys(self, handle):
                return set()

            def focused_window(self, handle):
                return focus[0]

            def _tap(self, handle, keycode):
                taps.append(keycode)
                if keycode == 1:
                    focus[0] = 11
                return True

        bridge = FakeBridge()
        self.assertFalse(bridge_type.type_text(bridge, bridge.state(None), "ab", focus_window=10))
        self.assertTrue(bridge.partial_delivery)
        self.assertEqual([1], taps, "a character was typed after the X11 focus changed")

    def test_a_different_x11_focus_refuses_the_frame_before_any_tap(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []

        class FakeBridge:
            type_text = bridge_type.type_text

            def state(self, name):
                return SimpleNamespace(handle=None, codes={ord("a"): 1})

            def held_keys(self, handle):
                return set()

            def focused_window(self, handle):
                return 11

            def _tap(self, handle, keycode):
                taps.append(keycode)
                return True

        bridge = FakeBridge()
        self.assertFalse(bridge_type.type_text(bridge, bridge.state(None), "a", focus_window=10))
        self.assertFalse(bridge.partial_delivery)
        self.assertEqual([], taps)

    def test_focus_refusal_restores_new_mappings_before_any_tap(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        state = SimpleNamespace(handle=None, codes={}, owned={})
        focus = [10]
        rows = []

        class FakeLib:
            def XChangeKeyboardMapping(self, handle, keycode, width, row, count):
                rows.append(tuple(row))

            def XSync(self, handle, flush):
                pass

        class FakeBridge:
            type_text = bridge_type.type_text
            release_mappings = bridge_type.release_mappings
            lib = FakeLib()

            def state(self, name):
                return state

            def held_keys(self, handle):
                return set()

            def empty_rows(self, display, reserved):
                return [(10, 1, (0,))]

            def focused_window(self, handle):
                return focus[0]

            def _tap(self, handle, keycode):
                raise AssertionError("a refused frame must not tap")

        bridge = FakeBridge()
        calls = [0]

        def changing_focus(handle):
            calls[0] += 1
            return 10 if calls[0] <= 1 else 11

        bridge.focused_window = changing_focus
        self.assertFalse(bridge_type.type_text(bridge, state, "a", focus_window=10))
        self.assertFalse(bridge.partial_delivery)
        self.assertEqual({}, state.codes)
        self.assertEqual({}, state.owned)
        self.assertEqual([(ord("a"),)], rows[:1])
        self.assertEqual([(0,)], rows[1:])

    def test_a_held_existing_mapping_refuses_before_allocating_new_rows(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]

        class FakeBridge:
            type_text = bridge_type.type_text

            def state(self, name):
                return SimpleNamespace(handle=None, codes={ord("a"): 1})

            def held_keys(self, handle):
                return {1}

            def empty_rows(self, display, reserved):
                raise AssertionError("a held mapped symbol must refuse before reserving rows")

            def _tap(self, handle, keycode):
                raise AssertionError("a refused frame must not tap")

        self.assertFalse(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "ab"))

    def test_a_held_later_character_refuses_the_frame_before_any_tap(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []

        class FakeBridge:
            type_text = bridge_type.type_text

            def state(self, name):
                return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

            def held_keys(self, handle):
                return {2}

            def _tap(self, handle, keycode):
                taps.append(keycode)
                return True

        self.assertFalse(bridge_type.type_text(FakeBridge(), FakeBridge().state(None), "ab"))
        self.assertEqual([], taps, "a held later character must refuse the frame before any tap")

    def test_a_shutdown_client_during_a_blocked_tap_gets_no_ack(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        begun = threading.Event()
        release = threading.Event()
        taps = []

        class FakeBridge:
            type_text = bridge_type.type_text
            reserve_text = bridge_type.reserve_text

            def target_display(self):
                return ":fake"

            def state(self, name):
                return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2})

            def held_keys(self, handle):
                return set()

            def _tap(self, handle, keycode):
                taps.append(keycode)
                if len(taps) == 1:
                    begun.set()
                    release.wait(10)
                return True

        server, client = socket.socketpair()
        self.addCleanup(server.close)
        self.addCleanup(client.close)
        worker = threading.Thread(target=helper["serve_connection"],
                                  args=(server, FakeBridge()), daemon=True)
        worker.start()
        try:
            client.sendall(struct.pack(">I", (1 << 31) | 2) + b"ab")
            self.assertTrue(begun.wait(10), "the bridge never began the first tap")
            client.shutdown(socket.SHUT_WR)
            readable, _, _ = select.select([client], [], [], 0.05)
            self.assertEqual([], readable, "the bridge answered a client that went away mid-tap")
        finally:
            release.set()
        client.settimeout(10)
        self.assertEqual(ACK_FAILED, client.recv(1),
                         "an untagged client must keep the legacy failure reply on a partial frame")
        worker.join(10)
        self.assertFalse(worker.is_alive(), "the connection thread did not finish")
        self.assertEqual([1], taps, "the bridge kept tapping after the client went away")

    def test_a_recipient_tagged_partial_frame_gets_a_partial_ack(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        begun = threading.Event()
        release = threading.Event()
        taps = []

        class FakeBridge:
            type_text = bridge_type.type_text
            reserve_text = bridge_type.reserve_text

            def target_display(self):
                return ":fake"

            def state(self, name):
                return SimpleNamespace(handle=None, codes={ord("a"): 1, ord("b"): 2}, owned={})

            def held_keys(self, handle):
                return set()

            def _tap(self, handle, keycode):
                taps.append(keycode)
                if len(taps) == 1:
                    begun.set()
                    release.wait(10)
                return True

        server, client = socket.socketpair()
        self.addCleanup(server.close)
        self.addCleanup(client.close)
        worker = threading.Thread(target=helper["serve_connection"],
                                  args=(server, FakeBridge()), daemon=True)
        worker.start()
        try:
            client.sendall(struct.pack(">I", (1 << 31) | (1 << 30) | 2) + b"ab")
            self.assertTrue(begun.wait(10), "the bridge never began the first tap")
            client.shutdown(socket.SHUT_WR)
        finally:
            release.set()
        client.settimeout(10)
        self.assertEqual(ACK_PARTIAL, client.recv(1),
                         "a tagged client must receive the partial result")
        worker.join(10)
        self.assertFalse(worker.is_alive(), "the connection thread did not finish")
        self.assertEqual([1], taps, "the bridge kept tapping after the client went away")

    def test_untagged_delivery_keeps_one_generation_snapshot_across_runs(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            generation = Path(directory) / "text-input-generation"
            generation.write_text("7\n")
            codes = {helper["_character_keysym"](ch): index + 1 for index, ch in enumerate("a\rb")}

            class FakeBridge:
                type_text = bridge_type.type_text
                reserve_text = bridge_type.reserve_text
                release_mappings = bridge_type.release_mappings
                control_dir = directory

                def target_display(self):
                    return ":fake"

                def state(self, name):
                    return SimpleNamespace(handle=None, codes=dict(codes), owned={})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    if keycode == 1:
                        generation.write_text("8\n")
                    return True

            self.assertEqual(2, helper["deliver"](FakeBridge(), "a\rb", recipient_tagged=False))
            self.assertEqual([1], taps,
                             "a later control run must not capture a new generation snapshot")

    def test_tagged_v3_delivery_keeps_generation_observation_across_runs(self):
        helper = runpy.run_path(str(HELPER))
        bridge_type = helper["XBridge"]
        taps = []
        with tempfile.TemporaryDirectory() as directory:
            generation = Path(directory) / "text-input-generation"
            generation.write_text("4\n")
            codes = {helper["_character_keysym"](ch): index + 1 for index, ch in enumerate("a\rb")}

            class FakeBridge:
                type_text = bridge_type.type_text
                reserve_text = bridge_type.reserve_text
                release_mappings = bridge_type.release_mappings
                control_dir = directory

                def target_display(self):
                    return ":fake"

                def state(self, name):
                    return SimpleNamespace(handle=None, codes=dict(codes), owned={})

                def held_keys(self, handle):
                    return set()

                def _tap(self, handle, keycode):
                    taps.append(keycode)
                    if keycode == 1:
                        generation.unlink()
                    return True

            self.assertEqual(2, helper["deliver"](FakeBridge(), "a\rb",
                                                  recipient_tagged=True, recipient_generation=4))
            self.assertEqual([1], taps,
                             "a disappeared generation record must stay observed across runs")

    def test_paste_checks_recipient_before_publishing_and_before_ctrl_v(self):
        helper = runpy.run_path(str(HELPER))
        events = []

        class FakeXtst:
            def XTestFakeKeyEvent(self, handle, code, down, delay):
                events.append((code, down))
                return True

        class FakeBridge:
            xtst = FakeXtst()
            lib = SimpleNamespace(XSync=lambda handle, flush: None)

            def display(self, name):
                events.append(("display", name))
                return 1

        # Stale before publication: not even the X display is opened.
        self.assertFalse(helper["paste"](FakeBridge(), ":fake", "中文",
                                         recipient_unchanged=lambda: False))
        self.assertEqual([], events)

        # The clipboard may be written, but a recipient change during the wait
        # must stop the Ctrl+V injection.
        checks = [0]
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "xclip"
            script.write_text("#!%s\nimport sys\nsys.stdin.buffer.read()\n" % sys.executable)
            script.chmod(0o755)
            old_path = os.environ.get("PATH", "")
            os.environ["PATH"] = directory
            try:
                def changing_recipient():
                    checks[0] += 1
                    return checks[0] == 1
                self.assertFalse(helper["paste"](FakeBridge(), ":fake", "中文",
                                                 deadline=time.monotonic() + 1,
                                                 recipient_unchanged=changing_recipient))
            finally:
                os.environ["PATH"] = old_path
        self.assertEqual([("display", ":fake")], events,
                         "Ctrl+V must not follow a stale clipboard wait")

    def test_a_stalled_client_does_not_block_the_service(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        self.start_helper(socket_path, display)
        stalled = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(stalled.close)
        stalled.settimeout(5)
        stalled.connect(str(socket_path))
        stalled.sendall(struct.pack(">I", 40))
        started = time.monotonic()
        self.assertEqual(ACK_OK, self.commit(socket_path, "中文", timeout=20))
        self.assertLess(time.monotonic() - started, 20)
        self.assertTrue(consumer.wait_for(2), "the later request was never typed")
        self.assertEqual("中文", consumer.text())

    def test_sigkill_restart_on_the_same_path_serves_again(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        first = self.start_helper(socket_path, display)
        first.send_signal(signal.SIGKILL)
        first.wait(timeout=10)
        self.start_helper(socket_path, display)
        self.assertEqual(ACK_OK, self.commit(socket_path, "重启", timeout=20))
        self.assertTrue(consumer.wait_for(2), "text after a SIGKILL restart was never typed")
        self.assertEqual("重启", consumer.text())

    def test_a_second_helper_leaves_the_live_listener_alone(self):
        display = self.start_display()
        consumer = self.consume(display)
        socket_path = self.dir / "text-input.sock"
        self.start_helper(socket_path, display)
        before = socket_path.lstat()
        stream = open(self.log, "ab")
        self.addCleanup(stream.close)
        second = subprocess.Popen([sys.executable, str(HELPER), str(socket_path)],
                                  env=dict(os.environ, DISPLAY=display), stdin=subprocess.DEVNULL,
                                  stdout=stream, stderr=subprocess.STDOUT)
        self.addCleanup(self.stop_helper, second)
        try:
            code = second.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.fail("a second text bridge kept running next to the live one")
        self.assertNotEqual(0, code, "a second text bridge accepted an occupied path")
        after = socket_path.lstat()
        self.assertEqual((before.st_dev, before.st_ino), (after.st_dev, after.st_ino),
                         "a second text bridge replaced the live socket")
        self.assertEqual(ACK_OK, self.commit(socket_path, "还在", timeout=20))
        self.assertTrue(consumer.wait_for(2), "the live listener stopped typing after a second launch")
        self.assertEqual("还在", consumer.text())

    def test_a_regular_file_at_the_socket_path_is_preserved(self):
        display = self.start_display()
        socket_path = self.dir / "occupied.sock"
        socket_path.write_text("not a socket")
        code = self.launch_expecting_failure(socket_path, display)
        self.assertNotEqual(0, code, "the text bridge accepted a regular file as its socket")
        self.assertEqual("not a socket", socket_path.read_text(),
                         "the text bridge overwrote a regular file")

    def test_a_symlink_at_the_socket_path_is_preserved(self):
        display = self.start_display()
        target = self.dir / "target"
        target.write_text("keep")
        socket_path = self.dir / "link.sock"
        socket_path.symlink_to(target)
        code = self.launch_expecting_failure(socket_path, display)
        self.assertNotEqual(0, code, "the text bridge accepted a symlink as its socket")
        self.assertTrue(socket_path.is_symlink(), "the text bridge removed a symlink")
        self.assertEqual("keep", target.read_text())

    def launch_expecting_failure(self, socket_path, display):
        stream = open(self.log, "wb")
        self.addCleanup(stream.close)
        process = subprocess.Popen([sys.executable, str(HELPER), str(socket_path)],
                                   env=dict(os.environ, DISPLAY=display), stdin=subprocess.DEVNULL,
                                   stdout=stream, stderr=subprocess.STDOUT)
        self.addCleanup(self.stop_helper, process)
        try:
            return process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.fail("the text bridge kept running on an occupied path")

    @staticmethod
    def kill_pid(pid):
        try:
            os.kill(pid, signal.SIGKILL)
        except OSError:
            pass

    @staticmethod
    def pid_alive(pid):
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return False
        except PermissionError:
            return True
        try:
            state = Path("/proc/%d/stat" % pid).read_text().rsplit(")", 1)[1].split()[0]
        except (OSError, IndexError):
            return False
        return state != "Z"


if __name__ == "__main__":
    unittest.main()
