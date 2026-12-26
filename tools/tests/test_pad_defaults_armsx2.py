import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import unittest

REPO = Path(__file__).resolve().parents[2]
SCRIPT = REPO / "tools/linuxfs/overlay/usr/local/bin/droiddeck-pad-defaults"


def write_ps2_bios(path: Path, size: int = 4 << 20, offset: int = 0x1000) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "wb") as f:
        f.truncate(size)
        f.seek(offset)
        f.write(struct.pack("<10sHI", b"RESET", 0, 0x2700))
        f.write(struct.pack("<10sHI", b"ROMDIR", 0, 0x100))
        f.write(struct.pack("<10sHI", b"EXTINFO", 0, 0x100))
        f.write(struct.pack("<10sHI", b"ROMVER", 0, 0x10))
        f.write(b"\x00" * 16)
    return path


def write_dummy_file(path: Path, size: int = 4 << 20, header: bytes = b"PK\x03\x04") -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "wb") as f:
        f.truncate(size)
        f.seek(0)
        f.write(header)
    return path


def parse_ini(path: Path) -> dict[tuple[str, str], str]:
    section = None
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        s = line.strip()
        if s.startswith("[") and s.endswith("]"):
            section = s[1:-1].strip()
        elif section and "=" in line:
            key, val = line.split("=", 1)
            values[(section, key.strip())] = val.strip()
    return values


class Armsx2BiosDefaults(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.roms = self.tmp / "ROMs"
        self.roms.mkdir()
        self.config_home = self.tmp / "config"
        self.ini = self.config_home / "ARMSX2/inis/PCSX2.ini"
        self.script = self.tmp / "pad-defaults.py"
        text = SCRIPT.read_text(encoding="utf-8").replace('ROMS = "/root/ROMs"', f"ROMS = {str(self.roms)!r}")
        self.script.write_text(text, encoding="utf-8")

    def run_script(self) -> dict[tuple[str, str], str]:
        env = {"HOME": str(self.tmp), "XDG_CONFIG_HOME": str(self.config_home), "PATH": os.environ["PATH"]}
        subprocess.run([sys.executable, "-I", str(self.script)], env=env, check=True, capture_output=True)
        return parse_ini(self.ini)

    def test_standard_ps2_bios_folder(self):
        write_ps2_bios(self.roms / "ps2/bios/ps2-0230a-20080220.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "ps2/bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")
        before = self.ini.read_bytes()
        self.run_script()
        self.assertEqual(self.ini.read_bytes(), before)

    def test_ps2_bios_folder_has_priority_over_root_bios(self):
        write_ps2_bios(self.roms / "ps2/bios/scph39001.bin")
        write_ps2_bios(self.roms / "bios/other.bin")
        write_ps2_bios(self.roms / "root.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "ps2/bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "scph39001.bin")

    def test_root_roms_bios_subfolders_are_detected(self):
        for sub in ("bios", "BIOS", "firmware"):
            with self.subTest(sub=sub):
                shutil.rmtree(self.roms)
                shutil.rmtree(self.config_home, ignore_errors=True)
                self.roms.mkdir()
                write_ps2_bios(self.roms / sub / "ps2-0230a-20080220.bin")
                values = self.run_script()
                self.assertEqual(values[("Folders", "Bios")], str(self.roms / sub))
                self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")
                self.assertFalse((self.roms / "ps2/bios").exists())

    def test_root_roms_direct_bios_ignores_non_bios_files(self):
        write_dummy_file(self.roms / "00-game.iso", size=5 << 20, header=b"CD001")
        write_dummy_file(self.roms / "01-archive.zip", size=4 << 20)
        write_ps2_bios(self.roms / "ps2-0230a-20080220.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")
        self.assertFalse((self.roms / "ps2/bios").exists())

    def test_existing_ini_with_default_relative_bios_dir_recovers(self):
        self.ini.parent.mkdir(parents=True)
        (self.config_home / "ARMSX2/bios").mkdir(parents=True)
        self.ini.write_text("[UI]\nSettingsVersion = 1\n\n[Folders]\nBios = bios\n", encoding="utf-8")
        write_ps2_bios(self.roms / "ps2/bios/ps2-0230a-20080220.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "ps2/bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_existing_ini_with_empty_ps2_bios_dir_falls_back_to_root_bios(self):
        (self.roms / "ps2/bios").mkdir(parents=True)
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            f"[UI]\nSettingsVersion = 1\n\n[Folders]\nBios = {self.roms / 'ps2/bios'}\n",
            encoding="utf-8",
        )
        write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_existing_ini_missing_folders_bios_writes_both_keys(self):
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text("[UI]\nSettingsVersion = 1\n", encoding="utf-8")
        write_ps2_bios(self.roms / "ps2/bios/ps2-0230a-20080220.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "ps2/bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_existing_ini_recovers_from_invalid_configured_bios_filename(self):
        write_dummy_file(self.roms / "ps2/bios/00-not-a-bios.zip", size=4 << 20)
        write_ps2_bios(self.roms / "ps2/bios/ps2-0230a-20080220.bin")
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            f"[Folders]\nBios = {self.roms / 'ps2/bios'}\n\n"
            "[Filenames]\nBIOS = 00-not-a-bios.zip\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "ps2/bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_existing_ini_recovers_from_truncated_configured_bios(self):
        write_ps2_bios(self.roms / "ps2/bios/00-truncated.bin", size=1 << 20)
        write_ps2_bios(self.roms / "ps2/bios/ps2-0230a-20080220.bin", size=4 << 20)
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            f"[Folders]\nBios = {self.roms / 'ps2/bios'}\n\n"
            "[Filenames]\nBIOS = 00-truncated.bin\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "ps2/bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_custom_user_bios_folder_with_valid_bios_is_preserved(self):
        custom = self.tmp / "my-bios"
        write_ps2_bios(custom / "custom.bin")
        write_ps2_bios(self.roms / "ps2/bios/other.bin")
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            f"[UI]\nSettingsVersion = 1\n\n[Folders]\nBios = {custom}\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(custom))
        self.assertEqual(values[("Filenames", "BIOS")], "custom.bin")

    def test_custom_user_bios_folder_preserved_when_no_bios_exists_anywhere(self):
        custom = self.tmp / "my-bios"
        custom.mkdir()
        write_dummy_file(self.roms / "not-a-bios.bin", size=4 << 20, header=b"\x00" * 16)
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            f"[UI]\nSettingsVersion = 1\n\n[Folders]\nBios = {custom}\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(custom))
        self.assertNotIn(("Filenames", "BIOS"), values)

    def test_prefers_us_bios_when_multiple_dumps_present(self):
        write_ps2_bios(self.roms / "bios/scph-10000-jp.bin")
        write_ps2_bios(self.roms / "bios/scph-39001-usa.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "scph-39001-usa.bin")

    def test_false_positive_reset_before_real_romdir_still_detects_bios(self):
        bios = write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin", offset=0x20000)
        with open(bios, "r+b") as f:
            f.seek(0x1000)
            f.write(struct.pack("<10sHI", b"RESET", 0, 0x10))
            f.write(b"\x00" * 16)
            f.seek(0x20000 - 0x40)
            f.write(struct.pack("<10sHI", b"RESET", 0, 0x10))
            f.write(b"NOTNULLTER" + b"\x00" * 6)
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_romdir_across_chunk_boundary_is_detected(self):
        write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin", offset=65536 - 16)
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_nested_bios_subfolder_and_mixed_case_bios_dir_are_detected(self):
        leaf = self.roms / "Bios/ps2"
        write_ps2_bios(leaf / "ps2-0230a-20080220.bin")
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(leaf))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_existing_ini_with_bom_and_case_variant_keys_is_updated_in_place(self):
        write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin")
        self.ini.parent.mkdir(parents=True)
        self.ini.write_bytes(
            "\ufeff[UI]\nSettingsVersion = 1\nSetupWizardIncomplete = true\n\n"
            "[folders]\nbios = /stale/empty\n\n"
            "[filenames]\nbios = missing.bin\n".encode("utf-8")
        )
        values = self.run_script()
        self.assertEqual(values[("UI", "SetupWizardIncomplete")], "false")
        self.assertEqual(values[("folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("filenames", "BIOS")], "ps2-0230a-20080220.bin")
        lines = self.ini.read_text(encoding="utf-8").splitlines()
        self.assertEqual(sum(1 for l in lines if l.lower().startswith("bios =")), 2)

    def test_existing_ini_with_absolute_filename_bios_recovers(self):
        bios = write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin")
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            "[Folders]\nBios = bios\n\n"
            f"[Filenames]\nBIOS = {bios}\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_repeated_reset_4mb_file_is_rejected_in_linear_time(self):
        path = self.roms / "bios/repeated-reset.bin"
        path.parent.mkdir(parents=True, exist_ok=True)
        record = b"RESET\x00" + b"\x00" * 10
        with open(path, "wb") as f:
            f.write(record * ((4 << 20) // 16))
        start = time.monotonic()
        values = self.run_script()
        elapsed = time.monotonic() - start
        self.assertLess(elapsed, 10.0)
        self.assertNotIn(("Filenames", "BIOS"), values)

    def test_rejected_reset_chain_across_chunk_boundary_before_valid_romdir(self):
        bios = write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin", offset=0x12010)
        record = b"RESET\x00" + b"\x00" * 10
        with open(bios, "r+b") as f:
            f.seek(0xF000)
            f.write(record * ((0x12000 - 0xF000) // 16))
            f.write(b"\x00" * 16)
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")

    def test_romdir_at_end_of_8mb_bios_is_detected(self):
        write_ps2_bios(self.roms / "bios/ps2-8mb.bin", size=8 << 20, offset=(8 << 20) - 80)
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-8mb.bin")

    def test_duckstation_pad1_section_matching_remains_case_sensitive(self):
        ds_ini = self.config_home / "duckstation/settings.ini"
        ds_ini.parent.mkdir(parents=True, exist_ok=True)
        for case, body in (
            ("lowercase_with_sdl", "[pad1]\nUp = SDL-0/DPadUp\n\n[Pad1]\nType = AnalogController\n"),
            ("lowercase_without_sdl", "[pad1]\nType = None\n\n[Pad1]\nType = AnalogController\n"),
            ("canonical_only", "[Pad1]\nType = AnalogController\n"),
        ):
            with self.subTest(case=case):
                ds_ini.write_text(body, encoding="utf-8")
                self.run_script()
                values = parse_ini(ds_ini)
                self.assertEqual(values.get(("Pad1", "Up")), "SDL-0/DPadUp")
                self.assertEqual(values.get(("Pad1", "Cross")), "SDL-0/A")

    def test_duplicate_case_variant_folders_preserves_valid_custom_bios(self):
        custom = self.tmp / "custom-bios"
        write_ps2_bios(custom / "custom.bin")
        write_ps2_bios(self.roms / "bios/other.bin")
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            "[folders]\nSnapshots = snaps\n\n"
            f"[Folders]\nBios = {custom}\n\n"
            "[Filenames]\nBIOS = custom.bin\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(custom))
        self.assertNotIn(("folders", "Bios"), values)
        self.assertEqual(values[("Filenames", "BIOS")], "custom.bin")

    def test_duplicate_case_variant_folders_updates_stale_bios_in_place(self):
        write_ps2_bios(self.roms / "bios/ps2-0230a-20080220.bin")
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            "[folders]\nSnapshots = snaps\n\n"
            "[Folders]\nBios = /missing/bios\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Folders", "Bios")], str(self.roms / "bios"))
        self.assertNotIn(("folders", "Bios"), values)
        self.assertEqual(values[("Filenames", "BIOS")], "ps2-0230a-20080220.bin")
        lines = self.ini.read_text(encoding="utf-8").splitlines()
        self.assertEqual(sum(1 for l in lines if l.lower().startswith("bios =")), 2)

    def test_duplicate_case_variant_pad1_preserves_existing_sdl_bindings(self):
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            "[pad1]\nType = DualShock2\n\n"
            "[Pad1]\nUp = SDL-1/DPadUp\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("Pad1", "Up")], "SDL-1/DPadUp")
        self.assertNotIn(("pad1", "Up"), values)
        self.assertNotIn(("pad1", "Cross"), values)

    def test_duplicate_case_variant_pad1_does_not_duplicate_type(self):
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(
            "[UI]\nSettingsVersion = 1\n\n"
            "[pad1]\nVibration = true\n\n"
            "[Pad1]\ntype = DualShock2\n",
            encoding="utf-8",
        )
        values = self.run_script()
        self.assertEqual(values[("pad1", "Up")], "SDL-0/DPadUp")
        self.assertNotIn(("pad1", "Type"), values)
        lines = self.ini.read_text(encoding="utf-8").splitlines()
        self.assertEqual(sum(1 for l in lines if l.lower().startswith("type =")), 1)

    def test_commented_bindings_do_not_suppress_defaults(self):
        self.ini.parent.mkdir(parents=True)
        for prefix in (";", "#"):
            with self.subTest(prefix=prefix):
                self.ini.write_text(
                    "[UI]\nSettingsVersion = 1\n\n"
                    "[Pad1]\nType = DualShock2\n\n"
                    f"[pad1]\n  {prefix} Up = SDL-1/DPadUp\n\n"
                    f"[Hotkeys]\n{prefix} OpenPauseMenu = SDL-0/Guide\n\n"
                    f"[GameList]\n{prefix} RecursivePaths = {self.roms}/ps2\n",
                    encoding="utf-8",
                )
                values = self.run_script()
                self.assertEqual(values[("Pad1", "Up")], "SDL-0/DPadUp")
                self.assertEqual(values[("Pad1", "Cross")], "SDL-0/FaceSouth")
                self.assertEqual(values[("Hotkeys", "OpenPauseMenu")], "SDL-0/Guide")
                self.assertEqual(values[("GameList", "RecursivePaths")], str(self.roms / "ps2"))


if __name__ == "__main__":
    unittest.main()
