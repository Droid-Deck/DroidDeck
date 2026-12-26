import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

if __package__:
    from .test_output_refresh import SOURCE, extract_function
    from .test_scene_limit_hold import extract_function as extract_timer
else:
    from test_output_refresh import SOURCE, extract_function
    from test_scene_limit_hold import extract_function as extract_timer


PREAMBLE = r'''
#include <assert.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>

struct wl_event_source { int armed; };
static struct wl_event_source idle_source, timer_source;
static void (*idle_func)(void *);
static int idles_added, timers_armed, renders, window_requests, effects_changes, pose_changes;
static int64_t clock_ns;
static int g_display_storage;
static void *g_display = &g_display_storage;
static struct wl_event_source *g_render_idle, *g_fallback_timer;
static int g_fallback_armed, g_dirty, g_hud_fresh, framegen;
static void *g_hud_surface;
static int64_t g_dirty_since_ns, g_last_vsync_ns, g_tick_vsync_ns, g_hud_last_ns, g_rendered_tick_ns;
static int g_tick_held, g_tick_spare, g_scene_queues;
static int64_t g_hold_missed_ns;
#define HOLD_RETRY_NS 1000000000LL
static int64_t g_refresh_ns = 16666667;
volatile int g_render_on_commit = 1;
volatile int g_release_unpaced = 1;
volatile int g_fps_limit;
volatile int g_tick_mhz;
static int64_t g_scene_due_ns;
static atomic_int g_stream_on;
static struct { unsigned ticks, ticks_late_2ms, commit_renders; int64_t tick_late_ns, tick_late_max_ns; } g_pace;
static struct { unsigned ticks; } g_perf;
static int64_t now_ns(void) { return clock_ns; }
static void *wl_display_get_event_loop(void *display) { return display; }
static struct wl_event_source *wl_event_loop_add_idle(void *loop, void (*func)(void *), void *data) {
    idles_added++; idle_func = func; return &idle_source;
}
static struct wl_event_source *wl_event_loop_add_timer(void *loop, int (*func)(void *), void *data) { return &timer_source; }
static int wl_event_source_timer_update(struct wl_event_source *source, int ms) { timers_armed++; return 0; }
static int vkp_framegen_active(void) { return framegen; }
static int vkp_framegen_armed(void) { return framegen; }
static int vkp_apply_window_request(void) { return window_requests; }
static void vkp_retry_backdrop(int64_t now) {}
static int parked, idle_ticks, retry_pending;
static int vkp_backdrop_pending(void) { return retry_pending; }
static int droiddeck_vsync_wake(void) { int resumed = parked; parked = 0; return resumed; }
static void droiddeck_vsync_idle_tick(void) { idle_ticks++; }
static int vkp_effects_sync(void) { return effects_changes; }
static int vkp_cardboard_pose_changed(void) { return pose_changes; }
static int g_zero_copy;
static int64_t scene_clock;
static void render_scene(int64_t scene_clock_ns) {
    scene_clock = scene_clock_ns;
    renders++;
    g_dirty = 0;
    g_dirty_since_ns = 0;
    g_rendered_tick_ns = g_tick_vsync_ns;
    g_tick_held = 0;
}
static int on_fallback_timer(void *data) { return 0; }
static void on_commit_idle(void *data);
volatile int g_bfi;
volatile int g_bfi_picture_hold;
static int g_bfi_running, g_scene_layer_only, cardboard, quest, blacks;
static unsigned g_bfi_phase;
static const char *g_bfi_blocked;
static struct { unsigned lit, dark, failed; } g_bfi_stats;
static int g_scene_w, g_scene_h;
#define BFI_MIN_REFRESH_MHZ 99000
static atomic_int g_output_refresh_mhz = 144000;
static int vkp_cardboard_active(void) { return cardboard; }
static int vkp_quest_layer_presentation(void) { return quest; }
static int vkp_render_plain(int w, int h) { blacks++; return 0; }
static void droiddeck_log(const char *tag, const char *fmt, ...) {}
'''

CHECKS = r'''
static void run_idle(void) {
    void (*func)(void *) = idle_func;
    idle_func = NULL;
    if (func) func(NULL);
}

static void tick(int64_t t) { clock_ns = t; on_vsync(t); }

static void arrive(int64_t after_ns) { clock_ns += after_ns; schedule_render(); }

int main(void) {
    const int64_t refresh = 6944444, ms = 1000000;
    int64_t t = 1000000000LL;
    int r0;
    unsigned c0;
    g_refresh_ns = refresh;
    tick(t);
    assert(renders == 0);
    assert(idle_ticks == 1);

    /* a new frame is drawn when it arrives */
    arrive(2 * ms);
    assert(idles_added == 1 && renders == 0);
    run_idle();
    assert(renders == 1 && g_pace.commit_renders == 1 && g_render_idle == NULL);

    /* a second frame in the same refresh is left for the next arrival, which is drawn when it arrives */
    arrive(1 * ms);
    assert(idles_added == 1);
    tick(t += refresh);
    assert(renders == 1 && g_tick_held == 1);
    arrive(2 * ms);
    assert(idles_added == 2);
    run_idle();
    assert(renders == 2 && g_pace.commit_renders == 2 && g_tick_held == 0);

    /* a frame no other frame follows is drawn at the tick after next */
    arrive(1 * ms);
    tick(t += refresh);
    assert(renders == 2);
    tick(t += refresh);
    assert(renders == 3 && g_pace.commit_renders == 2);

    /* after that, the tick draws every frame for a second, then holds one again */
    arrive(1 * ms);
    tick(t += refresh);
    assert(renders == 4 && g_tick_held == 0);
    t += HOLD_RETRY_NS;
    tick(t);
    arrive(1 * ms);
    run_idle();
    arrive(1 * ms);
    tick(t += refresh);
    assert(renders == 5 && g_tick_held == 1);
    arrive(2 * ms);
    run_idle();
    assert(renders == 6 && g_pace.commit_renders == 4);

    /* one frame per refresh, starting right after a tick draw, settles on drawing every frame when it arrives */
    window_requests = 1;
    tick(t += refresh);
    window_requests = 0;
    arrive(2 * ms);
    r0 = renders; c0 = g_pace.commit_renders;
    for (int i = 0; i < 10; i++) {
        tick(t += refresh);
        arrive(2 * ms);
        run_idle();
    }
    assert(renders - r0 == 10 && g_pace.commit_renders - c0 == 10);

    /* a client that draws again only after its frame callback (sent when the scene is drawn) keeps one frame
       per refresh: two held frames in 200 refreshes, about 1.4 s */
    r0 = renders; c0 = g_pace.commit_renders;
    {
        int seen = renders - 1;
        for (int i = 0; i < 200; i++) {
            if (renders != seen) { seen = renders; arrive(1 * ms); run_idle(); }
            tick(t += refresh);
        }
    }
    assert(renders - r0 == 198 && g_pace.commit_renders == c0);

    /* a window, effect or headset change at the tick draws the waiting frame now */
    t += HOLD_RETRY_NS;
    tick(t);
    arrive(1 * ms);
    run_idle();
    r0 = renders;
    arrive(1 * ms);
    window_requests = 1;
    tick(t += refresh);
    window_requests = 0;
    assert(renders - r0 == 1 && g_tick_held == 0);

    /* a draw queued before the tick still draws the frame once */
    tick(t += refresh);
    r0 = renders; c0 = g_pace.commit_renders;
    arrive(1 * ms);
    tick(t += refresh);
    assert(renders == r0);
    run_idle();
    assert(renders - r0 == 1 && g_pace.commit_renders - c0 == 1);
    tick(t += refresh);
    assert(renders - r0 == 1);

    /* streaming switched on after the draw was queued leaves the frame for the tick */
    tick(t += refresh);
    r0 = renders; c0 = g_pace.commit_renders;
    arrive(1 * ms);
    atomic_store(&g_stream_on, 1);
    run_idle();
    assert(renders == r0);
    tick(t += refresh);
    atomic_store(&g_stream_on, 0);
    assert(renders - r0 == 1 && g_pace.commit_renders == c0);

    /* paced output, frame generation, the switch off and streaming keep drawing on the tick */
    const int idles = idles_added;
    r0 = renders;
    for (int c = 0; c < 4; c++) {
        tick(t += refresh);
        if (c == 0) g_release_unpaced = 0;
        if (c == 1) framegen = 1;
        if (c == 2) g_render_on_commit = 0;
        if (c == 3) atomic_store(&g_stream_on, 1);
        arrive(1 * ms);
        assert(idles_added == idles);
        tick(t += refresh);
        g_release_unpaced = 1; framegen = 0; g_render_on_commit = 1; atomic_store(&g_stream_on, 0);
        assert(renders - r0 == c + 1);
    }

    /* black frame insertion alternates the scene and black on every tick, and arrivals draw nothing */
    {
        const int idles_before = idles_added;
        const int b0 = blacks;
        g_bfi = 1;
        r0 = renders;
        for (int i = 0; i < 10; i++) {
            arrive(1 * ms);
            tick(t += refresh);
        }
        assert(g_bfi_running == 1 && idles_added == idles_before);
        assert(renders - r0 == 5 && blacks - b0 == 5 && g_bfi_stats.lit == 5 && g_bfi_stats.dark == 5);

        /* a capture's picture hold presents only pictures and keeps BFI composing the scene */
        g_bfi_picture_hold = 1;
        r0 = renders;
        const int hb = blacks;
        for (int i = 0; i < 4; i++) tick(t += refresh);
        assert(g_bfi_running == 1 && renders - r0 == 4 && blacks == hb);
        g_bfi_picture_hold = 0;
        r0 = renders;
        for (int i = 0; i < 4; i++) tick(t += refresh);
        assert(renders - r0 == 2 && blacks - hb == 2);

        /* frame generation, a slow screen or a layer-only game make it wait and the tick draws as before */
        framegen = 1;
        tick(t += refresh);
        assert(g_bfi_running == 0 && g_bfi_blocked != NULL);
        framegen = 0;
        tick(t += refresh);
        assert(g_bfi_running == 1);
        g_output_refresh_mhz = 60000;
        tick(t += refresh);
        assert(g_bfi_running == 0);
        g_output_refresh_mhz = 144000;
        tick(t += refresh);
        assert(g_bfi_running == 1);
        /* late ticks under load do not switch it off while the panel runs fast */
        g_refresh_ns = 16666667;
        tick(t += refresh);
        assert(g_bfi_running == 1);
        g_refresh_ns = refresh;
        g_scene_layer_only = 1;
        tick(t += refresh);
        assert(g_bfi_running == 0);
        g_scene_layer_only = 0;
        g_bfi = 0;
        tick(t += refresh);
        assert(g_bfi_running == 0 && g_bfi_blocked == NULL);
    }

    /* without screen ticks the fallback timer still draws */
    clock_ns += 200000000LL;
    schedule_render();
    assert(idles_added == idles && g_fallback_armed == 1 && timers_armed == 1);
    g_rendered_tick_ns = g_tick_vsync_ns;
    g_tick_spare = 0; g_scene_queues = 1;
    assert(!tick_takes_scene());
    g_tick_spare = 1;
    assert(tick_takes_scene());
    g_scene_queues = 0;
    assert(!tick_takes_scene());
    g_rendered_tick_ns = g_tick_vsync_ns - 1;
    assert(tick_takes_scene());
    /* Hold and advance capped, composed scenes on the same display clock. */
    g_release_unpaced = 0;
    g_fps_limit = 60;
    g_output_refresh_mhz = 120000;
    const int64_t base = clock_ns + 100 * ms;
    g_scene_due_ns = base + 2 * ms;
    g_dirty = 1;
    clock_ns = base + 3 * ms;
    r0 = renders;
    on_vsync(base);
    assert(renders == r0 && g_dirty);
    clock_ns = base + 10 * ms;
    on_vsync(base + 8 * ms);
    assert(renders == r0 + 1 && scene_clock == base + 8 * ms);

    /* Identical display ticks, unequal dispatch delays. No skipped ticks or 3/1 cadence at half rate. */
    for (int fps = 120; fps >= 60; fps /= 2) {
        const int64_t epoch = clock_ns + 100 * ms;
        g_fps_limit = fps;
        g_scene_due_ns = 0;
        for (int i = 0; i < 240; i++) {
            int64_t frame = epoch + i * 8333333LL;
            clock_ns = frame + (i % 7 == 0 ? 5 * ms : ms / 2);
            g_dirty = 1;
            r0 = renders;
            on_vsync(frame);
            assert(renders - r0 == (i % (120 / fps) == 0));
            if (renders != r0)
                g_scene_due_ns = scene_next_due(scene_clock, g_scene_due_ns, fps);
        }
    }

    /* Do not phase-lock to a bad or stale tick, or pace an unrelated output. */
    g_scene_due_ns = 0;
    for (int mode = 0; mode < 8; mode++) {
        g_dirty = 1;
        clock_ns += 16 * ms;
        int64_t stamp = clock_ns - 2 * ms;
        if (mode == 0) stamp = 0;
        if (mode == 1) stamp = clock_ns + ms;
        if (mode == 2) stamp = clock_ns - 9 * ms;
        g_zero_copy = mode == 3;
        atomic_store(&g_stream_on, mode == 4);
        framegen = mode == 5;
        g_fps_limit = mode == 6 ? 0 : 60;
        g_release_unpaced = mode == 7;
        on_vsync(stamp);
        assert(scene_clock == clock_ns);
    }
    g_bfi = g_bfi_running = cardboard = framegen = g_stream_on = g_dirty = 0;
    g_release_unpaced = g_render_on_commit = 1;
    retry_pending = 1;
    idle_ticks = 0;
    tick(clock_ns + refresh);
    assert(!idle_ticks);
    retry_pending = 0;
    tick(clock_ns + refresh);
    assert(idle_ticks == 1);
    parked = 1;
    r0 = renders;
    arrive(500 * ms);
    assert(!parked && idle_func);
    run_idle();
    assert(renders == r0 + 1);

    /* a limit the ticks already hold to keeps drawing on arrival and holds no scene, though releases stay paced */
    g_release_unpaced = 0;
    for (int rate = 0; rate < 4; rate++) {
        const int tick_mhz[] = { 60000, 59940, 30000, 60000 };
        const int limit[] = { 60, 60, 30, 90 };
        g_fps_limit = limit[rate];
        g_tick_mhz = tick_mhz[rate];
        g_scene_due_ns = clock_ns + 1000 * ms;
        tick(clock_ns + 16 * ms);
        r0 = renders;
        arrive(2 * ms);
        run_idle();
        assert(renders == r0 + 1);
        arrive(1 * ms);
        g_tick_held = 0;
        g_hold_missed_ns = clock_ns + 16 * ms;
        tick(clock_ns + 16 * ms);
        assert(renders == r0 + 2);
    }

    /* scenes drawn faster than such a limit leave no deadline behind for a lower one to wait for */
    g_fps_limit = 60;
    g_tick_mhz = 60000;
    for (int i = 0; i < 600; i++) scene_set_due(clock_ns += 8 * ms);
    g_fps_limit = 30;
    g_dirty = 1;
    r0 = renders;
    tick(clock_ns + 16 * ms);
    assert(renders == r0 + 1);
    scene_set_due(clock_ns);
    assert(g_scene_due_ns > clock_ns && g_scene_due_ns <= clock_ns + 34 * ms);

    /* a limit below the tick rate, an unknown tick rate, streaming and frame generation pace on the tick as before */
    for (int c = 0; c < 6; c++) {
        g_fps_limit = c == 0 ? 60 : c == 1 ? 30 : c == 2 ? 58 : 60;
        g_tick_mhz = c == 0 ? 120000 : c == 3 ? 0 : 60000;
        atomic_store(&g_stream_on, c == 4);
        framegen = c == 5;
        tick(clock_ns + 16 * ms);
        g_scene_due_ns = clock_ns + 1000 * ms;
        const int idles_before = idles_added;
        r0 = renders;
        arrive(2 * ms);
        assert(idles_added == idles_before);
        tick(clock_ns + 16 * ms);
        assert(renders == r0 && g_dirty);
        g_scene_due_ns = 0;
        tick(clock_ns + 16 * ms);
        assert(renders == r0 + 1);
    }
    atomic_store(&g_stream_on, 0);
    framegen = 0;
    g_fps_limit = 0;
    g_tick_mhz = 0;
    g_release_unpaced = 1;
    puts("PASS");
    return 0;
}
'''


@unittest.skipUnless(sys.platform.startswith('linux'), 'needs a Linux host compiler')
class RenderOnCommitTest(unittest.TestCase):
    def test_a_new_frame_is_drawn_on_arrival_at_most_once_per_refresh(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            self.skipTest('A host C compiler is required')
        source = SOURCE.read_text()
        render = extract_function(source, 'render_scene')
        self.assertIn('g_rendered_tick_ns = g_tick_vsync_ns;', render)
        self.assertIn('g_tick_held = 0;', render)
        functions = ('nominal_refresh_ns', 'scene_held_for_limit', 'limit_left_to_ticks', 'scene_set_due', 'commit_renders_on', 'tick_takes_scene', 'render_on_commit', 'schedule_render', 'scene_waits_for_game', 'on_commit_idle',
                     'bfi_blocked', 'bfi_update', 'bfi_tick', 'on_vsync')
        self.assertIn('scene_set_due(scene_clock_ns);', render)
        harness = PREAMBLE + extract_timer(source, 'scene_next_due') + '\n'
        harness += '\n'.join(extract_function(source, name) for name in functions) + CHECKS
        with tempfile.TemporaryDirectory(prefix='droiddeck-render-on-commit-') as folder:
            path = Path(folder)
            (path / 'commit.c').write_text(harness)
            binary = path / 'commit-test'
            build = subprocess.run([compiler, '-std=c11', '-Wall', '-Wextra', '-Werror',
                                    '-Wno-unused-parameter', '-Wno-unused-function', '-O2',
                                    str(path / 'commit.c'), '-o', str(binary)], capture_output=True, text=True)
            self.assertEqual(0, build.returncode, build.stderr)
            result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual('PASS', result.stdout.strip())


if __name__ == '__main__':
    unittest.main()
