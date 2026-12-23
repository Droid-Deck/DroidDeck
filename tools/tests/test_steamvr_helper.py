import hashlib
import io
import os
import fcntl
import json
import shlex
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from pathlib import Path


SOURCE = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-steamvr'


class SteamVrHelperTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.compiler_output = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.compiler_output.cleanup)
        cls.scheduling = Path(cls.compiler_output.name) / 'libdroiddeck_vr_scheduling.so'
        source = Path(__file__).resolve().parents[1] / 'vr/src/scheduling.c'
        subprocess.run(['cc', '-shared', '-fPIC', '-o', str(cls.scheduling), str(source), '-ldl'], check=True)

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.home = self.root / 'home'
        self.runtime = self.root / 'runtime'
        self.commands = self.root / 'commands'
        self.driver = self.root / 'driver/droiddeck/bin/linuxarm64'
        self.steamvr = self.root / 'steamvr'
        for directory in (self.commands, self.driver, self.steamvr / 'bin/linuxarm64'):
            directory.mkdir(parents=True)
        self.helper = self.root / 'droiddeck-steamvr'
        self.assertIn('/run/droiddeck/droiddeck-xr-frames', SOURCE.read_text())
        script = SOURCE.read_text().replace('/run/droiddeck/droiddeck-xr-frames', str(self.runtime / 'droiddeck-xr-frames'))
        self.helper.write_text(script.replace('/dev/shm/', str(self.root) + '/'), encoding='utf-8')
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.executable(self.commands / 'sleep', 'exit 0')
        self.executable(self.commands / 'xset', 'exit 0')
        self.executable(self.driver / 'xr-display-mode', 'echo 3360x1760@120')
        self.executable(self.steamvr / 'bin/linuxarm64/vrstartup',
                        'echo "display=${DROIDDECK_VR_DISPLAY_MODE:-unset}"')
        (self.driver / 'driver_droiddeck.so').touch()
        layer = self.root / 'driver/layer'
        layer.mkdir()
        shutil.copyfile(self.scheduling, layer / self.scheduling.name)
        self.environment = dict(os.environ)
        self.environment.pop('DROIDDECK_VR_DISPLAY_MODE', None)
        self.environment.pop('DROIDDECK_VR_PRESENT', None)
        self.environment.pop('DROIDDECK_VR_PRODUCER_LEASE', None)
        self.environment.update(HOME=str(self.home), XDG_RUNTIME_DIR=str(self.runtime),
                                STEAMVR=str(self.steamvr), DROIDDECK_VR_DIR=str(self.root / 'driver'),
                                DROIDDECK_VR_SETTINGS_HELPER=str(SOURCE.with_name('droiddeck-steamvr-settings')),
                                PATH=str(self.commands) + os.pathsep + os.environ['PATH'])

    def executable(self, destination, body):
        destination.write_text('#!/bin/sh\n' + body + '\n', encoding='utf-8')
        destination.chmod(0o755)

    def start(self):
        result = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.home / '.local/share/Steam/logs/droiddeck-vrstartup.log'
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            if log.is_file() and 'display=' in log.read_text():
                return log
            time.sleep(0.01)
        self.fail('Startup log did not arrive')

    def xr(self, action, owner):
        return subprocess.run(['sh', str(self.helper), action + '-android-xr', owner],
                              env=self.environment, capture_output=True, text=True, timeout=8)

    def test_android_xr_requires_a_fresh_server_and_only_stops_its_own_launch(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.executable(self.commands / 'pgrep', 'echo "$PPID"')
        self.assertEqual(75, self.xr('start', 'first').returncode)
        self.assertFalse(active.exists())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.xr('start', 'second').returncode)
        self.assertEqual(0, self.xr('stop', 'first').returncode)
        self.assertEqual('second', active.read_text().strip())
        self.assertEqual(0, self.xr('stop', 'second').returncode)
        self.assertFalse(active.exists())

    def menu_stop(self, requested):
        subprocess.run(['sh', str(self.helper), 'stop-before', str(requested)],
                       env=self.environment, check=True, capture_output=True, timeout=8)

    def test_delayed_menu_stop_cannot_stop_a_replacement_xr_or_library_launch(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.start()
        first = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
        self.assertEqual(0, self.xr('start', 'replacement').returncode)
        self.menu_stop(first)
        self.assertEqual('replacement', active.read_text().strip())
        second = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
        self.start()
        self.menu_stop(second)
        self.assertEqual('', active.read_text())
        self.assertEqual(0, self.xr('stop', 'replacement').returncode)
        self.assertTrue(active.exists())
        self.menu_stop(time.clock_gettime_ns(time.CLOCK_BOOTTIME))
        self.assertFalse(active.exists())

    def test_menu_stop_orders_android_requests_before_guest_dispatch(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        for start, survives in ((100, False), (300, True)):
            subprocess.run(['sh', str(self.helper), 'start', str(start)], env=self.environment,
                           check=True, capture_output=True, timeout=8)
            self.menu_stop(200)
            self.assertEqual(survives, active.exists())

    def timed_action(self, *args):
        return subprocess.run(['sh', str(self.helper), *args], env=self.environment,
                              capture_output=True, text=True, timeout=8).returncode

    def test_xr_request_order_survives_guest_delay_and_reordering(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(0, self.timed_action('start-android-xr', 'owner', '100'))
        self.menu_stop(200)
        self.assertFalse(active.exists())
        self.assertEqual(75, self.timed_action('start-android-xr', 'late', '150'))
        self.assertEqual(0, self.timed_action('start-android-xr', 'next', '300'))
        self.menu_stop(250)
        self.assertEqual('next', active.read_text().strip())

    def test_idle_ordinary_start_preserves_the_last_accepted_time(self):
        state = self.runtime / 'droiddeck-steamvr'
        self.assertEqual(0, self.timed_action('start', '300'))
        self.assertEqual(0, self.timed_action('stop'))
        self.assertFalse((state / 'stopped-ns').exists())
        self.assertEqual(75, self.timed_action('start', '100'))
        self.assertFalse((state / 'active').exists())
        self.assertEqual('300', (state / 'started-ns').read_text().strip())
        self.assertEqual(0, self.timed_action('start', '300'))

    def test_recovery_cancels_queued_android_xr_starts_by_owner(self):
        state = self.runtime / 'droiddeck-steamvr'
        for owner in ('one', 'two', 'two'):
            self.assertEqual(0, self.xr('stop', owner).returncode)
        for owner in ('two', 'one'):
            self.assertEqual(75, self.timed_action('start-android-xr', owner, '300'))
        self.assertFalse((state / 'active').exists())
        self.assertFalse((state / 'started-ns').exists())
        self.assertFalse((state / 'stopped-ns').exists())
        self.assertEqual(0, self.timed_action('start-android-xr', 'one-more', '300'))
        self.assertEqual(0, self.xr('stop', 'other').returncode)
        self.assertEqual('one-more', (state / 'active').read_text().strip())
        self.assertEqual(0, self.xr('stop', 'one-more').returncode)
        self.assertEqual(75, self.timed_action('start-android-xr', 'other', '400'))
        self.assertEqual(75, self.timed_action('start-android-xr', 'one-more', '400'))
        self.assertEqual(0, self.timed_action('start', '400'))

    def test_android_xr_stop_does_not_acknowledge_a_failed_cancellation(self):
        (self.runtime / 'droiddeck-steamvr/android-xr-cancelled').mkdir(parents=True)
        self.assertNotEqual(0, self.xr('stop', 'lost').returncode)
        self.assertNotEqual(0, self.xr('start', 'lost').returncode)

    def test_android_xr_rejects_a_stale_start_after_an_owner_scoped_stop(self):
        state = self.runtime / 'droiddeck-steamvr'
        self.assertEqual(0, self.timed_action('start-android-xr', 'first', '300'))
        self.assertEqual(0, self.xr('stop', 'first').returncode)
        self.assertFalse((state / 'stopped-ns').exists())
        self.assertEqual(75, self.timed_action('start-android-xr', 'late', '200'))
        self.assertFalse((state / 'active').exists())
        self.assertEqual('300', (state / 'started-ns').read_text().strip())
        self.assertEqual(0, self.timed_action('start-android-xr', 'retry', '300'))

    def test_stop_that_spares_a_newer_owner_still_rejects_delayed_starts(self):
        self.assertEqual(0, self.timed_action('start-android-xr', 'newer', '300'))
        self.menu_stop(200)
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual('newer', active.read_text().strip())
        self.assertEqual(0, self.xr('stop', 'newer').returncode)
        self.assertEqual(75, self.timed_action('start-android-xr', 'stale', '100'))
        self.assertFalse(active.exists())

    def test_older_stop_recovers_preferences_after_interrupted_quest_start(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        original = {'steamvr': {'motionSmoothing': True}}
        path.write_text(json.dumps(original))
        self.helper.write_text(self.helper.read_text().replace('steam_ui_priority 10 || :', 'trap - EXIT; exit 1'))
        self.assertEqual(1, self.timed_action('start-quest', 'newer', '300', '301'))
        self.assertIs(json.loads(path.read_text())['steamvr']['motionSmoothing'], False)
        self.menu_stop(200)
        self.assertEqual(original, json.loads(path.read_text()))
        state = self.runtime / 'droiddeck-steamvr'
        self.assertFalse((state / 'active').exists())
        self.assertFalse((state / 'restore-owner').exists())
        self.assertEqual('200', (state / 'stopped-ns').read_text().strip())
        self.assertEqual('300', (state / 'started-ns').read_text().strip())

    def test_older_stop_preserves_live_quest_and_reports_failed_idle_restore(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.timed_action('start-quest', 'newer', '300', '301'))
        active = self.runtime / 'droiddeck-steamvr/active'
        backup = self.home / '.local/share/droiddeck/steamvr-quest-settings.json'
        original = backup.read_bytes()
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrstartup*) echo "$PPID";; esac')
        self.menu_stop(200)
        self.assertEqual('newer', active.read_text())
        self.assertEqual(original, backup.read_bytes())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(1, self.timed_action('stop-before', '200'))
        self.assertEqual('newer', active.read_text())
        self.assertEqual(original, backup.read_bytes())
        os.utime(active, (1, 1))
        backup.write_text('{')
        self.assertEqual(1, self.timed_action('stop-before', '200'))
        self.assertEqual('{', backup.read_text())
        self.assertEqual('newer', active.with_name('restore-owner').read_text())
        backup.write_bytes(original)
        self.menu_stop(200)
        self.assertFalse(backup.exists())
        self.assertFalse(active.with_name('restore-owner').exists())

    def test_quest_cleanup_after_lost_reply_only_stops_matching_request(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(0, self.timed_action('start', '100'))
        self.assertEqual(0, self.timed_action('stop-if-started', '200'))
        self.assertTrue(active.exists())
        self.assertEqual(0, self.timed_action('stop-if-started', '100'))
        self.assertFalse(active.exists())
        self.assertEqual(0, self.timed_action('start-android-xr', 'next', '300'))
        self.assertEqual(0, self.timed_action('stop-if-started', '100'))
        self.assertEqual('next', active.read_text().strip())

    def test_recreated_quest_claims_same_request_before_old_cleanup(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(0, self.timed_action('start-quest', 'old', '300', '310'))
        self.assertEqual('old', active.read_text().strip())
        self.executable(self.commands / 'pgrep', 'if [ "$2" = vrserver ]; then echo "$PPID"; fi')
        self.assertEqual(0, self.timed_action('start-quest', 'new', '300', '330'))
        self.assertEqual(75, self.timed_action('start-quest', 'late', '200', '340'))
        self.assertEqual(75, self.timed_action('start-quest', 'late', '300', '320'))
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.timed_action('stop-quest', 'old'))
        self.assertEqual(0, self.timed_action('stop-if-started', '300'))
        self.assertEqual('new', active.read_text().strip())
        self.assertEqual(0, self.timed_action('stop-quest', 'new'))
        self.assertFalse(active.exists())

    def test_ordinary_reuse_does_not_prevent_quest_recreation_or_rewind_menu_order(self):
        state = self.runtime / 'droiddeck-steamvr'
        self.assertEqual(0, self.timed_action('start-quest', 'old', '100', '110'))
        self.executable(self.commands / 'pgrep', 'if [ "$2" = vrserver ]; then echo "$PPID"; fi')
        self.assertEqual(0, self.timed_action('start', '200'))
        self.assertEqual(0, self.timed_action('start-quest', 'new', '100', '250'))
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.menu_stop(150)
        self.assertEqual(0, self.timed_action('stop-quest', 'old'))
        self.assertEqual('new', (state / 'active').read_text())
        self.assertEqual(0, self.timed_action('stop-quest', 'new'))
        self.assertFalse((state / 'active').exists())

    def test_ordinary_reuse_preserves_cleanup_by_the_running_xr_owner(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(0, self.timed_action('start-android-xr', 'old', '100'))
        self.executable(self.commands / 'pgrep', 'if [ "$2" = vrserver ]; then echo "$PPID"; fi')
        self.assertEqual(0, self.timed_action('start', '200'))
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.menu_stop(150)
        self.assertEqual('old', active.read_text().strip())
        self.assertEqual(0, self.timed_action('stop-android-xr', 'old'))
        self.assertFalse(active.exists())

    def test_reuse_preserves_the_newest_start_for_explicit_and_quest_stop(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(0, self.timed_action('start', '100'))
        self.executable(self.commands / 'pgrep', 'if [ "$2" = vrserver ]; then echo "$PPID"; fi')
        self.assertEqual(0, self.timed_action('start', '300'))
        self.assertEqual(0, self.timed_action('start', '150'))
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.menu_stop(200)
        self.assertEqual(0, self.timed_action('stop-if-started', '100'))
        self.assertTrue(active.exists())
        self.assertEqual(0, self.timed_action('stop-if-started', '300'))
        self.assertFalse(active.exists())

    def test_menu_stop_cleans_helpers_even_without_an_active_marker(self):
        dashboard = self.root / 'dashboard'
        dashboard.touch()
        self.executable(self.commands / 'pgrep', f'case "$2" in *vrdashboard*) [ -f "{dashboard}" ] && echo "$PPID";; esac')
        self.helper.write_text(self.helper.read_text().replace('kill "$p"', f'rm -f "{dashboard}"'))
        self.menu_stop(time.clock_gettime_ns(time.CLOCK_BOOTTIME))
        self.assertFalse(dashboard.exists())
        self.assertEqual(0, self.xr('start', 'next').returncode)

    def test_menu_stop_checks_the_launch_after_acquiring_the_lock(self):
        self.start()
        state = self.runtime / 'droiddeck-steamvr'
        self.signal_start_lock_attempt()
        with (state / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            requested = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
            with subprocess.Popen(['sh', str(self.helper), 'stop-before', str(requested)], env=self.environment) as stop:
                try:
                    self.wait_for_start_lock_attempt(stop)
                    (state / 'started-ns').write_text(str(requested + 1))
                    (state / 'active').write_text('replacement')
                finally:
                    fcntl.flock(lock, fcntl.LOCK_UN)
                self.assertEqual(0, stop.wait(timeout=8))
        self.assertEqual('replacement', (state / 'active').read_text())
        self.menu_stop(time.clock_gettime_ns(time.CLOCK_BOOTTIME))
        self.assertFalse((state / 'active').exists())

    def test_xr_start_clears_stale_ipc_only_after_rejecting_live_instances(self):
        ipc = self.root / 'u1000-ValveIPCSharedObj-SteamVR'
        ipc.touch()
        self.executable(self.commands / 'pgrep', 'echo "$PPID"')
        self.assertEqual(75, self.xr('start', 'busy').returncode)
        self.assertTrue(ipc.exists())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.xr('start', 'fresh').returncode)
        self.assertFalse(ipc.exists())

    def test_xr_stop_can_retry_a_failed_restore(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        active = self.runtime / 'droiddeck-steamvr/active'
        backup = self.home / '.local/share/droiddeck/steamvr-quest-settings.json'
        original = backup.read_bytes()
        backup.write_text('{')
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse(active.exists())
        pending = active.with_name('restore-owner')
        self.assertEqual('owner', pending.read_text().strip())
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        del self.environment['DROIDDECK_VR_PRESENT']
        self.start()
        self.assertEqual('owner', pending.read_text().strip())
        self.assertEqual('', active.read_text())
        backup.write_bytes(original)
        self.assertEqual(75, self.xr('stop', 'owner').returncode)
        self.assertTrue(active.exists())
        self.assertTrue(backup.exists())
        os.utime(active, (1, 1))
        self.helper_action('status')
        self.assertEqual(0, self.xr('stop', 'unrelated').returncode)
        self.assertTrue(backup.exists())
        self.assertEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse(backup.exists())
        self.assertFalse(pending.exists())
        self.assertFalse(active.exists())

    def wait_for_library_start(self, launch):
        deadline = time.monotonic() + 8
        while not (self.runtime / 'droiddeck-steamvr/launch.lock').exists():
            self.assertIsNone(launch.poll(), 'Library launch exited before recording its request time')
            self.assertLess(time.monotonic(), deadline, 'Library launch did not reach its launch lock')
            time.sleep(0.01)

    def test_direct_start_waits_while_the_custom_stop_can_reacquire_the_start_lock(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        override = self.root / 'override'
        self.executable(override, 'test "$1" = stop || exit 2\n'
                        'state="$XDG_RUNTIME_DIR/droiddeck-steamvr"\n'
                        'flock -n "$state/start.lock" true || exit 88\n'
                        'touch "$state/ready"\n'
                        'for i in $(seq 1 500); do test ! -f "$state/release" || exit 0; /bin/sleep 0.02; done\nexit 1')
        flock = shutil.which('flock')
        self.executable(self.commands / 'flock',
                        f'case "$*" in "-s "*6) "{flock}" -s -n 6 || touch "$XDG_RUNTIME_DIR/waiting" ;; esac\n'
                        f'exec "{flock}" "$@"')
        env = dict(self.environment, DROIDDECK_VR_HELPER=str(override))
        with subprocess.Popen([sys.executable, str(SOURCE.with_name('droiddeck-agent')),
                               '--steamvr-stop-before', '100'], env=env) as stop:
            deadline = time.monotonic() + 5
            while not (state / 'ready').exists():
                self.assertIsNone(stop.poll())
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.01)
            with subprocess.Popen(['sh', str(self.helper), 'start', '200'], env=self.environment) as start:
                try:
                    self.wait_for_start_lock_attempt(start)
                    self.assertFalse((state / 'started-ns').exists())
                finally:
                    (state / 'release').touch()
                self.assertEqual(0, stop.wait(timeout=5))
                self.assertEqual(0, start.wait(timeout=8))
        self.assertEqual('200', (state / 'started-ns').read_text().strip())

    def test_library_start_waits_for_the_entire_legacy_stop(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        self.helper.chmod(0o755)
        flock = shutil.which('flock')
        self.executable(self.commands / 'flock',
                        f'case "$*" in "-s "*6) "{flock}" -s -n 6 || touch "$XDG_RUNTIME_DIR/waiting" ;; esac\n'
                        f'exec "{flock}" "$@"')
        with (state / 'menu.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            with subprocess.Popen(['sh', str(self.helper), 'launch'], env=self.environment) as launch:
                try:
                    self.wait_for_start_lock_attempt(launch)
                    self.assertFalse((state / 'active').exists())
                    self.assertFalse((state / 'started-ns').exists())
                    (state / 'stopped-ns').write_text(str(time.clock_gettime_ns(time.CLOCK_BOOTTIME)))
                finally:
                    fcntl.flock(lock, fcntl.LOCK_UN)
                self.assertEqual(75, launch.wait(timeout=8))
        self.assertFalse((state / 'active').exists())

    def test_library_request_keeps_its_time_before_lock_wait_and_quest_handoff(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        self.helper.chmod(0o755)
        with (state / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            with subprocess.Popen(['sh', str(self.helper), 'launch'], env=self.environment) as launch:
                try:
                    self.wait_for_library_start(launch)
                    (state / 'stopped-ns').write_text(str(time.clock_gettime_ns(time.CLOCK_BOOTTIME)))
                finally:
                    fcntl.flock(lock, fcntl.LOCK_UN)
                self.assertEqual(75, launch.wait(timeout=8))
        self.assertFalse((state / 'active').exists())
        (state / 'quest-immersive').touch()
        before = time.clock_gettime_ns(time.CLOCK_BOOTTIME)
        self.assertEqual(0, self.timed_action('launch'))
        requested = int((state / 'xr-request').read_text())
        self.assertGreaterEqual(requested, before)
        self.menu_stop(time.clock_gettime_ns(time.CLOCK_BOOTTIME))
        self.assertEqual(75, self.timed_action('start', str(requested)))

    def test_older_library_launch_cannot_overwrite_a_newer_quest_request(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'quest-immersive').touch()
        request = state / 'xr-request'
        self.executable(self.commands / 'python3', 'echo "$BOOT_TIME"')
        for stamp in (300, 100, 400):
            self.environment['BOOT_TIME'] = str(stamp)
            self.assertEqual(0, self.timed_action('launch'))
            self.assertEqual(max(300, stamp), int(request.read_text()))

    def test_claimed_quest_mailbox_does_not_let_older_launch_publish_again(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'quest-immersive').touch()
        request = state / 'xr-request'
        self.executable(self.commands / 'python3', 'echo "$BOOT_TIME"')
        for stamp in (300, 100, 300, 400):
            self.environment['BOOT_TIME'] = str(stamp)
            self.assertEqual(0, self.timed_action('launch'))
            if stamp == 300 and not (state / 'xr-request-ns').exists():
                request.rename(state / 'xr-request-ns')
            elif stamp <= 300:
                self.assertFalse(request.exists())
            else:
                self.assertEqual(stamp, int(request.read_text()))

    def test_failed_mailbox_publication_does_not_suppress_an_eligible_launch(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'quest-immersive').touch()
        self.executable(self.commands / 'python3', 'echo "$BOOT_TIME"')
        self.environment['BOOT_TIME'] = '300'
        self.executable(self.commands / 'mv', 'case "$3" in */xr-request) exit 1 ;; esac\nexec /bin/mv "$@"')
        self.assertEqual(1, self.timed_action('launch'))
        self.assertFalse((state / 'xr-request').exists())
        self.assertFalse((state / 'xr-request-ns').exists())
        (self.commands / 'mv').unlink()
        self.environment['BOOT_TIME'] = '200'
        self.assertEqual(0, self.timed_action('launch'))
        self.assertEqual('200', (state / 'xr-request').read_text().strip())

    def test_idle_quest_replay_preserves_a_newer_ordinary_start_against_delayed_stop(self):
        state = self.runtime / 'droiddeck-steamvr'
        self.assertEqual(0, self.timed_action('start-quest', 'first', '100', '110'))
        self.executable(self.commands / 'pgrep', 'if [ "$2" = vrserver ]; then echo "$PPID"; fi')
        self.assertEqual(0, self.timed_action('start', '300'))
        self.assertEqual('300', (state / 'started-ns').read_text().strip())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.timed_action('start-quest', 'replay', '100', '350'))
        self.assertEqual('300', (state / 'started-ns').read_text().strip())
        self.menu_stop(200)
        self.assertEqual('replay', (state / 'active').read_text())
        self.menu_stop(400)
        self.assertFalse((state / 'active').exists())

    def test_quest_start_rechecks_the_claim_after_waiting_for_shutdown(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'xr-request-ns').write_text('100')
        self.executable(self.commands / 'sleep', 'echo 300 > "$XDG_RUNTIME_DIR/droiddeck-steamvr/xr-request-ns"')
        self.assertEqual(75, self.timed_action('start-quest', 'old', '100', '110'))
        self.assertFalse((state / 'active').exists())
        self.assertFalse((state / 'started-ns').exists())
        self.assertEqual(0, self.timed_action('start-quest', 'new', '300', '310'))
        self.assertEqual('new', (state / 'active').read_text())

    def test_quest_takeover_rechecks_the_claim_before_changing_a_live_owner(self):
        self.assertEqual(0, self.timed_action('start-quest', 'first', '100', '110'))
        state = self.runtime / 'droiddeck-steamvr'
        self.executable(self.commands / 'pgrep',
                        'if [ "$2" = vrserver ]; then echo 300 > "$XDG_RUNTIME_DIR/droiddeck-steamvr/xr-request-ns"; '
                        'echo "$PPID"; fi')
        self.assertEqual(75, self.timed_action('start-quest', 'second', '200', '210'))
        self.assertEqual('first', (state / 'active').read_text())
        self.assertEqual('100', (state / 'quest-request-ns').read_text().strip())

    def test_quest_start_checks_android_claim_before_first_guest_launch(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'xr-request-ns').write_text('300')
        self.assertEqual(75, self.timed_action('start-quest', 'old', '100', '320'))
        self.assertFalse((state / 'active').exists())
        self.assertFalse((state / 'started-ns').exists())
        self.assertEqual(0, self.timed_action('start-quest', 'current', '300', '330'))
        self.assertEqual('current', (state / 'active').read_text())

    def test_idle_quest_rejects_an_older_request_even_with_a_newer_claim(self):
        state = self.runtime / 'droiddeck-steamvr'
        self.assertEqual(0, self.timed_action('start-quest', 'new', '300', '310'))
        self.assertEqual(75, self.timed_action('start-quest', 'old', '100', '320'))
        self.assertEqual('new', (state / 'active').read_text())
        self.assertEqual('310', (state / 'quest-claimed-ns').read_text().strip())
        self.assertEqual('300', (state / 'quest-request-ns').read_text().strip())

    def test_quest_lock_timeout_is_distinct_from_a_stale_start(self):
        self.executable(self.commands / 'flock', 'case "$*" in *"-E 76"*) exit 76 ;; *) exit 1 ;; esac')
        self.assertEqual(76, self.timed_action('start-quest', 'owner', '200', '250'))
        self.assertFalse((self.runtime / 'droiddeck-steamvr/quest-claimed-ns').exists())

    def signal_start_lock_attempt(self):
        flock = shutil.which('flock')
        self.assertIsNotNone(flock)
        self.executable(self.commands / 'flock',
                        f'case "$*" in "-w "*9) "{flock}" -n 9 || touch "$XDG_RUNTIME_DIR/waiting" ;; esac\n'
                        f'exec "{flock}" "$@"')

    def wait_for_start_lock_attempt(self, child):
        deadline = time.monotonic() + 5
        while not (self.runtime / 'waiting').exists():
            self.assertIsNone(child.poll(), 'Child exited before trying the start lock')
            self.assertLess(time.monotonic(), deadline, 'Child did not reach the start lock')
            time.sleep(0.01)
        with self.assertRaises(subprocess.TimeoutExpired):
            child.wait(timeout=0.3)

    def test_quest_waits_for_a_stop_to_finish_before_checking_request_order(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        self.signal_start_lock_attempt()
        with (state / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            launch = subprocess.Popen(['sh', str(self.helper), 'start-quest', 'owner', '200', '250'], env=self.environment)
            try:
                self.wait_for_start_lock_attempt(launch)
                (state / 'stopped-ns').write_text('300')
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                launch.wait(timeout=8)
        self.assertEqual(75, launch.returncode)
        self.assertFalse((state / 'active').exists())
        self.assertEqual(0, self.timed_action('start-quest', 'owner', '350', '360'))
        self.assertEqual('owner', (state / 'active').read_text())

    def test_android_xr_waits_for_stop_and_rechecks_for_a_live_server(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        self.signal_start_lock_attempt()
        for running in (True, False):
            self.executable(self.commands / 'pgrep', 'exit 1')
            with (state / 'start.lock').open('w') as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                launch = subprocess.Popen(['sh', str(self.helper), 'start-android-xr', 'owner', '200'],
                                          env=self.environment)
                try:
                    self.wait_for_start_lock_attempt(launch)
                    (self.runtime / 'waiting').unlink()
                    if running:
                        self.executable(self.commands / 'pgrep', 'echo "$PPID"')
                finally:
                    fcntl.flock(lock, fcntl.LOCK_UN)
                    launch.wait(timeout=8)
            self.assertEqual(75 if running else 0, launch.returncode)
            self.assertEqual(not running, (state / 'active').exists())

    def test_library_launch_waits_for_a_concurrent_stop(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        self.helper.chmod(0o755)
        self.signal_start_lock_attempt()
        with (state / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            launch = subprocess.Popen(['sh', str(self.helper), 'launch'], env=self.environment)
            try:
                self.wait_for_start_lock_attempt(launch)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                launch.wait(timeout=8)
        self.assertEqual(0, launch.returncode)
        self.assertTrue((state / 'active').exists())

    def test_ordinary_launch_reports_lock_contention(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        with (state / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            result = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                    capture_output=True, timeout=5)
        self.assertEqual(75, result.returncode)
        self.assertFalse((state / 'active').exists())

    def test_ordinary_start_can_recover_with_a_lingering_dashboard(self):
        self.helper.write_text(self.helper.read_text().replace('kill ', 'true '))
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrdashboard*) echo "$PPID";; esac')
        self.start()
        self.assertEqual(75, self.xr('start', 'blocked').returncode)

    def test_shutdown_keeps_owner_when_startup_hands_off_to_server_at_deadline(self):
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        self.helper.write_text(self.helper.read_text().replace('kill ', 'true '))
        self.executable(self.commands / 'pgrep',
                        'case "$2" in *vrstartup*vrserver*|*vrserver*vrstartup*) echo "$PPID";; esac')
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual('owner', active.read_text())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse(active.exists())

    def test_owned_shutdown_resets_steam_priority_only_after_the_server_and_compositor_exit(self):
        self.helper.write_text(self.helper.read_text().replace('kill ', 'true '))
        self.executable(self.commands / 'renice', 'echo "$2" >> "$XDG_RUNTIME_DIR/nice"')
        record = self.runtime / 'nice'
        active = self.runtime / 'droiddeck-steamvr/active'
        for action in ('stop-android-xr', 'stop-quest'):
            with self.subTest(action=action):
                active.parent.mkdir(parents=True, exist_ok=True)
                active.write_text('owner')
                record.write_text('')
                for process in ('vrserver', 'vrcompositor', 'vrstartup'):
                    self.executable(self.commands / 'pgrep',
                                    f'case "$2" in steamwebhelper|*{process}*) echo "$PPID";; esac')
                    self.assertEqual(1, self.timed_action(action, 'owner'))
                    self.assertEqual('owner', active.read_text())
                    self.assertEqual(['0'] if process == 'vrstartup' else [], record.read_text().splitlines())

    def test_quest_stop_can_retry_when_vrstartup_survives_the_deadline(self):
        self.assertEqual(0, self.timed_action('start-quest', 'owner', '100', '110'))
        self.helper.write_text(self.helper.read_text().replace('kill ', 'true '))
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrstartup*) echo "$PPID";; esac')
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(1, self.timed_action('stop-quest', 'owner'))
        self.assertEqual('owner', active.read_text())
        self.assertEqual(0, self.timed_action('stop-quest', 'older'))
        self.assertEqual(1, self.timed_action('stop-quest', 'owner'))
        self.assertEqual('owner', active.read_text())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.timed_action('stop-quest', 'owner'))
        self.assertFalse(active.exists())

    def test_lingering_startup_allows_preference_restore_but_not_a_fresh_launch(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        self.helper.write_text(self.helper.read_text().replace('kill ', 'true '))
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrstartup*) echo "$PPID";; esac')
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse((self.home / '.local/share/droiddeck/steamvr-quest-settings.json').exists())
        self.assertEqual(75, self.xr('start', 'blocked').returncode)
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual('owner', active.read_text())
        self.assertEqual(0, self.xr('stop', 'unrelated').returncode)
        self.assertEqual('owner', active.read_text())
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse(active.exists())
        self.assertEqual(0, self.xr('start', 'next').returncode)

    def test_lingering_helper_does_not_block_restore_or_lose_stop_owner(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        backup = self.home / '.local/share/droiddeck/steamvr-quest-settings.json'
        self.assertTrue(backup.is_file())
        self.helper.write_text(self.helper.read_text().replace('kill ', 'true '))
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrwebhelper*) echo "$PPID";; esac')
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse(backup.exists())
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertFalse(active.exists())
        self.assertEqual('owner', active.with_name('restore-owner').read_text().strip())
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.assertEqual(0, self.xr('stop', 'owner').returncode)
        self.assertFalse(active.exists())

    def test_xr_rejects_surviving_helpers_before_replacing_owner(self):
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        active = self.runtime / 'droiddeck-steamvr/active'
        for helper in ('vrdashboard', 'vrwebhelper', 'vrmonitor'):
            self.executable(self.commands / 'pgrep', f'case "$2" in *{helper}*) echo "$PPID";; esac')
            self.assertEqual(75, self.xr('start', 'next').returncode)
            self.assertEqual('owner', active.read_text().strip())

    def test_non_quest_presenter_defers_failed_restore_until_shutdown(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        active = self.runtime / 'droiddeck-steamvr/active'
        backup = self.home / '.local/share/droiddeck/steamvr-quest-settings.json'
        original = backup.read_bytes()
        backup.write_text('{')
        del self.environment['DROIDDECK_VR_PRESENT']
        self.assertEqual(0, self.xr('start', 'next').returncode)
        self.assertEqual('next', active.read_text().strip())
        self.assertEqual('{', backup.read_text())
        backup.write_bytes(original)
        self.assertEqual(0, self.xr('stop', 'next').returncode)
        self.assertFalse(backup.exists())

    def test_manual_restore_is_idle_only_and_preserves_an_invalid_backup_for_repair(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        backup = self.home / '.local/share/droiddeck/steamvr-quest-settings.json'
        original = backup.read_bytes()
        active = self.runtime / 'droiddeck-steamvr/active'
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrserver*) echo "$PPID";; esac')
        self.assertEqual(75, self.timed_action('restore-settings'))
        self.assertEqual('owner', active.read_text())
        self.executable(self.commands / 'pgrep', 'exit 1')
        backup.write_text('{')
        self.assertNotEqual(0, self.timed_action('restore-settings'))
        self.assertFalse(active.exists())
        self.assertEqual('owner', active.with_name('restore-owner').read_text())
        self.assertEqual('{', backup.read_text())
        backup.write_bytes(original)
        self.assertEqual(0, self.timed_action('restore-settings'))
        self.assertFalse(backup.exists())
        self.assertFalse((self.runtime / 'droiddeck-steamvr/restore-owner').exists())

    def test_xr_can_reuse_valid_overrides_when_only_restoration_is_unavailable(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        backup = self.home / '.local/share/droiddeck/steamvr-quest-settings.json'
        original = backup.read_bytes()
        helper = self.environment['DROIDDECK_VR_SETTINGS_HELPER']
        wrapper = self.root / 'restore-unavailable.py'
        wrapper.write_text("import os, sys\nif sys.argv[1] == 'restore': sys.exit(1)\n"
                           f"os.execv(sys.executable, [sys.executable, {helper!r}] + sys.argv[1:])\n")
        self.environment['DROIDDECK_VR_SETTINGS_HELPER'] = str(wrapper)
        self.assertNotEqual(0, self.xr('stop', 'owner').returncode)
        backup.write_text('{')
        self.assertNotEqual(0, self.xr('start', 'invalid').returncode)
        self.assertEqual('{', backup.read_text())
        backup.write_bytes(original)
        self.assertEqual(0, self.xr('start', 'next').returncode)
        self.assertEqual(original, backup.read_bytes())
        self.assertFalse((self.runtime / 'droiddeck-steamvr/restore-owner').exists())
        self.assertEqual(0, self.xr('stop', 'owner').returncode)
        self.assertTrue(backup.exists())
        self.environment['DROIDDECK_VR_SETTINGS_HELPER'] = helper
        self.assertEqual(0, self.xr('stop', 'next').returncode)
        self.assertFalse(backup.exists())

    def test_refused_quest_takeover_preserves_the_running_owners_request(self):
        self.assertEqual(0, self.timed_action('start-quest', 'old', '100', '110'))
        state = self.runtime / 'droiddeck-steamvr'
        self.executable(self.commands / 'pgrep', 'if [ "$2" = vrserver ]; then echo "$PPID"; fi')
        (state / 'active.tmp').mkdir()
        self.assertEqual(1, self.timed_action('start-quest', 'new', '200', '210'))
        self.assertEqual('old', (state / 'active').read_text())
        self.assertEqual('100', (state / 'quest-request-ns').read_text().strip())
        self.assertEqual('100', (state / 'started-ns').read_text().strip())

    def test_failed_quest_menu_exec_preserves_library_retry_and_rejects_stale_claims(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        startup = self.steamvr / 'bin/linuxarm64/vrstartup'
        for prior in (None, '100'):
            with self.subTest(prior=prior):
                clocks = [state / name for name in ('quest-request-ns', 'started-ns')]
                if prior:
                    for clock in clocks:
                        clock.write_text(prior)
                (state / 'xr-retry-ns').write_text('100')
                startup.write_text('#!/missing/interpreter\n')
                claim = 310 if prior is None else 410
                self.assertEqual(1, self.timed_action('start-quest', 'menu', '300', str(claim)))
                for clock in clocks:
                    self.assertEqual(prior, clock.read_text().strip() if clock.exists() else None)
                self.assertEqual('100', (state / 'xr-retry-ns').read_text())
                self.assertFalse((state / 'active').exists())
                self.executable(startup, 'exit 0')
                self.assertEqual(75, self.timed_action('start-quest', 'stale', '100', str(claim - 1)))
                self.assertEqual(0, self.timed_action('start-quest', 'retry', '100', str(claim + 1)))
                self.assertEqual('retry', (state / 'active').read_text())
                self.assertEqual(0, self.timed_action('stop-quest', 'retry'))

    def test_failed_quest_start_keeps_retry_eligible_between_rollback_writes(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'xr-request-ns').write_text('100')
        (state / 'xr-fallback-ns').write_text('100')
        (self.steamvr / 'bin/linuxarm64/vrstartup').write_text('#!/missing/interpreter\n')
        self.helper.write_text(self.helper.read_text().replace(
            'restore_time() {', 'restore_time() {\n    echo "$1" >> "$state/order"'))
        for prior, requested, first in [('100', '300', 'started-ns'), ('300', '100', 'quest-request-ns')]:
            for name in ('started-ns', 'quest-request-ns'):
                (state / name).write_text(prior)
            (state / 'order').write_text('')
            self.assertEqual(1, self.timed_action('start-quest', 'menu', requested, str(int(prior) + 400)))
            self.assertEqual(first, (state / 'order').read_text().splitlines()[0])

    def test_killed_quest_menu_start_allows_only_a_fresh_claim_of_the_saved_click(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'xr-request-ns').write_text('100')
        (state / 'xr-fallback-ns').write_text('100')
        original = self.helper.read_text()
        self.helper.write_text(original.replace('    mkdir -p "$HOME/.config/openvr"', '    kill -KILL "$$"\n    mkdir -p "$HOME/.config/openvr"'))
        self.assertEqual(-9, self.timed_action('start-quest', 'menu', '300', '310'))
        self.helper.write_text(original)
        self.assertEqual('300', (state / 'started-ns').read_text().strip())
        self.assertEqual(75, self.timed_action('start-quest', 'old', '100', '305'))
        self.assertEqual(75, self.timed_action('start-quest', 'other', '150', '320'))
        (state / 'xr-request').write_text('350')
        self.assertEqual(75, self.timed_action('start-quest', 'old', '100', '360'))
        (state / 'xr-request').unlink()
        self.assertEqual(0, self.timed_action('start-quest', 'retry', '100', '370'))
        self.assertEqual('100', (state / 'quest-request-ns').read_text().strip())
        self.assertEqual('100', (state / 'started-ns').read_text().strip())

    def test_ordinary_start_still_supersedes_a_retry_after_an_interrupted_quest_menu_start(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'xr-request-ns').write_text('100')
        (state / 'xr-fallback-ns').write_text('100')
        self.assertEqual(0, self.timed_action('start', '200'))
        self.assertEqual(0, self.timed_action('stop'))
        original = self.helper.read_text()
        self.helper.write_text(original.replace('    mkdir -p "$HOME/.config/openvr"', '    kill -KILL "$$"\n    mkdir -p "$HOME/.config/openvr"'))
        self.assertEqual(-9, self.timed_action('start-quest', 'menu', '300', '310'))
        self.helper.write_text(original)
        self.assertEqual('300', (state / 'started-ns').read_text().strip())
        self.assertEqual('300', (state / 'quest-request-ns').read_text().strip())
        self.assertEqual(75, self.timed_action('start-quest', 'stale', '100', '320'))
        self.assertEqual(0, self.timed_action('start-quest', 'fresh', '400', '410'))

    def test_dead_vrstartup_keeps_the_retry_but_a_newer_stop_blocks_it(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'xr-request-ns').write_text('100')
        (state / 'xr-fallback-ns').write_text('100')
        self.assertEqual(0, self.timed_action('start-quest', 'menu', '300', '310'))
        self.assertEqual(0, self.timed_action('stop-quest', 'menu'))
        self.assertEqual(0, self.timed_action('start-quest', 'retry', '100', '320'))
        self.assertEqual(0, self.timed_action('start-quest', 'next', '400', '410'))
        self.menu_stop(450)
        self.assertEqual(75, self.timed_action('start-quest', 'retry', '100', '460'))

    def test_launch_waits_for_exec(self):
        (self.steamvr / 'bin/linuxarm64/vrstartup').write_text('#!/missing/interpreter\n')
        ordinary = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                  capture_output=True, timeout=8)
        self.assertNotEqual(0, ordinary.returncode)
        self.assertFalse((self.runtime / 'droiddeck-steamvr/active').exists())
        self.assertFalse((self.home / '.config/openvr/openvrpaths.vrpath').exists())
        self.assertFalse((self.home / '.config/openxr/1/active_runtime.json').is_symlink())
        self.assertNotEqual(0, self.xr('start', 'owner').returncode)
        self.assertFalse((self.runtime / 'droiddeck-steamvr/active').exists())
        self.assertEqual(0, self.xr('stop', 'owner').returncode)

    def test_idle_xr_registration_expires_without_losing_cleanup_owner(self):
        vrpath, xr = self.registration()
        active = self.runtime / 'droiddeck-steamvr/active'
        self.assertEqual(0, self.xr('start', 'owner').returncode)
        self.helper_action('status')
        self.assertTrue(vrpath.exists())
        os.utime(active, (1, 1))
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrstartup*) echo "$PPID";; esac')
        self.helper_action('status')
        self.assertTrue(vrpath.exists())
        self.assertTrue(xr.is_symlink())
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrcompositor*) echo "$PPID";; esac')
        self.helper_action('status')
        self.assertEqual(75, self.xr('start', 'blocked').returncode)
        self.assertFalse(vrpath.exists())
        self.assertFalse(xr.is_symlink())
        self.assertEqual('owner', active.read_text().strip())

    def test_idle_status_retires_display_but_keeps_the_restore_owner(self):
        active = self.runtime / 'droiddeck-steamvr/active'
        active.parent.mkdir(parents=True)
        active.write_text('owner')
        os.utime(active, (1, 1))
        self.helper_action('status')
        self.assertFalse(active.exists())
        self.assertEqual('owner', active.with_name('restore-owner').read_text())
        self.executable(self.commands / 'pgrep', 'case "$2" in *vrmonitor*) echo "$PPID";; esac')
        active.write_text('')
        os.utime(active, (1, 1))
        with (active.parent / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.helper_action('status')
            self.assertTrue(active.exists())
        self.helper_action('status')
        self.assertFalse(active.exists())

    def test_menu_stop_reports_contention_until_it_can_record_the_original_timestamp(self):
        self.executable(self.commands / 'flock', 'case "$*" in *"-E 76"*) exit 76 ;; *) exit 1 ;; esac')
        self.assertEqual(76, self.timed_action('stop-before', '200'))
        stopped = self.runtime / 'droiddeck-steamvr/stopped-ns'
        self.assertFalse(stopped.exists())
        (self.commands / 'flock').unlink()
        self.assertEqual(0, self.timed_action('stop-before', '200'))
        self.assertEqual('200', stopped.read_text().strip())
        self.assertEqual(75, self.timed_action('start', '100'))

    def test_ordinary_stop_waits_for_start_lock(self):
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        active = state / 'active'
        active.write_text('owner')
        self.signal_start_lock_attempt()
        with (state / 'start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            stop = subprocess.Popen(['sh', str(self.helper), 'stop'], env=self.environment)
            try:
                self.wait_for_start_lock_attempt(stop)
                self.assertTrue(active.exists())
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                stop.wait(timeout=5)
        self.assertEqual(0, stop.returncode)
        self.assertFalse(active.exists())

    def test_fresh_runtime_mode_is_selected_and_log_survives_runtime_cleanup(self):
        log = self.start()
        self.assertEqual((self.runtime / 'droiddeck-steamvr').stat().st_mode & 0o777, 0o700)
        self.assertEqual(log.read_text().strip(), 'display=3360x1760@120')
        self.assertEqual((self.runtime / 'droiddeck-steamvr/vrstartup.log').resolve(), log)
        shutil.rmtree(self.runtime)
        self.assertTrue(log.is_file())

    def test_explicit_display_override_is_preserved(self):
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '1920x1080@90'
        self.assertEqual(self.start().read_text().strip(), 'display=1920x1080@90')

    def test_stale_or_missing_tracking_keeps_the_default(self):
        self.executable(self.driver / 'xr-display-mode', 'exit 1')
        self.assertEqual(self.start().read_text().strip(), 'display=unset')

    def test_older_runtime_without_the_reader_still_starts(self):
        (self.driver / 'xr-display-mode').unlink()
        self.assertEqual(self.start().read_text().strip(), 'display=unset')

    def lease_log(self):
        self.executable(self.steamvr / 'bin/linuxarm64/vrstartup',
                        'printf "display=%s present=%s lease=%s\\n" "${DROIDDECK_VR_DISPLAY_MODE:-unset}" '
                        '"${DROIDDECK_VR_PRESENT:-unset}" "${DROIDDECK_VR_PRODUCER_LEASE:-unset}"')
        return self.start().read_text().strip()

    def test_quest_receiver_uses_normal_compositor_and_excludes_unsupported_frame_backend(self):
        self.runtime.mkdir()
        cvp = self.steamvr / 'drivers/cv/bin/linuxarm64/libArcturusPerception.so'
        cvp.parent.mkdir(parents=True)
        cvp.write_bytes(b'frame-only backend')
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as receiver:
            receiver.bind(str(self.runtime / 'droiddeck-xr-frames'))
            self.assertIn('present=questwsi lease=unset', self.lease_log())
        settings = json.loads((self.home / '.local/share/Steam/config/steamvr.vrsettings').read_text())
        self.assertEqual(settings['steamvr'], {'enableLinuxVulkanAsync': True, 'motionSmoothing': False,
                                               'framesToThrottle': 0, 'powersaveFramesToThrottle': 0})
        self.assertFalse(cvp.exists())
        self.assertEqual(Path(str(cvp) + '.droiddeck-disabled').read_bytes(), b'frame-only backend')

    def test_quest_settings_preserve_other_preferences_and_start_is_idempotent(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        path.write_text(json.dumps({'steamvr': {'somePreference': 42}, 'dashboard': {'somePreference': True}}))
        self.start()
        self.start()
        settings = json.loads(path.read_text())
        self.assertEqual(settings['steamvr']['somePreference'], 42)
        self.assertEqual(settings['dashboard'], {'somePreference': True})

    def test_quest_refuses_to_overwrite_malformed_settings(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        path.write_text('invalid json')
        result = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(path.read_text(), 'invalid json')

    def test_quest_stop_restores_only_overridden_preferences(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        path.write_text(json.dumps({'steamvr': {'motionSmoothing': True, 'somePreference': 42}}))
        self.start()
        settings = json.loads(path.read_text())
        settings['dashboard'] = {'changedDuringSession': True}
        path.write_text(json.dumps(settings))
        subprocess.run(['sh', str(self.helper), 'stop'], env=self.environment, check=True)
        self.assertEqual(json.loads(path.read_text()), {'steamvr': {'motionSmoothing': True, 'somePreference': 42},
                                                      'dashboard': {'changedDuringSession': True}})

    def test_invalid_backup_preserves_preferences_until_repaired(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        helper = SOURCE.with_name('droiddeck-steamvr-settings')
        original = {'steamvr': {'motionSmoothing': True}, 'dashboard': {'unchanged': 42}}
        settings.write_text(json.dumps(original))
        subprocess.run([sys.executable, str(helper), 'apply', str(settings), str(backup)], check=True)
        valid_backup = backup.read_bytes()
        applied = settings.read_bytes()
        invalid = ['truncated {', '{}', '{"section": true, "values": []}',
                   '{"section": false, "values": {"motionSmoothing": [false]}}']
        for content in invalid:
            for operation in ('apply', 'restore'):
                with self.subTest(content=content, operation=operation):
                    backup.write_text(content)
                    result = subprocess.run([sys.executable, str(helper), operation, str(settings), str(backup)],
                                            capture_output=True, text=True)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn('repair the saved section/values and retry restore', result.stderr)
                    self.assertEqual(backup.read_text(), content)
                    self.assertEqual(settings.read_bytes(), applied)
        backup.write_bytes(valid_backup)
        subprocess.run([sys.executable, str(helper), 'restore', str(settings), str(backup)], check=True)
        self.assertEqual(json.loads(settings.read_text()), original)
        self.assertFalse(backup.exists())

    def test_backup_saved_before_new_overrides_keeps_their_current_values(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        helper = SOURCE.with_name('droiddeck-steamvr-settings')
        settings.write_text(json.dumps({'steamvr': {'motionSmoothing': True, 'framesToThrottle': 2}}))
        backup.write_text(json.dumps({'section': True, 'values': {'enableLinuxVulkanAsync': [False, None],
                                                                  'motionSmoothing': [True, True]}}))
        subprocess.run([sys.executable, str(helper), 'apply', str(settings), str(backup)], check=True)
        self.assertEqual(json.loads(settings.read_text())['steamvr']['framesToThrottle'], 0)
        subprocess.run([sys.executable, str(helper), 'restore', str(settings), str(backup)], check=True)
        self.assertEqual(json.loads(settings.read_text()), {'steamvr': {'motionSmoothing': True, 'framesToThrottle': 2}})
        self.assertFalse(backup.exists())

    def test_backup_missing_an_original_override_is_rejected(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        helper = SOURCE.with_name('droiddeck-steamvr-settings')
        settings.write_text(json.dumps({'steamvr': {'motionSmoothing': False}}))
        content = json.dumps({'section': True, 'values': {'motionSmoothing': [True, True]}})
        backup.write_text(content)
        result = subprocess.run([sys.executable, str(helper), 'restore', str(settings), str(backup)],
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(backup.read_text(), content)

    def test_quest_update_preserves_previous_cvp_backup(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        cvp = self.steamvr / 'drivers/cv/bin/linuxarm64/libArcturusPerception.so'
        cvp.parent.mkdir(parents=True)
        cvp.write_bytes(b'updated library')
        backup = Path(str(cvp) + '.droiddeck-disabled')
        backup.write_bytes(b'previous library')
        self.start()
        self.assertFalse(cvp.exists())
        self.assertEqual(backup.read_bytes(), b'previous library')
        self.assertEqual([p.read_bytes() for p in cvp.parent.glob('*.droiddeck-disabled.*')], [b'updated library'])

    def test_start_failure_after_overrides_restores_preferences(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        original = {'steamvr': {'enableLinuxVulkanAsync': False, 'motionSmoothing': True}}
        path.write_text(json.dumps(original))
        cvp = self.steamvr / 'drivers/cv/bin/linuxarm64/libArcturusPerception.so'
        cvp.parent.mkdir(parents=True)
        cvp.touch()
        snapshot = self.root / 'preferences-at-cvp-move'
        self.executable(self.commands / 'mv',
                        f'if [ "$1" = "{cvp}" ]; then cp "{path}" "{snapshot}"; exit 1; fi\n'
                        f'exec "{shutil.which("mv")}" "$@"')
        result = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertIs(json.loads(snapshot.read_text())['steamvr']['motionSmoothing'], False)
        self.assertEqual(json.loads(path.read_text()), original)

    def test_explicit_quest_presenter_enables_the_lease(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questframes'
        self.assertIn('present=questframes lease=1', self.lease_log())

    def test_explicit_diagnostic_override_is_preserved(self):
        self.environment.update(DROIDDECK_VR_PRESENT='questframes', DROIDDECK_VR_PRODUCER_LEASE='0')
        self.assertIn('present=questframes lease=0', self.lease_log())

    def test_flat_presenter_does_not_enable_the_producer_lease(self):
        self.assertIn('present=unset lease=unset', self.lease_log())

    def registration(self):
        return (self.home / '.config/openvr/openvrpaths.vrpath',
                self.home / '.config/openxr/1/active_runtime.json')

    def helper_action(self, action):
        subprocess.run(['sh', str(self.helper), action], env=self.environment, check=True,
                       capture_output=True, timeout=5)

    def test_runtime_is_registered_only_while_a_session_is_active(self):
        vrpath, xr = self.registration()
        self.start()
        self.assertTrue(vrpath.is_file())
        self.assertTrue(xr.is_symlink())
        self.helper_action('status')
        self.assertTrue(vrpath.is_file())
        self.helper_action('stop')
        self.assertFalse(vrpath.exists())
        self.assertFalse(xr.is_symlink())

    def test_idle_status_and_session_start_clear_a_leftover_registration(self):
        vrpath, xr = self.registration()
        for action in ('status', 'unregister'):
            self.start()
            (self.runtime / 'droiddeck-steamvr/active').unlink()
            self.helper_action(action)
            self.assertFalse(vrpath.exists(), action)
            self.assertFalse(xr.is_symlink(), action)

    def test_unregister_leaves_another_runtime_alone(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        xr.parent.mkdir(parents=True)
        vrpath.write_text('{"runtime": ["/opt/other-runtime"]}')
        xr.symlink_to('/opt/monado/openxr_monado.json')
        self.helper_action('unregister')
        self.assertTrue(vrpath.is_file())
        self.assertTrue(xr.is_symlink())

    def launch(self):
        self.executable(self.commands / 'curl', 'echo curl >> "$CURL_CALLS"; exit 22')
        self.environment['CURL_CALLS'] = str(self.root / 'curl-calls')
        self.helper.chmod(0o755)
        return subprocess.run(['sh', str(self.helper), 'launch'], env=self.environment,
                              capture_output=True, text=True, timeout=5)

    def test_quest_launch_hands_a_missing_steamvr_to_the_app_without_downloading_it(self):
        (self.steamvr / 'bin/linuxarm64/vrstartup').unlink()
        state = self.runtime / 'droiddeck-steamvr'
        state.mkdir(parents=True)
        (state / 'quest-immersive').touch()
        result = self.launch()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((state / 'xr-request').is_file())
        self.assertFalse((self.root / 'curl-calls').exists())
        self.assertFalse((state / 'installing').exists())

    def test_launch_elsewhere_still_installs_a_missing_steamvr_itself(self):
        (self.steamvr / 'bin/linuxarm64/vrstartup').unlink()
        result = self.launch()
        self.assertEqual(result.returncode, 1)
        self.assertIn('download failed', result.stdout)
        self.assertTrue((self.root / 'curl-calls').is_file())
        self.assertFalse((self.runtime / 'droiddeck-steamvr/xr-request').exists())


    def package(self):
        payload = io.BytesIO()
        with tarfile.open(fileobj=payload, mode='w') as archive:
            body = b'#!/bin/sh\n' + os.urandom(6000).hex().encode() + b'\n'
            entry = tarfile.TarInfo('opt/steamvr/bin/linuxarm64/vrstartup')
            entry.size = len(body)
            entry.mode = 0o755
            archive.addfile(entry, io.BytesIO(body))
        data = payload.getvalue()
        source = self.root / 'package'
        source.write_bytes(data)
        text = self.helper.read_text()
        for old, new in (('PKG_SIZE=571309057', 'PKG_SIZE=%d' % len(data)),
                         ('PKG_SHA256=90a600775eb3e8856dc475f83166a93a290a0b1f3b4e82a69c8e2a8f06b9ddc9',
                          'PKG_SHA256=' + hashlib.sha256(data).hexdigest())):
            self.assertIn(old, text)
            text = text.replace(old, new)
        self.helper.write_text(text, encoding='utf-8')
        self.executable(self.commands / 'zstd', 'exec cat "$2"')
        self.environment['STEAMVR'] = str(self.root / 'fresh/steamvr')
        return source, len(data)

    def fake_curl(self, source, chunk, exit_code):
        self.executable(self.commands / 'curl', '\n'.join((
            'out=; previous=',
            'for argument in "$@"; do [ "$previous" = -o ] && out=$argument; previous=$argument; done',
            'echo "$*" >> %s' % shlex.quote(str(self.root / 'curl-calls')),
            'have=$(stat -c %s "$out" 2>/dev/null || echo 0)',
            'tail -c +$((have + 1)) %s | head -c %d >> "$out"' % (shlex.quote(str(source)), chunk),
            '[ "$(stat -c %%s "$out")" -lt "$(stat -c %%s %s)" ] || exit 0' % shlex.quote(str(source)),
            'echo "curl: (28) Operation too slow" >&2',
            'exit %d' % exit_code,
        )))

    def install(self):
        return subprocess.run(['sh', str(self.helper), 'install'], env=self.environment,
                              capture_output=True, text=True, timeout=30)

    def install_log(self):
        return (self.home / '.local/share/Steam/logs/droiddeck-steamvr-install.log').read_text()

    def test_install_resumes_a_stalled_download_and_logs_each_step(self):
        source, size = self.package()
        self.fake_curl(source, size // 8 + 1, 28)
        result = self.install()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue((self.root / 'fresh/steamvr/bin/linuxarm64/vrstartup').is_file())
        calls = (self.root / 'curl-calls').read_text().splitlines()
        self.assertEqual(len(calls), 8)
        for call in calls:
            self.assertIn('--speed-limit 1024 --speed-time 60', call)
            self.assertIn('--connect-timeout 30', call)
            self.assertIn('-C -', call)
        log = self.install_log()
        self.assertIn('curl exited 28', log)
        self.assertIn('curl: (28) Operation too slow', log)
        self.assertIn('curl exited 0 with %d of %d bytes' % (size, size), log)
        self.assertIn('checking sha256', log)
        self.assertIn('unpacking SteamVR', log)
        self.assertIn('SteamVR installed in', log)
        self.assertFalse((self.runtime / 'droiddeck-steamvr/installing').exists())
        self.assertFalse((self.home / '.cache/droiddeck-vr/steamvr.pkg.tar.zst').exists())

    def test_install_gives_up_when_the_download_makes_no_progress(self):
        source, size = self.package()
        self.fake_curl(source, 0, 28)
        result = self.install()
        self.assertEqual(result.returncode, 1)
        self.assertEqual(len((self.root / 'curl-calls').read_text().splitlines()), 5)
        self.assertIn('download failed', self.install_log())
        self.assertFalse((self.runtime / 'droiddeck-steamvr/installing').exists())
        self.assertFalse((self.root / 'fresh/steamvr').exists())

    def test_install_removes_a_corrupt_download(self):
        source, size = self.package()
        self.fake_curl(source, size, 0)
        corrupt = self.home / '.cache/droiddeck-vr/steamvr.pkg.tar.zst'
        corrupt.parent.mkdir(parents=True)
        corrupt.write_bytes(b'x' * size)
        result = self.install()
        self.assertEqual(result.returncode, 1)
        self.assertFalse((self.root / 'curl-calls').exists())
        self.assertIn('checksum mismatch', self.install_log())
        self.assertFalse(corrupt.exists())

    def test_status_reports_download_progress(self):
        partial = self.home / '.cache/droiddeck-vr/steamvr.pkg.tar.zst'
        partial.parent.mkdir(parents=True)
        partial.write_bytes(b'x' * 1234)
        result = subprocess.run(['sh', str(self.helper), 'status'], env=self.environment,
                                capture_output=True, text=True, timeout=5, check=True)
        self.assertIn('downloaded=1234 size=571309057', result.stdout)
        partial.unlink()
        result = subprocess.run(['sh', str(self.helper), 'status'], env=self.environment,
                                capture_output=True, text=True, timeout=5, check=True)
        self.assertIn('downloaded=0 size=571309057', result.stdout)

if __name__ == '__main__':
    unittest.main()
