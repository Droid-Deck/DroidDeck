import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
from unittest import mock


SOURCE = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
_test_home = tempfile.TemporaryDirectory()
_old_home = os.environ.get("HOME")
os.environ["HOME"] = _test_home.name
try:
    INSTALLER = runpy.run_path(str(SOURCE / "droiddeck-native"))
    INSTALL = INSTALLER["install"]
    DIRECT = runpy.run_path(str(SOURCE / "droiddeck-native-run"))["direct_vulkan"]
finally:
    if _old_home is None:
        os.environ.pop("HOME", None)
    else:
        os.environ["HOME"] = _old_home
    _test_home.cleanup()
COMPAT = runpy.run_path(str(SOURCE / "steam-compatibility"))


@unittest.skipUnless(os.name == "posix", "Steam's Linux guest")
class NativeCompatibilityTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.home = Path(root.name)
        self.steam = self.home / "Steam"
        self.game = self.steam / "steamapps/common/Test Game"
        self.game.mkdir(parents=True)
        self.pkg = self.home / "package"
        (self.pkg / "lib").mkdir(parents=True)
        self.tool = self.steam / "compatibilitytools.d/DroidDeck Native"
        self.profile = json.loads(json.dumps(INSTALLER["PROFILES"]["10150"]))
        for lib in self.profile["libraries"]:
            (self.pkg / "lib" / lib).write_bytes(b"library")
        self.engine = self.pkg / "proto-native"
        self.engine.write_text('#!/bin/sh\ncat "$1/proto_uv.dat" > observed\n')
        self.exe = self.game / "prototypef.exe"
        self.exe.write_bytes(b"original")
        self.manifest = self.game.parents[1] / "appmanifest_10150.acf"
        self.manifest.write_text('"buildid" "19788432"')
        for name in ["art", "audio", "scripts"]:
            (self.game / name).mkdir()
        for name in ["proto_uv.dat", "movie.rcf", "info.p3d", "prototypeenginef.dll"]:
            (self.game / name).write_bytes(b"sample")

    def install(self):
        return INSTALL(self.steam, "10150", self.pkg)

    def test_catalog_and_local_probes_cannot_enable_steam(self):
        listings = INSTALLER["CATALOG"]["listings"]
        self.assertEqual(len(listings), 427)
        self.assertEqual(sum(len(g["ports"]) for g in listings), 478)
        self.assertEqual(set(INSTALLER["PROFILES"]), {"584400", "10150"})
        self.assertEqual(set(INSTALLER["APK_CORE"]), {"584400"})
        self.register()
        self.assertEqual((self.tool / "droiddeck-native.json").read_bytes(),
                         (SOURCE / "droiddeck-native.json").read_bytes())
        with mock.patch("urllib.request.urlopen") as fetch:
            with mock.patch.dict(os.environ, DDNATV_ROOT="/guest"):
                INSTALLER["ensure"](self.steam, "358360")
            fetch.assert_not_called()
        self.assertFalse((self.tool / "apps/358360/current").exists())
        with self.assertRaisesRegex(ValueError, "No approved"):
            INSTALL(self.steam, "358360", self.pkg, apk_core=True)

    def test_catalog_accepts_unavailable_ports_and_rejects_malformed_ones(self):
        load = INSTALLER["load_catalog"]
        catalog = json.loads((SOURCE / "droiddeck-native.json").read_text(encoding="utf8"))
        gone = [p for g in catalog["listings"] for p in g["ports"] if p["sha256"] is None]
        self.assertEqual(len(gone), 2)
        port = dict(repo="a/b", route="APK", sha256="0" * 64, bytes=1)
        path = self.home / "catalog.json"
        for bad in ({}, dict(port, sha256=None), dict(port, bytes=None), dict(port, bytes=-1), dict(port, repo=None)):
            catalog["listings"] = [dict(id="x", game="X", steam=[], ports=[bad])]
            path.write_text(json.dumps(catalog))
            with self.assertRaisesRegex(ValueError, "Invalid catalog port"):
                load(path)
        catalog["listings"] = [{}]
        path.write_text(json.dumps(catalog))
        with self.assertRaisesRegex(ValueError, "Invalid catalog listing"):
            load(path)

    def test_dispatch_checks_the_profile_it_would_install(self):
        self.register()
        (self.game / "SonicMania.exe").write_bytes(b"windows")
        (self.game / "Data.rsdk").write_bytes(b"fixture")
        (self.game.parents[1] / "appmanifest_584400.acf").write_text('"buildid" "3617885"')
        snap = self.tool / "droiddeck-native.json"
        catalog = json.loads(snap.read_text(encoding="utf8"))
        for spec in catalog["games"]["584400"].values():
            if isinstance(spec, dict):
                spec["sha256"] = {"Data.rsdk": hashlib.sha256(b"fixture").hexdigest()}
        args = ["waitforexitandrun", str(self.game / "SonicMania.exe")]
        for target, expected in (("SonicMania.exe", "Local host required"), ("Other.exe", "No native runtime")):
            catalog["games"]["584400"]["android"]["target"] = target
            snap.write_text(json.dumps(catalog))
            with mock.patch.dict(os.environ, DDNATV_ROOT="/guest"):
                self.assertIn(expected, self.route("584400", *args).stderr)
            self.assertFalse((self.tool / "apps/584400/current").exists())

    def test_system_graphics_leaves_the_native_engine_alone(self):
        game_env = runpy.run_path(str(SOURCE / "droiddeck-game-env"))["system_graphics_launch"]
        env = {"DROIDDECK_POWERVR_RUNTIME": "/missing", "STEAM_COMPAT_DATA_PATH": "/compatdata/10150"}
        command = [str(self.tool / "native-run"), "waitforexitandrun", str(self.exe)]
        self.assertEqual(game_env(command, env), (command, env))
        with self.assertRaisesRegex(ValueError, "missing system Vulkan component"):
            game_env(["/proton", *command[1:]], env)

    def test_nested_apk_checks_dependencies_and_cache(self):
        spec = dict(INSTALLER["GAMES"]["fheroes2"]["android"])
        def pack(files):
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as archive:
                for name, contents in files.items():
                    archive.writestr(name, contents)
            return buf.getvalue()
        def sha(data):
            return hashlib.sha256(data).hexdigest()
        contents = {n: n.encode() for n in INSTALLER["core_files"](spec)}
        apk = pack({"lib/arm64-v8a/" + n: b for n, b in contents.items()} | {"../bad": b"private"})
        data = pack({spec["member"]: apk})
        self.profile = dict(spec, libraries=[n for n in spec["libraries"] if n not in contents])
        host = self.home / spec["host_asset"]
        host.write_bytes(self.archive())
        spec.update(host_sha256=sha(host.read_bytes()), apk_sha256=sha(data),
                    member_sha256=sha(apk), core_sha256=sha(contents.pop(spec["core"])),
                    dependencies={n: sha(b) for n, b in contents.items()})
        with mock.patch.dict(os.environ, HOME=str(self.home)), mock.patch("urllib.request.urlopen") as fetch:
            fetch.return_value = io.BytesIO(data)
            for i in range(2):
                root = self.home / str(i)
                root.mkdir()
                INSTALLER["stage"](spec, host, root)
                self.assertEqual((root / "lib" / spec["core"]).read_text(), spec["core"])
                self.assertFalse((self.home / "bad").exists())
            self.assertEqual(fetch.call_count, 1)
            spec["dependencies"][next(iter(contents))] = "0" * 64
            with self.assertRaisesRegex(ValueError, "Unexpected APK"):
                INSTALLER["stage"](spec, host, self.pkg)

    def test_catalog_update_requires_pin_and_can_be_removed(self):
        script = SOURCE / "droiddeck-native"
        snap = SOURCE / "droiddeck-native.json"
        pin = hashlib.sha256(snap.read_bytes()).hexdigest()
        def run(*args):
            return subprocess.run(["python3", script, *args], env=dict(os.environ, HOME=str(self.home)),
                                  capture_output=True, text=True)
        path = self.home / ".local/share/droiddeck-native/runtime.json"
        self.assertNotEqual(run("--import-catalog", snap, "--sha256", "0" * 64).returncode, 0)
        self.assertFalse(path.exists())
        self.assertEqual(run("--import-catalog", snap, "--sha256", pin).returncode, 0)
        self.assertEqual(path.read_bytes(), snap.read_bytes())
        self.assertEqual(len(run("--list").stdout.splitlines()), 478)
        self.assertEqual(run("--bundled").returncode, 0)
        self.assertFalse(path.exists())

    def test_sdl_loader_does_not_use_mania_preloads(self):
        runner = runpy.run_path(str(SOURCE / "droiddeck-native-run"))
        with mock.patch.dict(os.environ, DDNATV_ROOT="/guest"), mock.patch("os.execve") as execute:
            runner["launch_bionic"](self.tool, self.tool / "sdl-host", self.game, sdl_core="libraptor.so")
        _, args, env = execute.call_args.args
        self.assertEqual(env["DD_GAME_LIBRARY"], "libraptor.so")
        self.assertNotIn("libfakeinput", args[2])
        self.assertNotIn("DD_ACTION_FD", env)

    def test_apk_game_identity_and_controller_modes(self):
        spec = INSTALLER["APK_CORE"]["584400"]
        for lib in spec["libraries"]:
            (self.pkg / "lib" / lib).write_bytes(b"fixture")
        (self.pkg / spec["engine"]).write_bytes(b"host")
        with self.assertRaisesRegex(ValueError, "Unexpected APK"):
            INSTALL(self.steam, "584400", self.pkg, apk_core=True)
        with self.assertRaisesRegex(ValueError, "Direct controller"):
            INSTALL(self.steam, "10150", self.pkg, direct_pad=True)
        with mock.patch.dict(spec, core_sha256=hashlib.sha256(b"fixture").hexdigest()):
            steam = INSTALL(self.steam, "584400", self.pkg, apk_core=True)
            direct = INSTALL(self.steam, "584400", self.pkg, apk_core=True, direct_pad=True)
            self.assertNotEqual(steam, direct)
            self.assertTrue(json.loads((direct / "profile.json").read_text())["direct_pad"])
            self.assertEqual(steam, INSTALL(self.steam, "584400", self.pkg, apk_core=True))

    def test_cloud_seed_requires_matching_account_and_synced_cache(self):
        seed = runpy.run_path(str(SOURCE / "droiddeck-native-run"))["import_mania_save"]
        (self.steam / "config").mkdir()
        (self.steam / "config/loginusers.vdf").write_text(
            '"76561197960265770" { "AccountName" "player" }')
        cache = self.steam / "userdata/42/584400"
        (cache / "remote").mkdir(parents=True)
        src = cache / "remote/SaveData.bin"
        data = b"x" * 65536
        meta = ('"SaveData.bin" { "root" "0" "syncstate" "1" "size" "65536" '
                '"sha" "' + hashlib.sha1(data).hexdigest() + '" }')
        (cache / "remotecache.vdf").write_text(meta)
        src.write_bytes(b"y" * 65536)
        self.assertFalse(seed(self.steam, "player", self.game))
        src.write_bytes(data)
        self.assertFalse(seed(self.steam, "another", self.game))
        (cache / "remotecache.vdf").write_text(meta.replace('"1"', '"0"'))
        self.assertFalse(seed(self.steam, "player", self.game))
        (cache / "remotecache.vdf").write_text(meta)
        self.assertTrue(seed(self.steam, "player", self.game))
        dest = self.game / "SaveData.bin"
        self.assertEqual(dest.read_bytes(), data)
        dest.write_bytes(b"local")
        self.assertFalse(seed(self.steam, "player", self.game))
        self.assertEqual(src.read_bytes(), data)
        self.assertNotEqual(src.stat().st_ino, dest.stat().st_ino)
        self.assertEqual(dest.read_bytes(), b"local")

    def test_first_launch_imports_only_pinned_game_library(self):
        spec = INSTALLER["APK_CORE"]["584400"]
        host = self.home / ".local/share/droiddeck-native/hosts/584400-host.tar.gz"
        host.parent.mkdir(parents=True)
        self.profile = dict(spec, libraries=[x for x in spec["libraries"] if x != "libGame.so"])
        host.write_bytes(self.archive())
        apk = io.BytesIO()
        with zipfile.ZipFile(apk, "w") as bundle:
            bundle.writestr("lib/arm64-v8a/libGame.so", b"core")
            bundle.writestr("../outside", b"ignored")
        raw = apk.getvalue()
        with mock.patch.dict(os.environ, HOME=str(self.home), DDNATV_ROOT="/guest"), \
                mock.patch("urllib.request.urlopen") as fetch, mock.patch.dict(spec, {
                    "host_sha256": hashlib.sha256(host.read_bytes()).hexdigest(),
                    "actions_engine_sha256": hashlib.sha256(b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00").hexdigest(),
                    "core_sha256": hashlib.sha256(b"core").hexdigest(),
                    "apk_sha256": hashlib.sha256(raw).hexdigest()}):
            fetch.return_value = io.BytesIO(b"invalid")
            with self.assertRaisesRegex(ValueError, "APK checksum"):
                INSTALLER["ensure"](self.steam, "584400")
            self.assertFalse(self.tool.exists())
            fetch.return_value = io.BytesIO(raw)
            release = INSTALLER["ensure"](self.steam, "584400")
            self.assertEqual((release / "lib/libGame.so").read_bytes(), b"core")
            self.assertTrue(json.loads((release / "profile.json").read_text())["steam_actions"])
            host.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "archive checksum"):
                INSTALLER["ensure"](self.steam, "584400")
            self.assertEqual(fetch.call_count, 2)

    def test_android_paths_and_loader(self):
        runner = runpy.run_path(str(SOURCE / "droiddeck-native-run"))
        convert = runner["android_path"]
        root = "/data/guest"
        binds = "/storage/shared:/mnt|/storage/card:/mnt/sd"
        self.assertEqual(convert("/mnt/sd/A B", root, binds), Path("/storage/card/A B"))
        self.assertEqual(convert("/mnt/sd2", root, binds), Path("/storage/shared/sd2"))
        self.assertEqual(convert("/data/guest/bin", root, binds), Path("/data/guest/bin"))
        with mock.patch.dict(os.environ, {"DDNATV_ROOT": root, "DDNATV_BINDS": binds,
                                          "LD_PRELOAD": "guest.so", "DISPLAY": ":1"}), mock.patch("os.execve") as execute:
            runner["launch_bionic"](self.tool, self.tool / "mania-host", self.game)
        shell, args, env = execute.call_args.args
        self.assertEqual(shell, "/system/bin/sh")
        self.assertIn('LD_PRELOAD="libnotag.so:libfakeinput.so"', args[2])
        self.assertIn("DroidDeck Native/lib", args[-2])
        self.assertNotIn("LD_PRELOAD", env)
        self.assertEqual(env["DISPLAY"], ":1")

    def test_mania_uses_private_working_directory_and_checks_data(self):
        profile = INSTALLER["PROFILES"]["584400"]
        exe = self.game / profile["target"]
        exe.write_bytes(b"windows")
        data = self.game / "Data.rsdk"
        data.write_bytes(b"fixture")
        (self.game / "Settings.ini").write_text("windows")
        (self.game.parents[1] / "appmanifest_584400.acf").write_text('"buildid" "3617885"')
        for name in profile["libraries"]:
            (self.pkg / "lib" / name).write_bytes(b"library")
        (self.pkg / profile["engine"]).write_text(
            '#!/bin/sh\nset -e\ntest "$#" = 0\ncat Data.rsdk > Settings.ini\n')
        release = INSTALL(self.steam, "584400", self.pkg)
        env = dict(os.environ, HOME=str(self.home), SteamAppId="584400")
        cmd = [self.tool / "native-run", "run", exe]
        result = subprocess.run(cmd, env=env, capture_output=True)
        self.assertIn(b"Unexpected Data.rsdk", result.stderr)
        verified = dict(profile, sha256={"Data.rsdk": hashlib.sha256(b"fixture").hexdigest()})
        (release / "profile.json").write_text(json.dumps(verified))
        subprocess.run(cmd, env=env, check=True)
        state = self.home / ".local/share/droiddeck-native/584400"
        self.assertEqual(next(state.glob("*/game/Settings.ini")).read_text(), "fixture")
        self.assertEqual((self.game / "Settings.ini").read_text(), "windows")
        self.assertEqual(exe.read_bytes(), b"windows")

    def archive(self, extra=None):
        output = io.BytesIO()
        names = [self.profile["engine"], *("lib/" + name for name in self.profile["libraries"])]
        if extra:
            names.append(extra)
        with tarfile.open(fileobj=output, mode="w:gz") as bundle:
            for name in names:
                item = tarfile.TarInfo(name)
                payload = b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00"
                item.size = len(payload)
                bundle.addfile(item, io.BytesIO(payload))
        return output.getvalue()

    def test_only_pinned_packages_download_and_reject_unexpected_files(self):
        ensure = INSTALLER["ensure"]
        with mock.patch("urllib.request.urlopen") as fetch:
            ensure(self.steam, "42")
            ensure(self.steam, "10150")
            fetch.assert_not_called()
            with mock.patch.dict(INSTALLER["PINS"], {}):
                for extra in ("../outside", "data.rcf", "proto-native", None):
                    archive = self.archive(extra)
                    sha = hashlib.sha256(archive).hexdigest()
                    INSTALLER["PINS"]["10150"] = ("test", "test.tar.gz", sha)
                    fetch.return_value = io.BytesIO(archive)
                    if extra:
                        with self.assertRaisesRegex(ValueError, "Unexpected"):
                            ensure(self.steam, "10150")
                        self.assertFalse(self.tool.exists())
                    else:
                        ensure(self.steam, "10150")
                        current = self.tool / "apps/10150/current"
                        self.assertTrue((current / "proto-native").is_file())
                        before = current.resolve()
                        fetch.return_value = io.BytesIO(b"truncated")
                        with self.assertRaisesRegex(ValueError, "checksum"):
                            ensure(self.steam, "10150")
                        self.assertEqual(current.resolve(), before)

    def test_game_holds_snapshot_guard_until_exit(self):
        import fcntl
        self.engine.write_text('#!/bin/sh\necho ready\nread input\n')
        release = self.install()
        self.profile["sha256"]["prototypeenginef.dll"] = hashlib.sha256(b"sample").hexdigest()
        (release / "profile.json").write_text(json.dumps(self.profile))
        import time
        guest = self.home / "guest"
        # A per-game HOME moves the game's own state, never the lock the app checks.
        own = self.home / "own"
        state = own / ".local/share/droiddeck-native"
        with subprocess.Popen([self.tool / "native-run", "run", self.exe], stdin=subprocess.PIPE,
                              env=dict(os.environ, HOME=str(own), DDNATV_ROOT=str(guest), SteamAppId="10150")) as proc:
            try:
                for _ in range(100):
                    if any("ready" in f.read_text() for f in state.glob("10150/*/console.log")):
                        break
                    time.sleep(.02)
                else:
                    self.fail("game did not start")
                with (guest / "root/.local/share/droiddeck-native/snapshot.lock").open("r+") as guard:
                    with self.assertRaises(BlockingIOError):
                        fcntl.lockf(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    proc.communicate(b"quit\n", timeout=3)
                    fcntl.lockf(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
            finally:
                if proc.poll() is None:
                    proc.kill()

    def register(self):
        COMPAT["register_native"](str(self.steam))
        adopted = COMPAT["adopt_extras"](str(self.tool.parent))
        self.assertEqual(adopted["droiddeck-native"], self.tool.name)

    def route(self, app, *args):
        env = dict(os.environ, HOME=str(self.home), SteamAppId=app)
        env.pop("DBUS_SESSION_BUS_ADDRESS", None)
        return subprocess.run([self.tool / "droiddeck-proton-wrap", *args],
                              capture_output=True, text=True, timeout=5, env=env)

    def test_unsupported_game_routes_before_game_env_without_remapping(self):
        self.register()
        self.register()
        for version in ("9", "11", "12-x86_64"):
            base = self.tool.parent / f"DroidDeck-Proton-{version}"
            (base / "files").mkdir(parents=True)
            if "x86" not in version:
                (base / "files/bin-arm64").mkdir()
            (base / "proton").touch()
            wrapper = base / "droiddeck-proton-wrap"
            wrapper.write_text('#!/bin/sh\necho ' + version + '\nprintf "%s\\n" "$@"\nexit 17\n')
            wrapper.chmod(0o755)
        arguments = ["waitforexitandrun", "/a game/game.exe", "a b", "--flag", "a&b"]
        result = self.route("42", *arguments)
        self.assertEqual(result.returncode, 17, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ["11", *arguments])
        self.assertIn("No native runtime for 42", result.stderr)
        self.assertFalse((self.steam / "config/config.vdf").exists())
        self.assertFalse((self.home / ".local/share/droiddeck-native").exists())

    def test_supported_launch_and_mismatched_build_choose_different_wrappers(self):
        self.register()
        release = self.install()
        self.profile["sha256"]["prototypeenginef.dll"] = hashlib.sha256(b"sample").hexdigest()
        (release / "profile.json").write_text(json.dumps(self.profile))
        valve = self.tool.parent / "droiddeck-proton-arm64/droiddeck-proton"
        valve.parent.mkdir()
        for wrapper in (valve, self.tool / "native-environment"):
            wrapper.write_text('#!/bin/sh\necho "${0##*/}"\n')
            wrapper.chmod(0o755)
        args = ["waitforexitandrun", str(self.exe)]
        self.assertEqual(self.route("10150", *args).stdout.strip(), "native-environment")
        self.manifest.write_text('"buildid" "2"')
        self.assertEqual(self.route("10150", *args).stdout.strip(), "droiddeck-proton")
        self.assertEqual(self.route("10150", "getcompatpath", "p").stdout.strip(), "droiddeck-proton")

    def test_invalid_effective_driver_falls_back_before_creating_state(self):
        runner = runpy.run_path(str(SOURCE / "droiddeck-native-run"))
        wrapper = self.tool.parent / "DroidDeck-Proton-11/droiddeck-proton-wrap"
        args = ["waitforexitandrun", str(self.exe), "--keep", "two words"]
        fakes = {"resolve_launch": lambda original: ("10150", self.pkg, {"direct_vulkan": True}, {}),
                 "direct_vulkan": mock.Mock(side_effect=ValueError("invalid per-game driver")),
                 "proton": lambda tools: wrapper}
        with mock.patch.dict(runner["main"].__globals__, fakes), mock.patch("os.execv") as execute, \
                mock.patch.dict(os.environ, HOME=str(self.home)):
            runner["main"](args)
        execute.assert_called_once_with(wrapper, [str(wrapper), *args])
        self.assertFalse((self.home / ".local/share/droiddeck-native").exists())

    def test_prepare_copies_assets_and_never_writes_through_to_steam(self):
        source = self.game / "movie.rcf"
        source.write_bytes(b"Steam-owned data")
        state = self.home / "private"
        state.mkdir()
        prepare = runpy.run_path(str(SOURCE / "droiddeck-native-run"))["prepare"]
        private = prepare(state, {"movie.rcf": source})
        staged = private / "movie.rcf"
        self.assertFalse(staged.is_symlink())
        staged.write_bytes(b"native game save")
        self.assertEqual(source.read_bytes(), b"Steam-owned data")
        self.assertEqual(staged.read_bytes(), b"native game save")
        prepare(state, {"movie.rcf": source})
        self.assertEqual(staged.read_bytes(), b"native game save")

    def test_prepare_copies_directories_and_keeps_private_changes(self):
        prepare = runpy.run_path(str(SOURCE / "droiddeck-native-run"))["prepare"]
        art = self.game / "art"
        (art / "sub").mkdir()
        (art / "sub/a.bin").write_bytes(b"steam")
        state = self.home / "private"
        (state / "game").mkdir(parents=True)
        (state / "game/art").symlink_to(art)
        private = prepare(state, {"art": art})
        copy = private / "art/sub/a.bin"
        self.assertFalse((private / "art").is_symlink())
        copy.write_bytes(b"native")
        prepare(state, {"art": art})
        self.assertEqual(copy.read_bytes(), b"native")
        self.assertEqual((art / "sub/a.bin").read_bytes(), b"steam")
        (art / "link").symlink_to(self.exe)
        with self.assertRaisesRegex(ValueError, "linked asset"):
            prepare(state, {"art": art})

    def test_direct_driver_is_scoped_to_selected_icd(self):
        driver = self.home / "driver.so"
        driver.touch()
        manifest = self.home / "icd.json"
        env = {"DD_VKSHIM_DRIVER": str(driver), "VK_DRIVER_FILES": "other"}
        DIRECT(env)
        self.assertEqual(env["VK_DRIVER_FILES"], "other")
        env["VK_DRIVER_FILES"] = "/usr/local/lib/droiddeck-snapshot/vkshim_icd.json"
        with self.assertRaises(ValueError):
            DIRECT(env)
        manifest.write_text('{"ICD":{"library_path":"other"}}')
        with self.assertRaisesRegex(ValueError, "mismatch"):
            DIRECT(env)
        manifest.write_text(json.dumps({"ICD": {"library_path": str(driver)}}))
        DIRECT(env)
        self.assertEqual(env["VK_DRIVER_FILES"], str(manifest))
        self.assertEqual(env["VK_ICD_FILENAMES"], str(manifest))

    def launch(self, app="10150", exe=None):
        return subprocess.run(
            [self.tool / "native-run", "waitforexitandrun", exe or self.exe],
            env=dict(os.environ, HOME=str(self.home), SteamAppId=app, DDNATV_ROOT=str(self.home / "guest"),
                     STEAM_COMPAT_INSTALL_PATH=str(self.game), SteamAppUser="tester"),
            capture_output=True, text=True, timeout=5)

    def test_install_repeat_update_and_rollback(self):
        first = self.install()
        current = first.parent / "current"
        self.assertEqual(current.resolve(), first)
        ino = current.lstat().st_ino
        self.assertEqual(first, self.install())
        self.assertEqual(ino, current.lstat().st_ino)
        original = self.engine.read_bytes()
        self.engine.write_bytes(b"update")
        second = self.install()
        self.assertNotEqual(first, second)
        self.assertEqual(current.resolve(), second)
        self.assertEqual((first / "proto-native").read_bytes(), original)
        self.engine.write_bytes(original)
        self.assertEqual(self.install(), first)
        self.assertEqual(current.resolve(), first)
        self.engine.unlink()
        with self.assertRaises(FileNotFoundError):
            self.install()
        self.assertEqual(current.resolve(), first)

    def test_reinstall_preserves_droiddeck_wrapper_and_checks_cache(self):
        COMPAT["register_native"](str(self.steam))
        COMPAT["adopt_extras"](str(self.tool.parent))
        release = self.install()
        manifest = self.tool / "toolmanifest.vdf"
        manifest.write_text("adopted")
        self.install()
        self.assertEqual(manifest.read_text(), "adopted")
        (release / "proto-native").write_bytes(b"corrupt")
        with self.assertRaisesRegex(ValueError, "Damaged engine cache"):
            self.install()

    def test_wrong_app_launcher_build_and_binary(self):
        self.install()
        self.assertIn("No native runtime", self.launch("2").stderr)
        self.assertIn("Unexpected launch target", self.launch(exe="setup.exe").stderr)
        self.assertIn("Unexpected prototypeenginef.dll", self.launch().stderr)
        self.manifest.write_text('"buildid" "19788433"')
        self.assertIn("Unsupported Steam build", self.launch().stderr)
        self.assertFalse((self.home / ".local/share/droiddeck-native").exists())

    def test_launch_reuses_state_and_leaves_originals_in_place(self):
        release = self.install()
        profile = release / "profile.json"
        self.profile["sha256"]["prototypeenginef.dll"] = hashlib.sha256(b"sample").hexdigest()
        profile.write_text(json.dumps(self.profile))
        result = self.launch()
        self.assertEqual(result.returncode, 0, result.stderr)
        state, = (self.home / ".local/share/droiddeck-native/10150").iterdir()
        self.assertEqual((state / "observed").read_bytes(), b"sample")
        settings = state / "protodroid.ini"
        self.assertIn("fps_limit = 30", settings.read_text())
        settings.write_text("fps_limit = 45")
        (state / "native_c").mkdir()
        save = state / "native_c/save"
        save.write_text("saved")
        (self.game / "movie.rcf").rename(self.game / "movie2.rcf")
        self.assertEqual(self.launch().returncode, 0)
        self.assertFalse((state / "game/movie.rcf").is_symlink())
        self.assertEqual(save.read_text(), "saved")
        self.assertEqual(settings.read_text(), "fps_limit = 45")
        self.assertFalse((state / "game/prototypef.exe").exists())
        self.assertEqual(self.exe.read_bytes(), b"original")
