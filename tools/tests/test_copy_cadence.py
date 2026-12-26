import re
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
    def test_child_and_cover_commit_together_with_reserved_hide(self):
        source = SOURCE.with_name("sc_layer.c").read_text()
        block = source[source.index("struct cover {"):source.index("static void replace_with_blank(")]
        self.compile_and_run("""
#include <assert.h>
#include <stddef.h>
#define SC_LAYER_GAME 0
#define SC_LAYER_COUNT 2
#define ASC_VISIBILITY_SHOW 1
#define ASC_VISIBILITY_HIDE 0
#define ASC_TRANSPARENCY_OPAQUE 1
#define DROIDDECK_ADATASPACE_SRGB 142671872
typedef int ASurfaceTransaction, AHardwareBuffer;
typedef struct { int a,b,c,d; } ARect;
static struct layer { int shown; } g_layers[2];
static int g_base_w, g_base_h, g_base_shown, *g_base_sc, *g_base_hide;
static int budget, applied, hidden, staged, objects[10], count;
static int *create(void) { return budget > 0 ? (budget--, &objects[count++]) : NULL; }
static void apply(int *tx) { applied++; if (*tx == -1) hidden++; }
static void visibility(int *tx, int *sc, int show) {
    *tx = show ? 1 : -1;
    if (show) staged++;
}
static int *surface(int w, const char *s) { return objects; }
static void noop(int *obj, ...) {}
static struct {
    int *(*txCreate)(void), *(*createFromWindow)(int, const char *);
    void (*txApply)(int *), (*setVisibility)(int *, int *, int);
    void (*txDelete)(int *, ...), (*setBuffer)(int *, ...), (*setBufferTransparency)(int *, ...),
         (*setZOrder)(int *, ...), (*setGeometry)(int *, ...), (*reparent)(int *, ...), (*release)(int *, ...), (*setColor)(int *, ...);
} api = {create, surface, apply, visibility, noop, noop, noop, noop, noop, noop, noop, noop};
static int load_api(void) { return 0; }
static int vkp_window(void) { return 1; }
static int *g_blank = objects;
static int *blank_buffer(void) { return g_blank; }
static int vkp_fifo_backdrop_size(int *w, int *h) { *w = 1280; *h = 720; return 1; }
""" + block + """
int main(void) {
    struct cover c = {0};
    budget = 1;
    assert(!child_transaction(g_layers, &c) && !applied && !g_base_shown);
    budget = 2;
    int *tx = child_transaction(g_layers, &c);
    assert(tx && *tx == 1 && !applied && !g_base_shown && g_base_hide);
    apply_covered(tx, c);
    assert(g_base_shown && applied == 1 && staged == 1 && !budget);
    assert(!sc_layer_base_black(1280, 720) && applied == 1);
    g_layers[0].shown = g_layers[1].shown = 1;
    budget = 3;
    assert(!sc_layer_prepare_fifo() && g_base_shown);
    budget = 1;
    assert(sc_layer_prepare_fifo() && !budget);
    sc_layer_hide_base();
    assert(!g_base_shown && g_base_hide && applied == 2 && hidden == 1);
    assert(take_hide(0) && take_hide(1));
    assert(!budget && g_clip_cover);
    assert(!sc_layer_base_black(1280, 720) && !g_clip_cover && g_base_shown);
    sc_layer_hide_base();
    budget = 2;
    c = (struct cover){0};
    tx = child_transaction(g_layers, &c);
    assert(tx && !budget && c.width == 1280);
    apply_covered(tx, c);
    base_hide(1);
    assert(!g_clip_cover && !g_base_hide && !g_base_shown && !g_base_sc);
}
""")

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
    g_game_queued = 1;
    assert(sc_layer_scene_queued() && !sc_layer_needs_backdrop());
    sc_layer_begin_scene();
    assert(!sc_layer_scene_queued());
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
        first = source.index("const int fifo_result =")
        attempt = source[first:source.index("if (r == 0) {", first)]
        start = source.index("rendered = (fifo_result == VKP_FIFO_DECLINED")
        block = source[start:source.index("\n        }", start)]
        program = """
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
struct copy_cadence { int steady; };
static int64_t took;
static int measured, dropped;
static int64_t sc_layer_copy_ns(void) { return dropped ? -1 : 7; }
static void ahb_swapchain_copied(int64_t took_ns) { measured++; took = took_ns; }
struct surface { struct copy_cadence copy_cadence; };
struct vkp_draw;
struct vkp_hdr_frame;
static int hidden, attempted, child, fifo_copy, result;
static const int w = 1280, h = 720;
static struct { struct vkp_draw *d; int n; } dl;
#define vkp_quest_layer_presentation() 0
#define vkp_render_hdr(...) vkp_render(__VA_ARGS__)
#define hide_unless_layered() sc_layer_hide()
#define VKP_FIFO_DECLINED 1
#define sc_layer_present_pass(...) (-1)
#define sc_layer_present(...) (child++, child_result)
#define vkp_render(...) (attempted++, fifo_copy ? 0 : result)
#define vkp_try_fifo_copy(...) (assert(fifo_copy), attempted++, result)
#define sc_layer_hide() do { assert(attempted == 1 + child); hidden++; } while (0)
""" + extract_function(SOURCE.read_text(), "render_without_layers") + """
static void run(int fifo, int outcome, int child_result) {
    fifo_copy = fifo;
    result = outcome;
    struct surface s = {{1}}, *ls = &s;
    int rendered, copy = 0;
    int fg_pass = 0, generated = 0, r = -1, li = fifo_copy ? 0 : -1, fx_on = 0, ov_done = 0, copy_chosen = 1;
    const char *hdr_copy = 0;
    hidden = attempted = child = measured = took = 0;
""" + attempt + """
    assert(measured == (child && !child_result && !dropped) && took == 7 * measured);
    if (fifo_copy && result == VKP_FIFO_DECLINED) {
        assert(child == 1 && r == child_result && ov_done && !hidden && !s.copy_cadence.steady);
        if (!r) return;
    }
    assert(r != 0);
""" + block + """
    assert(copy && attempted == 1 + child);
    assert(rendered == (result == 0 || (fifo_copy && result == VKP_FIFO_DECLINED)));
    assert(hidden == (result == 0 || child));
    assert(s.copy_cadence.steady == (!fifo_copy || result == 0));
    assert(!!hdr_copy == !fifo_copy);
}
int main(void) {
    run(1, -1, 0); run(1, 0, 0);
    run(1, VKP_FIFO_DECLINED, 0); run(1, VKP_FIFO_DECLINED, -1);
    run(0, -1, 0); run(0, 0, 0);
    dropped = 1;
    run(1, VKP_FIFO_DECLINED, 0);
}
"""
        self.compile_and_run(program)

    def test_layers_stay_until_their_replacement_is_presented(self):
        self.compile_and_run("""
#include <assert.h>
#include <stddef.h>
struct vkp_draw;
struct vkp_hdr_frame { int unused; };
static int step, hidden_at, presented_at, outcome, headset, layered;
static int vkp_quest_layer_presentation(void) { return headset; }
static void sc_layer_hide(void) { assert(!hidden_at); hidden_at = ++step; }
static void hide_unless_layered(void) { if (!layered) sc_layer_hide(); }
static int present(void) { presented_at = ++step; return outcome; }
static int vkp_render(int w, int h, const struct vkp_draw *d, int n) { return present(); }
static int vkp_render_hdr(int w, int h, const struct vkp_draw *d, int n,
                          const struct vkp_hdr_frame *hf, int *how) { *how = 1; return present(); }
""" + extract_function(SOURCE.read_text(), "render_without_layers") + """
static void run(int quest, int keeps, int result, const struct vkp_hdr_frame *hf) {
    int how = 0;
    headset = quest;
    layered = keeps;
    outcome = result;
    step = hidden_at = presented_at = 0;
    assert(render_without_layers(1280, 720, NULL, 0, hf, &how) == result);
    assert(how == (hf != NULL));
    if (quest && keeps) assert(!hidden_at && presented_at == 1);
    else if (quest) assert(hidden_at == 1 && presented_at == 2);
    else assert(presented_at == 1 && hidden_at == (result == 0 ? 2 : 0));
}
int main(void) {
    const struct vkp_hdr_frame hf = {0};
    for (int quest = 0; quest < 2; quest++)
        for (int result = -1; result < 1; result++) {
            for (int keeps = 0; keeps <= quest; keeps++) {
                run(quest, keeps, result, NULL);
                run(quest, keeps, result, &hf);
            }
        }
}
""")

    def test_scenes_never_hide_a_layer_before_presenting_the_copy(self):
        source = SOURCE.read_text()
        for name in ("render_scene", "render_stream"):
            body = extract_function(source, name)
            self.assertIsNone(re.search(r"(?:sc_layer_hide|hide_unless_layered)\(\);\s*(?:int r|rendered) = vkp_render", body), name)
            self.assertIn("render_without_layers(", body)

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
