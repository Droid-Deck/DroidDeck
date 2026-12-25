import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SESSION = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-session'


class MonitorGameScreenTest(unittest.TestCase):
    def call(self, size, sizes='1608x720 1720x720\n', marker='1\n', game_display=':1'):
        source = SESSION.read_text()
        start = source.index('dd_monitor_game_screen() {')
        end = source.index('\n}\n', start) + 3
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            log = root / 'xprop.log'
            width, _, height = size.partition('x')
            for name, body in (('xprop', 'printf "%s %s\\n" "$DISPLAY" "$*" >> "$XPROP_LOG"'),
                               ('xwininfo', f'[ "$DISPLAY" = :1 ] && printf "  Width: {width}\\n  Height: {height}\\n"')):
                (root / name).write_text(f'#!/bin/bash\n{body}\n')
                (root / name).chmod(0o755)
            if sizes is not None:
                (root / 'monitor-game-size').write_text(sizes)
            saved = root / 'Steam/userdata/1/config/droiddeck-game-resolution-initialized'
            saved.parent.mkdir(parents=True)
            saved.write_text(marker)
            env = dict(os.environ, XPROP_LOG=str(log), DD_LAUNCH_DIR=directory, DISPLAY=':0',
                       STEAM_GAME_DISPLAY_0=game_display, PATH=directory + os.pathsep + os.environ['PATH'])
            result = subprocess.run(['bash', '-c', source[start:end] + f'dd_monitor_game_screen "{root}/Steam"\n'],
                                    env=env, capture_output=True, text=True, timeout=5)
            self.assertEqual('', result.stderr)
            return log.read_text().splitlines() if log.exists() else []

    def set_to(self, size):
        return [f':0 -root -f GAMESCOPE_XWAYLAND_MODE_CONTROL 32c -set GAMESCOPE_XWAYLAND_MODE_CONTROL 1, {size.replace("x", ", ")}, 0']

    def test_the_default_game_size_gets_the_monitors_shape(self):
        self.assertEqual(self.set_to('1720x720'), self.call('1608x720'))

    def test_the_recorded_default_is_recognised_when_the_phone_now_gives_another(self):
        self.assertEqual(self.set_to('1720x720'), self.call('1280x720', marker='1280x720\n'))
        self.assertEqual(self.set_to('1720x720'), self.call('1280x720', sizes='- 1720x720\n', marker='1280x720\n'))

    def test_other_sizes_are_kept(self):
        for size in ('1920x1080', '1280x720', '1720x720'):
            with self.subTest(size):
                self.assertEqual([], self.call(size))

    def test_nothing_changes_without_a_monitor_or_a_game_display(self):
        for sizes in (None, '', '1608x720\n'):
            with self.subTest(sizes):
                self.assertEqual([], self.call('1608x720', sizes))
        for display in ('', ':0'):
            with self.subTest(display):
                self.assertEqual([], self.call('1608x720', game_display=display))


if __name__ == '__main__':
    unittest.main()
