from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0149-sdl-pointer-always-warps.patch"
DISABLED_PATCH = ROOT / "tools/gamescope/patches/0141-nested-mouse-moves-when-touch-is-disabled.patch"
OWNER_PATCH = ROOT / "tools/gamescope/patches/0143-touch-click-first-finger-drives.patch"


def added_source(path):
    return "\n".join(line[1:] for line in path.read_text().splitlines()
                     if line.startswith("+") and not line.startswith("+++"))


def patched_source(path):
    return "\n".join(line[1:] for line in path.read_text().splitlines()
                     if line[:1] in (" ", "+") and not line.startswith("+++"))


def block(text, start):
    begin = text.index(start)
    return text[begin:text.index("\n}", begin) + 3]


def branch(text, start):
    begin = text.index(start)
    depth = 0
    for i in range(text.index("{", begin), len(text)):
        depth += {"{": 1, "}": -1}.get(text[i], 0)
        if depth == 0:
            return text[begin:i + 1]
    raise ValueError(start)


PREAMBLE = r'''
#include <cassert>
#include <cstdint>
#include <set>
namespace gamescope { enum class TouchClickModes { Hover, Left, Right, Middle, Passthrough, Disabled, Trackpad }; }
static bool g_bPendingTouchMovement;
static int warps;
static double warp_x, warp_y;
static void wlserver_mousewarp( double x, double y, uint32_t, bool, bool = false ) { warps++; warp_x = x; warp_y = y; }
'''

BODY = r'''
static void dispatch_motion( gamescope::TouchClickModes eMode, double tx, double ty, int touch_id, uint32_t time, bool bAlwaysWarpCursor )
{
	if ( eMode == gamescope::TouchClickModes::Passthrough )
	{
		if ( bAlwaysWarpCursor )
			wlserver_mousewarp( tx, ty, time, false );
	}
	DISABLED_BRANCH
	else if ( eMode == gamescope::TouchClickModes::Trackpad )
	{
	}
	else if ( bAlwaysWarpCursor || touch_click_drives( s_TouchClick, touch_id ) )
	{
		g_bPendingTouchMovement = true;
		wlserver_mousewarp( tx, ty, time, false );
	}
}

int main() {
	const gamescope::TouchClickModes modes[] = {
		gamescope::TouchClickModes::Hover,
		gamescope::TouchClickModes::Left,
		gamescope::TouchClickModes::Passthrough,
		gamescope::TouchClickModes::Disabled,
	};

	for ( auto mode : modes ) {
		warps = 0;
		dispatch_motion( mode, 320.0, 240.0, 0, 1, false );
		assert( warps == 0 );

		dispatch_motion( mode, 320.0, 240.0, 0, 2, true );
		assert( warps == 1 && warp_x == 320.0 && warp_y == 240.0 );
	}

	warps = 0;
	assert( touch_click_claim( s_TouchClick, 1 ) );
	dispatch_motion( gamescope::TouchClickModes::Left, 100.0, 100.0, 1, 3, false );
	assert( warps == 1 );
	assert( !touch_click_claim( s_TouchClick, 2 ) );
	dispatch_motion( gamescope::TouchClickModes::Left, 200.0, 200.0, 2, 4, false );
	assert( warps == 1 );
	dispatch_motion( gamescope::TouchClickModes::Left, 500.0, 300.0, 0, 5, true );
	assert( warps == 2 && warp_x == 500.0 && warp_y == 300.0 );
	assert( !touch_click_lift( s_TouchClick, 2 ) );
	assert( touch_click_lift( s_TouchClick, 1 ) );
	return 0;
}
'''


class GamescopeSdlPointerWarpTest(unittest.TestCase):
    def test_sdl_mouse_motion_passes_always_warp_cursor(self):
        patch = PATCH.read_text()
        self.assertIn("src/Backends/SDLBackend.cpp", patch)
        self.assertIn("-\t\t\t\t\t\t\tfake_timestamp );", patch)
        self.assertIn("+\t\t\t\t\t\t\tfake_timestamp,\n+\t\t\t\t\t\t\ttrue );", patch)

    def test_sdl_pointer_warps_without_a_touch_owner_while_fingers_keep_ownership(self):
        compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            self.skipTest("no C++ compiler")
        owner_added = added_source(OWNER_PATCH)
        helpers = "\n".join(block(owner_added, start) for start in (
            "struct TouchClickState",
            "static bool touch_click_claim",
            "static bool touch_click_drives",
            "static bool touch_click_lift",
        ))
        disabled = branch(patched_source(DISABLED_PATCH), "else if ( eMode == gamescope::TouchClickModes::Disabled )")
        source = PREAMBLE + helpers + "\nstatic TouchClickState s_TouchClick;\n" + BODY.replace("DISABLED_BRANCH", disabled)
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "sdl_pointer_warp.cpp"
            exe = Path(tmp) / "sdl_pointer_warp"
            src.write_text(source)
            subprocess.run([compiler, "-std=c++17", "-Wall", "-Werror", "-UNDEBUG", str(src), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)


if __name__ == "__main__":
    unittest.main()
