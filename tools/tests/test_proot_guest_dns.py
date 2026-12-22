from collections import Counter
from pathlib import Path
import os
import platform
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import unittest


SOURCE = Path(__file__).resolve().parents[1] / "linuxfs/preload/guest_dns.c"

PROBE = """
import socket
for name, family in (("ok", 0), ("ok", socket.AF_INET), ("ok", socket.AF_INET6),
                     ("empty", 0), ("outage", 0), ("outage", 0)):
    try:
        print(name, ",".join(sorted({entry[4][0] for entry in
              socket.getaddrinfo(name + ".dd-test.invalid", 443, family, socket.SOCK_STREAM)})))
    except socket.gaierror as exc:
        print(name, exc.errno)
print("legacy", socket.gethostbyname("ok.dd-test.invalid"))
"""


@unittest.skipUnless(platform.system() == "Linux" and platform.libc_ver()[0] == "glibc" and shutil.which("cc"),
                     "requires glibc and cc")
class ProotGuestDnsTest(unittest.TestCase):
    def test_outage_recovery_and_address_families(self):
        with tempfile.TemporaryDirectory(prefix="ddns-", dir="/tmp") as d:
            root = Path(d)
            path = root / "socket"
            marker = root / "managed"
            marker.touch()
            preload = root / "libddsession.so"
            subprocess.run(["cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
                            f'-DDD_GUEST_DNS_SOCKET="{path}"', f'-DDD_GUEST_DNS_MARKER="{marker}"',
                            "-o", str(preload), str(SOURCE), "-ldl"], check=True)
            (root / "libnss_droiddeck_proot.so.2").symlink_to(preload.name)

            counts = Counter()
            errors = []

            def serve(listener):
                try:
                    while sum(counts.values()) < 7:
                        client, _ = listener.accept()
                        with client, client.makefile("rb") as request:
                            client.settimeout(3)
                            version, kind, length = struct.unpack("<3i", request.read(12))
                            self.assertEqual(2, version)
                            self.assertLessEqual(length, 1024)
                            name = request.read(length).rstrip(b"\0").decode()
                            if kind != 14:
                                continue
                            counts[name] += 1
                            if name.startswith("empty."):
                                reply = struct.pack("<6i", 2, 0, 0, 0, 0, 1)
                            elif name.startswith("outage.") and counts[name] == 1:
                                reply = struct.pack("<6i", 2, 0, 0, 0, 0, 2)
                            else:
                                ip4 = socket.inet_aton("192.0.2.123")
                                ip6 = socket.inet_pton(socket.AF_INET6, "2001:db8::53")
                                reply = struct.pack("<6i", 2, 1, 2, 20, 0, 0) + ip4 + ip6 + bytes((2, 10))
                            client.sendall(reply)
                except Exception as exc:
                    errors.append(exc)

            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
                listener.bind(str(path))
                listener.listen()
                listener.settimeout(5)
                worker = threading.Thread(target=serve, args=(listener,), daemon=True)
                worker.start()
                env = dict(os.environ, LD_LIBRARY_PATH=d, LD_PRELOAD=str(preload))
                env.pop("DDNATV_ROOT", None)
                if platform.machine().lower() in ("x86_64", "amd64", "i386", "i686"):
                    env["DDNATV_ROOT"] = str(root)  # Inherited from FEX's native ARM launcher.
                out = subprocess.run([sys.executable, "-c", PROBE], check=True, capture_output=True,
                                     text=True, timeout=10, env=env)
                worker.join(6)

            self.assertEqual([], errors)
            self.assertFalse(worker.is_alive())
            self.assertEqual(f"""ok 192.0.2.123,2001:db8::53
ok 192.0.2.123
ok 2001:db8::53
empty {socket.EAI_NONAME}
outage {socket.EAI_AGAIN}
outage 192.0.2.123,2001:db8::53
legacy 192.0.2.123
""", out.stdout)


if __name__ == "__main__":
    unittest.main()
