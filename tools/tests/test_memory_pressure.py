from pathlib import Path
import shlex
import tempfile
import unittest

from tools.tests.test_client_zram_focus import STATE, function_source, run_bash

MB = 1024


class MemoryPressureTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def sample(self, available=3000, total=7168, stall=0, zram=(6144, 0), other=(4096, 0), stored=None, swapped_in=None):
        lines = [f'MemTotal: {total * MB} kB', f'MemAvailable: {available * MB} kB',
                 f'SwapTotal: {(zram[0] + other[0]) * MB} kB',
                 f'SwapFree: {(zram[0] - zram[1] + other[0] - other[1]) * MB} kB']
        swaps = ['Filename Type Size Used Priority']
        if zram[0]:
            swaps.append(f'/dev/block/zram0 partition {zram[0] * MB} {zram[1] * MB} 100')
        if other[0]:
            swaps.append(f'/data/swap/swapfile file {other[0] * MB} {other[1] * MB} 50')
        text = "printf '%s\\n' " + ' '.join(f"'{line}'" for line in lines) + f" > {self.root}/meminfo\n"
        text += "printf '%s\\n' " + ' '.join(f"'{line}'" for line in swaps) + f" > {self.root}/swaps\n"
        text += f"echo 'some avg10=0.00 avg60=0.00 avg300=0.00 total={stall}' > {self.root}/pressure\n"
        if swapped_in is None:
            text += f'rm -f {self.root}/vmstat\n'
        else:
            text += f"printf '%s\\n' 'pgfault 9' 'pswpin {swapped_in * MB // 4}' 'pswpout 7' > {self.root}/vmstat\n"
        if stored is None:
            text += f'rm -f {self.root}/mm_stat\n'
        else:
            text += f'echo "{stored[0] << 20} {stored[1] << 20} {stored[1] << 20} 0 0 0 0 0 0" > {self.root}/mm_stat\n'
        return text

    def run_policy(self, body, *names):
        functions = '\n'.join(function_source(name) for name in ('dd_memory_read', 'dd_memory_need') + names)
        for name in ('meminfo', 'swaps', 'pressure/memory', 'vmstat'):
            functions = functions.replace('/proc/' + name, str(self.root / name.split('/')[0]))
        functions = functions.replace('/sys/block/zram0/mm_stat', str(self.root / 'mm_stat'))
        functions = functions.replace('/tmp/.dd-zram', str(self.root / 'ctl'))
        result = run_bash(('NOW=0\nset -u\n' + STATE + functions + '\n' + body).replace('SECONDS', 'NOW'))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        return result.stdout.splitlines()

    def test_the_floor_follows_device_memory_within_limits(self):
        body = ''.join(self.sample(total=total) + 'dd_memory_read; echo $((_dd_floor / 1024))\n'
                       for total in (3584, 7168, 15360, 24576))
        self.assertEqual(['640', '896', '1920', '2048'], self.run_policy(body))

    def test_proc_counter_names_and_values_must_match_whole_fields(self):
        sample = self.sample() + f'rm -f {self.root}/swaps\n'
        sample += ("printf '%s\\n' 'MemTotal: 7340032 kB' 'OldMemAvailable: 9999 kB' "
                   "' MemAvailable:    1234 kB' 'SwapFree: 45678bad' 'SwapTotal: 500000 kB' "
                   f"> {self.root}/meminfo\n")
        sample += f"printf '%s\\n' 'xpswpin 99' 'pswpin  8 ' 'pswpout 17' > {self.root}/vmstat\n"
        show = 'dd_memory_read; echo "$_dd_mem_total $_dd_available $_dd_sample_in $_dd_swap_room"\n'
        missing = f'rm -f {self.root}/meminfo {self.root}/vmstat\nNOW=1\n'
        self.assertEqual(['7340032 1234 32 -200000', '0 -1 32 -131072'],
                         self.run_policy(sample + '_dd_page_kb=4\n' + show + missing + show))

    def test_game_start_samples_faster_without_scanning_processes_more_often(self):
        body = """
dd_zram_scan() { _dd_game=$game; echo scan:$NOW; }
dd_game_focused() { :; }
dd_memory_relieve() { _dd_need=0; }
dd_memory_note() { :; }
dd_client_readback() { :; }
sample() { dd_memory_tick; dd_memory_poll_interval; echo "$NOW:$_dd_poll_seconds"; }
game=0; sample
NOW=5 game=1; sample
NOW=6; sample
NOW=94; sample
NOW=95; sample
NOW=100 game=0; sample
NOW=105 game=1; sample
"""
        self.assertEqual(
            ['scan:0', '0:5', 'scan:5', '5:1', '6:1', 'scan:94', '94:1',
             '95:5', 'scan:100', '100:5', 'scan:105', '105:1'],
            self.run_policy(self.sample() + body, 'dd_memory_scan_due', 'dd_memory_tick', 'dd_memory_poll_interval'),
        )

    def test_startup_burst_reaches_client_reclaim_before_swap_reserve_is_hit(self):
        for launch_window, expected in (
            (0, ['sample:0', 'sample:5',
                 'step:memory: available 720 MB and zRAM has no room left']),
            (90, ['sample:0', 'sample:1', 'trim:2:1024:10 20']),
        ):
            with self.subTest(launch_window=launch_window):
                body = (
                    f'_dd_launch_poll_until={launch_window}; NOW=0\n'
                    + self.sample(total=11162, available=5500)
                    + 'echo "sample:$NOW"; dd_memory_read; dd_memory_need; dd_memory_relieve; dd_memory_poll_interval\n'
                      'NOW=$_dd_poll_seconds; echo "sample:$NOW"; if [ "$NOW" = 1 ]; then\n'
                    + self.sample(total=11162, available=4400)
                    + 'else\n'
                    + self.sample(total=11162, available=720, zram=(6144, 5800))
                    + 'fi; dd_memory_read; dd_memory_need; dd_memory_relieve\n'
                )
                self.assertEqual(expected, self.run_policy(
                    self.RELIEVE + body, 'dd_memory_poll_interval', 'dd_memory_relieve',
                    'dd_largest_first', 'dd_trim_group',
                ))

    def test_bad_memory_read_does_not_poll_faster_during_startup(self):
        self.assertEqual(['5'], self.run_policy(
            '_dd_game=1 _dd_launch_poll_until=90 _dd_available=-1; '
            'dd_memory_poll_interval; echo "$_dd_poll_seconds"\n',
            'dd_memory_poll_interval',
        ))

    def test_the_target_grows_with_how_fast_memory_is_falling(self):
        body = (self.sample(available=3000) + 'dd_memory_read; echo $_dd_rate $((_dd_target / 1024))\n' +
                self.sample(available=2800) + 'NOW=1; dd_memory_read; echo $((_dd_rate / 1024)) $((_dd_target / 1024))\n' +
                'NOW=2; dd_memory_read; echo $((_dd_rate / 1024)) $((_dd_target / 1024))\n' +
                self.sample(available=3400) + 'NOW=3; dd_memory_read; echo $((_dd_rate / 1024))\n')
        self.assertEqual(['0 896', '200 2896', '150 2396', '112'], self.run_policy(body))

    def test_memory_the_monitor_freed_itself_does_not_hide_a_fall(self):
        body = (self.sample(available=2000) + 'dd_memory_read\n_dd_freed=$((300 * 1024))\n' +
                'NOW=2; dd_memory_read; echo $((_dd_rate / 1024)) $_dd_freed\n')
        self.assertEqual(['150 0'], self.run_policy(body))

    def test_two_reads_in_the_same_second_keep_the_sample(self):
        body = (self.sample(available=2000) + 'dd_memory_read\n_dd_freed=4096\n' +
                self.sample(available=1000) + 'dd_memory_read; echo $_dd_rate $_dd_freed $_dd_sample_available\n')
        self.assertEqual([f'0 4096 {2000 * MB}'], self.run_policy(body))

    def test_scan_crossing_a_second_boundary_updates_the_estimator_once(self):
        body = (self.sample(available=1100, stall=10000, swapped_in=20) +
                'NOW=4; dd_memory_read; _dd_rate=$((32 * 1024)); _dd_returned=$((30 * 1024))\n' +
                self.sample(available=1100, stall=30000, swapped_in=25) + '''
dd_zram_scan() { NOW=6; _dd_game=0; }
dd_memory_relieve() { echo "$_dd_sample_at $_dd_rate $_dd_need $_dd_psi $_dd_returned"; }
dd_memory_note() { :; }
dd_client_readback() { :; }
NOW=5; dd_memory_tick
''')
        self.assertEqual([f'6 {24 * MB} {36 * MB} 100 {33 * MB}'],
                         self.run_policy(body, 'dd_memory_scan_due', 'dd_memory_tick'))

    def test_stall_time_becomes_a_share_of_the_interval(self):
        body = (self.sample(stall=1000) + 'dd_memory_read; echo $_dd_psi\n' +
                self.sample(stall=41000) + 'NOW=2; dd_memory_read; echo $_dd_psi\n' +
                'NOW=3; dd_memory_read; echo $_dd_psi\n')
        self.assertEqual(['0', '200', '0'], self.run_policy(body))

    def test_room_counts_zram_only_and_keeps_a_reserve(self):
        body = (self.sample(zram=(6144, 1024)) + 'dd_memory_read; echo $((_dd_swap_room / 1024))\n' +
                self.sample(zram=(6144, 5632)) + 'dd_memory_read; echo $((_dd_swap_room / 1024))\n' +
                self.sample(zram=(0, 0), other=(4096, 1024)) + 'dd_memory_read; echo $((_dd_swap_room / 1024))\n' +
                self.sample(zram=(512, 0), other=(0, 0)) + 'dd_memory_read; echo $((_dd_swap_room / 1024))\n' +
                self.sample(zram=(0, 0), other=(4096, 1024)) + f'rm {self.root}/swaps\n' +
                'dd_memory_read; echo $((_dd_swap_room / 1024))\n')
        self.assertEqual(['2662', '-1945', '-128', '307', '1433'], self.run_policy(body))

    def test_memory_read_back_from_swap_is_remembered_for_half_a_minute(self):
        body = '_dd_page_kb=4\n' + ''.join(
            f'NOW={now}\n' + self.sample(swapped_in=total) + 'dd_memory_read; echo $((_dd_returned / 1024))\n'
            for now, total in ((0, 500), (1, 800), (2, 800), (16, 800), (17, None), (18, 900), (19, 1000), (60, 1000)))
        self.assertEqual(['0', '300', '290', '154', '149', '144', '239', '0'], self.run_policy(body))

    def test_saving_comes_from_what_zram_really_stores(self):
        body = ''.join(self.sample(stored=stored) + 'dd_memory_read; echo $_dd_saving\n'
                       for stored in (None, (32, 30), (1000, 250), (1000, 950), (1000, 20)))
        self.assertEqual(['600', '600', '750', '167', '833'], self.run_policy(body))

    def need(self, available, rate=0, psi=0, total=7168):
        return (self.sample(available=available, total=total) +
                f'dd_memory_read; _dd_rate=$(({rate} * 1024)) _dd_psi={psi}\n'
                '_dd_target=$((_dd_floor + _dd_rate * 10))\n'
                'dd_memory_need; echo $((_dd_need / 1024)) $((_dd_hard / 1024)) $_dd_force\n')

    def test_steady_memory_above_the_floor_needs_nothing(self):
        self.assertEqual(['0 0 0'], self.run_policy(self.need(2000)))

    def test_memory_under_the_floor_must_be_freed(self):
        self.assertEqual(['96 96 0'], self.run_policy(self.need(800)))

    def test_a_slow_fall_is_met_ten_seconds_ahead(self):
        self.assertEqual(['196 0 0'], self.run_policy(self.need(1000, rate=30)))

    def test_a_fast_fall_is_matched_once_memory_is_under_two_fifths(self):
        self.assertEqual(['0 0 0', '200 0 0', '0 0 0'],
                         self.run_policy(self.need(2500, rate=20) + self.need(2500, rate=100) + self.need(4000, rate=100)))

    def test_stalls_only_make_the_projected_shortfall_urgent(self):
        self.assertEqual(['200 0 0', '200 0 0', '0 0 0'],
                         self.run_policy(self.need(2500, rate=100) + self.need(2500, rate=100, psi=100) +
                                         self.need(2000, psi=900)))

    def test_stalls_count_only_the_part_of_the_burst_that_crosses_the_floor(self):
        self.assertEqual(['800 0 0', '896 96 0', '1000 200 0', '1096 200 0', '1296 296 0'],
                         self.run_policy(''.join(self.need(available, rate=100, psi=100)
                                                 for available in (1096, 1000, 896, 800, 600))))

    def test_stall_headroom_uses_the_floor_on_a_12_gb_device(self):
        self.assertEqual(['1008 8 0', '1008 200 0'], self.run_policy(
            self.need(1400, rate=100, psi=99, total=11264) + self.need(1400, rate=100, psi=100, total=11264)))

    def test_half_the_floor_forces(self):
        self.assertEqual(['446 446 0', '456 456 1'], self.run_policy(self.need(450) + self.need(440)))

    RELIEVE = '''
step() { echo "step:$*"; }
dd_session_others() { echo others; _dd_session=(70 80); }
dd_zram_usage() { _dd_anon=0; }
dd_zram_trim() { echo "trim:$1:$(($2 / 1024)):${*:3}"; _dd_trimmed=${paged:-$2}; }
relieve() { dd_memory_read; _dd_returned=${returned:-0}; _dd_rate=$((${2:-0} * 1024)) _dd_target=$((_dd_floor + ${2:-0} * 10240)); dd_memory_need; dd_memory_relieve; }
_dd_pids=(10 20) _dd_client=(10 20) _dd_game=1 _dd_focus=0 _dd_saving=500
'''

    def relieve(self, body):
        return self.run_policy(self.RELIEVE + body, 'dd_memory_relieve', 'dd_memory_note', 'dd_largest_first', 'dd_trim_group', 'dd_game_focused')

    def test_a_fall_trims_the_client_behind_a_game_by_what_zram_gives_back(self):
        self.assertEqual(['trim:2:326:10 20', f'{196 * MB} {334506 * 600 // 1000} 334506'], self.relieve(
            self.sample(available=1000) + 'relieve 1000 30; echo $_dd_need $_dd_freed $_dd_client_out\n'))

    def test_the_client_in_front_is_left_alone_until_memory_is_under_the_floor(self):
        self.assertEqual(['trim:2:160:10 20'], self.relieve(
            self.sample(available=1000) + '_dd_focus=1; relieve 1000 30\n' +
            self.sample(available=800) + 'relieve 800\n'))

    def test_unknown_focus_still_trims_the_client(self):
        self.assertEqual(['trim:2:326:10 20'], self.relieve(self.sample(available=1000) + '_dd_focus=2; relieve 1000 30\n'))

    def test_the_client_is_not_trimmed_right_after_it_was_read_back(self):
        self.assertEqual(['trim:2:326:10 20'], self.relieve(
            self.sample(available=1000) + f'returned={255 * MB}\nNOW=100 _dd_back_at=80; relieve 1000 30\nNOW=110; relieve 1000 30\n'))

    def test_without_a_game_only_the_floor_trims(self):
        self.assertEqual(['trim:2:160:10 20'], self.relieve(
            self.sample(available=1000) + '_dd_game=0 _dd_focus=1; relieve 1000 30\n' +
            self.sample(available=800) + 'relieve 800\n'))

    def test_startup_stalls_keep_the_game_resident_while_the_client_can_be_trimmed(self):
        self.assertEqual(['trim:2:333:10 20'], self.relieve(
            self.sample(available=2500) + 'dd_memory_read; paged=0; NOW=1\n' +
            self.sample(available=2400, stall=20000) + 'dd_memory_read; dd_memory_need; dd_memory_relieve\n'))

    def test_the_session_gives_what_the_client_could_not(self):
        self.assertEqual(['trim:2:660:10 20', 'others', 'trim:2:256:70 80', 'trim:2:660:10 20', 'trim:2:256:70 80'],
                         self.relieve(self.sample(available=500) + f'paged={128 * MB}; relieve 500\nNOW=1; relieve 500\n'))

    def test_the_session_trims_when_falling_fast_near_the_floor_and_client_is_not_enough(self):
        self.assertEqual(['trim:2:866:10 20', 'others', 'trim:2:256:70 80'], self.relieve(
            self.sample(available=2400, total=15360) + f'paged={128 * MB}; relieve 2400 100\n'))

    def test_the_session_does_not_trim_when_falling_fast_near_the_floor_and_client_is_in_front(self):
        self.assertEqual([], self.relieve(
            self.sample(available=2400, total=15360) + f'_dd_focus=1\npaged={128 * MB}; relieve 2400 100\n'))

    def test_the_session_is_left_alone_at_one_and_a_half_times_the_floor(self):
        self.assertEqual(['trim:2:333:10 20'], self.relieve(
            self.sample(available=2880, total=15360) + f'paged={128 * MB}; relieve 2880 100\n'))

    def test_the_session_is_left_alone_when_the_client_covers_a_hard_shortfall(self):
        self.assertEqual(['trim:2:1024:10 20'], self.relieve(
            self.sample(available=1900, total=15360) + f'paged={400 * MB}; relieve 1900 100\n'))

    def test_the_session_gets_what_the_client_left_of_the_pass(self):
        self.assertEqual(['trim:3:1024:10 20', 'others', 'trim:3:24:70 80'], self.relieve(
            self.sample(available=100) + f'paged={1000 * MB}; relieve 100\n'))

    def test_memory_that_keeps_coming_back_is_taken_off_what_a_pass_may_move(self):
        self.assertEqual(['trim:2:660:10 20', 'others', 'trim:2:156:70 80', 'trim:2:660:10 20', 'trim:2:24:10 20'], self.relieve(
            self.sample(available=500) + f'paged={256 * MB}\nreturned={100 * MB}; relieve 500\n' +
            f'NOW=1 returned={300 * MB}; relieve 500\nNOW=2 returned={1000 * MB}; relieve 500\n'))

    def test_forcing_moves_memory_whatever_came_back(self):
        self.assertEqual(['trim:3:993:10 20', 'others', 'trim:3:993:70 80'], self.relieve(
            self.sample(available=300) + f'paged=0 returned={2048 * MB}; relieve 300\n'))

    def test_the_session_is_scanned_again_after_a_new_process_scan(self):
        self.assertEqual(['others', 'others'], [line for line in self.relieve(
            self.sample(available=500) + f'paged={256 * MB}; relieve 500\n_dd_scan_at=5; relieve 500\n') if line == 'others'])

    def test_forcing_ignores_heat_once_in_ten_seconds(self):
        lines = self.relieve(self.sample(available=300) + 'paged=0\nrelieve 300\nNOW=5; relieve 300\nNOW=10; relieve 300\n')
        self.assertEqual(['3', '3', '2', '2', '3', '3'], [line.split(':')[1] for line in lines if line.startswith('trim')])
        self.assertIn('trim:3:993:70 80', lines)

    def trims(self, body):
        return [line.split(':')[2] for line in self.relieve(body) if line.startswith('trim') and line.endswith('10 20')]

    def test_passes_that_free_little_come_further_and_further_apart(self):
        passes = ''.join(f'NOW={now}; relieve 500; echo at:{now}\n' for now in (0, 4, 5, 14, 15, 34, 35))
        lines = self.relieve(self.sample(available=500) + f'paged={8 * MB}\n' + passes)
        self.assertEqual(['0', '5', '15', '35'],
                         [after.split(':')[1] for line, after in zip(lines, lines[1:] + ['']) if line == 'trim:2:256:70 80'])

    def test_the_wait_between_passes_stops_at_a_minute(self):
        self.assertEqual(['60 195'], self.relieve(
            self.sample(available=500) + f'paged={8 * MB}\nfor NOW in 0 5 15 35 75 135; do relieve 500; done > /dev/null\n'
            'echo $_dd_rest $_dd_rest_until\n'))

    def test_a_pass_that_frees_enough_is_followed_at_once(self):
        self.assertEqual(['660', '660'], self.trims(
            self.sample(available=500) + f'paged={128 * MB}; relieve 500\nNOW=1; relieve 500\n'))

    def test_memory_that_keeps_falling_ends_the_wait(self):
        self.assertEqual(['326', '526'], self.trims(
            self.sample(available=700) + f'paged={8 * MB}; relieve 700\nNOW=1; relieve 700\n' +
            self.sample(available=600) + 'NOW=2; relieve 600\n' + self.sample(available=580) + 'NOW=3; relieve 580\n'))

    def test_forcing_does_not_wait(self):
        self.assertEqual(['993', '993'], self.trims(
            self.sample(available=300) + 'paged=0\nrelieve 300\nNOW=1; relieve 300\n'))

    def test_the_wait_is_forgotten_once_memory_is_back(self):
        self.assertEqual(['660', '660'], self.trims(
            self.sample(available=500) + f'paged={8 * MB}; relieve 500\n' +
            self.sample(available=3000) + 'NOW=1; relieve 3000\n' + self.sample(available=500) + 'NOW=2; relieve 500\n'))

    def test_trims_stop_at_the_room_zram_has(self):
        self.assertEqual(['trim:2:100:10 20', 'step:memory: available 800 MB and zRAM has no room left'], self.relieve(
            self.sample(available=800, zram=(6144, 3586)) + 'relieve 800\n' +
            self.sample(available=800, zram=(6144, 3710)) + 'relieve 800\nNOW=30; relieve 800\n'))

    def focused_game(self, focused_app=400):
        launch_dir = self.root / 'launch'
        (launch_dir / 'agent').mkdir(parents=True, exist_ok=True)
        (launch_dir / 'agent' / 'focus.json').write_text(f'{{"focusedApp":{focused_app}}}\n')
        return f'DD_LAUNCH_DIR={shlex.quote(str(launch_dir))} _dd_apps=" 400 " _dd_game=1 _dd_focus=0\n'

    def test_forced_reclaim_can_trim_client_past_two_fifths_reserve_when_available_is_critical(self):
        self.assertEqual(['trim:3:826:10 20'], self.relieve(
            self.focused_game() + self.sample(total=7168, available=400, zram=(6144, 4200)) + f'paged={128 * MB}; relieve 400\n'))
        self.assertEqual(['trim:3:1024:10 20'], self.relieve(
            self.focused_game() + self.sample(total=11264, available=480, zram=(6144, 4200)) + f'paged={128 * MB}; relieve 480\n'))

    def test_forced_reclaim_can_trim_client_past_two_fifths_reserve_during_stalls_on_12_gb(self):
        self.assertEqual(['trim:3:1024:10 20'], self.relieve(
            self.focused_game() + self.sample(total=11264, available=650, zram=(6144, 4200)) +
            'dd_memory_read; _dd_psi=100; _dd_rate=0 _dd_target=$_dd_floor; dd_memory_need; dd_memory_relieve\n'))

    def test_forced_reclaim_keeps_two_fifths_reserve_without_critical_headroom_or_stalls(self):
        self.assertEqual(['step:memory: available 650 MB and zRAM has no room left'], self.relieve(
            self.focused_game() + self.sample(total=11264, available=650, zram=(6144, 4200)) + 'relieve 650\n'))

    def test_forced_reclaim_excludes_added_background_programs_past_two_fifths_reserve(self):
        added = self.focused_game() + '_dd_pids=(10 20 30) _dd_client=(10 20)\n'
        self.assertEqual(['trim:3:826:10 20'], self.relieve(
            added + self.sample(total=7168, available=400, zram=(6144, 4200)) + f'paged={128 * MB}; relieve 400\n'))
        self.assertEqual(['trim:3:100:10 20 30', 'trim:3:726:10 20'], self.relieve(
            added + 'dd_game_windows() { _dd_front=([99]=1); _dd_blind=0; }\n'
            'dd_behind_game() { [ "$1" = 30 ]; }\n'
            + self.sample(total=7168, available=400, zram=(6144, 3586)) + 'relieve 400\n'))

    def test_forced_reclaim_requires_confirmed_background_client(self):
        for state in ('_dd_game=1 _dd_focus=1', '_dd_game=0 _dd_focus=1', '_dd_game=0 _dd_focus=0', '_dd_game=1 _dd_focus=2'):
            with self.subTest(state=state):
                self.assertEqual(['step:memory: available 400 MB and zRAM has no room left'], self.relieve(
                    self.focused_game() + f'{state}\n' + self.sample(total=7168, available=400, zram=(6144, 4200)) + 'relieve 400\n'))

    def test_forced_reclaim_rechecks_live_focus_before_past_two_fifths_reserve(self):
        self.assertEqual(['step:memory: available 400 MB and zRAM has no room left'], self.relieve(
            self.focused_game(focused_app=769) + self.sample(total=7168, available=400, zram=(6144, 4200)) + 'relieve 400\n'))
        self.assertEqual(['step:memory: available 400 MB and zRAM has no room left'], self.relieve(
            'DD_DESKTOP=1 ' + self.focused_game() + self.sample(total=7168, available=400, zram=(6144, 4200)) + 'relieve 400\n'))
        self.assertEqual(['step:memory: available 400 MB and zRAM has no room left'], self.relieve(
            'unset DD_LAUNCH_DIR\n' + self.sample(total=7168, available=400, zram=(6144, 4200)) + 'relieve 400\n'))
        self.assertEqual(['trim:3:826:10 20'], self.relieve(
            self.focused_game() + self.sample(total=7168, available=400, zram=(6144, 4200)) + f'paged={128 * MB}; relieve 400\n'))
        self.assertEqual(['trim:3:100:10 20'], self.relieve(
            self.focused_game() +
            'dd_zram_trim() { echo "trim:$1:$(($2 / 1024)):${*:3}"; _dd_trimmed=$2; '
            'printf \'{"focusedApp":769}\\n\' > "$DD_LAUNCH_DIR/agent/focus.json"; }\n' +
            self.sample(total=7168, available=400, zram=(6144, 3586)) + 'relieve 400\n'))

    def test_forced_reclaim_still_stops_at_one_eighth_reserve(self):
        self.assertEqual(['step:memory: available 400 MB and zRAM has no room left'], self.relieve(
            self.focused_game() + self.sample(total=7168, available=400, zram=(6144, 5500)) + 'relieve 400\n'))

    def test_small_trims_are_not_logged(self):
        self.assertEqual(['step:memory: available 1000 MB, falling 30 MB/s, compressed 20 MB of the client and 0 MB of the session'],
                         [line for line in self.relieve(
                             self.sample(available=1000) + f'returned={255 * MB} paged={10 * MB}\nrelieve 1000 30; dd_memory_note\n'
                             'NOW=1; relieve 1000 30; dd_memory_note\nNOW=2; dd_memory_note\n')
                          if line.startswith('step')])

    TRIM = '''
declare -A anon=() reply=() born=()
nap() { :; }
dd_pid_key() { _dd_key=$1.${born[$1]:-0}; }
dd_zram_usage() { _dd_anon=${anon[$1]}; }
kill() {
  echo "signal:$2:$(< "$ROOT/ctl")"
  case ${reply[$2]} in
    deaf) ;;
    gone) return 1 ;;
    *) printf %s "${reply[$2]}" > "$ROOT/ctl.trim.$2" ;;
  esac
}
'''

    def trim(self, body):
        return self.run_policy(f'ROOT={self.root}\n' + self.TRIM + body + '\nls "$ROOT"; cat "$ROOT/ctl"', 'dd_memory_relieved', 'dd_zram_trim')

    def test_a_trim_spends_its_budget_across_processes_in_order(self):
        self.assertEqual(['signal:10:2 100000', 'signal:20:2 60000', '100000', 'ctl', '2 0'], self.trim('''
anon=([10]=500000 [20]=500000 [30]=500000) reply=([10]=40000 [20]=60000 [30]=1)
dd_zram_trim 2 100000 10 20 30
echo $_dd_trimmed'''))

    def test_focus_is_checked_again_before_each_added_process_is_signalled(self):
        self.assertEqual(['signal:10:2 100000', 'focus', 'focus', 'signal:30:2 99999', '2', 'ctl', '2 0'], self.trim('''
declare -A behind=([20]=1 [30]=1)
dd_game_windows() { echo focus; }
dd_behind_game() { [ -n "${behind[$1]:-}" ]; }
kill() { echo "signal:$2:$(< "$ROOT/ctl")"; unset "behind[20]"; printf 1 > "$ROOT/ctl.trim.$2"; }
anon=([10]=500000 [20]=500000 [30]=500000)
_dd_added=([20]=1 [30]=1)
dd_zram_trim 2 100000 10 20 30
echo $_dd_trimmed'''))

    def test_a_trim_skips_small_and_gone_processes_and_stops_when_little_is_left(self):
        self.assertEqual(['signal:20:3 50000', 'signal:30:3 50000', 'signal:40:3 50000', '47000', 'ctl', '2 0'], self.trim('''
anon=([10]=4096 [20]=500000 [30]=500000 [40]=500000 [50]=500000) reply=([20]=gone [30]=0 [40]=47000 [50]=1)
dd_zram_trim 3 50000 10 20 30 40 50
echo $_dd_trimmed'''))

    def test_a_process_that_never_answers_is_left_alone_for_a_minute(self):
        self.assertEqual(['signal:10:2 9000', 'signal:20:2 9000', '500', 'signal:20:2 9000', 'signal:10:2 9000',
                          'signal:20:2 9000', 'ctl', '2 0'], self.trim('''
anon=([10]=500000 [20]=500000) reply=([10]=deaf [20]=500)
dd_zram_trim 2 9000 10 20
echo $_dd_trimmed
NOW=59 _dd_pass_at=59; dd_zram_trim 2 9000 10 20
NOW=60 _dd_pass_at=60; dd_zram_trim 2 9000 10 20'''))

    def test_a_new_process_with_a_silent_ones_number_is_asked(self):
        self.assertEqual(['signal:10:2 9000', 'signal:10:2 9000', '1', 'ctl', '2 0'], self.trim('''
anon=([10]=500000) reply=([10]=deaf)
dd_zram_trim 2 9000 10
NOW=5 _dd_pass_at=5; dd_zram_trim 2 9000 10
born[10]=7
dd_zram_trim 2 9000 10
NOW=62 _dd_pass_at=62 anon=(); dd_zram_trim 2 9000
echo ${#_dd_deaf[@]}'''))

    def test_one_pass_waits_five_seconds_in_all(self):
        self.assertEqual(['signal:10:2 9000', 'signal:20:2 9000', 'ctl', '2 0'], self.trim('''
anon=([10]=500000 [20]=500000 [30]=500000) reply=([10]=- [20]=deaf [30]=deaf)
_dd_polls=215
dd_zram_trim 2 9000 10
dd_zram_trim 2 9000 20 30'''))

    def test_one_pass_ends_six_seconds_after_it_began_however_slow_the_polls(self):
        self.assertEqual(['signal:10:2 9000', '6', 'ctl', '2 0'], self.trim('''
anon=([10]=500000 [20]=500000) reply=([10]=deaf [20]=500)
nap() { NOW=$((NOW + 1)); }
dd_zram_trim 2 9000 10 20
echo $_dd_polls'''))

    def test_a_trim_stops_once_memory_is_back_where_it_should_be(self):
        self.assertEqual(['signal:10:2 9000', '500', 'signal:10:2 9000', 'signal:20:2 8500', '1000', 'ctl', 'meminfo', '2 0'],
                         self.trim('''
anon=([10]=500000 [20]=500000) reply=([10]=500 [20]=500)
available() { echo "MemAvailable: $1 kB" > "$ROOT/meminfo"; }
signal=$(declare -f kill)
eval "raw_${signal}"
kill() { raw_kill "$@"; available $((after)); }
available 800000
_dd_goal=900000 after=900000
dd_zram_trim 2 9000 10 20
echo $_dd_trimmed
available 800000
after=899999
dd_zram_trim 2 9000 10 20
echo $_dd_trimmed'''))

    def test_a_held_control_file_keeps_its_acknowledgements(self):
        self.assertEqual(['signal:10:2 9000', 'ctl', 'ctl.hold', 'ctl.trim.10', '2 9000'], self.trim('''
anon=([10]=500000)
kill() { echo "signal:$2:$(< "$ROOT/ctl")"; : > "$ROOT/ctl.hold"; printf 1 > "$ROOT/ctl.trim.$2"; }
dd_zram_trim 2 9000 10'''))

    def test_a_trim_leaves_the_acknowledgement_of_a_suspend_page_out_alone(self):
        self.assertEqual(['signal:10:2 9000', 'ctl', 'ctl.ack.10', '2 0'], self.trim('''
anon=([10]=500000) reply=([10]=9000)
: > "$ROOT/ctl.ack.10"
dd_zram_trim 2 9000 10'''))

    READBACK = '''
step() { echo "step:$*"; }
kill() { echo "signal:$*:$(< "$ROOT/ctl")"; }
dd_zram_usage() { _dd_swap=$((swap * 1024)); }
back() { dd_memory_read; _dd_rate=0 _dd_target=$_dd_floor; dd_client_readback; }
_dd_pids=(10 20 30) _dd_client=(10 20) _dd_game=0 _dd_client_out=4096 _dd_trim_at=0 swap=400 NOW=30
'''

    def readback(self, body):
        return self.run_policy(f'ROOT={self.root}\n' + self.READBACK + body, 'dd_client_readback')

    def test_the_client_is_read_back_once_memory_can_hold_it_with_a_floor_to_spare(self):
        self.assertEqual(['step:memory: available 2192 MB, reading 400 MB of the client back', 'signal:-URG 10 20:0',
                          f'0 {-400 * MB * 600 // 1000} 30'], self.readback(
            self.sample(available=2191) + 'back\n' + self.sample(available=2192) + 'back\n' +
            'echo $_dd_client_out $_dd_freed $_dd_back_at\nback\n'))

    def test_nothing_is_read_back_right_after_a_trim(self):
        self.assertEqual([], self.readback(self.sample(available=4000) + 'NOW=29; back\n'))

    def test_a_running_game_keeps_the_client_compressed_until_the_client_is_in_front(self):
        self.assertEqual(['signal:-URG 10 20:0'], [line for line in self.readback(
            self.sample(available=4000) + '_dd_game=1\nback\n_dd_away=27; back\n_dd_away=25; back\n')
            if line.startswith('signal')])

    def test_a_client_the_kernel_already_brought_back_needs_no_request(self):
        self.assertEqual(['0'], self.readback(self.sample(available=4000) + 'swap=8; back; echo $_dd_client_out\n'))


if __name__ == '__main__':
    unittest.main()
