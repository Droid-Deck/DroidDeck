from pathlib import Path
import math
import runpy
import tempfile
import unittest
from unittest.mock import patch


BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'
MODULE = runpy.run_path(str(BIN / 'droiddeck-steam-ui-scale'))
initialize = MODULE['initialize']
seed_text = MODULE['seed_text']
parse = MODULE['parse']
initial_scale = MODULE['initial_scale']
DISPLAY = MODULE['DISPLAY']
seed_native_resolution = MODULE['seed_native_resolution']
initialize_native_resolution = MODULE['initialize_native_resolution']
NATIVE_RESOLUTION = MODULE['NATIVE_RESOLUTION']
seed_no_screensaver_in_game = MODULE['seed_no_screensaver_in_game']
initialize_screensaver = MODULE['initialize_screensaver']
seed_bouncing_logo = MODULE['seed_bouncing_logo']
initialize_screensaver_choice = MODULE['initialize_screensaver_choice']
game_resolution = MODULE['game_resolution']
account_dir = MODULE['account_dir']
initialize_game_resolution = MODULE['initialize_game_resolution']


class SteamUiScaleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.config = self.root / 'config/config.vdf'
        self.config.parent.mkdir()
        self.marker = self.config.with_name('droiddeck-ui-scale-initialized')

    def scale(self, text):
        return parse(text).get('InstallConfigStore').get('UI').get('display').get(DISPLAY).get('ScaleFactor')

    def test_matches_the_thor_setting_and_scales_with_session_resolution(self):
        self.assertAlmostEqual(1.3281567096710205, initial_scale(1280, 720), places=6)
        self.assertAlmostEqual(2 * initial_scale(1280, 720), initial_scale(2560, 1440))

    def test_native_duo_top_retains_relative_ui_size_and_bottom_fits_the_width(self):
        base = initial_scale(1280, 720)
        self.assertAlmostEqual(base * 1.5, initial_scale(1920, 1080))
        self.assertAlmostEqual(base, initial_scale(1280, 960))
        self.assertAlmostEqual(base, initial_scale(960, 1280))

    def test_managed_default_follows_panel_across_clean_restarts(self):
        initialize(self.root, 1280, 720)
        self.assertTrue(initialize(self.root, 1920, 1080))
        self.assertAlmostEqual(initial_scale(1920, 1080), float(self.scale(self.config.read_text())))
        self.assertTrue(initialize(self.root, 1280, 960))
        self.assertAlmostEqual(initial_scale(1280, 960), float(self.scale(self.config.read_text())))
        self.assertFalse(initialize(self.root, 1280, 960))

    def test_migrates_original_thor_default_even_after_steam_rewrites_the_float(self):
        self.config.write_text(seed_text('"InstallConfigStore" {}', 1.3281567096710205)[0])
        self.config.write_text(self.config.read_text().replace('1.328156710', '1.328156709671020508'))
        self.marker.write_text('1\n')
        self.assertTrue(initialize(self.root, 1920, 1080))
        self.assertAlmostEqual(initial_scale(1920, 1080), float(self.scale(self.config.read_text())))

    def test_legacy_area_based_scale_migrates_on_a_native_4_3_panel(self):
        old_scale = initial_scale(1280, 720) * math.sqrt(960 / 720)
        self.config.write_text(seed_text('"InstallConfigStore" {}', old_scale)[0])
        self.marker.write_text('1\n')
        self.assertTrue(initialize(self.root, 1280, 960))
        self.assertAlmostEqual(initial_scale(1280, 960), float(self.scale(self.config.read_text())))

    def test_recovers_when_config_or_final_marker_cannot_be_written(self):
        real_write = MODULE['atomic_write']
        for failed_write in ('config', 'marker'):
            with self.subTest(failed_write=failed_write):
                self.config.unlink(missing_ok=True)
                self.marker.unlink(missing_ok=True)
                initialize(self.root, 1280, 720)

                def write(path, text):
                    if (failed_write == 'config' and path == self.config) or (
                        failed_write == 'marker' and path == self.marker and text.startswith('scale:')
                    ):
                        raise OSError('interrupted write')
                    real_write(path, text)

                with patch.dict(initialize.__globals__, atomic_write=write):
                    with self.assertRaises(OSError):
                        initialize(self.root, 1920, 1080)
                self.assertTrue(self.marker.read_text().startswith('pending:'))
                self.assertEqual(failed_write == 'config', initialize(self.root, 1920, 1080))
                self.assertTrue(self.marker.read_text().startswith('scale:'))
                self.assertTrue(initialize(self.root, 1280, 960))
                self.assertAlmostEqual(initial_scale(1280, 960), float(self.scale(self.config.read_text())))

    def test_unmatched_legacy_scale_can_be_recognized_on_its_original_panel(self):
        old_scale = initial_scale(1920, 1080)
        original = seed_text('"InstallConfigStore" {}', old_scale)[0]
        self.config.write_text(original)
        self.marker.write_text('1\n')
        self.assertFalse(initialize(self.root, 1280, 960))
        self.assertEqual(original, self.config.read_text())
        self.assertEqual('1', self.marker.read_text().strip())
        self.assertFalse(initialize(self.root, 1920, 1080))
        self.assertEqual(f'scale:{old_scale:.9f}', self.marker.read_text().strip())
        self.assertTrue(initialize(self.root, 1280, 960))
        self.assertAlmostEqual(initial_scale(1280, 960), float(self.scale(self.config.read_text())))

    def test_does_not_take_control_of_an_old_manual_or_auto_setting(self):
        for value in (1.4, 1.7, -1):
            with self.subTest(value=value):
                original = seed_text('"InstallConfigStore" {}', value)[0]
                self.config.write_text(original)
                self.marker.write_text('1\n')
                self.assertFalse(initialize(self.root, 1920, 1080))
                self.assertEqual(original, self.config.read_text())
                self.assertEqual('1', self.marker.read_text().strip())

    def test_client_resolution_opt_out_does_not_apply_a_native_scale(self):
        initialize(self.root, 1280, 720)
        option = f'"{NATIVE_RESOLUTION}"\t\t'
        original = seed_native_resolution(self.config.read_text())[0].replace(option + '"1"', option + '"0"')
        self.config.write_text(original)
        prior_marker = self.marker.read_text()
        self.assertFalse(initialize(self.root, 1920, 1080))
        self.assertEqual(original, self.config.read_text())
        self.assertEqual(prior_marker, self.marker.read_text())

    def test_fresh_client_gets_native_display_setting(self):
        self.assertTrue(initialize(self.root, 1280, 720))
        self.assertAlmostEqual(1.328156709, float(self.scale(self.config.read_text())))
        self.assertTrue(self.marker.exists())

    def test_current_automatic_record_does_not_count_as_a_user_choice(self):
        self.config.write_text('''"InstallConfigStore" {
"UI" { "display" { "Current" { "ScaleFactor" "0.948683321475982666" } } }
}''')
        self.assertTrue(initialize(self.root, 1280, 720))
        self.assertAlmostEqual(initial_scale(1280, 720), float(self.scale(self.config.read_text())))

    def test_existing_manual_scale_is_preserved_exactly(self):
        text = f'"InstallConfigStore" {{ "UI" {{ "display" {{ "{DISPLAY}" {{ "ScaleFactor" "1.7" }} }} }} }}'
        self.config.write_text(text)
        self.assertFalse(initialize(self.root, 1280, 720))
        self.assertEqual(text, self.config.read_text())
        self.assertTrue(self.marker.exists())

    def test_user_changes_after_initialization_survive_restart_and_resolution_change(self):
        initialize(self.root, 1280, 720)
        text = self.config.read_text().replace(self.scale(self.config.read_text()), '1.6')
        self.config.write_text(text)
        self.assertFalse(initialize(self.root, 1920, 1080))
        self.assertEqual(text, self.config.read_text())
        self.assertEqual('user', self.marker.read_text().strip())

    def test_user_returning_to_auto_does_not_get_the_default_again(self):
        initialize(self.root, 1280, 720)
        text = '"InstallConfigStore" { "UI" { "display" { "Current" { "ScaleFactor" "0.95" } } } }'
        self.config.write_text(text)
        self.assertFalse(initialize(self.root, 1280, 720))
        self.assertEqual(text, self.config.read_text())

    def test_existing_choices_for_other_displays_are_also_preserved(self):
        text = '"InstallConfigStore" { "UI" { "display" { "External: other" { "ScaleFactor" "-1" } } } }'
        self.assertEqual((text, False), seed_text(text, 1.328))

    def test_unrelated_settings_comments_and_escaped_strings_keep_their_bytes(self):
        text = r'''// Keep this comment
"InstallConfigStore" {
"Software" { "Valve" { "Steam" { "keep" "quoted \"text\" and { braces }" } } }
"UI" { // comment inside UI
"other" "unchanged"
}
}'''
        updated, changed = seed_text(text, 1.328)
        self.assertTrue(changed)
        self.assertAlmostEqual(1.328, float(self.scale(updated)))
        self.assertIn('"other" "unchanged"', updated)
        self.assertIn('"keep" "quoted \\\"text\\\" and { braces }"', updated)
        self.assertIn('// comment inside UI', updated)
        at = parse(text).get('InstallConfigStore').get('UI').end
        self.assertEqual(text, updated[:at] + updated[at + len(updated) - len(text):])

    def test_invalid_config_is_never_rewritten_or_marked_initialized(self):
        for text in ('"InstallConfigStore" {', 'garbage', '"InstallConfigStore" { "UI" "bad" }'):
            self.config.write_text(text)
            with self.assertRaises(ValueError):
                initialize(self.root, 1280, 720)
            self.assertEqual(text, self.config.read_text())
            self.assertFalse(self.marker.exists())

    def test_invalid_output_size_is_rejected(self):
        with self.assertRaises(ValueError):
            initialize(self.root, 0, 720)
        self.assertFalse(self.config.exists())
        self.assertFalse(self.marker.exists())


class SteamNativeResolutionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.config = self.root / 'config/config.vdf'
        self.config.parent.mkdir()
        self.marker = self.config.with_name('droiddeck-native-resolution-initialized')

    def native(self, text):
        return parse(text).get('InstallConfigStore').get('Gamescope').get(NATIVE_RESOLUTION)

    def test_fresh_client_renders_at_the_session_size(self):
        self.assertTrue(initialize_native_resolution(self.root))
        self.assertEqual('1', self.native(self.config.read_text()))
        self.assertTrue(self.marker.exists())

    def test_existing_client_gets_it_once_beside_its_settings(self):
        text = '"InstallConfigStore"\n{\n\t"Gamescope"\n\t{\n\t\t"HDREnabled"\t\t"1"\n\t}\n}\n'
        self.config.write_text(text)
        self.assertTrue(initialize_native_resolution(self.root))
        updated = self.config.read_text()
        self.assertEqual('1', self.native(updated))
        self.assertEqual('1', parse(updated).get('InstallConfigStore').get('Gamescope').get('HDREnabled'))

    def test_users_choice_is_kept(self):
        text = f'"InstallConfigStore" {{ "Gamescope" {{ "{NATIVE_RESOLUTION}" "0" }} }}'
        self.assertEqual((text, False), seed_native_resolution(text))

    def test_turning_it_off_after_initialization_survives_restart(self):
        initialize_native_resolution(self.root)
        text = self.config.read_text().replace('"1"', '"0"')
        self.config.write_text(text)
        self.assertFalse(initialize_native_resolution(self.root))
        self.assertEqual(text, self.config.read_text())

    def test_ui_scale_and_native_resolution_seed_the_same_config(self):
        initialize(self.root, 2340, 1080)
        initialize_native_resolution(self.root)
        text = self.config.read_text()
        self.assertEqual('1', self.native(text))
        self.assertIsNotNone(parse(text).get('InstallConfigStore').get('UI').get('display').get(DISPLAY))

    def test_invalid_config_is_never_rewritten_or_marked_initialized(self):
        for text in ('"InstallConfigStore" {', '"InstallConfigStore" { "Gamescope" "bad" }'):
            self.config.write_text(text)
            with self.assertRaises(ValueError):
                initialize_native_resolution(self.root)
            self.assertEqual(text, self.config.read_text())
            self.assertFalse(self.marker.exists())


class SteamScreensaverTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.config = self.root / 'config/config.vdf'
        self.config.parent.mkdir()
        self.marker = self.config.with_name('droiddeck-screensaver-initialized')

    def in_game(self, text):
        return parse(text).get('InstallConfigStore').get('Customization').get('Screensaver').get('WhileInGame')

    def test_fresh_client_shows_no_screensaver_over_a_game(self):
        self.assertTrue(initialize_screensaver(self.root))
        self.assertEqual('0', self.in_game(self.config.read_text()))
        self.assertTrue(self.marker.exists())

    def test_it_goes_beside_the_screensaver_the_user_picked(self):
        text = ('"InstallConfigStore"\n{\n\t"Customization"\n\t{\n\t\t"Screensaver"\n\t\t{\n'
                '\t\t\t"CurrentScreensaver"\t\t"steam-bouncinglogo"\n\t\t}\n\t}\n}\n')
        updated, changed = seed_no_screensaver_in_game(text)
        self.assertTrue(changed)
        screensaver = parse(updated).get('InstallConfigStore').get('Customization').get('Screensaver')
        self.assertEqual('steam-bouncinglogo', screensaver.get('CurrentScreensaver'))
        self.assertEqual('0', screensaver.get('WhileInGame'))
        self.assertIn('\t\t\t"WhileInGame"\t\t"0"\n\t\t}\n', updated)

    def test_fresh_client_gets_the_bouncing_logo(self):
        self.assertTrue(initialize_screensaver_choice(self.root))
        screensaver = parse(self.config.read_text()).get('InstallConfigStore').get('Customization').get('Screensaver')
        self.assertEqual('steam-bouncinglogo', screensaver.get('CurrentScreensaver'))
        self.assertTrue(self.config.with_name('droiddeck-screensaver-choice-initialized').exists())

    def test_a_screensaver_already_picked_is_kept(self):
        text = '"InstallConfigStore" { "Customization" { "Screensaver" { "CurrentScreensaver" "other" } } }'
        self.assertEqual((text, False), seed_bouncing_logo(text))

    def test_users_choice_is_kept(self):
        text = '"InstallConfigStore" { "Customization" { "Screensaver" { "WhileInGame" "1" } } }'
        self.assertEqual((text, False), seed_no_screensaver_in_game(text))

    def test_turning_it_back_on_survives_restart(self):
        initialize_screensaver(self.root)
        text = '"InstallConfigStore" { "Customization" { } }'
        self.config.write_text(text)
        self.assertFalse(initialize_screensaver(self.root))
        self.assertEqual(text, self.config.read_text())

    def test_every_seeded_setting_lands_in_one_valid_config(self):
        initialize(self.root, 2340, 1080)
        initialize_native_resolution(self.root)
        initialize_screensaver(self.root)
        store = parse(self.config.read_text()).get('InstallConfigStore')
        self.assertIsNotNone(store.get('UI').get('display').get(DISPLAY))
        self.assertEqual('1', store.get('Gamescope').get(NATIVE_RESOLUTION))
        self.assertEqual('0', store.get('Customization').get('Screensaver').get('WhileInGame'))

    def test_invalid_config_is_never_rewritten_or_marked_initialized(self):
        for text in ('"InstallConfigStore" {', '"InstallConfigStore" { "Customization" "bad" }',
                     '"InstallConfigStore" { "Customization" { "Screensaver" "bad" } }'):
            self.config.write_text(text)
            with self.assertRaises(ValueError):
                initialize_screensaver(self.root)
            self.assertEqual(text, self.config.read_text())
            self.assertFalse(self.marker.exists())


LOGIN_USERS = '''"users"
{
\t"76561198000000001"
\t{
\t\t"AccountName"\t\t"old"
\t\t"MostRecent"\t\t"0"
\t}
\t"76561198000000002"
\t{
\t\t"AccountName"\t\t"current"
\t\t"MostRecent"\t\t"1"
\t}
}
'''

LOCAL_CONFIG = '''"UserLocalConfigStore"
{
\t"apps"
\t{
\t\t"24740"
\t\t{
\t\t\t"CDDialog"\t\t"1"
\t\t}
\t}
}
'''


class SteamGameResolutionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / 'config').mkdir()
        (self.root / 'config/loginusers.vdf').write_text(LOGIN_USERS)
        self.config = self.root / 'userdata/39734274/config/localconfig.vdf'
        self.config.parent.mkdir(parents=True)
        self.config.write_text(LOCAL_CONFIG)
        (self.root / 'userdata/39734273/config').mkdir(parents=True)
        self.marker = self.config.with_name('droiddeck-game-resolution-initialized')

    def setting(self):
        gamescope = parse(self.config.read_text()).get('UserLocalConfigStore').get('Gamescope')
        return gamescope.get('GameResolutionGlobal') if gamescope is not None else None

    def test_games_get_720_lines_in_the_session_shape_never_narrower_than_16_9(self):
        self.assertEqual('1280x720', game_resolution(1920, 1080))
        self.assertEqual('1600x720', game_resolution(2400, 1080))
        self.assertEqual('1280x720', game_resolution(1920, 1200))
        self.assertIsNone(game_resolution(1280, 720))
        self.assertIsNone(game_resolution(1080, 1920))

    def test_the_signed_in_account_gets_it_as_steam_writes_it(self):
        self.assertTrue(initialize_game_resolution(self.root, 1920, 1080))
        self.assertEqual('1280x720', self.setting())
        self.assertTrue(self.config.read_text().endswith(
            '\t}\n\t"Gamescope"\n\t{\n\t\t"GameResolutionGlobal"\t\t"1280x720"\n\t}\n}\n'))
        self.assertEqual('1280x720\n', self.marker.read_text())
        self.assertFalse((self.root / 'userdata/39734273/config/localconfig.vdf').exists())

    def test_it_goes_beside_other_gamescope_settings(self):
        self.config.write_text('"UserLocalConfigStore"\n{\n\t"Gamescope"\n\t{\n\t\t"Other"\t\t"1"\n\t}\n}\n')
        initialize_game_resolution(self.root, 1920, 1080)
        gamescope = parse(self.config.read_text()).get('UserLocalConfigStore').get('Gamescope')
        self.assertEqual(('1', '1280x720'), (gamescope.get('Other'), gamescope.get('GameResolutionGlobal')))

    def test_users_choice_is_kept(self):
        self.config.write_text('"UserLocalConfigStore"\n{\n\t"Gamescope"\n\t{\n\t\t"GameResolutionGlobal"\t\t"Native"\n\t}\n}\n')
        self.assertFalse(initialize_game_resolution(self.root, 1920, 1080))
        self.assertEqual('Native', self.setting())
        self.assertEqual('1\n', self.marker.read_text())

    def test_a_later_change_survives_restart(self):
        initialize_game_resolution(self.root, 1920, 1080)
        self.config.write_text(LOCAL_CONFIG)
        self.assertFalse(initialize_game_resolution(self.root, 1920, 1080))
        self.assertIsNone(self.setting())

    def test_retried_until_the_session_is_larger_than_720p_and_the_account_has_a_config(self):
        self.assertFalse(initialize_game_resolution(self.root, 1280, 720))
        self.assertFalse(self.marker.exists())
        self.config.unlink()
        self.assertFalse(initialize_game_resolution(self.root, 1920, 1080))
        self.assertFalse(self.marker.exists())
        self.config.write_text(LOCAL_CONFIG)
        self.assertTrue(initialize_game_resolution(self.root, 1920, 1080))

    def test_no_account_is_guessed(self):
        (self.root / 'config/loginusers.vdf').unlink()
        self.assertIsNone(account_dir(self.root))
        self.assertFalse(initialize_game_resolution(self.root, 1920, 1080))
        self.assertIsNone(self.setting())

    def test_invalid_config_is_never_rewritten_or_marked_initialized(self):
        text = '"UserLocalConfigStore"\n{\n\t"Gamescope" "bad"\n}\n'
        self.config.write_text(text)
        with self.assertRaises(ValueError):
            initialize_game_resolution(self.root, 1920, 1080)
        self.assertEqual(text, self.config.read_text())
        self.assertFalse(self.marker.exists())
