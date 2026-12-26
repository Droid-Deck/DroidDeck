import json
import os
from pathlib import Path
import runpy
import struct
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))


def elf(bits, machine):
    return b"\x7fELF" + bytes([1 if bits == 32 else 2, 1]) + bytes(12) + struct.pack("<H", machine) + bytes(44)


def elf_with_sections(size, offset, count):
    data = bytearray(elf(64, 183).ljust(size, b"\0"))
    struct.pack_into("<Q", data, 40, offset)
    struct.pack_into("<HH", data, 58, 64, count)
    return bytes(data)


class SteamOverlayLayer(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.home = self.root / "root"
        self.steam = self.home / ".local/share/Steam"
        self.library = self.steam / "steamrtarm64/steamoverlayvulkanlayer.so"
        self.steam_layers = self.home / ".local/share/vulkan/implicit_layer.d"
        self.target = self.root / COMPAT["OVERLAY_LAYER_FILE"]
        self.library.parent.mkdir(parents=True)
        self.steam_layers.mkdir(parents=True)

    def register(self):
        return COMPAT["register_overlay_layer"](str(self.steam), str(self.home), str(self.root))

    def layer(self, library, **changes):
        fields = {
            "name": "VK_LAYER_VALVE_steam_overlay_64",
            "type": "GLOBAL",
            "library_path": str(library),
            "api_version": "1.3.207",
            "implementation_version": "1",
            "description": "Steam Overlay Layer",
            "disable_environment": {"DISABLE_VK_LAYER_VALVE_steam_overlay_1": "1"},
        } | changes
        return {name: value for name, value in fields.items() if value is not None}

    def steam_file(self, filename, library, **changes):
        path = self.steam_layers / filename
        path.write_text(json.dumps({"file_format_version": "1.0.0", "layer": self.layer(library, **changes)}))
        return path

    def test_the_arm64_library_is_registered_and_enabled_only_by_steam(self):
        self.library.write_bytes(elf(64, 183))
        other = self.steam_file("steamoverlay_x86_64.json", self.steam / "ubuntu12_64/steamoverlayvulkanlayer.so")
        before = other.read_bytes()
        self.assertTrue(self.register())
        layer = json.loads(self.target.read_text())["layer"]
        self.assertEqual(layer["library_path"], str(self.library))
        self.assertEqual(layer["enable_environment"], {"ENABLE_VK_LAYER_VALVE_steam_overlay_1": "1"})
        self.assertEqual(layer["disable_environment"], {"DISABLE_VK_LAYER_VALVE_steam_overlay_1": "1"})
        self.assertEqual(other.read_bytes(), before)
        self.assertEqual([other], list(self.steam_layers.iterdir()))

    def test_a_second_run_leaves_the_file_alone(self):
        self.library.write_bytes(elf(64, 183))
        self.register()
        before = self.target.stat().st_mtime_ns
        self.assertTrue(self.register())
        self.assertEqual(self.target.stat().st_mtime_ns, before)

    def test_a_missing_or_foreign_library_registers_nothing(self):
        self.assertFalse(self.register())
        self.assertFalse(self.target.exists())
        for data in (b"", b"\x7fELF", elf(32, 3), elf(32, 40), elf(64, 62)):
            with self.subTest(size=len(data), data=data[4:20]):
                self.library.write_bytes(data)
                self.assertFalse(self.register())
                self.assertFalse(self.target.exists())

    def test_the_file_goes_when_the_library_goes(self):
        self.library.write_bytes(elf(64, 183))
        self.register()
        self.library.unlink()
        self.assertFalse(self.register())
        self.assertFalse(self.target.exists())

    def test_steams_own_registration_wins(self):
        self.library.write_bytes(elf(64, 183))
        self.register()
        own = self.steam_file("steamoverlay_any_name.json", self.library)
        self.assertFalse(self.register())
        self.assertFalse(self.target.exists())
        self.assertTrue(own.exists())
        own.unlink()
        self.assertTrue(self.register())

    def test_a_truncated_library_removes_the_stale_file(self):
        for size in (6, 18, 19):
            with self.subTest(size=size):
                self.library.write_bytes(elf(64, 183))
                self.assertTrue(self.register())
                self.library.write_bytes(elf(64, 183)[:size])
                self.assertFalse(self.register())
                self.assertFalse(self.target.exists())

    def test_a_partly_written_library_is_refused(self):
        full = elf_with_sections(20000, 20000 - 64 * 30, 30)
        self.library.write_bytes(full)
        self.assertTrue(self.register())
        for size in (20, 63, 64, 4096, len(full) // 2, len(full) - 1):
            with self.subTest(size=size):
                self.library.write_bytes(full)
                self.assertTrue(self.register())
                self.library.write_bytes(full[:size])
                self.assertFalse(self.register())
                self.assertFalse(self.target.exists())

    def test_a_library_without_a_section_table_is_accepted(self):
        for offset, count in ((0, 0), (0, 30), (30000, 0)):
            with self.subTest(offset=offset, count=count):
                self.library.write_bytes(elf_with_sections(20000, offset, count))
                self.assertTrue(self.register())

    def test_an_unusable_library_path_does_not_hide_steams_own_registration(self):
        self.library.write_bytes(elf(64, 183))
        self.steam_file("b.json", self.library)
        for path in ("bad\0path", "bad\ud800path"):
            with self.subTest(path=ascii(path)):
                self.steam_file("a.json", path)
                self.assertFalse(self.register())
                self.assertFalse(self.target.exists())

    def test_a_layers_array_counts_as_steams_own_registration(self):
        self.library.write_bytes(elf(64, 183))
        own = self.steam_layers / "several.json"
        complete = self.layer(self.library)
        own.write_text(json.dumps({"file_format_version": "1.0.1", "layers": [{"name": "other"}, complete, None]}))
        self.assertFalse(self.register())
        self.assertFalse(self.target.exists())
        for layers in (complete, "text", None, 5, [], [5, []], [None, complete]):
            with self.subTest(layers=layers):
                own.write_text(json.dumps({"file_format_version": "1.0.1", "layers": layers}))
                self.assertTrue(self.register())

    def test_a_relative_library_path_starts_at_the_manifest_folder(self):
        self.library.write_bytes(elf(64, 183))
        relative = "../../Steam/steamrtarm64/" + self.library.name
        own = self.steam_file("relative.json", relative)
        self.assertFalse(self.register())
        self.assertFalse(self.target.exists())

    def test_a_bare_library_name_is_not_taken_from_the_working_directory(self):
        self.library.write_bytes(elf(64, 183))
        self.steam_file("name_only.json", self.library.name)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.library.parent)
        self.assertTrue(self.register())
        self.assertTrue(self.target.exists())

    def test_steams_registration_is_found_in_the_session_data_folder(self):
        self.library.write_bytes(elf(64, 183))
        data = self.root / "data"
        layers = data / "vulkan/implicit_layer.d"
        layers.mkdir(parents=True)
        (layers / "own.json").write_text(json.dumps({"file_format_version": "1.0.0", "layer": self.layer(self.library)}))
        register = lambda: COMPAT["register_overlay_layer"](str(self.steam), root=str(self.root))
        with mock.patch.dict(os.environ, {"HOME": str(self.home), "XDG_DATA_HOME": str(data)}):
            self.assertFalse(register())
            self.assertFalse(self.target.exists())
            self.assertTrue(self.register())
        with mock.patch.dict(os.environ, {"HOME": str(self.home), "XDG_DATA_HOME": ""}):
            self.assertTrue(register())
            self.steam_file("own.json", self.library)
            self.assertFalse(register())

    def test_a_manifest_the_loader_skips_does_not_hide_the_layer(self):
        self.library.write_bytes(elf(64, 183))
        own = self.steam_file("own.json", self.library)
        self.assertFalse(self.register())
        without_version = {"layer": self.layer(self.library)}
        own.write_text(json.dumps(without_version))
        self.assertTrue(self.register())
        self.assertTrue(self.target.exists())
        for changes in ({"name": None}, {"type": None}, {"type": "DEVICE"}, {"api_version": None}, {"api_version": 1},
                        {"implementation_version": None}, {"description": None}, {"disable_environment": None},
                        {"disable_environment": {}}, {"disable_environment": {"NAME": 1}}, {"disable_environment": ["NAME"]},
                        {"component_layers": []}, {"library_arch": "32"}, {"api_version": "1.1.3.207"},
                        {"name": "N" * 256}, {"description": "D" * 256}):
            with self.subTest(changes=changes):
                self.steam_file("own.json", self.library)
                self.assertFalse(self.register())
                self.steam_file("own.json", self.library, **changes)
                self.assertTrue(self.register())
                self.assertTrue(self.target.exists())

    def test_a_manifest_the_loader_accepts_counts_as_steams_own_registration(self):
        self.library.write_bytes(elf(64, 183))
        for changes in ({}, {"library_arch": "64"}, {"library_arch": None}, {"library_arch": 32}, {"type": "INSTANCE"},
                        {"api_version": "0.1.3.207"}, {"api_version": "1.3"}, {"name": "N" * 255},
                        {"enable_environment": {"ENABLE_VK_LAYER_VALVE_steam_overlay_1": "1"}},
                        {"enable_environment": {}}, {"functions": {}}, {"unknown": 1}):
            with self.subTest(changes=changes):
                self.steam_file("own.json", self.library, **changes)
                self.assertFalse(self.register())
                self.assertFalse(self.target.exists())

    def test_unreadable_layer_files_are_skipped(self):
        self.library.write_bytes(elf(64, 183))
        (self.steam_layers / "broken.json").write_text("{")
        (self.steam_layers / "list.json").write_text("[]")
        (self.steam_layers / "null.json").write_text('{"layer": null}')
        (self.steam_layers / "nested.json").write_text('{"layer": ' + "[" * 200000)
        self.assertTrue(self.register())


if __name__ == "__main__":
    unittest.main()
