import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


SESSION = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-session'


class SessionCpuTest(unittest.TestCase):
    def cores(self, mode, cpus='', pin='1'):
        function = re.search(r'^program_cores\(\) \{\n.*?^\}\n', SESSION.read_text(), re.M | re.S).group(0)
        script = '''
set -u
taskset() { echo 'unexpected taskset invocation' >&2; return 1; }
cat() {
  case "$1" in
    */cpu[0-5]/cpufreq/*) echo 3630000 ;;
    */cpu[67]/cpufreq/*) echo 4610000 ;;
    *) return 1 ;;
  esac
}
'''
        paths = ' '.join(f'/sys/devices/system/cpu/cpu{i}/cpufreq/cpuinfo_max_freq' for i in range(8))
        function = function.replace('/sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq', paths)
        env = dict(os.environ, mode=mode, DD_GAME_CPUS=cpus, DD_PIN_CORES=pin)
        result = subprocess.run(['bash', '-c', script + function + '\nprogram_cores\n'],
                                env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', result.stderr)
        return result.stdout.strip()

    def test_run_with_all_cores_leaves_scheduling_unrestricted(self):
        self.assertEqual('', self.cores('run'))

    def test_run_preserves_an_explicit_core_selection(self):
        self.assertEqual('1,2,3,4,5,6,7', self.cores('run', '1,2,3,4,5,6,7'))

    def test_disabled_pinning_takes_precedence_over_explicit_cores(self):
        self.assertEqual('', self.cores('run', '6,7', pin='0'))

    def test_desktop_keeps_its_fast_core_default(self):
        self.assertEqual('6,7', self.cores('lxqt'))

    def test_desktop_preserves_an_explicit_core_selection(self):
        self.assertEqual('0,1,2', self.cores('lxqt', '0,1,2'))

    def client_pinned(self, cmdline, auto=None):
        function = re.search(r'^client_pin_target\(\) \{\n.*?^\}\n', SESSION.read_text(), re.M | re.S).group(0)
        env = dict(os.environ)
        if auto is None:
            env.pop('DD_CLIENT_CPUS_AUTO', None)
        else:
            env['DD_CLIENT_CPUS_AUTO'] = auto
        result = subprocess.run(['bash', '-c', function + '\nclient_pin_target "$1"\n', '_', cmdline],
                                env=env, capture_output=True, text=True, timeout=10)
        return result.returncode == 0

    def test_auto_client_isolation_skips_gamescope(self):
        for cmd in ('/home/deck/steamwebhelper', '/usr/bin/steamrtarm64/steam', '/usr/bin/steamrt64/steam'):
            self.assertTrue(self.client_pinned(cmd, auto='1'), cmd)
            self.assertTrue(self.client_pinned(cmd, auto='0'), cmd)
        self.assertFalse(self.client_pinned('/usr/local/bin/gamescope', auto='1'))
        self.assertTrue(self.client_pinned('/usr/local/bin/gamescope', auto='0'))
        self.assertTrue(self.client_pinned('/usr/local/bin/gamescope'))
        self.assertFalse(self.client_pinned('Z:\\games\\SlimeRancher.exe', auto='1'))

    def test_steam_reaper_detection_is_limited_to_game_launches(self):
        function = re.search(r'^steam_reaper_target\\(\\) \\{\\n.*?^\\}\\n', SESSION.read_text(), re.M | re.S).group(0)
        script = function + '\\nsteam_reaper_target "$1" "$2"\\n'
        def matches(executable, arg):
            result = subprocess.run(['bash', '-c', script, '_', executable, arg],
                                    capture_output=True, text=True, timeout=10)
            return result.returncode == 0
        self.assertTrue(matches('/usr/lib/steam/reaper', 'SteamLaunch'))
        self.assertFalse(matches('/usr/lib/steam/reaper', 'Steam'))
        self.assertFalse(matches('/usr/bin/steam', 'SteamLaunch'))

    def test_process_descendant_walk_handles_comm_with_spaces_and_parentheses(self):
        function = re.search(r'^proc_parent_pid\\(\\) \\{\\n.*?^\\}\\n', SESSION.read_text(), re.M | re.S).group(0)
        descendant = re.search(r'^process_descends_from\\(\\) \\{\\n.*?^\\}\\n', SESSION.read_text(), re.M | re.S).group(0)
        with tempfile.TemporaryDirectory() as root:
            proc = Path(root)
            for pid in (101, 102, 103, 104):
                (proc / str(pid)).mkdir()
            (proc / '101/stat').write_text('101 (steam reaper (SteamLaunch)) S 1 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 123\\n')
            (proc / '102/stat').write_text('102 (game wrapper) S 101 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 124\\n')
            (proc / '103/stat').write_text('103 (native game) S 102 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 125\\n')
            (proc / '104/stat').write_text('104 (unrelated) S 1 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 126\\n')
            script = 'DD_PROC_ROOT="$1"; export DD_PROC_ROOT\\n' + function + descendant + '\\nprocess_descends_from "$2" 101\\n'
            yes = subprocess.run(['bash', '-c', script, '_', root, '103'], capture_output=True, text=True, timeout=10)
            no = subprocess.run(['bash', '-c', script, '_', root, '104'], capture_output=True, text=True, timeout=10)
            self.assertEqual(0, yes.returncode, yes.stderr)
            self.assertNotEqual(0, no.returncode)



if __name__ == '__main__':
    unittest.main()
