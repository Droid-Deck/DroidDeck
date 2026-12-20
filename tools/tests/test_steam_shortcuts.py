import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import subprocess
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

    def test_clearing_adopted_steam_launch_options_reconciles_to_empty(self):
        self.run_writer(self.game())
        self.steam_edits(LaunchOptions='-nointro')
        self.run_writer(self.game())
        rec = self.record()
        record_id = rec['id']
        self.assertEqual(1, rec['games'][str(APPID)]['launchRev'])
        # A different record history's launchSeen must never clear this record's Steam edit.
        entry = self.run_writer(dict(self.game(), launch='', launchRecord='other-record', launchSeen=1))[APPID]
        self.assertEqual('-nointro', entry['LaunchOptions'])
        # Matching record history and adopted launchRev clears the shortcut once.
        entry = self.run_writer(dict(self.game(), launch='', launchRecord=record_id, launchSeen=1))[APPID]
        self.assertEqual('', entry['LaunchOptions'])
        # A later Steam edit back to the same value survives repeated unchanged runs.
        self.steam_edits(LaunchOptions='-nointro')
        entry = self.run_writer(dict(self.game(), launch='', launchRecord=record_id, launchSeen=1))[APPID]
        self.assertEqual('-nointro', entry['LaunchOptions'])
        self.assertEqual(2, self.record()['games'][str(APPID)]['launchRev'])
        entry = self.run_writer(dict(self.game(), launch='', launchRecord=record_id, launchSeen=1))[APPID]
        self.assertEqual('-nointro', entry['LaunchOptions'])
        self.steam_edits(LaunchOptions='-dx12')
        entry = self.run_writer(dict(self.game(), launch='', launchRecord=record_id, launchSeen=1))[APPID]
        self.assertEqual('-dx12', entry['LaunchOptions'])

    def test_live_delivered_launch_options_keep_delivered_value_without_bumping_rev(self):
        self.run_writer(self.game())
        record_id = self.record()['id']
        self.steam_edits(LaunchOptions='-nointro')
        game = dict(self.game(), launch='-nointro', launchLiveRecord=record_id, launchLiveVal='-nointro', launchLiveSeq=1)
        entry = self.run_writer(game)[APPID]
        self.assertEqual('-nointro', entry['LaunchOptions'])
        rec = self.record()['games'][str(APPID)]
        self.assertEqual('-nointro', rec['app']['LaunchOptions'])
        self.assertNotIn('launchRev', rec)
        self.assertEqual(1, rec['launchLiveSeq'])
        # Identical replay remains stable.
        entry = self.run_writer(game)[APPID]
        self.assertEqual('-nointro', entry['LaunchOptions'])
        self.assertNotIn('launchRev', self.record()['games'][str(APPID)])

    def test_live_delivery_followed_by_steam_clear_advances_rev_once(self):
        self.run_writer(self.game())
        record_id = self.record()['id']
        game = dict(self.game(), launch='-nointro', launchLiveRecord=record_id, launchLiveVal='-nointro', launchLiveSeq=1)
        entry = self.run_writer(game)[APPID]
        self.assertEqual('', entry['LaunchOptions'])
        rec = self.record()['games'][str(APPID)]
        self.assertEqual('-nointro', rec['app']['LaunchOptions'])
        self.assertEqual('', rec['steam']['LaunchOptions'])
        self.assertEqual(1, rec['launchRev'])
        # Identical replay must not advance launchRev past 1.
        entry = self.run_writer(game)[APPID]
        self.assertEqual('', entry['LaunchOptions'])
        self.assertEqual(1, self.record()['games'][str(APPID)]['launchRev'])

    def test_failed_live_clear_recovers_using_previous_live_receipt(self):
        self.run_writer(self.game())
        record_id = self.record()['id']
        # First live toggle delivered '-nointro', then user cleared to '' and that live write timed out.
        self.steam_edits(LaunchOptions='-nointro')
        game = dict(self.game(), launch='', launchLiveRecord=record_id, launchLiveVal='-nointro', launchLiveSeq=1)
        entry = self.run_writer(game)[APPID]
        self.assertEqual('', entry['LaunchOptions'])
        self.assertNotIn('launchRev', self.record()['games'][str(APPID)])

    def test_live_receipt_from_another_record_does_not_suppress_updates(self):
        self.run_writer(self.game())
        game = dict(self.game(), launch='-nointro', launchLiveRecord='other-record', launchLiveVal='-nointro', launchLiveSeq=1)
        entry = self.run_writer(game)[APPID]
        self.assertEqual('-nointro', entry['LaunchOptions'])
        self.assertNotIn('launchRev', self.record()['games'][str(APPID)])


if __name__ == '__main__':
    unittest.main()
