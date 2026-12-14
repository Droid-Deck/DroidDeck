from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0151-steam-overscan-only-on-external-screens.patch"


def hunks():
    return PATCH.read_text().split("\n@@ ")[1:]


def body(hunk):
    return hunk.splitlines()[1:]


def added(hunk):
    return [line[1:] for line in body(hunk) if line.startswith("+") and not line.startswith("+++")]


def removed(hunk):
    return [line[1:] for line in body(hunk) if line.startswith("-") and not line.startswith("---")]


def helper_source():
    text = "\n".join(line for hunk in hunks() for line in added(hunk))
    start = text.index("static gamescope::GamescopeScreenType")
    return text[start:text.index("\n}\n", start) + 3]


def connector_hunk():
    return next(h for h in hunks() if "steamcompmgr_main(" in h.split("\n", 1)[0] and "update_mode_atoms" in h)


def main_loop_refresh_source():
    return "static void main_loop_refresh(xwayland_ctx_t *root_ctx) {\n" + \
        "\n".join(added(connector_hunk())) + "\n}\n"


PREAMBLE = r'''
#include <cassert>
#include <cstdio>

typedef unsigned long Window;
typedef unsigned long Atom;

namespace gamescope {
enum GamescopeScreenType { GAMESCOPE_SCREEN_TYPE_INTERNAL, GAMESCOPE_SCREEN_TYPE_EXTERNAL };
}

struct atoms_t { Atom screenScaleAtom; };
struct xwayland_ctx_t { Window root; atoms_t atoms; };

static gamescope::GamescopeScreenType g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_INTERNAL;
static unsigned int g_prop = 0xFFFFFFFFu;
static bool g_prop_set = false;

struct backend_t {
    gamescope::GamescopeScreenType GetScreenType() { return g_screen; }
};
static backend_t g_backend;
static backend_t *GetBackend() { return &g_backend; }

static float overscanScaleRatio = 1.0f;
static float zoomScaleRatio = 1.0f;
static float globalScaleRatio = 1.0f;

static int g_prop_reads = 0;
static unsigned int get_prop(xwayland_ctx_t *, Window, Atom, unsigned int def, bool * = nullptr) {
    g_prop_reads++;
    return g_prop_set ? g_prop : def;
}

static int g_focus_dirty = 0;
static void MakeFocusDirty() { g_focus_dirty++; }
'''

MAIN = r'''
static bool close_to(float a, float b) { return a - b < 0.0001f && b - a < 0.0001f; }

int main() {
    xwayland_ctx_t ctx{};
    assert(!update_steam_overscan_scale(&ctx));
    assert(close_to(overscanScaleRatio, 1.0f));

    g_prop_set = true;
    g_prop = 0xDC28F5C2u;
    zoomScaleRatio = 1.5f;
    assert(!update_steam_overscan_scale(&ctx));
    assert(close_to(overscanScaleRatio, 1.0f));
    assert(close_to(globalScaleRatio, 1.5f));

    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_EXTERNAL;
    assert(update_steam_overscan_scale(&ctx));
    assert(close_to(overscanScaleRatio, 0.86f));
    assert(close_to(zoomScaleRatio, 1.5f));
    assert(close_to(globalScaleRatio, 0.86f * 1.5f));
    assert(!update_steam_overscan_scale(&ctx));

    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_INTERNAL;
    assert(update_steam_overscan_scale(&ctx));
    assert(close_to(overscanScaleRatio, 1.0f));
    assert(close_to(globalScaleRatio, 1.5f));

    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_EXTERNAL;
    zoomScaleRatio = 1.0f;
    g_prop = 0xFFFFFFFFu;
    assert(!update_steam_overscan_scale(&ctx));
    assert(close_to(overscanScaleRatio, 1.0f));

    g_prop_set = false;
    assert(!update_steam_overscan_scale(&ctx));
    assert(close_to(globalScaleRatio, 1.0f));

    g_prop_set = true;
    g_prop = 0xDC28F5C2u;
    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_INTERNAL;
    update_steam_overscan_scale(&ctx);
    assert(close_to(overscanScaleRatio, 1.0f));
    int reads = g_prop_reads;
    main_loop_refresh(&ctx);
    assert(g_prop_reads == reads);
    assert(g_focus_dirty == 0);

    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_EXTERNAL;
    main_loop_refresh(&ctx);
    assert(close_to(overscanScaleRatio, 0.86f));
    assert(close_to(globalScaleRatio, 0.86f));
    assert(g_focus_dirty == 1);
    reads = g_prop_reads;
    main_loop_refresh(&ctx);
    assert(g_prop_reads == reads);
    assert(g_focus_dirty == 1);

    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_INTERNAL;
    main_loop_refresh(&ctx);
    assert(close_to(overscanScaleRatio, 1.0f));
    assert(g_focus_dirty == 2);
    puts("ok");
    return 0;
}
'''


@unittest.skipUnless(shutil.which("c++"), "needs a C++ compiler")
class OverscanScreenTypeRuleTest(unittest.TestCase):
    def test_steam_overscan_shrinks_only_an_external_screen(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "overscan.cpp"
            binary = Path(tmp) / "overscan"
            source.write_text(PREAMBLE + helper_source() + main_loop_refresh_source() + MAIN)
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            self.assertEqual(subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.strip(), "ok")


class OverscanCallSitesTest(unittest.TestCase):
    RAW = "get_prop({0}, {0}->root, {0}->atoms.screenScaleAtom, 0xFFFFFFFF) / (double)0xFFFFFFFF;"

    def hunks_of(self, function):
        return [h for h in hunks() if function in h.split("\n", 1)[0]]

    def test_property_change_goes_through_the_screen_type_rule(self):
        hunk = self.hunks_of("handle_property_notify(")[0]
        self.assertIn("overscanScaleRatio = " + self.RAW.format("ctx"), [line.strip() for line in removed(hunk)])
        self.assertEqual(["update_steam_overscan_scale(ctx);"], [line.strip() for line in added(hunk)])

    def test_startup_value_goes_through_the_screen_type_rule_after_magnification(self):
        hunk = next(h for h in self.hunks_of("steamcompmgr_main(") if "gamesRunningAtom" in h)
        self.assertIn("overscanScaleRatio = " + self.RAW.format("root_ctx"), [line.strip() for line in removed(hunk)])
        kept = [line[1:].strip() for line in body(hunk) if line[:1] in " +"]
        self.assertLess(kept.index(next(line for line in kept if line.startswith("zoomScaleRatio = "))),
                        kept.index("update_steam_overscan_scale(root_ctx);"))

    def test_any_connector_change_refreshes_the_overscan_scale(self):
        hunk = connector_hunk()
        self.assertEqual([], removed(hunk))
        lines = [line[1:].strip() for line in body(hunk)]
        self.assertEqual(
            ["update_mode_atoms(root_ctx, &flush_root);", "}", "",
             "if ( GetBackend()->GetScreenType() != g_eOverscanScreenType && update_steam_overscan_scale(root_ctx) )",
             "MakeFocusDirty();"],
            lines[lines.index("update_mode_atoms(root_ctx, &flush_root);"):][:5])
        self.assertEqual(["if ( GetBackend()->GetScreenType() != g_eOverscanScreenType && update_steam_overscan_scale(root_ctx) )",
                          "MakeFocusDirty();"],
                         [line.strip() for line in added(hunk) if line.strip()])

    def test_only_the_helper_writes_the_overscan_scale(self):
        text = "\n".join(line for hunk in hunks() for line in added(hunk))
        self.assertEqual(2, text.count("overscanScaleRatio ="))
        self.assertEqual(1, text.count("globalScaleRatio ="))

    def test_magnification_is_still_read_as_before(self):
        text = PATCH.read_text()
        self.assertNotIn("screenZoomAtom", "\n".join(line for hunk in hunks() for line in added(hunk) + removed(hunk)))
        self.assertIn("zoomScaleRatio = get_prop(root_ctx, root_ctx->root, root_ctx->atoms.screenZoomAtom", text)

if __name__ == "__main__":
    unittest.main()
