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
#include <string.h>
#include "framegen_hold.h"

static int64_t now = 1000000000LL;
static uint64_t frames;
static double owed;
'''

MODULE = GAME + r'''
static struct fg_hold h;
static int held, last = -1, switches, held_events, resume_events;
static int probes, probe_refreshes, longest_probe;
/* Refreshes for which the game is still paced after generation stops. */
static int lag, pace_left;

/* One panel refresh per step. While generation runs the game gets every other refresh, unless unthrottled. */
static void run_at(double seconds, double fps, uint32_t mhz, int throttled) {
    const double hz = mhz ? mhz / 1000.0 : 60.0;
    for (int i = 0; i < (int)(seconds * hz + 0.5); i++) {
        double rate = fps;
        if (!held) pace_left = lag;
        if ((!held || pace_left-- > 0) && throttled && rate > hz / 2) rate = hz / 2;
        now += (int64_t)(1e9 / hz);
        for (owed += rate / hz; owed >= 1.0 - 1e-9; owed -= 1.0) frames++;
        enum fg_hold_event event;
        held = fg_hold_update(&h, now, frames, mhz, 2, &event);
        held_events += event == FG_HOLD_HELD;
        resume_events += event == FG_HOLD_RESUMED;
        probes += event == FG_HOLD_PROBE_FAILED;
        if (fg_hold_probing(&h, now)) {
            if (++probe_refreshes > longest_probe) longest_probe = probe_refreshes;
        } else probe_refreshes = 0;
        if (last >= 0 && held != last) switches++;
        last = held;
    }
}

static void run(double seconds, double fps, uint32_t mhz) { run_at(seconds, fps, mhz, 1); }

static void stall(double seconds, uint32_t mhz) { run(seconds, 0, mhz); }

static void arm(void) {
    fg_hold_reset(&h);
    held = held_events = resume_events = switches = probes = probe_refreshes = longest_probe = 0;
    last = -1;
    owed = 0;
}

/* Generating, apart from the probes. */
static int generating(void) { return !held || fg_hold_probing(&h, now); }

static void expect_generating(double fps, uint32_t mhz) {
    arm();
    run(0.4, fps, mhz);
    assert(held);
    run(0.25, fps, mhz);
    assert(!held);
    run(30, fps, mhz);
    assert(generating() && !held_events && !resume_events);
}

static void decisions(void) {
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
    expect_generating(52, 60000);
    expect_generating(60, 120000);

    /* At 83% of the panel a few frames can look like the panel rate, since frames land on whole refreshes. The
     * window that follows says otherwise, and each such try comes later. */
    arm();
    int held_refreshes = 0;
    for (int i = 0; i < 600 * 60; i++) {
        run(1.0 / 60, 50, 60000);
        held_refreshes += held;
    }
    assert(held_events <= 9 && held_events - resume_events <= 1);
    assert(held_refreshes <= 15 * 60);

    /* A held game slows down: a second clearly under the panel rate before generation starts. */
    arm();
    run(3, 60, 60000);
    run(0.8, 45, 60000);
    assert(held);
    run(1.0, 45, 60000);
    assert(!held && resume_events == 1);
    run(30, 45, 60000);
    assert(generating() && resume_events == 1 && held_events == 1);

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
    for (int i = 0; i < 100; i++) run(0.3, i & 1 ? 45 : 40, 60000);
    assert(generating() && !held_events);
    /* Fast enough for a probe, but never a whole window at the panel rate. */
    for (int i = 0; i < 400; i++) run(0.3, i & 1 ? 53 : 49, 60000);
    assert(!held_events && !resume_events);

    /* The panel rate changes under a game. */
    arm();
    run(5, 60, 120000);
    assert(generating() && !held_events);
    run(5, 60, 60000);
    assert(held);
    run(5, 60, 120000);
    assert(generating() && resume_events == 1);

    /* A slow panel needs longer for the same few frames: the first probe still finds a full-rate game. */
    lag = 2;
    arm();
    run(3, 15, 30000);
    assert(!held);
    const int before = probes;
    run(10, 30, 30000);
    assert(held && held_events == 1 && probes == before);
    lag = 0;

    /* A game that generation does not slow down shows its rate while generating. */
    arm();
    run(2, 30, 60000);
    assert(!held);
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
}

static void dip(void) {
    lag = 2;
    arm();
    run(3, 60, 60000);
    run(1.2, 40, 60000);
    assert(!held && resume_events == 1);
    run(4, 60, 60000);
    assert(held && held_events == 2 && !probes);
}

static void raised_limit(void) {
    lag = 2;
    arm();
    run(10, 30, 60000);
    assert(!held);
    /* The probe at about 3 s saw a limited game, so the next is due 30 s after it. */
    run(26, 60, 60000);
    assert(held && held_events == 1);
    run(30, 60, 60000);
    assert(held && held_events == 1 && !resume_events);
}

static void capped_at_30(void) {
    arm();
    run(60, 30, 60000);
    assert(probes == 2);
    run(540, 30, 60000);
    assert(probes >= 5 && probes <= 7);
    assert(longest_probe <= 7);
    assert(!held_events);
}

static void slow_game(void) {
    arm();
    run(600, 20, 60000);
    assert(!probes && !longest_probe && !held_events && switches <= 2);
    /* The same game once its scene lets it fill the panel again. */
    run(2, 60, 60000);
    assert(held && held_events == 1);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    if (!strcmp(argv[1], "decisions")) decisions();
    else if (!strcmp(argv[1], "dip")) dip();
    else if (!strcmp(argv[1], "raised_limit")) raised_limit();
    else if (!strcmp(argv[1], "capped_at_30")) capped_at_30();
    else if (!strcmp(argv[1], "slow_game")) slow_game();
    else return 2;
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
static int g_history_stale;
static float g_presented_rate, g_source_rate;
static int64_t g_window_start_ns;
static int pacer_resets, engine_idles;
static int engine_usable(void) { return 1; }
static int64_t now_ns(void) { return now; }
static uint64_t droiddeck_game_frames(void) { return frames; }
static uint32_t droiddeck_output_refresh_mhz(void) { return 60000; }
static void fge_pacer_reset(void) { pacer_resets++; }
static void fge_idle(void) { engine_idles++; }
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
    run(60, 30);
    assert(vkp_framegen_active() && vkp_framegen_extra_images() == 1);

    /* A probe neither releases the engine nor restarts the pacer when it fails. */
    const int resets = pacer_resets;
    int probing = 0;
    for (int i = 0; i < 600; i++) {
        run(1, 30);
        if (!fg_hold_probing(&g_hold, now)) continue;
        probing++;
        const int idles = engine_idles;
        vkp_framegen_idle();
        assert(engine_idles == idles);
    }
    assert(probing && vkp_framegen_active() && pacer_resets == resets);

    /* The first frame after a probe only refills the history. A probe the game stopped drawing in expires. */
    g_history_stale = 0;
    while (!fg_hold_probing(&g_hold, now)) run(1, 30);
    const int idles = engine_idles;
    now += 1000000000LL;
    vkp_framegen_idle();
    assert(engine_idles == idles + 1);
    while (g_hold.probe_start_ns + 1000000000LL > now || !vkp_framegen_active()) run(1, 30);
    assert(g_history_stale);
    engine_idles = 0;
    vkp_framegen_idle();
    assert(engine_idles == 1);
    return 0;
}
'''


REFILL = r'''
#include <assert.h>
#include <stdint.h>
static int g_history_stale, g_run_refilled;
'''

ABORTED = r'''
static int g_run_pending;
static void fge_timing_completed(void) {}
static void fge_timing_aborted(void) {}
'''

ABORTED_CHECKS = r'''
int main(void) {
    /* The frame after a hold is dropped before it reaches the GPU: the next one still only refills. */
    g_history_stale = 1;
    assert(take_history_refill(1) == 0);
    vkp_framegen_timing_aborted();
    assert(take_history_refill(1) == 0);
    vkp_framegen_timing_completed();
    assert(take_history_refill(1) == 1);
    /* An abort of a later frame brings nothing back. */
    vkp_framegen_timing_aborted();
    assert(take_history_refill(1) == 1);
    return 0;
}
'''

TIER2 = r'''
#include <stdatomic.h>
#include <stddef.h>
#define VKP_FG_MAX_GENERATIONS 3
#define VK_FORMAT_R8G8B8A8_UNORM 37
typedef int VkFence;
typedef struct { int unused; } fge_t2_buf;
static _Atomic int g_kind, g_mult = 2;
static int g_engine_ok = 1, g_t2_active, g_submitted_since_ready;
static uint64_t g_source_frames, g_run_serial;
static uint32_t g_planned, sent;
static float g_presented_rate;
static int accept = 1;
static void log_arm_transition(int on, int kind, int mult) { (void)on; (void)kind; (void)mult; }
static void log_generating(int w, int h, int fmt) { (void)w; (void)h; (void)fmt; }
static uint64_t droiddeck_game_frames(void) { return 0; }
static uint32_t fge_plan(uint32_t capacity, uint64_t sequence, float rate) {
    (void)sequence; (void)rate;
    return capacity;
}
static int fge_lsfg_npu_t2_submit(const fge_t2_buf *in, VkFence fence, uint32_t w, uint32_t h, uint32_t gens,
                                  uint64_t serial) {
    (void)in; (void)fence; (void)w; (void)h; (void)serial;
    sent = gens;
    return accept;
}
'''

TIER2_CHECKS = r'''
int main(void) {
    const fge_t2_buf in = {0};
    g_history_stale = 1;
    accept = 0;
    assert(!vkp_framegen_t2_submit(&in, 0, 1920, 1080) && sent == 0);
    accept = 1;
    assert(vkp_framegen_t2_submit(&in, 0, 1920, 1080) && sent == 0 && g_planned == 0);
    assert(vkp_framegen_t2_submit(&in, 0, 1920, 1080) && sent == 1);
    return 0;
}
'''


@unittest.skipUnless(shutil.which(os.environ.get('CC', 'cc')), 'needs a host C compiler')
class FramegenHoldTest(unittest.TestCase):
    def compile_and_run(self, code, *arguments):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        with tempfile.TemporaryDirectory(prefix='droiddeck-framegen-hold-') as folder:
            probe = Path(folder) / 'hold.c'
            binary = Path(folder) / 'hold'
            probe.write_text(code)
            built = subprocess.run([compiler, '-std=c11', '-Wall', '-Werror', '-I', str(SOURCE), str(probe),
                                    str(SOURCE / 'framegen_hold.c'), '-o', str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(0, built.returncode, built.stderr)
            ran = subprocess.run([str(binary), *arguments], capture_output=True, text=True, timeout=10)
            self.assertEqual(0, ran.returncode, ran.stderr)

    def test_a_fixed_multiplier_waits_while_the_game_alone_fills_the_panel(self):
        self.compile_and_run(MODULE, 'decisions')

    def test_a_one_second_dip_recovers_within_the_first_gap(self):
        self.compile_and_run(MODULE, 'dip')

    def test_a_raised_limit_recovers(self):
        self.compile_and_run(MODULE, 'raised_limit')

    def test_a_game_limited_to_30_is_probed_rarely_and_briefly(self):
        self.compile_and_run(MODULE, 'capped_at_30')

    def test_a_slow_game_is_never_probed(self):
        self.compile_and_run(MODULE, 'slow_game')

    def test_the_bridge_reports_inactive_while_held_and_keeps_its_swapchain_images(self):
        source = (SOURCE / 'framegen_bridge.c').read_text()
        names = ('vkp_framegen_armed', 'vkp_framegen_active', 'vkp_framegen_extra_images', 'engine_built',
                 'vkp_framegen_idle', 'vkp_framegen_pace')
        self.compile_and_run(BRIDGE + '\n'.join(function(source, name) for name in names) + BRIDGE_CHECKS)

    def bridge(self, *names):
        source = (SOURCE / 'framegen_bridge.c').read_text()
        return '\n'.join(function(source, name) for name in names)

    def test_an_aborted_frame_after_a_hold_leaves_the_history_to_be_refilled(self):
        self.compile_and_run(REFILL + ABORTED + self.bridge('take_history_refill', 'restore_history_refill',
                                                  'vkp_framegen_timing_completed', 'vkp_framegen_timing_aborted')
                             + ABORTED_CHECKS)

    def test_tier_2_refills_the_history_after_a_hold_before_it_generates(self):
        self.compile_and_run(REFILL + TIER2 + self.bridge('take_history_refill', 'restore_history_refill',
                                                          'vkp_framegen_t2_submit') + TIER2_CHECKS)


if __name__ == '__main__':
    unittest.main()
