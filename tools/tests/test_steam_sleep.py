#!/usr/bin/env python3
"""The memory monitor holds Steam's web helpers only while a game is in front, and wakes them when it is not."""
import os
import subprocess
import tempfile
import unittest

SESSION = os.path.join(os.path.dirname(__file__), '..', 'linuxfs', 'overlay', 'usr', 'local', 'bin', 'droiddeck-session')

STUBS = r'''
set -u
step() { :; }
nap() { :; }
dd_game_focused() { [ "$FRONT" = 1 ]; }
pgrep() { echo 101 102; }
df() { printf 'header\n- - - %s\n' "${FREE:-9000000}"; }
kill() { case $1 in -0) return "$GONE" ;; *) echo "$*" >> "$DIR/signals" ;; esac; }
tr() { case $(command cat) in *) echo "--type=$TYPE" ;; esac; }
DD_STEAM_SLEEP=1 DD_STEAM_CLIENT_ARCH= DD_STEAM_SLEEP_AFTER=0 FRONT=1 GONE=0 TYPE=renderer
_dd_game=1 _dd_focus=0 _dd_reaper=7 _dd_store_pid= _dd_slept= _dd_sleep_from=0 _dd_quiet=0 _dd_held= _dd_held_at=0 _dd_slow=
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
cat "$DIR/.dd-zram.hold.s101" "$DIR/.dd-zram.hold.s102" "$DIR/signals"
FRONT=0
dd_steam_sleep
cat "$DIR/.dd-zram.resume"
ls -A "$DIR" | grep -c hold || :
: > "$DIR/.dd-zram.ack.s102"
dd_steam_sleep
ls -A "$DIR" | grep -c hold || :
echo 4096 > "$DIR/.dd-zram.ack.s102"
dd_steam_sleep
ls -A "$DIR" | grep -c hold || :
echo 0 > "$DIR/.dd-zram.restored.s102"
FRONT=0
dd_steam_sleep
ls -A "$DIR" | grep -c hold || :
''')
        self.assertEqual(out, ['4', '0', '4', '0', '-URG', '101', '102', '1', '2', '2', '2', '0'])

    def test_leaves_a_suspend_its_request_and_its_answers(self):
        out = self.run_shell('''
dd_steam_sleep
rm "$DIR/.dd-zram.asleep"
echo "0 1" > "$DIR/.dd-zram.hold.101"
echo 0 > "$DIR/.dd-zram.ack.101"
echo 0 > "$DIR/.dd-zram.ack.s102"
FRONT=0
dd_steam_sleep
ls -A "$DIR" | grep "hold" || :
ls -A "$DIR" | grep "ack" || :
''')
        self.assertEqual(out, ['.dd-zram.hold.101', '.dd-zram.ack.101'])

    def test_stays_awake_while_the_app_shows_steam_beside_the_game(self):
        out = self.run_shell('''
: > "$DIR/.dd-zram.awake"; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
rm "$DIR/.dd-zram.awake"; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
: > "$DIR/.dd-zram.awake"; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0', '1', '0'])

    def test_a_wake_while_the_helpers_are_being_asked_cancels_the_request(self):
        out = self.run_shell('''
echo 3 > "$DIR/.dd-zram.resume"
rm() { command rm "$@"; case $* in *ack.s102*) command rm -f "$DIR/.dd-zram.asleep" ;; esac; }
dd_steam_sleep
[ -e "$DIR/signals" ] && echo signalled || echo cancelled
''')
        self.assertEqual(out, ['cancelled'])

    def test_a_wake_right_after_the_marker_leaves_only_requests_that_are_out_of_date(self):
        out = self.run_shell('''
echo 3 > "$DIR/.dd-zram.resume"
echo() { builtin echo "$@"; case $1 in "101 102") command rm -f "$DIR/.dd-zram.asleep"; builtin echo 4 > "$DIR/.dd-zram.resume" ;; esac; }
dd_steam_sleep
[ -e "$DIR/signals" ] && echo signalled || echo cancelled
cat "$DIR/.dd-zram.hold.s101" "$DIR/.dd-zram.resume"
''')
        self.assertEqual(out, ['cancelled', '4', '3', '4'])

    def test_the_app_wanting_steam_while_the_helpers_are_being_asked_cancels_the_request(self):
        out = self.run_shell('''
rm() { command rm "$@"; case $* in *ack.s102*) : > "$DIR/.dd-zram.awake" ;; esac; }
dd_steam_sleep
[ -e "$DIR/signals" ] && echo signalled || echo cancelled
ls -A "$DIR" | grep -c asleep || :
cat "$DIR/.dd-zram.resume"
''')
        self.assertEqual(out, ['cancelled', '0', '1'])

    def test_leaves_the_helpers_in_memory_when_storage_is_nearly_full(self):
        out = self.run_shell('''
FREE=900000; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0'])

    def test_waits_for_the_helper_to_stop_the_messages_but_not_forever(self):
        out = self.run_shell('''
_dd_quiet=
dd_steam_sleep
dd_steam_sleep
ls -A "$DIR"
SECONDS=20
dd_steam_sleep
ls -A "$DIR" | grep -c hold || :
''')
        self.assertEqual(out, ['.dd-zram.quiet', '2'])

    def test_stays_awake_for_ten_minutes_when_too_much_arrives_for_them(self):
        out = self.run_shell('''
SECONDS=0
: > "$DIR/.dd-zram.loud"
dd_steam_sleep
SECONDS=590
dd_steam_sleep
ls -A "$DIR" | grep -cE "loud|quiet|asleep" || :
SECONDS=601
dd_steam_sleep
rm "$DIR/.dd-zram.quiet"
dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0', '1'])

    def test_by_default_leaves_them_in_memory_on_slow_storage(self):
        script = '''
DD_STEAM_SLEEP=%s SECONDS=100
dd_steam_sleep
: > "$DIR/.dd-zram.ack.s101"; : > "$DIR/.dd-zram.ack.s102"
SECONDS=109; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
%s
SECONDS=111; dd_steam_sleep
SECONDS=120; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
'''
        # 360 MB written in this many seconds
        done = ('echo 60000 > "$DIR/.dd-zram.ack.s101"; echo 300000 > "$DIR/.dd-zram.ack.s102"; '
                'touch -d @1000 "$DIR/.dd-zram.asleep" "$DIR/.dd-zram.ack.s101"; touch -d @%s "$DIR/.dd-zram.ack.s102"')
        self.assertEqual(self.run_shell(script % ("auto", "")), ['1', '0'])
        self.assertEqual(self.run_shell(script % ("auto", done % "1002.4")), ['1', '1'])
        self.assertEqual(self.run_shell(script % ("auto", done % "1003.6")), ['1', '0'])
        self.assertEqual(self.run_shell(script % ("1", done % "1003.6")), ['1', '1'])
        self.assertEqual(self.run_shell(script % ("1", "")), ['1', '1'])

    def test_a_wake_for_slow_storage_that_could_not_be_written_is_repeated(self):
        out = self.run_shell('''
DD_STEAM_SLEEP=auto SECONDS=100
dd_steam_sleep
mkdir "$DIR/.dd-zram.resume.new"
: > "$DIR/.dd-zram.ack.s101"; : > "$DIR/.dd-zram.ack.s102"
SECONDS=111; dd_steam_sleep 2> /dev/null
ls -A "$DIR" | grep -c asleep || :
rmdir "$DIR/.dd-zram.resume.new"
SECONDS=112; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['1', '0'])

    def test_stays_out_of_the_way_without_the_setting_or_the_game(self):
        out = self.run_shell('''
DD_STEAM_SLEEP=0; dd_steam_sleep
DD_STEAM_SLEEP=1 FRONT=0; dd_steam_sleep
FRONT=1 _dd_focus=1; dd_steam_sleep
_dd_focus=0; : > "$DIR/.dd-zram.hold"; dd_steam_sleep
ls -A "$DIR" | grep -c asleep || :
''')
        self.assertEqual(out, ['0'])


if __name__ == '__main__':
    unittest.main()
