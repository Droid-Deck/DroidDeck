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
    def test_clipped_game_clears_fifo_but_a_dropped_game_keeps_it(self):
        source = SOURCE.with_name("sc_layer.c").read_text()
        start = source.index("static int g_game_clipped;")
        end = source.index("\n}", source.index("static void hide_clipped_game(", start)) + 2
        self.compile_and_run("""
#include <assert.h>
#define SC_LAYER_GAME 0
static struct { int shown; } g_layers[1];
static void sc_layer_hide(void) { g_layers[0].shown = 0; }
""" + source[start:end] + """
int main(void) {
    sc_layer_begin_scene();
    assert(!sc_layer_needs_backdrop());
    hide_clipped_game();
    assert(sc_layer_needs_backdrop());
    sc_layer_begin_scene();
    assert(!sc_layer_needs_backdrop());
    g_layers[0].shown = 1;
    assert(sc_layer_needs_backdrop());
}
""")

    def test_quest_layer_is_never_replaced_by_itself(self):
        source = extract_function(SOURCE.read_text(), "render_scene")
        condition = source.split("const int fifo_copy =", 1)[1].split(";", 1)[0]
        self.assertIn("!vkp_quest_layer_presentation()", condition)

    def test_fifo_handoff_retains_the_layer_on_failure(self):
        source = extract_function(SOURCE.read_text(), "render_scene")
        start = source.index("if (!fifo_copy) sc_layer_hide();")
        block = source[start:source.index("\n        }", start)]
        program = """
#include <assert.h>
struct copy_cadence { int steady; };
struct surface { struct copy_cadence copy_cadence; };
static int hidden, attempted;
#define vkp_render(...) (attempted++, result)
#define vkp_try_fifo_copy(...) (assert(fifo_copy), attempted++, result)
#define sc_layer_hide() do { assert(attempted == fifo_copy); hidden++; } while (0)
static void run(int fifo_copy, int result) {
    struct surface s = {{1}}, *ls = &s;
    int rendered, copy = 0;
    const char *hdr_copy = 0;
    hidden = attempted = 0;
""" + block + """
    assert(copy && attempted == 1);
    assert(hidden == (!fifo_copy || result == 0));
    assert(s.copy_cadence.steady == (!fifo_copy || result == 0));
    assert(!!hdr_copy == !fifo_copy);
}
int main(void) { run(1, -1); run(1, 0); run(0, -1); run(0, 0); }
"""
        self.compile_and_run(program)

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
        self.compile_and_run(program)

    def compile_and_run(self, program):
        with tempfile.TemporaryDirectory() as folder:
            binary = Path(folder) / "cadence"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Werror", "-x", "c", "-", "-o", binary],
                           input=program, text=True, check=True)
            subprocess.run([binary], check=True)
