"""When a frame that is still being drawn is asked for: sc_layer.c's own code, with fences that finish when told."""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from test_vk_pending_completion import function

ROOT = Path(__file__).resolve().parents[2]
LAYER = ROOT / 'app/src/main/cpp/waylandcomp/src/sc_layer.c'

HARNESS = r'''
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include <fcntl.h>
#define MS 1000000LL
#define FDS 64

static int64_t g_done[FDS];
static int g_open[FDS];
static int64_t g_clock;

static int64_t fence_signalled_ns(int fd) {
    assert(g_open[fd]);
    return g_done[fd] <= g_clock ? g_done[fd] : 0;
}
static int fence_signalled(int fd) { return fence_signalled_ns(fd) > 0; }
static int test_dup(int fd) {
    for (int i = 1; i < FDS; i++)
        if (!g_open[i]) { g_open[i] = 1; g_done[i] = g_done[fd]; return i; }
    assert(!"descriptors leak");
    return -1;
}
static int test_close(int fd) { assert(g_open[fd]); g_open[fd] = 0; return 0; }
#define fcntl(fd, cmd, arg) test_dup(fd)
#define close test_close

@CODE@

/* Hands a frame over at now that the GPU finishes took later; returns when it is expected. */
static int64_t hand_over(int64_t now, int64_t took) {
    const int fd = 0;
    g_clock = now;
    g_open[fd] = 1;
    g_done[fd] = now + took;
    return frame_ready_ns(fd, now);
}

static int still_open(void) {
    int n = 0;
    for (int i = 1; i < FDS; i++) n += g_open[i];
    return n;
}

int main(void) {
    const int64_t p = 16666667;
    int64_t now = 1000 * MS;

    /* Without a fence, or with one that is done, the frame counts as finished. */
    assert(frame_ready_ns(-1, now) == now);
    g_clock = now; g_open[0] = 1; g_done[0] = now - MS;
    assert(frame_ready_ns(0, now) == now);
    assert(still_open() == 0);

    /* The expected time follows how long frames take, and no descriptor is left behind. */
    for (int i = 0; i < 200; i++, now += 20 * MS) hand_over(now, 12 * MS);
    int64_t ready = hand_over(now, 12 * MS);
    assert(ready > now + 11 * MS && ready <= now + 12 * MS);
    for (int i = 0; i < 200; i++, now += 40 * MS) hand_over(now, 30 * MS);
    ready = hand_over(now, 30 * MS);
    assert(ready > now + 29 * MS && ready <= now + 30 * MS);
    assert(still_open() <= UNFINISHED_FRAMES);

    /* Fences that never finish do not pile up. */
    for (int i = 0; i < 50; i++) { now += 10 * MS; hand_over(now, 100000 * MS); }
    assert(still_open() == UNFINISHED_FRAMES);
    forget_unfinished();
    assert(still_open() == 0);

    /* A finished frame keeps its refresh; an unfinished one gets the first refresh after it is done. */
    assert(after_finish(now + 5 * MS, now, now, p) == now + 5 * MS);
    assert(after_finish(now + 5 * MS, now + 4 * MS, now, p) == now + 5 * MS);
    assert(after_finish(now + 5 * MS, now + 6 * MS, now, p) == now + 5 * MS + p);
    assert(after_finish(now + 5 * MS, now + 25 * MS, now, p) == now + 5 * MS + 2 * p);
    assert(after_finish(now, now + 100000 * MS, now, p) == now + 4 * p);
    return 0;
}
'''


@unittest.skipUnless(shutil.which('cc'), 'C compiler required')
class DirectFrameTimingTest(unittest.TestCase):
    def test_an_unfinished_frame_is_aimed_at_the_refresh_after_its_expected_finish(self):
        text = LAYER.read_text(encoding='utf-8')
        state = re.search(r'#define UNFINISHED_FRAMES.*?static int64_t g_finish_mean_ns;\n', text, re.S)
        self.assertIsNotNone(state)
        code = state.group(0) + function(text, 'frame_ready_ns') + function(text, 'forget_unfinished') + '\n' + function(text, 'after_finish')
        with tempfile.TemporaryDirectory() as tmp:
            source, binary = Path(tmp) / 'timing.c', Path(tmp) / 'timing'
            source.write_text(HARNESS.replace('@CODE@', code), encoding='utf-8')
            subprocess.run(['cc', '-std=gnu11', '-Wall', '-Wextra', '-Werror', '-UNDEBUG', str(source), '-o', str(binary)],
                           check=True)
            subprocess.run([str(binary)], check=True, timeout=10)


if __name__ == '__main__':
    unittest.main()
