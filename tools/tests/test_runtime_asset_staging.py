import importlib.util
import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ASSETS = "app/src/main/assets/linuxfs/"
SESSION_FILES = ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt"
SOURCES = ROOT / "app/src/main/java"


def staging_text():
    sources = sorted(SOURCES.rglob("*.kt")) + sorted(SOURCES.rglob("*.java"))
    constants = dict(re.findall(r'const val (\w+) = "([^"]+)"', "\n".join(f.read_text() for f in sources)))
    return re.sub(r"(?:\w+\.)*\b([A-Z][A-Z0-9_]+)\b(?! =)",
                  lambda m: '"' + constants[m.group(1)] + '"' if m.group(1) in constants else m.group(0),
                  SESSION_FILES.read_text())


def templated(text):
    paths = set()
    for items, template in re.findall(r'listOf\(([^()]*)\)(?:\s*\+\s*\w+\s*\))?\s*\.map\s*\{\s*"([^"]*)\$it"', text):
        names = re.findall(r'"([^"]+)"', items)
        prefixes = [template.replace("$arch", arch) for arch in ("x86_64", "i386")] if "$arch" in template else [template]
        paths |= {prefix + name for prefix in prefixes for name in names}
    return paths


def staged(relative, text, paths):
    return '"' + relative + '"' in text or relative in paths


def ime_managed():
    spec = importlib.util.spec_from_file_location("ime_prepare", ROOT / "tools/ime/prepare.py")
    ime = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(ime)
    files = {ime.MANIFEST, ime.PROFILE, f"{ime.LIBRARY_DIR}/{ime.ENGINE_NAME}"}
    files |= {path for paths in ime.DATA.values() for path in paths}
    files |= {f"{ime.LIBRARY_DIR}/{Path(path).name}" for paths in ime.LIBRARIES.values() for path in paths}
    return lambda relative: relative in files or relative.startswith(ime.LICENSES + "/")


def pack_folders():
    gradle = (ROOT / "app/build.gradle").read_text()
    pattern = re.search(r"ignoreAssetsPattern '([^']+)'", gradle).group(1)
    folders = {entry[len("<dir>"):] for entry in pattern.split(":") if entry.startswith("<dir>") and "*" not in entry}
    for block in re.findall(r"ignoredAssetDirs\s*\+?=\s*\[([^\]]+)\]", gradle, re.S):
        folders |= set(re.findall(r"'([^']+)'", block))
    return folders


class RuntimeAssetStagingTest(unittest.TestCase):
    def test_every_recipe_output_in_the_runtime_is_installed_by_the_app(self):
        recipes = json.loads((ROOT / "tools/components/recipes.json").read_text())
        text = staging_text()
        paths = templated(text)
        managed = ime_managed()
        packs = pack_folders()
        missing = []
        for name, recipe in recipes.items():
            for output in recipe.get("outputs", []):
                if not output.startswith(ASSETS):
                    continue
                relative = output[len(ASSETS):]
                if managed(relative) or packs.intersection(relative.split("/")[:-1]):
                    continue
                if not staged(relative, text, paths):
                    missing.append(f"{name}: {relative}")
        self.assertEqual(missing, [])


if __name__ == "__main__":
    unittest.main()
