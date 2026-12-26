from pathlib import Path
import contextlib
import io
import json
import os
import runpy
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-steam-share'
SHARE = runpy.run_path(str(SCRIPT))

CONFIG = ('"InstallConfigStore"\n{\n\t"Software"\n\t{\n\t\t"Valve"\n\t\t{\n\t\t\t"Steam"\n\t\t\t{\n'
          '\t\t\t\t"CompatToolMapping"\n\t\t\t\t{\n%s\t\t\t\t}\n\t\t\t}\n\t\t}\n\t}\n}\n')


def mapping(**tools):
    return ''.join('\t\t\t\t\t"%s"\n\t\t\t\t\t{\n\t\t\t\t\t\t"name"\t\t"%s"\n\t\t\t\t\t\t"config"\t\t""\n'
                   '\t\t\t\t\t\t"priority"\t\t"250"\n\t\t\t\t\t}\n' % (app.lstrip('_'), name)
                   for app, name in tools.items())


def manifest(app, folder, updated=100, flags=4):
    return ('"AppState"\n{\n\t"appid"\t\t"%s"\n\t"name"\t\t"%s"\n\t"StateFlags"\t\t"%d"\n'
            '\t"installdir"\t\t"%s"\n\t"LastUpdated"\t\t"%d"\n}\n' % (app, folder, flags, folder, updated))


class SteamShareTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        home = Path(self.temp.name)
        self.arm = home / 'arm/Steam'
        self.x64 = home / 'x64/Steam'
        self.card = home / 'card'
        self.shared = home / 'x64/shared'
        for root, tool in ((self.arm, 'droiddeck-proton-arm64'), (self.x64, 'droiddeck-proton-a64')):
            (root / 'steamapps/common').mkdir(parents=True)
            (root / 'config').mkdir()
            (root / 'compatibilitytools.d/proton').mkdir(parents=True)
            (root / 'compatibilitytools.d/proton/compatibilitytool.vdf').write_text(
                '"compatibilitytools"\n{\n\t"compat_tools"\n\t{\n\t\t"%s"\n\t\t{\n\t\t}\n\t}\n}\n' % tool)
        (self.arm / 'config/config.vdf').write_text(CONFIG % mapping(_0='droiddeck-proton-arm64', _413150='droiddeck-fex'))
        (self.x64 / 'config/config.vdf').write_text(CONFIG % '')
        self.install(self.arm, '413150', 'Stardew Valley')
        self.install(self.arm, '13210', 'Unreal Tournament 3')
        self.install(self.arm, '1493710', 'Proton - Experimental')

    def install(self, root, app, folder, updated=100):
        (root / 'steamapps/common' / folder).mkdir(parents=True, exist_ok=True)
        (root / 'steamapps/common' / folder / 'game.bin').write_text('x')
        (root / ('steamapps/appmanifest_%s.acf' % app)).write_text(manifest(app, folder, updated))

    def run_share(self, here):
        with contextlib.redirect_stdout(io.StringIO()):
            return SHARE['main']([here, str(self.arm), str(self.x64), str(self.card), str(self.shared)])

    def view(self, *parts):
        return self.shared.joinpath('arm64', 'steamapps', *parts)

    def test_x64_client_sees_arm64_games_in_place(self):
        self.assertEqual(self.run_share('x86-64'), 0)
        self.assertEqual(os.readlink(self.view('common/Stardew Valley')), str(self.arm / 'steamapps/common/Stardew Valley'))
        self.assertTrue(self.view('appmanifest_413150.acf').is_file())
        self.assertTrue(self.view('appmanifest_13210.acf').is_file())
        self.assertFalse(self.view('appmanifest_1493710.acf').exists())
        folders = (self.x64 / 'steamapps/libraryfolders.vdf').read_text()
        self.assertIn(str(self.shared / 'arm64'), folders)
        self.assertIn('ARM64 client games', folders)

    def test_tools_follow_the_other_client(self):
        self.run_share('x86-64')
        tools = SHARE['entries']((self.x64 / 'config/config.vdf').read_text())
        self.assertEqual(tools['413150'], 'droiddeck-direct')
        self.assertEqual(tools['13210'], 'droiddeck-proton-a64')

    def test_a_proton_pick_stays_when_the_other_client_uses_another_proton(self):
        (self.x64 / 'config/config.vdf').write_text(CONFIG % mapping(_13210='droiddeck-proton-11-a64'))
        self.run_share('x86-64')
        self.assertEqual(SHARE['entries']((self.x64 / 'config/config.vdf').read_text())['13210'], 'droiddeck-proton-11-a64')

    def test_an_automatic_proton_gives_way_to_the_installed_linux_build(self):
        self.install(self.x64, '550', 'Left 4 Dead 2')
        (self.x64 / 'config/config.vdf').write_text(CONFIG % mapping(_550='droiddeck-direct'))
        (self.arm / 'config/config.vdf').write_text(CONFIG % mapping(_0='droiddeck-proton-arm64', _550='droiddeck-proton-arm64'))
        self.run_share('arm64')
        self.assertEqual(SHARE['entries']((self.arm / 'config/config.vdf').read_text())['550'], 'droiddeck-fex')

    def test_an_x64_proton_pick_reaches_the_arm64_client(self):
        self.install(self.x64, '550', 'Left 4 Dead 2')
        (self.x64 / 'config/config.vdf').write_text(CONFIG % mapping(_550='droiddeck-proton-a64'))
        self.run_share('arm64')
        self.assertEqual(SHARE['entries']((self.arm / 'config/config.vdf').read_text())['550'], 'droiddeck-proton-arm64')

    def test_a_tool_the_user_chose_is_kept(self):
        (self.x64 / 'config/config.vdf').write_text(CONFIG % mapping(_13210='my-proton'))
        self.run_share('x86-64')
        self.assertEqual(SHARE['entries']((self.x64 / 'config/config.vdf').read_text())['13210'], 'my-proton')

    def test_a_macos_build_is_not_offered_to_the_x64_client(self):
        for picks in ({'_0': 'droiddeck-proton-arm64', '_413150': 'machlator'},
                      {'_0': 'machlator', '_13210': 'droiddeck-proton-arm64'}):
            with self.subTest(picks=picks):
                (self.arm / 'config/config.vdf').write_text(CONFIG % mapping(**picks))
                self.assertEqual(self.run_share('x86-64'), 0)
                self.assertFalse(self.view('appmanifest_413150.acf').exists())
                self.assertFalse(os.path.lexists(self.view('common/Stardew Valley')))
                self.assertTrue(self.view('appmanifest_13210.acf').is_file())

    def test_switching_to_a_macos_build_takes_the_game_out_of_the_view(self):
        self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_413150.acf').is_file())
        source = self.arm / 'steamapps/appmanifest_413150.acf'
        before = source.read_text()
        self.view('appmanifest_413150.acf').write_text(manifest('413150', 'Stardew Valley', 200, 1062))
        (self.arm / 'config/config.vdf').write_text(CONFIG % mapping(_0='droiddeck-proton-arm64', _413150='machlator'))
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertFalse(os.path.lexists(self.view('common/Stardew Valley')))
        self.assertEqual(source.read_text(), before)
        self.assertTrue((self.arm / 'steamapps/common/Stardew Valley/game.bin').is_file())
        (self.arm / 'config/config.vdf').write_text(CONFIG % mapping(_0='droiddeck-proton-arm64', _413150='droiddeck-fex'))
        self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_413150.acf').is_file())

    def pick_stardew(self, tool):
        (self.arm / 'config/config.vdf').write_text(CONFIG % mapping(_0='droiddeck-proton-arm64', _413150=tool))

    def test_a_finished_update_is_handed_back_before_a_macos_build_leaves(self):
        self.run_share('x86-64')
        for stamp, flags in ((200, 4), (300, 6)):
            with self.subTest(flags=flags):
                self.pick_stardew('droiddeck-fex')
                self.run_share('x86-64')
                updated = manifest('413150', 'Stardew Valley', stamp, flags)
                self.view('appmanifest_413150.acf').write_text(updated)
                self.pick_stardew('machlator')
                self.run_share('x86-64')
                self.assertEqual((self.arm / 'steamapps/appmanifest_413150.acf').read_text(), updated)
                self.assertFalse(self.view('appmanifest_413150.acf').exists())

    def test_a_macos_build_keeps_its_record_when_its_folder_is_empty(self):
        self.run_share('x86-64')
        self.view('appmanifest_413150.acf').unlink()
        (self.arm / 'steamapps/common/Stardew Valley/game.bin').unlink()
        self.pick_stardew('machlator')
        self.run_share('x86-64')
        self.assertTrue((self.arm / 'steamapps/appmanifest_413150.acf').is_file())
        self.assertFalse(os.path.lexists(self.view('common/Stardew Valley')))

    def test_no_game_is_offered_while_the_tools_of_the_other_client_cannot_be_read(self):
        self.run_share('x86-64')
        config = self.arm / 'config/config.vdf'
        text = config.read_text()
        config.unlink()
        config.mkdir()
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertFalse(self.view('appmanifest_13210.acf').exists())
        self.assertTrue((self.arm / 'steamapps/common/Stardew Valley/game.bin').is_file())
        config.rmdir()
        config.parent.rmdir()
        config.parent.symlink_to(config.parent.name)
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        config.parent.unlink()
        config.parent.mkdir()
        config.write_text(text)
        self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_413150.acf').is_file())
        self.assertTrue(self.view('appmanifest_13210.acf').is_file())

    def test_a_macos_build_leaves_even_when_the_state_cannot_be_written(self):
        self.run_share('x86-64')
        self.pick_stardew('machlator')
        with mock.patch.dict(SHARE['sync'].__globals__, write=mock.Mock(side_effect=OSError('full'))):
            with self.assertRaises(OSError):
                self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertFalse(os.path.lexists(self.view('common/Stardew Valley')))

    def test_a_game_returns_after_a_run_that_could_not_be_noted(self):
        source = self.arm / 'steamapps/appmanifest_413150.acf'
        game = self.arm / 'steamapps/common/Stardew Valley/game.bin'
        for empty in (False, True):
            with self.subTest(empty=empty):
                self.pick_stardew('droiddeck-fex')
                self.run_share('x86-64')
                if empty:
                    game.unlink()
                self.pick_stardew('machlator')
                with mock.patch.dict(SHARE['sync'].__globals__, write=mock.Mock(side_effect=OSError('full'))):
                    with self.assertRaises(OSError):
                        self.run_share('x86-64')
                self.pick_stardew('droiddeck-fex')
                self.run_share('x86-64')
                self.assertTrue(source.is_file())
                self.assertTrue(self.view('appmanifest_413150.acf').is_file())
                updated = manifest('413150', 'Stardew Valley', SHARE['number'](source.read_text(), 'LastUpdated') + 50)
                self.view('appmanifest_413150.acf').write_text(updated)
                self.run_share('x86-64')
                self.assertEqual(source.read_text(), updated)
                self.assertFalse(list(self.view('').glob('withdrawn_*')))

    def test_an_uninstall_is_remembered_after_an_interrupted_return(self):
        real = os.unlink
        self.run_share('x86-64')
        self.pick_stardew('machlator')
        with mock.patch.dict(SHARE['sync'].__globals__, write=mock.Mock(side_effect=OSError('full'))):
            with self.assertRaises(OSError):
                self.run_share('x86-64')

        def cut(path, *rest, **named):
            if os.path.basename(path).startswith('withdrawn_'):
                raise KeyboardInterrupt
            return real(path, *rest, **named)

        self.pick_stardew('droiddeck-fex')
        with mock.patch('os.unlink', cut), self.assertRaises(KeyboardInterrupt):
            self.run_share('x86-64')
        if not self.view('appmanifest_413150.acf').exists():
            self.run_share('x86-64')
        self.view('appmanifest_413150.acf').unlink()
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertTrue((self.arm / 'steamapps/appmanifest_413150.acf').is_file())
        self.assertFalse(list(self.view('').glob('withdrawn_*')))

    def test_an_uninstall_is_remembered_when_the_return_could_not_be_noted(self):
        real = SHARE['write']
        for allowed in range(4):
            with self.subTest(allowed=allowed):
                self.pick_stardew('machlator')
                self.run_share('x86-64')
                self.pick_stardew('droiddeck-fex')
                self.install(self.arm, '413150', 'Stardew Valley', 200 + allowed)
                done = []

                def cut(path, text):
                    if len(done) == allowed:
                        raise OSError('full')
                    done.append(path)
                    real(path, text)

                with mock.patch.dict(SHARE['sync'].__globals__, write=cut), contextlib.suppress(OSError):
                    self.run_share('x86-64')
                manifest = self.view('appmanifest_413150.acf')
                if not manifest.exists():
                    self.run_share('x86-64')
                self.assertTrue(manifest.exists())
                manifest.unlink()
                self.run_share('x86-64')
                self.assertFalse(manifest.exists())
                self.assertFalse(list(self.view('').glob('offered_*')))

    def cut_offer(self):
        with mock.patch('os.replace', side_effect=self.stop_at_offer(os.replace)), self.assertRaises(KeyboardInterrupt):
            self.run_share('x86-64')
        self.assertTrue(self.view('offered_413150.acf').is_file())
        self.assertIn('413150', json.loads((self.view('').parent / SHARE['STATE']).read_text())['shared'])
        self.assertFalse(self.view('appmanifest_413150.acf').exists())

    def test_a_return_cut_short_before_it_shows_is_not_an_uninstall(self):
        self.cut_offer()
        self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_413150.acf').exists())
        self.assertFalse(list(self.view('').glob('offered_*')))

    def test_a_return_cut_short_twice_is_not_an_uninstall(self):
        self.cut_offer()
        with mock.patch.dict(SHARE['sync'].__globals__, record=mock.Mock(side_effect=OSError('full'))), \
                self.assertRaises(OSError):
            self.run_share('x86-64')
        self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_413150.acf').exists())
        self.assertTrue((self.arm / 'steamapps/appmanifest_413150.acf').is_file())
        self.assertFalse(list(self.view('').glob('offered_*')))

    @staticmethod
    def stop_at_offer(real):
        def cut(path, *rest, **named):
            if os.path.basename(path) == 'offered_413150.acf':
                raise KeyboardInterrupt
            return real(path, *rest, **named)
        return cut

    def test_an_update_that_cannot_go_back_keeps_its_game_and_lets_the_others_leave(self):
        real = SHARE['write']
        source = self.arm / 'steamapps/appmanifest_413150.acf'
        self.install(self.arm, '620', 'Portal 2')
        self.run_share('x86-64')
        self.view('appmanifest_413150.acf').write_text(manifest('413150', 'Stardew Valley', updated=900))
        (self.arm / 'config/config.vdf').write_text(
            CONFIG % mapping(_0='droiddeck-proton-arm64', _413150='machlator', _620='machlator'))

        def full(path, text):
            if path == str(source):
                raise OSError('full')
            real(path, text)

        with mock.patch.dict(SHARE['sync'].__globals__, write=full):
            self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_413150.acf').exists())
        self.assertTrue(self.view('common/Stardew Valley').is_symlink())
        self.assertFalse(self.view('appmanifest_620.acf').exists())
        self.run_share('x86-64')
        self.assertIn('"900"', source.read_text())
        self.assertFalse(self.view('appmanifest_413150.acf').exists())

    def test_an_uninstall_is_remembered_while_the_game_runs_as_a_macos_build(self):
        self.run_share('x86-64')
        self.view('appmanifest_413150.acf').unlink()
        self.pick_stardew('machlator')
        self.run_share('x86-64')
        self.run_share('x86-64')
        self.pick_stardew('droiddeck-fex')
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertTrue((self.arm / 'steamapps/appmanifest_413150.acf').is_file())

    def test_a_macos_build_leaves_safely_when_the_run_is_cut_short(self):
        real = os.unlink
        (self.arm / 'steamapps/compatdata/413150').mkdir(parents=True)
        source = self.arm / 'steamapps/appmanifest_413150.acf'
        for stop in range(1, 4):
            with self.subTest(stop=stop):
                moved = self.arm / 'steamapps/common/Moved'
                if moved.exists():
                    moved.rename(moved.with_name('Stardew Valley'))
                self.install(self.arm, '413150', 'Stardew Valley')
                self.pick_stardew('droiddeck-fex')
                self.run_share('x86-64')
                self.assertTrue(self.view('appmanifest_413150.acf').is_file())
                self.assertTrue(os.path.islink(self.view('compatdata/413150')))
                calls = []

                def cut(path, *rest, **named):
                    calls.append(path)
                    if len(calls) == stop:
                        raise KeyboardInterrupt
                    return real(path, *rest, **named)

                self.pick_stardew('machlator')
                with mock.patch('os.unlink', cut), self.assertRaises(KeyboardInterrupt):
                    self.run_share('x86-64')
                moved.with_name('Stardew Valley').rename(moved)
                source.write_text(manifest('413150', 'Moved'))
                self.run_share('x86-64')
                self.assertTrue(source.is_file())
                self.assertFalse(self.view('appmanifest_413150.acf').exists())
                for left in ('common/Stardew Valley', 'common/Moved', 'compatdata/413150'):
                    self.assertFalse(os.path.lexists(self.view(left)), left)
                self.assertFalse(list(self.view('').glob('withdrawn_*')))

    def test_own_install_wins(self):
        self.install(self.x64, '413150', 'Stardew Valley')
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertFalse(os.path.lexists(self.view('common/Stardew Valley')))

    def test_newer_update_goes_back_to_the_source(self):
        self.run_share('x86-64')
        self.view('appmanifest_413150.acf').write_text(manifest('413150', 'Stardew Valley', 200))
        self.run_share('x86-64')
        self.assertIn('"LastUpdated"\t\t"200"', (self.arm / 'steamapps/appmanifest_413150.acf').read_text())

    def test_uninstall_from_the_view_hides_until_reinstalled(self):
        self.run_share('x86-64')
        self.view('appmanifest_13210.acf').unlink()
        self.run_share('x86-64')
        self.assertFalse(os.path.lexists(self.view('common/Unreal Tournament 3')))
        self.assertTrue((self.arm / 'steamapps/common/Unreal Tournament 3/game.bin').is_file())
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_13210.acf').exists())
        self.install(self.arm, '13210', 'Unreal Tournament 3', 300)
        self.run_share('x86-64')
        self.assertTrue(self.view('appmanifest_13210.acf').is_file())

    def test_files_deleted_through_the_view_drop_the_source_manifest(self):
        self.run_share('x86-64')
        (self.arm / 'steamapps/common/Unreal Tournament 3/game.bin').unlink()
        self.view('appmanifest_13210.acf').unlink()
        self.run_share('x86-64')
        self.assertFalse((self.arm / 'steamapps/appmanifest_13210.acf').exists())

    def test_removed_source_leaves_the_view(self):
        self.run_share('x86-64')
        (self.arm / 'steamapps/appmanifest_413150.acf').unlink()
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())
        self.assertFalse(os.path.lexists(self.view('common/Stardew Valley')))
        state = json.loads((self.shared / 'arm64/.droiddeck-shared.json').read_text())
        self.assertNotIn('413150', state['shared'])

    def test_arm64_client_sees_x64_games(self):
        self.install(self.x64, '550', 'Left 4 Dead 2')
        (self.x64 / 'config/config.vdf').write_text(CONFIG % mapping(_550='droiddeck-direct'))
        self.run_share('arm64')
        self.assertTrue(self.shared.joinpath('x86-64/steamapps/appmanifest_550.acf').is_file())
        self.assertEqual(SHARE['entries']((self.arm / 'config/config.vdf').read_text())['550'], 'droiddeck-fex')
        self.assertIn('x86-64 client games', (self.arm / 'steamapps/libraryfolders.vdf').read_text())

    def test_an_empty_view_is_not_offered(self):
        self.run_share('x86-64')
        for app in ('413150', '13210', '1493710'):
            (self.arm / ('steamapps/appmanifest_%s.acf' % app)).unlink()
        self.run_share('x86-64')
        self.assertNotIn(str(self.shared / 'arm64'), (self.x64 / 'steamapps/libraryfolders.vdf').read_text())

    def test_unfinished_installs_are_not_shared(self):
        (self.arm / 'steamapps/appmanifest_413150.acf').write_text(manifest('413150', 'Stardew Valley', flags=1026))
        self.run_share('x86-64')
        self.assertFalse(self.view('appmanifest_413150.acf').exists())

    def test_bad_arguments(self):
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(SHARE['main'](['mips']), 2)


if __name__ == '__main__':
    unittest.main()
