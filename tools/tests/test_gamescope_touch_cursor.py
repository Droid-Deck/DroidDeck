from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0152-finger-warps-follow-touch-cursor.patch"
SESSION_SERVICE = ROOT / "app/src/main/java/com/droiddeck/launcher/session/SessionService.kt"
SESSION_ACTIVITY = ROOT / "app/src/main/java/com/droiddeck/launcher/SessionActivity.kt"
AGENT_GUEST = ROOT / "app/src/main/java/com/droiddeck/launcher/agent/AgentGuest.kt"
GUEST_AGENT = ROOT / "tools/linuxfs/overlay/usr/local/bin/droiddeck-agent"


def added_source():
    return "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))


def patched_source():
    return "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line[:1] in (" ", "+") and not line.startswith("+++"))


def helper(text, name):
    begin = text.index(f"constexpr bool {name}(")
    return text[begin:text.index("\n    }", begin) + 6]


MAIN = r'''
#include <cassert>
#include <cstdint>

struct Cursor {
    bool hidden = true;
    bool hasImage = true;
    bool hiddenByTouch = false;
    uint64_t lastHiddenTouchMove = 0;
    uint64_t now = 1'000'000'000ul;

    void warp(bool synthetic, bool fromTouch, bool touchCursor, bool moves = true) {
        if (PointerWarpHidesCursor(synthetic, fromTouch, touchCursor)) {
            if (moves)
                lastHiddenTouchMove = now;
            hiddenByTouch = true;
            hidden = true;
        } else if (PointerWarpShowsCursor(synthetic, fromTouch, touchCursor)) {
            hidden = !hasImage;
            hiddenByTouch = false;
            lastHiddenTouchMove = 0;
        }
    }

    void xPointerMoved() {
        if (PointerMoveShowsCursor(now, lastHiddenTouchMove)) {
            hidden = !hasImage;
            hiddenByTouch = false;
            lastHiddenTouchMove = 0;
        }
    }

    void forcedRelativeFrame() {
        if (ForcedRelativeShowsCursor(true, hidden, hiddenByTouch))
            hidden = false;
    }

    void wait(uint64_t ns) { now += ns; }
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
    off.wait(TouchPointerMoveWindow + 1);
    off.xPointerMoved();
    assert(!off.hidden);

    Cursor lagging;
    lagging.warp(false, true, false);
    lagging.wait(8'000'000ul);
    lagging.warp(false, true, false);
    lagging.xPointerMoved();
    assert(lagging.hidden);
    lagging.wait(50'000'000ul);
    lagging.xPointerMoved();
    assert(lagging.hidden);
    lagging.warp(false, false, false);
    assert(!lagging.hidden);
    lagging.xPointerMoved();
    assert(!lagging.hidden);

    Cursor sameSpotTap;
    sameSpotTap.warp(false, false, false);
    sameSpotTap.wait(TouchPointerMoveWindow + 1);
    sameSpotTap.warp(false, true, false, false);
    assert(sameSpotTap.hidden);
    sameSpotTap.warp(true, false, false);
    sameSpotTap.xPointerMoved();
    assert(!sameSpotTap.hidden);

    Cursor forced;
    forced.warp(false, true, false);
    forced.forcedRelativeFrame();
    assert(forced.hidden);
    forced.wait(TouchPointerMoveWindow + 1);
    forced.forcedRelativeFrame();
    assert(forced.hidden);
    forced.warp(false, false, false);
    forced.hidden = true;
    forced.forcedRelativeFrame();
    assert(!forced.hidden);

    Cursor revealed;
    revealed.warp(false, true, false);
    revealed.wait(TouchPointerMoveWindow + 1);
    revealed.xPointerMoved();
    assert(!revealed.hidden);
    revealed.hidden = true;
    revealed.forcedRelativeFrame();
    assert(!revealed.hidden);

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
            "ForcedRelativeShowsCursor",
        ))
        window = added[added.index("constexpr uint64_t TouchPointerMoveWindow"):]
        source = "#include <cstdint>\n" + window[:window.index("\n") + 1] + helpers + MAIN
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "touch_cursor.cpp"
            exe = Path(tmp) / "touch_cursor"
            src.write_text(source)
            subprocess.run([compiler, "-std=c++17", "-Wall", "-Werror", "-UNDEBUG", str(src), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)

    def test_the_convar_defaults_to_upstream_and_gates_both_unhide_paths(self):
        added = added_source()
        patched = patched_source()
        self.assertRegex(added, r'ConVar<int> cv_touch_cursor\( "touch_cursor", 1,')
        self.assertIn("gamescope::PointerWarpHidesCursor( bSynthetic, bFromTouch, cv_touch_cursor.Get() != 0 )", added)
        self.assertIn("gamescope::PointerWarpShowsCursor( bSynthetic, bFromTouch, cv_touch_cursor.Get() != 0 )", added)
        self.assertIn("gamescope::PointerMoveShowsCursor( get_time_in_nanos(), wlserver.ulLastHiddenTouchMoveTime )", added)
        self.assertIn("gamescope::ForcedRelativeShowsCursor( relative_mouse_forced(), wlserver.bCursorHidden, wlserver.bCursorHiddenByTouch )", added)
        self.assertEqual(added.count("\twlserver_end_touch_cursor_hide();"), 5)
        self.assertIn("void wlserver_end_touch_cursor_hide();\n", added)
        self.assertIn(
            "if ( gamescope::PointerMoveShowsCursor( get_time_in_nanos(), wlserver.ulLastHiddenTouchMoveTime ) )\n"
            "\t\t{\n"
            "\t\t\twlserver.bCursorHidden = !wlserver.bCursorHasImage;\n"
            "\t\t\twlserver_end_touch_cursor_hide();\n",
            added,
        )
        self.assertIn(
            "\t\twlserver_lock();\n"
            "\t\twlserver.ulLastMovedCursorTime = get_time_in_nanos();\n"
            "\t\tif ( gamescope::PointerMoveShowsCursor( get_time_in_nanos(), wlserver.ulLastHiddenTouchMoveTime ) )\n"
            "\t\t{\n"
            "\t\t\twlserver.bCursorHidden = !wlserver.bCursorHasImage;\n"
            "\t\t\twlserver_end_touch_cursor_hide();\n"
            "\t\t}\n"
            "\t\twlserver_unlock();\n",
            patched,
        )
        self.assertIn(
            "\t\twlserver_lock();\n"
            "\t\tif ( gamescope::ForcedRelativeShowsCursor( relative_mouse_forced(), wlserver.bCursorHidden, wlserver.bCursorHiddenByTouch ) )\n"
            "\t\t{\n"
            "\t\t\twlserver.bCursorHidden = false;\n"
            "\t\t\thasRepaintNonBasePlane = true;\n"
            "\t\t}\n"
            "\t\twlserver_unlock();\n",
            patched,
        )
        self.assertIn("TEST_CASE(\"mouse, nested pointer and synthetic warps keep their cursor behaviour\"", added)

    def test_the_app_sends_its_touch_cursor_switch_to_gamescope(self):
        service = SESSION_SERVICE.read_text()
        self.assertIn('"gamescope_touch_cursor=" + com.droiddeck.launcher.input.TouchGestureConfig.gamescopeTouchCursor(SessionPrefs.directCursor(this))', service)
        activity = SESSION_ACTIVITY.read_text()
        self.assertRegex(activity, r'GamescopeConvar\("touch_cursor", null\) \{\s*if \(SessionState\.mode == SessionService\.MODE_STEAM\) com\.droiddeck\.launcher\.input\.TouchGestureConfig\.gamescopeTouchCursor\(directCursorOn\)')
        switch = activity[activity.index("private val menuOnDirectCursor"):]
        self.assertIn("touchCursorConvar.update()", switch[:switch.index("\n    }")])

    def test_a_failed_convar_send_forgets_the_applied_value(self):
        activity = SESSION_ACTIVITY.read_text()
        send = activity[activity.index("private inner class GamescopeConvar"):]
        send = send[send.index("private fun send()"):]
        send = send[:send.index("\n        }\n")]
        self.assertRegex(send, r'setGamescopeConvar\(this@SessionActivity, name, wanted\)\) applied = wanted\s*else \{\s*applied = null\s*if \(retries\+\+ < GAMESCOPE_CONVAR_MAX_RETRIES\)')

    def test_a_convar_write_waits_for_the_agent_to_finish_it(self):
        guest = AGENT_GUEST.read_text()
        convar = guest[guest.index("fun setGamescopeConvar("):]
        convar = convar[:convar.index("\n    }\n")]
        self.assertRegex(convar, r'call\(context, request, GAMESCOPECTL_TIMEOUT_MS \+ 3_000, trusted = true,\s*settleMs = GAMESCOPECTL_TIMEOUT_MS \+ EXEC_KILL_GRACE_MS\)')
        self.assertIn('.put("timeout", GAMESCOPECTL_TIMEOUT_MS / 1000.0)', convar)
        call = guest[guest.index("fun call(context: Context"):]
        call = call[:call.index("\n    }\n")]
        self.assertRegex(call, r'awaitAnswer\(answer::isFile, deadline, deadline \+ settleMs\) \{\s*hello\(context\)\?\.optInt\("pid"\) == agentPid\s*\}')
        self.assertIn("private const val EXEC_KILL_GRACE_MS = 10_000L", guest)
        run_exec = GUEST_AGENT.read_text()
        run_exec = run_exec[run_exec.index("def run_exec("):run_exec.index("def request_timeout(")]
        self.assertEqual(run_exec.count("proc.wait(timeout=5)"), 2)
        activity = SESSION_ACTIVITY.read_text()
        self.assertIn("Executors.newSingleThreadExecutor", activity[activity.index("private val gamescopeConvarRequests"):activity.index("private inner class GamescopeConvar")])


if __name__ == "__main__":
    unittest.main()
