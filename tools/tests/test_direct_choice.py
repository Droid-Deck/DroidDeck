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

/* 60 frames a second; every nth copy is slow (0: none). */
static void run(double seconds, int slow_every) {
    for (int i = 0; i < (int)(seconds * 60); i++) {
        now += 16666667;
        if (dd_direct_wanted(&c, now)) { directs++; continue; }
        const int slow = slow_every && ++copies % slow_every == 0;
        if (!slow_every) copies++;
        slow_copies += slow;
        turns += dd_direct_copied(&c, now, slow ? 12000000 : 700000);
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
    case 1: /* heavy: direct after the fourth slow copy, then two slow copies per try, ever more seldom */
        run(1, 1);
        assert(slow_copies == DD_COPY_SLOW_MAX && turns == 1);
        count_from_here();
        run(600, 1);
        assert(turns >= 6 && turns <= 10);
        assert(slow_copies == turns * DD_TRY_SLOW_MAX);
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
    case 4: /* a third of the copies wait: that is enough */
        run(5, 3);
        assert(turns >= 1 && directs > copies);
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


if __name__ == '__main__':
    unittest.main()
