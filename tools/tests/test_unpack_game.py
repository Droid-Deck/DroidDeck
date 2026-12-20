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

    def unpack(self, status=0):
        env = dict(os.environ, STEAM_COMPAT_INSTALL_PATH=str(self.game), SteamAppId="42")
        result = subprocess.run(["bash", str(UNPACK)], env=env, capture_output=True, text=True)
        self.assertEqual(status, result.returncode, result.stderr)
        return result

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

    def test_a_run_cut_short_leaves_no_partial_file_for_a_new_build_to_keep(self):
        self.manifest("101")
        self.pack("100")
        (self.game / ".droiddeck-unpack.tmp/data").mkdir(parents=True)
        (self.game / ".droiddeck-unpack.tmp/data/a.pak").write_text("orig")
        self.unpack()
        self.assertEqual("original", (self.game / "data/a.pak").read_text())
        self.assertEqual(["Game.exe", "data"], sorted(os.listdir(self.game)))

    def test_a_broken_archive_stays_for_the_next_start_and_stops_the_launch(self):
        self.manifest("100")
        (self.game / ".droiddeck-packed.tar.zst").write_bytes(b"not zstd")
        result = self.unpack(status=1)
        self.assertIn("failed", result.stderr)
        self.assertTrue((self.game / ".droiddeck-packed.tar.zst").exists())
        self.assertFalse((self.game / ".droiddeck-unpack.tmp").exists())

    def test_a_folder_where_a_packed_file_belongs_keeps_the_archive(self):
        self.manifest("100")
        self.pack("100")
        (self.game / "data/a.pak").mkdir()
        self.unpack(status=1)
        self.assertTrue((self.game / "data/a.pak").is_dir())
        self.assertEqual([], os.listdir(self.game / "data/a.pak"))
        self.assertTrue((self.game / ".droiddeck-packed.tar.zst").is_file())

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
            ("Machlator", compat.MAC_LAUNCHER_SH, "dd_game_cpus\n"),
        ):
            with self.subTest(name):
                unpack = script.index(compat.DD_UNPACK_GAME)
                self.assertLess(script.index("verb=$1; shift"), unpack)
                self.assertLess(unpack, script.index(run))

    @unittest.skipUnless(os.name == "posix" and shutil.which("sh"), "needs sh")
    def test_a_packed_game_does_not_start_when_it_cannot_be_unpacked(self):
        compat = load_compat()
        with tempfile.TemporaryDirectory() as game, tempfile.TemporaryDirectory() as bin_dir:
            helper = Path(bin_dir, "droiddeck-unpack-game")
            helper.write_text("#!/bin/sh\nexit 1\n")
            helper.chmod(0o755)
            hook = compat.DD_UNPACK_GAME.replace("/usr/local/bin/droiddeck-unpack-game", str(helper))
            self.assertNotEqual(compat.DD_UNPACK_GAME, hook)
            script = "verb=run\n" + hook + "echo started\n"
            env = dict(os.environ, STEAM_COMPAT_INSTALL_PATH=game)
            started = subprocess.run(["sh", "-c", script], env=env, capture_output=True, text=True)
            self.assertEqual((0, "started\n"), (started.returncode, started.stdout))
            Path(game, ".droiddeck-packed.tar.zst").write_bytes(b"x")
            stopped = subprocess.run(["sh", "-c", script], env=env, capture_output=True, text=True)
            self.assertEqual((1, ""), (stopped.returncode, stopped.stdout))


if __name__ == "__main__":
    unittest.main()
