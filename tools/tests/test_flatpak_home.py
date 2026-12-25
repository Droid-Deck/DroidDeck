import os
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

LINUXFS = Path(__file__).resolve().parents[1] / "linuxfs"
SCRIPT = LINUXFS / "overlay/usr/local/bin/droiddeck-flatpak-home"


class FlatpakHomeTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.data = self.root / "home/.local/share/flatpak"
        self.log = self.root / "calls"
        stub = self.root / "bin/flatpak"
        stub.parent.mkdir()
        stub.write_text('#!/bin/sh\necho "$*" >> "%s"\n' % self.log)
        stub.chmod(0o755)
        self.env = dict(os.environ, HOME=str(self.root / "home"), XDG_RUNTIME_DIR=str(self.root),
                        FLATPAK_SYSTEM_DIR=str(self.root / "system"), DD_FLATPAK_HOME_EVERY="0.1",
                        PATH="%s:%s" % (stub.parent, os.environ["PATH"]))
        self.env.pop("XDG_DATA_HOME", None)

    def app(self, name, filesystems):
        metadata = self.data / "app" / name / "current/active/metadata"
        metadata.parent.mkdir(parents=True)
        metadata.write_text("[Application]\nname=%s\n\n[Context]\nfilesystems=%s\n" % (name, filesystems))

    def override(self, name, filesystems):
        path = self.data / "overrides" / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("[Context]\nfilesystems=%s\n" % filesystems)

    def calls(self):
        return sorted(self.log.read_text().splitlines()) if self.log.exists() else []

    def run_once(self):
        subprocess.run(["bash", str(SCRIPT)], env=self.env, check=True, timeout=30, capture_output=True)

    def test_an_app_with_host_access_is_given_the_home_folder_in_the_same_mode(self):
        self.app("org.gimp.GIMP", "xdg-config/gtk-3.0:ro;/tmp;host;")
        self.app("org.example.Viewer", "host:ro;")
        self.run_once()
        self.assertEqual(self.calls(), ["override --user --filesystem=home org.gimp.GIMP",
                                        "override --user --filesystem=home:ro org.example.Viewer"])

    def test_a_sandboxed_app_and_a_decided_home_are_left_alone(self):
        self.app("org.example.Sandboxed", "xdg-pictures;")
        self.app("org.example.Own", "host;home:ro;")
        self.app("org.example.Denied", "host;")
        self.override("org.example.Denied", "!home;")
        self.app("org.example.NoHost", "host;")
        self.override("org.example.NoHost", "!host;")
        self.app("org.example.Done", "host;")
        self.override("org.example.Done", "home;")
        self.run_once()
        self.assertEqual(self.calls(), [])

    def test_the_desktop_watch_covers_an_app_installed_while_it_runs(self):
        watch = subprocess.Popen(["bash", str(SCRIPT), "--watch"], env=self.env, stdout=subprocess.DEVNULL)
        self.addCleanup(watch.wait)
        self.addCleanup(watch.kill)
        stamp = self.root / "droiddeck-flatpak-home"
        self.wait_for(stamp.exists)
        time.sleep(0.2)
        self.app("org.gimp.GIMP", "host;")
        (self.data / ".changed").touch()
        self.wait_for(lambda: self.calls())
        self.assertEqual(self.calls()[0], "override --user --filesystem=home org.gimp.GIMP")

    def wait_for(self, done):
        for _ in range(100):
            if done():
                return
            time.sleep(0.1)
        self.fail("timed out")

    def test_the_desktop_session_runs_the_watch(self):
        desktop = (LINUXFS / "desktop/droiddeck-desktop").read_text()
        self.assertIn("droiddeck-flatpak-home --watch", desktop)


if __name__ == "__main__":
    unittest.main()
