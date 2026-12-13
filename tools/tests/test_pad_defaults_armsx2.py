import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
SCRIPT = REPO / "tools/linuxfs/overlay/usr/local/bin/droiddeck-pad-defaults"
BIOS = "ps2-0230a-20080220.bin"


class Armsx2Bios(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.roms = self.tmp / "ROMs"
        self.roms.mkdir()
        self.ini = self.tmp / "ARMSX2/inis/PCSX2.ini"
        script = self.tmp / "pad-defaults.py"
        script.write_text(SCRIPT.read_text().replace('ROMS = "/root/ROMs"', f"ROMS = {str(self.roms)!r}"))
        self.script = script

    def run_script(self):
        env = {"HOME": str(self.tmp), "XDG_CONFIG_HOME": str(self.tmp), "PATH": os.environ["PATH"]}
        subprocess.run([sys.executable, "-I", str(self.script)], env=env, check=True, capture_output=True)
        values = {}
        section = ""
        for line in self.ini.read_text().splitlines():
            if line.startswith("["):
                section = line.strip("[]")
            elif "=" in line:
                key, _, value = line.partition("=")
                values[f"{section}/{key.strip()}"] = value.strip()
        return values

    def bios(self, folder):
        folder.mkdir(parents=True, exist_ok=True)
        with open(folder / BIOS, "wb") as f:
            f.truncate(4 << 20)

    def test_bios_in_roms_root_is_found_on_first_run(self):
        self.bios(self.roms / "bios")
        values = self.run_script()
        self.assertEqual(values["Folders/Bios"], str(self.roms / "bios"))
        self.assertEqual(values["Filenames/BIOS"], BIOS)

    def test_bios_placed_after_first_run_is_found(self):
        first = self.run_script()
        self.assertEqual(first["Folders/Bios"], str(self.roms / "ps2/bios"))
        self.assertNotIn("Filenames/BIOS", first)
        self.bios(self.roms / "bios")
        values = self.run_script()
        self.assertEqual(values["Folders/Bios"], str(self.roms / "bios"))
        self.assertEqual(values["Filenames/BIOS"], BIOS)

    def test_bios_folder_is_saved_when_the_ini_has_none(self):
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text("[UI]\nSettingsVersion = 1\nSetupWizardIncomplete = false\n")
        self.bios(self.roms / "bios")
        values = self.run_script()
        self.assertEqual(values["Folders/Bios"], str(self.roms / "bios"))
        self.assertEqual(values["Filenames/BIOS"], BIOS)

    def test_saved_bios_filename_gets_its_folder_written(self):
        self.ini.parent.mkdir(parents=True)
        self.ini.write_text(f"[UI]\nSettingsVersion = 1\n\n[Filenames]\nBIOS = {BIOS}\n")
        self.bios(self.roms / "bios")
        values = self.run_script()
        self.assertEqual(values["Folders/Bios"], str(self.roms / "bios"))
        self.assertEqual(values["Filenames/BIOS"], BIOS)

    def test_ps2_bios_folder_is_preferred(self):
        self.bios(self.roms / "ps2/bios")
        self.bios(self.roms / "bios")
        values = self.run_script()
        self.assertEqual(values["Folders/Bios"], str(self.roms / "ps2/bios"))
        self.assertEqual(values["Filenames/BIOS"], BIOS)


if __name__ == "__main__":
    unittest.main()
