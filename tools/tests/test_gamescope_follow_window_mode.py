from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0132-follow-game-window-mode.patch"


def patched_rule():
    text = "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))
    start = text.index("static bool\nwindow_offers_frame_controls(")
    return text[start:text.index("\n}\n", start) + 3]


def patched_fit():
    text = "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))
    start = text.index("static void\nfit_window_to_output(")
    return text[start:text.index("\n}\n", start) + 3]


PREAMBLE = r'''
#include <cstdio>

typedef unsigned long Atom;
typedef unsigned long Window;
static constexpr int Success = 0;
static constexpr Atom AnyPropertyType = 0;

struct Display {};
struct xwayland_ctx_t {
    Display *dpy;
    struct { Atom motifWMHintsAtom; } atoms;
};
struct xwayland_win_t { Window id; };
struct steamcompmgr_win_t {
    xwayland_win_t xw;
    xwayland_win_t &xwayland() { return xw; }
};

static long g_hints[5];
static unsigned long g_items;

static int XGetWindowProperty( Display *, Window, Atom, long, long, bool, Atom, Atom *type, int *format,
    unsigned long *nitems, unsigned long *bytesAfter, unsigned char **data )
{
    *type = 1;
    *format = g_items ? 32 : 0;
    *nitems = g_items;
    *bytesAfter = 0;
    *data = g_items ? (unsigned char *)g_hints : nullptr;
    return Success;
}

static int XFree( void * ) { return 0; }
'''

MAIN = r'''
static const char *check( unsigned long items, long flags, long functions, long decorations )
{
    g_items = items;
    g_hints[0] = flags;
    g_hints[1] = functions;
    g_hints[2] = decorations;
    Display dpy;
    xwayland_ctx_t ctx { &dpy, { 1 } };
    steamcompmgr_win_t w { { 2 } };
    return window_offers_frame_controls( &ctx, &w ) ? "frame" : "none";
}

int main()
{
    printf( "undecorated-with-min-max %s\n", check( 5, 0x3, 0x3e, 0x0 ) );
    printf( "undecorated-with-min %s\n", check( 5, 0x3, 0x2e, 0x0 ) );
    printf( "decorated-with-functions %s\n", check( 5, 0x3, 0x3e, 0x7e ) );
    printf( "decorations-only-on %s\n", check( 5, 0x2, 0x0, 0x1 ) );
    printf( "decorations-only-off %s\n", check( 5, 0x2, 0x0, 0x0 ) );
    printf( "functions-only-min-max %s\n", check( 5, 0x1, 0x18, 0x0 ) );
    printf( "functions-only-move %s\n", check( 5, 0x1, 0x4, 0x0 ) );
    printf( "functions-all %s\n", check( 5, 0x1, 0x1, 0x0 ) );
    printf( "functions-all-but-min-max %s\n", check( 5, 0x1, 0x19, 0x0 ) );
    printf( "no-hints %s\n", check( 0, 0, 0, 0 ) );
    return 0;
}
'''


@unittest.skipUnless(shutil.which("c++"), "needs a C++ compiler")
class FrameControlsRuleTest(unittest.TestCase):
    def test_explicit_decorations_decide_and_functions_count_only_without_them(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "frame.cpp"
            binary = Path(tmp) / "frame"
            source.write_text(PREAMBLE + patched_rule() + MAIN)
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.splitlines()
            self.assertEqual(result, [
                "undecorated-with-min-max none",
                "undecorated-with-min none",
                "decorated-with-functions frame",
                "decorations-only-on frame",
                "decorations-only-off none",
                "functions-only-min-max frame",
                "functions-only-move none",
                "functions-all frame",
                "functions-all-but-min-max none",
                "no-hints none",
            ])

    def test_fullscreen_needs_a_screen_covering_steam_game_without_a_frame(self):
        text = PATCH.read_text()
        self.assertIn("+\tconst bool bFullscreen = w->isFullscreen || ( w->appID && bCoversScreen && !window_offers_frame_controls( ctx, w ) );", text)

    def test_fit_uses_output_size_not_the_resizable_x_root(self):
        text = PATCH.read_text()
        self.assertIn("+\t\tfit_window_to_output( wantW, wantH, g_nOutputWidth, g_nOutputHeight );", text)
        self.assertNotIn("fit_window_to_output( wantW, wantH, ctx->root_width", text)

    def test_window_larger_than_output_is_clamped_to_fit(self):
        preamble = '#include <cstdio>\n'
        main = r"""
static void check(int w, int h, int ow, int oh)
{
    fit_window_to_output(w, h, ow, oh);
    printf("%dx%d\n", w, h);
}

int main()
{
    check(1280, 720, 1130, 800);
    check(800, 1000, 1130, 800);
    check(800, 600, 1130, 800);
    check(1920, 1080, 1130, 800);
    check(1130, 800, 1130, 800);
    check(1280, 720, 0, 800);
    check(1280, 720, 1130, 0);
    return 0;
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "fit.cpp"
            binary = Path(tmp) / "fit"
            source.write_text(preamble + patched_fit() + main)
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.splitlines()
            self.assertEqual(result, [
                "1130x635",
                "640x800",
                "800x600",
                "1130x635",
                "1130x800",
                "1280x720",
                "1280x720",
            ])


if __name__ == "__main__":
    unittest.main()
