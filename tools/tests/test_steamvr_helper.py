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

try:
    import fcntl
except ImportError:
    fcntl = None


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
                                               'framesToThrottle': 0, 'powersaveFramesToThrottle': 0,
                                               'systemLayerWidth': 1680, 'systemLayerHeight': 1760})
        self.assertFalse(cvp.exists())
        self.assertEqual(Path(str(cvp) + '.droiddeck-disabled').read_bytes(), b'frame-only backend')

    def test_quest_system_layer_size_follows_runtime_display_mode(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        for mode, size in (('3360x1760@120', (1680, 1760)), ('10368x4800@90', (5184, 4800)),
                           ('2840x1300@75', (1420, 1300))):
            with self.subTest(mode=mode):
                self.executable(self.driver / 'xr-display-mode', 'echo ' + mode)
                self.assertEqual(self.start().read_text().strip(), 'display=' + mode)
                section = json.loads(path.read_text())['steamvr']
                self.assertEqual((section['systemLayerWidth'], section['systemLayerHeight']), size)

    def test_quest_system_layer_size_uses_explicit_mode_without_running_reader(self):
        self.environment.update(DROIDDECK_VR_PRESENT='questwsi', DROIDDECK_VR_DISPLAY_MODE='4640x2080@90')
        self.executable(self.driver / 'xr-display-mode', 'touch "$HOME/reader-was-run"; echo 3360x1760@120')
        self.assertEqual(self.start().read_text().strip(), 'display=4640x2080@90')
        section = json.loads((self.home / '.local/share/Steam/config/steamvr.vrsettings').read_text())['steamvr']
        self.assertEqual((section['systemLayerWidth'], section['systemLayerHeight']), (2320, 2080))
        self.assertFalse((self.home / 'reader-was-run').exists())

    def test_quest_settings_preserve_other_preferences_and_start_is_idempotent(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        original = {'steamvr': {'somePreference': 42, 'supersampleManualOverride': False, 'supersampleScale': 0.7},
                    'dashboard': {'somePreference': True},
                    'GpuSpeed': {'gpuSpeedRenderTargetScale': 0.1, 'gpuSpeedCount': 3},
                    'steam.app.12345': {'resolutionScale': 80, 'motionSmoothing': True, 'systemLayerWidth': 777}}
        path.write_text(json.dumps(original))
        self.start()
        self.start()
        settings = json.loads(path.read_text())
        for key, value in original['steamvr'].items():
            self.assertEqual(settings['steamvr'][key], value)
        for key in ('dashboard', 'GpuSpeed', 'steam.app.12345'):
            self.assertEqual(settings[key], original[key])
        self.helper_action('stop')
        self.assertEqual(json.loads(path.read_text()), original)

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

    def update_settings(self, operation, settings, backup):
        result = subprocess.run([sys.executable, str(SOURCE.with_name('droiddeck-steamvr-settings')),
                                 operation, str(settings), str(backup)], env=self.environment,
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result

    def test_system_layer_preferences_are_backed_up_and_restored_per_key(self):
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '10368x4800@90'
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        for sizes in ({}, {'systemLayerWidth': 900}, {'systemLayerHeight': 800},
                      {'systemLayerWidth': 900, 'systemLayerHeight': 800}):
            with self.subTest(sizes=sizes):
                original = {'steamvr': {'motionSmoothing': True, 'somePreference': 42, **sizes}}
                settings.write_text(json.dumps(original))
                self.update_settings('apply', settings, backup)
                values = json.loads(backup.read_text())['values']
                for key in ('systemLayerWidth', 'systemLayerHeight'):
                    self.assertEqual(values[key], [key in sizes, sizes.get(key)])
                applied = json.loads(settings.read_text())
                self.assertEqual(applied['steamvr']['systemLayerWidth'], 5184)
                self.assertEqual(applied['steamvr']['systemLayerHeight'], 4800)
                applied['steamvr']['changedDuringSession'] = True
                settings.write_text(json.dumps(applied))
                self.update_settings('restore', settings, backup)
                original['steamvr']['changedDuringSession'] = True
                self.assertEqual(json.loads(settings.read_text()), original)
                self.assertFalse(backup.exists())

    def test_system_layer_restore_removes_a_previously_missing_steamvr_section(self):
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '3360x1760@120'
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        original = {'steam.app.12345': {'resolutionScale': 80}}
        settings.write_text(json.dumps(original))
        self.update_settings('apply', settings, backup)
        self.assertFalse(json.loads(backup.read_text())['section'])
        self.update_settings('restore', settings, backup)
        self.assertEqual(json.loads(settings.read_text()), original)
        restored = settings.read_bytes()
        self.update_settings('restore', settings, backup)
        self.assertEqual(settings.read_bytes(), restored)

    def test_missing_or_invalid_mode_skips_only_system_layer_overrides(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        original = {'steamvr': {'motionSmoothing': True, 'systemLayerWidth': 900, 'systemLayerHeight': 800}}
        for mode in (None, '', 'invalid', '3361x1760@120', '0x1760@120', '3360x0@120',
                     '3360x1760@0', '3360x1760', '-3360x1760@120', '3360x1760@120junk',
                     '3360x1760@120\n', '3360x1760@90.5'):
            with self.subTest(mode=mode):
                self.environment.pop('DROIDDECK_VR_DISPLAY_MODE', None)
                if mode is not None:
                    self.environment['DROIDDECK_VR_DISPLAY_MODE'] = mode
                settings.write_text(json.dumps(original))
                result = self.update_settings('apply', settings, backup)
                self.assertIn('DROIDDECK_VR_DISPLAY_MODE=', result.stderr)
                self.assertIn('Skipping systemLayerWidth/systemLayerHeight', result.stderr)
                section = json.loads(settings.read_text())['steamvr']
                self.assertEqual(section['systemLayerWidth'], 900)
                self.assertEqual(section['systemLayerHeight'], 800)
                self.assertEqual(section['motionSmoothing'], False)
                self.assertEqual(section['enableLinuxVulkanAsync'], True)
                self.assertEqual(section['framesToThrottle'], 0)
                self.assertEqual(section['powersaveFramesToThrottle'], 0)
                values = json.loads(backup.read_text())['values']
                self.assertNotIn('systemLayerWidth', values)
                self.assertNotIn('systemLayerHeight', values)
                self.update_settings('restore', settings, backup)
                self.assertEqual(json.loads(settings.read_text()), original)

    def test_repeated_apply_keeps_original_backup_across_mode_changes_and_invalid_mode(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        original = {'steamvr': {'systemLayerWidth': 900, 'motionSmoothing': True}}
        settings.write_text(json.dumps(original))
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '3360x1760@120'
        self.update_settings('apply', settings, backup)
        saved = backup.read_bytes()
        applied = settings.read_bytes()
        self.update_settings('apply', settings, backup)
        self.assertEqual(settings.read_bytes(), applied)
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = 'invalid'
        self.update_settings('apply', settings, backup)
        self.assertEqual(settings.read_bytes(), applied)
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '10368x4800@90'
        self.update_settings('apply', settings, backup)
        self.assertEqual(backup.read_bytes(), saved)
        section = json.loads(settings.read_text())['steamvr']
        self.assertEqual((section['systemLayerWidth'], section['systemLayerHeight']), (5184, 4800))
        self.update_settings('restore', settings, backup)
        self.assertEqual(json.loads(settings.read_text()), original)

    def test_apply_upgrades_old_backups_with_system_layer_values_only_once(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        original = {'steamvr': {'motionSmoothing': True, 'framesToThrottle': 2, 'systemLayerWidth': 900}}
        for with_throttle in (False, True):
            with self.subTest(with_throttle=with_throttle):
                values = {'enableLinuxVulkanAsync': [False, None], 'motionSmoothing': [True, True]}
                if with_throttle:
                    values.update(framesToThrottle=[True, 2], powersaveFramesToThrottle=[False, None])
                settings.write_text(json.dumps(original))
                backup.write_text(json.dumps({'section': True, 'values': values}))
                self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '3360x1760@120'
                self.update_settings('apply', settings, backup)
                upgraded = json.loads(backup.read_text())['values']
                self.assertEqual(upgraded['systemLayerWidth'], [True, 900])
                self.assertEqual(upgraded['systemLayerHeight'], [False, None])
                saved = backup.read_bytes()
                self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '10368x4800@90'
                self.update_settings('apply', settings, backup)
                self.assertEqual(backup.read_bytes(), saved)
                self.update_settings('restore', settings, backup)
                self.assertEqual(json.loads(settings.read_text()), original)

    def test_restore_old_backup_leaves_unrecorded_system_layer_preferences_alone(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        original = {'steamvr': {'systemLayerWidth': 900, 'systemLayerHeight': 800}}
        for with_throttle in (False, True):
            with self.subTest(with_throttle=with_throttle):
                values = {'enableLinuxVulkanAsync': [False, None], 'motionSmoothing': [False, None]}
                if with_throttle:
                    values.update(framesToThrottle=[False, None], powersaveFramesToThrottle=[False, None])
                settings.write_text(json.dumps(original))
                backup.write_text(json.dumps({'section': True, 'values': values}))
                self.update_settings('restore', settings, backup)
                self.assertEqual(json.loads(settings.read_text()), original)
                self.assertFalse(backup.exists())

    def test_mode_becoming_available_adds_backup_entries_before_overriding(self):
        settings = self.root / 'steamvr.vrsettings'
        backup = self.root / 'quest-backup.json'
        original = {'steamvr': {'systemLayerHeight': 800}}
        settings.write_text(json.dumps(original))
        self.update_settings('apply', settings, backup)
        self.environment['DROIDDECK_VR_DISPLAY_MODE'] = '3360x1760@120'
        self.update_settings('apply', settings, backup)
        values = json.loads(backup.read_text())['values']
        self.assertEqual(values['systemLayerWidth'], [False, None])
        self.assertEqual(values['systemLayerHeight'], [True, 800])
        self.update_settings('restore', settings, backup)
        self.assertEqual(json.loads(settings.read_text()), original)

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
        original = {'steamvr': {'enableLinuxVulkanAsync': False, 'motionSmoothing': True,
                               'systemLayerWidth': 900, 'systemLayerHeight': 800},
                    'GpuSpeed': {'gpuSpeedRenderTargetScale': 0.1},
                    'steam.app.12345': {'resolutionScale': 80}}
        path.write_text(json.dumps(original))
        cvp = self.steamvr / 'drivers/cv/bin/linuxarm64/libArcturusPerception.so'
        cvp.parent.mkdir(parents=True)
        cvp.touch()
        self.executable(self.commands / 'mv', 'exit 1')
        result = subprocess.run(['sh', str(self.helper), 'start'], env=self.environment,
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(json.loads(path.read_text()), original)
        self.assertFalse((self.home / '.local/share/droiddeck/steamvr-quest-settings.json').exists())

    def test_explicit_quest_presenter_enables_the_lease(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questframes'
        self.assertIn('present=questframes lease=1', self.lease_log())
        self.assertFalse((self.home / '.local/share/Steam/config/steamvr.vrsettings').exists())
        self.assertFalse((self.home / '.local/share/droiddeck/steamvr-quest-settings.json').exists())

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

    def test_idle_cleanup_restores_preferences_after_whole_session_termination(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        path.parent.mkdir(parents=True)
        original = {'steamvr': {'systemLayerWidth': 1440, 'motionSmoothing': True},
                    'steam.app.438100': {'resolutionScale': 20}}
        path.write_text(json.dumps(original))
        for action in ('status', 'unregister'):
            with self.subTest(action=action):
                self.start()
                (self.runtime / 'droiddeck-steamvr/active').unlink()
                self.helper_action(action)
                self.assertEqual(json.loads(path.read_text()), original)
                self.assertFalse((self.home / '.local/share/droiddeck/steamvr-quest-settings.json').exists())

    @unittest.skipUnless(fcntl, 'requires POSIX file locks')
    def test_idle_cleanup_preserves_preferences_while_start_is_locked(self):
        self.environment['DROIDDECK_VR_PRESENT'] = 'questwsi'
        self.start()
        (self.runtime / 'droiddeck-steamvr/active').unlink()
        path = self.home / '.local/share/Steam/config/steamvr.vrsettings'
        applied = path.read_bytes()
        with (self.runtime / 'droiddeck-steamvr/start.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            self.helper_action('unregister')
            self.assertEqual(path.read_bytes(), applied)
        self.helper_action('unregister')
        self.assertNotIn('systemLayerWidth', json.loads(path.read_text()).get('steamvr', {}))

    def test_unregister_leaves_another_runtime_alone(self):
        vrpath, xr = self.registration()
        vrpath.parent.mkdir(parents=True)
        xr.parent.mkdir(parents=True)
        vrpath.write_text('{"runtime": ["/opt/other-runtime"]}')
        xr.symlink_to('/opt/monado/openxr_monado.json')
        self.helper_action('unregister')
        self.assertTrue(vrpath.is_file())
        self.assertTrue(xr.is_symlink())


if __name__ == '__main__':
    unittest.main()
