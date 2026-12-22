"""Compiled identity-check regression for the Wayland virtual desktop shell."""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

CC = shutil.which("cc")
ROOT = Path(__file__).resolve().parents[2]
SOURCE_DIR = ROOT / "app/src/main/cpp/waylandcomp/src"
HARNESS = r"""
#include <stdio.h>
#include <stdlib.h>
#include "shell_identity.h"

int main(int argc, char **argv) {
    if (argc != 3) return 2;
    FILE *f = fopen(argv[2], "rb");
    if (!f) return 3;
    if (fseek(f, 0, SEEK_END) != 0) return 4;
    long size = ftell(f);
    if (size < 0) return 4;
    rewind(f);
    char *buf = malloc((size_t)size + 1);
    if (!buf) return 5;
    size_t got = fread(buf, 1, (size_t)size, f);
    fclose(f);
    if (got != (size_t)size) { free(buf); return 6; }
    buf[size] = 0;
    char name[64] = "";
    int trusted = droiddeck_shell_identity(argv[1], buf, (size_t)size, name, sizeof(name));
    printf("%d %s\n", trusted, name);
    free(buf);
    return 0;
}
"""


@unittest.skipUnless(CC, "a C compiler is required")
class ShellIdentityTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.dir = Path(self.temp.name)
        source = self.dir / "harness.c"
        source.write_text(HARNESS)
        self.binary = self.dir / "identity"
        subprocess.run([CC, "-std=c11", "-Wall", "-Wextra", "-I", str(SOURCE_DIR),
                        str(source), "-o", str(self.binary)],
                       check=True, capture_output=True, text=True)

    def check(self, label, exe, args, trusted, name=None):
        cmdline = b"\0".join(arg.encode() for arg in args) + b"\0"
        payload = self.dir / (label + ".cmdline")
        payload.write_bytes(cmdline)
        result = subprocess.run([str(self.binary), exe, str(payload)], check=True,
                                capture_output=True, text=True).stdout.strip()
        self.assertEqual(result, "%d %s" % (1 if trusted else 0, name or ""),
                         "%s identity result was %r" % (label, result))

    def test_native_ld_linux_wine_explorer_is_trusted(self):
        loader = "/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"
        args = [loader, "--library-path", "/long/" + "x" * 5000, "--argv0", "wine",
                "/rootfs/usr/bin/wine", "explorer.exe", "/desktop=droiddeck,1280x720"]
        self.check("native-ld-linux", loader, args, True, "explorer.exe")

    def test_ld_2_39_wine_explorer_is_trusted(self):
        loader = "/usr/lib/aarch64-linux-gnu/ld-2.39.so"
        args = [loader, "/rootfs/usr/bin/wine64", "explorer.exe", "/desktop=droiddeck,1280x720"]
        self.check("native-ld-2.39", loader, args, True, "explorer.exe")

    def test_fex_wine_guest_is_trusted(self):
        exe = "/usr/local/bin/FEXInterpreter"
        args = [exe, "/rootfs/usr/bin/wine", "explorer.exe", "/desktop=droiddeck,1280x720"]
        self.check("fex", exe, args, True, "explorer.exe")

    def test_proot_loader_wine_guest_is_trusted(self):
        exe = "/data/app/~~abc==/com.droiddeck-xyz/lib/arm64/libproot-loader.so"
        args = [exe, "/rootfs/usr/bin/wine-preloader", "explorer.exe", "/desktop=droiddeck,1280x720"]
        self.check("proot-loader", exe, args, True, "explorer.exe")

    def test_lookalike_executable_is_rejected(self):
        exe = "/tmp/wine-client"
        args = [exe, "/rootfs/usr/bin/wine", "explorer.exe", "/desktop=droiddeck,1280x720"]
        self.check("wine-client", exe, args, False, "wine-client")

    def test_missing_desktop_argument_is_rejected(self):
        exe = "/usr/local/bin/FEXInterpreter"
        args = [exe, "/rootfs/usr/bin/wine", "explorer.exe"]
        self.check("missing-desktop", exe, args, False, "FEXInterpreter")


if __name__ == "__main__":
    unittest.main()
