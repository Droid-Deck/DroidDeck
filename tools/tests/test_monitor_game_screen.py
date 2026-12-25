import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SESSION = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-session'


class MonitorGameScreenTest(unittest.TestCase):
    def call(self, value, sizes='1608x720 1720x720\n'):
        source = SESSION.read_text()
        start = source.index('dd_monitor_game_screen() {')
        end = source.index('\n}\n', start) + 3
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'xprop.log'
            fake = Path(directory) / 'xprop'
            fake.write_text('#!/bin/bash\nprintf "%s\\n" "$*" >> "$XPROP_LOG"\n')
            fake.chmod(0o755)
            if sizes is not None:
                (Path(directory) / 'monitor-game-size').write_text(sizes)
            env = dict(os.environ, XPROP_LOG=str(log), DD_LAUNCH_DIR=directory,
                       PATH=directory + os.pathsep + os.environ['PATH'])
            result = subprocess.run(['bash', '-c', source[start:end] + f'dd_monitor_game_screen "{value}"\n'],
                                    env=env, capture_output=True, text=True, timeout=5)
            self.assertEqual('', result.stderr)
            return result.returncode, log.read_text().splitlines() if log.exists() else []

    def test_the_default_game_size_gets_the_monitors_shape(self):
        status, written = self.call('1, 1608, 720, 0')
        self.assertEqual(0, status)
        self.assertEqual(['-root -f GAMESCOPE_XWAYLAND_MODE_CONTROL 32c -set GAMESCOPE_XWAYLAND_MODE_CONTROL 1, 1720, 720, 0'], written)

    def test_other_sizes_and_steams_own_screen_are_kept(self):
        for value in ('1, 1920, 1080, 0', '1, 1720, 720, 0', '0, 1608, 720, 0', ''):
            with self.subTest(value):
                status, written = self.call(value)
                self.assertNotEqual(0, status)
                self.assertEqual([], written)

    def test_nothing_changes_without_a_monitor(self):
        for sizes in (None, '', '1608x720\n'):
            with self.subTest(sizes):
                status, written = self.call('1, 1608, 720, 0', sizes)
                self.assertNotEqual(0, status)
                self.assertEqual([], written)


if __name__ == '__main__':
    unittest.main()
