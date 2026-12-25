import os
import subprocess
import tempfile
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
                        FLATPAK_SYSTEM_DIR=str(self.root / "system"),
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

    def test_its_own_grant_follows_the_host_permission(self):
        app = "org.gimp.GIMP"
        self.app(app, "host;")
        self.run_once()
        expected = ["override --user --filesystem=home " + app]
        for filesystems, call in (("home;", None), ("host:ro;home;", "--filesystem=home:ro"),
                                  ("!host;home:ro;", "--nofilesystem=home"), ("!host;!home;", None),
                                  ("!home;", "--filesystem=home"), ("home;", None),
                                  ("!home;", None), ("home:ro;", None)):
            self.override(app, filesystems)
            self.run_once()
            if call:
                expected.append("override --user %s %s" % (call, app))
            self.assertEqual(self.calls(), sorted(expected), filesystems)

    def test_its_own_grant_goes_even_when_the_app_asks_for_home_itself(self):
        app = "org.gimp.GIMP"
        self.app(app, "host;")
        self.run_once()
        self.override(app, "!host;home;")
        self.override("global", "home:ro;")
        self.run_once()
        self.assertEqual(self.calls()[-1], "override --user --nofilesystem=home " + app)

    def test_without_a_note_nothing_is_granted(self):
        self.app("org.gimp.GIMP", "host;")
        (self.data / "droiddeck-home").touch()
        self.run_once()
        self.assertEqual(self.calls(), [])

    def test_it_runs_at_desktop_start_and_after_an_install(self):
        self.assertIn("/droiddeck-flatpak-home ", (LINUXFS / "desktop/droiddeck-desktop").read_text())
        installer = (LINUXFS / "overlay/usr/local/bin/droiddeck-flatpak").read_text()
        for name in ("install", "install_bundle"):
            body = installer.split("def %s(" % name)[1].split("\ndef ")[0]
            self.assertLess(body.index("grant_home()"), body.rindex('emit(e="done"'))


if __name__ == "__main__":
    unittest.main()
