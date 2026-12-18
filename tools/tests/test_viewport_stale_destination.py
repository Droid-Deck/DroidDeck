import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_output_refresh import SOURCE, extract_function

HARNESS = r'''
#include <assert.h>
#include <stdio.h>
struct surface { int src_set; int dst_set; int dst[2]; int buf_w, buf_h; };
%s
static struct surface after(int dst_set, int dw, int dh, int pw, int ph, int bw, int bh, int fresh) {
    struct surface s = { 0, dst_set, { dw, dh }, bw, bh };
    surface_drop_stale_dst(&s, pw, ph, fresh);
    return s;
}
int main(void) {
    struct surface s = after(1, 1280, 720, 1280, 720, 3120, 1440, 0);
    assert(!s.dst_set && s.dst[0] == -1);
    s = after(1, 1280, 720, 1920, 1080, 1280, 720, 0);
    assert(s.dst_set && s.dst[0] == 1280);
    s = after(1, 1920, 1080, 1280, 720, 1920, 1080, 0);
    assert(s.dst_set);
    s = after(1, 1280, 720, 1280, 720, 3120, 1440, 1);
    assert(s.dst_set && s.dst[0] == 1280);
    s = after(1, 1280, 720, 1280, 720, 1280, 720, 0);
    assert(s.dst_set);
    s = after(0, -1, -1, 1280, 720, 3120, 1440, 0);
    assert(!s.dst_set);
    s = after(1, 1280, 720, 0, 0, 3120, 1440, 0);
    assert(s.dst_set);
    s = (struct surface){ 1, 1, { 1280, 720 }, 3120, 1440 };
    surface_drop_stale_dst(&s, 1280, 720, 0);
    assert(s.dst_set && s.dst[0] == 1280);
    puts("PASS");
    return 0;
}
'''


class ViewportStaleDestinationTest(unittest.TestCase):
    def test_only_destination_tracking_the_old_buffer_is_dropped(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            self.skipTest('A host C compiler is required')
        function = extract_function(SOURCE.read_text(), 'surface_drop_stale_dst')
        with tempfile.TemporaryDirectory(prefix='droiddeck-viewport-') as folder:
            path = Path(folder)
            (path / 'viewport.c').write_text(HARNESS % function)
            binary = path / 'viewport-test'
            build = subprocess.run([compiler, '-std=c11', '-Wall', '-Wextra', '-Werror', '-O2',
                                    str(path / 'viewport.c'), '-o', str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(0, build.returncode, build.stderr)
            result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual('PASS', result.stdout.strip())
