import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ASSETS = "app/src/main/assets/linuxfs/"
SESSION_FILES = ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt"
SOURCES = ROOT / "app/src/main/java"


def source_text():
    files = sorted(SOURCES.rglob("*.kt")) + sorted(SOURCES.rglob("*.java"))
    text = "\n".join(f.read_text() for f in files)
    constants = dict(re.findall(r'const val (\w+) = "([^"]+)"', text))
    return re.sub(r"(?:\w+\.)*\b([A-Z][A-Z0-9_]+)\b(?! =)",
                  lambda m: '"' + constants[m.group(1)] + '"' if m.group(1) in constants else m.group(0), text)


def quoted(text, value):
    return '"' + value + '"' in text or '"/' + value + '"' in text


def installed(relative, text):
    folder, _, name = relative.rpartition("/")
    if quoted(text, relative) or (folder.count("/") >= 3 and quoted(text, folder)):
        return True
    if quoted(text, name) and ('"' + folder + '/$it"' in text or
                               (folder in ("x86_64", "i386") and '"$arch/$it"' in text)):
        return True
    return False


class RuntimeAssetStagingTest(unittest.TestCase):
    def test_every_recipe_output_in_the_runtime_is_installed_by_the_app(self):
        recipes = json.loads((ROOT / "tools/components/recipes.json").read_text())
        text = source_text()
        manifests = set(re.findall(r'const val \w+_MANIFEST = "([^"]+)"', SESSION_FILES.read_text()))
        missing = []
        for name, recipe in recipes.items():
            outputs = [o[len(ASSETS):] for o in recipe.get("outputs", []) if o.startswith(ASSETS)]
            if manifests.intersection(outputs):
                continue
            missing += [f"{name}: {o}" for o in outputs if not installed(o, text)]
        self.assertEqual(missing, [])


if __name__ == "__main__":
    unittest.main()
