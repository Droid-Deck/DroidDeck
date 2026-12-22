import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-steam-x64"
SOURCE = SCRIPT.read_text()
ROOTFS_SETUP = re.search(r"^x64_prepare_rootfs\(\) \{\n.*?^\}", SOURCE, re.M | re.S).group()
CLIENT_PARTS = re.search(r"^x64_client_parts\(\) \{\n.*?^\}", SOURCE, re.M | re.S).group()
CLIENT_INSTALL = re.search(r"^x64_install_client\(\) \(\n.*?^\)", SOURCE, re.M | re.S).group()
CLIENT_BUILD = re.search(r"^x64_build\(\) \{\n.*?^\}", SOURCE, re.M | re.S).group()
ARM_SDK = re.search(r"^x64_arm_sdk\(\) \(\n.*?^\)", SOURCE, re.M | re.S).group()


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


    def arm_sdk(self, client_build, channels, arm_build="", broken=False, next_build="", race=""):
        steam = self.home / "x64/Steam"
        (steam / "package").mkdir(parents=True, exist_ok=True)
        (steam / "package/steam_client_steamdeck_publicbeta_steamrt64.manifest").write_text(
            f'"steamrt64"\n{{\n\t"version" "{client_build}"\n}}\n')
        arm = self.home / "arm/Steam"
        (arm / "linuxarm64").mkdir(parents=True, exist_ok=True)
        (arm / "linuxarm64/steamclient.so").write_text("arm client")
        cdn = self.home / "cdn"
        cdn.mkdir(exist_ok=True)
        for channel, build in channels.items():
            part = cdn / f"sdk_{build}.zip"
            with zipfile.ZipFile(part, "w") as archive:
                folder = zipfile.ZipInfo("linuxarm64/", date_time=(2020, 1, 1, 0, 0, 0))
                folder.external_attr = 0o40755 << 16 | 0x10
                archive.writestr(folder, "")
                archive.writestr("linuxarm64/steamclient.so", f"sdk {build}")
            digest = "0" * 64 if broken else hashlib.sha256(part.read_bytes()).hexdigest()
            (cdn / f"steam_client_{channel + '_' if channel else ''}linuxarm64").write_text(
                f'"linuxarm64"\n{{\n\t"version" "{build}"\n\t"bins_sdk_linuxarm64_linuxarm64"\n\t{{\n'
                f'\t\t"file" "{part.name}"\n\t\t"sha2" "{digest}"\n\t}}\n}}\n')
        helpers = '''
curl() { echo "$6" >> "$FETCHED"; cp "$6" "$8"; case "$6" in *.zip) [ -z "${NEXT_BUILD:-}" ] || sed -i "s/[0-9][0-9]*/$NEXT_BUILD/" "$STEAM_X64/package/steam_client_steamdeck_publicbeta_steamrt64.manifest"; [ -z "${RACE:-}" ] || { mkdir -p "$X64_HOME/arm64-sdk/$RACE"; echo first > "$X64_HOME/arm64-sdk/$RACE/marker"; echo "sdk $RACE" > "$X64_HOME/arm64-sdk/$RACE/steamclient.so"; };; esac; }
droiddeck-steam-install() { echo "$ARM_BUILD"; }
'''
        env = dict(os.environ, CDN=str(cdn), STEAM_X64=str(steam), X64_HOME=str(self.home / "x64"),
                   ARM_STEAM=str(arm), X64_CHANNEL="steamdeck_publicbeta", ARM_BUILD=arm_build,
                   FETCHED=str(self.home / "fetched"), NEXT_BUILD=next_build, RACE=race)
        script = "\n".join((helpers, CLIENT_BUILD, ARM_SDK, "x64_arm_sdk"))
        return subprocess.run(["bash", "-eu", "-c", script], env=env, capture_output=True, text=True, timeout=10)

    def test_arm_sdk_of_the_client_build_comes_from_the_channel_that_carries_it(self):
        channels = {"steamdeck_publicbeta": "41", "publicbeta": "42", "steamdeck_stable": "40", "": "39"}
        result = self.arm_sdk("42", channels, arm_build="40")
        self.assertEqual(0, result.returncode, result.stderr)
        folder = Path(result.stdout.strip())
        self.assertEqual(self.home / "x64/arm64-sdk/42", folder)
        self.assertEqual("sdk 42", (folder / "steamclient.so").read_text())
        self.assertEqual("arm client", (self.home / "arm/Steam/linuxarm64/steamclient.so").read_text())
        self.assertEqual([], list((self.home / "x64/arm64-sdk").glob("fetch.*")))
        fetched = (self.home / "fetched").read_text()
        again = self.arm_sdk("42", channels, arm_build="40")
        self.assertEqual(result.stdout, again.stdout)
        self.assertEqual(fetched, (self.home / "fetched").read_text())

    def test_arm_sdk_follows_the_client_to_its_next_build(self):
        self.arm_sdk("42", {"publicbeta": "42"})
        result = self.arm_sdk("43", {"": "43"})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("sdk 43", (Path(result.stdout.strip()) / "steamclient.so").read_text())
        self.assertEqual(["42", "43"], sorted(p.name for p in (self.home / "x64/arm64-sdk").iterdir()))

    def test_arm_sdk_folder_reused_by_the_client_is_kept(self):
        self.arm_sdk("42", {"publicbeta": "42"})
        root = self.home / "x64/arm64-sdk"
        os.utime(root / "42", (time.time() - 2 * 86400, time.time() - 2 * 86400))
        self.assertEqual(0, self.arm_sdk("42", {"publicbeta": "42"}).returncode)
        self.assertEqual(0, self.arm_sdk("43", {"": "43"}).returncode)
        self.assertEqual(["42", "43"], sorted(p.name for p in root.iterdir()))

    def test_arm_sdk_folders_left_over_from_earlier_builds_and_fetches_are_removed(self):
        self.arm_sdk("42", {"publicbeta": "42"})
        root = self.home / "x64/arm64-sdk"
        (root / "fetch.stale").mkdir()
        (root / "fetch.stale/sdk.zip").write_text("partial")
        for old in (root / "42", root / "fetch.stale"):
            os.utime(old, (time.time() - 2 * 86400, time.time() - 2 * 86400))
        result = self.arm_sdk("43", {"": "43"})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["43"], sorted(p.name for p in root.iterdir()))

    def test_arm_sdk_fetched_while_the_client_changed_build_is_not_offered(self):
        result = self.arm_sdk("42", {"publicbeta": "42"}, next_build="43")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertEqual("sdk 42", (self.home / "x64/arm64-sdk/42/steamclient.so").read_text())

    def test_arm_sdk_published_by_another_fetch_meanwhile_is_kept_whole(self):
        result = self.arm_sdk("42", {"publicbeta": "42"}, race="42")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(str(self.home / "x64/arm64-sdk/42"), result.stdout.strip())
        self.assertEqual(["marker", "steamclient.so"], sorted(p.name for p in (self.home / "x64/arm64-sdk/42").iterdir()))
        self.assertEqual([], list((self.home / "x64/arm64-sdk").glob("fetch.*")))

    def test_arm_sdk_is_the_arm64_client_when_both_clients_are_one_build(self):
        result = self.arm_sdk("42", {}, arm_build="42")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(str(self.home / "arm/Steam/linuxarm64"), result.stdout.strip())
        self.assertFalse((self.home / "fetched").exists())

    def test_arm_sdk_of_another_build_is_never_offered(self):
        result = self.arm_sdk("42", {"steamdeck_publicbeta": "41", "": "40"}, arm_build="40")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)

    def test_arm_sdk_that_fails_its_checksum_is_not_installed(self):
        result = self.arm_sdk("42", {"publicbeta": "42"}, broken=True)
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertFalse((self.home / "x64/arm64-sdk/42").exists())

    def test_x64_env_propagates_fd_dev_features(self):
        x64_env_fn = re.search(r"^x64_env\(\) \{\n.*?^\}", SOURCE, re.M | re.S).group()
        helpers = """
x64_gpu() { return 0; }
x64_thunk_appconfigs() { :; }
"""
        env = dict(os.environ, X64_HOME=str(self.home), ROOTFS=str(self.rootfs), STEAM_X64=str(self.home / "Steam"),
                   FD_DEV_FEATURES="enable_tp_ubwc_flag_hint=1", DD_X64_CLIENT_SOFTWARE="0")
        result = subprocess.run(["bash", "-eu", "-c", helpers + x64_env_fn + "\nx64_env"], env=env,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("export FD_DEV_FEATURES='enable_tp_ubwc_flag_hint=1'", (self.home / "game-gpu.env").read_text())
        webhelper = (SCRIPT.parent / "droiddeck-x64-arm-webhelper").read_text()
        self.assertIn("FD_DEV_FEATURES", webhelper)

if __name__ == "__main__":
    unittest.main()
