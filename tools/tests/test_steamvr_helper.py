import os
import json
import shutil
import socket
import subprocess
import sys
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
        self.helper.write_text(SOURCE.read_text().replace('/run/droiddeck/droiddeck-xr-frames',
                                                        str(self.runtime / 'droiddeck-xr-frames')), encoding='utf-8')
        self.executable(self.commands / 'pgrep', 'exit 1')
        self.executable(self.commands / 'sleep', 'exit 0')
        self.executable(self.commands / 'xset', 'exit 0')
        self.executable(self.commands / 'setsid', 'exec "$@"')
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
        self.executable(self.commands / 'mv', 'exit 1')
        result = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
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

    def test_openxr_runtime_is_registered_only_while_a_session_is_active(self):
        vrpath, xr = self.registration()
        self.start()
        self.assertTrue(vrpath.is_file())
        self.assertTrue(xr.is_symlink())
        self.helper_action('status')
        self.assertTrue(vrpath.is_file())
        self.assertTrue(xr.is_symlink())
        self.helper_action('stop')
        self.assertTrue(vrpath.is_file())
        self.assertFalse(xr.is_symlink())

    def test_idle_status_and_unregister_clear_stale_openxr_runtime_but_keep_installed_openvr_path(self):
        vrpath, xr = self.registration()
        for action in ('status', 'unregister'):
            self.start()
            (self.runtime / 'droiddeck-steamvr/active').unlink()
            self.helper_action(action)
            self.assertTrue(vrpath.is_file(), action)
            self.assertFalse(xr.is_symlink(), action)

    def test_status_registers_openvr_path_for_installed_runtime_without_session(self):
        vrpath, xr = self.registration()
        self.assertFalse(vrpath.exists())
        self.assertFalse(xr.exists())
        self.helper_action('status')
        self.assertTrue(vrpath.is_file())
        self.assertFalse(xr.exists())
        vrpath_data = json.loads(vrpath.read_text())
        self.assertEqual(vrpath_data['runtime'], [str(self.steamvr)])

    def test_an_unreadable_registry_is_left_alone(self):
        vrpath, xr = self.registration()
        vrpath.mkdir(parents=True)
        self.helper_action('status')
        self.assertTrue(vrpath.is_dir())

    def test_status_removes_openvr_path_when_not_installed(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        xr.parent.mkdir(parents=True)
        vrpath.write_text('{"runtime": ["' + str(self.steamvr) + '"]}')
        xr.symlink_to(self.steamvr / 'steamxr_linuxarm64.json')
        (self.steamvr / 'bin/linuxarm64/vrstartup').unlink()
        self.helper_action('status')
        self.assertFalse(vrpath.exists())
        self.assertFalse(xr.is_symlink())

    def test_empty_or_malformed_registry_is_recovered_by_status(self):
        for content in ('', '{}', '{not json', '[]'):
            vrpath, xr = self.registration()
            vrpath.parent.mkdir(parents=True, exist_ok=True)
            vrpath.write_text(content)
            self.helper_action('status')
            self.assertEqual(json.loads(vrpath.read_text())['runtime'], [str(self.steamvr)], content)

    def test_concurrent_status_and_forced_start_registration_keep_steamvr_first(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True, exist_ok=True)
        vrpath.write_text(json.dumps({'runtime': ['/opt/other-runtime', str(self.steamvr)]}))
        self.helper_action('status')
        self.assertEqual(json.loads(vrpath.read_text())['runtime'][0], '/opt/other-runtime')
        self.assertTrue((vrpath.parent / '.openvrpaths.lock').is_file())

    def test_unregister_leaves_another_runtime_alone(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        xr.parent.mkdir(parents=True)
        other_vrpath = '{"runtime": ["/opt/other-runtime"]}'
        vrpath.write_text(other_vrpath)
        xr.symlink_to('/opt/monado/openxr_monado.json')
        self.helper_action('unregister')
        self.assertEqual(vrpath.read_text(), other_vrpath)
        self.assertEqual(os.readlink(xr), '/opt/monado/openxr_monado.json')

    def test_status_and_unregister_keep_foreign_runtime_alongside_steamvr_in_either_order(self):
        for action in ('status', 'unregister'):
            for order in (('/opt/other-runtime', str(self.steamvr)), (str(self.steamvr), '/opt/other-runtime')):
                vrpath, xr = self.registration()
                vrpath.parent.mkdir(parents=True, exist_ok=True)
                vrpath.write_text(json.dumps({
                    'runtime': list(order),
                    'external_drivers': ['/opt/other-driver'],
                    'config': ['/opt/other-config'],
                    'log': ['/opt/other-log'],
                }))
                self.helper_action(action)
                data = json.loads(vrpath.read_text())
                self.assertEqual(data['runtime'], list(order), (action, order))
                self.assertIn('/opt/other-driver', data['external_drivers'])
                self.assertIn('/opt/other-config', data['config'])
                self.assertIn('/opt/other-log', data['log'])
                self.assertEqual(len(data['external_drivers']), 2)
                self.assertEqual(sorted(p.name for p in vrpath.parent.iterdir() if p.name != '.openvrpaths.lock'), [vrpath.name])

    def test_missing_driver_removes_only_the_owned_registration(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        vrpath.write_text(json.dumps({
            'runtime': [str(self.steamvr), '/opt/other-runtime'],
            'external_drivers': [str(self.root / 'driver/droiddeck'), '/opt/other-driver'],
            'config': ['/opt/other-config'],
        }))
        (self.driver / 'driver_droiddeck.so').unlink()
        self.helper_action('status')
        data = json.loads(vrpath.read_text())
        self.assertEqual(data['runtime'], ['/opt/other-runtime'])
        self.assertEqual(data['external_drivers'], ['/opt/other-driver'])
        self.assertEqual(data['config'], ['/opt/other-config'])
        self.assertEqual(sorted(p.name for p in vrpath.parent.iterdir() if p.name != '.openvrpaths.lock'), [vrpath.name])

    def test_forced_start_puts_steamvr_first_among_runtimes(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        vrpath.write_text(json.dumps({'runtime': ['/opt/other-runtime']}))
        self.start()
        self.assertEqual(json.loads(vrpath.read_text())['runtime'], [str(self.steamvr), '/opt/other-runtime'])

    def test_forced_start_removes_duplicate_steamvr_entries(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        vrpath.write_text(json.dumps({'runtime': ['/opt/other-runtime', str(self.steamvr), str(self.steamvr)]}))
        self.start()
        self.assertEqual(json.loads(vrpath.read_text())['runtime'], [str(self.steamvr), '/opt/other-runtime'])

    def test_status_removes_owned_openvr_path_when_driver_is_missing(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        vrpath.write_text('{"runtime": ["' + str(self.steamvr) + '"]}')
        (self.driver / 'driver_droiddeck.so').unlink()
        for action in ('status', 'unregister'):
            self.helper_action(action)
            self.assertFalse(vrpath.exists(), action)


if __name__ == '__main__':
    unittest.main()
