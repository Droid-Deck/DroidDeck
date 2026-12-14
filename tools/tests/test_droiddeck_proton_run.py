import os
import runpy
import tempfile
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
R = runpy.run_path(str(BIN / "droiddeck-proton-run"))


class AttachPrefixTest(unittest.TestCase):
    def test_the_games_own_prefix_is_found_whatever_it_is_named(self):
        with tempfile.TemporaryDirectory() as root:
            base = Path(root) / "steamapps" / "compatdata"
            signed = base / str(2876772396 - 2 ** 32) / "pfx"
            signed.mkdir(parents=True)
            found = R["prefix_folder"](root, 2876772396)
            self.assertEqual(found, str(signed.parent))

    def test_a_prefix_in_a_second_library_is_found(self):
        with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as library:
            os.makedirs(os.path.join(root, "steamapps"))
            prefix = Path(library) / "steamapps" / "compatdata" / "12345"
            (prefix / "pfx").mkdir(parents=True)
            (Path(root) / "steamapps" / "libraryfolders.vdf").write_text(
                '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n}' % library)
            self.assertEqual(R["prefix_folder"](root, 12345), str(prefix))

    def test_the_install_librarys_prefix_wins_over_a_stale_one(self):
        with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as library:
            os.makedirs(os.path.join(root, "steamapps"))
            (Path(root) / "steamapps" / "compatdata" / "12345" / "pfx").mkdir(parents=True)
            (Path(library) / "steamapps" / "compatdata" / "12345").mkdir(parents=True)
            (Path(library) / "steamapps" / "common" / "Game").mkdir(parents=True)
            (Path(library) / "steamapps" / "appmanifest_12345.acf").write_text(
                '"AppState" { "installdir" "Game" }')
            (Path(root) / "steamapps" / "libraryfolders.vdf").write_text(
                '"libraryfolders" { "0" { "path" "%s" } }' % library)
            self.assertEqual(R["prefix_folder"](root, 12345),
                             str(Path(library) / "steamapps" / "compatdata" / "12345"))

    def test_a_prefix_without_a_pfx_is_taken_too(self):
        with tempfile.TemporaryDirectory() as root:
            base = Path(root) / "steamapps" / "compatdata"
            plain = base / "2876772396"
            plain.mkdir(parents=True)
            self.assertEqual(R["prefix_folder"](root, 2876772396), str(plain))

    def test_a_never_used_prefix_is_the_one_to_create(self):
        with tempfile.TemporaryDirectory() as root:
            base = Path(root) / "steamapps" / "compatdata"
            self.assertEqual(R["prefix_folder"](root, 2876772396), str(base / "2876772396"))


if __name__ == "__main__":
    unittest.main()
