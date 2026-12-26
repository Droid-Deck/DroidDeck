import contextlib
import io
import importlib.machinery
import importlib.util
import json
import shlex
import subprocess
import os
from pathlib import Path
import shutil
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'


def load(name):
    loader = importlib.machinery.SourceFileLoader(name.replace('-', '_'), str(BIN / name))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


store = load('droiddeck-store-launch')


def load_path(path, name):
    loader = importlib.machinery.SourceFileLoader(name, str(path))
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module
compat = load('steam-compatibility')


def game(root, store_id='epic', ident='8b6a0e14'):
    folder = Path(root) / 'Games/Stores/Epic/Metalstorm'
    folder.mkdir(parents=True)
    (folder / '.droiddeck-store.json').write_text(json.dumps({'store': store_id, 'id': ident, 'title': 'Metalstorm', 'exe': 'Metalstorm.exe'}))
    (folder / '.droiddeck-launch.bat').write_text('@echo off\r\n')
    return folder


class Detection(unittest.TestCase):
    def test_the_launcher_among_steams_arguments_names_the_game(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root)
            found = store.find_store_game(['/usr/bin/steam-runtime', '"%s/.droiddeck-launch.bat"' % folder, '-flag'])
            self.assertIsNotNone(found)
            self.assertEqual(folder, found[0])
            self.assertEqual('epic', found[1]['store'])
            self.assertEqual('8b6a0e14', found[1]['id'])

    def test_anything_else_is_left_alone(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root)
            self.assertEqual(folder, store.find_store_game([str(folder / 'Metalstorm.exe')])[0])
            self.assertIsNone(store.find_store_game([str(Path(root) / 'elsewhere/readme.txt')]))
            (folder / '.droiddeck-store.json').unlink()
            self.assertIsNone(store.find_store_game([str(folder / '.droiddeck-launch.bat')]))

    def test_only_epic_asks_for_a_code(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog')
            sc = json.loads((folder / '.droiddeck-store.json').read_text()); sc['cloud'] = False
            (folder / '.droiddeck-store.json').write_text(json.dumps(sc))
            os.environ['DD_LAUNCH_DIR'] = str(Path(root) / 'session')
            try:
                with patch.object(store, 'ask', return_value={'ready': False, 'reason': 'off'}) as ask:
                    self.assertEqual(0, store.main([str(folder / '.droiddeck-launch.bat')]))
                    self.assertEqual('gog-achievements', ask.call_args.args[1]['op'])
            finally:
                del os.environ['DD_LAUNCH_DIR']



class Asking(unittest.TestCase):
    def test_a_request_is_answered_through_the_resp_folder(self):
        with tempfile.TemporaryDirectory() as root:
            channel = Path(root) / 'stores'

            def app():
                req = channel / 'req'
                for _ in range(100):
                    names = [p for p in req.glob('*.json')] if req.exists() else []
                    if names:
                        request = json.loads(names[0].read_text())
                        self.assertEqual({'op': 'epic-code', 'store': 'epic', 'id': 'x'}, request)
                        names[0].unlink()
                        tmp = channel / 'resp' / (names[0].name + '.tmp')
                        tmp.write_text(json.dumps({'ok': True, 'code': True, 'reason': 'ok'}))
                        os.rename(tmp, channel / 'resp' / names[0].name)
                        return
                    time.sleep(0.02)

            t = threading.Thread(target=app)
            t.start()
            answer = store.ask(channel, {'op': 'epic-code', 'store': 'epic', 'id': 'x'}, timeout=3)
            t.join()
            self.assertEqual({'ok': True, 'code': True, 'reason': 'ok'}, answer)

    def test_no_answer_withdraws_the_request(self):
        with tempfile.TemporaryDirectory() as root:
            channel = Path(root) / 'stores'
            self.assertIsNone(store.ask(channel, {'op': 'epic-code'}, timeout=0.2))
            self.assertEqual([], list((channel / 'req').iterdir()))

    def test_a_cloud_download_the_launcher_stops_waiting_for_loses_its_claim(self):
        with tempfile.TemporaryDirectory() as root:
            channel = Path(root) / 'stores'
            taken = []
            handed = threading.Event()

            def app():
                deadline = time.monotonic() + 5
                while not taken and time.monotonic() < deadline:
                    for request in (channel / 'req').glob('*.json') if (channel / 'req').is_dir() else []:
                        target = channel / 'resp' / (request.stem + '.taken')
                        os.rename(request, target)
                        taken.append(target)
                        handed.set()
                    time.sleep(0.02)

            t = threading.Thread(target=app, daemon=True)
            t.start()
            try:
                self.assertIsNone(store.ask(channel, {'op': 'cloud-down'}, timeout=2.0, claim=True))
            finally:
                t.join(5)
            self.assertTrue(handed.is_set(), 'the app never took the request')
            with self.assertRaises(OSError):
                os.rename(taken[0], taken[0].with_suffix('.writing'))

    def test_a_claimed_cloud_download_is_waited_for(self):
        with tempfile.TemporaryDirectory() as root:
            channel = Path(root) / 'stores'
            handed = threading.Event()

            def app():
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline:
                    names = list((channel / 'req').glob('*.json')) if (channel / 'req').is_dir() else []
                    if names:
                        handed.set()
                        writing = channel / 'resp' / (names[0].stem + '.writing')
                        os.rename(names[0], writing)
                        time.sleep(0.6)
                        tmp = channel / 'resp' / (names[0].name + '.tmp')
                        tmp.write_text(json.dumps({'ok': True, 'result': 'ok'}))
                        os.rename(tmp, channel / 'resp' / names[0].name)
                        writing.unlink()
                        return
                    time.sleep(0.02)

            t = threading.Thread(target=app, daemon=True)
            t.start()
            try:
                answer = store.ask(channel, {'op': 'cloud-down'}, timeout=0.2, claim=True)
            finally:
                t.join(5)
            self.assertTrue(handed.is_set(), 'the app never took the request')
            self.assertEqual({'ok': True, 'result': 'ok'}, answer)

    def test_a_stale_code_is_dropped_before_asking(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root)
            code = folder / '.droiddeck-epic-code'
            code.write_text('old')
            self.assertFalse(store.drop_stale(folder, now=code.stat().st_mtime + 60))
            self.assertTrue(store.drop_stale(folder, now=code.stat().st_mtime + store.STALE_SECONDS + 1))
            self.assertFalse(code.exists())


class Prefix(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.compat = root / 'compatdata/3785150007'
        (self.compat / 'pfx').mkdir(parents=True)
        self.reg = self.compat / 'pfx/user.reg'
        self.reg.write_text('WINE REGISTRY Version 2\n\n[Software\\\\Wine] 1\n"Version"="win10"\n')

    def tearDown(self):
        self.tmp.cleanup()

    def test_a_kept_registry_repair_is_never_taken_for_settled(self):
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stderr(io.StringIO()):
            pfx = Path(tmp) / "pfx"
            pfx.mkdir()
            self.assertTrue(store.check_registry(tmp, "/proton"))
            repair = pfx / ".droiddeck-registry-repair.zip"
            repair.write_bytes(b"kept")
            module = {"guard_registry": lambda *a: False}
            with patch.object(store, "game_env_module", return_value=module), patch.object(store, "configured_env", side_effect=lambda m, e: e):
                self.assertFalse(store.check_registry(tmp, "/proton"))
            with patch.object(store, "game_env_module", side_effect=RuntimeError):
                self.assertFalse(store.check_registry(tmp, "/proton"))
                self.assertFalse(store.check_registry(tmp, ""))
                repair.unlink()
                (pfx / "user.reg").write_text("WINE REGISTRY Version 2\n")
                self.assertTrue(store.check_registry(tmp, "/proton"))

    def test_a_damaged_registry_without_a_replacement_is_not_settled(self):
        damaged = self.reg.parent / 'system.reg'
        damaged.write_bytes(b'')
        env = {'DD_WINE_SERVER_BASE': str(self.compat / 'wine')}
        with patch.dict(os.environ, env), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(store.check_registry(str(self.compat), '/proton'))
        self.assertEqual(b'', damaged.read_bytes())
        self.reg.unlink()
        with patch.dict(os.environ, env), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(store.check_registry(str(self.compat), '/proton'))
            damaged.unlink()
            self.assertTrue(store.check_registry(str(self.compat), '/proton'))

    def test_a_damaged_registry_comes_back_from_its_copy_without_a_known_proton(self):
        module = store.game_env_module()
        env = {'DD_WINE_SERVER_BASE': str(self.compat / 'wine')}
        whole = b'WINE REGISTRY Version 2\n;; All keys relative to \\\\Machine\n\n#arch=win64\n\n[Software] 1\n"Kept"="yes"\n'
        for name in module['HIVES']:
            (self.reg.parent / name).write_bytes(whole)
        self.assertTrue(module['guard_registry'](str(self.compat), '', env, keep=True))
        damaged = self.reg.parent / 'system.reg'
        for proton in ('', '/proton'):
            damaged.write_bytes(b'')
            with self.subTest(proton=proton), patch.dict(os.environ, env), contextlib.redirect_stderr(io.StringIO()):
                self.assertTrue(store.check_registry(str(self.compat), proton))
                self.assertEqual(whole, damaged.read_bytes())

    def test_a_damaged_registry_without_copy_or_proton_is_not_settled(self):
        damaged = self.reg.parent / 'system.reg'
        damaged.write_bytes(b'')
        with patch.dict(os.environ, {'DD_WINE_SERVER_BASE': str(self.compat / 'wine')}), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(store.check_registry(str(self.compat), ''))
        self.assertEqual(b'', damaged.read_bytes())

    def test_wines_browser_is_the_hand_off_by_its_path(self):
        self.assertEqual('browser-set', store.provision_prefix(str(self.compat)))
        text = self.reg.read_text()
        self.assertIn('[Software\\\\Wine\\\\WineBrowser] ', text)
        self.assertIn('"Browsers"="/usr/local/bin/droiddeck-open-url,xdg-open"', text)
        store.provision_prefix(str(self.compat))
        self.assertEqual(text, self.reg.read_text())

    def test_a_cut_registry_is_repaired_or_left_alone_while_the_prefix_is_in_use(self):
        good = self.reg.read_text()
        for name in ('system.reg', 'userdef.reg'):
            (self.reg.parent / name).write_text(good)
        env = {'DD_WINE_SERVER_BASE': str(self.compat / 'wine'), 'DD_STORE_PROTON': '/proton'}
        module = store.game_env_module()
        with patch.dict(os.environ, env), contextlib.redirect_stderr(io.StringIO()):
            module['guard_registry'](str(self.compat), '/proton', dict(env), keep=True)
            cut = good + '[Software\\\\Game] 2\n"cut'
            self.reg.write_text(cut)
            with patch.object(store, 'check_registry'), patch.object(store, 'wait_for_server', return_value=False):
                self.assertFalse(store.set_value(self.reg, '[Key]', 'a', 'b'))
                with self.assertRaises(OSError):
                    store.set_lines(self.reg, [('[Key]', [('a', '"a"="b"')])])
            self.assertEqual(cut, self.reg.read_text())
            self.assertTrue(store.set_value(self.reg, '[Key]', 'a', 'b', 3))
            self.assertEqual(good + '\n[Key] 3\n"a"="b"\n', self.reg.read_text())
            (self.reg.parent / '.droiddeck-registry.zip').unlink()
            self.reg.write_text(cut)
            self.assertTrue(store.set_value(self.reg, '[Key]', 'a', 'b', 3))

    def test_nothing_is_written_while_a_repair_is_unfinished(self):
        self.reg.write_text(self.reg.read_text() + '\n[Key] 2\n"old"="x"\n[' + r'Software\\Blizzard Entertainment\\Battle.net\\Launch Options\\S1' + '] 2\n"T"="x"\n')
        before = self.reg.read_text()
        note = self.reg.parent / store.game_env_module()['HIVE_REPAIR']
        note.write_bytes(b'unfinished')
        with patch.object(store, 'check_registry', return_value=False), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(store.set_value(self.reg, '[Key]', 'a', 'b'))
            self.assertFalse(store.remove_value(self.reg, '[Key]', 'old'))
            with self.assertRaises(OSError):
                store.set_lines(self.reg, [('[Key]', [('a', '"a"="b"')])])
            self.assertTrue(store.clear_or_stale(str(self.compat), 'sign-in refused').startswith(store.STALE_TOKEN))
            self.assertEqual(before, self.reg.read_text())
            note.unlink()
            self.assertTrue(store.set_value(self.reg, '[Key]', 'a', 'b'))
            self.assertTrue(store.remove_value(self.reg, '[Key]', 'old'))
            self.assertTrue(store.clear_launch_options(self.reg))

    def test_a_write_waits_for_the_repair_that_holds_the_prefix(self):
        self.reg.write_text(self.reg.read_text() + '\n[Key] 2\n"old"="x"\n')
        lock = store.game_env_module()['prefix_lock'](self.compat)
        done = []
        writer = threading.Thread(target=lambda: done.append(store.remove_value(self.reg, '[Key]', 'old')))
        try:
            writer.start()
            writer.join(0.3)
            self.assertEqual([], done)
            self.reg.write_text(self.reg.read_text() + '\n[Repaired] 3\n"kept"="y"\n')
        finally:
            os.close(lock)
        writer.join(5)
        self.assertEqual([True], done)
        self.assertNotIn('"old"', self.reg.read_text())
        self.assertIn('"kept"="y"', self.reg.read_text())

    def test_a_registry_with_lost_blocks_is_left_alone_while_the_prefix_is_in_use(self):
        good = self.reg.read_text() + '\n[Software\\\\Epic Games\\\\EOS] 2\n"OverlayPath"="Z:\\\\x"\n'
        for damaged in (good + '\0' * 40 + '\n', good.partition('\n')[2]):
            with self.subTest(damaged[:20]), patch.object(store, 'check_registry'), \
                    patch.object(store, 'wait_for_server', return_value=False), contextlib.redirect_stderr(io.StringIO()):
                self.reg.write_text(damaged)
                self.assertFalse(store.set_value(self.reg, '[Key]', 'a', 'b'))
                self.assertNotIn('old-overlay-removed', store.provision_prefix(str(self.compat)))
                self.assertEqual(damaged, self.reg.read_text())

    def test_an_earlier_builds_overlay_pointer_is_removed(self):
        self.reg.write_text(self.reg.read_text() + '\n[Software\\\\Epic Games\\\\EOS] 2\n"OverlayPath"="Z:\\\\x"\n"Other"="kept"\n')
        self.assertEqual('browser-set old-overlay-removed', store.provision_prefix(str(self.compat)))
        text = self.reg.read_text()
        self.assertNotIn('OverlayPath', text)
        self.assertIn('"Other"="kept"', text)

    def test_no_prefix_yet(self):
        self.assertEqual('prefix-not-created', store.provision_prefix(self.tmp.name + '/compatdata/1'))
        self.assertEqual('no-prefix', store.provision_prefix(''))


class Choices(unittest.TestCase):
    def test_the_sidecars_epic_choices_are_honoured(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root)
            sidecar = json.loads((folder / '.droiddeck-store.json').read_text())
            self.assertEqual({'eos': True, 'offline': False}, store.options(sidecar))
            self.assertEqual({'eos': True, 'offline': False}, store.options({'epic': {'v': 2, 'overlay': True}}))
            sidecar['epic'] = {'eos': True, 'offline': True}
            sidecar['cloud'] = False
            (folder / '.droiddeck-store.json').write_text(json.dumps(sidecar))
            (folder / '.droiddeck-epic-code').write_text('left over')
            compat = Path(root) / 'compatdata/1'
            (compat / 'pfx').mkdir(parents=True)
            reg = compat / 'pfx/user.reg'
            reg.write_text('WINE REGISTRY Version 2\n\n[Software\\\\Epic Games\\\\EOS] 1\n"OverlayPath"="Z:\\\\x"\n"Other"="kept"\n')
            os.environ['DD_LAUNCH_DIR'] = str(Path(root) / 'session')
            os.environ['STEAM_COMPAT_DATA_PATH'] = str(compat)
            try:
                self.assertEqual(0, store.main([str(folder / '.droiddeck-launch.bat')]))
            finally:
                del os.environ['DD_LAUNCH_DIR']
                del os.environ['STEAM_COMPAT_DATA_PATH']
            self.assertFalse((Path(root) / 'session/stores/req').exists())
            self.assertFalse((folder / '.droiddeck-epic-code').exists())
            text = reg.read_text()
            self.assertNotIn('OverlayPath', text)
            self.assertIn('"Other"="kept"', text)


class Browser(unittest.TestCase):
    def test_a_web_address_is_handed_to_the_app(self):
        xdg = load_path(BIN / 'droiddeck-open-url', 'open_url')
        with tempfile.TemporaryDirectory() as root:
            os.environ['DD_LAUNCH_DIR'] = root
            try:
                self.assertEqual(0, xdg.main(['https://www.epicgames.com/activate']))
            finally:
                del os.environ['DD_LAUNCH_DIR']
            reqs = list((Path(root) / 'stores/req').glob('*.json'))
            self.assertEqual(1, len(reqs))
            self.assertEqual({'op': 'open-url', 'url': 'https://www.epicgames.com/activate'}, json.loads(reqs[0].read_text()))
            self.assertEqual('https://www.epicgames.com', xdg.where('https://www.epicgames.com/activate?code=SECRET'))

    def run_open(self, xdg, url, path):
        calls = []
        saved_exec, saved_path = os.execv, os.environ.get('PATH')
        os.execv = lambda prog, args: calls.append((prog, args))
        os.environ['PATH'] = path
        try:
            result = xdg.main([url])
        finally:
            os.execv = saved_exec
            if saved_path is None:
                del os.environ['PATH']
            else:
                os.environ['PATH'] = saved_path
        return result, calls

    def test_a_steam_link_goes_to_the_steam_client(self):
        xdg = load_path(BIN / 'droiddeck-open-url', 'open_url_steam')
        with tempfile.TemporaryDirectory() as root:
            steam = Path(root) / 'steam'
            steam.write_text('#!/bin/sh\n')
            steam.chmod(0o755)
            xdg.STEAM = str(steam)
            result, calls = self.run_open(xdg, 'steam://install/1161040', root)
        self.assertEqual([(str(steam), [str(steam), 'steam://install/1161040'])], calls)

    def test_another_path_to_this_helper_is_never_run_again(self):
        xdg = load_path(BIN / 'droiddeck-open-url', 'open_url_alias')
        with tempfile.TemporaryDirectory() as root:
            own, alias, real = (Path(root) / d for d in ('own', 'alias', 'real'))
            for d in (own, alias, real):
                d.mkdir()
            (own / 'xdg-open').write_text((BIN / 'droiddeck-open-url').read_text())
            (own / 'xdg-open').chmod(0o755)
            os.link(own / 'xdg-open', alias / 'xdg-open')
            (real / 'xdg-open').write_text('#!/bin/sh\n')
            (real / 'xdg-open').chmod(0o755)
            xdg.__file__ = str(own / 'xdg-open')
            xdg.STEAM = str(Path(root) / 'missing')
            result, calls = self.run_open(xdg, 'mailto:someone', os.pathsep.join(map(str, (alias, own, real))))
        self.assertEqual([(str(real / 'xdg-open'), [str(real / 'xdg-open'), 'mailto:someone'])], calls)


class ExeTarget(unittest.TestCase):
    def test_a_game_started_by_its_exe_is_found_from_a_subfolder(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207664643')
            (folder / 'bin/x64').mkdir(parents=True)
            exe = folder / 'bin/x64/ELDERBORN.exe'
            exe.write_text('MZ')
            found = store.find_store_game(['"%s"' % exe])
            self.assertEqual(folder, found[0])
            self.assertEqual('gog', found[1]['store'])
            self.assertIsNone(store.find_store_game(['/root/Games/Other/x.exe']))


class CloudHooks(unittest.TestCase):
    def test_a_store_game_with_cloud_saves_asks_before_and_after(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207664643')
            bat = str(folder / '.droiddeck-launch.bat')
            os.environ['DD_LAUNCH_DIR'] = str(Path(root) / 'session')
            try:
                original = store.ask
                asked = []
                store.ask = lambda channel, request, timeout=5.0, claim=False: asked.append((request, timeout)) or {'ok': True, 'files': 2, 'reason': 'ok'}
                self.assertEqual(store.STORE_GAME, store.main([bat]))
                self.assertEqual(0, store.main(['--exited', bat]))
            finally:
                store.ask = original
                del os.environ['DD_LAUNCH_DIR']
            self.assertEqual('gog-achievements', asked[0][0]['op'])
            self.assertEqual({'op': 'cloud-down', 'store': 'gog', 'id': '1207664643'}, asked[1][0])
            self.assertEqual(store.CLOUD_TIMEOUT, asked[1][1])
            self.assertEqual('cloud-up', asked[2][0]['op'])

    def test_store_registry_values_wait_for_an_unfinished_repair_and_the_game_still_starts(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207664643')
            everything = ['achievements', 'registry', 'support', 'saves']
            for user, settled, ran in ((False, False, []), (False, True, everything), (True, False, ['support', 'saves']), (True, True, everything)):
                if user:
                    (Path(root) / 'compat/pfx/drive_c/users/steamuser').mkdir(parents=True, exist_ok=True)
                calls = []
                with self.subTest(settled=settled, user=user), patch.dict(os.environ, {'STEAM_COMPAT_DATA_PATH': str(Path(root) / 'compat')}), \
                        patch.object(store, 'check_registry', return_value=settled), patch.object(store, 'cloud_on', return_value=False), \
                        patch.object(store, 'prepare_gog', side_effect=lambda *a: calls.append('achievements')), \
                        patch.object(store, 'apply_gog_registry', side_effect=lambda *a: calls.append('registry') or 'none'), \
                        patch.object(store, 'gog_support_data', side_effect=lambda *a: calls.append('support') or 'none'), \
                        patch.object(store, 'gog_save_paths', side_effect=lambda *a: calls.append('saves') or 'none'), \
                        contextlib.redirect_stderr(io.StringIO()):
                    self.assertEqual(0, store.main([str(folder / 'game.exe')]))
                    self.assertEqual(ran, calls)

    def test_a_repair_that_only_waits_for_wine_to_leave_is_finished_before_the_store_registry(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207664643')
            for left, checks, ran in ((True, [False, True], ['registry']), (True, [False, False], []), (False, [False], [])):
                calls = []
                with self.subTest(left=left, checks=checks), patch.dict(os.environ, {'STEAM_COMPAT_DATA_PATH': str(Path(root) / 'compat')}), \
                        patch.object(store, 'check_registry', side_effect=checks), patch.object(store, 'cloud_on', return_value=False), \
                        patch.object(store, 'wait_for_server', return_value=left), patch.object(store, 'prepare_gog'), \
                        patch.object(store, 'apply_gog_registry', side_effect=lambda *a: calls.append('registry') or 'none'), \
                        contextlib.redirect_stderr(io.StringIO()):
                    self.assertEqual(0, store.main([str(folder / 'game.exe')]))
                    self.assertEqual(ran, calls)

    def test_a_macos_build_syncs_its_saves_without_a_proton_prefix(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207664643')
            sc = json.loads((folder / '.droiddeck-store.json').read_text()); sc['extra'] = {'platform': 'mac'}
            (folder / '.droiddeck-store.json').write_text(json.dumps(sc))
            program = str(folder / 'Metalstorm.app/Contents/MacOS/Metalstorm')
            asked = []
            refuse = lambda *a, **k: self.fail('no Proton step belongs to a macOS build')
            with patch.dict(os.environ, {'DD_LAUNCH_DIR': str(Path(root) / 'session'), 'STEAM_COMPAT_DATA_PATH': str(Path(root) / 'compat')}), \
                    patch.object(store, 'ask', side_effect=lambda channel, request, timeout=5.0, claim=False: asked.append(request['op']) or {'ok': True}), \
                    patch.object(store, 'create_prefix', side_effect=refuse), patch.object(store, 'prepare_gog', side_effect=refuse), \
                    patch.object(store, 'apply_gog_registry', side_effect=refuse), patch.object(store, 'gog_support_data', side_effect=refuse), \
                    patch.object(store, 'gog_save_paths', side_effect=refuse):
                self.assertEqual(store.STORE_GAME, store.main([program]))
                self.assertEqual(0, store.main(['--exited', '--code', '0', program]))
            self.assertEqual(['cloud-down', 'cloud-up'], asked)

    def test_no_prefix_is_made_for_cloud_saves_while_the_registry_waits_for_a_repair(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='ubisoft', ident='space-1')
            sc = json.loads((folder / '.droiddeck-store.json').read_text()); sc['extra'] = {'productId': '109'}
            (folder / '.droiddeck-store.json').write_text(json.dumps(sc))
            for settled in (False, True):
                with self.subTest(settled), patch.dict(os.environ, {'DD_LAUNCH_DIR': str(Path(root) / 'session')}), \
                        patch.object(store, 'check_registry', return_value=settled), \
                        patch.object(store, 'ask', return_value={'ok': True}), \
                        patch.object(store, 'prepare_ubisoft', return_value='ready'), \
                        patch.object(store, 'log'), \
                        patch.object(store, 'create_prefix', return_value='present') as create:
                    store.main([str(folder / '.droiddeck-launch.bat')])
                    self.assertEqual(settled, create.called)

    def test_a_cloud_request_that_cannot_be_written_still_starts_the_game_and_uploads_on_exit(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='ubisoft', ident='space-1')
            sc = json.loads((folder / '.droiddeck-store.json').read_text()); sc['extra'] = {'productId': '109'}
            (folder / '.droiddeck-store.json').write_text(json.dumps(sc))
            bat = str(folder / '.droiddeck-launch.bat')
            asked = []

            def ask(channel, request, timeout=5.0, claim=False):
                asked.append(request['op'])
                if request['op'] in ('cloud-down', 'cloud-up'):
                    raise PermissionError(13, 'read-only')
                return {'ok': True}

            lines = []
            with patch.dict(os.environ, {'DD_LAUNCH_DIR': str(Path(root) / 'session')}),                     patch.object(store, 'ask', side_effect=ask),                     patch.object(store, 'prepare_ubisoft', return_value='ready'),                     patch.object(store, 'create_prefix', return_value='present'),                     patch.object(store, 'log', side_effect=lines.append):
                self.assertEqual(store.STORE_GAME, store.main([bat]))
                self.assertEqual(0, store.main(['--exited', bat]))
            self.assertEqual(['cloud-down', 'cloud-up'], [op for op in asked if op.startswith('cloud-')])
            self.assertIn('cloud ubisoft space-1 down result=failed reason=PermissionError', lines)
            self.assertIn('cloud ubisoft space-1 up not requested (PermissionError)', lines)
    def test_an_ea_game_with_cloud_saves_asks_after_its_preparation_and_exit(self):
        ident = 'Origin.OFR.50.0002694'
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='ea', ident=ident)
            bat = str(folder / '.droiddeck-launch.bat')
            asked = []
            env = {'DD_LAUNCH_DIR': str(Path(root) / 'session')}
            record = lambda channel, request, timeout=5.0, claim=False: asked.append(request) or {'result': 'ok'}
            with patch.dict(os.environ, env), \
                    patch.object(store, 'prepare_ea', side_effect=lambda *a, **k: asked.append({'op': 'prepared'})), \
                    patch.object(store, 'create_prefix', side_effect=AssertionError('EA prepares its own prefix')), \
                    patch.object(store, 'ask', side_effect=record):
                self.assertEqual(store.STORE_GAME, store.main([bat]))
                self.assertEqual(['prepared', 'cloud-down'], [r['op'] for r in asked])
                self.assertEqual({'op': 'cloud-down', 'store': 'ea', 'id': ident}, asked[1])
                self.assertEqual(0, store.main(['--exited', bat]))
            self.assertEqual(['ea-exited', 'cloud-up'], [r['op'] for r in asked[2:]])
            self.assertEqual({'op': 'cloud-up', 'store': 'ea', 'id': ident}, asked[3])
            sidecar = json.loads((folder / store.SIDECAR).read_text())
            sidecar['cloud'] = False
            (folder / store.SIDECAR).write_text(json.dumps(sidecar))
            asked.clear()
            with patch.dict(os.environ, env), patch.object(store, 'prepare_ea'), patch.object(store, 'ask', side_effect=record):
                self.assertEqual(store.STORE_GAME, store.main([bat]))
                self.assertEqual([], asked)
                self.assertEqual(0, store.main(['--exited', bat]))
            self.assertEqual(['ea-exited'], [r['op'] for r in asked])

    def test_a_first_launch_creates_the_prefix_before_the_cloud_download(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='epic', ident='fa4240e5')
            sidecar = json.loads((folder / store.SIDECAR).read_text())
            sidecar['epic'] = {'eos': False, 'offline': True}
            (folder / store.SIDECAR).write_text(json.dumps(sidecar))
            proton = Path(root) / 'proton'
            proton.write_text('selected Proton')
            compat = Path(root) / 'compatdata/1'
            order = []

            def run(argv, **kwargs):
                order.append(argv)
                (compat / 'pfx').mkdir(parents=True)
                (compat / 'pfx/user.reg').write_text('WINE REGISTRY Version 2\n')
                return __import__('subprocess').CompletedProcess(argv, 0)

            env = {'DD_LAUNCH_DIR': root, 'STEAM_COMPAT_DATA_PATH': str(compat), 'DD_STORE_PROTON': str(proton)}
            with patch.dict(os.environ, env), patch.object(store.subprocess, 'run', side_effect=run), \
                    patch.object(store, 'ask', side_effect=lambda channel, request, timeout=5.0, claim=False: order.append(request) or {'result': 'ok'}):
                self.assertEqual(store.STORE_GAME, store.main([str(folder / store.LAUNCHER)]))
                self.assertEqual([str(proton), 'run', 'cmd.exe', '/d', '/c', 'exit'], order[0])
                self.assertEqual({'op': 'cloud-down', 'store': 'epic', 'id': 'fa4240e5'}, order[-1])
                self.assertEqual('present', store.create_prefix(str(compat), str(proton)))
                self.assertEqual(2, len(order))

    def test_a_prefix_that_is_not_made_leaves_the_deferred_download(self):
        with tempfile.TemporaryDirectory() as root:
            proton = Path(root) / 'proton'
            proton.write_text('selected Proton')
            with patch.object(store.subprocess, 'run', return_value=__import__('subprocess').CompletedProcess([], 1)):
                self.assertEqual('failed', store.create_prefix(root + '/compatdata/1', str(proton)))
            with patch.object(store.subprocess, 'run', side_effect=__import__('subprocess').TimeoutExpired('proton', 1)):
                self.assertEqual('timeout', store.create_prefix(root + '/compatdata/1', str(proton)))
            self.assertEqual('no-proton', store.create_prefix(root + '/compatdata/1', root + '/missing'))
            self.assertEqual('no-proton', store.create_prefix('', str(proton)))

    def test_cloud_off_or_amazon_runs_proton_as_before(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1')
            sidecar = json.loads((folder / '.droiddeck-store.json').read_text())
            sidecar['cloud'] = False
            (folder / '.droiddeck-store.json').write_text(json.dumps(sidecar))
            self.assertEqual(0, store.main([str(folder / '.droiddeck-launch.bat')]))
            self.assertFalse(store.cloud_on({'store': 'amazon', 'id': 'x'}))
            self.assertTrue(store.cloud_on({'store': 'epic', 'id': 'x'}))

    def test_both_launchers_wait_for_proton_only_for_a_store_game(self):
        for sh in (compat.LAUNCHER_SH, compat.EXTRA_WRAPPER_SH):
            self.assertIn('dd_run "${DD_TASKSET[@]}" /usr/local/bin/droiddeck-game-env', sh)
            self.assertNotIn('exec "${DD_TASKSET[@]}" /usr/local/bin/droiddeck-game-env', sh)
        self.assertIn('[ $rc -eq 10 ] && DD_STORE_EXIT=1', compat.DD_STORE_SETUP)
        self.assertIn('droiddeck-store-launch --exited --code "$rc" "${DD_STORE_ARGS[@]}"', compat.DD_STORE_SETUP)
        self.assertIn('exec "$@"', compat.DD_STORE_SETUP)


BNET_EXE = '/root/.local/share/Steam/steamapps/compatdata/2596113170/pfx/drive_c/Program Files (x86)/Battle.net/Battle.net.exe'


class BattleNet(unittest.TestCase):
    def test_a_games_shortcut_is_handed_to_droiddeck_battlenet(self):
        self.assertEqual([store.BATTLENET, 'launch', 'Fen'], store.battlenet(['waitforexitandrun', BNET_EXE, '--exec=launch Fen'], env={}))
        self.assertEqual([store.BATTLENET, 'launch', 'OSI'], store.battlenet(['"%s"' % BNET_EXE, '--exec="launch OSI"'], env={}))
        self.assertEqual([store.BATTLENET, 'open'], store.battlenet([BNET_EXE], env={}))

    def test_anything_else_and_its_own_starts_are_left_alone(self):
        other = BNET_EXE.replace('2596113170', '123')
        self.assertIsNone(store.battlenet([other, '--exec=launch Fen'], env={}))
        self.assertIsNone(store.battlenet(['/x/Diablo IV/Diablo IV.exe'], env={}))
        self.assertIsNone(store.battlenet([BNET_EXE, '--exec=launch Fen'], env={'DD_BATTLENET': '1'}))
        self.assertEqual([store.BATTLENET, 'open'], store.battlenet([BNET_EXE, '--exec=launch Fen;rm'], env={}))

    def test_the_launch_runs_there_and_the_wrapper_ends_with_it(self):
        with patch.dict(os.environ, {}, clear=False), patch.object(store.subprocess, 'call', return_value=0) as call:
            os.environ.pop('DD_BATTLENET', None)
            self.assertEqual(store.RAN, store.main([BNET_EXE, '--exec=launch Pro']))
        call.assert_called_once_with([store.BATTLENET, 'launch', 'Pro'], env=store.game_environment())
        with patch.dict(os.environ, {}, clear=False), patch.object(store.subprocess, 'call', return_value=1):
            os.environ.pop('DD_BATTLENET', None)
            self.assertEqual(store.RAN_FAILED, store.main([BNET_EXE, '--exec=launch Pro']))
        self.assertIn('[ $rc -eq 11 ] && exit 0', compat.DD_STORE_SETUP)
        self.assertIn('[ $rc -eq 12 ] && exit 1', compat.DD_STORE_SETUP)
        self.assertLess(compat.DD_STORE_SETUP.index('droiddeck-store-launch "$@"'), compat.DD_STORE_SETUP.index('[ $rc -eq 11 ] && exit 0'))


class Launchers(unittest.TestCase):
    def test_both_proton_launchers_ask_before_proton_starts(self):
        sh = compat.LAUNCHER_SH
        self.assertIn('dd_store_launch() {', sh)
        self.assertLess(sh.index('dd_store_launch "$@"'), sh.index('droiddeck-game-env "$depot/proton"'))
        self.assertIn('dd_store_launch "$@"', compat.EXTRA_WRAPPER_SH)
        self.assertIn('dd_store_launch() {', compat.DD_STORE_SETUP)
        self.assertIn('waitforexitandrun', compat.DD_STORE_SETUP)

    def run_store_game(self, game, store_exit=True):
        with tempfile.TemporaryDirectory() as root:
            hook = Path(root) / 'hook'
            record = Path(root) / 'exited'
            hook.write_text('#!/bin/sh\necho "$@" > "%s"\n' % record)
            hook.chmod(0o755)
            setup = compat.DD_STORE_SETUP.replace('/usr/local/bin/droiddeck-store-launch --exited', str(hook) + ' --exited')
            script = setup + '\nDD_STORE_ARGS=(game.bat)\n%sdd_run sh -c %s\nexit 99\n' % (
                'DD_STORE_EXIT=1\n' if store_exit else '', shlex.quote(game))
            done = subprocess.run(['bash', '-c', script], start_new_session=True, timeout=20)
            return done.returncode, record.read_text().split() if record.exists() else None

    def test_a_store_game_ended_by_a_group_signal_still_reports_its_exit(self):
        for signal_name, code in (('INT', '130'), ('TERM', '143'), ('HUP', '129')):
            rc, hook = self.run_store_game('kill -%s 0; sleep 5' % signal_name)
            self.assertEqual(['--exited', '--code', code, 'game.bat'], hook, signal_name)
            self.assertEqual(int(code), rc, signal_name)

    def test_a_store_game_that_exits_by_itself_reports_its_code_once(self):
        self.assertEqual((3, ['--exited', '--code', '3', 'game.bat']), self.run_store_game('exit 3'))

    def test_other_games_still_replace_the_wrapper_without_the_exit_hook(self):
        self.assertEqual((4, None), self.run_store_game('exit 4', store_exit=False))
        rc, hook = self.run_store_game('kill -INT 0; sleep 5', store_exit=False)
        self.assertIsNone(hook)
        self.assertEqual(-2, rc)


    def test_a_steam_ea_link_is_swapped_for_droiddecks_launcher_and_reports_its_exit(self):
        with tempfile.TemporaryDirectory() as root:
            hook = Path(root) / 'hook'
            record = Path(root) / 'ran'
            hook.write_text('#!/bin/sh\necho "$@" >> "%s"\n' % record)
            hook.chmod(0o755)
            setup = compat.DD_STORE_SETUP.replace('/usr/local/bin/droiddeck-store-launch', str(hook)).replace(
                '[ -x %s ] || return 0' % hook, '[ -x %s ] || return 0; verb=waitforexitandrun' % hook)
            setup = setup.replace('  %s "$@"\n  rc=$?' % hook, '  %s "$@"\n  rc=13' % hook)
            script = setup + '\nverb=waitforexitandrun\ndd_store_launch steam2ea://launchgame/1237970 -dev\nDD_STORE_ARGS=(steam2ea://launchgame/1237970 -dev)\ndd_run %s proton waitforexitandrun Steam2EA://launchgame/1237970 -dev\n' % hook
            done = subprocess.run(['bash', '-c', script], env=dict(os.environ, STEAM_COMPAT_DATA_PATH=root + '/'), timeout=20)
            self.assertEqual(0, done.returncode)
            lines = record.read_text().splitlines()
            self.assertEqual('proton waitforexitandrun %s/droiddeck-ea-steam.bat -dev' % root, lines[1])
            self.assertEqual('--exited --code 0 steam2ea://launchgame/1237970 -dev', lines[2])


MANIFEST = """<?xml version='1.0' encoding='utf-8'?>
<DiPManifest version="4.0">
  <buildMetaData><gameVersion version="1.0.1.3" /></buildMetaData>
  <contentIDs><contentID>1039093</contentID></contentIDs>
  <runtime>
    <launcher uid="1-2"><filePath>[HKEY_LOCAL_MACHINE\\SOFTWARE\\Respawn\\Titanfall2\\Install Dir]Titanfall2.exe</filePath><parameters /><trial>0</trial></launcher>
    <launcher uid="2-2"><filePath>[HKEY_LOCAL_MACHINE\\SOFTWARE\\Respawn\\Titanfall2\\Install Dir]Titanfall2_trial.exe</filePath><parameters /><trial>1</trial></launcher>
  </runtime>
  <gameTitles><gameTitle locale="en_US">Titanfall 2</gameTitle></gameTitles>
</DiPManifest>
"""


OLDER_MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<game gameVersion="1.5.0.0" manifestVersion="2.1">
  <contentIDs><contentID>111</contentID><contentID>222</contentID></contentIDs>
  <metadata>
    <localeInfo locale="en_US"><title>Older Game</title></localeInfo>
    <localeInfo locale="de_DE"><title>Altes Spiel</title></localeInfo>
  </metadata>
  <executable><filePath>/__Installer/touchup.exe</filePath></executable>
</game>
"""


class SteamEa(unittest.TestCase):
    def steam_copy(self, root):
        folder = Path(root) / 'steamapps/common/Titanfall2'
        (folder / '__Installer/LOC').mkdir(parents=True)
        (folder / '__Installer/installerdata.xml').write_bytes(b'\xff\xfe' + MANIFEST.encode('utf-16-le'))
        (folder / '__Installer/LOC/Origin.OFR.50.0001456.dat').write_text('')
        (folder / '__Installer/LOC/Origin.OFR.50.0001452.dat').write_text('')
        (folder / 'Titanfall2.exe').write_text('')
        (folder / 'Titanfall2_trial.exe').write_text('')
        data = Path(root) / 'compatdata/1237970'
        (data / 'pfx').mkdir(parents=True)
        return folder, data

    def test_the_manifest_names_the_full_game_its_content_and_version(self):
        with tempfile.TemporaryDirectory() as root:
            folder, _ = self.steam_copy(root)
            manifest = store.ea_manifest(folder)
            self.assertEqual(folder / 'Titanfall2.exe', manifest['exe'])
            self.assertEqual(['1039093'], manifest['contentIds'])
            self.assertEqual('1.0.1.3', manifest['version'])
            self.assertEqual('Titanfall 2', manifest['title'])
            self.assertEqual(['Origin.OFR.50.0001452', 'Origin.OFR.50.0001456'], store.steam_ea_offers(folder))

    def test_a_steam_ea_launch_gets_a_session_and_a_launcher_that_reads_it_once(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.steam_copy(root)
            asked = []
            answer = {'ok': True, 'id': 'Origin.OFR.50.0001452', 'env': {'EALsxPort': '3216', 'ContentId': '1039093'}}
            prepare = lambda *a: asked.append(a) or answer
            env = {'STEAM_COMPAT_INSTALL_PATH': str(folder), 'STEAM_COMPAT_DATA_PATH': str(data), 'DD_LAUNCH_DIR': str(Path(root) / 'session')}
            requests = []
            down = lambda channel, request, timeout=5.0, claim=False: requests.append((request, claim)) or {'result': 'ok', 'files': 2}
            with patch.dict(os.environ, env), patch.object(store, 'prepare_ea', side_effect=prepare), patch.object(store, 'ask', side_effect=down):
                self.assertEqual(store.REPLACED, store.main(['steam2ea://launchgame/1237970?platform=steam&theme=tf2']))
            cloud = {'appId': 1237970, 'folder': str(folder)}
            self.assertEqual([({'op': 'cloud-down', 'store': 'ea', 'id': 'Origin.OFR.50.0001452', 'steam': cloud}, True)], requests)
            steam = asked[0][4]
            self.assertEqual('en_US', steam['locale'])
            self.assertEqual(['Origin.OFR.50.0001452', 'Origin.OFR.50.0001456'], steam['offers'])
            self.assertEqual(['1039093'], steam['contentIds'])
            self.assertEqual('Titanfall2.exe', steam['exe'])
            self.assertEqual(b'EALsxPort=3216\r\nContentId=1039093\r\n', (data / store.STEAM_EA_ENV).read_bytes())
            bat = (data / store.STEAM_EA_LAUNCHER).read_text()
            envfile = store.windows_path(str(data / store.STEAM_EA_ENV))
            self.assertIn('cd /d "%s"' % store.windows_path(str(folder)), bat)
            self.assertIn('for /f "usebackq tokens=1,* delims==" %%%%a in ("%s") do set "%%%%a=%%%%b"' % envfile, bat)
            self.assertIn('del "%s"' % envfile, bat)
            self.assertIn('"%s" %%*' % store.windows_path(str(folder / 'Titanfall2.exe')), bat)
            self.assertEqual({'id': 'Origin.OFR.50.0001452', **cloud}, json.loads((data / store.STEAM_EA_STATE).read_text()))
            asked.clear()
            record = lambda channel, request, timeout=5.0, claim=False: asked.append(request)
            with patch.dict(os.environ, env), patch.object(store, 'ask', side_effect=record):
                self.assertEqual(0, store.main(['--exited', 'steam2ea://launchgame/1237970']))
            self.assertEqual([{'op': 'ea-exited', 'store': 'ea', 'id': 'Origin.OFR.50.0001452'},
                              {'op': 'cloud-up', 'store': 'ea', 'id': 'Origin.OFR.50.0001452', 'steam': cloud}], asked)

    def older_steam_copy(self, root):
        folder = Path(root) / 'steamapps/common/Older Game'
        (folder / '__Installer/LOC').mkdir(parents=True)
        (folder / '__Installer/installerdata.xml').write_text(OLDER_MANIFEST, encoding='utf-8')
        (folder / '__Installer/LOC/OFB-EAST12345.dat').write_text('')
        (folder / 'Bin').mkdir()
        (folder / 'Bin/Older.exe').write_text('')
        data = Path(root) / 'compatdata/1000'
        (data / 'pfx').mkdir(parents=True)
        return folder, data

    def test_older_offer_files_name_the_offer_with_its_colon(self):
        with tempfile.TemporaryDirectory() as root:
            folder, _ = self.older_steam_copy(root)
            for name in ('DR105641400.dat', 'Origin.OFR.50.0001456.dat', 'en_US.dat', 'OFB-EAST.dat'):
                (folder / '__Installer/LOC' / name).write_text('')
            self.assertEqual(['DR:105641400', 'OFB-EAST:12345', 'Origin.OFR.50.0001456'], store.steam_ea_offers(folder))

    def test_an_older_manifest_gives_its_version_title_and_locales_but_no_program(self):
        with tempfile.TemporaryDirectory() as root:
            folder, _ = self.older_steam_copy(root)
            manifest = store.ea_manifest(folder)
            self.assertEqual(('1.5.0.0', 'Older Game', ['en_US', 'de_DE']), tuple(manifest[k] for k in ('version', 'title', 'locales')))
            self.assertEqual((None, False), (manifest['exe'], manifest['launcher']))

    def older_launch(self, root, answer):
        folder, data = self.older_steam_copy(root)
        prepared, asked = [], []
        env = {'STEAM_COMPAT_INSTALL_PATH': str(folder), 'STEAM_COMPAT_DATA_PATH': str(data), 'DD_LAUNCH_DIR': str(Path(root) / 'session')}
        ask = lambda channel, request, timeout=5.0, claim=False: asked.append(request) or answer
        prepare = lambda *a: prepared.append(a[4]) or {'ok': True, 'id': 'OFB-EAST:12345', 'env': {'ContentId': '222'}}
        with patch.dict(os.environ, env), patch.object(store, 'ask', side_effect=ask), patch.object(store, 'prepare_ea', side_effect=prepare):
            result = store.main(['steam2ea://launchgame/1000?platform=steam'])
        return folder, data, result, asked, prepared

    def test_an_older_game_starts_with_the_program_ea_lists_for_its_offer(self):
        with tempfile.TemporaryDirectory() as root:
            answer = {'ok': True, 'path': '[HKEY_LOCAL_MACHINE\\SOFTWARE\\EA Games\\Older\\Install Dir]bin\\older.exe',
                      'parameters': '-windowed', 'contentId': '222'}
            folder, data, result, asked, prepared = self.older_launch(root, answer)
            self.assertEqual(store.REPLACED, result)
            self.assertEqual({'op': 'ea-launcher', 'store': 'ea', 'offers': ['OFB-EAST:12345']}, asked[0])
            self.assertEqual((['222', '111'], 'Bin/Older.exe', '1.5.0.0'), tuple(prepared[0][k] for k in ('contentIds', 'exe', 'version')))
            self.assertIn('"%s" -windowed %%*' % store.windows_path(str(folder / 'Bin/Older.exe')), (data / store.STEAM_EA_LAUNCHER).read_text())

    def test_an_older_game_without_a_program_from_ea_is_left_to_the_ea_app(self):
        for answer in (None, {'ok': False, 'reason': 'no-launcher'}, {'ok': True, 'path': ''}, {'ok': True, 'path': '..\\..\\missing.exe'}):
            with self.subTest(answer=answer), tempfile.TemporaryDirectory() as root:
                _, data, result, _, prepared = self.older_launch(root, answer)
                self.assertEqual((0, []), (result, prepared))
                self.assertFalse((data / store.STEAM_EA_LAUNCHER).exists())

    def test_the_offer_ea_names_the_program_for_is_the_one_that_starts(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.older_steam_copy(root)
            (folder / '__Installer/LOC/DR777.dat').write_text('')
            answer = {'ok': True, 'path': 'Bin/Older.exe', 'parameters': '', 'contentId': '222', 'offerId': 'OFB-EAST:12345'}
            with patch.object(store, 'ask', return_value=answer):
                manifest = store.steam_ea_manifest(folder, str(data), str(Path(root) / 'session'))
            self.assertEqual((['OFB-EAST:12345', 'DR:777'], ['222', '111']), (manifest['offers'], manifest['contentIds']))

    def test_the_program_ea_named_before_is_used_when_ea_does_not_answer(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.older_steam_copy(root)
            named = {'ok': True, 'path': 'Bin/Older.exe', 'parameters': '-w', 'contentId': '222', 'offerId': 'OFB-EAST:12345'}
            started = lambda answer: store.steam_ea_manifest(folder, str(data), str(Path(root) / 'session'))
            for answer, exe in ((None, None), (named, 'Older.exe'), (None, 'Older.exe'), ({'ok': False, 'reason': 'failed'}, 'Older.exe'),
                                ({'ok': False, 'reason': 'no-launcher'}, None), (None, None)):
                with self.subTest(answer=answer), patch.object(store, 'ask', return_value=answer):
                    found = started(answer)['exe']
                    self.assertEqual(exe, found and found.name)
            with patch.object(store, 'ask', return_value=named):
                started(named)
            (folder / '__Installer/LOC/DR777.dat').write_text('')
            with patch.object(store, 'ask', side_effect=OSError):
                self.assertIsNone(started(None)['exe'])

    def test_a_program_outside_the_game_folder_is_not_started(self):
        with tempfile.TemporaryDirectory() as root:
            folder, _ = self.older_steam_copy(root)
            other = folder.parent / 'Other'
            other.mkdir()
            (other / 'Game.exe').write_text('')
            (folder / 'Linked').symlink_to(other)
            for path in ('..\\Other\\Game.exe', 'Bin/../../Other/Game.exe', 'Linked\\Game.exe'):
                with self.subTest(path=path):
                    self.assertIsNone(store.ea_program(folder, '[HKEY_LOCAL_MACHINE\\SOFTWARE\\EA\\Install Dir]' + path))
            for path in ('bin\\OLDER.EXE', 'Bin\\..\\bin\\Older.exe'):
                self.assertTrue(store.ea_program(folder, path).samefile(folder / 'Bin/Older.exe'))
            self.assertEqual(folder / 'Bin/Older.exe', store.ea_program(folder, 'Bin\\..\\bin\\Older.exe'))

    def test_an_offer_file_in_another_case_gives_the_id_ea_uses(self):
        with tempfile.TemporaryDirectory() as root:
            folder, _ = self.older_steam_copy(root)
            for name in ('origin.ofr.50.0001456.dat', 'dr7.dat'):
                (folder / '__Installer/LOC' / name).write_text('')
            self.assertEqual({'OFB-EAST:12345', 'DR:7', 'Origin.OFR.50.0001456'}, set(store.steam_ea_offers(folder)))

    def test_program_parameters_cannot_add_commands_to_the_launcher(self):
        for given, written in (('-w 1 -name "a & b"', '-w 1 -name "a & b"'), ('-w & del x', '-w ^& del x'), ('-a|b>c<d^e', '-a^|b^>c^<d^^e'),
                               ('-a "b & c', '-a "b & c'),
                               ('-w\r\ndel %x%', '-w del %%x%%')):
            with self.subTest(given=given):
                self.assertEqual(written, store.batch_arguments(given))

    def test_a_manifest_with_its_own_program_does_not_ask_ea(self):
        with tempfile.TemporaryDirectory() as root:
            folder, _ = self.steam_copy(root)
            with patch.object(store, 'ask') as ask:
                self.assertEqual(folder / 'Titanfall2.exe', store.steam_ea_manifest(folder, root, str(Path(root) / 'session'))['exe'])
                (folder / 'Titanfall2.exe').unlink()
                self.assertIsNone(store.steam_ea_manifest(folder, root, str(Path(root) / 'session'))['exe'])
            ask.assert_not_called()

    def launch_locale(self, root, locales, appmanifest=None, steam_language=None):
        folder, data = self.steam_copy(root)
        if locales is not None:
            text = MANIFEST.replace('<runtime>', '<installMetaData><locales>%s</locales></installMetaData>\n  <runtime>' % locales)
            (folder / '__Installer/installerdata.xml').write_bytes(b'\xff\xfe' + text.encode('utf-16-le'))
        if appmanifest is not None:
            (Path(root) / 'steamapps/appmanifest_1237970.acf').write_text(appmanifest)
        asked = []
        prepare = lambda *a: asked.append(a) or {'ok': False, 'reason': 'signed-out'}
        env = {'STEAM_COMPAT_INSTALL_PATH': str(folder), 'STEAM_COMPAT_DATA_PATH': str(data), 'DD_LAUNCH_DIR': str(Path(root) / 'session')}
        cleared = {k: v for k, v in os.environ.items() if k != 'DD_STEAM_LANGUAGE'}
        if steam_language is not None:
            cleared['DD_STEAM_LANGUAGE'] = steam_language
        with patch.dict(os.environ, dict(cleared, **env), clear=True), patch.object(store, 'prepare_ea', side_effect=prepare):
            store.main(['steam2ea://launchgame/1237970?platform=steam'])
        self.assertEqual(asked[0][1]['extra']['locale'], asked[0][4]['locale'])
        return asked[0][4]['locale']

    def test_the_game_starts_in_the_language_steam_set_for_it(self):
        acf = '"AppState"\n{\n\t"appid"\t\t"1237970"\n\t"UserConfig"\n\t{\n\t\t"language"\t\t"french"\n\t}\n}\n'
        with tempfile.TemporaryDirectory() as root:
            self.assertEqual('fr_FR', self.launch_locale(root, 'en_US,de_DE,fr_FR', acf, 'german'))

    def test_without_a_language_for_the_game_steams_own_language_is_used(self):
        with tempfile.TemporaryDirectory() as root:
            self.assertEqual('de_DE', self.launch_locale(root, 'en_US,de_DE,fr_FR', None, 'german'))

    def test_a_language_the_game_lacks_falls_back_to_english(self):
        with tempfile.TemporaryDirectory() as root:
            self.assertEqual('en_GB', self.launch_locale(root, 'en_GB,de_DE', None, 'french'))
        with tempfile.TemporaryDirectory() as root:
            self.assertEqual('en_US', self.launch_locale(root, None, None, 'french'))
        with tempfile.TemporaryDirectory() as root:
            self.assertEqual('en_US', self.launch_locale(root, 'en_US,fr_FR', None, None))

    def test_the_locale_prefers_the_exact_regional_variant_then_the_same_language(self):
        self.assertEqual('zh_HK', store.steam_ea_locale(['zh_CN', 'zh_HK'], 'tchinese'))
        self.assertEqual('es_ES', store.steam_ea_locale(['en_US', 'es_ES'], 'latam'))
        self.assertEqual('pt_BR', store.steam_ea_locale(['pt_PT', 'pt_BR'], 'brazilian'))
        self.assertEqual('en_US', store.steam_ea_locale(['en_US', 'fr_FR'], 'unknown'))

    def test_the_manifests_launch_parameters_keep_their_quotes(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.steam_copy(root)
            bat = store.steam_ea_launcher(folder, folder / 'Titanfall2.exe', '-config "game profile.cfg" -rate 50%', str(data))
            self.assertIn('Titanfall2.exe" -config "game profile.cfg" -rate 50%% %*', bat)

    def test_steam_keeps_the_link_when_droiddeck_cannot_start_the_game(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.steam_copy(root)
            env = {'STEAM_COMPAT_INSTALL_PATH': str(folder), 'STEAM_COMPAT_DATA_PATH': str(data), 'DD_LAUNCH_DIR': str(Path(root) / 'session')}
            link = ['steam2ea://launchgame/1237970']
            with patch.dict(os.environ, env), patch.object(store, 'prepare_ea', return_value={'ok': False, 'reason': 'signed-out'}):
                self.assertEqual(0, store.main(link))
            client = data / 'pfx' / store.STEAM_EA_CLIENT
            client.parent.mkdir(parents=True)
            client.write_text('')
            with patch.dict(os.environ, env), patch.object(store, 'prepare_ea', side_effect=AssertionError('the EA app is installed')):
                self.assertEqual(0, store.main(link))
            self.assertFalse((data / store.STEAM_EA_LAUNCHER).exists())

    def test_missing_unversioned_ea_desktop_folder_links_to_newest_versioned_dir(self):
        with tempfile.TemporaryDirectory() as root:
            data = Path(root) / 'compat'
            ea_parent = data / 'pfx' / 'drive_c' / 'Program Files' / 'Electronic Arts' / 'EA Desktop'
            old_dir = ea_parent / '13.754.0.6267-1784949191' / 'EA Desktop'
            new_dir = ea_parent / '13.841.1.6356-1790000000' / 'EA Desktop'
            old_dir.mkdir(parents=True)
            new_dir.mkdir(parents=True)
            (old_dir / 'EABackgroundService.exe').write_bytes(b'MZ')
            (new_dir / 'EABackgroundService.exe').write_bytes(b'MZ')
            reg = data / 'pfx' / 'system.reg'
            reg_content = '[System\\\\CurrentControlSet\\\\Services\\\\EABackgroundService] 1\n"ImagePath"=str(2):"C:\\\\Program Files\\\\Electronic Arts\\\\EA Desktop\\\\EA Desktop\\\\EABackgroundService.exe"\n'
            reg.write_text(reg_content)

            status = store.repair_ea_desktop_dir(str(data))
            self.assertEqual('linked EA Desktop -> 13.841.1.6356-1790000000/EA Desktop', status)
            link = ea_parent / 'EA Desktop'
            self.assertTrue(link.is_symlink())
            self.assertEqual('13.841.1.6356-1790000000/EA Desktop', os.readlink(link))
            self.assertTrue((link / 'EABackgroundService.exe').is_file())
            self.assertEqual(reg_content, reg.read_text())
            # Healthy link is a no-op on subsequent launches.
            self.assertIsNone(store.repair_ea_desktop_dir(str(data)))

    def test_broken_ea_desktop_symlink_is_relinked_to_current_version(self):
        with tempfile.TemporaryDirectory() as root:
            data = Path(root) / 'compat'
            ea_parent = data / 'pfx' / 'drive_c' / 'Program Files' / 'Electronic Arts' / 'EA Desktop'
            ver_dir = ea_parent / '13.841.1.6356-1790000000' / 'EA Desktop'
            ver_dir.mkdir(parents=True)
            (ver_dir / 'EADesktop.exe').write_bytes(b'MZ')
            os.symlink('13.754.0.6267-1784949191/EA Desktop', ea_parent / 'EA Desktop')

            status = store.repair_ea_desktop_dir(str(data))
            self.assertEqual('linked EA Desktop -> 13.841.1.6356-1790000000/EA Desktop', status)
            self.assertEqual('13.841.1.6356-1790000000/EA Desktop', os.readlink(ea_parent / 'EA Desktop'))

    def test_ea_desktop_repair_falls_back_to_registry_rewrite_when_symlinks_fail(self):
        with tempfile.TemporaryDirectory() as root:
            data = Path(root) / 'compat'
            ea_parent = data / 'pfx' / 'drive_c' / 'Program Files' / 'Electronic Arts' / 'EA Desktop'
            ver_dir = ea_parent / '13.754.0.6267-1784949191' / 'EA Desktop'
            ver_dir.mkdir(parents=True)
            (ver_dir / 'EABackgroundService.exe').write_bytes(b'MZ')
            reg = data / 'pfx' / 'system.reg'
            reg.write_text(
                '[Software\\\\Electronic Arts\\\\EA Desktop] 1\n'
                '"InstallLocation"="C:\\\\Program Files\\\\Electronic Arts\\\\EA Desktop\\\\EA Desktop"\n'
                '[System\\\\CurrentControlSet\\\\Services\\\\EABackgroundService] 1\n'
                '"ImagePath"=str(2):"\\"C:\\\\Program Files\\\\Electronic Arts\\\\EA Desktop\\\\EA Desktop\\\\EABackgroundService.exe\\""\n'
            )
            os.chmod(reg, 0o640)

            with patch.object(store.os, 'symlink', side_effect=PermissionError('Operation not permitted')), \
                 patch.object(store, 'wait_for_server', return_value=True):
                status = store.repair_ea_desktop_dir(str(data))
            self.assertEqual('rewrote 2 registry reference(s) to 13.754.0.6267-1784949191/EA Desktop', status)
            self.assertEqual(0o640, reg.stat().st_mode & 0o777)
            self.assertEqual([], list(reg.parent.glob('*.dd-new')))
            updated = reg.read_text()
            self.assertIn('[Software\\\\Electronic Arts\\\\EA Desktop] 1', updated)
            self.assertIn('"InstallLocation"="C:\\\\Program Files\\\\Electronic Arts\\\\EA Desktop\\\\13.754.0.6267-1784949191\\\\EA Desktop"', updated)
            self.assertIn('EA Desktop\\\\13.754.0.6267-1784949191\\\\EA Desktop\\\\EABackgroundService.exe', updated)

            # Second pass is idempotent (already versioned paths are not rewritten again).
            with patch.object(store.os, 'symlink', side_effect=PermissionError('Operation not permitted')), \
                 patch.object(store, 'wait_for_server', return_value=True):
                self.assertIsNone(store.repair_ea_desktop_dir(str(data)))

    def test_main_repairs_missing_ea_desktop_dir_for_steam_launches(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.steam_copy(root)
            ea_parent = data / 'pfx' / 'drive_c' / 'Program Files' / 'Electronic Arts' / 'EA Desktop'
            ver_dir = ea_parent / '13.754.0.6267-1784949191' / 'EA Desktop'
            ver_dir.mkdir(parents=True)
            (ver_dir / 'EABackgroundService.exe').write_bytes(b'MZ')
            env = {'STEAM_COMPAT_INSTALL_PATH': str(folder), 'STEAM_COMPAT_DATA_PATH': str(data), 'DD_LAUNCH_DIR': str(Path(root) / 'session')}
            with patch.dict(os.environ, env), patch.object(store, 'prepare_ea', return_value={'ok': False, 'reason': 'signed-out'}):
                self.assertEqual(0, store.main(['steam2ea://launchgame/1328670']))
            self.assertTrue((ea_parent / 'EA Desktop' / 'EABackgroundService.exe').is_file())

    def test_an_install_script_launch_does_not_hand_the_game_to_the_ea_app(self):
        with tempfile.TemporaryDirectory() as root:
            folder, data = self.steam_copy(root)
            ea_parent = data / 'pfx' / 'drive_c' / 'Program Files' / 'Electronic Arts' / 'EA Desktop'
            ver_dir = ea_parent / '13.754.0.6267-1784949191' / 'EA Desktop'
            ver_dir.mkdir(parents=True)
            (ver_dir / 'EADesktop.exe').write_bytes(b'MZ')
            env = {'STEAM_COMPAT_INSTALL_PATH': str(folder), 'STEAM_COMPAT_DATA_PATH': str(data), 'DD_LAUNCH_DIR': str(Path(root) / 'session')}
            answer = {'ok': True, 'id': 'Origin.OFR.50.0001452', 'env': {'EALsxPort': '3216'}}
            with patch.dict(os.environ, env), patch.object(store, 'prepare_ea', return_value=answer), patch.object(store, 'ask', return_value={'result': 'ok'}):
                self.assertEqual(0, store.main(['/steam/legacycompat/iscriptevaluator.exe']))
                self.assertEqual(store.REPLACED, store.main(['steam2ea://launchgame/1237970']))
            self.assertFalse((ea_parent / 'EA Desktop').exists())


if __name__ == '__main__':
    unittest.main()


class GogAchievements(unittest.TestCase):
    def test_cloud_off_still_prepares_the_gog_companion(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog')
            sidecar = json.loads((folder / store.SIDECAR).read_text())
            sidecar['cloud'] = False
            (folder / store.SIDECAR).write_text(json.dumps(sidecar))
            with patch.dict(os.environ, {'DD_LAUNCH_DIR': root, 'STEAM_COMPAT_DATA_PATH': root + '/compat', 'DD_STORE_PROTON': '/chosen/proton'}), patch.object(store, 'ask', return_value={'ready': True}) as ask, patch.object(store, 'provision_galaxy', return_value='ready') as provision:
                self.assertEqual(0, store.main([str(folder / store.LAUNCHER)]))
                ask.assert_called_once()
                provision.assert_called_once_with(root + '/compat', '/chosen/proton')

    def test_unavailable_companion_does_not_provision_or_block_the_game(self):
        with patch.object(store, 'ask', return_value=None), patch.object(store, 'provision_galaxy') as provision:
            self.assertFalse(store.prepare_gog({'id': '1', 'achievements': False}, '/pfx', '/session'))
            provision.assert_not_called()

    def test_a_fresh_prefix_is_bootstrapped_before_marking_success(self):
        with tempfile.TemporaryDirectory() as root:
            base = Path(root)
            tools = base / 'tools'; tools.mkdir()
            for name in ('GalaxyCommunication.exe', 'update-permissions.exe', 'version'):
                (tools / name).write_text(name)
            proton = base / 'proton'; proton.write_text('selected Proton')
            data = base / 'compat'
            seen = []
            def run(argv, **kwargs):
                self.assertEqual([str(proton), 'run', 'cmd.exe', '/d', '/c'], argv[:5])
                bat = Path(argv[5][2:].replace('\\', '/'))
                text = bat.read_text()
                seen.append(text)
                self.assertIn('goto existing', text)
                self.assertIn('update-permissions.exe', text)
                result = text.split('echo ready>"')[1].split('"')[0]
                Path(result[2:].replace('\\', '/')).write_text('ready')
                (data / 'pfx').mkdir(parents=True)
                (data / 'pfx/system.reg').write_text('Wine registry')
                return __import__('subprocess').CompletedProcess(argv, 0)
            with patch.object(store, 'COMET_DIR', tools), patch.object(store.subprocess, 'run', side_effect=run):
                self.assertEqual('ready', store.provision_galaxy(str(data), str(proton)))
                self.assertTrue((data / 'pfx/.droiddeck-comet-service').is_file())
                self.assertEqual('ready', store.provision_galaxy(str(data), str(proton)))
                self.assertEqual(1, len(seen))
                __import__('shutil').rmtree(data / 'pfx')
                self.assertEqual('ready', store.provision_galaxy(str(data), str(proton)))
                self.assertEqual(2, len(seen))

    def test_failed_service_install_is_not_marked_done(self):
        with tempfile.TemporaryDirectory() as root:
            base = Path(root)
            for name in ('GalaxyCommunication.exe', 'update-permissions.exe', 'version', 'proton'):
                (base / name).write_text(name)
            with patch.object(store, 'COMET_DIR', base), patch.object(store.subprocess, 'run', return_value=__import__('subprocess').CompletedProcess([], 1)):
                self.assertEqual('service-unavailable', store.provision_galaxy(str(base / 'compat'), str(base / 'proton')))
                self.assertFalse((base / 'compat/pfx/.droiddeck-comet-service').exists())


def gog_script(folder, product, actions):
    (folder / ('goggame-%s.script' % product)).write_text(json.dumps({'actions': actions, 'baseProductId': product, 'version': 1}))


def set_registry(**arguments):
    return {'install': {'action': 'setRegistry', 'arguments': arguments}, 'name': 'setRegistry'}


def support_data(**arguments):
    return {'install': {'action': 'supportData', 'arguments': arguments}, 'name': 'supportData'}


def save_path(**arguments):
    return {'install': {'action': 'savePath', 'arguments': arguments}, 'name': 'saveFolders'}


class GogSupportData(unittest.TestCase):
    def prefix(self, root):
        user = Path(root) / 'compat/pfx/drive_c/users/steamuser'
        user.mkdir(parents=True)
        return user

    def test_support_files_reach_the_prefix_once(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            support = folder / 'support/9'
            (support / 'Docs').mkdir(parents=True)
            (support / 'Docs/Fallout4.ini').write_text('[Archive]\n')
            (support / 'Plugins.txt').write_text('*LondonWorldSpace.esm\n')
            (folder / '__AppData/Saves').mkdir(parents=True)
            (folder / '__AppData/Saves/a.txt').write_text('a')
            gog_script(folder, '9', [
                set_registry(root='HKLM', subkey='Software\\Game', valueName='a', valueData='b', valueType='string'),
                support_data(type='folder', target='{userdocs}/My Games/Fallout4'),
                support_data(type='file', overwrite=True, source='{supportDir}/docs/Fallout4.ini',
                             target='{userdocs}/My Games/Fallout4/Fallout4.ini'),
                support_data(type='file', overwrite=True, source='{supportDir}/Plugins.txt',
                             target='{localappdata}/Fallout4/Plugins.txt'),
                support_data(type='folder', overwrite=True, source='{app}/__AppData', target='{localappdata}/Fallout4'),
            ])
            with patch.object(store, 'create_prefix') as create:
                self.assertEqual('copied=3', store.gog_support_data(folder, root + '/compat', '/proton'))
                create.assert_not_called()
            self.assertTrue((user / 'Documents/My Games/Fallout4').is_dir())
            self.assertEqual('[Archive]\n', (user / 'Documents/My Games/Fallout4/Fallout4.ini').read_text())
            self.assertEqual('*LondonWorldSpace.esm\n', (user / 'AppData/Local/Fallout4/Plugins.txt').read_text())
            self.assertEqual('a', (user / 'AppData/Local/Fallout4/Saves/a.txt').read_text())
            (user / 'AppData/Local/Fallout4/Plugins.txt').write_text('player order')
            self.assertEqual('ready', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertEqual('player order', (user / 'AppData/Local/Fallout4/Plugins.txt').read_text())

    def test_a_source_the_build_lacks_does_not_recopy_the_rest_every_launch(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            (folder / 'support/9').mkdir(parents=True)
            (folder / 'support/9/Plugins.txt').write_text('x')
            gog_script(folder, '9', [
                support_data(type='file', overwrite=True, source='{supportDir}/Plugins.txt', target='{localappdata}/G/Plugins.txt'),
                support_data(type='folder', overwrite=True, source='{app}/__AppData', target='{localappdata}/G'),
            ])
            self.assertEqual('copied=1 missing=1', store.gog_support_data(folder, root + '/compat', '/proton'))
            (user / 'AppData/Local/G/Plugins.txt').write_text('player order')
            self.assertEqual('ready', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertEqual('player order', (user / 'AppData/Local/G/Plugins.txt').read_text())

    def test_a_link_never_carries_a_copy_outside(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            outside = Path(root) / 'outside'
            outside.mkdir()
            (outside / 'secret.ini').write_text('s')
            (folder / '__AppData').mkdir()
            (folder / '__AppData/linked').symlink_to(outside)
            (folder / 'support/9').mkdir(parents=True)
            (folder / 'support/9/a.ini').write_text('a')
            gog_script(folder, '9', [
                support_data(type='folder', overwrite=True, source='{app}/__AppData', target='{localappdata}/G'),
                support_data(type='file', overwrite=True, source='{supportDir}/a.ini', target='{localappdata}/G/linked/a.ini'),
                support_data(type='file', overwrite=True, source='{app}/__AppData/linked/secret.ini', target='{userdocs}/secret.ini'),
            ])
            self.assertEqual('copied=1 skipped=2', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertTrue((user / 'AppData/Local/G/linked').is_symlink())
            self.assertEqual(['secret.ini'], sorted(p.name for p in outside.iterdir()))
            self.assertFalse((user / 'Documents/secret.ini').exists())

    def test_a_linked_source_folder_is_copied_as_a_link(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            outside = Path(root) / 'outside'
            outside.mkdir()
            (outside / 'secret.ini').write_text('s')
            (folder / 'linked').symlink_to(outside)
            gog_script(folder, '9', [support_data(type='folder', overwrite=True, source='{app}/linked', target='{userdocs}/G')])
            store.gog_support_data(folder, root + '/compat', '/proton')
            self.assertTrue((user / 'Documents/G').is_symlink())
            self.assertEqual(outside, Path(os.readlink(user / 'Documents/G')))

    def test_a_players_own_links_stay_without_overwrite(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            (folder / 'support/9/Saves').mkdir(parents=True)
            (folder / 'support/9/a.ini').write_text('a')
            (folder / 'support/9/Saves/b.ini').write_text('b')
            (user / 'Documents/G').mkdir(parents=True)
            (user / 'Documents/a.ini').symlink_to(user / 'mine.ini')
            (user / 'Documents/G/b.ini').symlink_to(user / 'gone.ini')
            gog_script(folder, '9', [
                support_data(type='file', source='{supportDir}/a.ini', target='{userdocs}/a.ini'),
                support_data(type='folder', source='{supportDir}/Saves', target='{userdocs}/G'),
            ])
            self.assertEqual('copied=0', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertEqual(user / 'mine.ini', Path(os.readlink(user / 'Documents/a.ini')))
            self.assertEqual(user / 'gone.ini', Path(os.readlink(user / 'Documents/G/b.ini')))

    def test_a_changed_script_applies_again(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            (folder / 'support/9').mkdir(parents=True)
            (folder / 'support/9/a.ini').write_text('1')
            action = support_data(type='file', overwrite=True, source='{supportDir}/a.ini', target='{userdocs}/a.ini')
            gog_script(folder, '9', [action])
            self.assertEqual('copied=1', store.gog_support_data(folder, root + '/compat', '/proton'))
            (folder / 'support/9/b.ini').write_text('2')
            gog_script(folder, '9', [action, support_data(type='file', overwrite=True, source='{supportDir}/b.ini',
                                                          target='{userdocs}/b.ini')])
            self.assertEqual('copied=2', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertEqual('2', (user / 'Documents/b.ini').read_text())

    def test_a_players_file_is_kept_unless_the_script_overwrites_it(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            (folder / 'support/9').mkdir(parents=True)
            (folder / 'support/9/a.ini').write_text('default')
            (user / 'Documents').mkdir()
            (user / 'Documents/a.ini').write_text('mine')
            gog_script(folder, '9', [support_data(type='file', source='{supportDir}/a.ini', target='{userdocs}/a.ini')])
            self.assertEqual('copied=0', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertEqual('mine', (user / 'Documents/a.ini').read_text())

    def test_paths_outside_the_known_folders_are_refused(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            self.prefix(root)
            (folder / 'support/9').mkdir(parents=True)
            (folder / 'support/9/a.ini').write_text('x')
            gog_script(folder, '9', [
                support_data(type='file', overwrite=True, source='{supportDir}/a.ini', target='{userdocs}/../../../../escape.ini'),
                support_data(type='file', overwrite=True, source='{supportDir}/a.ini', target='C:/escape.ini'),
                support_data(type='folder', target='{windir}/x'),
            ])
            self.assertEqual('copied=0 skipped=3', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertEqual([], list(Path(root).rglob('escape.ini')))
            self.assertFalse((Path(root) / 'compat/pfx' / store.GOG_SUPPORT_MARK).exists())

    def test_links_in_a_support_folder_are_copied_as_links(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            outside = Path(root) / 'outside'
            outside.mkdir()
            (outside / 'secret.txt').write_text('s')
            (folder / '__AppData').mkdir()
            (folder / '__AppData/linked').symlink_to(outside, target_is_directory=True)
            gog_script(folder, '9', [support_data(type='folder', overwrite=True, source='{app}/__AppData', target='{localappdata}/G')])
            self.assertEqual('copied=1', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertTrue((user / 'AppData/Local/G/linked').is_symlink())
            self.assertEqual('s', (outside / 'secret.txt').read_text())

    def test_without_support_data_no_prefix_is_made(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            gog_script(folder, '9', [set_registry(root='HKLM', subkey='Software\\Game', valueName='a', valueData='b', valueType='string')])
            with patch.object(store, 'create_prefix') as create:
                self.assertEqual('none', store.gog_support_data(folder, root + '/compat', '/proton'))
                create.assert_not_called()

    def test_a_missing_prefix_is_made_first(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            gog_script(folder, '9', [support_data(type='folder', target='{userdocs}/My Games/G')])
            with patch.object(store, 'create_prefix', return_value='failed') as create:
                self.assertEqual('no-prefix', store.gog_support_data(folder, root + '/compat', '/proton'))
                create.assert_called_once_with(root + '/compat', '/proton')

            def made(compat_data, proton):
                self.prefix(root)
                return 'created'
            with patch.object(store, 'create_prefix', side_effect=made):
                self.assertEqual('copied=0', store.gog_support_data(folder, root + '/compat', '/proton'))
            self.assertTrue((Path(root) / 'compat/pfx/drive_c/users/steamuser/Documents/My Games/G').is_dir())


class GogSavePaths(unittest.TestCase):
    def prefix(self, root):
        user = Path(root) / 'compat/pfx/drive_c/users/steamuser'
        user.mkdir(parents=True)
        return user

    def test_the_london_script_creates_its_save_path_and_keeps_player_settings(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1897848199')
            user = self.prefix(root)
            support = folder / 'support/1897848199'
            (support / 'docs').mkdir(parents=True)
            (folder / '__AppData').mkdir()
            (folder / '__AppData/save.dat').write_text('save')
            for name in ('Fallout4Prefs.ini', 'Fallout4.ini'):
                (support / 'docs' / name).write_text('[Archive]\n')
            for name in ('DLCList.txt', 'Plugins.txt', 'UserDownloadedContent.txt'):
                (support / name).write_text('*LondonWorldSpace.esm\n')
            gog_script(folder, '1897848199', [
                save_path(savePath='{userdocs}/My Games/Fallout4', type='folder'),
                set_registry(root='HKLM', subkey='Software\\Bethesda Softworks\\Fallout4',
                             valueName='Installed Path', valueData='{app}\\', valueType='string'),
                support_data(type='folder', target='{userdocs}/My Games/Fallout4'),
                support_data(type='folder', target='{localappdata}/Fallout4'),
                support_data(type='file', overwrite=True, source='{supportDir}/docs/Fallout4Prefs.ini',
                             target='{userdocs}/My Games/Fallout4/Fallout4Prefs.ini'),
                support_data(type='file', overwrite=True, source='{supportDir}/docs/Fallout4.ini',
                             target='{userdocs}/My Games/Fallout4/Fallout4.ini'),
                support_data(type='file', overwrite=True, source='{supportDir}/DLCList.txt',
                             target='{localappdata}/Fallout4/DLCList.txt'),
                support_data(type='file', overwrite=True, source='{supportDir}/Plugins.txt',
                             target='{localappdata}/Fallout4/Plugins.txt'),
                support_data(type='file', overwrite=True, source='{supportDir}/UserDownloadedContent.txt',
                             target='{localappdata}/Fallout4/UserDownloadedContent.txt'),
                support_data(type='folder', overwrite=True, source='{app}/__AppData', target='{localappdata}/Fallout4'),
            ])
            with patch.object(store, 'create_prefix') as create:
                self.assertEqual('copied=6', store.gog_support_data(folder, root + '/compat', '/proton'))
                self.assertEqual('paths=1', store.gog_save_paths(folder, root + '/compat', '/proton'))
                create.assert_not_called()
            saves = user / 'Documents/My Games/Fallout4'
            self.assertTrue(saves.is_dir())
            self.assertEqual('[Archive]\n', (saves / 'Fallout4.ini').read_text())
            self.assertEqual('*LondonWorldSpace.esm\n', (user / 'AppData/Local/Fallout4/Plugins.txt').read_text())
            self.assertTrue((Path(root) / 'compat/pfx' / store.GOG_SAVE_PATH_MARK).is_file())
            (saves / 'my settings.ini').write_text('player')
            self.assertEqual('ready', store.gog_save_paths(folder, root + '/compat', '/proton'))
            self.assertEqual('player', (saves / 'my settings.ini').read_text())

    def test_existing_prefix_base_names_keep_their_actual_case(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            (user / 'documents' / 'fixture').mkdir(parents=True)
            (user / 'aPPdATA' / 'roaming').mkdir(parents=True)
            gog_script(folder, '9', [
                save_path(savePath='{UserDocs}/Fixture/Saves'),
                save_path(savePath='{UserAppData}/Fixture/Settings'),
            ])
            self.assertEqual('paths=2', store.gog_save_paths(folder, root + '/compat', '/proton'))
            self.assertTrue((user / 'documents/fixture/Saves').is_dir())
            self.assertTrue((user / 'aPPdATA/roaming/Fixture/Settings').is_dir())
            self.assertEqual({'documents', 'aPPdATA'}, {p.name for p in user.iterdir()})
            self.assertEqual({'roaming'}, {p.name for p in (user / 'aPPdATA').iterdir()})

    def test_only_save_path_actions_create_known_folders(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            user = self.prefix(root)
            saves = user / 'Documents/My Games/Fallout4'
            saves.mkdir(parents=True)
            (saves / 'Fallout4Prefs.ini').write_text('player')
            gog_script(folder, '9', [
                set_registry(root='HKLM', subkey='Software\\Game', valueName='a', valueData='b', valueType='string'),
                {'install': {'action': 'createFolder', 'arguments': {'savePath': '{userdocs}/Other'}}},
                save_path(savePath='{windir}/evil'),
                save_path(savePath='{userdocs}/../../escape'),
                save_path(savePath='{userappdata}/Ubisoft/Anno1404/Config'),
            ])
            self.assertEqual('paths=1 skipped=2', store.gog_save_paths(folder, root + '/compat', '/proton'))
            self.assertTrue((user / 'AppData/Roaming/Ubisoft/Anno1404/Config').is_dir())
            self.assertFalse((user / 'Documents/Other').exists())
            self.assertFalse((Path(root) / 'escape').exists())
            self.assertEqual('player', (saves / 'Fallout4Prefs.ini').read_text())
            self.assertFalse((Path(root) / 'compat/pfx' / store.GOG_SAVE_PATH_MARK).exists())

    def test_without_save_paths_no_prefix_is_made(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            gog_script(folder, '9', [set_registry(root='HKLM', subkey='Software\\Game', valueName='a',
                                                   valueData='b', valueType='string')])
            with patch.object(store, 'create_prefix') as create:
                self.assertEqual('none', store.gog_save_paths(folder, root + '/compat', '/proton'))
                create.assert_not_called()

    def test_a_missing_prefix_is_made_first(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='9')
            gog_script(folder, '9', [save_path(savePath='{userdocs}/My Games/G')])
            with patch.object(store, 'create_prefix', return_value='failed') as create:
                self.assertEqual('no-prefix', store.gog_save_paths(folder, root + '/compat', '/proton'))
                create.assert_called_once_with(root + '/compat', '/proton')

            def made(compat_data, proton):
                self.prefix(root)
                return 'created'
            with patch.object(store, 'create_prefix', side_effect=made):
                self.assertEqual('paths=1', store.gog_save_paths(folder, root + '/compat', '/proton'))
            self.assertTrue((Path(root) / 'compat/pfx/drive_c/users/steamuser/Documents/My Games/G').is_dir())


class GogRegistry(unittest.TestCase):
    def test_patch_registration_uses_authentic_build_and_the_prefix_registry_executable(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='7')
            (folder / 'goggame-7.id').write_text(json.dumps({'buildId': 'opaque-0001'}))
            proton = Path(root) / 'proton'; proton.write_text('selected Proton')
            data = Path(root) / 'compat'
            executable = data / 'pfx/drive_c/windows/system32/reg.exe'
            executable.parent.mkdir(parents=True); executable.write_bytes(b'MZreg')
            (data / 'pfx/system.reg').write_text('registry')
            imported = []
            def run(argv, **kwargs):
                self.assertEqual([str(proton), 'run', str(executable), 'import'], argv[:4])
                text = Path(argv[4][2:].replace('\\', '/')).read_bytes()[2:].decode('utf-16-le')
                imported.append(text)
                return __import__('subprocess').CompletedProcess(argv, 0)
            record = {'id': '7', 'build': 'opaque-0001', 'version': 'RC-final'}
            with patch.object(store.subprocess, 'run', side_effect=run):
                self.assertTrue(store.apply_gog_registry(folder, str(data), str(proton), installation=record).startswith('written='))
            self.assertIn('[HKEY_LOCAL_MACHINE\\Software\\GOG.com\\Games\\7]', imported[0])
            self.assertIn('"BUILDID"="opaque-0001"', imported[0])
            self.assertIn('"VER"="RC-final"', imported[0])
            with self.assertRaises(ValueError):
                store.apply_gog_registry(folder, str(data), str(proton), installation=dict(record, build='invented'))

    def test_the_scripts_registry_values_are_read_with_the_games_paths(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1454587428')
            gog_script(folder, '1454587428', [
                set_registry(root='HKEY_LOCAL_MACHINE', subkey='Software\\Bethesda Softworks\\FalloutNV',
                             valueName='Installed Path', valueData='{app}\\', valueType='string'),
                set_registry(root='HKEY_LOCAL_MACHINE', subkey='Software\\GOG.com\\Games\\{productId}',
                             valueName='buildId', valueData='42', valueType='dword'),
                set_registry(root='HKEY_CURRENT_USER', subkey='Software\\Game', valueName='', valueData='AAH/', valueType='binary'),
                set_registry(root='HKEY_LOCAL_MACHINE', subkey='Software\\Empty'),
                set_registry(root='HKEY_LOCAL_MACHINE', subkey='Software\\Game', valueName='x', valueData='1', valueType='qword'),
                set_registry(root='HKEY_LOCAL_MACHINE', subkey='Software\\Game', valueName='x', valueData='{nowhere}', valueType='string'),
                set_registry(root='HKEY_USERS', subkey='S-1-5', valueName='x', valueData='1', valueType='string'),
                {'install': {'action': 'Execute', 'arguments': {'executable': 'setup.exe'}}},
                'nonsense',
            ])
            entries, skipped = store.gog_registry(folder)
            app = store.windows_path(str(folder)).replace('\\', '\\\\')
            self.assertEqual([
                '[HKEY_LOCAL_MACHINE\\Software\\Bethesda Softworks\\FalloutNV]\r\n"Installed Path"="%s\\\\"' % app,
                '[HKEY_LOCAL_MACHINE\\Software\\GOG.com\\Games\\1454587428]\r\n"buildId"=dword:0000002a',
                '[HKEY_CURRENT_USER\\Software\\Game]\r\n@=hex:00,01,ff',
                '[HKEY_LOCAL_MACHINE\\Software\\Empty]',
            ], entries)
            self.assertEqual(3, skipped)

    def test_a_game_whose_support_installer_cannot_run_gets_the_install_registry(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'language': 'English', 'languages': ['en-US']}))
            gog_script(folder, '1207658924', [
                {'install': {'action': 'Execute', 'arguments': {'executable': 'galaxy_the_witcher_enhanced_edition_2.1.0.15.exe'}}},
            ])
            entries, skipped = store.gog_registry(folder)
            app = store.windows_path(str(folder)).replace('\\', '\\\\')
            self.assertEqual([
                '[HKEY_LOCAL_MACHINE\\Software\\CD Projekt Red\\The Witcher]\r\n"InstallFolder"="%s\\\\"' % app,
                '[HKEY_LOCAL_MACHINE\\Software\\CD Projekt Red\\The Witcher]\r\n"RegionVersion"="US"',
                '[HKEY_LOCAL_MACHINE\\Software\\CD Projekt Red\\The Witcher]\r\n"IsDjinniInstalled"=dword:00000001',
                '[HKEY_LOCAL_MACHINE\\Software\\CD Projekt Red\\The Witcher]\r\n"Language"="3"',
                '[HKEY_CURRENT_USER\\Software\\CD Projekt RED\\Witcher\\Settings]\r\n"TextLanguage"="3"',
                '[HKEY_CURRENT_USER\\Software\\CD Projekt RED\\Witcher\\Settings]\r\n"VoiceLanguage"="3"',
            ], entries)
            self.assertEqual(0, skipped)

    def test_a_players_language_choice_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'languages': ['en-US']}))
            proton = Path(root) / 'proton'
            proton.write_text('selected Proton')
            data = Path(root) / 'compat'
            (data / 'pfx').mkdir(parents=True)
            (data / 'pfx/user.reg').write_text(
                '[Software\\\\OtherApp] 1\n"InstallFolder"="C:\\\\Other"\n\n'
                '[Software\\\\CD Projekt RED\\\\Witcher\\\\Settings] 1\n"TextLanguage"="5"\n')
            imported = []
            def run(argv, **kwargs):
                imported.append(Path(argv[4][2:].replace('\\', '/')).read_bytes()[2:].decode('utf-16-le'))
                (data / 'pfx/system.reg').write_text('Wine registry')
                return __import__('subprocess').CompletedProcess(argv, 0)
            with patch.object(store.subprocess, 'run', side_effect=run):
                store.apply_gog_registry(folder, str(data), str(proton))
            text = imported[0]
            self.assertNotIn('"TextLanguage"', text)
            self.assertIn('"VoiceLanguage"', text)
            self.assertIn('"InstallFolder"', text)

    def test_malformed_language_metadata_falls_back_to_english(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'languages': 3}))
            entries, _ = store.gog_registry(folder)
            self.assertIn('"Language"="3"', entries[3])

    def test_a_native_hklm_value_does_not_replace_the_32_bit_fallback(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'languages': ['en-US']}))
            pfx = Path(root) / 'pfx'
            pfx.mkdir()
            (pfx / 'system.reg').write_text(
                '[Software\\\\CD Projekt Red\\\\The Witcher] 1\n"InstallFolder"="C:\\\\Native"\n')
            entries, _ = store.gog_registry(folder, store.gog_registry_values(pfx))
            self.assertTrue(any('"InstallFolder"' in entry for entry in entries))
            (pfx / 'system.reg').write_text(
                '[Software\\\\Wow6432Node\\\\CD Projekt Red\\\\The Witcher] 1\n"InstallFolder"="C:\\\\32bit"\n')
            entries, _ = store.gog_registry(folder, store.gog_registry_values(pfx))
            self.assertFalse(any('"InstallFolder"' in entry for entry in entries))

    def test_a_deleted_fallback_value_is_imported_again(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'languages': ['en-US']}))
            proton = Path(root) / 'proton'
            proton.write_text('selected Proton')
            data = Path(root) / 'compat'
            pfx = data / 'pfx'
            pfx.mkdir(parents=True)
            imported = []
            def run(argv, **kwargs):
                imported.append(argv)
                (pfx / 'system.reg').write_text(
                    '[Software\\\\Wow6432Node\\\\CD Projekt Red\\\\The Witcher] 1\n'
                    '"InstallFolder"="C:\\\\Game"\n"RegionVersion"="US"\n'
                    '"IsDjinniInstalled"=dword:00000001\n"Language"="3"\n')
                (pfx / 'user.reg').write_text(
                    '[Software\\\\CD Projekt RED\\\\Witcher\\\\Settings] 1\n'
                    '"TextLanguage"="3"\n"VoiceLanguage"="3"\n')
                return __import__('subprocess').CompletedProcess(argv, 0)
            with patch.object(store.subprocess, 'run', side_effect=run):
                self.assertEqual('written=6', store.apply_gog_registry(folder, str(data), str(proton)))
                self.assertEqual('none', store.apply_gog_registry(folder, str(data), str(proton)))
                (pfx / 'system.reg').write_text(
                    '[Software\\\\Wow6432Node\\\\CD Projekt Red\\\\The Witcher] 1\n'
                    '"RegionVersion"="US"\n"IsDjinniInstalled"=dword:00000001\n"Language"="3"\n')
                self.assertEqual('written=1', store.apply_gog_registry(folder, str(data), str(proton)))
            self.assertEqual(2, len(imported))

    def test_the_install_language_selects_the_titles_language_id(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'languages': ['pl-PL']}))
            entries, _ = store.gog_registry(folder)
            self.assertIn('"Language"="5"', entries[3])

    def test_a_script_that_sets_registry_keeps_its_own_values(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1207658924')
            (folder / 'goggame-1207658924.info').write_text(json.dumps({'languages': ['en-US']}))
            gog_script(folder, '1207658924', [
                set_registry(root='HKLM', subkey='Software\\CD Projekt Red\\The Witcher',
                             valueName='InstallFolder', valueData='{app}\\', valueType='string'),
            ])
            entries, _ = store.gog_registry(folder)
            app = store.windows_path(str(folder)).replace('\\', '\\\\')
            self.assertEqual([
                '[HKEY_LOCAL_MACHINE\\Software\\CD Projekt Red\\The Witcher]\r\n"InstallFolder"="%s\\\\"' % app,
            ], entries)

    def test_a_game_without_a_script_starts_without_proton(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog')
            with patch.object(store.subprocess, 'run') as run:
                self.assertEqual('none', store.apply_gog_registry(folder, root + '/compat', root + '/proton'))
                run.assert_not_called()

    def test_values_are_imported_into_the_32_bit_view_once_until_the_script_changes(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='1454587428')
            proton = Path(root) / 'proton'
            proton.write_text('selected Proton')
            data = Path(root) / 'compat'
            action = set_registry(root='HKLM', subkey='Software\\Bethesda Softworks\\FalloutNV',
                                  valueName='Installed Path', valueData='{app}', valueType='string')
            gog_script(folder, '1454587428', [action])
            imported = []
            def run(argv, **kwargs):
                self.assertEqual([str(proton), 'run', 'reg.exe', 'import'], argv[:4])
                self.assertEqual('/reg:32', argv[5])
                raw = Path(argv[4][2:].replace('\\', '/')).read_bytes()
                self.assertTrue(raw.startswith(b'\xff\xfe'))
                imported.append(raw[2:].decode('utf-16-le'))
                (data / 'pfx').mkdir(parents=True, exist_ok=True)
                (data / 'pfx/system.reg').write_text('Wine registry')
                return __import__('subprocess').CompletedProcess(argv, 0)
            with patch.object(store.subprocess, 'run', side_effect=run):
                self.assertEqual('written=1', store.apply_gog_registry(folder, str(data), str(proton)))
                self.assertTrue(imported[0].startswith('Windows Registry Editor Version 5.00\r\n'))
                self.assertIn('[HKEY_LOCAL_MACHINE\\Software\\Bethesda Softworks\\FalloutNV]', imported[0])
                self.assertEqual('ready', store.apply_gog_registry(folder, str(data), str(proton)))
                self.assertEqual(1, len(imported))
                action['install']['arguments']['valueData'] = '{app}\\'
                gog_script(folder, '1454587428', [action])
                self.assertEqual('written=1', store.apply_gog_registry(folder, str(data), str(proton)))
                self.assertEqual(2, len(imported))

    def test_a_failed_import_is_tried_again_next_launch(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog', ident='7')
            proton = Path(root) / 'proton'
            proton.write_text('selected Proton')
            gog_script(folder, '7', [set_registry(root='HKLM', subkey='Software\\Game', valueName='a', valueData='b', valueType='string')])
            with patch.object(store.subprocess, 'run', return_value=__import__('subprocess').CompletedProcess([], 1)):
                self.assertEqual('import-failed', store.apply_gog_registry(folder, root + '/compat', str(proton)))
            self.assertFalse((Path(root) / 'compat/pfx' / store.GOG_REGISTRY_MARK).exists())
            self.assertEqual('no-proton', store.apply_gog_registry(folder, root + '/compat', root + '/missing'))

    def test_every_gog_launch_brings_the_registry_in(self):
        with tempfile.TemporaryDirectory() as root:
            folder = game(root, store_id='gog')
            with patch.dict(os.environ, {'DD_LAUNCH_DIR': root, 'STEAM_COMPAT_DATA_PATH': root + '/compat/', 'DD_STORE_PROTON': '/chosen/proton'}), \
                    patch.object(store, 'prepare_gog', return_value=False), patch.object(store, 'ask', return_value=None), \
                    patch.object(store, 'apply_gog_registry', return_value='ready') as apply, \
                    patch.object(store, 'gog_support_data', return_value='ready') as support:
                store.main([str(folder / store.LAUNCHER)])
                apply.assert_called_once_with(folder, root + '/compat', '/chosen/proton')
                support.assert_called_once_with(folder, root + '/compat', '/chosen/proton')


class Ubisoft(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.compat_data = self.root / 'compatdata/2929927072'
        (self.compat_data / 'pfx').mkdir(parents=True)
        (self.compat_data / 'pfx/system.reg').write_text('WINE REGISTRY Version 2\n')
        (self.compat_data / 'pfx/user.reg').write_text('WINE REGISTRY Version 2\n')
        self.folder = self.root / 'Games/Stores/Ubisoft/Splinter Cell'
        (self.folder / 'system').mkdir(parents=True)
        self.sidecar = {'store': 'ubisoft', 'id': 'space-1', 'exe': 'system/SplinterCell.exe', 'extra': {'productId': '109'}}
        service = self.root / 'droiddeck-upc.exe'
        service.write_bytes(b'MZ')
        for patcher in (patch.object(store, 'UBISOFT_SERVICE', service), patch.object(store, 'UBISOFT_CACHE', self.root / 'cache'),
                        patch.object(store, 'wait_for_server', return_value=True)):
            patcher.start()
            self.addCleanup(patcher.stop)

    def tearDown(self):
        self.tmp.cleanup()

    def runtime(self):
        folder = store.ubisoft_runtime_dir(self.compat_data)
        folder.mkdir(parents=True, exist_ok=True)
        for name in store.UBISOFT_RUNTIME:
            (folder / name).write_bytes(b'MZ')

    def answer(self, *_args, **_kwargs):
        return {'ok': True, 'ticket': 'PC', 'owned': [82, 109], 'appId': 'app',
                'account': {'userId': 'u1', 'username': 'name', 'nameOnPlatform': 'name', 'email': 'e@x', 'country': 'US'}}

    def prepare(self, ask_app):
        return store.prepare_ubisoft(self.folder, self.sidecar, str(self.compat_data), str(self.root / 'launch'), '/proton', ask_app=ask_app)

    def setup_scripts(self, language='en-US', code=0):
        proton = self.root / 'proton'
        proton.write_text('')
        ran = []

        def run(command, cwd, *_args):
            ran.append((command, str(cwd)))
            return code

        runs = [{'exe': '$INSTALL_DIR/support/inst/vcredist_x86.exe', 'arguments': '/q'},
                {'exe': '$INSTALL_DIR/Support/inst/copy language.bat', 'arguments': '/to "$INSTALL_DIR\\Sound"'},
                {'exe': '$INSTALL_DIR/../outside.bat', 'arguments': ''},
                {'exe': '$INSTALL_DIR/support/inst/gone.cmd', 'arguments': ''}]
        with patch.object(store, 'run_in_group', run):
            result = store.ubisoft_setup_scripts(self.folder, self.sidecar, runs, str(self.compat_data), str(proton), language)
        return result, ran

    def test_the_scripts_a_manifest_lists_run_once_from_the_game_folder(self):
        script = self.folder / 'support/Inst/Copy Language.bat'
        script.parent.mkdir(parents=True)
        script.write_text('')
        (self.folder / 'support/Inst/vcredist_x86.exe').write_bytes(b'MZ')
        (self.folder.parent / 'outside.bat').write_text('')
        result, ran = self.setup_scripts()
        self.assertEqual(['ok', 'missing', 'missing'], result)
        self.assertEqual([([str(self.root / 'proton'), 'run', 'cmd.exe', '/d', '/c', 'support\\Inst\\Copy Language.bat',
                            '/to', store.windows_path(str(self.folder)) + '\\Sound'], str(self.folder))], ran)
        self.assertEqual((['done', 'missing', 'missing'], []), self.setup_scripts())
        self.assertEqual(1, len(self.setup_scripts(language='fr-FR')[1]))
        self.sidecar['installVersion'] = '2'
        result, ran = self.setup_scripts(code=1)
        self.assertEqual(('exit-1', 1), (result[0], len(ran)))
        self.assertEqual('done', self.setup_scripts()[0][0])

    def test_a_setup_ended_by_a_signal_runs_again(self):
        (self.folder / 'support/Inst').mkdir(parents=True)
        (self.folder / 'support/Inst/Copy Language.bat').write_text('')
        self.assertEqual('signal-15', self.setup_scripts(code=-15)[0][0])
        self.assertEqual('ok', self.setup_scripts()[0][0])

    def test_a_setup_that_runs_out_of_time_ends_with_everything_it_started(self):
        self.assert_setup_leaves_nothing('timeout', 'sleep 60 & echo $! > "%s"; wait', 1)

    def test_a_setup_ended_by_a_signal_ends_with_everything_it_started(self):
        self.assert_setup_leaves_nothing('signal-9', 'sleep 60 & echo $! > "%s"; kill -9 $$', 30)

    def assert_setup_leaves_nothing(self, result, script, timeout):
        marker, pid = self.root / 'marker', self.root / 'pid'
        self.assertEqual(result, store.run_setup_once(marker, 'stamp', ['bash', '-c', script % pid], self.root, 'setup', timeout))
        self.assertFalse(marker.exists())
        child = Path('/proc') / pid.read_text().strip() / 'stat'
        for _ in range(50):
            try:
                if child.read_text().rpartition(')')[2].split()[0] == 'Z':
                    break
            except (FileNotFoundError, ProcessLookupError):
                break
            time.sleep(0.05)
        else:
            self.fail('the program the setup started is still running')

    def test_the_setup_scripts_share_one_time_limit(self):
        proton = self.root / 'proton'
        proton.write_text('')
        for name in ('one.bat', 'two.bat', 'three.bat'):
            (self.folder / name).write_text('')
        runs = [{'exe': name} for name in ('one.bat', 'two.bat', 'three.bat')]
        clock, given = [100.0], []

        def run(command, _cwd, _output, timeout):
            given.append(timeout)
            clock[0] += min(timeout, 200.0)
            if timeout < 200.0:
                raise subprocess.TimeoutExpired(command, timeout)
            return 0

        def launch():
            with patch.object(store, 'run_in_group', run), patch.object(store.time, 'monotonic', lambda: clock[0]):
                return store.ubisoft_setup_scripts(self.folder, self.sidecar, runs, str(self.compat_data), str(proton), 'en-US')
        self.assertEqual((['ok', 'timeout', 'timeout'], [300.0, 100.0]), (launch(), given))
        self.assertEqual(['done', 'ok', 'timeout'], launch())
        self.assertEqual(['done', 'done', 'ok'], launch())

    def test_a_setup_script_that_never_ends_does_not_hold_back_the_others(self):
        proton = self.root / 'proton'
        proton.write_text('')
        for name in ('stuck.bat', 'quick.bat'):
            (self.folder / name).write_text('')
        runs = [{'exe': 'stuck.bat'}, {'exe': 'quick.bat'}]
        clock = [100.0]

        def run(command, _cwd, _output, timeout):
            if 'stuck.bat' in command:
                clock[0] += timeout
                raise subprocess.TimeoutExpired(command, timeout)
            return 0

        def launch():
            with patch.object(store, 'run_in_group', run), patch.object(store.time, 'monotonic', lambda: clock[0]):
                return store.ubisoft_setup_scripts(self.folder, self.sidecar, runs, str(self.compat_data), str(proton), 'en-US')
        self.assertEqual(['timeout', 'timeout'], launch())
        self.assertEqual(['timeout', 'ok'], launch())
        self.assertEqual(['timeout', 'done'], launch())
        self.assertEqual(['done', 'done'], launch())

    def test_a_setup_script_that_ran_out_of_time_once_is_tried_again(self):
        proton = self.root / 'proton'
        proton.write_text('')
        (self.folder / 'slow.bat').write_text('')
        replies = [subprocess.TimeoutExpired('slow', 300), 0]

        def launch():
            with patch.object(store, 'run_in_group', side_effect=replies[:1]):
                replies.pop(0)
                return store.ubisoft_setup_scripts(self.folder, self.sidecar, [{'exe': 'slow.bat'}], str(self.compat_data), str(proton), 'en-US')
        self.assertEqual(['timeout'], launch())
        self.assertEqual(['ok'], launch())

    def test_an_interrupted_setup_for_another_choice_forgets_the_finished_one(self):
        marker = self.root / 'marker'
        with patch.object(store, 'run_in_group', side_effect=[0, -15, 0]):
            self.assertEqual('ok', store.run_setup_once(marker, 'first', ['x'], self.root, 'setup', 5))
            self.assertEqual('signal-15', store.run_setup_once(marker, 'second', ['x'], self.root, 'setup', 5))
            self.assertEqual('ok', store.run_setup_once(marker, 'first', ['x'], self.root, 'setup', 5))

    def test_a_launch_runs_the_setup_scripts_after_the_registry_is_written(self):
        self.runtime()
        script = self.folder / 'setup.bat'
        script.write_text('')
        proton = self.root / 'proton'
        proton.write_text('')
        seen = []

        def run(*_args):
            seen.append('"Language"="EN"' in (self.compat_data / 'pfx/system.reg').read_text())
            return 0

        answer = dict(self.answer(), language='en-US', installRuns=[{'exe': '$INSTALL_DIR/setup.bat', 'arguments': ''}], registry=[
            {'key': 'HKEY_LOCAL_MACHINE\\SOFTWARE\\Ubisoft\\Game\\Language', 'values': [{'name': 'FR', 'value': 'fr-FR'}, {'name': 'EN', 'value': 'en-US'}]}])
        def prepare(idle, settled=True):
            with patch.object(store, 'run_in_group', run), patch.object(store, 'wait_for_server', return_value=idle):
                return store.prepare_ubisoft(self.folder, self.sidecar, str(self.compat_data), str(self.root / 'launch'), str(proton),
                                             ask_app=lambda *_a, **_k: answer, settled=settled)
        self.assertEqual(('runtime present, server-running, 0 manifest value(s), session ready', []), (prepare(False), seen))
        machine = self.compat_data / 'pfx/system.reg'
        machine.rename(self.root / 'system.reg')
        self.assertNotIn('setup', prepare(True))
        self.assertEqual([], seen)
        (self.root / 'system.reg').rename(machine)
        self.assertNotIn('setup', prepare(True, settled=False))
        self.assertEqual([], seen)
        self.assertEqual('runtime present, registered 109, 2 manifest value(s), setup ok, session ready', prepare(True))
        self.assertEqual([True], seen)

    def test_an_extracted_runtime_is_not_extracted_again(self):
        self.runtime()
        with patch.object(store.subprocess, 'run') as run:
            self.assertEqual('present', store.install_runtime(str(self.compat_data)))
        run.assert_not_called()

    def test_the_runtime_comes_from_the_installer_through_7z(self):
        installer = self.root / 'UbisoftConnectInstaller.exe'

        def run(command, **_kwargs):
            self.assertEqual(['7z', 'e', '-y'], command[:3])
            self.assertEqual(str(installer), command[4])
            out = Path(command[3][2:])
            for name in command[5:]:
                (out / name).write_bytes(b'MZ')

        (self.root / 'cache').mkdir()
        with patch.object(store, 'fetch_installer', return_value=installer), patch.object(store.subprocess, 'run', side_effect=run):
            self.assertEqual('installed', store.install_runtime(str(self.compat_data)))
        self.assertTrue(store.ubisoft_runtime_ready(str(self.compat_data)))

    def test_a_launch_registers_the_game_and_writes_the_session_for_the_service(self):
        self.runtime()
        result = self.prepare(self.answer)
        self.assertEqual('runtime present, registered 109, 0 manifest value(s), session ready', result)
        reg = (self.compat_data / 'pfx/system.reg').read_text()
        for view in ('[Software\\\\Ubisoft\\\\Launcher]', '[Software\\\\Wow6432Node\\\\Ubisoft\\\\Launcher]'):
            self.assertIn(view, reg)
        self.assertIn('[Software\\\\Wow6432Node\\\\Ubisoft\\\\Launcher\\\\Installs\\\\109]', reg)
        self.assertIn('"InstallDir"="C:\\\\Program Files (x86)\\\\Ubisoft\\\\Ubisoft Game Launcher\\\\"', reg)
        for view in (
            '[Software\\\\Microsoft\\\\Windows\\\\CurrentVersion\\\\Uninstall\\\\Uplay]',
            '[Software\\\\Wow6432Node\\\\Microsoft\\\\Windows\\\\CurrentVersion\\\\Uninstall\\\\Uplay]',
        ):
            self.assertIn(view, reg)
        self.assertIn('"DisplayName"="Ubisoft Connect"', reg)
        self.assertIn('"DisplayVersion"="160.0"', reg)
        self.assertIn('"InstallLocation"="C:\\\\Program Files (x86)\\\\Ubisoft\\\\Ubisoft Game Launcher\\\\"', reg)
        self.assertIn('"UninstallString"="C:\\\\Program Files (x86)\\\\Ubisoft\\\\Ubisoft Game Launcher\\\\Uninstall.exe"', reg)
        launch = json.loads((self.folder / store.UBISOFT_LAUNCH).read_text())
        self.assertEqual(109, launch['productId'])
        self.assertEqual('PC', launch['ticket'])
        self.assertEqual([82, 109], launch['owned'])
        self.assertEqual(store.windows_path(str(self.folder / 'system/SplinterCell.exe')), launch['exe'])
        self.assertEqual('C:/users/steamuser/Saved Games/Ubisoft/u1/109/', launch['saves'])
        self.assertTrue((self.compat_data / 'pfx/drive_c/users/steamuser/Saved Games/Ubisoft/u1/109').is_dir())

    def test_the_launch_file_keeps_each_products_cd_key(self):
        self.runtime()
        products = [{'id': 109, 'type': 0, 'cdKey': 'GAME-KEY'}, {'id': 82, 'type': 1}]
        self.prepare(lambda *_a, **_k: dict(self.answer(), products=products))
        launch = json.loads((self.folder / store.UBISOFT_LAUNCH).read_text())
        self.assertEqual(products, launch['products'])

    def test_a_bionic_launch_names_the_android_files(self):
        self.runtime()
        tool = self.root / 'DroidDeck-Bionic-12.8-r41-Proton'
        (tool / 'bionic').mkdir(parents=True)
        (tool / 'bionic/launch.sh').write_text('')
        proton = Path(__file__).resolve().parents[1] / 'bionic-runtime/tool/proton'
        (tool / 'proton').write_bytes(proton.read_bytes())
        (tool / 'proton').chmod(0o755)
        env = {'DD_STORE_PROTON': str(tool / 'proton'), 'DDNATV_ROOT': '/data/user/0/app/files/linuxfs',
               'DDNATV_BINDS': '/storage/emulated/0/T:%s' % self.root}
        with patch.dict(os.environ, env):
            self.prepare(self.answer)
        launch = json.loads((self.folder / store.UBISOFT_LAUNCH).read_text())
        self.assertEqual('Z:\\storage\\emulated\\0\\T\\Games\\Stores\\Ubisoft\\Splinter Cell\\system\\SplinterCell.exe', launch['exe'])
        for key in ('bridge', 'log'):
            self.assertTrue(launch[key].startswith('Z:\\storage\\emulated\\0\\T\\cache\\'), launch[key])

    def test_without_a_session_the_launch_file_is_removed_and_the_game_starts_as_is(self):
        self.runtime()
        (self.folder / store.UBISOFT_LAUNCH).write_text('{}')
        result = self.prepare(lambda *_a, **_k: {'ok': False, 'reason': 'signed-out'})
        self.assertEqual('runtime present, registered 109, session signed-out', result)
        self.assertFalse((self.folder / store.UBISOFT_LAUNCH).exists())

    def test_a_game_without_a_product_is_left_alone(self):
        self.sidecar['extra'] = {}
        self.assertEqual('no-product', self.prepare(self.answer))

    def test_the_manifest_registry_lands_in_both_views_with_the_install_folder_and_language(self):
        self.runtime()
        registry = [{'key': r'HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Launcher\Installs\109\Language',
                     'values': [{'name': 'French', 'value': 'fr-FR'}, {'name': 'English', 'value': 'en-US'}]},
                    {'key': r'HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Splinter Cell\GamePath', 'values': [{'name': '$INSTALL_DIR', 'value': ''}]}]
        answer = dict(self.answer(), registry=registry, language='en-US')
        result = self.prepare(lambda *_a, **_k: answer)
        self.assertEqual('runtime present, registered 109, 4 manifest value(s), session ready', result)
        reg = (self.compat_data / 'pfx/system.reg').read_text()
        self.assertIn(r'[SOFTWARE\\Wow6432Node\\Ubisoft\\Launcher\\Installs\\109]', reg)
        self.assertIn(r'[SOFTWARE\\Ubisoft\\Launcher\\Installs\\109]', reg)
        self.assertIn('"Language"="English"', reg)
        folder = store.windows_path(str(self.folder)).replace('\\', '\\\\')
        self.assertIn('"GamePath"="%s\\\\"' % folder, reg)

    def test_manifest_registry_expands_install_dir_with_trailing_separator_or_subpath(self):
        self.runtime()
        registry = [
            {'key': r"HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Assassin's Creed\InstallDir",
             'values': [{'name': '$INSTALL_DIR\\', 'value': ''}]},
            {'key': r"HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Assassin's Creed\GameUpdate\installdir",
             'values': [{'name': '$INSTALL_DIR/', 'value': ''}]},
            {'key': r"HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Assassin's Creed\ExePath",
             'values': [{'name': r'$INSTALL_DIR\AssassinsCreed_Dx10.exe', 'value': ''}]},
            {'key': r"HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Assassin's Creed\DataPath",
             'values': [{'name': '$INSTALL_DIR/fr', 'value': 'fr-FR'}, {'name': '$INSTALL_DIR/en', 'value': 'en-US'}]},
        ]
        answer = dict(self.answer(), registry=registry, language='en-US')
        result = self.prepare(lambda *_a, **_k: answer)
        self.assertEqual('runtime present, registered 109, 8 manifest value(s), session ready', result)
        reg = (self.compat_data / 'pfx/system.reg').read_text()
        folder = store.windows_path(str(self.folder)).replace('\\', '\\\\')
        self.assertIn('"InstallDir"="%s\\\\"' % folder, reg)
        self.assertIn('"installdir"="%s\\\\"' % folder, reg)
        self.assertIn('"ExePath"="%s\\\\AssassinsCreed_Dx10.exe"' % folder, reg)
        self.assertIn('"DataPath"="%s\\\\en"' % folder, reg)
        self.assertNotIn('$INSTALL_DIR', reg)

    def test_the_manifest_registry_writes_the_data_for_the_language_and_never_its_tag(self):
        self.runtime()
        languages = [{'name': '1036', 'value': 'fr-FR'}, {'name': '9', 'value': 'en-US'}, {'name': '7', 'value': 'de-DE'}]
        registry = [
            {'key': r'HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Game\Product_Language', 'values': languages},
            {'key': r'HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Game\LanguageId', 'number': True, 'values': languages},
            {'key': r'HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Game\Broken', 'number': True, 'values': [{'name': 'x', 'value': ''}]},
        ]
        for language, text, number in (('en-US', '9', 9), ('fr-CA', '1036', 1036), ('ja-JP', '1036', 1036)):
            self.prepare(lambda *_a, **_k: dict(self.answer(), registry=registry, language=language))
            reg = (self.compat_data / 'pfx/system.reg').read_text()
            last = reg[reg.rindex('"Product_Language"='):]
            self.assertTrue(last.startswith('"Product_Language"="%s"\n' % text), last)
            self.assertIn('"LanguageId"=dword:%08x\n' % number, last)
        self.assertNotIn('"Broken"', reg)

    def test_a_corrected_manifest_value_replaces_the_one_an_earlier_launch_wrote(self):
        self.runtime()
        reg = self.compat_data / 'pfx/system.reg'
        key = r'[SOFTWARE\\Ubisoft\\Game]'
        store.set_value(reg, key, 'Product_Language', 'en-US')
        registry = [{'key': r'HKEY_LOCAL_MACHINE\SOFTWARE\Ubisoft\Game\Product_Language', 'values': [{'name': '9', 'value': 'en-US'}]}]
        answer = dict(self.answer(), registry=registry, language='en-US')
        self.prepare(lambda *_a, **_k: answer)
        once = reg.read_text()
        self.assertGreater(once.rindex('"Product_Language"="9"'), once.rindex('"Product_Language"="en-US"'))
        self.prepare(lambda *_a, **_k: answer)
        self.assertEqual(once.count('"Product_Language"="9"'), reg.read_text().count('"Product_Language"="9"'))


class BattleNetLaunchOptions(unittest.TestCase):
    TOKEN = '01' * 120

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.compat_data = self.root / 'compatdata/3000000001'
        (self.compat_data / 'pfx/drive_c/users/steamuser').mkdir(parents=True)
        (self.compat_data / 'pfx/drive_c/users/Public').mkdir(parents=True)
        (self.compat_data / 'pfx/user.reg').write_text('WINE REGISTRY Version 2\n')
        self.folder = self.root / 'Games/Battle.net/StarCraft'
        (self.folder / 'x86_64').mkdir(parents=True)
        self.sidecar = {'store': 'battlenet', 'id': 's1', 'exe': 'x86_64/StarCraft.exe', 'extra': {'locale': 'deDE'}}
        patcher = patch.object(store, 'wait_for_server', return_value=True)
        patcher.start()
        self.addCleanup(patcher.stop)

    def tearDown(self):
        self.tmp.cleanup()

    def prepare(self, answer):
        asked = []

        def ask_app(channel, request, timeout):
            asked.append(request)
            return answer
        state = store.prepare_battlenet(self.folder, self.sidecar, str(self.compat_data), str(self.root / 'launch'), '/proton', ask_app=ask_app)
        return state, asked

    VALUES = [['ACCOUNT', 'hex', '02' * 40], ['ACCOUNT_TS', 'sz', '1797000000'], ['CONNECTION_STRING', 'sz', ''],
              ['LOCALE', 'sz', 'deDE'], ['REGION', 'sz', 'EU'], ['WEB_TOKEN', 'hex', TOKEN]]

    def test_the_launch_options_go_into_the_games_prefix(self):
        state, asked = self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES,
                                     'keys': [{'code': 'BNA', 'values': [['REGION', 'sz', 'EU']]}]})
        self.assertEqual('launch options for S1 written (6 values, 2 keys)', state)
        self.assertEqual({'op': 'battlenet-launch', 'store': 'battlenet', 'id': 's1', 'user': 'steamuser', 'locale': 'deDE'}, asked[0])
        reg = (self.compat_data / 'pfx/user.reg').read_text()
        self.assertIn(r'[Software\\Blizzard Entertainment\\Battle.net\\Launch Options\\S1]', reg)
        self.assertIn('"REGION"="EU"', reg)
        self.assertIn('"LOCALE"="deDE"', reg)
        self.assertIn('"CONNECTION_STRING"=""', reg)
        self.assertIn('"ACCOUNT"=hex:' + ','.join(['02'] * 40), reg)
        self.assertIn('"WEB_TOKEN"=hex:' + ','.join(['01'] * 120), reg)
        self.assertIn(r'[Software\\Blizzard Entertainment\\Battle.net\\Launch Options\\BNA]', reg)

    def test_a_damaged_registry_is_replaced_before_the_sign_in_is_written(self):
        pfx, good = self.compat_data / 'pfx', 'WINE REGISTRY Version 2\n\n[Game settings]\n'
        for name in ('system.reg', 'userdef.reg', 'user.reg'):
            (pfx / name).write_text(good)
        folder = game(self.root, 'battlenet', 's1')
        env = {'HOME': str(self.root), 'STEAM_COMPAT_DATA_PATH': str(self.compat_data), 'DD_STORE_PROTON': '/proton',
               'DD_LAUNCH_DIR': str(self.root / 'launch'), 'DD_WINE_SERVER_BASE': str(self.root / 'wine')}
        seen = []

        def prepare(*_):
            seen.append((pfx / 'user.reg').read_text())
            return 'ready'
        with patch.dict(os.environ, env, clear=True):
            store.game_env_module()['guard_registry'](str(self.compat_data), '/proton', dict(env), keep=True)
            (pfx / 'user.reg').write_text(good + '"cut')
            with patch.object(store, 'find_store_game', return_value=(folder, dict(self.sidecar))), \
                    patch.object(store, 'prepare_battlenet', prepare), patch.object(store, 'cloud_on', return_value=False), \
                    contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(0, store.main(['/game.exe']))
        self.assertEqual([good], seen)

    def test_the_registry_check_uses_the_proton_that_runs_the_game(self):
        folder = game(self.root, 'battlenet', 's1')
        for run, wanted in (('', '/store/proton'), ('/x86/proton', '/x86/proton')):
            env = {'HOME': str(self.root), 'STEAM_COMPAT_DATA_PATH': str(self.compat_data), 'DD_STORE_PROTON': '/store/proton',
                   'DD_RUN_PROTON': run, 'DD_LAUNCH_DIR': str(self.root / 'launch')}
            with self.subTest(run=run), patch.dict(os.environ, env, clear=True), \
                    patch.object(store, 'check_registry') as check, \
                    patch.object(store, 'find_store_game', return_value=(folder, dict(self.sidecar))), \
                    patch.object(store, 'prepare_battlenet', return_value='ready'), patch.object(store, 'cloud_on', return_value=False), \
                    contextlib.redirect_stderr(io.StringIO()):
                store.main(['/game.exe'])
                check.assert_called_once_with(str(self.compat_data), wanted)

    def test_every_key_is_published_in_one_replacement_and_an_unchanged_launch_adds_nothing(self):
        answer = {'ok': True, 'code': 'S1', 'values': self.VALUES, 'keys': [{'code': 'BNA', 'values': [['REGION', 'sz', 'EU']]}]}
        reg = self.compat_data / 'pfx/user.reg'
        real = os.replace
        replaced = []

        def spy(src, dst):
            replaced.append(str(dst))
            return real(src, dst)
        with patch.object(store.os, 'replace', spy):
            self.prepare(answer)
            self.assertEqual([str(reg)], replaced)
            first = reg.read_text()
            self.prepare(answer)
            self.assertEqual(1, len(replaced))
        self.assertEqual(first, reg.read_text())

    def test_a_failed_write_leaves_the_registry_as_it_was(self):
        reg = self.compat_data / 'pfx/user.reg'
        before = reg.read_text()
        with patch.object(store.os, 'replace', side_effect=OSError('disk full')):
            with self.assertRaises(OSError):
                self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        self.assertEqual(before, reg.read_text())
        self.assertEqual([], [p.name for p in reg.parent.iterdir() if p.name.endswith('.droiddeck-tmp')])

    def test_a_signed_out_launch_does_not_keep_the_last_accounts_token(self):
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES, 'keys': [{'code': 'BNA', 'values': [['REGION', 'sz', 'EU']]}]})
        reg = self.compat_data / 'pfx/user.reg'
        reg.write_text(reg.read_text() + '\n[Software\\\\Other] 1\n"Keep"="me"\n')
        state, _ = self.prepare({'ok': False, 'reason': 'signed-out'})
        self.assertEqual('sign-in signed-out (earlier launch options cleared)', state)
        text = reg.read_text()
        self.assertNotIn('Launch Options', text)
        self.assertNotIn('WEB_TOKEN', text)
        self.assertIn('"Keep"="me"', text)

    def test_a_launch_whose_old_token_cannot_be_cleared_does_not_start(self):
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        with patch.object(store, 'clear_launch_options', side_effect=OSError('read-only')):
            state, _ = self.prepare({'ok': False, 'reason': 'signed-out'})
        self.assertTrue(state.startswith(store.STALE_TOKEN))
        with patch.object(store, 'find_store_game', return_value=(self.folder, {'store': 'battlenet', 'id': 'S1'})), \
                patch.object(store, 'prepare_battlenet', return_value=state), \
                patch.dict(os.environ, {'STEAM_COMPAT_DATA_PATH': str(self.compat_data)}):
            self.assertEqual(store.RAN_FAILED, store.main([str(self.folder / 'x.bat')]))

    def test_malformed_extra_keys_are_refused_whole(self):
        for keys in ('BNA', ['BNA'], [{'code': 'BNA', 'values': [['REGION', 'sz', 'EU']]}, 'junk']):
            state, _ = self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES, 'keys': keys})
            self.assertTrue(state.startswith('answer-unusable'), state)
        self.assertNotIn('Launch Options', (self.compat_data / 'pfx/user.reg').read_text())

    def test_no_launch_channel_is_found_before_a_prefix_is_made(self):
        shutil.rmtree(self.compat_data / 'pfx')
        with patch.object(store, 'create_prefix') as create:
            state = store.prepare_battlenet(self.folder, self.sidecar, str(self.compat_data), '', '/proton')
        self.assertEqual('no-channel', state)
        create.assert_not_called()

    def test_a_refused_sign_in_leaves_the_prefix_alone(self):
        state, _ = self.prepare({'ok': False, 'reason': 'signed-out'})
        self.assertEqual('sign-in signed-out (earlier launch options cleared)', state)
        self.assertNotIn('Launch Options', (self.compat_data / 'pfx/user.reg').read_text())

    def test_an_unusable_answer_is_not_written(self):
        for answer in ({'ok': True, 'code': 'S1"]', 'values': self.VALUES},
                       {'ok': True, 'code': 'S1', 'values': [['WEB_TOKEN', 'hex', 'zz']]},
                       {'ok': True, 'code': 'S1', 'values': [['LOCALE', 'sz', 'a"\nb']]},
                       {'ok': True, 'code': 'S1', 'values': [['bad name', 'sz', 'x']]},
                       {'ok': True, 'code': 'S1', 'values': []},
                       {'ok': True, 'code': 'S1', 'values': self.VALUES, 'keys': [{'code': 'B"NA', 'values': self.VALUES}]}):
            state, _ = self.prepare(answer)
            self.assertTrue(state.startswith('answer-unusable'), state)
        self.assertNotIn('Launch Options', (self.compat_data / 'pfx/user.reg').read_text())

    def test_no_answer_or_an_unusable_one_never_leaves_the_last_accounts_options(self):
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        reg = self.compat_data / 'pfx/user.reg'
        self.assertIn('Launch Options', reg.read_text())
        state, _ = self.prepare({'ok': True, 'code': 'S1', 'values': []})
        self.assertTrue(state.startswith('answer-unusable'), state)
        self.assertNotIn('Launch Options', reg.read_text())
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        with patch.object(store, 'clear_launch_options', side_effect=OSError('read-only')):
            for answer in ({'ok': True, 'code': 'S1', 'values': []}, {'ok': False, 'reason': 'refused'}):
                state, _ = self.prepare(answer)
                self.assertTrue(state.startswith(store.STALE_TOKEN), state)

    def test_a_launch_with_no_channel_does_not_keep_the_last_accounts_options(self):
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        reg = self.compat_data / 'pfx/user.reg'
        self.assertIn('Launch Options', reg.read_text())
        state = store.prepare_battlenet(self.folder, self.sidecar, str(self.compat_data), '', '/proton')
        self.assertTrue(state.startswith('no-channel'), state)
        self.assertNotIn('Launch Options', reg.read_text())
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        with patch.object(store, 'clear_launch_options', side_effect=OSError('read-only')):
            state = store.prepare_battlenet(self.folder, self.sidecar, str(self.compat_data), '', '/proton')
        self.assertTrue(state.startswith(store.STALE_TOKEN), state)

    def test_an_answer_that_is_not_an_object_clears_the_options_instead_of_raising(self):
        self.prepare({'ok': True, 'code': 'S1', 'values': self.VALUES})
        reg = self.compat_data / 'pfx/user.reg'
        for answer in ([1, 2], 'yes', 7):
            state, _ = self.prepare(answer)
            self.assertTrue(state.startswith('sign-in unusable-answer'), state)
            self.assertNotIn('Launch Options', reg.read_text())

    def test_the_prefix_user_is_the_one_wine_reports(self):
        self.assertEqual('steamuser', store.prefix_user(str(self.compat_data)))
        other = self.root / 'other'
        (other / 'pfx/drive_c/users/kurt').mkdir(parents=True)
        self.assertEqual('kurt', store.prefix_user(str(other)))
