from pathlib import Path
import os
import runpy
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import time
import unittest


BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'
MODULE = runpy.run_path(str(BIN / 'droiddeck-pace-cores'))
Frames = MODULE['Frames']
Parker = MODULE['Parker']
Governor = MODULE['Governor']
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
        self.proc = root / 'proc'
        self.start(1000)
        self.cores = FakeCores(self.TIDS)
        self.feed = FeedWriter(root / 'frames')
        self.feed.focus(self.PID)
        self.now = 0.0
        self.governor = Governor(Frames(root / 'frames'), Parker(EFFICIENT, root / 'proc', self.cores),
                                 clock=lambda: self.now)
        self.governor.tick()

    def start(self, ticks):
        (self.proc / str(self.PID) / 'stat').write_text(f'{self.PID} (a (game) x.exe) S {"0 " * 18}{ticks} 0 0')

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
        self.run_for(110, VBLANK)
        self.assertIsNone(self.governor.parker.pid)
        self.run_for(20, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def fail(self):
        self.assertEqual(self.governor.parker.pid, self.PID)
        self.run_for(0.5, 2 * VBLANK)
        self.assertIsNone(self.governor.parker.pid)

    def test_a_game_that_keeps_failing_at_once_is_left_alone(self):
        self.run_for(4, VBLANK)
        self.fail()
        self.run_for(125, VBLANK)
        self.fail()
        self.run_for(590, VBLANK)
        self.assertIsNone(self.governor.parker.pid)
        self.run_for(15, VBLANK)
        self.fail()
        self.run_for(7200, VBLANK)
        self.assertIsNone(self.governor.parker.pid)

    def test_a_long_hold_clears_the_quick_failures(self):
        self.run_for(4, VBLANK)
        self.fail()
        self.run_for(200, VBLANK)
        self.fail()
        self.run_for(35, VBLANK)
        self.fail()
        self.run_for(125, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_a_long_hold_that_steam_ends_clears_them_too(self):
        self.run_for(4, VBLANK)
        self.fail()
        self.run_for(125, VBLANK)
        self.fail()
        self.run_for(700, VBLANK)
        self.feed.focus(self.PID, steam=True)
        self.now += 0.5
        self.governor.tick()
        self.feed.focus(self.PID)
        self.run_for(4, VBLANK)
        self.fail()
        self.run_for(125, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_a_game_that_stops_presenting_has_not_failed(self):
        for wait in (30, 60, 120, 240):
            self.run_for(wait + 4, VBLANK)
            self.assertEqual(self.governor.parker.pid, self.PID)
            for _ in range(4):
                self.now += 0.5
                self.governor.tick()
            self.assertIsNone(self.governor.parker.pid)
        self.run_for(490, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_a_new_game_with_the_same_pid_starts_afresh(self):
        self.run_for(4, VBLANK)
        self.fail()
        self.run_for(125, VBLANK)
        self.fail()
        self.run_for(605, VBLANK)
        self.fail()
        self.run_for(700, VBLANK)
        self.assertIsNone(self.governor.parker.pid)
        self.start(2000)
        self.run_for(4, VBLANK)
        self.assertEqual(self.governor.parker.pid, self.PID)

    def test_the_memory_of_a_game_that_exited_is_dropped(self):
        self.run_for(4, VBLANK)
        self.fail()
        shutil.rmtree(self.proc / str(self.PID))
        self.feed.focus(self.PID, steam=True)
        self.governor.tick()
        self.assertFalse(self.governor.blocked or self.governor.quick)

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


class Ticker:

    def __init__(self, clock, ticks, stop_at=None, fail_at=None):
        self.clock, self.ticks, self.stop_at, self.fail_at = clock, ticks, stop_at, fail_at
        self.closed = 0

    def tick(self):
        self.ticks.append(self.clock[0])
        if len(self.ticks) == self.fail_at:
            raise RuntimeError('broken governor')
        if len(self.ticks) == self.stop_at:
            signal.getsignal(signal.SIGTERM)(signal.SIGTERM, None)

    def close(self):
        self.closed += 1


class RunTest(unittest.TestCase):

    def setUp(self):
        for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
            self.addCleanup(signal.signal, sig, signal.getsignal(sig))
        self.now = [0.0]

    def run_both(self, first, second):
        def sleep(seconds):
            self.now[0] += seconds
        MODULE['run']([(first, 0.5), (second, 2.0)], clock=lambda: self.now[0], sleep=sleep)

    def test_each_governor_keeps_its_own_rate_and_both_are_closed_on_sigterm(self):
        fast, slow = [], []
        first = Ticker(self.now, fast, stop_at=10)
        second = Ticker(self.now, slow)
        with self.assertRaises(SystemExit) as exit:
            self.run_both(first, second)
        self.assertEqual(exit.exception.code, 0)
        self.assertEqual(fast, [0.5 * i for i in range(10)])
        self.assertEqual(slow, [0.0, 2.0, 4.0])
        self.assertEqual((first.closed, second.closed), (1, 1))

    def test_a_failing_governor_is_closed_and_the_other_goes_on(self):
        fast, slow = [], []
        first = Ticker(self.now, fast, fail_at=2)
        second = Ticker(self.now, slow, stop_at=3)
        with self.assertRaises(SystemExit):
            self.run_both(first, second)
        self.assertEqual(len(fast), 2)
        self.assertEqual(slow, [0.0, 2.0, 4.0])
        self.assertEqual((first.closed, second.closed), (1, 1))


STUB = """
from pathlib import Path
POLL = 0.05


class Governor:
    def __init__(self, focus):
        self.focus = Path(focus)

    def tick(self):
        self.focus.with_name('ticked').touch()

    def close(self):
        self.focus.with_name('closed').touch()
"""


@unittest.skipUnless(os.name == 'posix' and Path('/proc/thread-self').exists(), 'requires Linux')
class CombinedProcessTest(unittest.TestCase):

    def test_the_launcher_governor_runs_inside_and_is_released_on_sigterm(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            shutil.copy(BIN / 'droiddeck-pace-cores', root)
            (root / 'droiddeck-launcher-cores').write_text(STUB)
            process = subprocess.Popen([sys.executable, str(root / 'droiddeck-pace-cores'), str(root / 'frames'),
                                        '--with-launcher-cores', str(root / 'focus.json')])
            self.addCleanup(process.kill)
            deadline = time.monotonic() + 10
            while not (root / 'ticked').exists():
                self.assertIsNone(process.poll())
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.05)
            process.terminate()
            self.assertEqual(process.wait(timeout=5), 0)
            self.assertTrue((root / 'closed').exists())


@unittest.skipUnless(os.name == 'posix' and shutil.which('bash'), 'requires bash')
class SessionStartTest(unittest.TestCase):

    def started(self, **env):
        session = (BIN / 'droiddeck-session').read_text()
        first = session.index('_dd_launcher_focus=\n')
        block = session[first:session.index('if [ "$steam_x64" = 0 ]; then', first)]
        starter = session.index('start_pace_cores() {\n')
        block = 'agent_host() { false; }\n' + session[starter:session.index('\n}\n', starter) + 3] + block
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in ('droiddeck-pace-cores', 'droiddeck-launcher-cores'):
                (root / name).write_text(f'#!/bin/sh\n{{ printf {name}; printf " [%s]" "$@"; echo; }} >> "{root}/calls"\n')
                (root / name).chmod(0o755)
            base = {'PATH': os.environ['PATH'], 'DD_LAUNCH_DIR': '/launch dir', 'DROIDDECK_HUD_FRAMES': '/hud'}
            subprocess.run(['bash', '-euc', block.replace('/usr/local/bin', str(root)) + 'wait\n'],
                           env={**base, **env}, check=True)
            calls = root / 'calls'
            return calls.read_text().splitlines() if calls.exists() else []

    def test_both_enabled_share_one_process(self):
        self.assertEqual(self.started(),
                         ['droiddeck-pace-cores [/hud] [--with-launcher-cores] [/launch dir/agent/focus.json]'])

    def test_each_can_run_alone_or_not_at_all(self):
        launcher = ['droiddeck-launcher-cores [/launch dir/agent/focus.json]']
        self.assertEqual(self.started(DD_PACE_CORES='0'), launcher)
        self.assertEqual(self.started(DROIDDECK_HUD_FRAMES=''), launcher)
        self.assertEqual(self.started(DD_LAUNCHER_CORES='0'), ['droiddeck-pace-cores [/hud]'])
        self.assertEqual(self.started(DD_STEAM_UI='desktop'), ['droiddeck-pace-cores [/hud]'])
        self.assertEqual(self.started(DD_DESKTOP='1'), [])


if __name__ == '__main__':
    unittest.main()
