from pathlib import Path
import runpy
import tempfile
import unittest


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


if __name__ == "__main__":
    unittest.main()
