import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile


spec = importlib.util.spec_from_file_location(
    'check_session_assets', Path(__file__).resolve().parents[1] / 'release/check_session_assets.py')
assets = importlib.util.module_from_spec(spec)
spec.loader.exec_module(assets)


class SessionAssetsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.overlay = self.root / 'overlay'
        self.helper = self.overlay / 'usr/local/bin/droiddeck-login1'
        self.helper.parent.mkdir(parents=True)
        self.helper.write_bytes(b'current helper')
        self.apk = self.root / 'app.apk'
        self.name = 'assets/linuxfs/usr/local/bin/droiddeck-login1'

    def test_generated_component_is_not_an_input_for_an_older_checkout(self):
        target = self.root / "app/src/main"
        overlay = self.root / "tools/linuxfs/overlay"
        source = self.root / "build/mali-xwayland/pin/unpacked/linuxfs/Xwayland"
        source.parent.mkdir(parents=True)
        source.write_bytes(b"private server")
        asset = "assets/linuxfs/Xwayland"
        with patch.object(assets, "source_assets", return_value={source: asset, self.helper: self.name}):
            assets.stage(target, overlay)
            self.assertFalse((target / asset).exists())
            self.assertEqual((target / self.name).read_bytes(), self.helper.read_bytes())
            (target / asset).write_bytes(source.read_bytes())
            assets.stage(target, overlay)
            self.assertFalse((target / asset).exists())
            (target / asset).write_bytes(b"unrelated content")
            with self.assertRaisesRegex(ValueError, "obsolete"):
                assets.stage(target, overlay)
            self.assertEqual((target / asset).read_bytes(), b"unrelated content")

    def test_missing_required_helper_rejects_cached_bundle(self):
        with ZipFile(self.apk, 'w') as package:
            package.writestr('classes.dex', b'classes')
        self.assertEqual(['missing ' + self.name], assets.check(self.apk, self.overlay))

    def test_apk_stage_and_check_still_require_the_component(self):
        with ZipFile(self.apk, 'w') as package:
            package.writestr(self.name, self.helper.read_bytes())
        with patch.object(assets, 'source_assets', side_effect=ValueError('bad component')) as inventory:
            with self.assertRaisesRegex(ValueError, 'bad component'):
                assets.stage(self.root / 'main', self.overlay)
            inventory.assert_called_once_with(self.overlay, materialize=True)
            inventory.reset_mock()
            with self.assertRaisesRegex(ValueError, 'bad component'):
                assets.check(self.apk, self.overlay)
            inventory.assert_called_once_with(self.overlay, materialize=True)

    def test_stale_helper_rejects_cached_bundle(self):
        with ZipFile(self.apk, 'w') as package:
            package.writestr(self.name, b'old helper')
        self.assertEqual(['stale ' + self.name], assets.check(self.apk, self.overlay))

    def test_current_helper_passes(self):
        with ZipFile(self.apk, 'w') as package:
            package.writestr(self.name, self.helper.read_bytes())
        self.assertEqual([], assets.check(self.apk, self.overlay))

    def test_shipped_helpers_are_extracted_at_session_start(self):
        self.assertEqual([], assets.check_extraction(assets.OVERLAY, assets.SESSION_FILES.read_text()))

    def test_bundled_helper_must_also_be_extracted(self):
        self.assertEqual(['not extracted at session start: usr/local/bin/droiddeck-login1'],
                         assets.check_extraction(self.overlay, ''))
        mapping = '"usr/local/bin/droiddeck-login1" to "usr/local/bin/droiddeck-login1"'
        self.assertEqual([], assets.check_extraction(self.overlay, mapping))

    def test_helper_extracted_under_another_name_counts(self):
        mapping = '"usr/local/bin/droiddeck-login1" to "usr/local/bin/login1"'
        self.assertEqual([], assets.check_extraction(self.overlay, mapping))
        mapping = '"usr/local/bin/droiddeck-login1" to "usr/local/bin/sub/login1"'
        self.assertEqual(['not extracted at session start: usr/local/bin/droiddeck-login1'],
                         assets.check_extraction(self.overlay, mapping))

    def test_stage_refreshes_a_changed_helper(self):
        target = self.root / 'main'
        assets.stage(target, self.overlay)
        self.helper.write_bytes(b'new helper')
        assets.stage(target, self.overlay)
        self.assertEqual(b'new helper', (target / self.name).read_bytes())
