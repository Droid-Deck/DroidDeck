from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0151-tiny-windows-lose-focus.patch"


def hunks():
    return PATCH.read_text().split("\n@@ ")


def lines(hunk, prefix):
    return [line[1:].strip() for line in hunk.splitlines()[1:] if line.startswith(prefix)]


def patched_rule():
    text = "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))
    start = text.index("static bool")
    return text[start:text.index("\n}\n", start) + 3]


def patched_transient_walk():
    hunk = next(h for h in hunks() if "steamcompmgr_win_t *transient = focus;" in h)
    after = [line[1:] for line in hunk.splitlines()[1:] if line[:1] in "+ "]
    start = next(i for i, line in enumerate(after) if "steamcompmgr_win_t *transient = focus;" in line)
    depth = 0
    for end in range(start + 1, len(after)):
        depth += after[end].count("{") - after[end].count("}")
        if depth == 0 and after[end].strip() == "}":
            return "\n".join(after[start:end + 1])
    raise AssertionError("transient walk loop is not complete in the patch")


PREAMBLE = r'''
#include <cassert>
#include <cstdint>
#include <cstdio>

struct Rect { int32_t nX = 0; int32_t nY = 0; int32_t nWidth = 0; int32_t nHeight = 0; };
struct steamcompmgr_win_t {
    Rect geometry;
    Rect GetGeometry() const { return geometry; }
};

static steamcompmgr_win_t win(int32_t width, int32_t height) {
    steamcompmgr_win_t w;
    w.geometry.nWidth = width;
    w.geometry.nHeight = height;
    return w;
}
'''

MAIN = r'''
int main() {
    steamcompmgr_win_t close_icon = win(15, 15);
    steamcompmgr_win_t progress_strip = win(640, 21);
    steamcompmgr_win_t progress_fill = win(1, 1);
    steamcompmgr_win_t splash = win(640, 360);
    steamcompmgr_win_t error_text = win(119, 34);
    assert(win_is_too_small_to_focus(&close_icon));
    assert(win_is_too_small_to_focus(&progress_strip));
    assert(win_is_too_small_to_focus(&progress_fill));
    assert(!win_is_too_small_to_focus(&splash));
    assert(!win_is_too_small_to_focus(&error_text));

    steamcompmgr_win_t square = win(32, 32);
    steamcompmgr_win_t narrow = win(31, 400);
    assert(!win_is_too_small_to_focus(&square));
    assert(win_is_too_small_to_focus(&narrow));
    puts("ok");
    return 0;
}
'''

WALK_PREAMBLE = r'''
#include <cstdint>
#include <cstdio>
#include <vector>

struct Rect { int32_t nX = 0; int32_t nY = 0; int32_t nWidth = 0; int32_t nHeight = 0; };
enum class steamcompmgr_win_type_t { XWAYLAND, XDG };
struct xwayland_win_t { uint32_t id = 0; uint32_t transientFor = 0; };
struct steamcompmgr_win_t {
    Rect geometry;
    steamcompmgr_win_type_t type = steamcompmgr_win_type_t::XWAYLAND;
    xwayland_win_t xw;
    Rect GetGeometry() const { return geometry; }
    xwayland_win_t &xwayland() { return xw; }
};

static bool win_maybe_a_dropdown( steamcompmgr_win_t * ) { return false; }
'''

WALK_MAIN = r'''
static steamcompmgr_win_t *follow( std::vector<steamcompmgr_win_t *> vecPossibleFocusWindows, steamcompmgr_win_t *focus )
{
%s
    return focus;
}

static steamcompmgr_win_t win( uint32_t id, uint32_t owner, int32_t width, int32_t height )
{
    steamcompmgr_win_t w;
    w.xw.id = id;
    w.xw.transientFor = owner;
    w.geometry.nWidth = width;
    w.geometry.nHeight = height;
    return w;
}

int main()
{
    steamcompmgr_win_t splash = win( 0x06, 0, 640, 360 );
    steamcompmgr_win_t progress_strip = win( 0x08, 0x06, 640, 21 );
    steamcompmgr_win_t progress_fill = win( 0x09, 0x08, 1, 1 );
    steamcompmgr_win_t close_icon = win( 0x0e, 0x0a, 15, 15 );
    printf( "eac %%s\n", follow( { &splash, &progress_strip, &close_icon, &progress_fill }, &splash ) == &splash ? "splash" : "other" );

    steamcompmgr_win_t owner = win( 0x10, 0, 640, 360 );
    steamcompmgr_win_t tiny = win( 0x11, 0x10, 15, 15 );
    steamcompmgr_win_t dialog = win( 0x12, 0x11, 400, 200 );
    printf( "through-tiny %%s\n", follow( { &owner, &dialog, &tiny }, &owner ) == &dialog ? "dialog" : "other" );

    steamcompmgr_win_t plain_dialog = win( 0x13, 0x10, 400, 200 );
    printf( "plain %%s\n", follow( { &owner, &plain_dialog }, &owner ) == &plain_dialog ? "dialog" : "other" );

    steamcompmgr_win_t small_main = win( 0x20, 0, 20, 20 );
    steamcompmgr_win_t small_popup = win( 0x21, 0x20, 16, 16 );
    printf( "all-tiny %%s\n", follow( { &small_main, &small_popup }, &small_main ) == &small_popup ? "popup" : "other" );
    return 0;
}
'''


@unittest.skipUnless(shutil.which("c++"), "needs a C++ compiler")
class TinyWindowRuleTest(unittest.TestCase):
    def test_eac_launcher_decorations_are_too_small_and_its_splash_is_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "tiny.cpp"
            binary = Path(tmp) / "tiny"
            source.write_text(PREAMBLE + patched_rule() + MAIN)
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            self.assertEqual(subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.strip(), "ok")

    def test_transient_walk_passes_tiny_windows_but_stops_only_on_a_larger_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "walk.cpp"
            binary = Path(tmp) / "walk"
            source.write_text(WALK_PREAMBLE + patched_rule() + WALK_MAIN % patched_transient_walk())
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.split("\n")
            self.assertEqual(result, ["eac splash", "through-tiny dialog", "plain dialog", "all-tiny popup", ""])


class TinyWindowFocusTest(unittest.TestCase):
    def test_priority_ranks_tiny_windows_below_others_right_after_the_1x1_rule(self):
        hunk = next(h for h in hunks() if "is_focus_priority_greater(" in h.split("\n", 1)[0])
        added = lines(hunk, "+")
        self.assertIn("if ( win_is_too_small_to_focus( a ) != win_is_too_small_to_focus( b ) )", added)
        self.assertIn("return !win_is_too_small_to_focus( a );", added)
        body = [line[1:].strip() for line in hunk.splitlines()[1:] if line[:1] in "+ "]
        self.assertLess(body.index("return !win_is_useless( a );"), body.index("return !win_is_too_small_to_focus( a );"))
        self.assertLess(body.index("return !win_is_too_small_to_focus( a );"), body.index("if ( win_maybe_a_dropdown( a ) != win_maybe_a_dropdown( b ) )"))


if __name__ == "__main__":
    unittest.main()
