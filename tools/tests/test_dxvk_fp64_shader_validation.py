import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_dxvk_keyed_mutex import pre_image

ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / 'tools/dxvk/patches/0017-d3d11-accept-fp64-shaders-on-turnip-softfloat64.patch'
CHECK = ROOT / 'tools/dxvk/check_fp64_shader_validation.py'
TARGET = 'src/d3d11/d3d11_device.cpp'


@unittest.skipUnless(shutil.which(os.environ.get('HOST_CXX', 'c++')), 'needs a native C++ compiler')
class Fp64ShaderValidationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.tree = Path(temporary.name)
        (self.tree / 'src/d3d11').mkdir(parents=True)
        self.target = self.tree / TARGET
        self.target.write_text(pre_image(PATCH))

    def run_check(self):
        return subprocess.run(['python3', '-I', str(CHECK), str(self.target)],
                              capture_output=True, text=True, timeout=120)

    def test_patched_source_accepts_fp64_only_where_the_driver_lowers_it(self):
        subprocess.run(['git', 'apply', '--unsafe-paths', '--directory', str(self.tree), str(PATCH)],
                       check=True, cwd=self.tree)
        result = self.run_check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('PASS', result.stdout)

    def test_unpatched_source_rejects_fp64_on_turnip(self):
        result = self.run_check()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('FAIL Turnip 26.0 without fp64', result.stderr)
        self.assertNotIn('FAIL Turnip 25.3', result.stderr)
        self.assertNotIn('FAIL Qualcomm', result.stderr)
        self.assertNotIn('FAIL RADV', result.stderr)


if __name__ == '__main__':
    unittest.main()
