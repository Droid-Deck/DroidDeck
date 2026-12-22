import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

if __package__:
    from .test_vk_pending_completion import function
else:
    from test_vk_pending_completion import function

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src'

GAME = r'''
#include <assert.h>
#include <stdint.h>
#include "framegen_hold.h"

static int64_t now = 1000000000LL;
static uint64_t frames;
static double owed;
'''

MODULE = GAME + r'''
static struct fg_hold h;
static int held, last = -1, switches, held_events, resume_events;

/* One panel refresh per step. While generation runs the game gets every other refresh, unless unthrottled. */
static void run_at(double seconds, double fps, uint32_t mhz, int throttled) {
    const double hz = mhz ? mhz / 1000.0 : 60.0;
    for (int i = 0; i < (int)(seconds * hz + 0.5); i++) {
        double rate = fps;
        if (!held && throttled && rate > hz / 2) rate = hz / 2;
        now += (int64_t)(1e9 / hz);
        for (owed += rate / hz; owed >= 1.0 - 1e-9; owed -= 1.0) frames++;
        enum fg_hold_event event;
        held = fg_hold_update(&h, now, frames, mhz, &event);
        held_events += event == FG_HOLD_HELD;
        resume_events += event == FG_HOLD_RESUMED;
        if (last >= 0 && held != last) switches++;
        last = held;
    }
}

static void run(double seconds, double fps, uint32_t mhz) { run_at(seconds, fps, mhz, 1); }

static void stall(double seconds, uint32_t mhz) { run(seconds, 0, mhz); }

static void arm(void) {
    fg_hold_reset(&h);
    held = held_events = resume_events = switches = 0;
    last = -1;
    owed = 0;
}

static void expect_generating(double fps, uint32_t mhz) {
    arm();
    run(0.4, fps, mhz);
    assert(held);
    run(0.25, fps, mhz);
    assert(!held);
    run(30, fps, mhz);
    assert(!held && switches == 1 && !held_events && !resume_events);
}

int main(void) {
    run(1, 60, 60000);

    arm();
    run(0.6, 60, 60000);
    assert(held && held_events == 1);
    run(60, 60, 60000);
    assert(held && switches == 0 && held_events == 1 && !resume_events);

    arm();
    run(5, 59.7, 60000);
    assert(held && switches == 0);

    expect_generating(30, 60000);
    expect_generating(45, 60000);
    expect_generating(60, 120000);
    expect_generating(52, 60000);

    /* A held game slows down: a second clearly under the panel rate before generation starts. */
    arm();
    run(3, 60, 60000);
    run(0.8, 45, 60000);
    assert(held);
    run(1.0, 45, 60000);
    assert(!held && resume_events == 1);
    run(30, 45, 60000);
    assert(!held && switches == 1);

    /* A heavy scene, a loading stall, a light scene, and back. */
    arm();
    run(10, 40, 60000);
    assert(!held);
    stall(1.0, 60000);
    run(10, 60, 60000);
    assert(held && held_events == 1);
    stall(1.0, 60000);
    run(1, 30, 60000);
    assert(!held && resume_events == 1);

    /* Around the thresholds nothing flaps. */
    arm();
    run(3, 60, 60000);
    for (int i = 0; i < 100; i++) run(0.3, i & 1 ? 56 : 50, 60000);
    assert(held && switches == 0);
    for (int i = 0; i < 40; i++) run(0.5, i & 1 ? 58 : 48, 60000);
    assert(held && switches == 0);
    arm();
    run(3, 50, 60000);
    for (int i = 0; i < 100; i++) run(0.3, i & 1 ? 56 : 50, 60000);
    assert(!held && switches == 1);

    /* The panel rate changes under a game. */
    arm();
    run(5, 60, 120000);
    assert(!held);
    run(5, 60, 60000);
    assert(held);
    run(5, 60, 120000);
    assert(!held);

    /* A game that generation does not slow down shows its rate while generating. */
    arm();
    run(3, 30, 60000);
    run_at(2, 60, 60000, 0);
    assert(held);

    /* Without game frames for a while, whatever else draws is left alone, and the next game frames are measured. */
    arm();
    run(3, 60, 60000);
    stall(1.5, 60000);
    assert(held);
    stall(1.0, 60000);
    assert(!held);
    run(0.2, 30, 60000);
    assert(held);
    run(1, 30, 60000);
    assert(!held);

    /* Nothing counted as a game frame, or no known panel rate. */
    arm();
    frames = 0;
    stall(10, 60000);
    assert(!held && switches == 0);
    arm();
    run(10, 60, 0);
    assert(!held && switches == 0);
    return 0;
}
'''

BRIDGE = GAME + r'''
#include <stdatomic.h>
#define VKP_FG_MAX_GENERATIONS 3
#define FGLOG(...) ((void)0)
#define VKP_FG_ENGINE_LSFG 0
static _Atomic int g_kind, g_flow_gen, g_cache_gen;
static int g_engine_ok, g_engine_kind, g_engine_cache_gen, g_built_flow_gen;
static unsigned g_built_w;
static _Atomic int g_armed = 1, g_mult = 2, g_target, g_held, g_hold_restart = 1;
static struct fg_hold g_hold;
static float g_presented_rate, g_source_rate;
static int64_t g_window_start_ns;
static int engine_usable(void) { return 1; }
static int64_t now_ns(void) { return now; }
static uint64_t droiddeck_game_frames(void) { return frames; }
static uint32_t droiddeck_output_refresh_mhz(void) { return 60000; }
static void fge_pacer_reset(void) {}
'''

BRIDGE_CHECKS = r'''
static void run(int refreshes, int fps) {
    for (int i = 0; i < refreshes; i++) {
        const int rate = vkp_framegen_active() && fps > 30 ? 30 : fps;
        now += 1000000000LL / 60;
        for (owed += rate / 60.0; owed >= 1.0 - 1e-9; owed -= 1.0) frames++;
        vkp_framegen_pace();
    }
}

int main(void) {
    run(600, 60);
    assert(vkp_framegen_active());

    g_engine_ok = 1;
    g_built_w = 1920;
    run(600, 60);
    assert(!vkp_framegen_active());
    assert(vkp_framegen_armed() && vkp_framegen_extra_images() == 1);

    /* A change that rebuilds the chain lets it happen now, then holds again. */
    g_flow_gen = 1;
    run(1, 60);
    assert(vkp_framegen_active());
    g_built_flow_gen = 1;
    run(600, 60);
    assert(!vkp_framegen_active());

    g_target = 60;
    run(1, 60);
    assert(vkp_framegen_active());
    run(600, 60);
    assert(vkp_framegen_active());

    g_target = 0;
    run(600, 60);
    assert(!vkp_framegen_active());

    g_armed = 0;
    run(1, 60);
    assert(!vkp_framegen_active() && !vkp_framegen_extra_images());
    g_armed = 1;
    run(600, 30);
    assert(vkp_framegen_active() && vkp_framegen_extra_images() == 1);
    return 0;
}
'''


@unittest.skipUnless(shutil.which(os.environ.get('CC', 'cc')), 'needs a host C compiler')
class FramegenHoldTest(unittest.TestCase):
    def compile_and_run(self, code):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        with tempfile.TemporaryDirectory(prefix='droiddeck-framegen-hold-') as folder:
            probe = Path(folder) / 'hold.c'
            binary = Path(folder) / 'hold'
            probe.write_text(code)
            built = subprocess.run([compiler, '-std=c11', '-Wall', '-Werror', '-I', str(SOURCE), str(probe),
                                    str(SOURCE / 'framegen_hold.c'), '-o', str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(0, built.returncode, built.stderr)
            ran = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(0, ran.returncode, ran.stderr)

    def test_a_fixed_multiplier_waits_while_the_game_alone_fills_the_panel(self):
        self.compile_and_run(MODULE)

    def test_the_bridge_reports_inactive_while_held_and_keeps_its_swapchain_images(self):
        source = (SOURCE / 'framegen_bridge.c').read_text()
        names = ('vkp_framegen_armed', 'vkp_framegen_active', 'vkp_framegen_extra_images', 'engine_built',
                 'vkp_framegen_pace')
        self.compile_and_run(BRIDGE + '\n'.join(function(source, name) for name in names) + BRIDGE_CHECKS)


if __name__ == '__main__':
    unittest.main()
