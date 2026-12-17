import array
import ctypes
import os
from pathlib import Path
import select
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import unittest


ROOT = Path(__file__).resolve().parents[2]
RELAY = ROOT / "tools/snapshot/wlrelay"
COMP = ROOT / "app/src/main/cpp/waylandcomp"


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "Linux peer credentials")
class SnapshotFrameRelayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.bin = Path(tmp.name)
        tables = cls.bin / "tables.c"
        subprocess.run([sys.executable, RELAY / "gen.py", tables, RELAY / "protocols/wayland.xml",
                        *sorted((COMP / "protocols").glob("*.xml"))], check=True)
        subprocess.run(["cc", "-I", RELAY, RELAY / "wlrelay.c", tables, "-o", cls.bin / "relay"], check=True)
        subprocess.run(["cc", "-shared", "-fPIC", "-I", COMP / "src", "-x", "c", "-",
                        "-o", cls.bin / "host.so"], text=True, check=True, input="""
#define _GNU_SOURCE
#include "frame_relay.h"
int listen_for_relay(const char *path) {
    struct sockaddr_un addr = {0};
    return frame_relay_listen(&addr, path);
}
int receive(int socket, int *pid) {
    struct ucred worker;
    int fd = frame_relay_receive(socket, &worker);
    if (fd >= 0) *pid = worker.pid;
    return fd;
}
""")
        cls.host = ctypes.CDLL(str(cls.bin / "host.so"))

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = tmp.name
        self.upstream = self.enterContextCompat(socket.socket(socket.AF_UNIX))
        self.upstream.bind(self.path + "/wayland-0")
        self.upstream.listen()
        self.upstream.settimeout(3)

    def enterContextCompat(self, sock):
        self.addCleanup(sock.close)
        return sock

    def connect(self, enabled):
        env = dict(os.environ, XDG_RUNTIME_DIR=self.path, GAMESCOPE_DROIDDECK_PRODUCER_ACQUIRE=str(enabled))
        proc = subprocess.Popen([self.bin / "relay", "test", "wayland-0"], env=env)
        self.addCleanup(proc.wait, 3)
        self.addCleanup(proc.terminate)
        client = self.enterContextCompat(socket.socket(socket.AF_UNIX))
        for _ in range(200):
            try:
                client.connect(self.path + "/test")
                return proc, client
            except (FileNotFoundError, ConnectionRefusedError):
                time.sleep(.01)
        self.fail("relay did not listen")

    def broker(self):
        fd = self.host.listen_for_relay(os.fsencode(self.path))
        self.assertGreaterEqual(fd, 0)
        self.addCleanup(os.close, fd)
        return fd

    def test_kernel_identifies_both_peers_and_retains_wayland_wire(self):
        fd = self.broker()
        proc, client = self.connect(1)
        self.assertTrue(select.select([fd], [], [], 3)[0])
        pid = ctypes.c_int()
        stream = self.host.receive(fd, ctypes.byref(pid))
        self.assertGreaterEqual(stream, 0)
        self.assertEqual(pid.value, os.getpid())
        with socket.socket(fileno=stream) as host:
            host.settimeout(3)
            creds = host.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)
            self.assertEqual(struct.unpack("iII", creds)[0], proc.pid)
            sync = struct.pack("III", 1, 12 << 16, 2)
            client.sendall(sync)
            self.assertEqual(host.recv(12, socket.MSG_WAITALL), sync)
        # A reconnect after snapshot restore uses the ordinary endpoint.
        with self.upstream.accept()[0]:
            self.assertFalse(select.select([fd], [], [], 0)[0])

    def test_old_host(self):
        self.connect(1)
        self.upstream.accept()[0].close()

    def test_disabled(self):
        fd = self.broker()
        self.connect(0)
        self.upstream.accept()[0].close()
        self.assertFalse(select.select([fd], [], [], 0)[0])

    def test_invalid_descriptors_are_closed(self):
        fd = self.broker()
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as s:
            before = len(os.listdir("/proc/self/fd"))
            for count in (1, 2, 3, 12):
                fds = array.array("i", [fd] * count)
                s.sendmsg([b"F"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, fds)], 0, self.path + "/dd-frame")
                self.assertEqual(self.host.receive(fd, ctypes.byref(ctypes.c_int())), -1)
                self.assertEqual(len(os.listdir("/proc/self/fd")), before)
