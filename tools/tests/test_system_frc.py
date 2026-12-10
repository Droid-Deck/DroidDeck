"""Exercise how the compositor detects the system's GPP frame interpolation (waylandcomp/src/system_frc.c)."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
SRC = REPO / 'app/src/main/cpp/waylandcomp/src'

FAKE_HEADER = '''
#pragma once
#include <stdint.h>
#define PROP_VALUE_MAX 92
typedef struct prop_info prop_info;
int __system_property_get(const char *name, char *value);
const prop_info *__system_property_find(const char *name);
uint32_t __system_property_serial(const prop_info *pi);
void __system_property_read_callback(const prop_info *pi,
                                     void (*cb)(void *cookie, const char *name, const char *value, uint32_t serial),
                                     void *cookie);
'''


class SystemFrcTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            raise unittest.SkipTest('A host C compiler is required')
        cls.temp = tempfile.TemporaryDirectory(prefix='droiddeck-system-frc-')
        cls.addClassCleanup(cls.temp.cleanup)
        include = Path(cls.temp.name) / 'include'
        (include / 'sys').mkdir(parents=True)
        (include / 'sys/system_properties.h').write_text(FAKE_HEADER)
        cls.binary = Path(cls.temp.name) / 'system-frc-test'
        subprocess.run([compiler, '-std=c11', '-Wall', '-Wextra', '-Werror', '-I', str(include), '-I', str(SRC),
                        str(SRC / 'system_frc.c'), str(REPO / 'tools/tests/system_frc_harness.c'),
                        '-o', str(cls.binary)],
                       check=True, capture_output=True, text=True)

    def test_follows_the_interpolation_rate_property(self):
        result = subprocess.run([str(self.binary)], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('PASS: system frame interpolation property', result.stdout)
        self.assertIn('PASS: system frame interpolation probe', result.stdout)

    def test_compositor_pauses_zero_copy_for_it(self):
        compositor = (SRC / 'compositor.c').read_text()
        self.assertIn('const int frc_ok = !g_scene_layer_only && !vkp_quest_layer_presentation() && hdr_route == 0 && hs.n_hdr == 0;',
                      compositor)
        self.assertIn('const int sys_frc_on = system_frc_active(now_ns());', compositor)
        self.assertIn('const int sys_frc = frc_ok && sys_frc_on;', compositor)
        self.assertIn('!framegen && !bfi && hdr_route == 0 && system_frc_probe();', compositor)
        self.assertIn('if (bfi && (hdr_route == 1 || (hdr_route == 0 && hs.n_hdr > 0))) hdr_route = 2;', compositor)
        self.assertIn('!bfi && !sys_frc && !frc_probe && !cardboard', compositor)
        self.assertIn('const int blocked = sys_frc ? 5 : frc_probe ? 6 :', compositor)
        self.assertIn('blocked != 6 && blocked != g_zero_copy_paused', compositor)


if __name__ == '__main__':
    unittest.main()
