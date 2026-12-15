import re
import unittest
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
GRADLE = TOOLS.parent / "app" / "build.gradle"


def bundled():
    match = re.search(r"from\(rootProject\.file\('tools'\)\)\s*\{\s*include ([^;]+);\s*into\('agent/ctl'\)", GRADLE.read_text())
    return set(re.findall(r"'([^']+)'", match.group(1)))


def local_imports(path):
    names = set()
    for line in path.read_text().splitlines():
        found = re.match(r"\s*(?:from\s+([A-Za-z_]\w*)\s+import|import\s+([A-Za-z_]\w*))", line)
        if found:
            name = found.group(1) or found.group(2)
            if (TOOLS / f"{name}.py").is_file():
                names.add(f"{name}.py")
    return names


class AgentCtlBundleTest(unittest.TestCase):
    """The app copies agent/ctl into the userland; every tools module droiddeckctl loads must be in it."""

    def test_every_local_import_is_bundled(self):
        files = bundled()
        pending = [name for name in ("droiddeckctl", "droiddeck-scenario") if name in files]
        self.assertEqual(len(pending), 2)
        seen = set()
        while pending:
            name = pending.pop()
            if name in seen:
                continue
            seen.add(name)
            for module in local_imports(TOOLS / name):
                self.assertIn(module, files, f"{name} imports {module}, which app/build.gradle does not bundle into agent/ctl")
                pending.append(module)


if __name__ == "__main__":
    unittest.main()
