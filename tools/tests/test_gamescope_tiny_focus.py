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


@unittest.skipUnless(shutil.which("c++"), "needs a C++ compiler")
class TinyWindowRuleTest(unittest.TestCase):
    def test_eac_launcher_decorations_are_too_small_and_its_splash_is_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "tiny.cpp"
            binary = Path(tmp) / "tiny"
            source.write_text(PREAMBLE + patched_rule() + MAIN)
            subprocess.run(["c++", "-std=c++17", "-Wall", "-Werror", str(source), "-o", str(binary)], check=True)
            self.assertEqual(subprocess.run([str(binary)], capture_output=True, text=True, check=True).stdout.strip(), "ok")


class TinyWindowFocusTest(unittest.TestCase):
    def test_priority_ranks_tiny_windows_below_others_right_after_the_1x1_rule(self):
        hunk = next(h for h in hunks() if "is_focus_priority_greater(" in h.split("\n", 1)[0])
        added = lines(hunk, "+")
        self.assertIn("if ( win_is_too_small_to_focus( a ) != win_is_too_small_to_focus( b ) )", added)
        self.assertIn("return !win_is_too_small_to_focus( a );", added)
        body = [line[1:].strip() for line in hunk.splitlines()[1:] if line[:1] in "+ "]
        self.assertLess(body.index("return !win_is_useless( a );"), body.index("return !win_is_too_small_to_focus( a );"))
        self.assertLess(body.index("return !win_is_too_small_to_focus( a );"), body.index("if ( win_maybe_a_dropdown( a ) != win_maybe_a_dropdown( b ) )"))

    def test_transient_walk_skips_tiny_windows_unless_the_focus_is_tiny_too(self):
        hunk = next(h for h in hunks() if "candidate->xwayland().transientFor == focus->xwayland().id" in h)
        removed = lines(hunk, "-")
        added = lines(hunk, "+")
        self.assertEqual(removed, ["if ( candidate != focus && candidate->xwayland().transientFor == focus->xwayland().id && !win_maybe_a_dropdown( candidate ) )"])
        self.assertEqual(added, [
            "if ( candidate != focus && candidate->xwayland().transientFor == focus->xwayland().id && !win_maybe_a_dropdown( candidate ) &&",
            "( !win_is_too_small_to_focus( candidate ) || win_is_too_small_to_focus( focus ) ) )",
        ])


if __name__ == "__main__":
    unittest.main()
