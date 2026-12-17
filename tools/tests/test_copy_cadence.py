import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

if __package__:
    from .test_output_refresh import SOURCE, extract_function
else:
    from test_output_refresh import SOURCE, extract_function


@unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
class CopyCadenceTest(unittest.TestCase):
    def test_only_sustained_half_refresh_locks_and_a_rate_change_releases_it(self):
        source = SOURCE.read_text()
        start = source.index("struct copy_cadence {")
        state = source[start:source.index("};", start) + 2]
        program = """
#include <assert.h>
#include <stdint.h>
#include <stdlib.h>
""" + state + extract_function(source, "track_copy_cadence") + """
int main(void) {
    for (int hz = 60; hz <= 144; hz += 12) {
        const int64_t p = 1000000000LL / hz;
        struct copy_cadence c = {0};
        int64_t now = 1;
        track_copy_cadence(&c, now, p);
        for (int i = 0; i < 32; ++i) {
            assert(!c.steady);
            track_copy_cadence(&c, now += 2*p + (i%2 ? p/8 : -p/8), p);
        }
        assert(c.steady);
        for (int i = 0; i < 32; ++i)
            track_copy_cadence(&c, now += (i == 3 ? 3 : i == 4 ? 1 : 2)*p, p);
        assert(c.steady);
        for (int i = 0; i < 32; ++i)
            track_copy_cadence(&c, now += 2*p + (i%2 ? p/3 : -p/3), p);
        assert(c.steady);
        for (int i = 0; i < 8; ++i) track_copy_cadence(&c, now += p, p);
        assert(!c.steady);
        for (int i = 0; i < 64; ++i) track_copy_cadence(&c, now += (i%2 ? p : 3*p), p);
        assert(!c.steady);
        for (int i = 0; i < 64; ++i) track_copy_cadence(&c, now += 2*p - p/8, p);
        assert(!c.steady);
        for (int i = 0; i < 64; ++i) track_copy_cadence(&c, now += 2*p, p);
        assert(c.steady);
        track_copy_cadence(&c, now += p, 2*p);
        assert(!c.steady);
        for (int i = 0; i < 32; ++i) track_copy_cadence(&c, now += 4*p, 2*p);
        assert(c.steady);
        track_copy_cadence(&c, now += 500000000, 2*p);
        assert(!c.steady);
    }
}
"""
        with tempfile.TemporaryDirectory() as folder:
            binary = Path(folder) / "cadence"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Werror", "-x", "c", "-", "-o", binary],
                           input=program, text=True, check=True)
            subprocess.run([binary], check=True)
