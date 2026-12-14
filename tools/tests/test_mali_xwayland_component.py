import hashlib
import importlib.util
import io
import os
import shutil
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from zipfile import ZipFile, ZipInfo

spec = importlib.util.spec_from_file_location('mali_assets', Path(__file__).resolve().parents[1] / 'mali-xwayland/assets.py')
mali = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mali)


class MaliXwaylandComponentTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.local = self.root / 'component.zip'

    def fixture(self, names):
        with ZipFile(self.local, 'w') as archive:
            for name in names:
                entry = ZipInfo(name)
                entry.external_attr = 0o100644 << 16
                archive.writestr(entry, name.encode())
        data = self.local.read_bytes()
        return {'tag': 'mali-xwayland-r1', 'sha256': hashlib.sha256(data).hexdigest(), 'size': len(data)}

    def test_checked_in_native_sources_match_the_packaged_release(self):
        repo = Path(__file__).resolve().parents[2]
        pin = mali.read_release(repo)
        self.assertEqual(set(pin['inputs']), {'tools/mali-xwayland/arm64.ini',
                         'tools/mali-xwayland/mesa-26.0.8.patch', 'tools/mali-xwayland/xwayland-24.1.10.patch',
                         'tools/linuxfs/desktop/mesa-server-env.c'})
        for name in [*pin['inputs'], 'tools/mali-xwayland/release.json']:
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(repo / name, target)
        (self.root / 'tools/linuxfs/desktop/mesa-server-env.c').write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError, 'source changed'):
            mali.read_release(self.root)

    def test_verified_local_archive_primes_cache_and_repairs_stale_output_offline(self):
        pin = self.fixture(mali.MEMBERS)
        result = mali.assets(self.root, pin, self.local)
        self.assertEqual(set(result.values()), {'assets/' + name for name in mali.MEMBERS})
        path = next(iter(result))
        path.write_bytes(b'stale')
        self.local.unlink()
        with patch.object(mali, 'urlopen', side_effect=AssertionError('unexpected network request')):
            self.assertEqual(result, mali.assets(self.root, pin))
        self.assertEqual(result[path][7:].encode(), path.read_bytes())

    def test_inventory_works_with_empty_cache_and_unavailable_archive(self):
        pin = self.fixture(mali.MEMBERS)
        self.local.unlink()
        with patch.object(mali, 'urlopen', side_effect=AssertionError('inventory used the network')):
            paths = mali.assets(self.root, pin, self.local, materialize=False)
        self.assertEqual(set(paths.values()), {'assets/' + name for name in mali.MEMBERS})
        self.assertFalse((self.root / 'build').exists())

    def test_download_and_override_both_require_the_pinned_digest(self):
        pin = self.fixture(mali.MEMBERS)
        self.local.write_bytes(b'x' * pin['size'])
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            mali.assets(self.root, pin, self.local)
        with patch.object(mali, 'urlopen', return_value=io.BytesIO(self.local.read_bytes())):
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                mali.assets(self.root, pin)
        self.assertFalse((self.root / 'build').exists())

    def test_unexpected_and_missing_members_fail_even_with_valid_archive_digest(self):
        for names in [sorted(mali.MEMBERS)[1:], [*mali.MEMBERS, '../outside']]:
            with self.subTest(names=names):
                pin = self.fixture(names)
                with self.assertRaisesRegex(ValueError, 'members'):
                    mali.assets(self.root, pin, self.local)
        self.assertFalse((self.root / 'build').exists())

    def ci_fixture(self):
        pin = self.fixture(mali.MEMBERS)
        data = self.local.read_bytes()
        outer = io.BytesIO()
        with ZipFile(outer, 'w') as z:
            z.writestr(mali.BUNDLE, data)
            z.writestr('SHA256SUMS', b'ignored')
        archive = outer.getvalue()
        pin['pr_artifact'] = {'pr': 3964, 'id': 16661337900, 'size': len(archive),
                              'sha256': hashlib.sha256(archive).hexdigest()}
        self.actions = {'GITHUB_ACTIONS': 'true', 'GITHUB_REPOSITORY': 'Droid-Deck/DroidDeck',
                        'GITHUB_EVENT_NAME': 'pull_request', 'GITHUB_REF': 'refs/pull/3964/merge'}
        return pin, archive

    def test_pr_can_stage_the_pinned_artifact_after_release_404_and_reuse_it_offline(self):
        pin, archive = self.ci_fixture()
        missing = HTTPError('release', 404, 'missing', None, None)
        with patch.dict(os.environ, self.actions), patch.object(
                mali, 'urlopen', side_effect=[missing, io.BytesIO(archive)]) as fetch:
            result = mali.assets(self.root, pin)
            self.assertEqual(result, mali.assets(self.root, pin))
        self.assertEqual([call.args[0] for call in fetch.call_args_list], [
            'https://github.com/Droid-Deck/DroidDeck-Components/releases/download/mali-xwayland-r1/' + mali.BUNDLE,
            'https://nightly.link/Droid-Deck/DroidDeck-Components/actions/artifacts/16661337900.zip'])
        self.assertEqual(len(result), len(mali.MEMBERS))
        for source, target in result.items():
            self.assertEqual(source.read_bytes(), target.removeprefix('assets/').encode())

    def test_artifact_is_scoped_to_the_matching_pull_request(self):
        pin, _ = self.ci_fixture()
        for change in ({'GITHUB_ACTIONS': ''}, {'GITHUB_REPOSITORY': 'fork/DroidDeck'},
                       {'GITHUB_EVENT_NAME': 'push'}, {'GITHUB_EVENT_NAME': 'pull_request_target'},
                       {'GITHUB_REF': 'refs/pull/3965/merge'}, {'GITHUB_REF': 'refs/heads/main'}, {}):
            current = pin if change else self.fixture(mali.MEMBERS)
            missing = HTTPError('release', 404, 'missing', None, None)
            with self.subTest(change=change), patch.dict(os.environ, self.actions | change), \
                    patch.object(mali, 'urlopen', side_effect=missing) as fetch:
                with self.assertRaises(HTTPError):
                    mali.assets(self.root, current)
                fetch.assert_called_once()

    def test_pr_does_not_mask_bad_release_or_other_failures(self):
        pin, _ = self.ci_fixture()
        with patch.dict(os.environ, self.actions):
            with patch.object(mali, 'urlopen', side_effect=HTTPError('release', 403, 'denied', None, None)) as fetch:
                with self.assertRaises(HTTPError):
                    mali.assets(self.root, pin)
                fetch.assert_called_once()
            with patch.object(mali, 'urlopen', return_value=io.BytesIO(b'x' * pin['size'])) as fetch:
                with self.assertRaisesRegex(ValueError, 'SHA-256'):
                    mali.assets(self.root, pin)
                fetch.assert_called_once()
            with patch.object(mali, 'urlopen', return_value=io.BytesIO(self.local.read_bytes())) as fetch:
                self.assertTrue(mali.assets(self.root, pin))
                fetch.assert_called_once()

    def test_reject_bad_artifact_or_inner_zip_before_caching(self):
        pin, archive = self.ci_fixture()
        for kind in ('outer', 'oversize', 'inner', 'expired'):
            other = dict(pin)
            reply = archive
            if kind == 'outer':
                reply = b'x' * len(archive)
            elif kind == 'oversize':
                reply += b'x'
            elif kind == 'inner':
                other['sha256'] = '0' * 64
            missing = HTTPError('release', 404, 'missing', None, None)
            expired = HTTPError('artifact', 410, 'expired', None, None)
            with self.subTest(kind=kind), patch.dict(os.environ, self.actions), patch.object(
                    mali, 'urlopen', side_effect=[missing, expired if kind == 'expired' else io.BytesIO(reply)]) as fetch:
                with self.assertRaises(HTTPError if kind == 'expired' else ValueError) as err:
                    mali.assets(self.root, other)
                if kind == 'expired':
                    self.assertEqual(err.exception.code, 410)
                self.assertEqual(fetch.call_count, 2)
                self.assertFalse((self.root / 'build').exists())
