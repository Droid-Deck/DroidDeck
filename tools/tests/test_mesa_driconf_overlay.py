import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DRIRC = ROOT / "tools/linuxfs/overlay/usr/share/drirc.d/00-droiddeck-mesa.conf"
BUILD_LOCAL = ROOT / "tools/build_local.sh"
RECIPE = ROOT / "tools/components/recipes/runtime.sh"


class MesaDriconfOverlayTest(unittest.TestCase):
    def test_doom3_exe_builtin_redeclaration_workaround(self):
        root = ET.parse(DRIRC).getroot()
        apps = root.findall(".//application[@executable='Doom3.exe']")
        self.assertEqual(1, len(apps))
        options = {opt.get("name"): opt.get("value") for opt in apps[0].findall("option")}
        self.assertEqual("true", options.get("allow_glsl_builtin_variable_redeclaration"))
        self.assertEqual("true", options.get("force_glsl_extensions_warn"))

    def test_staging_loops_copy_driconf_overlay(self):
        for path, copy in ((BUILD_LOCAL, 'put "$f" "$d/usr/share/drirc.d/$(basename "$f")"'),
                           (RECIPE, 'install -Dm644 "$f" "$D/usr/share/drirc.d/$(basename "$f")"')):
            lines = [l.strip() for l in path.read_text().splitlines() if not l.strip().startswith("#")]
            header = "for f in tools/linuxfs/overlay/usr/share/drirc.d/*; do"
            self.assertIn(header, lines, path.name)
            body = lines[lines.index(header) + 1]
            self.assertEqual('[ -f "$f" ] && ' + copy, body, path.name)


if __name__ == "__main__":
    unittest.main()
