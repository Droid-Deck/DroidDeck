import re
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DRIRC = ROOT / "tools/linuxfs/overlay/usr/share/drirc.d/00-droiddeck-mesa.conf"
BUILD_LOCAL = ROOT / "tools/build_local.sh"
SESSION_FILES = ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt"
RECIPE = ROOT / "tools/components/recipes/runtime.sh"


class MesaDriconfOverlayTest(unittest.TestCase):
    def test_doom3_exe_builtin_redeclaration_workaround(self):
        root = ET.parse(DRIRC).getroot()
        apps = root.findall(".//application[@executable='Doom3.exe']")
        self.assertEqual(1, len(apps))
        options = {opt.get("name"): opt.get("value") for opt in apps[0].findall("option")}
        self.assertEqual("true", options.get("allow_glsl_builtin_variable_redeclaration"))
        self.assertEqual("true", options.get("force_glsl_extensions_warn"))

    def loop_bounds(self, lines):
        start = next(i for i, l in enumerate(lines) if l.startswith("for f in tools/linuxfs/overlay/usr/share/drirc.d/*; do"))
        end = next(i for i in range(start, len(lines)) if lines[i] == "done")
        return start, end

    def test_recipe_loop_stages_driconf_overlay(self):
        lines = RECIPE.read_text().splitlines()
        start, end = self.loop_bounds(lines)
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            src = tmp / "tools/linuxfs/overlay/usr/share/drirc.d"
            src.mkdir(parents=True)
            (src / "00-droiddeck-mesa.conf").write_text("x")
            script = tmp / "loop.sh"
            script.write_text("set -e\nD=out\n" + "\n".join(lines[start:end + 1]) + "\n")
            subprocess.run(["bash", str(script)], cwd=tmp, check=True)
            self.assertEqual("x", (tmp / "out/usr/share/drirc.d/00-droiddeck-mesa.conf").read_text())

    def opens_function(self, line):
        stripped = line.strip()
        return bool(re.match(r"^(function\s+)?[A-Za-z_][\w-]*\s*(\(\s*\))?\s*\{$", stripped)) and stripped != "{"

    def depth_before(self, lines, start):
        depth = 0
        for line in lines[:start]:
            words = line.split()
            if not words or words[0].startswith("#"):
                continue
            if words[0] in ("if", "for", "while", "until", "case") and words[-1] not in ("fi", "done", "esac"):
                depth += 1
            elif words[0] in ("fi", "done", "esac"):
                depth -= 1
            if self.opens_function(line):
                depth += 1
            elif words[0] == "}":
                depth -= 1
        return depth

    def test_recipe_loop_is_top_level(self):
        lines = RECIPE.read_text().splitlines()
        start, _ = self.loop_bounds(lines)
        self.assertEqual(0, self.depth_before(lines, start))

    def test_wrapped_loop_is_not_top_level(self):
        lines = ["if [ 1 -eq 0 ]; then", "for f in tools/linuxfs/overlay/usr/share/drirc.d/*; do", "done", "fi"]
        self.assertEqual(1, self.depth_before(lines, 1))

    def test_function_wrapped_loop_is_not_top_level(self):
        for header in ("stage_drirc() {", "function stage_drirc {", "stage_drirc () {"):
            lines = [header, "for f in tools/linuxfs/overlay/usr/share/drirc.d/*; do", "done", "}"]
            self.assertEqual(1, self.depth_before(lines, 1), header)

    def test_build_local_loop_copies_driconf_overlay(self):
        lines = BUILD_LOCAL.read_text().splitlines()
        start = next(i for i, l in enumerate(lines) if l.strip() == "for f in tools/linuxfs/overlay/usr/share/drirc.d/*; do")
        self.assertEqual('[ -f "$f" ] && put "$f" "$d/usr/share/drirc.d/$(basename "$f")"', lines[start + 1].strip())
        self.assertEqual("done", lines[start + 2].strip())

    def test_session_files_stage_driconf_overlay(self):
        lines = SESSION_FILES.read_text().splitlines()
        start = next(i for i, l in enumerate(lines) if l.strip() == "val files = arrayOf(")
        end = next(i for i in range(start + 1, len(lines)) if lines[i].strip() == ")")
        body = "\n".join(l for l in lines[start:end + 1] if not l.strip().startswith(("//", "*", "/*")))
        self.assertRegex(body, r'(?m)^\s*"usr/share/drirc\.d/00-droiddeck-mesa\.conf" to "usr/share/drirc\.d/00-droiddeck-mesa\.conf",$')


if __name__ == "__main__":
    unittest.main()
