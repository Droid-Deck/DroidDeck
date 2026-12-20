import subprocess
import tempfile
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

    def test_recipe_loop_stages_driconf_overlay(self):
        lines = RECIPE.read_text().splitlines()
        start = next(i for i, l in enumerate(lines) if l.startswith("for f in tools/linuxfs/overlay/usr/share/drirc.d/*"))
        end = next(i for i in range(start, len(lines)) if lines[i] == "done")
        self.assertEqual("", "".join(l for l in lines[:start] if l.strip() in ("if false; then",)))
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            src = tmp / "tools/linuxfs/overlay/usr/share/drirc.d"
            src.mkdir(parents=True)
            (src / "00-droiddeck-mesa.conf").write_text("x")
            script = tmp / "loop.sh"
            script.write_text("set -e\nD=out\n" + "\n".join(lines[start:end + 1]) + "\n")
            subprocess.run(["bash", str(script)], cwd=tmp, check=True)
            self.assertEqual("x", (tmp / "out/usr/share/drirc.d/00-droiddeck-mesa.conf").read_text())

    def test_recipe_loop_is_unconditional(self):
        lines = RECIPE.read_text().splitlines()
        start = next(i for i, l in enumerate(lines) if l.startswith("for f in tools/linuxfs/overlay/usr/share/drirc.d/*"))
        self.assertFalse(lines[start].startswith((" ", "\t")))

    def test_build_local_loop_copies_driconf_overlay(self):
        text = BUILD_LOCAL.read_text()
        self.assertIn('put "$f" "$d/usr/share/drirc.d/$(basename "$f")"', text)


if __name__ == "__main__":
    unittest.main()
