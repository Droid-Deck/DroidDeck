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
        # what the override holds, what it holds after the run, what is granted in it
        for before, after, grant in ((None, None, "home"), ("home;", "home;", None), ("host:ro;home;", "host:ro;", "home:ro"),
                                     ("xdg-music;home:ro;!host;", "xdg-music;!host;", None), ("!host;", "!host;", None),
                                     ("xdg-music;", "xdg-music;", "home"), ("home;!host", "!host", None),
                                     ("host;", "host;", "home"), ("!host;home", "!host;", None)):
            if before:
                self.override(app, before)
            self.log.unlink(missing_ok=True)
            self.run_once()
            self.assertEqual(self.calls(), ["override --user --filesystem=%s %s" % (grant, app)] if grant else [], before)
            if after:
                self.assertEqual((self.data / "overrides" / app).read_text(), "[Context]\nfilesystems=%s\n" % after)

    def test_a_grant_that_fails_is_tried_again(self):
        app = "org.gimp.GIMP"
        self.app(app, "host;")
        self.run_once()
        self.override(app, "host:ro;home;")
        flatpak = self.root / "bin/flatpak"
        works = flatpak.read_text()
        flatpak.write_text("#!/bin/sh\nexit 1\n")
        self.run_once()
        self.assertEqual((self.data / "overrides" / app).read_text(), "[Context]\nfilesystems=host:ro;\n")
        flatpak.write_text(works)
        self.run_once()
        self.assertIn("override --user --filesystem=home:ro " + app, self.calls())

    def test_a_home_the_user_denies_stays_denied(self):
        app = "org.gimp.GIMP"
        self.app(app, "host;")
        self.run_once()
        for filesystems in ("!home;", "!host;!home;", "!home;"):
            self.override(app, filesystems)
            self.run_once()
            self.assertEqual((self.data / "overrides" / app).read_text(), "[Context]\nfilesystems=%s\n" % filesystems)
        self.assertEqual(self.calls(), ["override --user --filesystem=home " + app])

    def test_its_own_grant_goes_when_someone_else_decides_about_home(self):
        app = "org.gimp.GIMP"
        for host in ("host;", "!host;"):
            for other in ("home:ro;", "!home;"):
                self.setUp()
                self.app(app, "host:ro;")
                self.run_once()
                self.override(app, host + "home:ro;")
                self.override("global", other)
                self.run_once()
                self.assertEqual((self.data / "overrides" / app).read_text(), "[Context]\nfilesystems=%s\n" % host)
                self.assertEqual(self.calls(), ["override --user --filesystem=home:ro " + app])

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
