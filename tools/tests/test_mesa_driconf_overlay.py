import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DRIRC = ROOT / "tools/linuxfs/overlay/usr/share/drirc.d/00-droiddeck-mesa.conf"
BUILD_LOCAL = ROOT / "tools/build_local.sh"


class MesaDriconfOverlayTest(unittest.TestCase):
    def test_doom3_exe_builtin_redeclaration_workaround(self):
        root = ET.parse(DRIRC).getroot()
        apps = root.findall(".//application[@executable='Doom3.exe']")
        self.assertEqual(1, len(apps))
        options = {opt.get("name"): opt.get("value") for opt in apps[0].findall("option")}
        self.assertEqual("true", options.get("allow_glsl_builtin_variable_redeclaration"))
        self.assertEqual("true", options.get("force_glsl_extensions_warn"))

    def test_build_local_stages_driconf_overlay(self):
        text = BUILD_LOCAL.read_text()
        self.assertIn("tools/linuxfs/overlay/usr/share/drirc.d/*", text)
        self.assertIn('/usr/share/drirc.d/', text)


if __name__ == "__main__":
    unittest.main()
