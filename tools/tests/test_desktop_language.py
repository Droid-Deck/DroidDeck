import hashlib
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[2]


def read(path):
    return path.read_text(encoding='utf-8')


BUILD = ROOT / 'tools/desktop-kde/build.sh'
WORKFLOW = ROOT / '.github/workflows/build-desktop-kde.yml'
UBUNTU = ROOT / 'tools/ubuntu'
UBUNTU_WORKFLOW = ROOT / '.github/workflows/build-ubuntu-runtime.yml'


class DesktopLanguageBuildTest(unittest.TestCase):
    def setUp(self):
        self.build = read(BUILD)

    def test_the_main_package_keeps_english_and_every_other_language_becomes_a_pack(self):
        loop = self.build.split('usr/share/locale/*/', 1)[1].split('rm -rf "$work/root/usr/share/doc"', 1)[0]
        self.assertIn("case $loc in en*) continue ;; esac", loop)
        self.assertIn('[ -d "$dir/LC_MESSAGES" ] || continue', loop)
        self.assertIn('desktop-kde-i18n-$loc.tar.zst', loop)
        self.assertIn('> "$out/desktop-kde.i18n.txt"', loop)
        self.assertIn('find "$work/root/usr/share/locale" -mindepth 1 -maxdepth 1 -type d ! -name \'en*\'',
                      self.build.split('i18n.txt"', 1)[1])

    def test_the_index_lines_carry_what_the_app_verifies(self):
        record = re.search(r"printf '%s %s %s\\n' \"\$loc\" \"\$\(sha256sum \"\$file\" \| cut -d' ' -f1\)\" \"\$\(stat -c %s \"\$file\"\)\"",
                           self.build)
        self.assertIsNotNone(record)
        line = 'de ' + 'a' * 64 + ' 262144'
        fields = line.split()
        self.assertEqual(3, len(fields))
        self.assertTrue(re.fullmatch(r'[0-9a-f]{64}', fields[1]))
        self.assertEqual(262144, int(fields[2]))

    def test_the_workflow_ships_the_index_and_the_packs(self):
        workflow = read(WORKFLOW)
        self.assertIn('out/desktop-kde.i18n.txt', workflow)
        self.assertEqual(1, len([line for line in workflow.splitlines()
                                 if line.strip() == 'out/desktop-kde-i18n-*.tar.zst']))
        release = workflow.split('gh release create', 1)[1]
        self.assertIn('out/desktop-kde.i18n.txt', release)
        self.assertIn('out/desktop-kde-i18n-*.tar.zst', release)


class UbuntuDesktopLanguageBuildTest(unittest.TestCase):
    def test_the_desktop_stage_installs_translations(self):
        setup = read(UBUNTU / 'setup.sh').split('[ "$stage" = desktop ]', 1)[1]
        keep = setup.index("path-exclude=/usr/share/locale/")
        self.assertLess(keep, setup.index('packages-desktop.txt'))
        self.assertIn('/etc/dpkg/dpkg.cfg.d/excludes', setup[keep:].splitlines()[0])
        self.assertIn('#d', setup[keep:].splitlines()[0])

    def test_language_packs_leave_the_desktop_pack_and_ship_beside_it(self):
        build = read(UBUNTU / 'build.sh')
        split = build.index('desktop-pack.py" i18n "$root" "$work/runtime.manifest" "$out" "$desktop_id"')
        self.assertLess(build.index('stage desktop'), split)
        self.assertLess(split, build.index('desktop-pack.py" pack'))
        workflow = read(UBUNTU_WORKFLOW)
        self.assertIn('out/*.i18n.txt', workflow)
        release = workflow.split('gh release create', 1)[1]
        self.assertIn('"out/$TAG-desktop.i18n.txt"', release)
        self.assertIn('out/$TAG-desktop-i18n-*.tar.zst', release)


@unittest.skipUnless(shutil.which('zstd') and shutil.which('tar'), 'needs tar and zstd')
class UbuntuDesktopLanguageSplitTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.root = self.tmp / 'root'
        self.out = self.tmp / 'out'
        self.out.mkdir()
        self.manifest = self.tmp / 'runtime.manifest'
        self.manifest.write_text('f\t5\t644\t1.1\tusr/share/locale/de/LC_MESSAGES/runtime.mo\n', encoding='utf-8')
        for rel in ['zh_CN/LC_MESSAGES/plasmashell.mo', 'zh_CN/LC_MESSAGES/kcm_regionandlang.mo',
                    'zh_CN/LC_MESSAGES/kwidgetsaddons6_qt.qm', 'de/LC_MESSAGES/runtime.mo', 'de/LC_MESSAGES/kwin.mo',
                    'en_GB/LC_MESSAGES/plasmashell.mo', 'sr@latin/LC_MESSAGES/plasmashell.mo']:
            path = self.root / 'usr/share/locale' / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(rel, encoding='utf-8')

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def split(self):
        subprocess.run([sys.executable, str(UBUNTU / 'desktop-pack.py'), 'i18n', str(self.root), str(self.manifest),
                        str(self.out), 'ubuntu-r2-desktop'], check=True, capture_output=True)

    def members(self, loc):
        listing = subprocess.run(['tar', '--zstd', '-tf', str(self.out / f'ubuntu-r2-desktop-i18n-{loc}.tar.zst')],
                                 check=True, capture_output=True, text=True).stdout
        return sorted(listing.split())

    def test_each_language_the_desktop_added_becomes_a_pack(self):
        self.split()
        self.assertEqual(['./usr/share/locale/zh_CN/LC_MESSAGES/kcm_regionandlang.mo',
                          './usr/share/locale/zh_CN/LC_MESSAGES/plasmashell.mo'], self.members('zh_CN'))
        self.assertEqual(['./usr/share/locale/de/LC_MESSAGES/kwin.mo'], self.members('de'))
        locale = self.root / 'usr/share/locale'
        self.assertFalse((locale / 'zh_CN/LC_MESSAGES/plasmashell.mo').exists())
        self.assertFalse((locale / 'de/LC_MESSAGES/kwin.mo').exists())

    def test_runtime_english_and_unindexable_files_stay_in_the_desktop_pack(self):
        self.split()
        locale = self.root / 'usr/share/locale'
        for rel in ['de/LC_MESSAGES/runtime.mo', 'zh_CN/LC_MESSAGES/kwidgetsaddons6_qt.qm',
                    'en_GB/LC_MESSAGES/plasmashell.mo', 'sr@latin/LC_MESSAGES/plasmashell.mo']:
            self.assertTrue((locale / rel).is_file(), rel)
        self.assertEqual(['ubuntu-r2-desktop-i18n-de.tar.zst', 'ubuntu-r2-desktop-i18n-zh_CN.tar.zst',
                          'ubuntu-r2-desktop.i18n.txt'], sorted(p.name for p in self.out.iterdir()))

    def test_the_index_lines_carry_what_the_app_verifies(self):
        self.split()
        lines = (self.out / 'ubuntu-r2-desktop.i18n.txt').read_text(encoding='utf-8').splitlines()
        self.assertEqual(['de', 'zh_CN'], [line.split()[0] for line in lines])
        for line in lines:
            loc, digest, size = line.split(' ')
            archive = self.out / f'ubuntu-r2-desktop-i18n-{loc}.tar.zst'
            self.assertEqual(hashlib.sha256(archive.read_bytes()).hexdigest(), digest)
            self.assertEqual(archive.stat().st_size, int(size))
            self.assertRegex(loc, r'^[A-Za-z_]+$')


if __name__ == '__main__':
    unittest.main()
