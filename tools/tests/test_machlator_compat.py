import contextlib
import io
from pathlib import Path
import plistlib
import runpy
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools/machlator/dd-machlator"
TOOL = runpy.run_path(str(SCRIPT))
STEAM = runpy.run_path(str(ROOT / "tools/linuxfs/overlay/usr/local/bin/steam-compatibility"))


class MachlatorCompatTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.steam = self.root / "Steam"
        (self.steam / "steamapps").mkdir(parents=True)
        self.folder = self.root / "SD card" / "Cyberpunk"
        contents = self.folder / "Cyberpunk2077.app" / "Contents"
        (contents / "MacOS").mkdir(parents=True)
        (contents / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "Cyberpunk2077"}))
        self.game = contents / "MacOS" / "Cyberpunk2077"
        self.game.write_bytes(bytes.fromhex("cffaedfe") + struct.pack("<I", 0x0100000C))
        self.helper = self.root / "droiddeck-android-app"
        self.helper.touch(mode=0o700)
        self.key = self.root / "test-key"
        self.key.touch()
        self.env = {"SteamAppId": "1091500", "DD_ANDROID_ADB_SERIAL": "127.0.0.1:12345",
                    "DD_ANDROID_ADB_KEY": str(self.key)}
        self.args = ["waitforexitandrun", "/windows game/Cyberpunk2077.exe", "-flag with spaces"]
        self.calls = []

    def run_tool(self, target, env=None):
        return TOOL["launch"](target, self.args, self.env if env is None else env, str(self.helper),
                              lambda exe, args: self.calls.append((exe, args)))

    def test_registers_without_modifying_source_or_steam_selection(self):
        before = self.game.read_bytes()
        subprocess.run([sys.executable, str(SCRIPT), "--register", "--steam-root", str(self.steam),
                        "--game-folder", str(self.folder)], check=True, capture_output=True)
        target = self.steam / "compatibilitytools.d" / "DroidDeck Machlator"
        self.assertIn('"dd-machlator"', (target / "compatibilitytool.vdf").read_text())
        self.assertIn('"/dd-machlator %verb%"', (target / "toolmanifest.vdf").read_text())
        self.assertEqual({}, STEAM["adopt_extras"](str(target.parent)))
        self.assertFalse((target / "droiddeck-proton-wrap").exists())
        self.assertEqual(before, self.game.read_bytes())
        self.assertFalse((self.steam / "config").exists())
        self.assertRaises(ValueError, TOOL["register"], self.steam, self.folder)
        self.assertTrue((target / "dd-machlator").is_file())

    def test_launch_uses_only_the_machlator_package(self):
        target = TOOL["register"](self.steam, self.folder)
        with contextlib.redirect_stdout(io.StringIO()) as msg:
            self.run_tool(target)
        self.assertIn(str(self.folder), msg.getvalue())
        self.assertEqual([(str(self.helper), [str(self.helper), "com.K1rAQu.Machlator"])], self.calls)

    def test_preflight_falls_back_with_original_args(self):
        target = TOOL["register"](self.steam, self.folder)
        wrapper = target.parent / "droiddeck-proton-arm64" / "droiddeck-proton"
        wrapper.parent.mkdir()
        wrapper.touch(mode=0o700)
        self.game.unlink()
        with contextlib.redirect_stderr(io.StringIO()):
            self.run_tool(target)
        self.assertEqual([(str(wrapper), [str(wrapper), *self.args])], self.calls)

    def test_bridge_failure_never_starts_a_second_launch(self):
        target = TOOL["register"](self.steam, self.folder)

        def fail(exe, args):
            self.calls.append((exe, args))
            raise OSError("bridge startup failed")

        with contextlib.redirect_stdout(io.StringIO()), self.assertRaisesRegex(OSError, "bridge startup failed"):
            TOOL["launch"](target, self.args, self.env, str(self.helper), fail)
        self.assertEqual([(str(self.helper), [str(self.helper), "com.K1rAQu.Machlator"])], self.calls)

    def test_other_app_id_never_opens_machlator(self):
        target = TOOL["register"](self.steam, self.folder)
        with self.assertRaisesRegex(ValueError, "only for Cyberpunk"):
            self.run_tool(target, {**self.env, "SteamAppId": "584400"})
        self.assertEqual([], self.calls)

    def test_rejects_intel_macos_and_windows_exe(self):
        for header in [bytes.fromhex("cffaedfe") + struct.pack("<I", 0x01000007), b"MZ" + bytes(30)]:
            self.game.write_bytes(header)
            with self.assertRaisesRegex(ValueError, "Apple Silicon"):
                TOOL["register"](self.steam, self.folder)
        self.assertFalse((self.steam / "compatibilitytools.d").exists())

    def test_recognizes_universal_mac_bundle(self):
        self.game.write_bytes(struct.pack(">II", 0xCAFEBABE, 2)
                              + struct.pack(">IIIII", 0x01000007, 0, 4096, 128, 12)
                              + struct.pack(">IIIII", 0x0100000C, 0, 8192, 128, 12))
        self.assertTrue(TOOL["register"](self.steam, self.folder).is_dir())
