import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest
import zipfile


TOOLS = Path(__file__).resolve().parents[1]
SCRIPTS = TOOLS / "linuxfs/overlay/usr/local/bin"
MESA = "/usr/local/lib/droiddeck-x11-mesa-26.0.8"
HELPER = "libdroiddeck-server-env.so"


class MaliSourceArchiveTest(unittest.TestCase):
    def test_apk_includes_the_source_of_its_server_environment_helper(self):
        with zipfile.ZipFile(TOOLS.parent / "app/src/main/assets/licenses/mesa-26.0.8-dri3.zip") as archive:
            self.assertEqual((TOOLS / "linuxfs/desktop/mesa-server-env.c").read_text(),
                             archive.read("mesa-server-env.c").decode())


class MaliServerEnvironmentTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.helper = self.root / HELPER
        self.other = self.root / "other" / HELPER
        self.other.parent.mkdir()
        cc = shutil.which("cc")
        if not cc:
            self.skipTest("requires a C compiler")
        subprocess.run([cc, "-O2", "-shared", "-fPIC", TOOLS / "linuxfs/desktop/mesa-server-env.c",
                        "-o", self.helper, "-ldl"], check=True)
        subprocess.run([cc, "-shared", "-fPIC", "-x", "c", "-", "-o", self.other],
                       input=b"int other_library;\n", check=True)

    def script(self, name, content):
        path = self.root / name
        path.write_text(content)
        path.chmod(0o755)
        return path

    def test_only_the_servers_own_preload_entries_are_removed(self):
        other, helper = str(self.other), str(self.helper)
        guest = f"{MESA}/{HELPER}"
        for preload, expected in [(helper, None), (f"{helper}:{other}", other), (f"{other} {helper}", other),
                                  (f"{other}:{helper}:{other}", f"{other}:{other}"),
                                  (f"{guest}:{other} {helper}:{helper}", other)]:
            with self.subTest(preload=preload):
                output = subprocess.run(["/usr/bin/env"], check=True, capture_output=True, text=True,
                                        env={"LD_PRELOAD": preload, "LD_LIBRARY_PATH": MESA + ":/existing"})
                child = dict(line.split("=", 1) for line in output.stdout.splitlines())
                self.assertEqual(expected, child.get("LD_PRELOAD"))
                self.assertEqual("/existing", child["LD_LIBRARY_PATH"])

    def test_worker_uses_only_the_xwm_socket_created_by_the_running_kwin(self):
        stock = self.script("stock", "#!/bin/sh\necho stock\n")
        private = self.script("private", "#!/bin/sh\necho private\n")
        launch = self.script("launch", '#!/bin/sh\nexec "$@"\n')
        self.script("dpkg-query", "#!/bin/sh\necho 2:24.1.10-1\n")
        wrapper = (SCRIPTS / "droiddeck-xwayland").read_text()
        wrapper = wrapper.replace("/usr/bin/Xwayland", str(stock)).replace("/usr/local/bin/droiddeck-kwin-mesa", str(launch))
        wrapper = self.script("Xwayland", wrapper.replace("/usr/local/libexec/droiddeck-panvk-x11/Xwayland", str(private)))
        compositor_exe = self.root / "usr/bin/kwin_wayland"
        compositor_exe.parent.mkdir(parents=True)
        shutil.copy2(sys.executable, compositor_exe)
        kwin_mesa = (SCRIPTS / "droiddeck-kwin-mesa").read_text().replace(MESA, str(self.root))
        kwin_mesa = self.script("kwin-mesa", kwin_mesa.replace("/usr/bin/kwin_wayland", str(compositor_exe)))
        env = dict(PATH=f"{self.root}:/usr/bin:/bin", DD_SPAWN="worker", DD_XWAYLAND_PANVK_ROUTE="1")
        # KWin owns the socketpair. The worker receives the child's end, then launches the wrapper itself.
        compositor = """
import os, socket, sys
with socket.socket(fileno=int(sys.argv[1])) as control:
    wm, child = socket.socketpair()
    socket.send_fds(control, [os.environ.get("DD_XWAYLAND_KWIN_PID", "").encode() or b"missing"], [child.fileno()])
    control.recv(1)
"""
        worker, control = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        with worker, control, subprocess.Popen([kwin_mesa, compositor_exe, "-c", compositor, str(control.fileno())],
                                               pass_fds=(control.fileno(),), env=env) as kwin:
            control.close()
            worker.settimeout(8)
            try:
                value, fds, _, _ = socket.recv_fds(worker, 64, 1)
                self.assertEqual(len(fds), 1)
                unrelated, peer = socket.socketpair()
                with socket.socket(fileno=fds[0]) as wm, unrelated, peer:
                    self.assertEqual(value.decode(), str(kwin.pid))
                    origin = env | {"DD_XWAYLAND_KWIN_PID": value.decode()}
                    for source, changes, args, expected in [
                            (wm, {}, [], "private"), (wm, {"DD_XWAYLAND_KWIN_PID": "self"}, [], "private"),
                            (wm, {"DD_SPAWN": ""}, [], "stock"),
                            (wm, {"DD_XWAYLAND_KWIN_PID": str(os.getpid())}, [], "stock"),
                            (unrelated, {}, [], "stock"), (unrelated, {"DD_XWAYLAND_KWIN_PID": "self"}, [], "stock"),
                            (wm, {}, ["-shm"], "stock")]:
                        with self.subTest(changes=changes, args=args, expected=expected):
                            got = subprocess.check_output([wrapper, "-wm", str(source.fileno()), "-rootless", *args],
                                                          env=origin | changes, pass_fds=(source.fileno(),),
                                                          timeout=8, text=True)
                            self.assertEqual(expected, got.strip())
            finally:
                worker.close()
