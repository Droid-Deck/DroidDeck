import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-steam-x64"
SOURCE = SCRIPT.read_text()
ROOTFS_SETUP = re.search(r"^x64_prepare_rootfs\(\) \{\n.*?^\}", SOURCE, re.M | re.S).group()
CLIENT_PARTS = re.search(r"^x64_client_parts\(\) \{\n.*?^\}", SOURCE, re.M | re.S).group()
CLIENT_INSTALL = re.search(r"^x64_install_client\(\) \(\n.*?^\)", SOURCE, re.M | re.S).group()


class SteamX64SetupTest(unittest.TestCase):
    image = b"test rootfs image"

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.rootfs = self.home / "rootfs"
        self.archive = self.home / "rootfs.sqsh"
        self.archive.write_bytes(self.image)
        self.log = self.home / "setup.log"

    def prepare(self, unpack_status, download=False):
        helpers = """
step() { echo "$*"; }
x64_fetch() {
    test "$DOWNLOAD" = 1 || return 1
    printf '%s' "$IMAGE" > "$2"
}
unsquashfs() {
    mkdir -p "$ROOTFS/usr/bin" "$ROOTFS/usr/lib/x86_64-linux-gnu"
    touch "$ROOTFS/usr/bin/bash"
    chmod +x "$ROOTFS/usr/bin/bash"
    echo libc > "$ROOTFS/usr/lib/x86_64-linux-gnu/libc.so.6"
    return "$UNPACK_STATUS"
}
"""
        env = dict(os.environ, X64_HOME=str(self.home), ROOTFS=str(self.rootfs), LOG=str(self.log),
                   ROOTFS_URL="unused", ROOTFS_SHA256=hashlib.sha256(self.image).hexdigest(),
                   UNPACK_STATUS=str(unpack_status), DOWNLOAD=str(int(download)), IMAGE=self.image.decode())
        script = helpers + ROOTFS_SETUP.replace("/usr/local/bin/unsquashfs", "unsquashfs")
        return subprocess.run(["bash", "-eu", "-c", script + "\nx64_prepare_rootfs"], env=env,
                              capture_output=True, text=True, timeout=10)

    def test_failed_extraction_leaves_room_and_keeps_the_archive_for_retry(self):
        failed = self.prepare(2)
        self.assertEqual(1, failed.returncode, failed.stderr)
        self.assertIn("check free storage", failed.stdout)
        self.assertFalse(self.rootfs.exists())
        self.assertTrue(self.archive.is_file())

        retried = self.prepare(0)
        self.assertEqual(0, retried.returncode, retried.stderr)
        self.assertTrue((self.rootfs / ".droiddeck-complete").is_file())
        self.assertFalse(self.archive.exists())

    def test_old_completion_marker_does_not_hide_a_missing_libc(self):
        bash = self.rootfs / "usr/bin/bash"
        bash.parent.mkdir(parents=True)
        bash.touch()
        bash.chmod(0o755)
        (self.rootfs / ".droiddeck-complete").touch()

        result = self.prepare(0)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((self.rootfs / "usr/lib/x86_64-linux-gnu/libc.so.6").is_file())
        self.assertFalse(self.archive.exists())

    def test_first_install_downloads_the_archive_before_unpacking(self):
        self.archive.unlink()
        result = self.prepare(0, download=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((self.rootfs / ".droiddeck-complete").is_file())
        self.assertFalse(self.archive.exists())

    def test_client_install_uses_a_verified_cached_package_and_records_it_for_steam(self):
        name = "steam_client_steamdeck_publicbeta_steamrt64"
        steam = self.home / "Steam"
        package = steam / "package"
        package.mkdir(parents=True)
        part = package / "steam_steamrt64.zip.test"
        with zipfile.ZipFile(part, "w") as archive:
            archive.writestr("steamrt64/steam", b"steam")
        digest = hashlib.sha256(part.read_bytes()).hexdigest()
        (self.home / name).write_text(
            f'"steamrt64"\n{{\n\t"version" "42"\n\t"steam_steamrt64"\n\t{{\n'
            f'\t\t"file" "{part.name}"\n\t\t"sha2" "{digest}"\n\t}}\n}}\n')
        helpers = '''
step() { echo "$*"; }
curl() { cp "$2" "$4"; }
'''
        env = dict(os.environ, CDN=str(self.home), STEAM_X64=str(steam), MANIFEST=name,
                   X64_CHANNEL="steamdeck_publicbeta",
                   DD_STEAM_PREAPPLY=str(SCRIPT.with_name("droiddeck-steam-preapply")))
        script = "\n".join((helpers, CLIENT_PARTS, CLIENT_INSTALL, "x64_install_client"))
        result = subprocess.run(["bash", "-eu", "-c", script], env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("steamrt64/steam,5;", (package / f"{name}.installed").read_text())
        self.assertEqual("42\n", (package / "droiddeck-installed").read_text())
        self.assertFalse(part.exists())


if __name__ == "__main__":
    unittest.main()
