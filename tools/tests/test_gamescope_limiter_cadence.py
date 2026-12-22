from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "tools/gamescope/patches/0138-limiter-even-cadence.patch"


def added_source():
    return "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("+") and not line.startswith("+++"))


def block(text, start):
    begin = text.index(start)
    return text[begin:text.index("\n}", begin) + 3]


PREAMBLE = r'''
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <vector>
'''

MAIN = r'''
struct Run {
    std::vector<int> gaps;
    int frames = 0;
};

static Run run(int hz, int fps, int vblanks, uint64_t latency, uint64_t period = 0) {
    const uint64_t cycle = 1000000000ull / hz;
    const uint64_t limited = cycle * hz / fps;
    const uint64_t step = period ? period : cycle;
    uint64_t target = 0, latched = 0;
    int last = -1;
    Run r;
    for (int i = 0; i < vblanks; i++) {
        const uint64_t now = (1000ull + i) * step;
        if (limiter_holds_vblank(target, latched, now, limited, cycle)) continue;
        latched = now + latency;
        target = limiter_latch_target(target, latched, limited, cycle);
        if (last >= 0) r.gaps.push_back(i - last);
        last = i;
        r.frames++;
    }
    return r;
}

static void check(int hz, int fps, uint64_t latency) {
    const int vblanks = hz * 20;
    const Run r = run(hz, fps, vblanks, latency);
    const int low = hz / fps;
    const int high = (hz + fps - 1) / fps;
    for (int gap : r.gaps) {
        if (gap != low && gap != high) {
            std::printf("%d Hz at %d fps: a frame was held for %d refreshes\n", hz, fps, gap);
            assert(false);
        }
    }
    const int expected = fps * 20;
    if (r.frames < expected - 1 || r.frames > expected + 1) {
        std::printf("%d Hz at %d fps: %d frames, expected %d\n", hz, fps, r.frames, expected);
        assert(false);
    }
}

static void check_drift(int hz, int fps, uint64_t period) {
    const Run r = run(hz, fps, hz * 60, 0, period);
    const double expected_frames = hz * 60 * period / 1e9 * fps;
    assert(r.frames >= expected_frames * 0.99 && r.frames <= expected_frames * 1.01);
    if (hz % fps == 0) {
        const int expected = hz / fps;
        for (int gap : r.gaps) {
            if (gap != expected) {
                std::printf("%d Hz at %d fps with a real vblank period of %llu: a frame was held for %d refreshes, expected %d\n", hz, fps, (unsigned long long)period, gap, expected);
                assert(false);
            }
        }
    }
}

static void check_refresh_change() {
    uint64_t cycle = 1000000000ull / 90;
    uint64_t limited = cycle * 90 / 60;
    uint64_t now = 1000 * cycle, target = 0, latched = 0;
    const int switch_at = 91; // The 60 fps target is half a 90 Hz refresh ahead of the latch.
    for (int i = 0; i <= switch_at + 120; i++, now += cycle) {
        const bool held = limiter_holds_vblank(target, latched, now, limited, cycle);
        if (i > switch_at) assert(held == ((i - switch_at) % 2 == 1));
        if (!held) {
            latched = now;
            target = limiter_latch_target(target, latched, limited, cycle);
        }
        if (i == switch_at) {
            assert(!held && target > latched);
            cycle = 1000000000ull / 120;
            limited = cycle * 120 / 60;
        }
    }
}

int main() {
    const int rates[] = {60, 90, 120, 144, 165};
    const int limits[] = {24, 30, 36, 40, 45, 48, 50, 60, 72, 80, 90, 100, 120, 144};
    for (int hz : rates) {
        for (int fps : limits) {
            if (fps > hz) continue;
            check(hz, fps, 0);
            check(hz, fps, 1000000000ull / hz / 4);
        }
    }

    const Run even = run(60, 30, 600, 0);
    for (int gap : even.gaps) assert(gap == 2);
    const Run full = run(120, 120, 600, 0);
    for (int gap : full.gaps) assert(gap == 1);
    const Run two_of_three = run(60, 40, 600, 0);
    for (size_t i = 1; i < two_of_three.gaps.size(); i++) assert(two_of_three.gaps[i] != two_of_three.gaps[i - 1]);

    check_drift(120, 60, 8322340);
    check_drift(120, 60, 8344000);
    check_drift(120, 30, 8322340);
    check_drift(60, 30, 16644680);
    check_drift(144, 72, 6935000);
    check_drift(90, 60, 11100000);
    check_drift(165, 80, 6067000);
    check_refresh_change();

    const uint64_t cycle = 16666666, limited = cycle * 60 / 45;
    assert(limiter_latch_target(1000 * cycle, 1002 * cycle + 1, 2 * cycle, cycle) == 1002 * cycle + 1);
    assert(limiter_latch_target(1000 * cycle, 1500 * cycle, limited, cycle) == 1500 * cycle);
    assert(limiter_latch_target(1500 * cycle, 1000 * cycle, limited, cycle) == 1000 * cycle);
    assert(limiter_latch_target(1000 * cycle, 1001 * cycle, limited, cycle) == 1000 * cycle + limited);
    return 0;
}
'''


class GamescopeLimiterCadenceTest(unittest.TestCase):
    def test_a_limit_the_refresh_rate_does_not_divide_is_spread_evenly(self):
        compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            self.skipTest("no C++ compiler")
        added = added_source()
        source = PREAMBLE + block(added, "static uint64_t limiter_latch_target") + block(added, "static bool limiter_holds_vblank") + MAIN
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "limiter_cadence.cpp"
            exe = Path(tmp) / "limiter_cadence"
            src.write_text(source)
            subprocess.run([compiler, "-std=c++17", "-Wall", "-Werror", "-UNDEBUG", str(src), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)

    def test_the_limited_cycle_is_no_longer_a_whole_number_of_refreshes(self):
        added = added_source()
        self.assertIn("g_SteamCompMgrAppRefreshCycle * nRealRefreshHz / nTargetFPS", added)
        removed = "\n".join(line[1:] for line in PATCH.read_text().splitlines() if line.startswith("-") and not line.startswith("---"))
        self.assertIn("nVblankDivisor", removed)


if __name__ == "__main__":
    unittest.main()
