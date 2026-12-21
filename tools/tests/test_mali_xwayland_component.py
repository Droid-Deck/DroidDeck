import hashlib
import importlib.util
import io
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

    def test_official_release_download_is_cached(self):
        pin = self.fixture(mali.MEMBERS)
        url = 'https://github.com/Droid-Deck/DroidDeck-Components/releases/download/mali-xwayland-r1/' + mali.BUNDLE
        with patch.object(mali, 'urlopen', return_value=io.BytesIO(self.local.read_bytes())) as fetch:
            result = mali.assets(self.root, pin)
            self.assertEqual(result, mali.assets(self.root, pin))
        fetch.assert_called_once_with(url, timeout=60)
        self.assertEqual(len(result), len(mali.MEMBERS))

    def test_release_failure_never_fetches_an_alternate_archive(self):
        pin = self.fixture(mali.MEMBERS)
        for code in (403, 404):
            with self.subTest(code=code), patch.object(
                    mali, 'urlopen', side_effect=HTTPError('release', code, 'unavailable', None, None)) as fetch:
                with self.assertRaises(HTTPError):
                    mali.assets(self.root, pin)
                fetch.assert_called_once()
                self.assertFalse((self.root / 'build').exists())
