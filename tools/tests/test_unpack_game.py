import importlib.machinery
import importlib.util
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
UNPACK = TOOLS / "linuxfs/overlay/usr/local/bin/droiddeck-unpack-game"
COMPAT = TOOLS / "linuxfs/overlay/usr/local/bin/steam-compatibility"


@unittest.skipUnless(os.name == "posix" and shutil.which("zstd") and shutil.which("tar") and shutil.which("bash"), "needs bash, tar and zstd")
class UnpackGameTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.apps = Path(temp.name) / "steamapps"
        self.game = self.apps / "common/Game"
        (self.game / "data").mkdir(parents=True)
        (self.game / "Game.exe").write_bytes(b"MZ")
        self.source = Path(temp.name) / "source"
        (self.source / "data").mkdir(parents=True)
        (self.source / "data/a.pak").write_text("original")
        (self.source / "data/b.pak").write_text("second")

    def pack(self, build):
        archive = self.game / ".droiddeck-packed.tar.zst"
        tar = subprocess.run(["tar", "-cf", "-", "-C", str(self.source), "data"], check=True, capture_output=True).stdout
        archive.write_bytes(subprocess.run(["zstd", "-q", "-c"], input=tar, check=True, capture_output=True).stdout)
        (self.game / ".droiddeck-packed.json").write_text(json.dumps({"build": build, "bytes": 14, "files": 2}))

    def manifest(self, build):
        (self.apps / "appmanifest_42.acf").write_text('"AppState"\n{\n\t"appid"\t\t"42"\n\t"buildid"\t\t"%s"\n}\n' % build)

    def unpack(self):
        env = dict(os.environ, STEAM_COMPAT_INSTALL_PATH=str(self.game), SteamAppId="42")
        return subprocess.run(["bash", str(UNPACK)], env=env, capture_output=True, text=True, check=True)

    def test_unpacks_and_drops_the_archive(self):
        self.manifest("100")
        self.pack("100")
        self.unpack()
        self.assertEqual("original", (self.game / "data/a.pak").read_text())
        self.assertEqual("second", (self.game / "data/b.pak").read_text())
        self.assertEqual(["Game.exe", "data"], sorted(os.listdir(self.game)))

    def test_a_leftover_from_a_cut_unpack_is_replaced_on_the_same_build(self):
        self.manifest("100")
        self.pack("100")
        (self.game / "data/a.pak").write_text("parti")
        self.unpack()
        self.assertEqual("original", (self.game / "data/a.pak").read_text())

    def test_a_file_an_update_wrote_is_kept(self):
        self.manifest("101")
        self.pack("100")
        (self.game / "data/a.pak").write_text("updated")
        self.unpack()
        self.assertEqual("updated", (self.game / "data/a.pak").read_text())
        self.assertEqual("second", (self.game / "data/b.pak").read_text())

    def test_a_broken_archive_stays_for_the_next_start(self):
        self.manifest("100")
        (self.game / ".droiddeck-packed.tar.zst").write_bytes(b"not zstd")
        result = self.unpack()
        self.assertIn("failed", result.stderr)
        self.assertTrue((self.game / ".droiddeck-packed.tar.zst").exists())

    def test_a_game_that_is_not_packed_is_left_alone(self):
        result = self.unpack()
        self.assertEqual("", result.stderr)


def load_compat():
    loader = importlib.machinery.SourceFileLoader("steam_compatibility", str(COMPAT))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
    loader.exec_module(module)
    return module


class LaunchersUnpackTest(unittest.TestCase):
    def test_every_game_launcher_unpacks_before_the_game_runs(self):
        compat = load_compat()
        for name, script, run in (
            ("ARM Proton", compat.launcher_sh(), "droiddeck-game-env"),
            ("installed Proton", compat.extra_wrapper_sh("proton"), "droiddeck-game-env"),
            ("FEX", compat.FEX_LAUNCHER_SH, "droiddeck-fex steam"),
        ):
            with self.subTest(name):
                unpack = script.index("/usr/local/bin/droiddeck-unpack-game ;;")
                self.assertLess(script.index("verb=$1; shift"), unpack)
                self.assertLess(unpack, script.index(run))


if __name__ == "__main__":
    unittest.main()
