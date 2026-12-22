import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-downloads"


class DesktopDownloadsTest(unittest.TestCase):
    def run_script(self, home, shim=None, shared=None, check=True):
        env = dict(os.environ, HOME=str(home))
        env.pop("DD_SHARED_STORAGE", None)
        if shared is not None:
            env["DD_SHARED_STORAGE"] = shared
        if shim:
            env["PATH"] = f"{shim}:{env['PATH']}"
        subprocess.run(["bash", str(SCRIPT)], env=env, check=check)

    def make_home(self, temp):
        home = Path(temp) / "home"
        for name in ("Download", "Documents"):
            (home / "Storage" / name).mkdir(parents=True)
        return home

    def test_links_to_the_android_folders_are_made(self):
        with tempfile.TemporaryDirectory() as temp:
            home = self.make_home(temp)
            self.run_script(home)
            self.assertEqual(str(home / "Storage/Download"), os.readlink(home / "Downloads"))
            self.assertEqual(str(home / "Storage/Documents"), os.readlink(home / "Documents"))

    def test_an_empty_folder_is_replaced_by_the_link(self):
        with tempfile.TemporaryDirectory() as temp:
            home = self.make_home(temp)
            (home / "Downloads").mkdir()
            self.run_script(home)
            self.assertEqual(str(home / "Storage/Download"), os.readlink(home / "Downloads"))

    def test_a_folder_with_files_is_left_as_it_is(self):
        for name in ("game.zip", ".hidden"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temp:
                home = self.make_home(temp)
                (home / "Downloads").mkdir()
                (home / "Downloads" / name).write_text("kept")
                self.run_script(home)
                self.assertFalse((home / "Downloads").is_symlink())
                self.assertEqual("kept", (home / "Downloads" / name).read_text())
                self.assertEqual([], list((home / "Storage/Download").iterdir()))
                self.assertEqual(str(home / "Storage/Documents"), os.readlink(home / "Documents"))
                self.assertEqual(["Documents", "Downloads", "Storage"], sorted(p.name for p in home.iterdir()))

    def test_working_links_are_kept(self):
        with tempfile.TemporaryDirectory() as temp:
            home = self.make_home(temp)
            self.run_script(home)
            before = os.lstat(home / "Downloads").st_ino
            self.run_script(home)
            self.assertEqual(before, os.lstat(home / "Downloads").st_ino)

    def test_what_a_program_puts_in_a_link_s_place_is_never_removed(self):
        for phone in (True, False):
            with self.subTest(phone=phone), tempfile.TemporaryDirectory() as temp:
                home = self.make_home(temp) if phone else Path(temp) / "home"
                home.mkdir(exist_ok=True)
                os.symlink("/storage/emulated/0/old", home / "Downloads")
                shim = Path(temp) / "bin"
                shim.mkdir()
                for tool in ("rm", "mktemp"):
                    (shim / tool).write_text(f'#!/bin/bash\nif mkdir "{temp}/once" 2>/dev/null; then echo kept > "{temp}/file"; '
                                             f'/bin/mv -fT "{temp}/file" "{home}/Downloads"; fi\nexec /usr/bin/{tool} "$@"\n')
                    (shim / tool).chmod(0o755)
                self.run_script(home, shim, check=False)
                self.assertTrue((Path(temp) / "once").is_dir())
                self.assertEqual("kept\n", (home / "Downloads").read_text())
                self.assertEqual([], [p.name for p in home.iterdir() if p.name.startswith(".")])

    def test_links_that_name_the_folder_but_cannot_be_walked_are_made_again(self):
        with tempfile.TemporaryDirectory() as temp:
            home = self.make_home(temp)
            for link in ("Downloads", "Documents"):
                os.symlink(str(Path(temp) / "gone"), home / link)
            shim = Path(temp) / "bin"
            shim.mkdir()
            (shim / "readlink").write_text(
                '#!/bin/bash\ncase "${@: -1}" in\n'
                f'  "{home}/Downloads") echo "{home}/Storage/Download" ;;\n'
                f'  "{home}/Documents") echo "{home}/Storage/Documents" ;;\n'
                '  *) exec /usr/bin/readlink "$@" ;;\nesac\n')
            (shim / "readlink").chmod(0o755)
            self.run_script(home, shim)
            for link, folder in (("Downloads", "Download"), ("Documents", "Documents")):
                self.assertEqual(str(home / "Storage" / folder), os.readlink(home / link))
                self.assertTrue((home / link / ".").is_dir())
            self.assertEqual([], sorted(p.name for p in home.iterdir() if ".old." in p.name))

    def test_links_to_phone_storage_become_home_folders_when_it_is_not_mounted(self):
        with tempfile.TemporaryDirectory() as temp:
            home = self.make_home(temp)
            (home / "Storage/Download/phone.txt").write_text("phone")
            self.run_script(home)
            os.unlink(home / "Documents")
            os.symlink("/storage/emulated/0/Documents", home / "Documents")
            self.run_script(home, shared="0")
            for link in ("Downloads", "Documents"):
                self.assertFalse((home / link).is_symlink())
                self.assertEqual([], list((home / link).iterdir()))
            self.assertTrue((home / "Storage/Download/phone.txt").is_file())

    def test_other_links_and_folders_stay_when_storage_is_not_mounted(self):
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp) / "home"
            (home / "Documents").mkdir(parents=True)
            (home / "Documents/note.txt").write_text("mine")
            elsewhere = Path(temp) / "elsewhere"
            elsewhere.mkdir()
            os.symlink(str(elsewhere), home / "Downloads")
            self.run_script(home, shared="0")
            self.assertEqual(str(elsewhere), os.readlink(home / "Downloads"))
            self.assertEqual("mine", (home / "Documents/note.txt").read_text())

    def test_links_to_an_sd_card_stay_when_storage_is_not_mounted(self):
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp) / "home"
            home.mkdir()
            os.symlink("/storage/ABCD-1234/Download", home / "Downloads")
            self.run_script(home, shared="0")
            self.assertEqual("/storage/ABCD-1234/Download", os.readlink(home / "Downloads"))
            self.assertTrue((home / "Documents").is_dir())

    def test_a_missing_folder_is_made_again_when_storage_is_not_mounted(self):
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp) / "home"
            home.mkdir()
            self.run_script(home, shared="0")
            for link in ("Downloads", "Documents"):
                self.assertTrue((home / link).is_dir())
                self.assertFalse((home / link).is_symlink())

    def test_folders_link_to_phone_storage_again_when_it_is_mounted(self):
        with tempfile.TemporaryDirectory() as temp:
            home = self.make_home(temp)
            self.run_script(home, shared="0")
            self.run_script(home)
            self.assertEqual(str(home / "Storage/Download"), os.readlink(home / "Downloads"))
            self.assertEqual(str(home / "Storage/Documents"), os.readlink(home / "Documents"))


if __name__ == "__main__":
    unittest.main()
