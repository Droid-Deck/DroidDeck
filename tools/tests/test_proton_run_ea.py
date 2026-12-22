import os
from pathlib import Path
import runpy
import shutil
import tempfile
import unittest
from unittest import mock


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
RUN = runpy.run_path(str(BIN / "droiddeck-proton-run"))["main"].__globals__
STORE = runpy.run_path(str(BIN / "droiddeck-store-launch"))

MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<DiPManifest version="4.0">
  <buildMetaData><gameVersion version="1.0.0.0"/></buildMetaData>
  <contentIDs><contentID>1234567</contentID></contentIDs>
  <gameTitles><gameTitle locale="en_US">Test Game</gameTitle></gameTitles>
  <runtime>
    <launcher>
      <filePath>[HKEY_LOCAL_MACHINE\\SOFTWARE\\Test\\Install Dir]Game\\Binaries\\Win64\\Game.exe</filePath>
      <parameters></parameters>
      <trial>0</trial>
    </launcher>
  </runtime>
</DiPManifest>
"""


class SteamEaLinkTest(unittest.TestCase):
    def game(self, tmp, manifest=True, offer=True, exe=True):
        install = Path(tmp) / "steamapps/common/Test Game"
        (install / "__Installer/LOC").mkdir(parents=True)
        if manifest:
            (install / "__Installer/installerdata.xml").write_text(MANIFEST)
        if offer:
            (install / "__Installer/LOC/Origin.OFR.50.0004640.dat").write_bytes(b"")
        if exe:
            (install / "Game/Binaries/Win64").mkdir(parents=True)
            (install / "Game/Binaries/Win64/Game.exe").write_bytes(b"MZ")
        compatdata = Path(tmp) / "steamapps/compatdata/1774580"
        (compatdata / "pfx").mkdir(parents=True)
        return install, compatdata

    def test_an_ea_copy_gets_the_link_steam_would_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            install, compatdata = self.game(tmp)
            link = RUN["steam_ea_link"]("1774580", str(install), str(compatdata))
            self.assertEqual(link, "steam2ea://launchgame/1774580?platform=steam")
            self.assertEqual(STORE["steam_ea_app_id"]([link]), 1774580)

    def test_an_installed_ea_app_keeps_the_game_itself(self):
        with tempfile.TemporaryDirectory() as tmp:
            install, compatdata = self.game(tmp)
            client = compatdata / "pfx" / STORE["STEAM_EA_CLIENT"]
            client.parent.mkdir(parents=True)
            client.write_bytes(b"MZ")
            self.assertIsNone(RUN["steam_ea_link"]("1774580", str(install), str(compatdata)))

    def test_games_without_an_ea_manifest_offer_or_launcher_keep_the_game_itself(self):
        for missing in ("manifest", "offer", "exe"):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as tmp:
                install, compatdata = self.game(tmp, **{missing: False})
                self.assertIsNone(RUN["steam_ea_link"]("1774580", str(install), str(compatdata)))


class NoSteamLaunchTest(unittest.TestCase):
    def launch(self, tmp, tool_files=(), options="", verb=None, desktop=None):
        install, compatdata = SteamEaLinkTest.game(None, tmp)
        exe = install / "Game/Binaries/Win64/Game.exe"
        tool = Path(tmp) / "compatibilitytools.d/Tool"
        for part in tool_files:
            (tool / part).mkdir(parents=True)
        target = RUN["Target"]("1774580", str(compatdata), str(install), tmp, "steam", str(exe.parent))
        seen = {}

        def execve(entry, argv, env):
            seen.update(argv=argv, env=env)
            raise SystemExit(0)

        with mock.patch.dict(RUN, {
            "steam_options": lambda app, root: options,
            "steam_launch": lambda app, root: (target, str(exe), ["-own"]),
            "tools": lambda root: {},
            "startable": lambda root, available: {"Tool": (str(tool), "droiddeck-proton-wrap")},
            "mapping": lambda root: {},
            "choose_tool": lambda appid, current, available: ("Tool", "test"),
        }), mock.patch("os.execve", execve), mock.patch("os.chdir"):
            with self.assertRaises(SystemExit):
                RUN["main"](["--app", "1774580"] + (["--verb", verb] if verb else []) + (["--desktop", desktop] if desktop else []))
        return seen["argv"][2:], exe

    def test_an_arm64_tool_gets_the_ea_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            args, _ = self.launch(tmp, ("files/bin-arm64",))
            self.assertEqual(args, ["steam2ea://launchgame/1774580?platform=steam"])

    def test_an_x86_64_tool_keeps_the_game_itself(self):
        with tempfile.TemporaryDirectory() as tmp:
            args, exe = self.launch(tmp, ("files/lib/wine/x86_64-unix",))
            self.assertEqual(args, [str(exe), "-own"])

    def test_the_run_verb_keeps_the_game_itself(self):
        with tempfile.TemporaryDirectory() as tmp:
            args, exe = self.launch(tmp, ("files/bin-arm64",), verb="run")
            self.assertEqual(args, [str(exe), "-own"])

    def test_a_desktop_launch_keeps_the_game_itself(self):
        with tempfile.TemporaryDirectory() as tmp:
            args, exe = self.launch(tmp, ("files/bin-arm64",), desktop="1280x720")
            self.assertEqual(args[0], "explorer.exe")
            self.assertTrue(args[2].endswith("Game.exe"))

    def test_an_anticheat_game_keeps_the_game_itself(self):
        for marker in ("EasyAntiCheat/Settings.json", "Engine/Binaries/EasyAntiCheat_x64.so", "BattlEye/BEClient_x64.so"):
            with self.subTest(marker=marker), tempfile.TemporaryDirectory() as tmp:
                file = Path(tmp) / "steamapps/common/Test Game" / marker
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(b"")
                with mock.patch.dict(os.environ, {"DROIDDECK_ANTICHEAT": "auto"}):
                    args, exe = self.launch(tmp, ("files/bin-arm64",))
                self.assertEqual(args, [str(exe), "-own"])

    def test_a_failing_anticheat_scanner_still_keeps_the_game_itself(self):
        for scanner in (None, "#!/usr/bin/python3\nnot python\n", "#!/usr/bin/python3\nraise ValueError\n"):
            for marker in ("Engine/Binaries/Win64/EasyAntiCheat/Settings.json", None):
                with self.subTest(scanner=scanner, marker=marker), tempfile.TemporaryDirectory() as tmp:
                    scripts = Path(tmp) / "bin"
                    scripts.mkdir()
                    for name in ("steam-compatibility", "droiddeck-store-launch"):
                        shutil.copy2(BIN / name, scripts / name)
                    if scanner:
                        (scripts / "droiddeck-anticheat-scan").write_text(scanner)
                        (scripts / "droiddeck-anticheat-scan").chmod(0o755)
                    if marker:
                        file = Path(tmp) / "steamapps/common/Test Game" / marker
                        file.parent.mkdir(parents=True)
                        file.write_bytes(b"")
                    with mock.patch.dict(RUN, {"BIN_DIR": str(scripts)}), \
                            mock.patch.dict(os.environ, {"DROIDDECK_ANTICHEAT": "auto"}):
                        args, exe = self.launch(tmp, ("files/bin-arm64",))
                    self.assertEqual(args, [str(exe), "-own"] if marker else ["steam2ea://launchgame/1774580?platform=steam"])

    def test_anticheat_files_in_an_install_path_from_the_launch_options_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            other = Path(tmp) / "alt/Game"
            (other / "BattlEye").mkdir(parents=True)
            (other / "BattlEye/BEClient_x64.so").write_bytes(b"")
            with mock.patch.dict(os.environ, {"DROIDDECK_ANTICHEAT": "auto"}):
                args, exe = self.launch(tmp, ("files/bin-arm64",), "STEAM_COMPAT_INSTALL_PATH=%s %%command%%" % other)
            self.assertEqual(args, [str(exe), "-own"])

    def test_anticheat_routing_switched_off_keeps_the_ea_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "steamapps/common/Test Game/EasyAntiCheat/Settings.json"
            file.parent.mkdir(parents=True)
            file.write_bytes(b"")
            with mock.patch.dict(os.environ, {"DROIDDECK_ANTICHEAT": "off"}):
                args, _ = self.launch(tmp, ("files/bin-arm64",))
            self.assertEqual(args, ["steam2ea://launchgame/1774580?platform=steam"])

    def test_anticheat_routing_is_only_off_for_the_values_the_wrapper_takes(self):
        for value in ("OFF", "False", "no"):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as tmp:
                file = Path(tmp) / "steamapps/common/Test Game/EasyAntiCheat/Settings.json"
                file.parent.mkdir(parents=True)
                file.write_bytes(b"")
                with mock.patch.dict(os.environ, {"DROIDDECK_ANTICHEAT": value}):
                    args, exe = self.launch(tmp, ("files/bin-arm64",))
                self.assertEqual(args, [str(exe), "-own"])

    def test_a_relative_install_path_from_the_launch_options_keeps_the_game_itself(self):
        link = "steam2ea://launchgame/1774580?platform=steam"
        for options, expected in (("STEAM_COMPAT_INSTALL_PATH=Game %command%", None), ("", link)):
            with self.subTest(options=options), tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.dict(RUN, {"steam_ea_link": lambda appid, install, compatdata: link}):
                args, exe = self.launch(tmp, ("files/bin-arm64",), options)
                self.assertEqual(args, [expected] if expected else [str(exe), "-own"])

    def test_the_prefix_from_the_launch_options_decides(self):
        with tempfile.TemporaryDirectory() as tmp:
            other = Path(tmp) / "other"
            client = other / "pfx" / STORE["STEAM_EA_CLIENT"]
            client.parent.mkdir(parents=True)
            client.write_bytes(b"MZ")
            args, exe = self.launch(tmp, ("files/bin-arm64",), "STEAM_COMPAT_DATA_PATH=%s %%command%%" % other)
            self.assertEqual(args, [str(exe), "-own"])


class FallbackTest(unittest.TestCase):
    def prepare(self, tmp, fallback):
        install, compatdata = SteamEaLinkTest.game(None, tmp)
        (compatdata / STORE["STEAM_EA_STATE"]).write_text('{"id": "Origin.OFR.50.0004640", "folder": "old"}')
        env = {"STEAM_COMPAT_INSTALL_PATH": str(install), STORE["STEAM_EA_FALLBACK"]: "1" if fallback else "0"}
        prepare = STORE["prepare_steam_ea"]
        with mock.patch.dict(os.environ, env):
            code = prepare(["steam2ea://launchgame/1774580?platform=steam"], str(compatdata), "")
        return code, compatdata

    def test_without_the_steam_client_a_failed_ea_step_starts_the_game_bare(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, compatdata = self.prepare(tmp, True)
            self.assertEqual(code, STORE["REPLACED"])
            launcher = (compatdata / STORE["STEAM_EA_LAUNCHER"]).read_text()
            self.assertIn("Game.exe", launcher)
            self.assertFalse((compatdata / STORE["STEAM_EA_STATE"]).exists())

    def test_an_io_error_in_the_ea_step_still_starts_the_game_bare(self):
        with tempfile.TemporaryDirectory() as tmp:
            install, compatdata = SteamEaLinkTest.game(None, tmp)
            prepare = STORE["prepare_steam_ea"]

            def broken(*args, **kwargs):
                raise OSError("channel gone")

            env = {"STEAM_COMPAT_INSTALL_PATH": str(install), STORE["STEAM_EA_FALLBACK"]: "1"}
            with mock.patch.dict(os.environ, env), mock.patch.dict(prepare.__globals__, {"prepare_ea": broken}):
                code = prepare(["steam2ea://launchgame/1774580?platform=steam"], str(compatdata), str(Path(tmp) / "launch"))
            self.assertEqual(code, STORE["REPLACED"])
            self.assertTrue((compatdata / STORE["STEAM_EA_LAUNCHER"]).exists())

    def test_through_the_steam_client_an_io_error_is_not_hidden(self):
        with tempfile.TemporaryDirectory() as tmp:
            install, compatdata = SteamEaLinkTest.game(None, tmp)
            prepare = STORE["prepare_steam_ea"]

            def broken(*args, **kwargs):
                raise OSError("channel gone")

            with mock.patch.dict(os.environ, {"STEAM_COMPAT_INSTALL_PATH": str(install), STORE["STEAM_EA_FALLBACK"]: "0"}), \
                    mock.patch.dict(prepare.__globals__, {"prepare_ea": broken}):
                with self.assertRaises(OSError):
                    prepare(["steam2ea://launchgame/1774580?platform=steam"], str(compatdata), str(Path(tmp) / "launch"))

    def test_a_fallback_that_cannot_be_written_fails_the_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            install, compatdata = SteamEaLinkTest.game(None, tmp)
            prepare = STORE["prepare_steam_ea"]
            real = Path.write_bytes

            def write_bytes(path, data):
                if path.name == STORE["STEAM_EA_LAUNCHER"]:
                    raise OSError("read-only")
                return real(path, data)

            env = {"STEAM_COMPAT_INSTALL_PATH": str(install), STORE["STEAM_EA_FALLBACK"]: "1"}
            with mock.patch.dict(os.environ, env), mock.patch.object(Path, "write_bytes", write_bytes):
                code = prepare(["steam2ea://launchgame/1774580?platform=steam"], str(compatdata), "")
            self.assertEqual(code, STORE["RAN_FAILED"])

    def test_through_the_steam_client_a_failed_ea_step_leaves_the_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, compatdata = self.prepare(tmp, False)
            self.assertEqual(code, 0)
            self.assertFalse((compatdata / STORE["STEAM_EA_LAUNCHER"]).exists())

    def test_an_arm64_launch_asks_for_the_fallback(self):
        with tempfile.TemporaryDirectory() as tmp:
            seen = {}
            install, compatdata = SteamEaLinkTest.game(None, tmp)
            tool = Path(tmp) / "Tool"
            (tool / "files/bin-arm64").mkdir(parents=True)
            target = RUN["Target"]("1774580", str(compatdata), str(install), tmp, "steam", str(install))

            def execve(entry, argv, env):
                seen.update(env=env)
                raise SystemExit(0)

            with mock.patch.dict(RUN, {
                "steam_options": lambda app, root: "",
                "steam_launch": lambda app, root: (target, str(install / "Game/Binaries/Win64/Game.exe"), []),
                "tools": lambda root: {},
                "startable": lambda root, available: {"Tool": (str(tool), "droiddeck-proton-wrap")},
                "mapping": lambda root: {},
                "choose_tool": lambda appid, current, available: ("Tool", "test"),
            }), mock.patch("os.execve", execve), mock.patch("os.chdir"):
                with self.assertRaises(SystemExit):
                    RUN["main"](["--app", "1774580"])
            self.assertEqual(seen["env"].get(STORE["STEAM_EA_FALLBACK"]), "1")


if __name__ == "__main__":
    unittest.main()
