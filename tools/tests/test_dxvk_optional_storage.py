from pathlib import Path
import re
import subprocess
import tempfile
import unittest

from tools.tests.test_dxvk_keyed_mutex import pre_image

ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / 'tools/dxvk/patches/0018-dxvk-make-8-and-16-bit-storage-buffer-access-optional.patch'
CHECK = ROOT / 'tools/dxvk/check_optional_storage.py'
TARGET = 'src/dxvk/dxvk_device_info.cpp'
FLAG = re.compile(r'ENABLE_FEATURE\(\s*[\w.]+\s*,\s*(\w+)\s*,\s*(true|false)\s*\)')


class OptionalStorageTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.tree = Path(temporary.name)
        (self.tree / 'src/dxvk').mkdir(parents=True)
        self.target = self.tree / TARGET
        self.target.write_text(pre_image(PATCH))

    def apply(self):
        subprocess.run(['git', 'apply', '--unsafe-paths', '--directory', str(self.tree), str(PATCH)],
                       check=True, cwd=self.tree)

    def run_check(self):
        return subprocess.run(['python3', '-I', str(CHECK), str(self.target)],
                              capture_output=True, text=True, timeout=60)

    def test_patched_source_lets_adreno_6xx_create_a_device(self):
        self.apply()
        result = self.run_check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('PASS', result.stdout)

    def test_unpatched_source_requires_both_storage_features(self):
        result = self.run_check()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('FAIL storageBuffer8BitAccess is required', result.stderr)
        self.assertIn('FAIL storageBuffer16BitAccess is required', result.stderr)

    def test_dropping_a_feature_instead_of_making_it_optional_fails(self):
        self.apply()
        source = self.target.read_text()
        self.target.write_text(re.sub(r'.*storageBuffer8BitAccess.*\n', '', source))
        result = self.run_check()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('FAIL storageBuffer8BitAccess is not listed', result.stderr)

    def test_patch_changes_no_other_feature(self):
        before = dict(FLAG.findall(pre_image(PATCH)))
        self.apply()
        after = dict(FLAG.findall(self.target.read_text()))
        self.assertEqual(before.keys(), after.keys())
        changed = {name for name in before if before[name] != after[name]}
        self.assertEqual(changed, {'storageBuffer8BitAccess', 'storageBuffer16BitAccess'})


if __name__ == '__main__':
    unittest.main()
