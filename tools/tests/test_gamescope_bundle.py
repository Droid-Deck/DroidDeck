import io
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools/components'))
import gamescope_bundle as bundle


def archive(entries):
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode='w') as tar:
        for name, content in entries:
            info = tarfile.TarInfo(name)
            if content == 'dir':
                info.type = tarfile.DIRTYPE
                tar.addfile(info)
            elif content is None:
                info.type = tarfile.SYMTYPE
                info.linkname = '../../bin/sh'
                tar.addfile(info)
            else:
                info.size = len(content)
                tar.addfile(info, io.BytesIO(content))
    return subprocess.run(['zstd', '-q', '-c'], input=raw.getvalue(), capture_output=True, check=True).stdout


COMPLETE = [(name, name.encode()) for name in bundle.MEMBERS]


class GamescopeBundleTest(unittest.TestCase):
    def test_the_built_bundle_with_its_folders_is_accepted(self):
        folders = [('usr', 'dir'), ('usr/local', 'dir'), ('usr/local/bin', 'dir'), ('usr/lib', 'dir')]
        files = bundle.read(archive(folders + COMPLETE))
        self.assertEqual(set(files), set(bundle.MEMBERS))

    def test_a_folder_outside_the_bundle_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Unexpected'):
            bundle.read(archive([('usr/local/lib/droiddeck', 'dir')] + COMPLETE))

    def test_a_file_outside_the_bundle_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Unexpected'):
            bundle.read(archive(COMPLETE + [('usr/local/bin/droiddeck-session', b'replaced')]))

    def test_a_link_in_place_of_a_bundle_file_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Unexpected'):
            bundle.read(archive(COMPLETE[1:] + [(bundle.MEMBERS[0], None)]))

    def test_a_missing_marker_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'missing'):
            bundle.read(archive(COMPLETE[:2]))

    def test_extract_writes_only_the_bundle(self):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / 'gamescope.tzst'
            source.write_bytes(archive(COMPLETE))
            tree = Path(folder) / 'linuxfs'
            subprocess.run([sys.executable, str(ROOT / 'tools/components/gamescope_bundle.py'), str(source),
                            '--extract', str(tree)], check=True, capture_output=True)
            written = {p.relative_to(tree).as_posix() for p in tree.rglob('*') if p.is_file()}
            self.assertEqual(written, set(bundle.MEMBERS))


if __name__ == '__main__':
    unittest.main()
