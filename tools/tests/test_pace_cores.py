from pathlib import Path
import runpy
import struct
import tempfile
import unittest


BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'
MODULE = runpy.run_path(str(BIN / 'droiddeck-pace-cores'))
Frames = MODULE['Frames']
Parker = MODULE['Parker']
Governor = MODULE['Governor']
uneven = MODULE['uneven']
efficient_cores = MODULE['efficient_cores']
paced_interval = MODULE['paced_interval']

ALL = set(range(8))
EFFICIENT = set(range(6))
VBLANK = 1e9 / 60
CAPACITY = 1024


class FakeCores:

    def __init__(self, tids):
        self.state = {tid: set(ALL) for tid in tids}

    def get(self, tid):
        if tid not in self.state:
            raise ProcessLookupError(tid)
        return set(self.state[tid])

    def set(self, tid, cpus):
        if tid not in self.state:
            raise ProcessLookupError(tid)
        self.state[tid] = set(cpus)


class FeedWriter:

    def __init__(self, path):
        self.path = path
        self.count = 0
        self.data = bytearray(128 + CAPACITY * 16)
        struct.pack_into('<IIII', self.data, 0, 0x46484444, 1, CAPACITY, 0)

    def focus(self, pid, steam=False):
        struct.pack_into('<I', self.data, 12, pid)
        struct.pack_into('<IIII', self.data, 28, 1920, 1080, 60000, 1 if steam else 0)
        self.flush()

    def frames(self, *intervals):
        for value in intervals:
            struct.pack_into('<QQ', self.data, 128 + (self.count % CAPACITY) * 16, int(value), 0)
            self.count += 1
        struct.pack_into('<Q', self.data, 16, self.count)
        self.flush()

    def flush(self):
        self.path.write_bytes(bytes(self.data))


class PacedIntervalTest(unittest.TestCase):
    def test_a_steady_cap_at_30_fps_or_more_is_paced(self):
        self.assertAlmostEqual(paced_interval([VBLANK] * 60), VBLANK)
        self.assertAlmostEqual(paced_interval([1e9 / 30] * 30), 1e9 / 30)
        jitter = [1e9 / 60 * (1 + 0.03 * (-1) ** i) for i in range(60)]
        self.assertIsNotNone(paced_interval(jitter))

    def test_under_30_fps_is_not(self):
        self.assertIsNone(paced_interval([1e9 / 24] * 24))
        self.assertIsNone(paced_interval([1e9 / 15] * 15))

    def test_a_spread_or_missed_frames_are_not(self):
        self.assertIsNone(paced_interval([VBLANK] * 50 + [2 * VBLANK] * 10))
        self.assertIsNone(paced_interval([VBLANK * (0.8 + 0.4 * (i % 5) / 4) for i in range(60)]))
        self.assertIsNone(paced_interval([]))


class UnevenTest(unittest.TestCase):
    def test_uniform_intervals_are_even_at_any_speed(self):
        self.assertFalse(uneven([VBLANK * 0.7] * 60, 2))
        self.assertFalse(uneven([VBLANK] * 60, 2))

    def test_alternating_intervals_are_uneven(self):
        self.assertTrue(uneven([VBLANK * (0.7 if i % 2 else 1.3) for i in range(60)], 2))


class EfficientCoresTest(unittest.TestCase):
    def test_allowed_cores_uses_each_threads_assigned_mask(self):
        with tempfile.TemporaryDirectory() as temp:
            proc = Path(temp)
            for thread, mask in [("thread-self", "0-7"), ("42", "0-4,6-7")]:
                (proc / thread).mkdir()
                (proc / thread / "status").write_bytes(b"Name:\t\xff\nCpus_allowed_list:\t" + mask.encode() + b"\n")
            self.assertEqual(MODULE["allowed_cores"](0, proc), ALL)
            self.assertEqual(MODULE["allowed_cores"](42, proc), ALL - {5})
            with self.assertRaises(OSError):
                MODULE["allowed_cores"](43, proc)

    def test_everything_below_the_top_capacity(self):
        with tempfile.TemporaryDirectory() as temp:
            cpu = Path(temp)
            (cpu / 'online').write_text('0-7\n')
            for core in ALL:
                (cpu / f'cpu{core}').mkdir()
                (cpu / f'cpu{core}/cpu_capacity').write_text('1024\n' if core >= 6 else '792\n')
            self.assertEqual(efficient_cores(cpu, set(ALL)), EFFICIENT)
            self.assertEqual(efficient_cores(cpu, {6, 7}), set())

    def test_one_tier_has_none(self):
        with tempfile.TemporaryDirectory() as temp:
            cpu = Path(temp)
            (cpu / 'online').write_text('0-3\n')
            for core in range(4):
                (cpu / f'cpu{core}').mkdir()
                (cpu / f'cpu{core}/cpu_capacity').write_text('1024\n')
            self.assertEqual(efficient_cores(cpu, set(range(4))), set())


class GovernorTest(unittest.TestCase):
    PID = 400
    TIDS = (400, 401, 402)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        for tid in self.TIDS:
            (root / f'proc/{self.PID}/task/{tid}').mkdir(parents=True)
        self.cores = FakeCores(self.TIDS)
        self.feed = FeedWriter(root / 'frames')
        self.feed.focus(self.PID)
        self.now = 0.0
        self.governor = Governor(Frames(root / 'frames'), Parker(EFFICIENT, root / 'proc', self.cores),
                                 clock=lambda: self.now)
        self.governor.tick()

    def run_for(self, seconds, interval):
        for _ in range(int(seconds / 0.5)):
            self.now += 0.5
            self.feed.frames(*([interval] * int(0.5e9 / interval)))
            self.governor.tick()

    def test_parks_a_game_that_holds_its_pace(self):
        self.run_for(4, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.assertTrue(all(cpus == EFFICIENT for cpus in self.cores.state.values()))

    def test_load_increase_restores_cores_on_the_first_slow_poll(self):
        self.run_for(4, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.run_for(0.5, 1e9 / 50)
        self.assertIsNone(self.governor.parker.pid)
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))

    def test_one_late_frame_does_not_end_parking(self):
        self.run_for(4, VBLANK)
        self.now += 0.5
        self.feed.frames(2 * VBLANK, *([VBLANK] * 28))
        self.governor.tick()
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_releases_when_frames_fall_behind_and_backs_off(self):
        self.run_for(4, VBLANK)
        self.run_for(2, 2 * VBLANK)
        self.assertIsNone(self.governor.parker.pid)
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))
        self.run_for(10, VBLANK)
        self.assertIsNone(self.governor.parker.pid)
        self.run_for(30, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_uneven_frames_release_even_when_none_is_late(self):
        self.run_for(4, VBLANK)
        for _ in range(2):
            self.now += 0.5
            self.feed.frames(*[VBLANK * v for _ in range(10) for v in (0.7, 1.0, 1.3)])
            self.governor.tick()
        self.assertIsNone(self.governor.parker.pid)
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))

    def test_uneven_frames_after_a_speedup_release(self):
        self.run_for(4, 2 * VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        for _ in range(8):
            self.now += 0.5
            self.feed.frames(*[VBLANK * v for _ in range(10) for v in (0.6, 0.8, 0.4)])
            self.governor.tick()
        self.assertIsNone(self.governor.parker.pid)

    def test_steady_speedup_keeps_the_game_parked(self):
        self.run_for(4, 2 * VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.run_for(3, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.assertTrue(all(cpus == EFFICIENT for cpus in self.cores.state.values()))

    def test_mixed_speedup_poll_keeps_the_game_parked(self):
        self.run_for(4, 2 * VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.now += 0.5
        self.feed.frames(*([VBLANK] * 16 + [2 * VBLANK] * 14))
        self.governor.tick()
        self.now += 0.5
        self.feed.frames(*([VBLANK] * 30))
        self.governor.tick()
        self.run_for(3, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.assertTrue(all(cpus == EFFICIENT for cpus in self.cores.state.values()))

    def test_slower_majority_speedup_poll_keeps_the_game_parked(self):
        self.run_for(4, 2 * VBLANK)
        self.now += 0.5
        self.feed.frames(*([2 * VBLANK] * 11 + [VBLANK] * 8))
        self.governor.tick()
        self.now += 0.5
        self.feed.frames(*([VBLANK] * 30))
        self.governor.tick()
        self.run_for(3, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_late_frames_in_a_speedup_poll_release(self):
        self.run_for(4, 2 * VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.now += 0.5
        self.feed.frames(*([0.6 * VBLANK] * 28 + [3.3 * VBLANK] * 4))
        self.governor.tick()
        self.assertIsNone(self.governor.parker.pid)

    def test_late_burst_right_after_an_accepted_speedup_releases(self):
        self.run_for(5, 2 * VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.now += 0.5
        self.feed.frames(*([VBLANK] * 30))
        self.governor.tick()
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.now += 0.5
        self.feed.frames(*([VBLANK] * 20 + [3.3 * VBLANK] * 10))
        self.governor.tick()
        self.assertIsNone(self.governor.parker.pid)

    def test_alternating_faster_batches_release(self):
        self.run_for(4, 2 * VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        for _ in range(8):
            self.now += 0.5
            self.feed.frames(*([VBLANK] * 30))
            self.governor.tick()
            self.now += 0.5
            self.feed.frames(*([VBLANK * 1.5] * 20))
            self.governor.tick()
        self.assertIsNone(self.governor.parker.pid)
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))

    def test_faster_poll_needs_a_wide_rolling_spread_to_release(self):
        self.run_for(4, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.now += 0.5
        self.feed.frames(*([0.8 * VBLANK] * 4 + [VBLANK] * 26))
        self.governor.tick()
        self.now += 0.5
        self.feed.frames(*([0.7 * VBLANK] * 4 + [0.9 * VBLANK] * 29))
        self.governor.tick()
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.assertTrue(all(cpus == EFFICIENT for cpus in self.cores.state.values()))

    def test_struggling_game_stays_on_every_core(self):
        for step in range(20):
            self.now += 0.5
            self.feed.frames(*([VBLANK, 2 * VBLANK] * 10))
            self.governor.tick()
        self.assertIsNone(self.governor.parker.pid)
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))

    def test_steam_in_front_releases_without_backoff(self):
        self.run_for(4, VBLANK)
        self.feed.focus(self.PID, steam=True)
        self.now += 0.5
        self.governor.tick()
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))
        self.feed.focus(self.PID)
        self.run_for(4, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_a_mask_the_game_set_itself_is_kept(self):
        self.run_for(4, VBLANK)
        self.cores.state[401] = {7}
        self.run_for(2, 2 * VBLANK)
        self.assertEqual(self.cores.state[401], {7})
        self.assertEqual(self.cores.state[400], ALL)

    def idle_for(self, seconds):
        for _ in range(int(seconds / 0.5)):
            self.now += 0.5
            self.governor.tick()

    def test_thread_born_parked_is_restored(self):
        self.run_for(4, VBLANK)
        (self.governor.parker.proc / f'{self.PID}/task/403').mkdir()
        self.cores.state[403] = set(EFFICIENT)
        self.run_for(1, VBLANK)
        self.run_for(2, 2 * VBLANK)
        self.assertEqual(self.cores.state[403], ALL)

    def test_a_thread_already_on_efficient_cores_keeps_its_mask(self):
        self.cores.state[402] = set(EFFICIENT)
        self.run_for(4, VBLANK)
        self.run_for(1, VBLANK)
        self.run_for(2, 2 * VBLANK)
        self.assertEqual(self.cores.state[402], EFFICIENT)
        self.assertEqual(self.cores.state[400], ALL)

    def test_a_child_of_a_game_pinned_thread_keeps_its_mask(self):
        self.cores.state[402] = set(EFFICIENT)
        self.run_for(4, VBLANK)
        (self.governor.parker.proc / f'{self.PID}/task/404').mkdir()
        self.cores.state[404] = set(EFFICIENT)
        self.run_for(1, VBLANK)
        self.run_for(2, 2 * VBLANK)
        self.assertEqual(self.cores.state[404], EFFICIENT)
        self.assertEqual(self.cores.state[400], ALL)

    def test_a_child_of_a_game_pinned_thread_that_exited_keeps_its_mask(self):
        self.cores.state[402] = set(EFFICIENT)
        self.run_for(4, VBLANK)
        (self.governor.parker.proc / f'{self.PID}/task/402').rmdir()
        del self.cores.state[402]
        (self.governor.parker.proc / f'{self.PID}/task/404').mkdir()
        self.cores.state[404] = set(EFFICIENT)
        self.run_for(1, VBLANK)
        self.run_for(2, 2 * VBLANK)
        self.assertEqual(self.cores.state[404], EFFICIENT)
        self.assertEqual(self.cores.state[400], ALL)

    def test_born_parked_thread_gets_every_original_it_could_have_had(self):
        for tid in self.TIDS:
            self.cores.state[tid] = EFFICIENT | {6}
        self.cores.state[402] = EFFICIENT | {7}
        self.run_for(4, VBLANK)
        (self.governor.parker.proc / f'{self.PID}/task/404').mkdir()
        self.cores.state[404] = set(EFFICIENT)
        self.run_for(1, VBLANK)
        self.run_for(2, 2 * VBLANK)
        self.assertEqual(self.cores.state[404], ALL)
        self.assertEqual(self.cores.state[402], EFFICIENT | {7})

    def test_a_stalled_game_is_not_parked_on_old_frames(self):
        self.run_for(0.5, VBLANK)
        self.idle_for(3)
        self.assertIsNone(self.governor.parker.pid)
        self.run_for(2, VBLANK)
        self.assertIsNone(self.governor.parker.pid)

    def test_a_parked_game_that_stops_presenting_is_released(self):
        self.run_for(4, VBLANK)
        self.run_for(1, 1e9)
        self.idle_for(1)
        self.assertIsNone(self.governor.parker.pid)
        self.assertTrue(all(cpus == ALL for cpus in self.cores.state.values()))

    def test_threads_pinned_to_fast_cores_are_left_alone(self):
        self.cores.state[402] = {6, 7}
        self.run_for(4, VBLANK)
        self.assertEqual(self.cores.state[402], {6, 7})
        self.assertEqual(self.cores.state[400], EFFICIENT)


if __name__ == '__main__':
    unittest.main()
