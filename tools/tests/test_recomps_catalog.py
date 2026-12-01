import importlib.util
import json
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location(
    'build_catalog', Path(__file__).resolve().parents[1] / 'recomps' / 'build_catalog.py')
build_catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build_catalog)

CURATED = {"schema": 1, "recomps": [{
    "id": "zelda64recomp", "name": "Zelda 64: Recompiled", "repo": "Zelda64Recomp/Zelda64Recomp",
    "builds": {"linux-arm64": {"asset": "^Z-ARM64\\.zip$", "entry": "Zelda64Recompiled"}},
    "data": {"kind": "rom", "label": "Majora's Mask ROM"},
}]}

RL = {"updated": "2026-11-30", "apps": [
    {"id": "zelda64recomp", "name": "Zelda 64", "repo": "Zelda64Recomp/Zelda64Recomp", "tag": "v1.2.2", "origin": "n64",
     "assets": {"windows": "Z-*-Windows.zip", "linux": "Z-*-Linux-X64.zip"},
     "files": {"windows": {"name": "Z-v1.2.2-Windows.zip", "sha256": "a" * 64}}, "downloads": 10},
    {"id": "otherm-recomp", "name": "Other M", "repo": "o/otherm", "tag": "1.0", "origin": "wii", "downloads": 5,
     "assets": {"windows": "OtherM.zip", "linux": "OtherM-Flatpak.zip"}, "boot": {"kind": "portable", "start": "OtherM.exe",
     "files": {"what": "Your Metroid: Other M disc"}}, "setup_required": True, "setup_steps": ["Run setup.bat once."]},
    {"id": "gone", "name": "Gone", "repo": "o/gone", "archived": True, "assets": {"windows": "g.zip"}},
    {"id": "tool", "name": "Tool", "repo": "o/tool", "boot": {"kind": "not-a-game"}, "assets": {"windows": "t.zip"}},
]}

RECOMPA = {"generated_at": "2026-11-30", "ports": [
    {"id": "zelda64recomp", "name": "Majora", "upstream": "https://github.com/Zelda64Recomp/Zelda64Recomp", "original_platform": "n64",
     "requirements": {"abi": ["arm64-v8a"]}, "forks": [
         {"repo": "x/Zelda-Android", "name": "Zelda Android", "package": "com.z.mm", "signer_sha256": "b" * 64, "downloads": 9,
          "release": {"tag": "a1", "published_at": "p", "asset": {"name": "z.apk", "url": "https://h/z.apk", "sha256": "c" * 64}}}]},
    {"id": "x86only", "name": "X", "upstream": "https://github.com/o/x", "requirements": {"abi": ["x86_64"]}, "forks": []},
    {"id": "sm64", "name": "SM64", "upstream": "https://github.com/o/sm64", "original_platform": "n64", "type": "decomp",
     "requirements": {"abi": ["arm64-v8a"]},
     "assets": [{"label": "SM64 ROM", "accepted": [{"sha1": "9BEF1128717F958171A4AFAC3ED78EE2BB4E86CE"}], "instructions_md": "Pick `sm64.z64`.\n"}],
     "forks": [{"repo": "y/sm64", "package": "com.y.sm64", "signer_sha256": "d" * 64, "downloads": 1,
                "release": {"tag": "r2", "asset": {"name": "sm64.apk", "url": "https://h/s.apk", "sha256": "e" * 64}}}]},
]}


class RecompsCatalogTest(unittest.TestCase):
    def setUp(self):
        self.catalog = build_catalog.build(json.loads(json.dumps(CURATED)), RL, RECOMPA, resolve=False)
        self.by_id = {e["id"]: e for e in self.catalog["recomps"]}

    def test_curated_entries_win_and_gain_builds_and_credits_from_both_catalogs(self):
        z = self.by_id["zelda64recomp"]
        self.assertEqual(["droiddeck", "recomp-launcher", "recompa"], z["sources"])
        self.assertEqual("Zelda 64: Recompiled", z["name"])
        self.assertEqual({"linux-arm64", "linux-x64", "windows-x64", "android"}, set(z["builds"]))
        self.assertEqual("Z-v1.2.2-Windows.zip", z["builds"]["windows-x64"]["file"])
        self.assertEqual("a" * 64, z["builds"]["windows-x64"]["sha256"])
        self.assertEqual("com.z.mm", z["builds"]["android"]["package"])
        self.assertEqual("a1", z["android_release"]["tag"])

    def test_recomp_launcher_entries_keep_setup_and_data_and_drop_what_cannot_run(self):
        m = self.by_id["otherm-recomp"]
        self.assertEqual(["windows-x64"], list(m["builds"]))
        self.assertEqual("OtherM.exe", m["builds"]["windows-x64"]["entry"])
        self.assertEqual("OtherM.zip", m["builds"]["windows-x64"]["file"])
        self.assertEqual("Your Metroid: Other M disc", m["data"]["label"])
        self.assertIn("setup.bat", m["setup"])
        self.assertEqual("Wii", m["origin"])
        self.assertNotIn("gone", self.by_id)
        self.assertNotIn("tool", self.by_id)

    def test_recompa_android_ports_bring_their_rom_requirements(self):
        self.assertNotIn("x86only", self.by_id)
        s = self.by_id["sm64"]
        self.assertEqual(["recompa"], s["sources"])
        self.assertEqual("r2", s["release"]["tag"])
        self.assertEqual("https://h/s.apk", s["builds"]["android"]["url"])
        self.assertEqual(["9bef1128717f958171a4afac3ed78ee2bb4e86ce"], s["data"]["sha1"])
        self.assertEqual("rom", s["data"]["kind"])
        self.assertEqual("Pick sm64.z64.", s["data"]["note"])

    def test_globs_become_anchored_patterns(self):
        self.assertEqual("^Z\\-.*\\-Linux\\-X64\\.zip$", build_catalog.glob_regex("Z-*-Linux-X64.zip"))


if __name__ == "__main__":
    unittest.main()
