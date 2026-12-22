import io
import json
import os
from pathlib import Path
import runpy
import socket
import shutil
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'
xbox = runpy.run_path(str(BIN / 'droiddeck-xbox'))


class XboxLaunchTest(unittest.TestCase):
    def test_other_stores_keep_their_existing_launch(self):
        with tempfile.TemporaryDirectory() as root:
            folder = Path(root)
            (folder / '.droiddeck-store.json').write_text(json.dumps({'store': 'gog', 'id': '1'}))
            self.assertIsNone(xbox['launch'](['/proton', 'waitforexitandrun', str(folder / 'Game.exe')], {}))

    def test_renewal_retries_a_timeout_and_stops_after_rejection(self):
        stopped = unittest.mock.Mock()
        stopped.wait.side_effect = [False, False, False, AssertionError('renewed a rejected lease')]
        ask = unittest.mock.Mock(side_effect=[None, {'ok': True}, {'ok': False}])
        xbox['renew_lease'](ask, Path('/channel'), 'GAME', 'lease-1', stopped)
        self.assertEqual(ask.call_count, 3)

    def test_stopping_a_launch_stops_renewal_without_another_request(self):
        stopped = threading.Event()
        stopped.set()
        ask = unittest.mock.Mock()
        xbox['renew_lease'](ask, Path('/channel'), 'GAME', 'lease-1', stopped)
        ask.assert_not_called()

    def test_missing_store_detector_keeps_stock_launch(self):
        for error in (FileNotFoundError('missing'), RuntimeError('module initialization failed')):
            with self.subTest(error=error), patch('runpy.run_path', side_effect=error):
                self.assertIsNone(xbox['launch'](['/proton', 'waitforexitandrun', '/Game.exe'], {}))

    def test_launch_uses_prepared_image_and_never_receives_account_credentials(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'runtime/windows'
            runtime.mkdir(parents=True)
            for name in xbox['DLLS']:
                (runtime / name).write_bytes(b'MZ')
            store = {'find_store_game': lambda argv: (root, {'store': 'xbox', 'id': 'GAME'}),
                     'ask': unittest.mock.Mock(return_value={'ok': True, 'socket': '/service', 'lease': 'lease-1',
                                                            'exe': '/private/Game.exe', 'playfab': 'game-token',
                                                            'mountRoot': '/launch/xodus-mounts-1'})}
            close = unittest.mock.Mock()
            with patch('runpy.run_path', return_value=store), patch.dict(xbox['launch'].__globals__, RUNTIME=runtime.parent), \
                 patch.dict(xbox['launch'].__globals__, bridge=lambda path: (1234, 'key', close)), \
                 patch.dict(xbox['launch'].__globals__, wine=unittest.mock.Mock(return_value=7)):
                launch = xbox['launch']
                self.assertEqual(launch(['/proton', 'waitforexitandrun', '/encrypted/Game.exe'],
                                        {'DD_LAUNCH_DIR': '/launch', 'DROIDDECK_XBOX_CREDENTIAL_SOCKET': 'stale',
                                         'DROIDDECK_XBOX_CREDENTIAL_PORT': '4100', 'DROIDDECK_XBOX_CREDENTIAL_KEY': 'stale-key'}), 7)
                wine = launch.__globals__['wine']
                self.assertEqual(wine.call_args.args[0], ['/private/Game.exe'])
                env = wine.call_args.args[1]
                for name in ('DROIDDECK_XBOX_CREDENTIAL_SOCKET', 'DROIDDECK_XBOX_CREDENTIAL_PORT', 'DROIDDECK_XBOX_CREDENTIAL_KEY'):
                    self.assertNotIn(name, env)
                self.assertEqual(env['XODUS_XSTS_PLAYFAB'], 'game-token')
                self.assertEqual(env['XODUS_MOUNT_ROOT'], 'Z:\\launch\\xodus-mounts-1')
            close.assert_called_once()
            self.assertEqual(store['ask'].call_args.args[1], {'op': 'xbox-released', 'lease': 'lease-1'})

    def launch_env(self, env):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'runtime/windows'
            runtime.mkdir(parents=True)
            for name in xbox['DLLS']:
                (runtime / name).write_bytes(b'MZ')
            store = {'find_store_game': lambda argv: (root, {'store': 'xbox', 'id': 'GAME'}),
                     'ask': unittest.mock.Mock(return_value={'ok': True, 'socket': '/service', 'lease': 'lease-1',
                                                            'exe': '/private/Game.exe'})}
            wine = unittest.mock.Mock(return_value=0)
            with patch('runpy.run_path', return_value=store), \
                 patch.dict(xbox['launch'].__globals__, RUNTIME=runtime.parent, wine=wine,
                            bridge=lambda path: (1234, 'key', lambda: None)):
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', '/encrypted/Game.exe'],
                                                dict(env, DD_LAUNCH_DIR='/launch')), 0)
            return wine.call_args.args[1]

    def test_game_logs_get_the_runtime_store_and_sign_in_results(self):
        with tempfile.TemporaryDirectory() as logs:
            env = self.launch_env({'PROTON_LOG_DIR': logs})
            for name, file in xbox['RUNTIME_LOGS']:
                self.assertEqual(env[name], 'Z:' + str(Path(logs) / file).replace('/', '\\'))
                self.assertEqual((Path(logs) / file).read_bytes(), b'')

    def test_runtime_results_stay_off_without_game_logs(self):
        for env in ({}, {'PROTON_LOG_DIR': ''}, {'PROTON_LOG_DIR': 'relative/logs'}, {'PROTON_LOG_DIR': '/missing/logs'}):
            with self.subTest(env=env):
                launched = self.launch_env(env)
                for name, _ in xbox['RUNTIME_LOGS']:
                    self.assertNotIn(name, launched)

    def test_runtime_results_keep_earlier_lines_and_never_follow_links(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            logs = root / 'logs'
            logs.mkdir()
            outside = root / 'outside.txt'
            outside.write_text('private')
            store, sign_in, rejections = (logs / file for _, file in xbox['RUNTIME_LOGS'])
            store.write_text('STORE_META api=20\n')
            sign_in.symlink_to(outside)
            found = xbox['runtime_logs']({'PROTON_LOG_DIR': str(logs)})
            self.assertEqual(store.read_text(), 'STORE_META api=20\n')
            self.assertNotIn('XUSER_AUTH_METADATA_LOG', found)
            self.assertEqual(outside.read_text(), 'private')
            self.assertEqual(found['XUSER_AUTH_REJECTION_LOG'], 'Z:' + str(rejections).replace('/', '\\'))
            linked = root / 'linked'
            linked.symlink_to(logs)
            self.assertEqual(xbox['runtime_logs']({'PROTON_LOG_DIR': str(linked)}), {})

    def test_runtime_results_need_a_path_the_runtime_can_open(self):
        with tempfile.TemporaryDirectory() as root:
            logs = Path(root) / ('g' * 240)
            logs.mkdir()
            self.assertEqual(xbox['runtime_logs']({'PROTON_LOG_DIR': str(logs)}), {})
            self.assertEqual(list(logs.iterdir()), [])

    def test_bridge_start_failure_still_releases_the_lease(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'windows'
            runtime.mkdir()
            for name in xbox['DLLS']:
                (runtime / name).touch()
            ask = unittest.mock.Mock(return_value={'ok': True, 'socket': '/service', 'lease': 'lease-1'})
            with patch('runpy.run_path', return_value={'find_store_game': lambda argv: (root, {'store': 'xbox', 'id': 'GAME'}), 'ask': ask}), \
                 patch.dict(xbox['launch'].__globals__, RUNTIME=root, bridge=unittest.mock.Mock(side_effect=OSError('bind failed'))):
                with self.assertRaises(OSError):
                    xbox['launch'](['/proton', 'waitforexitandrun', '/Game.exe'], {'DD_LAUNCH_DIR': '/launch'})
            self.assertEqual(ask.call_args.args[1], {'op': 'xbox-released', 'lease': 'lease-1'})

    def test_bridge_authenticates_before_forwarding(self):
        with tempfile.TemporaryDirectory() as root:
            path = str(Path(root) / 'service.sock')
            upstream = socket.socket(socket.AF_UNIX)
            upstream.bind(path); upstream.listen(1); upstream.settimeout(3)
            received = []
            def serve():
                connection, _ = upstream.accept()
                with connection:
                    received.append(connection.recv(8))
                    connection.sendall(b'reply')
            worker = threading.Thread(target=serve); worker.start()
            port, key, close = xbox['bridge'](path)
            try:
                with socket.create_connection(('127.0.0.1', port), timeout=2) as denied:
                    denied.sendall(b'x' * 64)
                    self.assertEqual(denied.recv(1), b'')
                with socket.create_connection(('127.0.0.1', port), timeout=2) as client:
                    client.sendall(key[:20].encode())
                    client.sendall(key[20:].encode() + b'request')
                    self.assertEqual(client.recv(5), b'reply')
                worker.join(3)
                self.assertFalse(worker.is_alive())
                self.assertEqual(received, [b'request'])
            finally:
                close(); upstream.close()

    def test_wine_wrapper_preserves_selected_proton_args_and_prefix_isolation(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            prefix = root / 'compat/pfx'
            prefix.mkdir(parents=True)
            runtime = root / 'runtime/windows'; runtime.mkdir(parents=True)
            for name in xbox['DLLS']:
                (runtime / name).write_bytes(b'MZ-synthetic')
            command = root / 'command.json'
            command.write_text(json.dumps(['/selected/proton', 'waitforexitandrun', '/encrypted/Game.exe', '--custom', 'two words']))
            env = {'STEAM_COMPAT_DATA_PATH': str(prefix.parent), 'DROIDDECK_XBOX_COMMAND_FILE': str(command),
                   'DROIDDECK_XBOX_CREDENTIAL_SOCKET': 'private-account-channel', 'DROIDDECK_XBOX_CREDENTIAL_PORT': '4100',
                   'DROIDDECK_XBOX_CREDENTIAL_KEY': 'private-key', 'XODUS_BRIDGE_KEY': 'runtime-key'}
            with patch.dict(os.environ, env), patch.dict(xbox['wine'].__globals__, RUNTIME=runtime.parent), patch('subprocess.run') as initialize, patch('subprocess.call', return_value=7) as call:
                initialize.return_value.returncode = 0
                self.assertEqual(xbox['wine'](['/private-view/Game.exe']), 7)
                argv = call.call_args.args[0]
                self.assertEqual(argv, ['/selected/proton', 'waitforexitandrun', '/private-view/Game.exe', '--custom', 'two words'])
                self.assertIn('xgameruntime=n', call.call_args.kwargs['env']['WINEDLLOVERRIDES'])
                self.assertEqual((prefix / 'drive_c/windows/system32/xgameruntime.dll').read_bytes(), b'MZ-synthetic')
                initialize.assert_called_once()
                for child in (initialize, call):
                    child_env = child.call_args.kwargs['env']
                    for name in ('DROIDDECK_XBOX_CREDENTIAL_SOCKET', 'DROIDDECK_XBOX_CREDENTIAL_PORT', 'DROIDDECK_XBOX_CREDENTIAL_KEY'):
                        self.assertNotIn(name, child_env)
                    self.assertNotIn('DROIDDECK_XBOX_COMMAND_FILE', child_env)
                    self.assertEqual(child_env['XODUS_BRIDGE_KEY'], 'runtime-key')

    def test_launch_view_runs_from_its_own_folder_on_a_short_drive_letter(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            prefix = root / 'compat/pfx'
            prefix.mkdir(parents=True)
            runtime = root / 'runtime/windows'; runtime.mkdir(parents=True)
            for name in xbox['DLLS']:
                (runtime / name).write_bytes(b'MZ-synthetic')
            view = root / 'files/xbox-runtime/views/launch-4093691424/droiddeck-xbox-1ZpM3D'
            (view / 'Bin').mkdir(parents=True)
            command = root / 'command.json'
            command.write_text(json.dumps(['/selected/proton', 'waitforexitandrun', '/encrypted/Game.exe']))
            env = {'STEAM_COMPAT_DATA_PATH': str(prefix.parent), 'DROIDDECK_XBOX_COMMAND_FILE': str(command)}
            seen = []
            def call(argv, **kwargs):
                seen.append((argv, os.readlink(prefix / 'dosdevices/x:')))
                return 0
            with patch.dict(os.environ, env), patch.dict(xbox['wine'].__globals__, RUNTIME=runtime.parent), patch('subprocess.run') as initialize, patch('subprocess.call', side_effect=call):
                initialize.return_value.returncode = 0
                self.assertEqual(xbox['wine']([str(view / 'Bin/Game.exe')]), 0)
            self.assertEqual(seen, [(['/selected/proton', 'waitforexitandrun', 'X:\\droiddeck-xbox-1ZpM3D\\Bin\\Game.exe'], str(view.parent))])
            self.assertFalse(os.path.lexists(prefix / 'dosdevices/x:'))

    def test_view_drive_keeps_drives_in_use_and_reuses_a_stale_view(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            devices = root / 'pfx/dosdevices'; devices.mkdir(parents=True)
            views = root / 'views'
            live = views / 'launch-1/droiddeck-xbox-live'; live.mkdir(parents=True)
            view = views / 'launch-2/droiddeck-xbox-new'; view.mkdir(parents=True)
            (devices / 'x:').symlink_to(live)
            (devices / 'w:').symlink_to(root / 'games')
            (devices / 'v:').symlink_to(views / 'launch-0/droiddeck-xbox-gone')
            exe, link = xbox['view_drive'](root / 'pfx', str(view / 'Game.exe'))
            self.assertEqual((exe, link), ('V:\\droiddeck-xbox-new\\Game.exe', devices / 'v:'))
            self.assertEqual(os.readlink(devices / 'v:'), str(view.parent))
            self.assertEqual(os.readlink(devices / 'x:'), str(live))
            self.assertEqual(sorted(p.name for p in devices.iterdir()), ['v:', 'w:', 'x:'])
            self.assertEqual(xbox['view_drive'](root / 'pfx', '/games/Game.exe'), ('/games/Game.exe', None))

    def test_package_install_actions_run_once_and_stay_inside_the_game(self):
        with tempfile.TemporaryDirectory() as root:
            game, prefix = Path(root) / 'game', Path(root) / 'pfx'
            (game / 'Installers').mkdir(parents=True)
            (game / 'Installers' / 'GameInputRedist.msi').write_bytes(b'msi')
            (game / 'Emu.exe').write_bytes(b'exe')
            (Path(root) / 'outside.msi').write_bytes(b'msi')
            (game / 'MicrosoftGame.config').write_text(
                '<Game><DesktopRegistration><CustomInstallActions><Folder>Installers</Folder><InstallActionList>'
                '<InstallAction File="GameInputRedist.msi" Name="InstallGameInput" Arguments="/quiet"/>'
                '<InstallAction File="..\\..\\outside.msi" Name="Escape"/>'
                '</InstallActionList></CustomInstallActions></DesktopRegistration></Game>')
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/selected/proton', prefix, str(game / 'Emu.exe'), {'A': '1'})
                xbox['run_install_actions']('/selected/proton', prefix, str(game / 'Emu.exe'), {'A': '1'})
            self.assertEqual(child.call_count, 1)
            command = child.call_args.args[0]
            self.assertEqual(command[:4], ['/selected/proton', 'run', 'msiexec', '/i'])
            self.assertTrue(command[4].startswith('Z:') and command[4].endswith('GameInputRedist.msi'))
            self.assertEqual(command[5:], ['/quiet'])
            # The Xbox store accepts the file name in any case.
            (game / 'MicrosoftGame.config').rename(game / 'microsoftgame.config')
            self.assertEqual(xbox['game_config'](str(game / 'Emu.exe')), game / 'microsoftgame.config')
            # A manifest that does not parse gives way to one in a parent folder, as in droiddeck-game-env.
            (game / 'Sub').mkdir()
            (game / 'Sub' / 'microsoftgame.config').write_text('<Game><Identity')
            self.assertEqual(xbox['game_config'](str(game / 'Sub' / 'Emu.exe')), game / 'microsoftgame.config')

    def test_original_xbox_games_keep_the_gameinput_redistributable_without_its_service_class(self):
        key = '[Software\\\\Classes\\\\CLSID\\\\{B773D0F8-01F8-41E7-9F23-6871DA0AACFF}] 1796254516\n'
        delete = ['delete', 'HKLM\\Software\\Classes\\CLSID\\{B773D0F8-01F8-41E7-9F23-6871DA0AACFF}', '/f']
        with tempfile.TemporaryDirectory() as root:
            game, prefix = Path(root) / 'game', Path(root) / 'pfx'
            (game / 'Installers').mkdir(parents=True)
            prefix.mkdir()
            for name in ('GameInputRedist.msi', 'other.msi'):
                (game / 'Installers' / name).write_bytes(b'msi')
            (game / 'Emu.exe').write_bytes(b'exe')
            actions = ('<CustomInstallActions><Folder>Installers</Folder><InstallActionList>'
                       '<InstallAction File="GameInputRedist.msi" Name="InstallGameInput" Arguments="/quiet"/>'
                       '<InstallAction File="other.msi" Name="Other"/></InstallActionList></CustomInstallActions>')
            (game / 'MicrosoftGame.config').write_text(
                '<Game><Identity Name="Xbox360BackwardCompatibil.PrimaryFuzionFrenzyFuzio"/>'
                '<DesktopRegistration>%s</DesktopRegistration></Game>' % actions)
            # A fresh prefix: the redistributable installs, and its class goes even before Wine writes system.reg.
            (prefix / 'system.reg').write_text('WINE REGISTRY Version 2\n')
            # The installers run without the emulator's switches and with FEX's full ordering and precision.
            game_env = {'A': '1', 'WINE_SPECIAL_APC_INTERRUPT': '1', 'VKD3D_PACKED_422': '1', 'FEX_LOOPSUSPENDCHECK': '1',
                        'FEX_VECTORTSOENABLED': '0', 'FEX_X87REDUCEDPRECISION': '1'}
            installer_env = {'A': '1', 'FEX_TSOENABLED': '1', 'FEX_VECTORTSOENABLED': '1', 'FEX_MEMCPYSETTSOENABLED': '1',
                             'FEX_HALFBARRIERTSOENABLED': '1', 'FEX_X87REDUCEDPRECISION': '0'}
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'Emu.exe'), game_env)
            self.assertEqual([call.args[0][:3] for call in child.call_args_list],
                             [['/p', 'run', 'msiexec'], ['/p', 'run', 'msiexec'], ['/p', 'run', 'reg.exe']])
            self.assertTrue(child.call_args_list[0].args[0][4].endswith('GameInputRedist.msi'))
            self.assertEqual(child.call_args_list[2].args[0][3:], delete)
            self.assertEqual([call.kwargs['env'] for call in child.call_args_list], [installer_env] * 3)
            self.assertEqual(game_env['FEX_X87REDUCEDPRECISION'], '1')
            # After the install action: a key reg.exe does not find stays quiet, a reg.exe that never answers is reported.
            for outcome, reported in (({'return_value': subprocess.CompletedProcess([], 1)}, False),
                                      ({'side_effect': subprocess.TimeoutExpired('reg.exe', 90)}, True),
                                      ({'side_effect': FileNotFoundError(2, 'No such file or directory')}, True)):
                with patch('subprocess.run', **outcome), patch('sys.stderr', new_callable=io.StringIO) as err:
                    xbox['remove_gameinput_service']('/p', prefix, {}, installed=True)
                self.assertEqual('could not be removed' in err.getvalue(), reported, outcome)
            # Installed earlier and the class is gone: nothing runs.
            with patch('subprocess.run') as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'Emu.exe'), {})
            child.assert_not_called()
            # A prefix where the redistributable ran before: only the class is removed.
            (prefix / 'system.reg').write_text('WINE REGISTRY Version 2\n\n' + key + '@="GameInputService"\n\n')
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'Emu.exe'), {})
            self.assertEqual([call.args[0][2:] for call in child.call_args_list], [['reg.exe'] + delete])
            with patch('subprocess.run', side_effect=subprocess.TimeoutExpired('reg.exe', 90)), \
                    patch('sys.stderr', new_callable=io.StringIO) as err:
                xbox['run_install_actions']('/p', prefix, str(game / 'Emu.exe'), {})
            self.assertIn('could not be removed', err.getvalue())
            # Other packages keep the class.
            (game / 'MicrosoftGame.config').write_text(
                '<Game><Identity Name="Microsoft.PsychonautsforWindows10"/><DesktopRegistration>%s</DesktopRegistration></Game>' % actions)
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix / 'other', str(game / 'Emu.exe'), {'FEX_X87REDUCEDPRECISION': '1'})
            self.assertEqual([call.args[0][2] for call in child.call_args_list], ['msiexec', 'msiexec'])
            self.assertEqual(child.call_args.kwargs['env'], {'FEX_X87REDUCEDPRECISION': '1'})

    def test_a_failed_install_action_is_retried_on_the_next_launch(self):
        with tempfile.TemporaryDirectory() as root:
            game, prefix = Path(root) / 'game', Path(root) / 'pfx'
            game.mkdir()
            (game / 'setup.exe').write_bytes(b'exe')
            (game / 'MicrosoftGame.config').write_text(
                '<Game><CustomInstallActions><InstallActionList><InstallAction File="setup.exe" Name="Setup"/>'
                '</InstallActionList></CustomInstallActions></Game>')
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 1)) as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'setup.exe'), {})
                xbox['run_install_actions']('/p', prefix, str(game / 'setup.exe'), {})
            self.assertEqual(child.call_count, 2)
            self.assertEqual(child.call_args.args[0][:2], ['/p', 'run'])

    def test_install_action_arguments_follow_windows_command_line_rules(self):
        parse = xbox['windows_arguments']
        self.assertEqual(parse('/quiet /log "C:\\ProgramData\\Game Setup\\install.log"'),
                         ['/quiet', '/log', 'C:\\ProgramData\\Game Setup\\install.log'])
        self.assertEqual(parse('a\\\\b "x\\"y" "\\\\" ""  c""d "e""f"'), ['a\\\\b', 'x"y', '\\', '', 'cd', 'e"f'])
        self.assertEqual(parse('  '), [])
        with tempfile.TemporaryDirectory() as root:
            game, prefix = Path(root) / 'game', Path(root) / 'pfx'
            game.mkdir()
            (game / 'setup.msi').write_bytes(b'msi')
            (game / 'MicrosoftGame.config').write_text(
                '<Game><CustomInstallActions><InstallActionList><InstallAction File="setup.msi" Name="Setup" '
                'Arguments="/quiet /log &quot;C:\\ProgramData\\Game Setup\\install.log&quot;"/>'
                '</InstallActionList></CustomInstallActions></Game>')
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'setup.msi'), {})
            self.assertEqual(child.call_args.args[0][5:], ['/quiet', '/log', 'C:\\ProgramData\\Game Setup\\install.log'])

    def test_actions_whose_names_differ_only_in_punctuation_each_run(self):
        with tempfile.TemporaryDirectory() as root:
            game, prefix = Path(root) / 'game', Path(root) / 'pfx'
            game.mkdir()
            (game / 'setup.exe').write_bytes(b'exe')
            (game / 'MicrosoftGame.config').write_text(
                '<Game><CustomInstallActions><InstallActionList>'
                '<InstallAction File="setup.exe" Name="Setup A" Arguments="/a"/>'
                '<InstallAction File="setup.exe" Name="SetupA" Arguments="/b"/>'
                '</InstallActionList></CustomInstallActions></Game>')
            with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'setup.exe'), {})
                xbox['run_install_actions']('/p', prefix, str(game / 'setup.exe'), {})
            self.assertEqual([call.args[0][-1] for call in child.call_args_list], ['/a', '/b'])

    def test_an_install_action_error_never_stops_the_launch(self):
        with tempfile.TemporaryDirectory() as root:
            game, prefix = Path(root) / 'game', Path(root) / 'pfx'
            game.mkdir()
            (game / 'first.exe').write_bytes(b'exe')
            (game / 'second.exe').write_bytes(b'exe')
            (game / 'MicrosoftGame.config').write_text(
                '<Game><CustomInstallActions><InstallActionList>'
                '<InstallAction File="first.exe" Name="First"/><InstallAction File="second.exe" Name="Second"/>'
                '</InstallActionList></CustomInstallActions></Game>')
            real_open = Path.open
            def unreadable(path, *args, **kwargs):
                if path.name == 'first.exe':
                    raise PermissionError('denied')
                return real_open(path, *args, **kwargs)
            with patch.object(Path, 'open', unreadable), \
                    patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix, str(game / 'first.exe'), {})
            self.assertEqual(child.call_count, 1)
            self.assertTrue(child.call_args.args[0][2].endswith('second.exe'))
            with patch('subprocess.run', side_effect=OSError('no proton')):
                xbox['run_install_actions']('/p', prefix, str(game / 'first.exe'), {})
            with patch.object(Path, 'touch', side_effect=OSError('read-only')), \
                    patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)) as child:
                xbox['run_install_actions']('/p', prefix / 'other', str(game / 'first.exe'), {})
            self.assertEqual(child.call_count, 2)

    def test_steam_game_that_loads_the_runtime_gets_it_in_its_prefix(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'runtime'
            (runtime / 'windows').mkdir(parents=True)
            for name in xbox['DLLS']:
                (runtime / 'windows' / name).write_bytes(b'dll')
            prefix = root / 'data/pfx'
            prefix.mkdir(parents=True)
            (prefix / 'system.reg').write_text('')
            wanting = root / 'Wanting.exe'
            wanting.write_bytes(b'MZ' + b'\0' * 9 + 'XGameRuntime.dll'.encode('utf-16-le'))
            plain = root / 'Plain.exe'
            plain.write_bytes(b'MZ' + b'\0' * 100)
            for exe, staged in ((plain, False), (wanting, True)):
                env = {'STEAM_COMPAT_DATA_PATH': str(root / 'data')}
                with patch.dict(xbox['stage_for_steam'].__globals__, {'RUNTIME': runtime}), \
                     patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0)):
                    xbox['stage_for_steam'](['/proton', 'waitforexitandrun', str(exe)], env)
                self.assertEqual((prefix / 'drive_c/windows/system32/xgameruntime.dll').is_file(), staged)
                self.assertEqual('xgameruntime=n' in env.get('WINEDLLOVERRIDES', ''), staged)

    def test_steam_staging_initializes_a_fresh_prefix_and_survives_failures(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'runtime'
            (runtime / 'windows').mkdir(parents=True)
            for name in xbox['DLLS']:
                (runtime / 'windows' / name).write_bytes(b'dll')
            exe = root / 'Wanting.exe'
            exe.write_bytes(b'MZ' + b'\0' * 9 + 'xgameruntime.dll'.encode('utf-16-le'))
            prefix = root / 'data/pfx'
            def create(argv, **kwargs):
                if argv[2] == 'cmd':
                    prefix.mkdir(parents=True)
                    (prefix / 'system.reg').write_text('')
                return subprocess.CompletedProcess(argv, 0)
            env = {'STEAM_COMPAT_DATA_PATH': str(root / 'data')}
            with patch.dict(xbox['stage_for_steam'].__globals__, {'RUNTIME': runtime}), \
                 patch('subprocess.run', side_effect=create):
                xbox['stage_for_steam'](['/proton', 'waitforexitandrun', str(exe)], env)
            self.assertTrue((prefix / 'drive_c/windows/system32/xgameruntime.dll').is_file())
            self.assertIn('xgameruntime=n', env['WINEDLLOVERRIDES'])
            system = prefix / 'drive_c/windows/system32'
            (system / 'xgameruntime.dll').write_bytes(b'existing')
            copied = shutil.copyfile
            def fail_late(source, target, **kwargs):
                if Path(source).name == xbox['DLLS'][-1]:
                    raise OSError('full')
                return copied(source, target, **kwargs)
            env = {'STEAM_COMPAT_DATA_PATH': str(root / 'data')}
            with patch.dict(xbox['stage_for_steam'].__globals__, {'RUNTIME': runtime}), \
                 patch('shutil.copyfile', side_effect=fail_late):
                xbox['stage_for_steam'](['/proton', 'waitforexitandrun', str(exe)], env)
            self.assertEqual((system / 'xgameruntime.dll').read_bytes(), b'existing')
            self.assertEqual(sorted(p.name for p in system.iterdir()), sorted(xbox['DLLS']))
            env = {'STEAM_COMPAT_DATA_PATH': str(root / 'data')}
            with patch.dict(xbox['stage_for_steam'].__globals__, {'RUNTIME': runtime}), \
                 patch('shutil.copyfile', side_effect=OSError('full')):
                xbox['stage_for_steam'](['/proton', 'waitforexitandrun', str(exe)], env)
            self.assertNotIn('WINEDLLOVERRIDES', env)

    def test_missing_runtime_classes_are_registered_once(self):
        with tempfile.TemporaryDirectory() as root:
            prefix = Path(root)
            key = xbox['CLASS_KEY'].replace('\\', '\\\\')
            present = [name for names in xbox['CLASSES'].values() for name in names
                       if name != 'Windows.ApplicationModel.DataTransfer.DataTransferManager']
            (prefix / 'system.reg').write_text(''.join('[%s%s] 1\n"DllPath"="x"\n\n' % (key, name) for name in present))
            imported = []
            def run(argv, **kwargs):
                imported.append(Path(argv[4][2:].replace('\\', '/')).read_bytes()[2:].decode('utf-16-le'))
                return subprocess.CompletedProcess(argv, 0)
            with patch('subprocess.run', side_effect=run) as child:
                xbox['register_classes']('/selected/proton', prefix, {'A': '1'})
            self.assertEqual(child.call_args.args[0][:4], ['/selected/proton', 'run', 'reg.exe', 'import'])
            self.assertEqual(child.call_args.kwargs['env'], {'A': '1'})
            self.assertEqual(imported, ['Windows Registry Editor Version 5.00\r\n\r\n[HKEY_LOCAL_MACHINE\\Software\\Microsoft\\WindowsRuntime'
                                        '\\ActivatableClassId\\Windows.ApplicationModel.DataTransfer.DataTransferManager]\r\n'
                                        '"DllPath"="C:\\\\windows\\\\system32\\\\twinapi.appcore.dll"\r\n\r\n'])
            with (prefix / 'system.reg').open('a') as file:
                file.write('[%sWindows.ApplicationModel.DataTransfer.DataTransferManager] 1\n' % key)
            with patch('subprocess.run') as child:
                xbox['register_classes']('/selected/proton', prefix, {})
                (prefix / 'system.reg').unlink()
                xbox['register_classes']('/selected/proton', prefix, {})
            child.assert_not_called()

    def test_failed_class_registration_is_reported_and_launch_continues(self):
        with tempfile.TemporaryDirectory() as root:
            prefix = Path(root)
            (prefix / 'system.reg').write_text('')
            for outcome in ({'return_value': subprocess.CompletedProcess([], 1)},
                            {'side_effect': subprocess.TimeoutExpired('reg.exe', 90)}):
                with patch('subprocess.run', **outcome), patch('sys.stderr', new_callable=io.StringIO) as err:
                    self.assertIsNone(xbox['register_classes']('/selected/proton', prefix, {}))
                self.assertIn('registration failed', err.getvalue())


def pe_with_exports(names, forward=None, machine=0x8664, unnamed=0):
    """A minimal x64 PE image whose export table names `names`; with `forward`, every export is forwarded there.
    `unnamed` adds that many ordinal-only exports after the named ones."""
    rva, raw = 0x1000, 0x200
    functions = rva + 40
    name_pointers = functions + 4 * (len(names) + unnamed)
    ordinals = name_pointers + 4 * len(names)
    strings = ordinals + 2 * len(names)
    blob = bytearray()
    name_rvas, forward_rvas = [], []
    for name in names:
        name_rvas.append(strings + len(blob))
        blob += name.encode() + b'\0'
    for name in names:
        forward_rvas.append(strings + len(blob))
        if forward:
            blob += ('%s.%s' % (forward, name)).encode() + b'\0'
    size = strings + len(blob) - rva
    directory = bytearray(40)
    directory[16:20] = (1).to_bytes(4, 'little')
    directory[20:24] = (len(names) + unnamed).to_bytes(4, 'little')
    directory[24:28] = len(names).to_bytes(4, 'little')
    directory[28:32] = functions.to_bytes(4, 'little')
    directory[32:36] = name_pointers.to_bytes(4, 'little')
    directory[36:40] = ordinals.to_bytes(4, 'little')
    section = bytearray(directory)
    for index in range(len(names)):
        section += (forward_rvas[index] if forward else 0x3000 + index).to_bytes(4, 'little')
    for index in range(unnamed):
        section += (0x4000 + index).to_bytes(4, 'little')
    for value in name_rvas:
        section += value.to_bytes(4, 'little')
    for index in range(len(names)):
        section += index.to_bytes(2, 'little')
    section += blob
    image = bytearray(raw)
    image[:2] = b'MZ'
    image[60:64] = (0x40).to_bytes(4, 'little')
    image[0x40:0x44] = b'PE\0\0'
    image[0x44:0x46] = machine.to_bytes(2, 'little')
    image[0x46:0x48] = (1).to_bytes(2, 'little')
    image[0x54:0x56] = (240).to_bytes(2, 'little')
    optional = 0x58
    image[optional:optional + 2] = (0x20B).to_bytes(2, 'little')
    image[optional + 108:optional + 112] = (16).to_bytes(4, 'little')
    image[optional + 112:optional + 116] = rva.to_bytes(4, 'little')
    image[optional + 116:optional + 120] = size.to_bytes(4, 'little')
    header = optional + 240
    image[header + 8:header + 12] = len(section).to_bytes(4, 'little')
    image[header + 12:header + 16] = rva.to_bytes(4, 'little')
    image[header + 16:header + 20] = len(section).to_bytes(4, 'little')
    image[header + 20:header + 24] = raw.to_bytes(4, 'little')
    return bytes(image + section)


class PlayFabProxyTest(unittest.TestCase):
    SDK = pe_with_exports(xbox['PGS_EXPORTS'])
    NEWER_SDK = SDK + b'\0update'
    PROXY = pe_with_exports(xbox['PGS_EXPORTS'], forward='nexus_pgs_native')

    def stage(self, root, proxy=PROXY):
        runtime = Path(root) / 'runtime'
        if proxy is not None:
            (runtime / 'compat').mkdir(parents=True, exist_ok=True)
            (runtime / 'compat/PlayFabGameSave.dll').write_bytes(proxy)
        with patch.dict(xbox['stage_playfab_proxy'].__globals__, PGS_PROXY=runtime / 'compat/PlayFabGameSave.dll'), \
             patch('sys.stderr', new_callable=io.StringIO):
            return xbox['stage_playfab_proxy'](Path(root) / 'game')

    def game(self, root, data, sub='Bin'):
        folder = Path(root) / 'game' / sub
        folder.mkdir(parents=True)
        (folder / 'PlayFabGameSave.dll').write_bytes(data)
        return folder

    def test_sdk_and_proxy_are_told_apart_by_their_exports(self):
        self.assertTrue(xbox['playfab_sdk'](self.SDK))
        self.assertFalse(xbox['playfab_proxy'](self.SDK))
        self.assertTrue(xbox['playfab_proxy'](self.PROXY))
        self.assertFalse(xbox['playfab_sdk'](self.PROXY))
        other = pe_with_exports(list(xbox['PGS_EXPORTS'][:-1]) + ['PFGameSaveFilesSomethingNew'])
        self.assertFalse(xbox['playfab_sdk'](other))
        self.assertFalse(xbox['playfab_sdk'](pe_with_exports(xbox['PGS_EXPORTS'], machine=0xAA64)))
        self.assertIsNone(xbox['pe_exports'](b'not a pe image'))
        self.assertEqual(xbox['pe_exports'](pe_with_exports(['A', 'B'], unnamed=1))[0], 3)
        self.assertFalse(xbox['playfab_sdk'](pe_with_exports(xbox['PGS_EXPORTS'], unnamed=1)))
        self.assertFalse(xbox['playfab_proxy'](pe_with_exports(xbox['PGS_EXPORTS'], forward='nexus_pgs_native', unnamed=1)))

    def test_first_launch_keeps_the_sdk_and_puts_the_proxy_in_front(self):
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, self.SDK)
            self.assertEqual(self.stage(root), 1)
            self.assertEqual((folder / 'nexus_pgs_native.dll').read_bytes(), self.SDK)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), self.PROXY)
            self.assertEqual(self.stage(root), 1)
            self.assertEqual((folder / 'nexus_pgs_native.dll').read_bytes(), self.SDK)
            self.assertEqual(sorted(path.name for path in folder.iterdir()), ['PlayFabGameSave.dll', 'nexus_pgs_native.dll'])

    def test_a_game_update_replaces_the_kept_sdk(self):
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, self.SDK)
            self.stage(root)
            (folder / 'PlayFabGameSave.dll').write_bytes(self.NEWER_SDK)
            self.assertEqual(self.stage(root), 1)
            self.assertEqual((folder / 'nexus_pgs_native.dll').read_bytes(), self.NEWER_SDK)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), self.PROXY)

    def test_an_older_proxy_is_refreshed_only_while_its_sdk_is_there(self):
        older = self.PROXY + b'\0older'
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, older)
            (folder / 'nexus_pgs_native.dll').write_bytes(self.SDK)
            self.assertEqual(self.stage(root), 1)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), self.PROXY)
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, older)
            self.assertEqual(self.stage(root), 0)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), older)

    def test_an_unknown_file_or_link_in_place_of_the_kept_sdk_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, self.SDK)
            (folder / 'nexus_pgs_native.dll').write_bytes(b'MZ someone else')
            self.assertEqual(self.stage(root), 0)
            self.assertEqual((folder / 'nexus_pgs_native.dll').read_bytes(), b'MZ someone else')
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), self.SDK)
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, self.SDK)
            target = Path(root) / 'elsewhere.dll'
            target.write_bytes(self.SDK)
            (folder / 'nexus_pgs_native.dll').symlink_to(target)
            self.assertEqual(self.stage(root), 0)
            self.assertTrue((folder / 'nexus_pgs_native.dll').is_symlink())
            self.assertEqual(target.read_bytes(), self.SDK)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), self.SDK)

    def test_unknown_sdk_symlinks_and_a_runtime_without_the_proxy_are_left_alone(self):
        with tempfile.TemporaryDirectory() as root:
            unknown = pe_with_exports(['PFGameSaveFilesInitialize'])
            folder = self.game(root, unknown)
            self.assertEqual(self.stage(root), 0)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), unknown)
            self.assertFalse((folder / 'nexus_pgs_native.dll').exists())
        with tempfile.TemporaryDirectory() as root:
            folder = self.game(root, self.SDK)
            self.assertEqual(self.stage(root, proxy=None), 0)
            self.assertEqual((folder / 'PlayFabGameSave.dll').read_bytes(), self.SDK)
        with tempfile.TemporaryDirectory() as root:
            target = Path(root) / 'elsewhere.dll'
            target.write_bytes(self.SDK)
            folder = Path(root) / 'game'
            folder.mkdir()
            (folder / 'PlayFabGameSave.dll').symlink_to(target)
            self.assertEqual(self.stage(root), 0)
            self.assertEqual(target.read_bytes(), self.SDK)

    def test_launch_stages_the_proxy_without_dll_overrides_and_survives_a_failure(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'windows'
            runtime.mkdir()
            for name in xbox['DLLS']:
                (runtime / name).touch()
            store = {'find_store_game': lambda argv: (root, {'store': 'xbox', 'id': 'GAME'}),
                     'ask': unittest.mock.Mock(return_value={'ok': True, 'socket': '/service', 'lease': 'lease-1',
                                                            'exe': '/Game.exe'})}
            wine = unittest.mock.Mock(return_value=0)
            staged = []
            def failing(folder):
                raise RuntimeError('unreadable game folder')
            for stage in (lambda folder: staged.append(folder) or 1, failing):
                wine.reset_mock()
                with patch('runpy.run_path', return_value=store), patch('sys.stderr', new_callable=io.StringIO), \
                     patch.dict(xbox['launch'].__globals__, RUNTIME=root, bridge=lambda path: (1, 'key', lambda: None),
                                wine=wine, stage_playfab_proxy=stage):
                    self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', '/Game.exe'],
                                                    {'DD_LAUNCH_DIR': '/launch', 'WINEDLLOVERRIDES': 'd3d11=n'}), 0)
                self.assertEqual(wine.call_args.args[1]['WINEDLLOVERRIDES'], 'd3d11=n')
            self.assertEqual(staged, [root])

    def test_custom_target_executable_inside_xbox_game_folder_is_honored(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            runtime = root / 'windows'
            runtime.mkdir()
            for name in xbox['DLLS']:
                (runtime / name).touch()
            game = root / 'Stardew Valley'
            (game / 'Content').mkdir(parents=True)
            default_exe = game / 'Content' / 'Stardew Valley.exe'
            smapi_exe = game / 'Content' / 'StardewModdingAPI.exe'
            default_exe.write_bytes(b'MZ')
            smapi_exe.write_bytes(b'MZ')
            view = root / 'droiddeck-xbox-view'
            (view / 'Content').mkdir(parents=True)
            prepared_exe = view / 'Content' / 'Stardew Valley.exe'
            prepared_exe.write_bytes(b'MZ')
            sidecar = {'store': 'xbox', 'id': 'STARDEW', 'exe': 'Content/Stardew Valley.exe'}
            store = {'find_store_game': lambda argv: (game, sidecar),
                     'ask': unittest.mock.Mock(return_value={'ok': True, 'socket': '/service', 'lease': 'lease-1',
                                                            'exe': str(prepared_exe)})}
            wine = unittest.mock.Mock(return_value=0)
            with patch('runpy.run_path', return_value=store), \
                 patch.dict(xbox['launch'].__globals__, RUNTIME=root, bridge=lambda path: (1, 'key', lambda: None),
                            wine=wine):
                # Default exe keeps Xodus's prepared view executable.
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(default_exe)],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(prepared_exe)])
                # Custom exe absent from the view launches the chosen file in the game folder.
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(smapi_exe)],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(smapi_exe)])
                # Backslash-separated custom target normalizes identically to forward slashes.
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(smapi_exe).replace('/', '\\')],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(smapi_exe)])
                # Custom exe present in the materialized view launches from the view.
                view_smapi = view / 'Content' / 'StardewModdingAPI.exe'
                view_smapi.write_bytes(b'MZ')
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(smapi_exe)],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(view_smapi)])
                # A symlink escaping the game folder falls back to the prepared exe.
                outside = root / 'escape.exe'
                outside.write_bytes(b'MZ')
                link = game / 'Content' / 'escape.exe'
                link.symlink_to(outside)
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(link)],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(prepared_exe)])
                # A cyclic symlink falls back to the prepared exe instead of raising.
                cyclic = game / 'Content' / 'loop.exe'
                cyclic.symlink_to(cyclic)
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(cyclic)],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(prepared_exe)])
                # A symlinked stock default executable still resolves to Xodus's prepared exe.
                real_stock = game / 'Content' / 'RealStardew.exe'
                real_stock.write_bytes(b'MZ')
                default_exe.unlink()
                default_exe.symlink_to(real_stock)
                self.assertEqual(xbox['launch'](['/proton', 'waitforexitandrun', str(default_exe)],
                                                {'DD_LAUNCH_DIR': '/launch'}), 0)
                self.assertEqual(wine.call_args.args[0], [str(prepared_exe)])
