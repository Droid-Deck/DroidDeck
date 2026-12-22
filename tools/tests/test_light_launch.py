"""The commands a Proton launch runs before the game go without Steam's overlay library; the game gets it."""
import contextlib
import io
import json
import os
import runpy
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
BIN = ROOT / "tools/linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))
GAME_ENV = runpy.run_path(str(BIN / "droiddeck-game-env"))
STORE = runpy.run_path(str(BIN / "droiddeck-store-launch"))
OVERLAY = "/steam/steamrtarm64/gameoverlayrenderer.so"
PRELOAD = "/none/libone.so:" + OVERLAY + ":/steam/bin32/gameoverlayrenderer.so"
LIBRARIES = "/card/Game/bin:/steam/linuxarm64"
STUB = '#!/bin/bash\nprintf "%s|%s|%s|%s\\n" "${0##*/}" "$LD_PRELOAD" "$LD_LIBRARY_PATH" "$DD_FULL_PRELOAD" >> "$SAID"\n'


class BattleNetTest(unittest.TestCase):
    def test_battlenet_starts_games_itself_so_it_gets_everything_back(self):
        light = {"HOME": "/root", "LD_PRELOAD": "/none/libone.so", "DD_FULL_PRELOAD": PRELOAD, "DD_FULL_LIBRARY_PATH": LIBRARIES}
        exe = "/x/compatdata/2596113170/pfx/drive_c/Program Files (x86)/Battle.net/Battle.net.exe"
        with mock.patch.dict(os.environ, light, clear=True), mock.patch("subprocess.call", return_value=0) as call:
            self.assertEqual(STORE["RAN"], STORE["main"]([exe, "--exec=launch WTCG"]))
        env = call.call_args.kwargs["env"]
        self.assertEqual((PRELOAD, LIBRARIES), (env["LD_PRELOAD"], env["LD_LIBRARY_PATH"]))
        self.assertNotIn("DD_FULL_PRELOAD", env)

    def test_an_ordinary_launch_of_battlenet_keeps_its_environment(self):
        for env in ({"LD_PRELOAD": "/a.so"}, {"LD_LIBRARY_PATH": "/b"}, {}):
            self.assertEqual(env, STORE["game_environment"](env))


@unittest.skipIf(os.name == "nt", "runs the wrapper with bash")
class WrapperTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.tmp = Path(self.dir.name)
        self.bin = self.tmp / "bin"
        self.tool = self.tmp / "tool"
        self.said = self.tmp / "said"
        self.bin.mkdir()
        self.tool.mkdir()

    def stub(self, name, more=""):
        path = self.bin / name
        path.write_text(STUB + more)
        path.chmod(0o755)

    def launch(self, entry="droiddeck-game-env", preload=PRELOAD, x86=False, flat=False, **env):
        for name in ("droiddeck-anticheat-scan", "droiddeck-game-env", "droiddeck-fex", "droiddeck-steamvr-game"):
            self.stub(name)
        self.stub("droiddeck-store-launch", "exit 0\n")
        self.stub("droiddeck-steamvr-flat", "exit %d\n" % (0 if flat else 1))
        if x86:
            (self.tool / "files/lib/wine/x86_64-unix").mkdir(parents=True)
        wrapper = self.tool / "droiddeck-proton-wrap"
        wrapper.write_text(COMPAT["extra_wrapper_sh"]("proton").replace("/usr/local/bin/", str(self.bin) + "/")
                           .replace("/usr/local/lib/", str(self.tmp) + "/lib/"))
        wrapper.chmod(0o755)
        base = {"PATH": os.defpath, "HOME": str(self.tmp), "SAID": str(self.said), "LD_LIBRARY_PATH": LIBRARIES,
                "STEAM_COMPAT_INSTALL_PATH": str(self.tmp / "game"), **env}
        if preload:
            base["LD_PRELOAD"] = preload
        (self.tmp / "game").mkdir()
        run = subprocess.run([str(wrapper), "waitforexitandrun", str(self.tmp / "game/game.exe")], env=base,
                             capture_output=True, text=True, timeout=20)
        self.assertEqual(run.returncode, 0, run.stderr)
        said = {}
        for line in self.said.read_text().splitlines():
            name, *rest = line.split("|")
            said[name] = rest
        return said

    def test_helpers_run_without_the_overlay_and_the_game_launcher_is_told(self):
        said = self.launch()
        for helper in ("droiddeck-store-launch", "droiddeck-steamvr-flat", "droiddeck-anticheat-scan"):
            self.assertEqual(said[helper], ["/none/libone.so", "", PRELOAD], helper)
        self.assertEqual(said["droiddeck-game-env"], ["/none/libone.so", "", PRELOAD])

    def test_other_ways_to_start_a_game_get_everything_back(self):
        self.assertEqual(self.launch(x86=True)["droiddeck-fex"], [PRELOAD, LIBRARIES, ""])

    def test_a_steamvr_game_gets_everything_back(self):
        self.assertEqual(self.launch(flat=True)["droiddeck-steamvr-game"], [PRELOAD, LIBRARIES, ""])

    def test_without_the_overlay_nothing_changes(self):
        self.assertEqual(self.launch(preload="/none/libone.so")["droiddeck-game-env"], ["/none/libone.so", LIBRARIES, ""])

    def test_steams_own_runtime_folders_stay_out_of_the_games_path(self):
        script = COMPAT["DD_LIGHT_SETUP"] + COMPAT["DD_LIBPATH_SETUP"] + "dd_light; dd_libpath; dd_light; dd_full; "
        out = subprocess.run(["bash", "-c", script + 'echo "$LD_LIBRARY_PATH|$LD_PRELOAD|$DD_FULL_PRELOAD"'], text=True,
                             env={"PATH": os.defpath, "LD_PRELOAD": PRELOAD,
                                  "LD_LIBRARY_PATH": "/steam/steamrtarm64:" + LIBRARIES}, capture_output=True, check=True)
        self.assertEqual(out.stdout, "%s|%s|\n" % (LIBRARIES, PRELOAD))


class GameEnvTest(unittest.TestCase):
    def test_the_launcher_gives_the_game_everything_back(self):
        with mock.patch.dict(os.environ, {"DD_FULL_PRELOAD": PRELOAD, "DD_FULL_LIBRARY_PATH": LIBRARIES}):
            env = GAME_ENV["full_env"](dict(os.environ, LD_PRELOAD="/none/libone.so"))
            self.assertNotIn("DD_FULL_PRELOAD", os.environ)
        self.assertEqual((env["LD_PRELOAD"], env["LD_LIBRARY_PATH"]), (PRELOAD, LIBRARIES))
        self.assertFalse([name for name in env if name.startswith("DD_FULL")])

    def test_a_launch_that_was_never_light_keeps_its_environment(self):
        self.assertEqual(GAME_ENV["full_env"]({"LD_PRELOAD": "a", "X": "1"}), {"LD_PRELOAD": "a", "X": "1"})

    @unittest.skipIf(os.name == "nt", "runs bash")
    def test_an_empty_library_path_stays_empty_and_a_missing_one_missing(self):
        script = COMPAT["DD_LIGHT_SETUP"] + 'dd_light; printf "%s," "${DD_FULL_LIBRARY_PATH-none}"; dd_full; printf %s "${LD_LIBRARY_PATH-none}"'
        for given, said in (({}, "none,none"), ({"LD_LIBRARY_PATH": ""}, ",")):
            out = subprocess.run(["bash", "-c", script], text=True, env={"PATH": os.defpath, "LD_PRELOAD": PRELOAD, **given},
                                 capture_output=True, check=True)
            self.assertEqual(out.stdout, said)
        with mock.patch.dict(os.environ, {}):
            self.assertEqual(GAME_ENV["full_env"]({"DD_FULL_LIBRARY_PATH": ""}), {"LD_LIBRARY_PATH": ""})


class SeenMachinesTest(unittest.TestCase):
    def test_a_library_is_read_again_only_after_it_changed(self):
        seen_machines = GAME_ENV["SeenMachines"]
        reads = []

        def machine(path):
            reads.append(Path(path).name)
            return 0xAA64
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(seen_machines.machine.__globals__, {"pe_machine": machine}):
            files = [Path(tmp) / name for name in ("a.dll", "b.dll")]
            for file in files:
                file.write_bytes(b"MZ")

            def look():
                reads.clear()
                seen = seen_machines(tmp)
                self.assertEqual([seen.machine(f.name, f) for f in files], [0xAA64] * 2)
                seen.save()
                return list(reads)
            self.assertEqual(look(), ["a.dll", "b.dll"])
            self.assertEqual(look(), [])
            stamp = files[1].stat()
            files[1].write_bytes(b"ZM")
            os.utime(files[1], ns=(stamp.st_atime_ns, stamp.st_mtime_ns + 1))
            self.assertEqual(look(), ["b.dll"])
            store = Path(tmp) / GAME_ENV["SEEN_MACHINES"]
            for broken in ("", "[]", json.dumps({"a.dll": 5, "b.dll": [1, 2]})):
                store.write_text(broken)
                self.assertEqual(look(), ["a.dll", "b.dll"], broken)


@unittest.skipIf(os.name == "nt", "needs fork")
class UpscalerScanTest(unittest.TestCase):
    def test_the_scan_for_the_menu_does_not_hold_up_the_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "game"
            (game / "sub").mkdir(parents=True)
            (game / "game.exe").write_bytes(b"")
            (game / "sub/nvngx_dlss.dll").write_bytes(b"")
            os.symlink(game, game / "loop")
            run = Path(tmp) / "run"
            run.mkdir()
            (run / "game").write_text("app=1\n")
            scope = GAME_ENV["upscale_settings"].__globals__
            gate, wait = os.pipe()[::-1]
            real = scope["upscale_scan"]

            def slow(exe):
                os.read(wait, 1)
                return real(exe)
            with mock.patch.dict(scope, {"UPSCALE_RUN": str(run), "upscale_scan": slow}), contextlib.redirect_stderr(io.StringIO()):
                env, notes = GAME_ENV["upscale_settings"]({}, "", str(game / "game.exe"), "400")
            self.assertEqual((env, notes), ({}, []))
            self.assertFalse((run / "game").exists(), "the last game's answer is not this one's")
            os.write(gate, b"x")
            for _ in range(200):
                if (run / "game").exists():
                    break
                subprocess.run(["sleep", "0.02"], check=True)
            self.assertEqual((run / "game").read_text(), "app=400\nfiles=nvngx_dlss.dll\nupscaler=0\nxess=0\n")

    def test_a_scan_that_ends_after_the_next_launch_writes_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            record = GAME_ENV["upscale_scan_record"]
            game = Path(tmp) / "game"
            (Path(tmp) / "launch").write_text("first")
            record("400", ["a.dll"], False, run=tmp, launch="first")
            self.assertIn("app=400", game.read_text())
            record("620", ["b.dll"], True, run=tmp)
            record("400", ["a.dll"], False, run=tmp, launch="first")
            self.assertIn("app=620", game.read_text())

    def test_every_folder_is_looked_at_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "bin").mkdir()
            (Path(tmp) / "bin/libxess.dll").write_bytes(b"")
            os.symlink(tmp, Path(tmp) / "bin/up")
            listed = []
            scan = os.scandir
            with mock.patch.object(os, "scandir", lambda folder: listed.append(os.path.realpath(folder)) or scan(folder)):
                self.assertEqual(GAME_ENV["upscale_scan"](tmp), ["libxess.dll"])
            self.assertEqual(sorted(listed), sorted({os.path.realpath(tmp), os.path.realpath(tmp + "/bin")}))


if __name__ == "__main__":
    unittest.main()
