"""Which game frames ask SurfaceFlinger for a time: sc_layer.c's own apply_present_time."""
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_vk_pending_completion import function

ROOT = Path(__file__).resolve().parents[2]
LAYER = ROOT / 'app/src/main/cpp/waylandcomp/src/sc_layer.c'

HARNESS = r'''
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>

typedef struct ASurfaceTransaction ASurfaceTransaction;
static int64_t asked;
static int asks;
static void ask(ASurfaceTransaction *tx, int64_t at) { (void)tx; asked = at; asks++; }
static struct { void (*setDesiredPresentTime)(ASurfaceTransaction *, int64_t); } api = {ask};

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER, g_timeline_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t g_planned_next_ns, g_cadence_target_ns, g_cadence_gap_ns = 20000000, g_cut_next_ns, g_game_applied_ns;
static const int64_t g_timeline_present_ns = 1016000000, g_timeline_deadline_ns = 1010000000, g_timeline_period_ns = 16000000;
static int g_timeline_late, g_group_index, g_group_frames = 1, g_group_cut, g_showing_queued;
static unsigned g_stat_aimed_later, g_stat_aimed_next, g_stat_aimed_even;
static int64_t now_ns(void) { return 1000000000; }
static int held;
static int64_t cadence_target(int64_t now, int64_t earliest, int64_t period) { (void)now; return earliest + held * period; }
static int64_t separate_present_target(int64_t target, int64_t period, int64_t gap, int ordinary) {
    (void)period; (void)gap; (void)ordinary;
    return target;
}

@CODE@

static int64_t since = 1000000000;
static int asks_for(int game, int unfinished) {
    asks = 0;
    g_game_applied_ns = now_ns() - since;
    apply_present_time(NULL, game, unfinished);
    return asks;
}

int main(void) {
    /* Finished frames and the other layers are aimed at a refresh. */
    assert(asks_for(1, 0) == 1 && asked == 1016000000 - 8000000);
    assert(asks_for(0, 0) == 1);
    /* An unfinished game frame goes into SurfaceFlinger's own queue. */
    assert(asks_for(1, 1) == 0);
    assert(g_stat_aimed_next + g_stat_aimed_later == 2);
    /* A game that shows a frame every second refresh keeps its even step. One that shows every refresh does not wait. */
    held = 1;
    assert(asks_for(1, 1) == 0 && g_stat_aimed_even == 0);
    g_cadence_gap_ns = 33000000;
    assert(asks_for(1, 1) == 1 && asked == 1032000000 - 8000000 && g_stat_aimed_even == 1);
    held = 0;
    assert(asks_for(1, 1) == 0);
    /* A slow game's frame close behind the one before it waits its turn in that queue too, finished or not. */
    since = 20000000;
    assert(asks_for(1, 0) == 0 && asks_for(0, 0) == 1);
    since = 28000000;
    assert(asks_for(1, 0) == 1);
    g_cadence_gap_ns = 16000000;
    since = 12000000;
    assert(asks_for(1, 0) == 1);
    g_cadence_gap_ns = 33000000;
    /* Generated and queued frames keep their planned times. */
    g_planned_next_ns = 1048000000;
    assert(asks_for(1, 1) == 1 && asked == 1048000000 - 8000000);
    g_showing_queued = 1;
    assert(asks_for(1, 1) == 1);
    g_showing_queued = 0;
    g_group_frames = 2;
    assert(asks_for(1, 1) == 1);
    return 0;
}
'''


@unittest.skipUnless(shutil.which('cc'), 'C compiler required')
class DirectFrameTimingTest(unittest.TestCase):
    def test_only_an_unfinished_game_frame_is_left_to_the_display_queue(self):
        code = function(LAYER.read_text(encoding='utf-8'), 'apply_present_time')
        with tempfile.TemporaryDirectory() as tmp:
            source, binary = Path(tmp) / 'timing.c', Path(tmp) / 'timing'
            source.write_text(HARNESS.replace('@CODE@', code), encoding='utf-8')
            subprocess.run(['cc', '-std=gnu11', '-Wall', '-Wextra', '-Werror', '-UNDEBUG', str(source), '-o', str(binary),
                            '-lpthread'], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)


if __name__ == '__main__':
    unittest.main()
