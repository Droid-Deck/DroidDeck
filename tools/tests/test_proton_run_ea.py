from pathlib import Path
import runpy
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
    def launch(self, tmp, tool_files=(), options="", verb=None):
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
                RUN["main"](["--app", "1774580"] + (["--verb", verb] if verb else []))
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

    def test_the_prefix_from_the_launch_options_decides(self):
        with tempfile.TemporaryDirectory() as tmp:
            other = Path(tmp) / "other"
            client = other / "pfx" / STORE["STEAM_EA_CLIENT"]
            client.parent.mkdir(parents=True)
            client.write_bytes(b"MZ")
            args, exe = self.launch(tmp, ("files/bin-arm64",), "STEAM_COMPAT_DATA_PATH=%s %%command%%" % other)
            self.assertEqual(args, [str(exe), "-own"])


if __name__ == "__main__":
    unittest.main()
