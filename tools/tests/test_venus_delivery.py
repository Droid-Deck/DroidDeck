import io
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
LIBRARY = 'assets/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so'
MANIFEST = 'assets/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json'
ICD = 'assets/venus/libvulkan_virtio.so'
SERVER = 'jniLibs/arm64-v8a/libvirgl_test_server.so'


@unittest.skipUnless(shutil.which('zstd'), 'zstd is required to exercise Venus bundle extraction')
class VenusDeliveryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.main = self.root / 'app/src/main'
        self.library = self.main / LIBRARY
        self.manifest = self.main / MANIFEST
        self.library.parent.mkdir(parents=True)
        self.manifest.parent.mkdir(parents=True)
        self.library.write_bytes(b'layer built from the current tree')
        self.manifest_bytes = (ROOT / 'tools/venus/layer/VkLayer_droiddeck_mali_compat.json').read_bytes()
        self.manifest.write_bytes(self.manifest_bytes)
        layer = self.root / 'tools/venus/layer'
        layer.mkdir(parents=True)
        (layer / 'VkLayer_droiddeck_mali_compat.json').write_bytes(self.manifest_bytes)
        shutil.copyfile(ROOT / 'tools/venus/build-layer.sh', layer.parent / 'build-layer.sh')

    def bundle(self, prefix='', padding=0):
        archive = self.root / 'venus.tar'
        with tarfile.open(archive, 'w') as stream:
            for name, content in {LIBRARY: b'old bundled layer', MANIFEST: b'old manifest',
                                  ICD: b'pinned Venus ICD', SERVER: b'pinned Android server'}.items():
                entry = tarfile.TarInfo(prefix + name)
                entry.size = len(content)
                stream.addfile(entry, io.BytesIO(content))
        with archive.open('ab') as stream:
            stream.write(b'\0' * padding)
        subprocess.run(['zstd', '-q', '-f', str(archive), '-o', str(self.root / 'venus.tzst')], check=True)

    def extract(self, caller):
        source = (ROOT / caller).read_text()
        lines = [line.strip() for line in source.splitlines()
                 if 'build-layer.sh' in line and ' extract ' in line]
        self.assertEqual(1, len(lines), caller)
        result = subprocess.run(['bash', '-c', lines[0]], cwd=self.root,
                                env=dict(os.environ, repo_root=str(self.root), TMPDIR=str(self.root),
                                         venus_archive=str(self.root / 'venus.tzst')),
                                capture_output=True, text=True)
        self.assertEqual([], list(self.root.glob('droiddeck-venus.*')))
        return result

    def test_ci_and_local_extraction_preserve_current_layer_from_both_tar_layouts(self):
        for caller in ('.github/workflows/build.yml', 'tools/build_local.sh'):
            for prefix in ('', './'):
                with self.subTest(caller=caller, prefix=prefix):
                    self.bundle(prefix)
                    result = self.extract(caller)
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(b'layer built from the current tree', self.library.read_bytes())
                    self.assertEqual(self.manifest_bytes, self.manifest.read_bytes())
                    self.assertEqual(b'pinned Venus ICD', (self.main / ICD).read_bytes())
                    self.assertEqual(b'pinned Android server', (self.main / SERVER).read_bytes())

    def test_valid_bundle_with_trailing_tar_padding_is_fully_decoded_before_extracting(self):
        self.bundle(padding=8 * 1024 * 1024)
        for caller in ('.github/workflows/build.yml', 'tools/build_local.sh'):
            with self.subTest(caller=caller):
                result = self.extract(caller)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(b'layer built from the current tree', self.library.read_bytes())
                self.assertEqual(self.manifest_bytes, self.manifest.read_bytes())
                self.assertEqual(b'pinned Venus ICD', (self.main / ICD).read_bytes())
                self.assertEqual(b'pinned Android server', (self.main / SERVER).read_bytes())

    def test_old_bundle_cannot_supply_a_missing_tree_built_layer(self):
        self.bundle()
        self.library.unlink()
        result = self.extract('tools/build_local.sh')
        self.assertNotEqual(0, result.returncode)
        self.assertFalse(self.library.exists())
        self.assertFalse((self.main / ICD).exists())

    def test_stale_manifest_is_rejected_before_extracting(self):
        self.bundle()
        self.manifest.write_bytes(b'stale manifest')
        result = self.extract('.github/workflows/build.yml')
        self.assertNotEqual(0, result.returncode)
        self.assertFalse((self.main / ICD).exists())

    def test_corrupt_bundle_fails_without_replacing_the_layer(self):
        (self.root / 'venus.tzst').write_bytes(b'not a zstd archive')
        result = self.extract('tools/build_local.sh')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(b'layer built from the current tree', self.library.read_bytes())
        self.assertEqual(self.manifest_bytes, self.manifest.read_bytes())

    def test_late_zstd_errors_do_not_extract_even_complete_tar_entries(self):
        self.bundle()
        archive = self.root / 'venus.tzst'
        data = archive.read_bytes()
        for corrupted in (data[:-4], data[:-1] + bytes([data[-1] ^ 0xff])):
            with self.subTest(archive_size=len(corrupted)):
                (self.main / ICD).unlink(missing_ok=True)
                (self.main / SERVER).unlink(missing_ok=True)
                archive.write_bytes(corrupted)
                result = self.extract('tools/build_local.sh')
                self.assertNotEqual(0, result.returncode)
                self.assertFalse((self.main / ICD).exists())
                self.assertFalse((self.main / SERVER).exists())
                self.assertEqual(b'layer built from the current tree', self.library.read_bytes())
                self.assertEqual(self.manifest_bytes, self.manifest.read_bytes())


if __name__ == '__main__':
    unittest.main()
