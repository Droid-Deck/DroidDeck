from pathlib import Path
import subprocess
import shlex
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-session'


def function_source(name):
    source = SCRIPT.read_text()
    start = source.index('%s() {' % name)
    end = source.index('\n        }', start)
    return source[start:end + len('\n        }')]


def run_bash(script, env=None):
    return subprocess.run(['bash', '-c', script], capture_output=True, text=True, timeout=10, env=env)


def state_source():
    source = SCRIPT.read_text()
    start = source.index('        declare -A _dd_deaf=()')
    return source[start:source.index('        while kill -0', start)]


STATE = state_source()


def scan_source():
    return '\n'.join(function_source(name) for name in ('dd_proc_name', 'dd_zram_scan', 'dd_game_windows', 'dd_behind_game', 'dd_trim_group'))


class ClientZramFocusTest(unittest.TestCase):
    def test_the_hidden_epic_launcher_is_compressed_with_the_client(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = Path(tmp)

            def task(pid, argv, env=()):
                folder = proc / str(pid)
                folder.mkdir()
                (folder / 'cmdline').write_bytes(b''.join(arg.encode() + b'\0' for arg in argv))
                (folder / 'environ').write_bytes(b''.join(item.encode() + b'\0' for item in env))

            fex = '/s/FEX-Emu/usr/bin/FEX'
            task(5000010, ['/s/steamrtarm64/steam', '-gamepadui'])
            task(5000011, [fex, '/e/usr/bin/EpicGamesLauncher'], ['HOME=/root', 'DROIDDECK_EPIC_HIDDEN=1'])
            task(5000012, [fex, './/lib/webkit2gtk-4.1/WebKitWebProcess', '4'], ['DROIDDECK_EPIC_HIDDEN=1', 'LANG=C'])
            task(5000013, [fex, '/e/usr/bin/EpicGamesLauncher'], ['HOME=/root'])
            task(5000014, ['/e/WebKitWebProcess', '4'], ['DROIDDECK_EPIC_HIDDEN=1'])
            task(5000015, [fex, '/e/usr/bin/EpicGamesLauncher'], ['DROIDDECK_EPIC_HIDDEN=10'])
            task(5000016, ['/s/reaper', 'SteamLaunch', 'AppId=413150', '--', 'game'])
            source = scan_source().replace('/proc/[0-9]*', tmp + '/[0-9]*')
            result = run_bash(source + '\ndd_zram_scan\necho "${_dd_pids[*]}|${_dd_others[*]}|$_dd_game|$_dd_apps|$_dd_reaper"')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        self.assertEqual('5000010 5000011 5000012|5000013 5000014 5000015|1| 413150|5000016', result.stdout.strip())

    def scan_fake(self, tasks):
        with tempfile.TemporaryDirectory() as tmp:
            for pid, argv in tasks:
                self.write_cmd(Path(tmp), pid, argv)
            source = scan_source().replace('/proc/[0-9]*', tmp + '/[0-9]*')
            return run_bash(source + '\ndd_zram_scan\necho "${_dd_pids[*]}|${_dd_others[*]}|$_dd_game"')

    def test_padded_helper_keeps_only_the_name_arguments(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.write_cmd(Path(tmp), 1, ['/bin/FEXInterpreter', '/bin/steamwebhelper'] + [''] * 4096)
            result = run_bash(function_source('dd_proc_name') + '\ndd_proc_name ' + shlex.quote(tmp + '/1')
                              + '\necho "$_name|$_fex|${#_args[@]}"')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('/bin/steamwebhelper|1|2', result.stdout.strip())

    def test_reaper_and_windows_game_keep_arguments_across_padding(self):
        launcher = [
            (6000010, ['/bin/FEX', '/s/reaper', '', 'AppId=769', 'x' * 8192, 'AppId=413150']),
            (6000011, [r'C:\Program Files (x86)\Battle.net\Battle.net.exe']),
            (6000012, [r'C:\Windows\System32\services.EXE', '-uid']),
            (6000013, [r'D:\game.exe', 'text -uid here', '--uid', '-uid-extra']),
        ]
        before = self.scan_fake(launcher)
        after = self.scan_fake(launcher + [(6000014, [r'D:\game.exe', ''] + [''] * 4096 + ['-UiD'])])
        self.assertEqual(0, before.returncode, before.stderr)
        self.assertEqual(0, after.returncode, after.stderr)
        self.assertEqual('|6000012 6000013 6000011|1', before.stdout.strip())
        self.assertEqual('6000011|6000012 6000013 6000014|1', after.stdout.strip())

    def test_battlenet_is_compressed_with_the_client_while_one_of_its_games_runs(self):
        launcher = [
            (6000010, ['/s/steamrtarm64/steam', '-gamepadui']),
            (6000011, ['/s/reaper', 'SteamLaunch', 'AppId=2899116412', '--', 'droiddeck-battlenet']),
            (6000012, ['C:\\Program Files (x86)\\Battle.net\\Battle.net.exe', '--exec=launch S1']),
            (6000013, ['C:\\Program Files (x86)\\Battle.net\\Battle.net.15511\\Battle.net Helper.exe', '--type=renderer']),
            (6000014, ['C:\\ProgramData\\Battle.net\\Agent\\Agent.9324\\Agent.exe', '--internalclienttools']),
            (6000015, ['C:\\windows\\system32\\services.exe']),
            (6000016, ['C:\\windows\\system32\\winedevice.exe', '-uid']),
        ]
        game = [(6000017, ['S:\\Games\\StarCraft\\x86\\StarCraft.exe', '-launch', '-uid', 's1'])]
        before = self.scan_fake(launcher)
        during = self.scan_fake(launcher + game)
        for result in (before, during):
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual('', result.stderr)
        self.assertEqual('6000010|6000015 6000016 6000012 6000013 6000014|1', before.stdout.strip())
        self.assertEqual('6000010 6000012 6000013 6000014|6000015 6000016 6000017|1', during.stdout.strip())

    def test_a_game_without_a_battlenet_uid_leaves_battlenet_alone(self):
        result = self.scan_fake([
            (6000020, ['C:\\Program Files (x86)\\Battle.net\\Battle.net.exe']),
            (6000021, ['D:\\Games\\Other\\Game.exe', '-windowed']),
            (6000022, ['/usr/bin/wine', 'game.exe', '-uid']),
        ])
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('|6000021 6000022 6000020|0', result.stdout.strip())

    TICK = '''
dd_zram_scan() {
    [ -z "${trace_scan:-}" ] || echo "scan:$NOW"
    available=${after_scan:-$available}
    _dd_game=$game _dd_pids=(10) _dd_client=(10) _dd_others=() _dd_apps=" 413150"
}
dd_game_focused() { return $focus; }
dd_memory_read() {
    [ -z "${trace_sample:-}" ] || echo "sample:$NOW"
    _dd_available=$((available * 1024)) _dd_mem_total=$((7168 * 1024)) _dd_floor=$((896 * 1024))
    _dd_target=$((target * 1024)) _dd_swap_room=$((${room:-4096} * 1024)) _dd_saving=500 _dd_rate=$((${rate:-0} * 1024)) _dd_psi=${psi:-0}
    _dd_file=$((${file:-1000} * 1024))
}
dd_zram_trim() { echo "trim:$NOW"; _dd_trimmed=$((64 * 1024)); }
dd_zram_usage() { _dd_swap=$((64 * 1024)) _dd_anon=0; }
dd_session_others() { :; }
dd_steam_sleep() { :; }
step() { :; }
kill() { echo "back:$NOW"; }
game=1 focus=0 available=1500 target=1600
run() { for NOW in $(seq "$1" "$2"); do dd_memory_tick; done; }
'''

    def tick(self, body):
        functions = '\n'.join(function_source(name) for name in (
            'dd_memory_need', 'dd_memory_relieve', 'dd_memory_note', 'dd_client_readback', 'dd_store_strained', 'dd_store_end', 'dd_front_known', 'dd_of_front', 'dd_store_list', 'dd_client_store', 'dd_memory_scan_due', 'dd_memory_tick',
            'dd_largest_first', 'dd_trim_group'))
        with tempfile.TemporaryDirectory() as tmp:
            script = (functions + self.TICK + body).replace('/tmp/.dd-zram', tmp + '/ctl')
            result = run_bash(('NOW=0\nset -u\n' + STATE + script).replace('SECONDS', 'NOW'))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        return result.stdout.splitlines()

    def test_the_client_behind_a_game_is_trimmed_while_memory_is_short_of_the_target(self):
        self.assertEqual(['trim:0', 'trim:1', 'trim:2'], self.tick('run 0 2\navailable=1700; run 3 9\n'))

    def test_quiet_ticks_still_detect_a_new_game(self):
        self.assertEqual(['scan:0', 'scan:5', 'scan:10', 'playing:1'], self.tick(
            'trace_scan=1 game=0 available=4000; run 0 7\ngame=1; run 8 10\necho "playing:$_dd_game"\n'))

    def test_scans_outside_a_game_continue_after_client_readback(self):
        self.assertEqual(['scan:0', 'trim:0', 'scan:5', 'scan:10', 'scan:15', 'scan:20',
                          'scan:25', 'scan:30', 'back:30', 'scan:35', 'scan:40', 'scan:45'],
                         self.tick('trace_scan=1; run 0 0\ngame=0 available=4000; run 1 45\n'))

    def test_a_hold_does_not_delay_the_first_scan_after_release(self):
        self.assertEqual(['scan:3', 'trim:3'], self.tick(
            'trace_scan=1; : > /tmp/.dd-zram.hold; run 0 2\nrm /tmp/.dd-zram.hold; run 3 3\n'))

    def test_a_hold_created_during_a_scan_prevents_readback_until_release(self):
        self.assertEqual(['trim:0', 'usage:0', 'back:31'], self.tick('''
run 0 0
available=4000 usage=0
dd_zram_scan() { _dd_game=0; : > /tmp/.dd-zram.hold; }
dd_zram_usage() { usage=1; _dd_swap=$((64 * 1024)); }
run 30 30
echo "usage:$usage"
rm /tmp/.dd-zram.hold
run 31 31
'''))

    def test_a_hold_created_while_measuring_client_swap_prevents_readback(self):
        self.assertEqual(['trim:0'], self.tick('''
run 0 0
game=0 available=4000
dd_zram_usage() { _dd_swap=$((64 * 1024)); : > /tmp/.dd-zram.hold; }
run 30 30
'''))

    PLAYING = '''
DD_LAUNCH_DIR=/launch DD_DESKTOP=0 trace_scan=1 _dd_reaper=42 name=/usr/bin/reaper app=413150
dd_proc_name() {
    [ "$1" = /proc/42 ] && [ "$game" = 1 ] || return 1
    _name=$name _args=("$name" -launch "AppId=$app")
}
run 0 0
available=4000
'''

    def test_checking_the_focused_game_never_defers_a_pressure_scan(self):
        self.assertEqual(['scan:0', 'trim:0', 'scan:11', 'trim:11'], self.tick(
            self.PLAYING + 'run 1 10\navailable=1500; run 11 11\n'))

    def test_a_quiet_focused_game_skips_scans_but_keeps_sampling_and_detects_exit(self):
        expected = ['sample:0', 'scan:0', 'sample:0'] + [f'sample:{i}' for i in range(1, 16)] + [
            'scan:15', 'sample:15', 'playing:0']
        self.assertEqual(expected, self.tick(
            'available=4000 trace_sample=1\n' + self.PLAYING +
            'run 1 12\ngame=0; run 13 15\necho "playing:$_dd_game"\n'))

    def test_only_observed_focus_can_defer_a_scan(self):
        for fallback in ('DD_DESKTOP=1', 'unset DD_LAUNCH_DIR'):
            with self.subTest(fallback=fallback):
                self.assertEqual(['scan:0', 'trim:0', 'scan:5', 'scan:10'], self.tick(
                    self.PLAYING + fallback + '\nrun 1 10\n'))

    def test_reclaim_uses_the_memory_available_after_the_scan(self):
        self.assertEqual(['scan:0', 'trim:0'], self.tick(
            'trace_scan=1 available=4000 after_scan=1500; run 0 0\n'))
        self.assertEqual(['scan:0'], self.tick(
            'trace_scan=1 available=1500 after_scan=4000; run 0 0\n'))

    def test_a_change_to_the_reaper_refreshes_the_process_list(self):
        for change in ('app=9', 'name=worker', 'game=0', 'focus=2', '_dd_apps=" 413150 9"', '_dd_reaper=77'):
            with self.subTest(change=change):
                self.assertEqual(['scan:0', 'trim:0', 'scan:10'], self.tick(
                    self.PLAYING + 'run 1 6\n' + change + '; run 7 10\n'))

    def test_readback_after_a_cached_game_loses_focus(self):
        self.assertEqual(['scan:0', 'trim:0', 'scan:30', 'scan:35', 'back:35', 'scan:40'], self.tick(
            self.PLAYING + 'run 1 29\nfocus=1; run 30 40\n'))

    def test_nothing_is_requested_while_the_app_holds_the_control_file(self):
        self.assertEqual(['trim:3'], self.tick(
            ': > /tmp/.dd-zram.hold; run 0 2\nrm /tmp/.dd-zram.hold; run 3 3\n'))

    def test_nothing_is_read_back_while_memory_is_still_needed(self):
        self.assertEqual(['trim:0'], self.tick(
            'run 0 0\ngame=0 available=4000; dd_memory_need() { _dd_need=1 _dd_hard=0 _dd_force=0; }\n'
            'dd_memory_relieve() { dd_memory_need; }; run 1 40\n'))

    def test_game_exit_reads_the_client_back_after_a_quiet_half_minute(self):
        self.assertEqual(['trim:0', 'back:30'], self.tick('run 0 0\ngame=0 available=4000; run 1 40\n'))

    def test_client_in_front_of_a_running_game_is_read_back_and_trimmed_again_later(self):
        self.assertEqual(['trim:0', 'back:30', 'trim:60'],
                         self.tick('run 0 0\nfocus=1 available=4000; run 1 44\nfocus=0 available=1500; run 45 60\n'))

    def test_a_short_look_at_the_client_keeps_it_compressed(self):
        self.assertEqual(['trim:0'], self.tick('run 0 0\navailable=4000; run 1 34\nfocus=1; run 35 38\nfocus=0; run 39 60\n'))

    def test_unknown_focus_keeps_the_client_compressed(self):
        self.assertEqual(['trim:0'], self.tick('run 0 0\nfocus=2 available=4000; run 1 60\n'))

    def test_client_in_front_waits_for_memory(self):
        self.assertEqual(['trim:0', 'back:50'], self.tick('run 0 0\nfocus=1 available=1800 target=896; run 1 49\navailable=2500; run 50 60\n'))

    def test_a_client_that_was_never_trimmed_reads_nothing_back(self):
        self.assertEqual([], self.tick('focus=1 available=4000; run 0 60\n'))

    # Web helpers 10 and 12, the client 11, Wine's services 20, the game 21 and gamescope 22. The tool and the requests write to one log.
    STORE = '''
dd_zram_scan() { _dd_game=$game _dd_pids=(10 11 12) _dd_client=(10 11 12) _dd_others=(20 21 22) _dd_apps=$apps; }
dd_zram_usage() { _dd_swap=$((swap * 1024)) _dd_anon=$((300 * 1024)); }
nap() { :; }
declare -A _dd_front=() _dd_image=()
dd_game_windows() { _dd_front=([21]=1) _dd_blind=0; }
kill() {
    [ "$1" != -0 ] || { builtin kill "$@"; return; }
    echo "ask:$NOW ${*:2} control $(< /tmp/.dd-zram)" >> "$ROOT/log"
    for _k in "${@:2}"; do : > "/tmp/.dd-zram.ack.$_k"; done
}
run() { for NOW in $(seq "$1" "$2"); do dd_memory_tick; [ -n "${beside:-}" ] || wait; done; }
begun() { for _k in $(seq 1000); do ! grep -q '^move:' "$ROOT/log" || return 0; sleep 0.01; done; }
export NOW ROOT
available=4000 apps=" 413150" swap=64
'''
    MOVE = '#!/bin/bash\necho "move:$NOW $*" >> "$ROOT/log"\n'

    def store(self, body, tool=MOVE, mode=0o755, helpers=(10, 12), zygotes=(), others=()):
        functions = '\n'.join(function_source(name) for name in (
            'dd_memory_need', 'dd_memory_relieve', 'dd_memory_note', 'dd_client_readback', 'dd_memory_scan_due', 'dd_memory_tick',
            'dd_largest_first', 'dd_trim_group', 'dd_store_strained', 'dd_store_end', 'dd_front_known', 'dd_of_front', 'dd_store_list', 'dd_client_store'))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for pid, name in {10: 'steam', 11: 'steam', 12: 'steam', 20: 'services.exe', 21: 'Game.exe', 22: 'gamescope-wl'}.items():
                (root / 'proc' / str(pid)).mkdir(parents=True)
                (root / 'proc' / str(pid) / 'comm').write_text('steamwebhelper\n' if pid in helpers else name + '\n')
            for pid, name, parent in others:
                (root / 'proc' / str(pid)).mkdir()
                (root / 'proc' / str(pid) / 'comm').write_text(name + '\n')
                (root / 'proc' / str(pid) / 'stat').write_text(f'{pid} ({name}) S {parent} 1 1\n')
            for pid in zygotes:
                (root / 'proc' / str(pid) / 'cmdline').write_text('steamwebhelper --type=zygote')
            if tool is not None:
                (root / 'ddspill').write_text(tool)
                (root / 'ddspill').chmod(mode)
            (root / 'log').touch()
            script = (functions + self.TICK + self.STORE + body).replace('/tmp/.dd-zram', tmp + '/ctl')
            script = script.replace('/tmp/.dd-clock-shift', tmp + '/shift')
            script = script.replace('/usr/local/bin/ddspill', tmp + '/ddspill').replace('/proc/$_p/comm', tmp + '/proc/$_p/comm').replace('/proc/$_q/', tmp + '/proc/$_q/').replace('/proc/$_p/cmdline', tmp + '/proc/$_p/cmdline')
            result = run_bash((f'NOW=0 ROOT={tmp}\nset -u\n' + STATE + script).replace('SECONDS', 'NOW'))
            self.assertEqual((0, ''), (result.returncode, result.stderr))
            return (root / 'log').read_text().splitlines()

    ASKED = 'ask:60 10 12 20 11 control 1'
    MOVED = ['move:180 10 /var/tmp 512', 'move:180 12 /var/tmp 512', 'move:180 20 /var/tmp 512 3', 'move:180 11 /var/tmp 512 8']

    def test_unused_web_helper_memory_goes_to_storage_during_a_game(self):
        self.assertEqual([self.ASKED, 'then 2 0'] + self.MOVED + ['move:780 10 /var/tmp 512', 'move:780 12 /var/tmp 512'],
                         self.store('run 0 60; echo "then $(< /tmp/.dd-zram)" >> "$ROOT/log"; run 61 1379\n'))

    def test_a_zygote_is_not_asked_to_move(self):
        self.assertEqual([self.ASKED] + [m for m in self.MOVED if ' 12 ' not in m],
                         self.store('run 0 200' + chr(10), zygotes=(12,)))

    def test_the_others_move_while_the_web_pages_are_held(self):
        self.assertEqual([self.ASKED] + [m for m in self.MOVED if ' 12 ' not in m],
                         self.store('run 0 100; : > /tmp/.dd-zram.asleep; _dd_slept="12 13"; run 101 200' + chr(10)))

    def test_a_move_that_ended_early_is_taken_up_again(self):
        # The second is ddspill's status for "later", whatever it says, and the third its status for a failed step.
        for answer in ('echo "moved 1 MB in 5 stops; stopped early; its stops take too long"',
                       '{ echo "no answer from the process"; exit 5; }', '{ echo "moved 1 MB in 5 stops"; exit 1; }', 'kill -9 $$'):
            with self.subTest(answer):
                tool = self.MOVE + '[ "$1" != 20 ] || %s\n' % answer
                self.assertEqual([self.ASKED] + self.MOVED + [f'move:{at} {rest}' for at in (780, 1380) for rest in
                                                              ('10 /var/tmp 512', '12 /var/tmp 512', '20 /var/tmp 512 3')],
                                 self.store('run 0 1400\n', tool=tool))

    def test_a_program_found_behind_the_game_is_moved_too(self):
        behind = ('dd_zram_scan() { _dd_game=$game _dd_pids=(10 11 12 20) _dd_client=(10 11 12) _dd_others=(21 22) _dd_apps=$apps; }\n'
                  'dd_behind_game() { [ "$1" = 20 ]; }\n')
        self.assertEqual([self.ASKED] + self.MOVED, self.store(behind + 'run 0 200\n'))

    def test_only_enough_swapped_memory_is_moved_again(self):
        self.assertEqual([self.ASKED] + self.MOVED + ['move:1380 10 /var/tmp 512', 'move:1380 12 /var/tmp 512'],
                         self.store('swap=63; run 0 1000; swap=64; run 1001 1400\n'))

    def test_a_look_at_the_client_starts_the_wait_again(self):
        # The focus is read every 5 seconds: away from 105, back at 115.
        self.assertEqual([self.ASKED, self.READ_BACK % 110, 'ask:174 10 12 20 11 control 1', 'move:294 10 /var/tmp 512', 'move:294 12 /var/tmp 512', 'move:294 20 /var/tmp 512 3', 'move:294 11 /var/tmp 512 8'],
                         self.store('run 0 100; focus=1; run 101 110; focus=0; run 111 300\n'))

    READ_BACK = 'ask:%d 10 11 12 control 0'

    def test_the_client_is_read_back_when_the_player_returns_before_the_move(self):
        self.assertEqual([self.ASKED, self.READ_BACK % 70], self.store('run 0 61; focus=1; run 62 400\n'))
        self.assertEqual([self.ASKED, self.READ_BACK % 65], self.store('run 0 61; game=0; run 62 400\n'))

    def test_a_client_that_is_slow_to_go_to_zram_is_still_read_back(self):
        self.assertEqual([self.ASKED, self.READ_BACK % 75], self.store('swap=0; run 0 61; focus=1; run 62 74; swap=64; run 75 400\n'))

    def test_a_player_back_in_steam_ends_the_move(self):
        slow = self.MOVE + 'for _ in $(seq 500); do [ ! -e "$ROOT/ctl.store.end" ] || { echo ended >> "$ROOT/log"; exit 0; }; sleep 0.01; done\n'
        self.assertEqual([self.ASKED, 'move:180 10 /var/tmp 512', 'ended'],
                         self.store('beside=1 swap=15; run 0 181; begun; focus=1; run 182 190; wait\n', tool=slow))

    def test_nothing_goes_to_storage_while_programs_wait_for_memory(self):
        self.assertEqual(['ask:91 10 12 20 11 control 1', 'move:221 10 /var/tmp 512', 'move:221 12 /var/tmp 512', 'move:221 20 /var/tmp 512 3', 'move:221 11 /var/tmp 512 8'], self.store(
            'psi=500; run 0 90; psi=499; run 91 200; psi=500; run 201 220; psi=0; run 221 400\n'))

    def test_nothing_goes_to_storage_while_very_little_memory_is_left(self):
        self.assertEqual([], self.store('available=400; run 0 400\n'))

    def test_nothing_goes_to_storage_while_the_file_cache_is_small(self):
        # 1/20 of 7168 MB is 358.
        self.assertEqual(['ask:91 10 12 20 11 control 1'], self.store('file=358; run 0 90; file=359; run 91 200; file=358; run 201 400\n'))

    def test_web_helpers_are_not_paged_out_where_zram_has_no_room_for_them(self):
        # Each has 300 MB. Those that fit are asked in turn, the web helpers first.
        for room, asked in ((299, []), (300, ['ask:60 10 control 1']), (899, ['ask:60 10 12 control 1']), (1200, [self.ASKED])):
            self.assertEqual(asked + self.MOVED, self.store(f'room={room}; run 0 400\n'))

    def test_without_stall_numbers_falling_memory_puts_a_move_off(self):
        # Nothing measured is not the same as nothing stalled.
        self.assertEqual(['ask:91 10 12 20 11 control 1'], self.store(
            'psi=-1 available=6000; rate=32; run 0 90; rate=31; run 91 200; rate=32; run 201 400\n'))

    def test_the_log_says_once_what_a_move_goes_by(self):
        log = 'step() { echo "$1" >> "$ROOT/log"; }; swap=0; '
        said = 'memory: moves to storage go by '
        lines = lambda body: [line for line in self.store(log + body) if line.startswith(said)]
        self.assertEqual([said + 'stalls and the file cache'], lines('run 0 1000\n'))
        self.assertEqual([said + 'how fast memory falls and the file cache (stalls cannot be read)'], lines('psi=-1; run 0 1000\n'))

    def test_a_move_ends_when_programs_wait_for_memory(self):
        slow = self.MOVE + 'for _ in $(seq 500); do [ ! -e "$ROOT/ctl.store.end" ] || { echo ended >> "$ROOT/log"; exit 0; }; sleep 0.01; done\n'
        for short in ('psi=2000', 'available=400', 'file=238', 'psi=-1 available=6000 rate=32'):
            self.assertEqual([self.ASKED, 'move:180 10 /var/tmp 512', 'ended'], self.store(
                'beside=1; run 0 181; begun; psi=1999 file=239; run 182 185; [ ! -e /tmp/.dd-zram.store.end ] || echo early >> "$ROOT/log"; '
                f'{short}; run 186 187; wait\n', tool=slow))

    def test_the_game_in_front_is_left_alone_whatever_its_name(self):
        # 30 is a Python game in front, 31 what it started, 32 a helper beside it.
        body = ('dd_zram_scan() { _dd_game=$game _dd_pids=(10 11 12) _dd_client=(10 11 12) _dd_others=(30 31 32) _dd_apps=$apps; }\n'
                'dd_game_windows() { _dd_front=([30]=1) _dd_blind=0; }\nrun 0 200\n')
        log = self.store(body, others=((30, 'python3', 2), (31, 'python3', 30), (32, 'python3', 2)))
        self.assertEqual(['move:180 10 /var/tmp 512', 'move:180 12 /var/tmp 512', 'move:180 32 /var/tmp 512 3',
                          'move:180 11 /var/tmp 512 8'], [line for line in log if line.startswith('move:')])

    def test_what_only_waits_beside_the_game_is_moved_but_not_what_the_game_started(self):
        # 30 is a batch shell, 31 its console, 33 the game it started, 34 the game's own batch shell.
        body = ('dd_zram_scan() { _dd_game=$game _dd_pids=(10 11 12) _dd_client=(10 11 12) _dd_others=(30 31 32 33 34 35) _dd_apps=$apps; }\n'
                'dd_game_windows() { _dd_front=([33]=1) _dd_blind=0; }\nrun 0 200\n')
        log = self.store(body, others=((30, 'cmd.exe', 2), (31, 'conhost.exe', 2), (32, 'wineserver', 2),
                                       (33, 'Game.exe', 30), (34, 'cmd.exe', 33), (35, 'Xwayland', 2)))
        self.assertEqual({'30', '31', '10', '11', '12'},
                         {line.split()[1] for line in log if line.startswith('move:')})

    def test_only_web_helpers_move_while_the_program_in_front_is_unknown(self):
        for unknown in ('_dd_front=() _dd_blind=0', '_dd_front=([21]=1) _dd_blind=1'):
            with self.subTest(unknown):
                log = self.store('dd_game_windows() { %s; }\nrun 0 200\n' % unknown)
                self.assertEqual(self.MOVED[:2], [line for line in log if line.startswith('move:')])

    def test_what_an_unknown_front_leaves_out_is_moved_later(self):
        front = 'dd_game_windows() { _dd_blind=0; if %s; then _dd_front=(); else _dd_front=([21]=1); fi; }\n'
        move = 'move:%d %s'
        helpers, services = ('10 /var/tmp 512', '12 /var/tmp 512'), ('20 /var/tmp 512 3', '11 /var/tmp 512 8')
        # Unknown at the first pass: everything left out comes with the next one.
        log = self.store(front % '[ "$NOW" -lt 600 ]' + 'run 0 800\n')
        self.assertEqual([move % (180, m) for m in helpers] + [move % (780, m) for m in helpers + services],
                         [line for line in log if line.startswith('move:')])
        # Unknown at a later pass: a program waiting to be tried again keeps its place.
        tool = self.MOVE + '[ "$1" != 20 ] || exit 5\n'
        log = self.store(front % '[ "$NOW" -ge 600 ] && [ "$NOW" -lt 1200 ]' + 'run 0 1400\n', tool=tool)
        self.assertEqual(self.MOVED + [move % (780, m) for m in helpers] + [move % (1380, m) for m in helpers + services[:1]],
                         [line for line in log if line.startswith('move:')])

    def test_a_program_that_has_come_to_the_front_is_not_moved(self):
        # 20 comes to the front while the first helper is being moved.
        tool = self.MOVE + '[ "$1" != 10 ] || : > "$ROOT/switched"\n'
        body = ('dd_game_windows() { _dd_blind=0; if [ -e "$ROOT/switched" ]; then _dd_front=([20]=1); '
                'else _dd_front=([21]=1); fi; }\nrun 0 200\n')
        log = self.store(body, tool=tool)
        self.assertEqual([m for m in self.MOVED if ' 20 ' not in m], [line for line in log if line.startswith('move:')])

    def test_a_program_that_has_started_another_is_not_moved(self):
        tool = self.MOVE + '[ "$1" != 10 ] || echo Other.exe > "$ROOT/proc/20/comm"' + chr(10)
        self.assertEqual([m for m in self.MOVED if ' 20 ' not in m],
                         [line for line in self.store('run 0 200' + chr(10), tool=tool) if line.startswith('move:')])

    def test_programs_a_move_did_not_reach_are_tried_again(self):
        slow = self.MOVE + ('[ -e "$ROOT/go" ] && exit 0\nfor _ in $(seq 500); do [ ! -e "$ROOT/ctl.store.end" ] || '
                            '{ : > "$ROOT/go"; exit 0; }; sleep 0.01; done\n')
        self.assertEqual([self.ASKED, 'move:180 10 /var/tmp 512'] + [f'move:780 {rest}' for rest in (
            '10 /var/tmp 512', '12 /var/tmp 512', '20 /var/tmp 512 3', '11 /var/tmp 512 8')],
            self.store('beside=1; run 0 181; begun; psi=2000; run 182 183; wait; psi=0; beside=; run 184 1000\n', tool=slow))

    def test_an_early_end_says_why_once(self):
        slow = self.MOVE + 'for _ in $(seq 500); do [ ! -e "$ROOT/ctl.store.end" ] || exit 0; sleep 0.01; done\n'
        say = 'step() { echo "$1" >> "$ROOT/log"; }; beside=1; run 0 181; begun; '
        ends = 'memory: move to storage ends early: '
        for short, why in (('psi=2000', 'stalls 2000, limit 2000 (hundredths of a percent)'),
                           ('available=400', 'available 400 MB, under 448 MB'),
                           ('file=238', 'file cache 238 MB, under 238 MB'),
                           ('psi=-1 available=6000 rate=32', 'memory falling 32 MB/s, limit 32'),
                           ('focus=1', 'game 1, focus 1, apps 413150')):
            log = self.store(say + short + '; run 186 195; wait\n', tool=slow)
            self.assertEqual([ends + why], [line for line in log if line.startswith(ends)])

    def test_a_move_put_off_says_why_once(self):
        log = self.store('step() { echo "$1" >> "$ROOT/log"; }; psi=500; run 0 90; psi=0; run 91 100\n')
        self.assertEqual(['memory: move to storage put off: stalls 500, limit 500 (hundredths of a percent)'],
                         [line for line in log if 'put off' in line])

    def test_a_short_look_before_the_move_reads_nothing_back(self):
        self.assertEqual([self.ASKED], self.store('run 0 61; focus=1; run 62 66; focus=0; run 67 120\n'))

    def test_what_the_move_left_in_zram_is_read_back(self):
        self.assertEqual([self.ASKED] + self.MOVED + [self.READ_BACK % 210], self.store('run 0 200; focus=1; run 201 400\n'))
        self.assertEqual([self.ASKED] + self.MOVED, self.store('run 0 180; swap=15; run 181 200; focus=1; run 201 400\n'))

    def test_another_game_starts_the_wait_again(self):
        self.assertEqual([self.ASKED, 'ask:165 10 12 20 11 control 1', 'move:285 10 /var/tmp 512', 'move:285 12 /var/tmp 512', 'move:285 20 /var/tmp 512 3', 'move:285 11 /var/tmp 512 8'],
                         self.store('run 0 100; apps=" 9"; run 101 300\n'))

    def test_nothing_goes_to_storage_without_a_game(self):
        self.assertEqual([], self.store('game=0; run 0 1000\n'))

    def test_nothing_goes_to_storage_while_the_app_holds_the_control_file(self):
        self.assertEqual(['ask:301 10 12 20 11 control 1'], self.store(
            'run 0 59; : > /tmp/.dd-zram.hold; run 60 300\nNOW=300; dd_client_store\nrm /tmp/.dd-zram.hold; run 301 320\n'))

    def test_a_hold_during_the_request_keeps_the_control_file(self):
        self.assertEqual(['ask', 'app'], self.store('''
kill() { echo ask >> "$ROOT/log"; : > /tmp/.dd-zram.hold; echo app > /tmp/.dd-zram; }
run 0 60
cat /tmp/.dd-zram >> "$ROOT/log"
'''))

    def test_storage_can_be_turned_off_or_missing(self):
        self.assertEqual([], self.store('DD_CLIENT_STORE=0; run 0 1000\n'))
        self.assertEqual([], self.store('run 0 1000\n', tool=None))
        self.assertEqual([], self.store('run 0 1000\n', mode=0o644))
        self.assertEqual([], self.store('run 0 1000\n', helpers=()))

    # What a restore does: a new clock shift, later than anything the saved session had written.
    LOAD = 'sleep 0.05; printf x > "$ROOT/shift"\n'

    def test_a_loaded_session_starts_the_sequence_again(self):
        def at(ask, move):
            return [self.ASKED.replace('ask:60', 'ask:%d' % ask)] + [m.replace('move:180', 'move:%d' % move) for m in self.MOVED]

        again = at(261, 381)
        self.assertEqual([self.ASKED] + self.MOVED + again,
                         self.store('run 0 200\n' + self.LOAD + 'run 201 400\n'))
        self.assertEqual([self.ASKED] + self.MOVED + again + at(461, 581),
                         self.store('run 0 200\n' + self.LOAD + 'run 201 400\n' + self.LOAD + 'run 401 600\n'))

    def test_a_move_that_a_save_cut_short_ends_before_the_loaded_session_starts_again(self):
        slow = self.MOVE + ('[ ! -e "$ROOT/go" ] || exit 0\nfor _ in $(seq 500); do [ ! -e "$ROOT/ctl.store.end" ] || '
                            '{ echo ended >> "$ROOT/log"; : > "$ROOT/go"; exit 0; }; sleep 0.01; done\n')
        self.assertEqual([self.ASKED, 'move:180 10 /var/tmp 512', 'ended', self.ASKED.replace('ask:60', 'ask:242')]
                         + [m.replace('move:180', 'move:362') for m in self.MOVED],
                         self.store('beside=1; run 0 181; begun\n' + self.LOAD + 'run 182 182; wait; beside=; run 183 400\n',
                                    tool=slow))

    def test_a_loaded_session_does_not_wait_for_whatever_has_the_old_jobs_number(self):
        again = [self.ASKED.replace('ask:60', 'ask:261')] + [m.replace('move:180', 'move:381') for m in self.MOVED]
        # A thread of the loaded session may have the number: here the shell itself stands for it.
        self.assertEqual([self.ASKED] + self.MOVED + again,
                         self.store('run 0 200\n_dd_store_pid=$$\n' + self.LOAD + 'run 201 400\n'))

    def test_the_number_of_an_ended_job_is_forgotten(self):
        self.assertEqual([self.ASKED] + self.MOVED + ['pid '],
                         self.store('run 0 200\necho "pid $_dd_store_pid" >> "$ROOT/log"\n'))

    def test_storage_is_written_by_one_job_at_a_time(self):
        slow = self.MOVE + 'for _ in $(seq 500); do [ ! -e "$ROOT/go" ] || exit 0; sleep 0.01; done\n'
        # The other game ends it before the second helper.
        self.assertEqual([self.ASKED, 'move:180 10 /var/tmp 512', 'ask:1501 10 12 20 11 control 1'],
                         self.store('beside=1; run 0 1000; apps=" 9"; run 1001 1500\n: > "$ROOT/go"; wait; run 1501 1510\n', tool=slow))

    def test_scan_keeps_the_running_game_and_ignores_steams_own_reaper(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.write_cmd(root, 10, ['/usr/lib/steam/reaper', 'SteamLaunch', 'AppId=769', '--'])
        self.write_cmd(root, 20, ['/usr/bin/FEX', '/usr/lib/steam/reaper', 'SteamLaunch', 'AppId=1245620', '--'])
        self.write_cmd(root, 30, ['/home/deck/.local/share/Steam/steamrtarm64/steam'])
        self.write_cmd(root, 40, ['/usr/bin/wine', 'game.exe'])
        self.write_cmd(root, 50, ['/usr/bin/FEXInterpreter', '/usr/bin/steamwebhelper'])
        scan = scan_source().replace('for _d in /proc/[0-9]*', 'for _d in "$FAKE"/[0-9]*')
        result = run_bash('FAKE=%s\n%s\ndd_zram_scan\necho "game=$_dd_game"\necho "apps=${_dd_apps# }"\necho "pids=${_dd_pids[*]}"\necho "others=${_dd_others[*]}"' % (root, scan))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['game=1', 'apps=1245620', 'pids=30 50', 'others=40'], result.stdout.splitlines())

    def test_scan_leaves_out_the_process_that_moves_memory(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for pid, comm in ((50, 'steamwebhelper'), (51, 'zr-move')):
                self.write_cmd(root, pid, ['/usr/bin/steamwebhelper'])
                (root / str(pid) / 'comm').write_text(comm + '\n')
            scan = scan_source().replace('for _d in /proc/[0-9]*', 'for _d in "$FAKE"/[0-9]*')
            for store, want in (('1', '50'), ('', '50 51')):
                result = run_bash('FAKE=%s _dd_store_pid=%s\n%s\ndd_zram_scan\necho "${_dd_pids[*]}"' % (tmp, store, scan))
                self.assertEqual((0, want + '\n'), (result.returncode, result.stdout), result.stderr)

    def test_focus_check_needs_no_external_helpers(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / 'agent').mkdir()
            (Path(tmp) / 'agent/focus.json').write_text('{"focusedApp" : 413150, "focusedWindow":10}\n')
            command = '\nPATH=/nonexistent DD_DESKTOP=0 DD_LAUNCH_DIR=%s _dd_apps=" %d" dd_game_focused'
            for app, expected in ((413150, 0), (41315, 1)):
                result = run_bash(function_source('dd_game_focused') + command % (shlex.quote(tmp), app))
                self.assertEqual(expected, result.returncode, result.stderr)
                self.assertEqual('', result.stderr)

    def test_focus_must_be_the_running_game(self):
        focus = function_source('dd_game_focused')
        script = '''
%s
check() {
  DD_DESKTOP=$1 DD_LAUNCH_DIR=$2 _dd_apps=$3
  dd_game_focused
  echo $?
}
check "" "$dir" " 413150"
check "" "$dir" " 1245620"
printf '%%s\\n' '{"focusedApp": 999}' > "$dir/agent/focus.json"
check "" "$dir" " 413150"
printf '%%s\\n' '{"focusedApp": 769}' > "$dir/agent/focus.json"
check "" "$dir" " 413150"
printf '%%s\\n' '{"t": 2}' > "$dir/agent/focus.json"
check "" "$dir" " 413150"
rm -f "$dir/agent/focus.json"
check "" "$dir" " 413150"
check 1 "$dir" " 413150"
check "" "" " 413150"
''' % focus
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        launch = Path(temp.name)
        (launch / 'agent').mkdir()
        (launch / 'agent' / 'focus.json').write_text('{"t": 1, "focusedApp": 413150}\n')
        result = run_bash('dir=%s\n%s' % (launch, script))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['0', '1', '1', '1', '2', '2', '0', '0'], result.stdout.splitlines())

    LAUNCHER = 'C:\\Program Files\\Vendor\\Launcher\\Launcher.exe'
    BROWSER = 'C:\\Program Files\\Vendor\\Web\\WebHelper.exe'
    GAME = 'S:\\steamapps\\common\\Game\\Game.exe'

    def scan_with_focus(self, tasks, focus, later=None, born=()):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / 'proc'
            root.mkdir()
            for pid, argv in tasks:
                self.write_cmd(root, pid, argv)
            launch = Path(tmp) / 'launch'
            (launch / 'agent').mkdir(parents=True)
            if focus is not None:
                (launch / 'agent' / 'focus.json').write_text(focus)
            source = scan_source().replace('/proc/[0-9]*', str(root) + '/[0-9]*').replace('/proc/$_p', str(root) + '/$_p')
            show = 'echo "${_dd_pids[*]}|${_dd_client[*]}|${_dd_others[*]}"'
            if later is not None:
                spawn = ''.join('mkdir %s; printf "%%s\\0" %s > %s/cmdline\n' % (root / str(pid), ' '.join(shlex.quote(arg) for arg in argv), root / str(pid))
                                for pid, argv in born)
                show = '%sprintf %%s %s > %s/agent/focus.json\ndd_trim_group\necho "${_dd_group[*]}|${!_dd_added[*]}"' % (spawn, shlex.quote(later), launch)
            result = run_bash('DD_LAUNCH_DIR=%s\n%s\ndd_zram_scan\n%s' % (launch, source, show))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        return result.stdout.strip()

    def companion_tasks(self):
        return [
            (7000010, ['/s/steamrtarm64/steam', '-gamepadui']),
            (7000011, ['/s/reaper', 'SteamLaunch', 'AppId=413150', '--', 'proton']),
            (7000012, ['C:\\windows\\system32\\services.exe']),
            (7000013, ['c:\\windows\\system32\\steam.exe', 'game']),
            (7000014, [self.LAUNCHER, '-skipCheck']),
            (7000015, [self.BROWSER, '--disable-extensions']),
            (7000016, [self.BROWSER, '--type=renderer']),
            (7000017, ['/usr/bin/FEXInterpreter', self.BROWSER, '--type=gpu-process']),
            (7000018, [self.GAME, '-fullscreen']),
            (7000019, ['/usr/bin/wineserver']),
        ]

    @staticmethod
    def focus(*windows, focused=5):
        listed = ','.join('{"window":%d,"appId":%d,"pid":%d}' % entry for entry in windows)
        if focused is None:
            return '{"t":1,"focusedApp":413150,"focusableWindows":[%s]}\n' % listed
        return '{"t":1,"focusedApp":413150,"focusedWindow":' + str(focused) + ',"focusableApps":[413150,769],"focusableWindows":[%s],"baselayerAppIds":[]}\n' % listed

    def test_launchers_behind_the_running_game_are_compressed_with_the_client(self):
        self.assertEqual('7000010 7000014 7000015 7000016 7000017|7000010|7000012 7000013 7000018 7000019',
                         self.scan_with_focus(self.companion_tasks(), self.focus((5, 413150, 7000018), (6, 769, 7000010))))

    def test_only_the_focused_window_protects_its_program(self):
        windows = ((5, 413150, 7000018), (7, 413150, 7000014))
        self.assertEqual('7000010 7000014 7000015 7000016 7000017|7000010|7000012 7000013 7000018 7000019',
                         self.scan_with_focus(self.companion_tasks(), self.focus(*windows)))
        self.assertEqual('7000010 7000015 7000016 7000017 7000018|7000010|7000012 7000013 7000014 7000019',
                         self.scan_with_focus(self.companion_tasks(), self.focus(*windows, focused=7)))
        self.assertEqual('7000010 7000015 7000016 7000017|7000010|7000012 7000013 7000014 7000018 7000019',
                         self.scan_with_focus(self.companion_tasks(), self.focus(*windows, focused=None)))

    def test_a_focus_change_after_the_scan_is_seen_before_the_trim(self):
        game = self.focus((5, 413150, 7000018), (7, 413150, 7000014))
        launcher = self.focus((5, 413150, 7000018), (7, 413150, 7000014), focused=7)
        other = self.focus((5, 413150, 7000018), (6, 769, 7000010), focused=6)
        self.assertEqual('7000010 7000014 7000015 7000016 7000017|7000014 7000015 7000016 7000017',
                         self.scan_with_focus(self.companion_tasks(), game, later=game))
        self.assertEqual('7000010 7000015 7000016 7000017|7000015 7000016 7000017',
                         self.scan_with_focus(self.companion_tasks(), game, later=launcher))
        self.assertEqual('7000010 7000015 7000016 7000017|7000015 7000016 7000017',
                         self.scan_with_focus(self.companion_tasks(), launcher, later=game))
        self.assertEqual('7000010|', self.scan_with_focus(self.companion_tasks(), game, later=other))
        self.assertEqual('7000010|', self.scan_with_focus(self.companion_tasks(), game, later='{}'))

    def test_a_program_started_after_the_scan_protects_its_own_image(self):
        launcher = self.focus((5, 413150, 7000018), (7, 413150, 7000014), focused=7)
        fresh = self.focus((8, 413150, 7000020), (7, 413150, 7000014), focused=8)
        self.assertEqual('7000010 7000015 7000016 7000017|7000015 7000016 7000017',
                         self.scan_with_focus(self.companion_tasks(), launcher, later=fresh, born=[(7000020, [self.GAME, '-fullscreen'])]))
        self.assertEqual('7000010 7000015 7000016 7000017|7000015 7000016 7000017',
                         self.scan_with_focus(self.companion_tasks(), launcher, later=fresh,
                                              born=[(7000020, ['/usr/bin/FEXInterpreter', self.GAME])]))

    def test_a_focused_program_that_cannot_be_read_withholds_the_added_processes(self):
        launcher = self.focus((5, 413150, 7000018), (7, 413150, 7000014), focused=7)
        gone = self.focus((8, 413150, 7000020), (7, 413150, 7000014), focused=8)
        self.assertEqual('7000010|', self.scan_with_focus(self.companion_tasks(), launcher, later=gone))
        self.assertEqual('7000010|7000010|7000012 7000013 7000014 7000015 7000016 7000017 7000018 7000019',
                         self.scan_with_focus(self.companion_tasks(), self.focus((8, 413150, 7000020))))

    def test_a_native_program_in_front_protects_nothing_else(self):
        tasks = self.companion_tasks() + [(7000021, ['/s/steamapps/common/Native/game.bin'])]
        native = self.focus((5, 413150, 7000021))
        self.assertEqual('7000010 7000014 7000015 7000016 7000017 7000018|7000014 7000015 7000016 7000017 7000018',
                         self.scan_with_focus(tasks, native, later=native))

    def test_a_recheck_without_a_window_of_the_running_game_withholds_the_added_processes(self):
        source = scan_source().replace('/proc/$_p', '/nonexistent/$_p')
        for focus in ('{}', self.focus((9, 0, 7000014), focused=9), None):
            write = 'rm -f "$DD_LAUNCH_DIR/agent/focus.json"' if focus is None else 'printf %%s %s > "$DD_LAUNCH_DIR/agent/focus.json"' % shlex.quote(focus)
            with tempfile.TemporaryDirectory() as tmp:
                (Path(tmp) / 'agent').mkdir()
                result = run_bash('DD_LAUNCH_DIR=%s\n%s\n_dd_game=1 _dd_apps=" 413150"\n'
                                  'declare -A _dd_image=([7000014]=%s)\n%s\n'
                                  'dd_game_windows\ndd_behind_game 7000014 && echo signal || echo withheld'
                                  % (tmp, source, shlex.quote(self.LAUNCHER.lower()), write))
            self.assertEqual('withheld', result.stdout.strip(), (focus, result.stderr))

    def test_the_program_in_front_keeps_every_process_of_its_own(self):
        self.assertEqual('7000010 7000014 7000018|7000010|7000012 7000013 7000015 7000016 7000017 7000019',
                         self.scan_with_focus(self.companion_tasks(), self.focus((5, 413150, 7000015))))

    def test_without_a_window_of_the_running_game_nothing_changes(self):
        unchanged = '7000010|7000010|7000012 7000013 7000014 7000015 7000016 7000017 7000018 7000019'
        self.assertEqual(unchanged, self.scan_with_focus(self.companion_tasks(), None))
        self.assertEqual(unchanged, self.scan_with_focus(self.companion_tasks(), '{"t":1,"focusedApp":413150}\n'))
        self.assertEqual(unchanged, self.scan_with_focus(self.companion_tasks(), self.focus((6, 769, 7000010), (7, 999, 7000018))))
        tasks = [task for task in self.companion_tasks() if task[0] != 7000011]
        self.assertEqual('7000010|7000010|7000012 7000013 7000014 7000015 7000016 7000017 7000018 7000019',
                         self.scan_with_focus(tasks, self.focus((5, 413150, 7000018))))

    def test_the_client_is_trimmed_largest_first(self):
        source = function_source('dd_largest_first')
        with tempfile.TemporaryDirectory() as tmp:
            shims = Path(tmp) / 'shims'
            shims.mkdir()
            sort_shim = shims / 'sort'
            sort_shim.write_text('#!/bin/sh\necho sort-forked >&2\nexit 99\n')
            sort_shim.chmod(0o755)
            result = run_bash(
                'declare -A anon=([10]=300 [20]=900 [30]=300 [40]=0 [50]=900)\n'
                'dd_zram_usage() { _dd_anon=${anon[$1]}; }\n%s\n'
                'dd_largest_first 10 20 30 40 50; echo "${_dd_sorted[*]}"\n'
                'dd_largest_first 99; echo "${_dd_sorted[*]}"\n'
                'dd_largest_first; echo "[${_dd_sorted[*]}]"' % source,
                env={'PATH': f'{shims}:/usr/bin:/bin'},
            )
            proc = Path(tmp) / 'proc'
            (proc / '101').mkdir(parents=True)
            (proc / '102').mkdir(parents=True)
            (proc / '102/status').write_text('RssAnon: 512 kB\nVmSwap: 0 kB\n')
            usage_src = function_source('dd_zram_usage').replace('/proc/$_p/status', str(proc) + '/$_p/status')
            real_result = run_bash(
                f'{usage_src}\n{source}\n_dd_anon=999\ndd_largest_first 101 102; echo "${{_dd_sorted[*]}}|$_dd_anon"',
                env={'PATH': f'{shims}:/usr/bin:/bin'},
            )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        self.assertEqual(['20 50 10 30 40', '99', '[]'], result.stdout.splitlines())
        self.assertEqual(0, real_result.returncode, real_result.stderr)
        self.assertEqual('', real_result.stderr)
        self.assertEqual('102 101|512', real_result.stdout.strip())

    def test_dd_zram_scan_checks_epic_hidden_environ_without_forking_grep(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            proc = root / 'proc'
            proc.mkdir()
            shims = root / 'shims'
            shims.mkdir()
            grep_shim = shims / 'grep'
            forked = root / 'grep-forked'
            grep_shim.write_text(f'#!/bin/sh\n: > {shlex.quote(str(forked))}\nexit 99\n')
            grep_shim.chmod(0o755)

            fex = '/s/FEX-Emu/usr/bin/FEX'
            self.write_cmd(proc, 8000010, [fex, '/e/EpicGamesLauncher'])
            (proc / '8000010/environ').write_bytes(b'HOME=/root\0DROIDDECK_EPIC_HIDDEN=1\0')
            self.write_cmd(proc, 8000011, [fex, '/e/WebKitWebProcess'])
            (proc / '8000011/environ').write_bytes(b'LANG=C\0DROIDDECK_EPIC_HIDDEN=1')
            self.write_cmd(proc, 8000012, [fex, '/e/OtherApp'])
            (proc / '8000012/environ').write_bytes(b'DROIDDECK_EPIC_HIDDEN=10\0FOO=DROIDDECK_EPIC_HIDDEN=1\0')
            self.write_cmd(proc, 8000013, [fex, '/e/MissingEnv'])

            source = scan_source().replace('/proc/[0-9]*', str(proc) + '/[0-9]*')
            result = run_bash(source + '\ndd_zram_scan\necho "${_dd_pids[*]}|${_dd_others[*]}"',
                              env={'PATH': f'{shims}:/usr/bin:/bin'})
            grep_forked = forked.exists()
        self.assertFalse(grep_forked)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        self.assertEqual('8000010 8000011|8000012 8000013', result.stdout.strip())

    def test_watch_processes_counts_session_log_lines_incrementally_across_partial_lines(self):
        text = SCRIPT.read_text()
        start = text.index('watch_processes() {')
        end = text.index('\n}\n', start) + 2
        fn = text[start:end]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            proc = root / 'proc'
            proc.mkdir()
            dbg = root / 'dbg'
            dbg.mkdir()
            harness = f"""
DD_DEBUG_DIR={shlex.quote(str(dbg))}
tick=0
nap() {{
  tick=$((tick + 1))
  case $tick in
    1)
      printf 'line1\\nline2\\n' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1001
      printf 'proc1\\n' > {shlex.quote(str(proc))}/1001/comm
      printf 'cmd1\\0' > {shlex.quote(str(proc))}/1001/cmdline
      ;;
    2)
      printf 'part' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1002
      printf 'proc2\\n' > {shlex.quote(str(proc))}/1002/comm
      printf 'cmd2\\0' > {shlex.quote(str(proc))}/1002/cmdline
      ;;
    3)
      mkdir -p {shlex.quote(str(proc))}/1003
      printf 'proc3\\n' > {shlex.quote(str(proc))}/1003/comm
      printf 'cmd3\\0' > {shlex.quote(str(proc))}/1003/cmdline
      ;;
    4)
      printf 'ial\\n' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1004
      printf 'proc4\\n' > {shlex.quote(str(proc))}/1004/comm
      printf 'cmd4\\0' > {shlex.quote(str(proc))}/1004/cmdline
      ;;
    5)
      printf 'abc\\0xyz\\n' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1005
      printf 'proc5\\n' > {shlex.quote(str(proc))}/1005/comm
      printf 'cmd5\\0' > {shlex.quote(str(proc))}/1005/cmdline
      ;;
    6)
      printf '\\0' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1006
      printf 'proc6\\n' > {shlex.quote(str(proc))}/1006/comm
      printf 'cmd6\\0' > {shlex.quote(str(proc))}/1006/cmdline
      ;;
    7)
      mkdir -p {shlex.quote(str(proc))}/1007
      printf 'proc7\\n' > {shlex.quote(str(proc))}/1007/comm
      printf 'cmd7\\0' > {shlex.quote(str(proc))}/1007/cmdline
      ;;
    8)
      printf '\\nnext\\n\\0' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1008
      printf 'proc8\\n' > {shlex.quote(str(proc))}/1008/comm
      printf 'cmd8\\0' > {shlex.quote(str(proc))}/1008/cmdline
      ;;
    9)
      printf 'more\\ntail' >> "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1009
      printf 'proc9\\n' > {shlex.quote(str(proc))}/1009/comm
      printf 'cmd9\\0' > {shlex.quote(str(proc))}/1009/cmdline
      ;;
    10)
      mv -f "$DD_DEBUG_DIR/session.log" "$DD_DEBUG_DIR/session.log.1"
      printf 'fresh1\\nfresh2\\n' > "$DD_DEBUG_DIR/session.log"
      mkdir -p {shlex.quote(str(proc))}/1010
      printf 'proc10\\n' > {shlex.quote(str(proc))}/1010/comm
      printf 'cmd10\\0' > {shlex.quote(str(proc))}/1010/cmdline
      ;;
    *) i=360 ;;
  esac
}}
{fn.replace('/proc/[0-9]*', str(proc) + '/[0-9]*').replace('${p#/proc/}', '${p##*/}')}
watch_processes
echo kept >&2
"""
            result = run_bash(harness)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn('kept', result.stderr)
            rows = [line.split('\t') for line in (dbg / 'processes.txt').read_text().splitlines()[1:]]
        got = [(r[2], int(r[1])) for r in rows]
        self.assertEqual(
            [('1001', 2), ('1002', 3), ('1003', 3), ('1004', 3), ('1005', 4),
             ('1006', 5), ('1007', 5), ('1008', 7), ('1009', 8), ('1010', 2)],
            got,
        )

    @staticmethod
    def write_cmd(root, pid, args):
        proc = root / str(pid)
        proc.mkdir()
        (proc / 'cmdline').write_bytes(b'\0'.join(arg.encode() for arg in args) + b'\0')


if __name__ == '__main__':
    unittest.main()
