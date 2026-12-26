"""Copies for a game whose copies are quick, its own buffers for one whose copies wait for the GPU."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src'

HARNESS = r'''
#include <assert.h>
#include <stdlib.h>
#include "direct_choice.h"

static struct dd_direct_choice c;
static int64_t now = 1000000000LL;
static int copies, directs, slow_copies, turns;

static double copy_fps = 60, direct_fps = 60;

/* Every nth copy is slow (0: none). */
static void run(double seconds, int slow_every) {
    for (const int64_t end = now + (int64_t)(seconds * 1e9); now < end;) {
        now += (int64_t)(1e9 / (c.direct ? direct_fps : copy_fps));
        if (dd_direct_wanted(&c, now)) { directs++; continue; }
        const int slow = slow_every && ++copies % slow_every == 0;
        if (!slow_every) copies++;
        slow_copies += slow;
        turns += dd_direct_copied(&c, now, slow ? 12000000 : 5000000);
    }
}

static void count_from_here(void) { copies = directs = slow_copies = turns = 0; }

int main(int argc, char **argv) {
    assert(argc == 2);
    switch (atoi(argv[1])) {
    case 0: /* light: always copied, also with a slow one now and then */
        run(60, 0);
        run(60, 6);
        assert(!directs && !turns);
        break;
    case 1: /* heavy: direct after a few slow copies, then fewer per try, ever more seldom */
        run(1, 1);
        assert(slow_copies == DD_COPY_SLOW_MAX && turns == 1);
        count_from_here();
        run(600, 1);
        assert(turns >= 6 && turns <= 10);
        assert(slow_copies <= turns * (DD_PACE_SKIP + DD_PACE_SEEN + 2));
        break;
    case 2: /* heavy, then light for good: back to copies at the next try */
        run(100, 1);
        run(130, 0);
        count_from_here();
        run(60, 0);
        assert(!directs);
        break;
    case 3: /* a long light stretch makes the tries frequent again */
        run(600, 1);
        run(200, 0);
        run(1, 1);
        assert(c.direct && c.gap_ns == DD_TRY_FIRST_NS);
        break;
    case 4: /* half of the copies wait: that is enough */
        run(5, 2);
        assert(turns >= 1 && directs > copies);
        break;
    case 5: /* slow copies, but the display holds the buffers: copies, and ever fewer tries */
        copy_fps = 55;
        direct_fps = 40;
        run(600, 1);
        assert(turns >= 4 && turns <= 10);
        assert(directs < copies / 40);
        break;
    case 6: /* direct frames win again later: they are found again and kept */
        copy_fps = 55;
        direct_fps = 40;
        run(100, 1);
        copy_fps = 35;
        direct_fps = 47;
        run(130, 1);
        count_from_here();
        run(300, 1);
        assert(directs > copies * 20);
        break;
    case 7: /* a pause is no slow frame */
        copy_fps = direct_fps = 30;
        run(0.8, 1);
        now += 1000000000LL;
        run(1, 1);
        assert(c.direct && turns == 1);
        break;
    }
    return 0;
}
'''


class DirectChoiceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc = shutil.which(os.environ.get('CC', 'cc'))
        if not cc:
            raise unittest.SkipTest('C compiler required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-direct-choice-')
        cls.addClassCleanup(cls.tmp.cleanup)
        probe = Path(cls.tmp.name) / 'probe.c'
        probe.write_text(HARNESS)
        cls.binary = probe.with_suffix('')
        built = subprocess.run([cc, '-std=c11', '-Wall', '-Wextra', '-Werror', '-UNDEBUG', '-I', str(SOURCE), str(probe),
                                '-o', str(cls.binary)], capture_output=True, text=True)
        if built.returncode:
            raise AssertionError(built.stdout + built.stderr)

    def case_passes(self, number):
        result = subprocess.run([str(self.binary), str(number)], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_a_light_game_is_always_copied(self):
        self.case_passes(0)

    def test_a_heavy_game_shows_its_own_buffers_and_is_tried_ever_more_seldom(self):
        self.case_passes(1)

    def test_a_game_that_became_light_goes_back_to_copies(self):
        self.case_passes(2)

    def test_a_long_light_stretch_makes_the_tries_frequent_again(self):
        self.case_passes(3)

    def test_copies_that_wait_now_and_then_are_enough(self):
        self.case_passes(4)

    def test_direct_frames_that_are_the_slower_way_are_left(self):
        self.case_passes(5)

    def test_direct_frames_are_found_again_once_they_are_faster(self):
        self.case_passes(6)

    def test_a_pause_is_not_counted_as_a_slow_frame(self):
        self.case_passes(7)


if __name__ == '__main__':
    unittest.main()
