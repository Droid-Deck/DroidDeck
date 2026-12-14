import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


SESSION = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-session'
SOURCE = SESSION.read_text()
CLIENT = re.search(r'^install_arm_client\(\) \{\n.*?^\}\n', SOURCE, re.M | re.S).group()
INSTALL = next(line for line in SOURCE.splitlines() if 'install_arm_client ||' in line)
HELPER = re.search(r'^steam_setup_failed\(\) \{\n.*?^\}\n', SOURCE, re.M | re.S).group()
INSTALL_BLOCK = HELPER + CLIENT + 'step() { :; }\n' + INSTALL + '\n'
RUN_GAMESCOPE = re.search(r'^run_gamescope\(\) \(\n.*?^\)\n', SOURCE, re.M | re.S).group()
MARKER = '== steam: the Steam client could not be set up'


class SteamClientSetupFailureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def installer(self, status):
        script = self.root / 'droiddeck-steam-install'
        script.write_text('#!/bin/bash\n'
                          'echo "curl: (35) Recv failure: Connection reset by peer" >&2\n'
                          'exit ' + str(status) + '\n')
        script.chmod(0o755)

    def env(self, **extra):
        base = {k: v for k, v in os.environ.items() if k != 'DD_STEAM_EXIT_FILE'}
        return dict(base, PATH=str(self.root) + os.pathsep + os.environ['PATH'],
                    XDG_RUNTIME_DIR=str(self.root), HOME=str(self.root), XDG_DATA_HOME=str(self.root), **extra)

    def run_block(self, status, exit_file=None):
        self.installer(status)
        extra = {'DD_STEAM_EXIT_FILE': str(exit_file)} if exit_file else {}
        return subprocess.run(['bash', '-c', INSTALL_BLOCK + 'echo continued\n'], env=self.env(**extra),
                              capture_output=True, text=True, timeout=10)

    def test_failed_install_reports_its_status_in_the_exit_file(self):
        exit_file = self.root / 'exit'
        result = self.run_block(1, exit_file)
        self.assertEqual(1, result.returncode)
        self.assertIn(MARKER + ' (status 1)', result.stdout)
        self.assertNotIn('continued', result.stdout)
        self.assertEqual('1\n', exit_file.read_text())

    def test_failed_install_outside_gamescope_still_exits_with_its_status(self):
        result = self.run_block(50)
        self.assertEqual(50, result.returncode)
        self.assertIn(MARKER + ' (status 50)', result.stdout)

    def test_ready_client_continues_without_a_report(self):
        exit_file = self.root / 'exit'
        result = self.run_block(0, exit_file)
        self.assertEqual(0, result.returncode)
        self.assertIn('continued', result.stdout)
        self.assertNotIn(MARKER, result.stdout)
        self.assertFalse(exit_file.exists())

    def run_parallel_setup(self, status=0, worker_status=0, **extra):
        self.installer(status)
        client = self.root / 'Steam/steamrtarm64/steam'
        client.parent.mkdir(parents=True)
        client.touch(mode=0o755)
        manifest = self.root / 'Steam/steamapps/appmanifest_4427310.acf'
        manifest.parent.mkdir()
        manifest.touch()
        start = SOURCE[SOURCE.index('  unset DD_ARM_SETUP'):SOURCE.index('    /usr/local/bin/droiddeck-pipewire start &')]
        barrier = SOURCE[SOURCE.index('    # Finish registry writes'):SOURCE.index('    _dd_compat_env=(')]
        script = HELPER + CLIENT + """
mode=steam
step() { :; }
prepare_arm_client() { return "$worker_status"; }
prepare_arm_library() {
  (sleep 0.05; touch "$HOME/seeded") &
  seed_redists=$!
}
""" + start + """
  fi
  if [ -z "${DD_ARM_WORKER:-}" ]; then echo serial; exit 0; fi
""" + barrier + """
test -f "$HOME/seeded" && echo continued
"""
        return subprocess.run(['bash', '-uc', script], env=self.env(worker_status=str(worker_status), **extra),
                              capture_output=True, text=True, timeout=10)

    def test_existing_arm_client_waits_for_registry_before_continuing(self):
        result = self.run_parallel_setup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('continued', result.stdout)

    def test_early_installer_failure_stops_before_compositor(self):
        result = self.run_parallel_setup(status=42)
        self.assertEqual(42, result.returncode, result.stderr)
        self.assertFalse((self.root / 'seeded').exists())

    def test_worker_failure_reaches_the_compositor_exit_file(self):
        exit_file = self.root / 'exit'
        result = self.run_parallel_setup(worker_status=43, DD_STEAM_EXIT_FILE=str(exit_file))
        self.assertEqual(43, result.returncode, result.stderr)
        self.assertEqual('43\n', exit_file.read_text())

    def test_pending_repair_keeps_serial_setup(self):
        (self.root / '.dd-steam-repair').touch()
        result = self.run_parallel_setup()
        self.assertEqual('serial', result.stdout.strip())

    def test_failed_install_survives_successful_compositor_shutdown(self):
        self.installer(1)
        compositor = self.root / 'gamescope'
        compositor.write_text('#!/bin/bash\n"$@"\nexit 0\n')
        compositor.chmod(0o755)
        child = self.root / 'session-child'
        child.write_text('#!/bin/bash\n' + INSTALL_BLOCK + 'exit 0\n')
        child.chmod(0o755)
        result = subprocess.run(['bash', '-c', RUN_GAMESCOPE + '\nrun_gamescope "$@"', 'session', str(child)],
                                env=self.env(), capture_output=True, text=True, timeout=10)
        self.assertEqual(1, result.returncode)
        self.assertIn(MARKER, result.stdout)
        self.assertEqual(list(self.root.glob('droiddeck-steam-exit.??????')), [])


if __name__ == '__main__':
    unittest.main()
