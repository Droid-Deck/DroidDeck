import fcntl
import hashlib
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

REMEMBER = Path(__file__).resolve().parents[1] / "ubuntu/overlay-runtime/usr/share/droiddeck/apt/remember"


class AptRememberTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.top = Path(temp.name)
        self.dir = self.top / "share/apt"
        self.state = self.top / "state"
        self.etc = self.top / "etc/apt"
        self.keys = self.top / "keyrings"
        self.autostart = self.top / "autostart"
        for d in (self.dir, self.etc / "sources.list.d", self.keys, self.autostart, self.top / "bin"):
            d.mkdir(parents=True)
        (self.dir / "system-manual.txt").write_text("base\n")
        (self.dir / "runtime-id").write_text("new\n")
        system = self.keys / "ubuntu-archive.gpg"
        system.write_text("system key")
        (self.dir / "system-sources.txt").write_text("%s %s\n" % (system, hashlib.sha256(b"system key").hexdigest()))
        apt_mark = self.top / "bin/apt-mark"
        apt_mark.write_text("#!/bin/sh\nprintf 'base\\nvlc\\n'\n")
        apt_mark.chmod(0o755)
        script = REMEMBER.read_text()
        script = script.replace("/usr/share/droiddeck/apt", str(self.dir))
        script = script.replace("/root/.local/share/droiddeck/apt", str(self.state))
        script = script.replace("/etc/xdg/autostart", str(self.autostart))
        script = script.replace("/usr/share/keyrings", str(self.keys))
        script = script.replace("/etc/apt", str(self.etc))
        self.script = self.top / "remember"
        self.script.write_text(script)

    def run_remember(self):
        env = dict(os.environ, PATH="%s:%s" % (self.top / "bin", os.environ["PATH"]))
        env.pop("DROIDDECK_APT_RESTORING", None)
        subprocess.run(["bash", str(self.script)], env=env, check=True, timeout=30)

    def test_user_sources_and_keys_outside_etc_apt_are_kept(self):
        (self.etc / "sources.list").write_text("deb http://example.invalid stable main\n")
        (self.keys / "example.gpg").write_text("user key")
        self.run_remember()
        self.assertEqual("vlc\n", (self.state / "packages.txt").read_text())
        self.assertTrue((self.state / "sources/sources.list").is_file())
        self.assertEqual("user key", (self.state / "keyrings" / ("%s_example.gpg" % str(self.keys).lstrip("/").replace("/", "_"))).read_text())
        self.assertFalse(any("ubuntu-archive" in p.name for p in (self.state / "keyrings").iterdir()))

    def test_the_previous_runtime_snapshot_waits_for_the_desktop_restore(self):
        (self.autostart / "droiddeck-apt-restore.desktop").write_text("")
        self.state.mkdir()
        (self.state / "packages.txt").write_text("old-app\n")
        (self.state / "restored").write_text("old\n")
        self.run_remember()
        self.assertEqual("old-app\n", (self.state / "packages.txt").read_text())
        (self.state / "attempted").write_text("new\n")
        self.run_remember()
        self.assertEqual("vlc\n", (self.state / "packages.txt").read_text())

    def test_without_the_desktop_the_snapshot_follows_the_runtime(self):
        self.state.mkdir()
        (self.state / "packages.txt").write_text("old-app\n")
        (self.state / "restored").write_text("old\n")
        self.run_remember()
        self.assertEqual("vlc\n", (self.state / "packages.txt").read_text())

    def restore(self, wanted, approved=None, pending=None, fail=False, before_restore="", expect_status=0):
        self.state.mkdir(exist_ok=True)
        bindir = self.top / "bin"
        for name, text in {
                "sudo": before_restore + '\nexec "$@"',
                "apt-cache": "exit 0",
                "apt-get": ('echo "$*" >> "$REPORT"\n'
                            'case "$*" in *--no-remove*libreoffice-*) exit "$FAIL_OFFICE" ;; esac'),
                "droiddeck-text": 'echo "$1"', "notify-send": "exit 0"}.items():
            path = bindir / name
            path.write_text("#!/bin/bash\n" + text + "\n")
            path.chmod(0o755)
        (self.state / "packages.txt").write_text(wanted)
        (self.state / "restored").write_text("previous\n")
        if approved:
            (self.state / "office.packages").write_text(approved)
        if pending:
            (self.state / "office.pending").write_text(pending)
        script = REMEMBER.with_name("restore").read_text()
        script = script.replace("/usr/share/droiddeck/apt", str(self.dir))
        script = script.replace("/root/.local/share/droiddeck/apt", str(self.state))
        script = script.replace("/root/.cache/droiddeck", str(self.top / "cache"))
        script = script.replace("/etc/apt", str(self.etc)).replace("/usr/share/keyrings", str(self.keys))
        script = script.replace("/usr/local/bin/sudo", "sudo")
        report = self.top / "requests"
        env = dict(os.environ, PATH=f"{bindir}:{os.environ['PATH']}", REPORT=str(report), FAIL_OFFICE=str(int(fail)))
        self.assertEqual(expect_status, subprocess.run(["bash", "-c", script], env=env, timeout=10).returncode)
        return report.read_text().splitlines() if report.exists() else []

    def test_restore_keeps_the_office_plan_scoped_to_selected_manual_packages(self):
        calls = self.restore("vlc\nlibreoffice-calc\nlibreoffice-writer\nlibreoffice-draw\n",
                             approved="vlc\nlibreoffice-calc\nlibreoffice-impress\n",
                             pending="libreoffice-writer\n")
        self.assertEqual(["update",
                          "install -y --no-remove --no-upgrade --no-install-recommends libreoffice-calc libreoffice-writer",
                          "install -y vlc libreoffice-draw"], calls)
        self.assertEqual("new", (self.state / "restored").read_text().strip())

    def test_restore_of_manually_installed_office_is_unchanged(self):
        self.assertEqual(["update", "install -y libreoffice-writer"],
                         self.restore("libreoffice-writer\n"))

    def test_failed_office_restore_keeps_previous_runtime_marker(self):
        self.restore("libreoffice-kf6\n", approved="libreoffice-kf6\n", fail=True)
        self.assertEqual("previous", (self.state / "restored").read_text().strip())

    def test_office_conflict_does_not_skip_unrelated_apps_or_claim_success(self):
        calls = self.restore("editor\nlibreoffice-calc\npaint\n", approved="libreoffice-calc\n", fail=True)
        self.assertEqual(["update",
                          "install -y --no-remove --no-upgrade --no-install-recommends libreoffice-calc",
                          "install -y --no-remove --no-upgrade --no-install-recommends editor paint"], calls)
        self.assertEqual("previous", (self.state / "restored").read_text().strip())
        self.assertFalse((self.state / "attempted").exists())
        self.assertEqual("editor\nlibreoffice-calc\npaint\n", (self.state / "packages.txt").read_text())

    def test_last_retry_holds_snapshot_until_the_package_transaction_finishes(self):
        self.state.mkdir()
        (self.state / "tries").write_text("new 2\n")
        (self.autostart / "droiddeck-apt-restore.desktop").touch()
        # Invoke the real remember hook after reading wanted, before the second read under sudo.
        commands = self.restore("old-app\nlibreoffice-calc\n", approved="libreoffice-calc\n", fail=True,
                                before_restore=f'unset DROIDDECK_APT_RESTORING; bash "{self.script}"')
        self.assertIn("libreoffice-calc", commands[-2])
        self.assertEqual("install -y --no-remove --no-upgrade --no-install-recommends old-app", commands[-1])
        self.assertEqual("old-app\nlibreoffice-calc\n", (self.state / "packages.txt").read_text())
        self.assertEqual("new", (self.state / "attempted").read_text().strip())
        self.run_remember()
        self.assertEqual("vlc\n", (self.state / "packages.txt").read_text())
        backup, = self.state.glob("failed-restore.*")
        self.assertEqual("old-app\nlibreoffice-calc\n", (backup / "packages.txt").read_text())
        self.assertEqual("libreoffice-calc\n", (backup / "office.packages").read_text())

    def test_repeated_start_cannot_release_a_running_last_retry(self):
        self.state.mkdir()
        (self.state / "tries").write_text("new 3\n")
        with (self.state / "restore.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertEqual([], self.restore("vlc\n"))
            self.assertFalse((self.state / "attempted").exists())
        self.assertEqual([], self.restore("vlc\n"))
        self.assertEqual("new", (self.state / "attempted").read_text().strip())
        backup, = self.state.glob("failed-restore.*")
        self.assertEqual("vlc\n", (backup / "packages.txt").read_text())

    def test_failed_snapshot_can_retry_packages_on_the_next_boot(self):
        self.state.mkdir()
        (self.state / "tries").write_text("new 2\n")
        cp = self.top / "bin/cp"
        cp.write_text("#!/bin/sh\nexit 1\n")
        cp.chmod(0o755)
        self.restore("libreoffice-kf6\n", approved="libreoffice-kf6\n", fail=True, expect_status=1)
        self.assertFalse((self.state / "attempted").exists())
        self.assertEqual("previous\n", (self.state / "restored").read_text())
        self.assertEqual("libreoffice-kf6\n", (self.state / "packages.txt").read_text())
        cp.unlink()
        (self.top / "requests").unlink()
        self.assertIn("libreoffice-kf6", self.restore("libreoffice-kf6\n")[-1])
        self.assertEqual("new\n", (self.state / "restored").read_text())


if __name__ == "__main__":
    unittest.main()
