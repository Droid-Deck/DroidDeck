from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

SOURCE = (Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-steam-x64").read_text()
SCRIPT = SOURCE.split("\nx64_map_direct() {", 1)[1].split("<<'PY'", 1)[1].split("\n", 1)[1].split("\nPY\n", 1)[0]

CONFIG = '"InstallConfigStore"\n{\n\t"Software"\n\t{\n\t\t"Valve"\n\t\t{\n\t\t\t"Steam"\n\t\t\t{\n\t\t\t}\n\t\t}\n\t}\n}\n'


def key(name):
    return name.encode() + b"\0"


def entry(app, oslist):
    """One app of Steam's list, in the format that carries its keys in place."""
    common = b"\x01" + key("type") + key("game") + b"\x01" + key("oslist") + key(oslist) + b"\x08"
    info = bytes(60) + b"\x00" + key("appinfo") + b"\x00" + key("common") + common + b"\x08\x08"
    return struct.pack("<II", app, len(info)) + info


class SteamX64DirectLiveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / "steamapps").mkdir()
        (self.root / "config.vdf").write_text(CONFIG)
        self.listed()

    def listed(self, **apps):
        entries = b"".join(entry(int(app[1:]), oslist) for app, oslist in apps.items())
        (self.root / "appinfo.vdf").write_bytes(struct.pack("<II", 0x07564428, 1) + entries + struct.pack("<I", 0))

    def install(self, app):
        (self.root / "steamapps" / ("appmanifest_%s.acf" % app)).write_text(
            '"AppState"\n{\n\t"appid"\t\t"%s"\n\t"installdir"\t\t"Game"\n}\n' % app)

    def run_map(self, mode):
        """The apps the pass asks a restart for."""
        pending = self.root / "pending"
        pending.unlink(missing_ok=True)
        subprocess.run([sys.executable, "-", mode, *(str(self.root / name) for name in (
            "config.vdf", "appinfo.vdf", "direct-auto.json", "direct-sniper", "steamapps")), "GE-Proton11-7-a64", str(pending), "550"],
            input=SCRIPT, text=True, check=True, capture_output=True)
        return pending.read_text().split() if pending.exists() else []

    def test_a_game_steam_never_lists_restarts_the_client_once_not_in_every_session(self):
        self.run_map("write")
        self.install("5527800")
        self.assertEqual(self.run_map("live"), ["5527800"])
        self.run_map("write")
        self.assertEqual(self.run_map("live"), [])

    def test_a_linux_game_installed_while_the_client_runs_still_restarts_it(self):
        self.listed(a10="windows", a20="linux")
        self.install("10")
        self.run_map("write")
        self.assertEqual(self.run_map("live"), [])
        self.install("30")
        self.assertEqual(self.run_map("live"), ["30"])
        self.listed(a10="windows", a20="linux", a30="windows,linux")
        self.run_map("write")
        self.assertEqual(self.run_map("live"), [])


if __name__ == "__main__":
    unittest.main()
