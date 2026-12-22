import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'


def load(name):
    loader = importlib.machinery.SourceFileLoader(name, str(BIN / name))
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


shortcuts = load('droiddeck-steam-shortcuts')

APPID = 0x87654321
GUEST = os.path.join(tempfile.mkdtemp(prefix='droiddeck-shortcuts-'), 'Games/PC/Example')


def installed(*paths):
    """Creates the files the writer checks, so a Steam edit to one of them is kept."""
    for path in paths:
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        Path(path).touch()
    return paths[0]


class ShortcutsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.steam = self.root / 'Steam'
        self.config = self.steam / 'userdata/123/config'
        self.config.mkdir(parents=True)
        self.listing = self.root / 'added-games.json'

    def game(self, exe='Example.exe', seen=0, appid=APPID, name='Example'):
        path = installed(GUEST + '/' + exe)
        return dict(name=name, exe=path, folder=GUEST, dir=path.rsplit('/', 1)[0], appid=appid, seen=seen)

    def run_writer(self, *games, android_apps=None):
        self.listing.write_text(json.dumps(list(games)))
        subprocess.run(['python3', str(BIN / 'droiddeck-steam-shortcuts'), str(self.steam), str(self.listing)],
                       check=True, capture_output=True,
                       env={**os.environ, 'DD_ANDROID_APPS': str(android_apps or '')})
        return self.entries()

    def entries(self):
        data = shortcuts.parse((self.config / 'shortcuts.vdf').read_bytes())['shortcuts']
        return {value['appid'] & 0xFFFFFFFF: value for value in data.values()}

    def steam_edits(self, appid=APPID, **fields):
        path = self.config / 'shortcuts.vdf'
        data = shortcuts.parse(path.read_bytes())['shortcuts']
        for value in data.values():
            if value['appid'] & 0xFFFFFFFF == appid:
                value.update(fields)
        path.write_bytes(shortcuts.write({'shortcuts': data}))
        if fields.get('Exe'):
            target = Path(shortcuts.unquoted(fields['Exe']))
            target.parent.mkdir(parents=True, exist_ok=True)
            target.touch()

    def record(self):
        return json.loads((self.config / shortcuts.RECORD).read_text())

    def patched(self, **constants):
        for name, value in constants.items():
            old = getattr(shortcuts, name)
            setattr(shortcuts, name, value)
            self.addCleanup(setattr, shortcuts, name, old)

    def merge_target(self, exe, **edits):
        """Runs merge against a Steam-edited target, with the app's exe recorded as the base."""
        fresh = shortcuts.shortcut(self.game())
        current = dict(fresh, Exe=exe, **edits)
        state = {
            'app': {field: fresh[field] for field in shortcuts.FIELDS},
            'steam': {field: current.get(field, '') for field in ('AppName', 'Exe', 'StartDir', 'LaunchOptions')},
            'rev': 1,
        }
        entry, _ = shortcuts.merge(fresh, current, state, 0)
        return entry

    def test_android_app_shortcut_is_added_and_removed_alongside_pc_games(self):
        android_apps = self.root / 'android-apps.json'
        android_id = APPID + 1
        art = {}
        for slot in ('icon', 'p', 'header', 'hero'):
            image = self.root / f'{slot}.png'
            image.write_bytes(slot.encode())
            art[slot] = str(image)
        android_apps.write_text(json.dumps([dict(
            name='Settings', exe='/usr/local/bin/droiddeck-android-app', dir='/usr/local/bin',
            appid=android_id, launch='com.android.settings', native=True, art=art,
        )]))
        game = self.game()
        entries = self.run_writer(game, android_apps=android_apps)
        self.assertEqual(set(entries), {APPID, android_id})
        self.assertEqual(entries[android_id]['LaunchOptions'], 'com.android.settings')
        self.assertEqual(entries[android_id]['Exe'], '"/usr/local/bin/droiddeck-android-app"')
        self.assertEqual(entries[android_id]['icon'], art['icon'])
        for slot, suffix in (('p', 'p'), ('header', ''), ('hero', '_hero')):
            target = self.config / 'grid' / f'{android_id}{suffix}.png'
            self.assertEqual(target.read_bytes(), slot.encode())
        self.assertEqual(set(self.run_writer(game)), {APPID})
        self.assertFalse(list((self.config / 'grid').glob(f'{android_id}*.png')))

    def test_unreadable_android_listing_keeps_the_android_shortcuts(self):
        android_apps = self.root / 'android-apps.json'
        android_id = APPID + 1
        android_apps.write_text(json.dumps([dict(
            name='Settings', exe='/usr/local/bin/droiddeck-android-app', dir='/usr/local/bin',
            appid=android_id, launch='com.android.settings', native=True,
        )]))
        game = self.game()
        self.run_writer(game, android_apps=android_apps)
        android_apps.write_text('{')
        result = subprocess.run(['python3', str(BIN / 'droiddeck-steam-shortcuts'), str(self.steam), str(self.listing)],
                                capture_output=True, env={**os.environ, 'DD_ANDROID_APPS': str(android_apps)})
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(set(self.entries()), {APPID, android_id})

    def test_settings_changed_in_steam_survive_its_restart(self):
        self.run_writer(self.game())
        edits = dict(Exe='"%s/bin/Other.exe"' % GUEST, StartDir='"%s"' % GUEST, LaunchOptions='DXVK_HUD=1 %command%',
                     AppName='Example GOTY', icon='/root/custom.png', IsHidden=1, AllowOverlay=0, LastPlayTime=1791372037,
                     sortas='example', tags={'0': shortcuts.TAG, '1': 'Favorites'})
        self.steam_edits(**edits)
        entry = self.run_writer(self.game())[APPID]
        for field, value in edits.items():
            self.assertEqual(value, entry[field], field)
        entry = self.run_writer(self.game())[APPID]
        for field, value in edits.items():
            self.assertEqual(value, entry[field], field)

    def test_steam_edit_is_recorded_for_the_app(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST)
        self.run_writer(self.game())
        state = self.record()['games'][str(APPID)]
        self.assertEqual('"%s/Example.exe"' % GUEST, state['app']['Exe'])
        self.assertEqual('"%s/bin/Other.exe"' % GUEST, state['steam']['Exe'])
        self.assertEqual(1, state['rev'])
        self.run_writer(self.game())
        self.assertEqual(1, self.record()['games'][str(APPID)]['rev'])

    def test_a_steam_target_whose_file_is_gone_goes_back_to_the_apps(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST, StartDir='"%s/data"' % GUEST)
        Path(shortcuts.unquoted('"%s/bin/Other.exe"' % GUEST)).unlink()
        entry = self.run_writer(self.game())[APPID]
        self.assertEqual('"%s/Example.exe"' % GUEST, entry['Exe'])
        self.assertEqual('"%s"' % GUEST, entry['StartDir'])
        self.assertEqual('"%s/Example.exe"' % GUEST, self.record()['games'][str(APPID)]['steam']['Exe'])

    def test_a_steam_target_whose_internal_folder_is_gone_goes_back_to_the_apps(self):
        games = self.root / 'games'
        (games / 'Stores').mkdir(parents=True)
        self.patched(INTERNAL_ROOTS=(str(games / 'Stores'),))
        entry = self.merge_target('"%s/old-version/Other.exe"' % (games / 'Stores'), StartDir='"%s/data"' % GUEST)
        self.assertEqual('"%s/Example.exe"' % GUEST, entry['Exe'])
        self.assertEqual('"%s"' % GUEST, entry['StartDir'])

    def test_a_steam_target_on_an_unmounted_card_is_kept(self):
        card = self.root / 'card'
        card.mkdir()
        self.patched(REMOVABLE_ROOTS=(str(card),))
        entry = self.merge_target('"%s/steamapps/common/Other.exe"' % card)
        self.assertEqual('"%s/steamapps/common/Other.exe"' % card, entry['Exe'])
        self.assertEqual('"%s"' % GUEST, entry['StartDir'])

    def test_a_steam_target_under_a_bare_card_mountpoint_is_kept(self):
        card = self.root / 'card'
        card.mkdir()
        self.patched(REMOVABLE_ROOTS=(str(card),))
        entry = self.merge_target('"%s/Other.exe"' % card, StartDir='"%s/data"' % GUEST)
        self.assertEqual('"%s/Other.exe"' % card, entry['Exe'])
        self.assertEqual('"%s/data"' % GUEST, entry['StartDir'])

    def test_a_steam_target_is_classified_by_its_resolved_path(self):
        games = self.root / 'games'
        stores = games / 'Stores'
        stores.mkdir(parents=True)
        card = self.root / 'card'
        card.mkdir()
        self.patched(INTERNAL_ROOTS=(str(stores),), REMOVABLE_ROOTS=(str(card),))
        target = '"%s/../../card/Other.exe"' % stores
        entry = self.merge_target(target, StartDir='"%s/data"' % GUEST)
        self.assertEqual(target, entry['Exe'])
        self.assertEqual('"%s/data"' % GUEST, entry['StartDir'])

    def test_a_steam_target_under_a_bare_store_mountpoint_is_kept(self):
        stores = self.root / 'stores'
        mount = stores / 'abcd1234'
        mount.mkdir(parents=True)
        self.patched(REMOVABLE_FAMILIES=(str(stores),))
        entry = self.merge_target('"%s/Other.exe"' % mount, StartDir='"%s/data"' % GUEST)
        self.assertEqual('"%s/Other.exe"' % mount, entry['Exe'])
        self.assertEqual('"%s/data"' % GUEST, entry['StartDir'])

    def test_a_steam_target_under_a_mounted_card_goes_back_to_the_apps(self):
        card = self.root / 'card'
        (card / 'steamapps').mkdir(parents=True)
        self.patched(REMOVABLE_ROOTS=(str(card),))
        entry = self.merge_target('"%s/Other.exe"' % card, StartDir='"%s/data"' % GUEST)
        self.assertEqual('"%s/Example.exe"' % GUEST, entry['Exe'])
        self.assertEqual('"%s"' % GUEST, entry['StartDir'])

    def test_the_app_taking_steams_target_keeps_steams_start_in(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST, StartDir='"%s/data"' % GUEST)
        self.run_writer(self.game())
        entry = self.run_writer(self.game('bin/Other.exe', seen=1))[APPID]
        self.assertEqual('"%s/bin/Other.exe"' % GUEST, entry['Exe'])
        self.assertEqual('"%s/data"' % GUEST, entry['StartDir'])

    def test_an_exe_chosen_in_the_app_replaces_steams_target(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST, LaunchOptions='-windowed')
        self.run_writer(self.game())
        entry = self.run_writer(self.game('tools/Launcher.exe'))[APPID]
        self.assertEqual('"%s/tools/Launcher.exe"' % GUEST, entry['Exe'])
        self.assertEqual('"%s/tools"' % GUEST, entry['StartDir'])
        self.assertEqual('-windowed', entry['LaunchOptions'])

    def test_going_back_to_the_apps_exe_after_taking_steams_wins(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST)
        self.run_writer(self.game())
        entry = self.run_writer(self.game(seen=1))[APPID]
        self.assertEqual('"%s/Example.exe"' % GUEST, entry['Exe'])
        self.assertEqual('"%s"' % GUEST, entry['StartDir'])

    def test_a_later_steam_edit_is_kept_until_the_app_takes_it(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST)
        self.run_writer(self.game())
        self.run_writer(self.game(seen=1))
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST)
        entry = self.run_writer(self.game(seen=1))[APPID]
        self.assertEqual('"%s/bin/Other.exe"' % GUEST, entry['Exe'])
        self.assertEqual(2, self.record()['games'][str(APPID)]['rev'])

    def test_a_game_that_goes_away_comes_back_with_its_settings(self):
        self.run_writer(self.game())
        self.steam_edits(Exe='"%s/bin/Other.exe"' % GUEST, LaunchOptions='-dx11', LastPlayTime=1791372037)
        self.assertEqual({}, self.run_writer())
        self.assertIn(str(APPID), self.record()['away'])
        entry = self.run_writer(self.game())[APPID]
        self.assertEqual('"%s/bin/Other.exe"' % GUEST, entry['Exe'])
        self.assertEqual('-dx11', entry['LaunchOptions'])
        self.assertEqual(1791372037, entry['LastPlayTime'])
        self.assertEqual({}, self.record()['away'])

    def test_first_run_keeps_steams_own_fields_and_writes_the_apps_paths(self):
        old = dict(shortcuts.shortcut(self.game('Old.exe')), LaunchOptions='-novid', LastPlayTime=5, sortas='x')
        mine = dict(shortcuts.shortcut(dict(self.game(appid=0x81111111), name='Mine')), tags={'0': 'Personal'})
        (self.config / 'shortcuts.vdf').write_bytes(shortcuts.write({'shortcuts': {'0': mine, '1': old}}))
        entries = self.run_writer(self.game())
        entry = entries[APPID]
        self.assertEqual('"%s/Example.exe"' % GUEST, entry['Exe'])
        self.assertEqual('-novid', entry['LaunchOptions'])
        self.assertEqual(5, entry['LastPlayTime'])
        self.assertEqual('x', entry['sortas'])
        self.assertEqual(mine, entries[0x81111111])

    def test_a_missing_tag_is_put_back_without_losing_steams(self):
        self.run_writer(self.game())
        self.steam_edits(tags={'1': 'Favorites', '0': shortcuts.TAG})
        entry = self.run_writer(self.game())[APPID]
        self.assertEqual({'1': 'Favorites', '0': shortcuts.TAG}, entry['tags'])
        self.assertEqual({'0': shortcuts.TAG}, shortcuts.merge(shortcuts.shortcut(self.game()), dict(shortcuts.shortcut(self.game()), tags={}), None, 0)[0]['tags'])

    def test_a_copy_the_running_client_added_of_an_added_game_is_dropped(self):
        self.run_writer(self.game())
        path = self.config / 'shortcuts.vdf'
        data = shortcuts.parse(path.read_bytes())['shortcuts']
        live = dict(shortcuts.shortcut(self.game(appid=0x91234567)), tags={})
        own = dict(shortcuts.shortcut(self.game(exe='Other.exe', appid=0x92345678)), tags={})
        renamed = dict(shortcuts.shortcut(self.game(appid=0x93456789, name='My copy')), tags={})
        data.update({'7': live, '8': own, '9': renamed})
        path.write_bytes(shortcuts.write({'shortcuts': data}))
        entries = self.run_writer(self.game())
        self.assertEqual({APPID, 0x92345678, 0x93456789}, set(entries))

    def test_a_damaged_record_is_started_over(self):
        self.run_writer(self.game())
        (self.config / shortcuts.RECORD).write_text('{not json')
        self.steam_edits(LaunchOptions='-safe')
        entry = self.run_writer(self.game())[APPID]
        self.assertEqual('-safe', entry['LaunchOptions'])
        self.assertIn(str(APPID), self.record()['games'])

    def test_games_set_aside_are_bounded(self):
        many = [self.game(appid=0x80000000 + n, name='Game %d' % n) for n in range(shortcuts.AWAY_LIMIT + 4)]
        self.run_writer(*many)
        self.run_writer()
        away = self.record()['away']
        self.assertEqual(shortcuts.AWAY_LIMIT, len(away))
        self.assertNotIn(str(0x80000000), away)
        self.assertIn(str(0x80000000 + shortcuts.AWAY_LIMIT + 3), away)


    def test_name_start_in_and_launch_options_set_in_the_app_reach_the_shortcut(self):
        self.run_writer(self.game())
        game = dict(self.game(name='Example: Renamed'), dir=GUEST + '/data', launch='-dx11')
        entry = self.run_writer(game)[APPID]
        self.assertEqual('Example: Renamed', entry['AppName'])
        self.assertEqual('"%s/data"' % GUEST, entry['StartDir'])
        self.assertEqual('-dx11', entry['LaunchOptions'])
        self.assertEqual([APPID], list(self.run_writer(game)))

    def test_a_target_chosen_in_the_app_updates_the_same_shortcut(self):
        self.run_writer(self.game())
        entries = self.run_writer(self.game('bin/Example64.exe'))
        self.assertEqual([APPID], list(entries))
        self.assertEqual('"%s/bin/Example64.exe"' % GUEST, entries[APPID]['Exe'])
        self.assertEqual('"%s/bin"' % GUEST, entries[APPID]['StartDir'])

    def test_launch_options_set_in_steam_stay_over_the_apps_old_value(self):
        self.run_writer(dict(self.game(), launch='-dx11'))
        self.steam_edits(LaunchOptions='-vulkan', AppName='Mine')
        entry = self.run_writer(dict(self.game(), launch='-dx11'))[APPID]
        self.assertEqual('-vulkan', entry['LaunchOptions'])
        self.assertEqual('Mine', entry['AppName'])
        steam = self.record()['games'][str(APPID)]['steam']
        self.assertEqual('-vulkan', steam['LaunchOptions'])
        self.assertEqual('Mine', steam['AppName'])

    def users(self, *blocks):
        body = ''.join('\t"%d"\n\t{\n%s\t}\n' % (76561197960265728 + acct, ''.join('\t\t"%s"\t\t"%s"\n' % kv for kv in keys.items()))
                       for acct, keys in blocks)
        (self.steam / 'config').mkdir(exist_ok=True)
        (self.steam / 'config/loginusers.vdf').write_text('"users"\n{\n%s}\n' % body)
        (self.steam / 'userdata/456/config').mkdir(parents=True, exist_ok=True)

    def test_the_account_marked_most_recent_is_used(self):
        self.users((123, dict(MostRecent='1', AutoLogin='0', timestamp='100')), (456, dict(MostRecent='0', AutoLogin='1', timestamp='200')))
        self.assertEqual(str(self.steam / 'userdata/123'), shortcuts.account_dir(str(self.steam)))

    def test_without_most_recent_the_account_that_signs_in_is_used(self):
        self.users((123, dict(AutoLogin='1', timestamp='100')), (456, dict(AutoLogin='0', timestamp='200')))
        self.assertEqual(str(self.steam / 'userdata/123'), shortcuts.account_dir(str(self.steam)))
        self.assertIn(APPID, self.run_writer(self.game()))

    def test_without_either_mark_the_account_used_last_is_used(self):
        self.users((456, dict(AutoLogin='0', timestamp='100')), (123, dict(AutoLogin='0', timestamp='200')))
        self.assertEqual(str(self.steam / 'userdata/123'), shortcuts.account_dir(str(self.steam)))

    def test_two_accounts_without_any_mark_write_nothing(self):
        self.users((123, dict(AccountName='a')), (456, dict(AccountName='b')))
        self.assertIsNone(shortcuts.account_dir(str(self.steam)))

    def test_an_older_record_without_launch_options_still_takes_the_apps(self):
        self.run_writer(self.game())
        record = self.record()
        del record['games'][str(APPID)]['app']['LaunchOptions']
        (self.config / shortcuts.RECORD).write_text(json.dumps(record))
        entry = self.run_writer(dict(self.game(), launch='-safe'))[APPID]
        self.assertEqual('-safe', entry['LaunchOptions'])

    def make_appimage_entry(self, name='obsidianlauncher', executable=True):
        root = self.root / 'appimages-user'
        entry_dir = root / name
        apprun = entry_dir / 'app' / 'AppRun'
        apprun.parent.mkdir(parents=True, exist_ok=True)
        apprun.write_text('#!/bin/sh\n')
        apprun.chmod(0o755 if executable else 0o644)
        (entry_dir / 'app' / (name + '.desktop')).write_text('[Desktop Entry]\nName=Obsidian\nExec=Obsidian %U\n')
        for program in ('usr/bin/Obsidian', 'usr/bin/helper', 'obsidian-bin'):
            path = entry_dir / 'app' / program
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('')
        self.patched(APPIMAGE_USER_ROOT=str(root))
        return entry_dir

    def test_user_shortcut_pointing_into_imported_appimage_is_routed_through_runner(self):
        entry_dir = self.make_appimage_entry()
        binary = entry_dir / 'app/usr/bin/Obsidian'
        existing = {
            '0': {
                'appid': 12345,
                'AppName': 'Obsidian',
                'Exe': f'"{binary}"',
                'StartDir': f'"{binary.parent}"',
                'LaunchOptions': '',
                'tags': {},
            },
        }
        kept, _, _ = shortcuts.reconcile(existing, {}, {}, {'games': {}, 'away': {}})
        self.assertEqual(1, len(kept))
        self.assertEqual(12345, kept[0]['appid'])
        self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', kept[0]['Exe'])
        self.assertEqual(f'"{entry_dir}"', kept[0]['StartDir'])
        self.assertEqual(str(entry_dir), kept[0]['LaunchOptions'])

        # Running reconcile again leaves the rewritten shortcut unchanged.
        kept_again, _, _ = shortcuts.reconcile({'0': kept[0]}, {}, {}, {'games': {}, 'away': {}})
        self.assertEqual(kept[0], kept_again[0])

    def test_appimage_shortcut_rewrite_preserves_launch_options_command_and_external_start_dir(self):
        entry_dir = self.make_appimage_entry()
        binary = entry_dir / 'app/usr/bin/Obsidian'

        with_args = shortcuts.rewrite_appimage_shortcut({
            'AppName': 'Obsidian',
            'Exe': f'"{binary}"',
            'StartDir': '"/root/Documents"',
            'LaunchOptions': '--vault notes',
        })
        self.assertEqual('"/root/Documents"', with_args['StartDir'])
        self.assertEqual(f'{entry_dir} --vault notes', with_args['LaunchOptions'])

        with_command = shortcuts.rewrite_appimage_shortcut({
            'appname': 'Obsidian',
            'exe': f'"{binary}"',
            'startdir': f'"{binary.parent}"',
            'launchoptions': 'FOO=1 %command% --vault notes',
        })
        self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', with_command['exe'])
        self.assertEqual(f'"{entry_dir}"', with_command['startdir'])
        self.assertEqual(f'FOO=1 %command% {entry_dir} --vault notes', with_command['launchoptions'])
        self.assertNotIn('Exe', with_command)
        self.assertNotIn('LaunchOptions', with_command)

    def test_appimage_shortcut_rewrite_skips_missing_apprun_and_non_app_paths(self):
        entry_dir = self.make_appimage_entry(executable=False)
        no_apprun = {
            'AppName': 'Broken',
            'Exe': f'"{entry_dir}/app/usr/bin/Broken"',
            'StartDir': f'"{entry_dir}/app/usr/bin"',
            'LaunchOptions': '',
        }
        self.assertEqual(no_apprun, shortcuts.rewrite_appimage_shortcut(no_apprun))

        outside = {
            'AppName': 'Other',
            'Exe': '"/usr/bin/firefox"',
            'StartDir': '"/usr/bin"',
            'LaunchOptions': '',
        }
        self.assertEqual(outside, shortcuts.rewrite_appimage_shortcut(outside))

    def test_shortcut_to_a_bundled_helper_is_left_alone(self):
        entry_dir = self.make_appimage_entry()
        helper = entry_dir / 'app/usr/bin/helper'
        entry = {'AppName': 'Helper', 'Exe': f'"{helper}"', 'StartDir': f'"{helper.parent}"', 'LaunchOptions': ''}
        self.assertEqual(entry, shortcuts.rewrite_appimage_shortcut(entry))

    def test_the_binary_apprun_starts_is_routed_through_runner(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / 'app/AppRun').write_text('#!/bin/bash\nBIN="$APPDIR/obsidian-bin"\nexec "$BIN" "$@"\n')
        entry = {'AppName': 'Obsidian', 'Exe': f'"{entry_dir}/app/obsidian-bin"', 'LaunchOptions': ''}
        self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', shortcuts.rewrite_appimage_shortcut(entry)['Exe'])

    def test_a_shortcut_into_an_unpacked_version_is_routed_after_an_update_too(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / 'app').rename(entry_dir / 'app-2b')
        (entry_dir / 'app').symlink_to('app-2b')
        (entry_dir / '.instance').write_text('first')
        (entry_dir / '.programs').mkdir()
        (entry_dir / '.programs/app-1a').write_text('AppRun\nusr/bin/Obsidian\n')
        for version, target in (('app', entry_dir), ('app-2b', entry_dir / '.import-of-first'), ('app-1a', entry_dir / '.import-of-first')):
            entry = {'AppName': 'Obsidian', 'Exe': f'"{entry_dir}/{version}/usr/bin/Obsidian"', 'LaunchOptions': ''}
            routed = shortcuts.rewrite_appimage_shortcut(entry)
            self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', routed['Exe'])
            self.assertEqual(str(target), routed['LaunchOptions'])
        # it leads to the app while this import is there, for any version of droiddeck-appimage-run
        self.assertTrue((entry_dir / '.import-of-first/app/AppRun').is_file())
        for opts, routed in (('--x', f'{entry_dir}/.import-of-first --x'),
                             ('A=1 %command% --x', f'A=1 %command% {entry_dir}/.import-of-first --x')):
            entry = {'AppName': 'Obsidian', 'Exe': f'"{entry_dir}/app-2b/usr/bin/Obsidian"', 'LaunchOptions': opts}
            self.assertEqual(routed, shortcuts.rewrite_appimage_shortcut(entry)['LaunchOptions'])
        # a version this import does not know of may have been of one before it
        entry = {'AppName': 'Obsidian', 'Exe': f'"{entry_dir}/app-9/usr/bin/Obsidian"', 'LaunchOptions': ''}
        self.assertEqual(entry, shortcuts.rewrite_appimage_shortcut(entry))
        # the program that was chosen stays the one that starts, also after an update
        helper = {'AppName': 'Helper', 'Exe': f'"{entry_dir}/app-2b/usr/bin/helper"', 'StartDir': f'"{entry_dir}/app-2b/usr/bin/"', 'LaunchOptions': '--x'}
        moved = f'{entry_dir}/.import-of-first/app-2b/usr/bin'
        self.assertEqual({'AppName': 'Helper', 'Exe': f'"{moved}/helper"', 'StartDir': f'"{moved}"', 'LaunchOptions': '--x'},
                         shortcuts.rewrite_appimage_shortcut(helper))
        self.assertTrue(Path(f'{moved}/helper').is_file())

    def test_a_chosen_program_is_found_as_the_file_system_does(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / '.instance').write_text('first')
        (entry_dir / 'app/usr/libexec').mkdir()
        (entry_dir / 'app/libexec').symlink_to('usr/libexec')
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        shutil.copytree(entry_dir / 'app-1', entry_dir / 'app-2', symlinks=True)
        (entry_dir / 'app').symlink_to('app-2')
        path = f'{entry_dir}/app-1/libexec/../bin'
        entry = {'AppName': 'Helper', 'Exe': f'"{path}/helper"', 'StartDir': f'"{path}"', 'icon': f'{path}/none.png', 'LaunchOptions': ''}
        moved = f'{entry_dir}/.import-of-first/app-2/usr/bin'
        self.assertEqual(dict(entry, Exe=f'"{moved}/helper"', StartDir=f'"{moved}"'), shortcuts.rewrite_appimage_shortcut(entry))
        dotted = f'{entry_dir}/./app-1//usr/./bin'
        self.assertEqual(dict(entry, Exe=f'"{moved}/helper"', StartDir=f'"{moved}"'),
                         shortcuts.rewrite_appimage_shortcut(dict(entry, Exe=f'"{dotted}/helper"', StartDir=f'"{dotted}"')))
        # the version it is in still has it, the current one does not
        (entry_dir / 'app-2/usr/bin/helper').unlink()
        kept = f'{entry_dir}/.import-of-first/app-1/usr/bin'
        kept = dict(entry, Exe=f'"{kept}/helper"', StartDir=f'"{kept}"')
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(entry))
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(kept))
        self.assertTrue(os.path.isfile(shortcuts.unquoted(kept['Exe'])))
        # without the version nothing tells where its links led
        (entry_dir / '.programs').mkdir()
        (entry_dir / '.programs/app-1').write_text('AppRun\n')
        (entry_dir / 'app-2/usr/bin/helper').write_text('')
        record = shortcuts.program_record(str(entry_dir / 'app-1'))
        shutil.rmtree(entry_dir / 'app-1')
        self.assertEqual(entry, shortcuts.rewrite_appimage_shortcut(entry))
        # one the update brings back is started from there again
        (entry_dir / '.programs/app-1').write_text(record)
        self.assertEqual(dict(entry, Exe=f'"{moved}/helper"', StartDir=f'"{moved}"'), shortcuts.rewrite_appimage_shortcut(kept))

    def test_any_way_to_write_the_folder_of_an_import_is_understood(self):
        entry_dir = self.make_appimage_entry()
        user = entry_dir.parent
        exe = lambda path: shortcuts.rewrite_appimage_shortcut({'AppName': 'x', 'Exe': f'"{path}"', 'LaunchOptions': ''})['Exe']
        for path in (f'{user}/other/../{entry_dir.name}/app/AppRun', f'{user}//{entry_dir.name}/./app/AppRun', f'{user}/../{user.name}/{entry_dir.name}/app/AppRun'):
            self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', exe(path))
        for path in (f'{user}/', f'{user}/.', f'{entry_dir}/', f'{user}/..'):
            self.assertEqual(f'"{path}"', exe(path))

    def test_no_shortcut_starts_a_program_of_a_removed_app(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / '.instance').write_text('first')
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        (entry_dir / 'app').symlink_to('app-1')
        helper = lambda place: {'AppName': 'Helper', 'Exe': f'"{entry_dir}/{place}/usr/bin/helper"', 'LaunchOptions': ''}
        for place in ('app', 'app-1'):
            self.assertEqual(helper('.import-of-first/app-1'), shortcuts.rewrite_appimage_shortcut(helper(place)))
        # as AppImageManager.kt leaves an app whose files are in use
        (entry_dir / 'app').rename(entry_dir / '.removed')
        (entry_dir / '.import-of-first').unlink()
        routed = shortcuts.rewrite_appimage_shortcut(helper('app-1'))
        self.assertEqual((f'"{shortcuts.APPIMAGE_LAUNCHER}"', f'{entry_dir}/.import-of-first'), (routed['Exe'], routed['LaunchOptions']))
        self.assertFalse(os.path.lexists(entry_dir / '.import-of-first'))

        # one that no instance is recorded for, whose folder another import may be given
        (entry_dir / '.instance').unlink()
        routed = shortcuts.rewrite_appimage_shortcut(helper('app-1'))
        self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', routed['Exe'])
        self.assertNotEqual(str(entry_dir), routed['LaunchOptions'])
        self.assertFalse(os.path.lexists(routed['LaunchOptions']))

    def test_a_program_a_later_update_takes_away_is_started_while_a_version_has_it(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / '.instance').write_text('first')
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        for version in ('app-2', 'app-3', 'app-4'):
            shutil.copytree(entry_dir / 'app-1', entry_dir / version)
        (entry_dir / 'app-3/usr/bin/helper').unlink()
        for age, version in enumerate(('app-1', 'app-2', 'app-3', 'app-4')):
            (entry_dir / version / '.droiddeck-image').write_text('x')
            os.utime(entry_dir / version / '.droiddeck-image', (age, age))
        # what is in a version's folder changes later too
        os.utime(entry_dir / 'app-2', (1, 1))

        def current(version):
            (entry_dir / 'app').unlink(missing_ok=True)
            (entry_dir / 'app').symlink_to(version)

        def helper(place):
            folder = f'{entry_dir}/{place}/usr/bin'
            return {'AppName': 'Helper', 'Exe': f'"{folder}/helper"', 'StartDir': f'"{folder}"', 'icon': f'{folder}/helper', 'LaunchOptions': '--x'}

        current('app-2')
        moved = helper('.import-of-first/app-2')
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(helper('app-1')))
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(moved))
        shutil.move(entry_dir / 'app-4', self.root / 'later')
        # the app updates itself while Steam runs: what Steam has read still starts, and does when it is read again
        current('app-3')
        self.assertTrue(os.path.isfile(shortcuts.unquoted(moved['Exe'])))
        kept = moved
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(moved))
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(helper('.import-of-first/app')))
        # no version has it, then one does again: which import it is of is in the shortcut
        (entry_dir / '.programs').mkdir()
        for version in ('app-1', 'app-2'):
            (entry_dir / '.programs' / version).write_text(shortcuts.program_record(str(entry_dir / version)))
            shutil.rmtree(entry_dir / version)
            # as AppImageManager.kt leaves a version it deleted
            (entry_dir / version).symlink_to('app')
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(kept))
        shutil.move(self.root / 'later', entry_dir / 'app-4')
        current('app-4')
        self.assertTrue(os.path.isfile(shortcuts.unquoted(kept['Exe'])))
        latest = helper('.import-of-first/app-4')
        self.assertEqual(latest, shortcuts.rewrite_appimage_shortcut(kept))
        self.assertEqual(latest, shortcuts.rewrite_appimage_shortcut(helper('app-1')))
        # a later version starting it as itself does not make it the app
        (entry_dir / 'app-4/obsidianlauncher.desktop').write_text('[Desktop Entry]\nName=Obsidian\nExec=helper %U\n')
        self.assertEqual(latest, shortcuts.rewrite_appimage_shortcut(latest))
        self.assertEqual(latest, shortcuts.rewrite_appimage_shortcut(helper('app-1')))

    def test_a_program_that_may_no_longer_run_is_started_where_it_may(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / '.instance').write_text('first')
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        (entry_dir / 'app-1/share').mkdir()
        (entry_dir / 'app-1/share/icon.png').write_text('x')
        shutil.copytree(entry_dir / 'app-1', entry_dir / 'app-2')
        (entry_dir / 'app').symlink_to('app-2')

        def helper(place, start='share', icon='share/icon.png'):
            at = f'{entry_dir}/{place}'
            return {'AppName': 'Helper', 'Exe': f'"{at}/usr/bin/helper"', 'StartDir': f'"{at}/{start}"', 'icon': f'{at}/{icon}', 'LaunchOptions': ''}

        for version in ('app-1', 'app-2'):
            (entry_dir / version / 'usr/bin/helper').chmod(0o755)
        moved = helper('.import-of-first/app-2')
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(helper('app-1')))
        (entry_dir / 'app-2/usr/bin/helper').chmod(0o644)
        kept = helper('.import-of-first/app-1')
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(helper('app-1')))
        self.assertEqual(kept, shortcuts.rewrite_appimage_shortcut(moved))
        # what the version does not have beside the program
        shutil.rmtree(entry_dir / 'app-1/share')
        self.assertEqual(dict(helper('.import-of-first/app-1', 'usr/bin'), icon=moved['icon']), shortcuts.rewrite_appimage_shortcut(moved))
        # one that is not to be run itself stays with the current version
        (entry_dir / 'app-1/usr/bin/helper').chmod(0o644)
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(moved))

    def test_an_absolute_link_leads_where_the_file_system_has_it(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / '.instance').write_text('first')
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        old = entry_dir / 'app-1'
        (old / 'usr/libexec').mkdir()
        (old / 'bin').mkdir()
        (old / 'bin/helper').write_text('another')
        (old / 'jump').symlink_to('usr/libexec')
        (old / 'usr/alias').symlink_to(f'{old}/jump/../bin')
        shutil.copytree(old, entry_dir / 'app-2', symlinks=True)
        (entry_dir / 'app').symlink_to('app-2')
        entry = {'AppName': 'Helper', 'Exe': f'"{old}/usr/alias/helper"', 'LaunchOptions': ''}
        moved = dict(entry, Exe=f'"{entry_dir}/.import-of-first/app-2/usr/bin/helper"')
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(entry))
        (entry_dir / '.programs').mkdir()
        (entry_dir / '.programs/app-1').write_text(shortcuts.program_record(str(old)))
        shutil.rmtree(old)
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(entry))

    def test_a_program_that_is_one_of_several_is_not_taken_for_the_app(self):
        app = self.make_appimage_entry() / 'app'
        real = lambda *names: {os.path.realpath(app / name) for name in names}
        (app / 'AppRun').write_text('#!/bin/sh\nif [ "$1" = h ]; then\n  exec "$APPDIR/usr/bin/helper"\nfi\nexec "$APPDIR/usr/bin/Obsidian" "$@"\n')
        (app / 'helper.desktop').write_text('[Desktop Entry]\nName=Helper\nExec=helper\n')
        self.assertEqual(real('AppRun'), shortcuts.appimage_programs(str(app)))
        (app / 'helper.desktop').unlink()
        self.assertEqual(real('AppRun', 'usr/bin/Obsidian'), shortcuts.appimage_programs(str(app)))

    def test_every_name_of_a_program_of_a_deleted_version_is_known(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / '.instance').write_text('first')
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        shutil.copytree(entry_dir / 'app-1', entry_dir / 'app-2')
        (entry_dir / 'app').symlink_to('app-2')
        old = entry_dir / 'app-1'
        (old / 'usr/libexec').mkdir()
        for link, target in (('bin', 'usr/bin'), ('libexec', 'usr/libexec'), ('usr/bin/loop', '.'), ('usr/bin/self', 'self'),
                             ('usr/bin/full', str(old / 'usr/bin/Obsidian')), ('usr/bin/other', 'helper'), ('usr/bin/a0', 'Obsidian'),
                             *((f'usr/bin/a{n}', f'a{n - 1}') for n in range(1, 21))):
            (old / link).symlink_to(target)
        names = ['usr/bin/Obsidian', 'usr/bin/a20', 'bin/a9', 'usr/bin/full', 'libexec/../bin/a3', 'usr/bin/' + 'loop/' * 12 + 'Obsidian']
        others = ['usr/bin/other', 'usr/bin/self', 'bin/helper']
        exe = lambda name: shortcuts.rewrite_appimage_shortcut({'AppName': 'x', 'Exe': f'"{old}/{name}"', 'LaunchOptions': ''})['Exe']
        launcher = f'"{shortcuts.APPIMAGE_LAUNCHER}"'
        self.assertEqual([launcher] * len(names), [exe(name) for name in names])
        (entry_dir / '.programs').mkdir()
        (entry_dir / '.programs/app-1').write_text(shortcuts.program_record(str(old)))
        shutil.rmtree(old)
        self.assertEqual([launcher] * len(names), [exe(name) for name in names])
        self.assertNotIn(launcher, [exe(name) for name in others])

    def test_a_shortcut_to_a_program_the_update_renamed_is_routed(self):
        entry_dir = self.make_appimage_entry()
        (entry_dir / 'app').rename(entry_dir / 'app-1')
        shutil.copytree(entry_dir / 'app-1', entry_dir / 'app-2')
        (entry_dir / 'app').symlink_to('app-2')
        (entry_dir / 'app-2/usr/bin/Obsidian').rename(entry_dir / 'app-2/usr/bin/Obsidian2')
        (entry_dir / 'app-2/obsidianlauncher.desktop').write_text('[Desktop Entry]\nName=Obsidian\nExec=Obsidian2 %U\n')
        (entry_dir / '.instance').write_text('first')
        entry = {'AppName': 'Obsidian', 'Exe': f'"{entry_dir}/app-1/usr/bin/Obsidian"', 'LaunchOptions': ''}
        helper = {'AppName': 'Helper', 'Exe': f'"{entry_dir}/app-1/usr/bin/helper"', 'LaunchOptions': ''}
        moved = dict(helper, Exe=f'"{entry_dir}/.import-of-first/app-2/usr/bin/helper"')
        listed = subprocess.run([sys.executable, str(BIN / 'droiddeck-steam-shortcuts'), '--programs', str(entry_dir / 'app-1')],
                                capture_output=True, text=True, check=True).stdout
        self.assertEqual('AppRun', listed.splitlines()[0])
        self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', shortcuts.rewrite_appimage_shortcut(entry)['Exe'])
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(helper))
        # the helper is what the update starts as itself: it still is not what the shortcut names
        (entry_dir / 'app-2/obsidianlauncher.desktop').write_text('[Desktop Entry]\nName=Obsidian\nExec=helper %U\n')
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(helper))
        shutil.rmtree(entry_dir / 'app-1')
        (entry_dir / '.programs').mkdir()
        (entry_dir / '.programs/app-1').write_text(listed)
        self.assertEqual(f'"{shortcuts.APPIMAGE_LAUNCHER}"', shortcuts.rewrite_appimage_shortcut(entry)['Exe'])
        self.assertEqual(moved, shortcuts.rewrite_appimage_shortcut(helper))
        # without its list nothing tells that these were of the app that is there now
        (entry_dir / '.programs/app-1').unlink()
        self.assertEqual(entry, shortcuts.rewrite_appimage_shortcut(entry))
        self.assertEqual(helper, shortcuts.rewrite_appimage_shortcut(helper))

    def test_untagged_appimage_shortcut_claimed_by_wanted_is_not_duplicated(self):
        entry_dir = self.make_appimage_entry()
        binary = entry_dir / 'app/usr/bin/Obsidian'
        existing = {
            '0': {
                'appid': 12345,
                'AppName': 'Obsidian',
                'Exe': f'"{binary}"',
                'StartDir': f'"{binary.parent}"',
                'icon': '',
                'LaunchOptions': '',
                'tags': {},
            },
        }
        wanted = {
            99999: {
                'appid': 99999,
                'AppName': 'Obsidian',
                'Exe': f'"{binary}"',
                'StartDir': f'"{binary.parent}"',
                'icon': '',
                'LaunchOptions': '',
                'tags': {'0': shortcuts.TAG},
            },
        }
        kept, ours, _ = shortcuts.reconcile(existing, wanted, {}, {'games': {}, 'away': {}})
        self.assertEqual([], kept)
        self.assertEqual(1, len(ours))


if __name__ == '__main__':
    unittest.main()
