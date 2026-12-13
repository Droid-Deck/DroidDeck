from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0149-steam-overscan-only-on-external-screens.patch"


def hunks():
    return PATCH.read_text().split("\n@@ ")[1:]


def added(hunk):
    return [line[1:] for line in hunk.splitlines() if line.startswith("+") and not line.startswith("+++")]


def removed(hunk):
    return [line[1:] for line in hunk.splitlines() if line.startswith("-") and not line.startswith("---")]


def helper_source():
    text = "\n".join(line for hunk in hunks() for line in added(hunk))
    start = text.index("static float")
    return text[start:text.index("\n}\n", start) + 3]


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

static unsigned int get_prop(xwayland_ctx_t *, Window, Atom, unsigned int def, bool * = nullptr) {
    return g_prop_set ? g_prop : def;
}
'''

MAIN = r'''
static bool close_to(float a, float b) { return a - b < 0.0001f && b - a < 0.0001f; }

int main() {
    xwayland_ctx_t ctx{};
    assert(close_to(steam_overscan_scale(&ctx), 1.0f));

    g_prop_set = true;
    g_prop = 0xDC28F5C2u;
    assert(close_to(steam_overscan_scale(&ctx), 1.0f));

    g_screen = gamescope::GAMESCOPE_SCREEN_TYPE_EXTERNAL;
    assert(close_to(steam_overscan_scale(&ctx), 0.86f));

    g_prop = 0xFFFFFFFFu;
    assert(close_to(steam_overscan_scale(&ctx), 1.0f));

    g_prop_set = false;
    assert(close_to(steam_overscan_scale(&ctx), 1.0f));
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
            source.write_text(PREAMBLE + helper_source() + MAIN)
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            self.assertEqual(subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.strip(), "ok")


class OverscanCallSitesTest(unittest.TestCase):
    RAW = "get_prop({0}, {0}->root, {0}->atoms.screenScaleAtom, 0xFFFFFFFF) / (double)0xFFFFFFFF;"

    def call_site(self, function, ctx):
        hunk = next(h for h in hunks() if function in h.split("\n", 1)[0])
        self.assertIn("overscanScaleRatio = " + self.RAW.format(ctx), [line.strip() for line in removed(hunk)])
        self.assertIn(f"overscanScaleRatio = steam_overscan_scale({ctx});", [line.strip() for line in added(hunk)])
        self.assertIn("globalScaleRatio = overscanScaleRatio * zoomScaleRatio;",
                      [line[1:].strip() for line in hunk.splitlines() if line.startswith(" ")])

    def test_property_change_goes_through_the_screen_type_rule(self):
        self.call_site("handle_property_notify(", "ctx")

    def test_startup_value_goes_through_the_screen_type_rule(self):
        self.call_site("steamcompmgr_main(", "root_ctx")

    def test_magnification_is_still_read_as_before(self):
        text = PATCH.read_text()
        self.assertNotIn("screenZoomAtom", "\n".join(line for hunk in hunks() for line in added(hunk) + removed(hunk)))
        self.assertIn("zoomScaleRatio = get_prop(root_ctx, root_ctx->root, root_ctx->atoms.screenZoomAtom", text)


if __name__ == "__main__":
    unittest.main()
