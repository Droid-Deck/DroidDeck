import fcntl
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch


TOOLS = Path(__file__).resolve().parents[1]
SCRIPT = TOOLS / 'linuxfs/overlay/usr/local/bin/droiddeck-office'


class DesktopOfficeTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        env = patch.dict(os.environ, XDG_DATA_HOME=str(self.root / "data"),
                         XDG_RUNTIME_DIR=temp.name, LANG="zh_CN.UTF-8")
        env.start()
        self.addCleanup(env.stop)
        self.ns = runpy.run_path(str(SCRIPT))['install'].__globals__
        self.ns.update(available=lambda: True, installed=lambda: False)
        self.entry = self.ns["entry_path"]()

    def test_refresh_works_offline_and_retires_only_our_entry(self):
        with patch.object(subprocess, 'run', side_effect=AssertionError("unexpected process")):
            self.ns['refresh']()
            self.assertIn("Exec=/usr/local/bin/droiddeck-office install\n", self.entry.read_text())
            self.assertIn("Categories=Office;", self.entry.read_text())
            self.assertIn("TryExec=/usr/local/bin/droiddeck-office", self.entry.read_text())
            self.ns['refresh']()
            self.ns['installed'] = lambda: True
            self.ns['refresh']()
            self.assertFalse(self.entry.exists())

    def test_no_menu_on_other_runtimes(self):
        self.ns["available"] = lambda: False
        self.ns["refresh"]()
        self.assertFalse(self.entry.exists())

    def test_preserves_user_files_and_links(self):
        self.entry.parent.mkdir(parents=True)
        self.entry.write_text("custom")
        for ready in (False, True):
            self.ns["installed"] = lambda: ready
            self.ns["refresh"]()
            self.assertEqual("custom", self.entry.read_text())
        self.entry.unlink()
        target = self.root / "target"
        target.write_text(self.ns["ENTRY"])
        self.entry.symlink_to(target)
        self.ns["refresh"]()
        self.assertTrue(self.entry.is_symlink())
        self.assertEqual(self.ns["ENTRY"], target.read_text())

    def test_cancel_does_not_start_a_terminal_or_query_apt(self):
        self.ns["refresh"]()
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 1)) as call:
            self.assertEqual(0, self.ns["install"]())
            self.assertEqual(1, call.call_count)
            self.assertEqual("kdialog", call.call_args.args[0][0])
            self.assertIn("--yesno", call.call_args.args[0])
        self.assertTrue(self.entry.is_file())

    def test_second_click_does_not_start_another_setup(self):
        with (self.root / "droiddeck-office.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with patch.object(subprocess, "run") as call:
                self.assertEqual(0, self.ns["install"]())
                call.assert_not_called()

    def test_refresh_failure_stops_before_install(self):
        with patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 100)) as call:
            self.assertNotEqual(0, self.ns["packages"]())
            call.assert_called_once_with(["apt-get", "-q", "update"])

    def test_packages_are_explicit_and_localized_when_available(self):
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as call:
            self.assertEqual(0, self.ns["packages"]())
            actual = call.call_args.args[0]
        self.assertEqual(["apt-get", "-q", "install"], actual[:3])
        self.assertIn("--no-remove", actual)
        self.assertIn("--no-upgrade", actual)
        self.assertIn("--no-install-recommends", actual)
        self.assertEqual(["libreoffice-writer", "libreoffice-calc", "libreoffice-impress",
                          "libreoffice-kf6", "libreoffice-l10n-zh-cn"], actual[-5:])

    def test_language_fallback_only_uses_package_names(self):
        def lookup(argv, **kwargs):
            return subprocess.CompletedProcess(argv, 0 if argv[-1] == "libreoffice-l10n-de" else 100)
        with patch.object(subprocess, "run", side_effect=lookup) as call:
            for locale in ("en_US.UTF-8", "C.UTF-8", "", "../escape", "abc --other"):
                self.assertIsNone(self.ns["language_pack"](locale))
            call.assert_not_called()
            self.assertEqual("libreoffice-l10n-de", self.ns["language_pack"]("de_AT.UTF-8"))
            self.assertIsNone(self.ns["language_pack"]("fr_FR.UTF-8"))

    def test_verify_install_independently_of_terminal_exit(self):
        self.ns['refresh']()
        with patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)) as call:
            self.assertEqual(1, self.ns['install']())
            self.assertEqual(['kdialog', 'konsole', 'kdialog'], [a.args[0][0] for a in call.call_args_list])
            self.assertIn('--error', call.call_args.args[0])
        self.assertTrue(self.entry.is_file())

    def test_success_removes_menu_and_starts_office(self):
        self.ns["refresh"]()
        def run(argv):
            if argv[0] == 'konsole':
                self.ns["installed"] = lambda: True
            return subprocess.CompletedProcess(argv, 0)
        with patch.object(subprocess, "run", side_effect=run), patch.object(os, 'execl') as start:
            self.ns['install']()
            start.assert_called_once_with('/usr/bin/libreoffice', 'libreoffice')
        self.assertFalse(self.entry.exists())

    def test_deployed_with_the_desktop(self):
        desktop = (TOOLS / "linuxfs/desktop/droiddeck-desktop").read_text()
        self.assertLess(desktop.index("/usr/local/bin/droiddeck-office refresh"),
                        desktop.index("dbus-run-session -- startplasma-wayland"))
        staging = (TOOLS.parent / "app/src/main/java/com/droiddeck/launcher/session/SessionFiles.kt").read_text()
        self.assertIn('"usr/local/bin/droiddeck-office" to "usr/local/bin/droiddeck-office"', staging)


if __name__ == '__main__':
    unittest.main()
