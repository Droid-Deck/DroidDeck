from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0152-finger-warps-follow-touch-cursor.patch"
SESSION_SERVICE = ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionService.kt"
SESSION_ACTIVITY = ROOT / "app/src/main/java/com/droiddeck/launcher/SessionActivity.kt"


def added_source():
    return "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))


def helper(text, name):
    begin = text.index(f"constexpr bool {name}(")
    return text[begin:text.index("\n    }", begin) + 6]


MAIN = r'''
#include <cassert>
#include <cstdint>

struct Cursor {
    bool hidden = true;
    bool hasImage = true;
    uint64_t hiddenTouchWarps = 0;
    uint64_t seenHiddenTouchWarps = 0;

    void warp(bool synthetic, bool fromTouch, bool touchCursor) {
        if (PointerWarpHidesCursor(synthetic, fromTouch, touchCursor)) {
            hiddenTouchWarps++;
            hidden = true;
        } else if (PointerWarpShowsCursor(synthetic, fromTouch, touchCursor)) {
            hidden = !hasImage;
        }
    }

    void xPointerMoved() {
        if (PointerMoveShowsCursor(hiddenTouchWarps, seenHiddenTouchWarps))
            hidden = !hasImage;
        seenHiddenTouchWarps = hiddenTouchWarps;
    }
};

int main() {
    Cursor off;
    off.warp(false, false, false);
    off.xPointerMoved();
    assert(!off.hidden);
    off.warp(false, true, false);
    assert(off.hidden);
    off.xPointerMoved();
    assert(off.hidden);
    off.xPointerMoved();
    assert(!off.hidden);

    Cursor drag;
    drag.warp(false, true, false);
    drag.warp(false, true, false);
    drag.warp(false, true, false);
    drag.xPointerMoved();
    assert(drag.hidden);
    drag.warp(false, false, false);
    assert(!drag.hidden);

    Cursor on;
    on.warp(false, true, true);
    assert(!on.hidden);
    on.xPointerMoved();
    assert(!on.hidden);

    Cursor synthetic;
    synthetic.warp(true, true, false);
    synthetic.xPointerMoved();
    assert(!synthetic.hidden);

    Cursor noImage;
    noImage.hasImage = false;
    noImage.hidden = false;
    noImage.xPointerMoved();
    assert(noImage.hidden);
    return 0;
}
'''


class GamescopeTouchCursorTest(unittest.TestCase):
    def test_a_finger_hides_the_cursor_only_while_the_touch_cursor_is_off(self):
        compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            self.skipTest("no C++ compiler")
        added = added_source()
        helpers = "\n".join(helper(added, name) for name in (
            "PointerWarpHidesCursor",
            "PointerWarpShowsCursor",
            "PointerMoveShowsCursor",
        ))
        source = "#include <cstdint>\n" + helpers + MAIN
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "touch_cursor.cpp"
            exe = Path(tmp) / "touch_cursor"
            src.write_text(source)
            subprocess.run([compiler, "-std=c++17", "-Wall", "-Werror", "-UNDEBUG", str(src), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)

    def test_the_convar_defaults_to_upstream_and_gates_both_unhide_paths(self):
        added = added_source()
        self.assertRegex(added, r'ConVar<int> cv_touch_cursor\( "touch_cursor", 1,')
        self.assertIn("gamescope::PointerWarpHidesCursor( bSynthetic, bFromTouch, cv_touch_cursor.Get() != 0 )", added)
        self.assertIn("gamescope::PointerWarpShowsCursor( bSynthetic, bFromTouch, cv_touch_cursor.Get() != 0 )", added)
        self.assertIn("gamescope::PointerMoveShowsCursor( ulHiddenTouchWarps, m_ulHiddenTouchWarps )", added)
        self.assertIn("TEST_CASE(\"mouse, nested pointer and synthetic warps keep their cursor behaviour\"", added)

    def test_the_app_sends_its_touch_cursor_switch_to_gamescope(self):
        service = SESSION_SERVICE.read_text()
        self.assertIn('"gamescope_touch_cursor=" + com.droiddeck.launcher.input.TouchGestureConfig.gamescopeTouchCursor(SessionPrefs.directCursor(this))', service)
        activity = SESSION_ACTIVITY.read_text()
        self.assertRegex(activity, r'GamescopeConvar\("touch_cursor", null\) \{\s*if \(SessionState\.mode == SessionService\.MODE_STEAM\) com\.droiddeck\.launcher\.input\.TouchGestureConfig\.gamescopeTouchCursor\(directCursorOn\)')
        switch = activity[activity.index("private val menuOnDirectCursor"):]
        self.assertIn("touchCursorConvar.update()", switch[:switch.index("\n    }")])


if __name__ == "__main__":
    unittest.main()
