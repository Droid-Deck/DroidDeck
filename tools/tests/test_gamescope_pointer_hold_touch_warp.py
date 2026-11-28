from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
HOLD = ROOT / "tools/gamescope/patches/0133-constraint-relative-when-held.patch"
WARP = ROOT / "tools/gamescope/patches/0145-pointer-hold-skips-touch-warps.patch"


def added_source(patch):
    return "\n".join(line[1:] for line in patch.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))


def block(text, start):
    begin = text.index(start)
    return text[begin:text.index("\n}", begin) + 3]


PREAMBLE = r'''
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
'''

MAIN = r'''
static const uint64_t FRAME = 16'666'667ul;

struct Session {
    PointerHold hold;
    uint64_t now = 1'000'000'000ul;
    bool skipTouchWarps;
    bool frame(double seatDX, double pointerDX, bool touchWarp) {
        now += FRAME;
        if (touchWarp && skipTouchWarps) return hold.bHeld;
        return pointer_hold_step(hold, true, seatDX, 0.0, pointerDX, 0.0, now);
    }
    bool strokes() {
        hold = PointerHold{};
        hold.bHeld = true;
        bool held = true;
        for (int i = 0; i < 17; i++) held = frame(80.0, 80.0, false);
        held = frame(41.0, -1106.0, true);
        for (int i = 0; i < 15; i++) held = frame(73.3, 73.0, false);
        return held;
    }
};

int main() {
    Session counted{{}, 1'000'000'000ul, false};
    assert(counted.strokes());

    Session skipped{{}, 1'000'000'000ul, true};
    assert(!skipped.strokes());

    Session recentre{{}, 1'000'000'000ul, true};
    bool held = false;
    for (int i = 0; i < 3; i++) held = recentre.frame(26.0, 0.0, false);
    assert(held);
    held = recentre.frame(-400.0, 300.0, true);
    assert(held);
    for (int i = 0; i < 29; i++) held = recentre.frame(26.0, 26.0, false);
    assert(held);
    return 0;
}
'''


class GamescopePointerHoldTouchWarpTest(unittest.TestCase):
    def test_a_touch_warp_between_strokes_does_not_restart_the_release(self):
        compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            self.skipTest("no C++ compiler")
        hold = added_source(HOLD)
        source = PREAMBLE + "\n".join([
            block(hold, "struct PointerHold"),
            block(hold, "static bool pointer_hold_step"),
        ]) + MAIN
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "pointer_hold_touch_warp.cpp"
            exe = Path(tmp) / "pointer_hold_touch_warp"
            src.write_text(source)
            subprocess.run([compiler, "-std=c++17", "-Wall", "-Werror", "-UNDEBUG", str(src), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)

    def test_only_touch_warps_are_skipped(self):
        added = added_source(WARP)
        self.assertIn("if ( bFromTouch )\n\t\twlserver.ulTouchWarps++;", added)
        self.assertIn("const bool bTouchWarped = ulTouchWarps != s_ulTouchWarps;", added)
        self.assertIn("else if ( !bTouchWarped )", added)
        self.assertNotIn("bSynthetic )\n\t\twlserver.ulTouchWarps++", added)


if __name__ == "__main__":
    unittest.main()
