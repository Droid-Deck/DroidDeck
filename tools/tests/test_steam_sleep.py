#!/usr/bin/env python3
"""The memory monitor holds Steam's web helpers only while a game is in front, and wakes them when it is not."""
import os
import subprocess
import tempfile
import unittest

SESSION = os.path.join(os.path.dirname(__file__), '..', 'linuxfs', 'overlay', 'usr', 'local', 'bin', 'droiddeck-session')

STUBS = r'''
step() { :; }
nap() { :; }
dd_game_focused() { [ "$FRONT" = 1 ]; }
pgrep() { echo 101 102; }
df() { printf 'header\n- - - %s\n' "${FREE:-9000000}"; }
kill() { case $1 in -0) return "$GONE" ;; *) echo "$*" >> "$DIR/signals" ;; esac; }
tr() { case $(command cat) in *) echo "--type=$TYPE" ;; esac; }
DD_STEAM_SLEEP=1 DD_STEAM_CLIENT_ARCH= DD_STEAM_SLEEP_AFTER=0 FRONT=1 GONE=0 TYPE=renderer
_dd_game=1 _dd_focus=0 _dd_reaper=7 _dd_store_pid= _dd_slept= _dd_sleep_from=
'''


def functions():
    with open(SESSION, encoding='utf-8') as f:
        text = f.read()
    start = text.index('        dd_steam_wake() {')
    return text[start:text.index('        dd_game_focused() {', start)]


class SteamSleepTest(unittest.TestCase):
    def run_shell(self, script):
        with tempfile.TemporaryDirectory() as tmp:
            body = functions().replace('/tmp/.dd-zram', tmp + '/.dd-zram').replace('< "/proc/$_p/cmdline"', '< /dev/null')
            run = subprocess.run(['bash', '-c', 'DIR=%s\n%s\n%s\n%s' % (tmp, STUBS, body, script)],
                                 capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stderr)
            return run.stdout.split()

    def test_holds_both_and_wakes_once_when_the_game_leaves_the_front(self):
        out = self.run_shell('''
dd_steam_sleep
cat "$DIR/.dd-zram.hold.101" "$DIR/.dd-zram.hold.102" "$DIR/signals"
FRONT=0
dd_steam_sleep
cat "$DIR/.dd-zram.resume"
dd_steam_sleep
ls "$DIR" | grep -c hold || :
''')
        self.assertEqual(out, ['4', '0', '4', '0', '-URG', '101', '102', '1', '0'])

    def test_stays_awake_while_the_app_shows_steam_beside_the_game(self):
        out = self.run_shell('''
: > "$DIR/.dd-zram.awake"; dd_steam_sleep
ls "$DIR" | grep -c asleep || :
rm "$DIR/.dd-zram.awake"; dd_steam_sleep
: > "$DIR/.dd-zram.awake"; dd_steam_sleep
ls "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0', '0'])

    def test_leaves_the_helpers_in_memory_when_storage_is_nearly_full(self):
        out = self.run_shell('''
FREE=900000; dd_steam_sleep
ls "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0'])

    def test_stays_out_of_the_way_without_the_setting_or_the_game(self):
        out = self.run_shell('''
DD_STEAM_SLEEP=0; dd_steam_sleep
DD_STEAM_SLEEP=1 FRONT=0; dd_steam_sleep
FRONT=1 _dd_focus=1; dd_steam_sleep
_dd_focus=0; : > "$DIR/.dd-zram.hold"; dd_steam_sleep
ls "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0'])


if __name__ == '__main__':
    unittest.main()
