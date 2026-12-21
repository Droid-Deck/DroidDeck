import errno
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
        self.state = self.root / "state"
        self.apt = self.root / "apt"
        self.state.mkdir()
        self.apt.mkdir()
        self.ns.update(STATE=self.state, APT=self.apt, RESTORE=self.root / "autostart")
        (self.apt / "runtime-id").write_text("current\n")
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

    def test_failed_write_close_or_publish_leaves_no_partial_launcher(self):
        for failure in (patch.object(os, "fsync", side_effect=OSError("disk full")),
                        patch.dict(self.ns, rename_new=unittest.mock.Mock(side_effect=OSError("disk full")))):
            with self.subTest(failure=failure), failure:
                with self.assertRaises(OSError):
                    self.ns['refresh']()
                self.assertEqual([], list(self.entry.parent.iterdir()))
        original = tempfile.NamedTemporaryFile
        def closing(**kwargs):
            stream = original(**kwargs)
            mock = unittest.mock.MagicMock(name="file")
            mock.name = stream.name
            mock.__enter__.return_value = stream
            def fail(*_):
                stream.close()
                raise OSError("close failed")
            mock.__exit__.side_effect = fail
            return mock
        with patch.object(tempfile, 'NamedTemporaryFile', side_effect=closing), self.assertRaises(OSError):
            self.ns['refresh']()
        self.assertEqual([], list(self.entry.parent.iterdir()))
        self.ns['refresh']()
        self.assertEqual(self.ns["ENTRY"], self.entry.read_text())

    def test_no_hard_links_needed_on_android_app_data(self):
        with patch.dict(os.environ, DDNATV_ROOT="/native"), \
                patch.object(os, "link", side_effect=AssertionError("emulated link")):
            self.ns["refresh"]()
            self.assertEqual(self.ns["ENTRY"], self.entry.read_text())
            self.assertEqual([self.entry], list(self.entry.parent.iterdir()))
            self.entry.unlink()
            unsupported = unittest.mock.Mock(side_effect=OSError(errno.ENOSYS, "unsupported"))
            with patch.dict(self.ns, rename_new=unsupported), self.assertRaises(OSError):
                self.ns["refresh"]()
            self.assertEqual([], list(self.entry.parent.iterdir()))

    def test_publish_preserves_a_concurrent_user_entry(self):
        rename = self.ns["rename_new"]
        def race(src, dst):
            self.entry.write_text("custom")
            rename(src, dst)
        with patch.dict(self.ns, rename_new=race):
            self.ns["refresh"]()
        self.assertEqual("custom", self.entry.read_text())
        self.assertEqual([self.entry], list(self.entry.parent.iterdir()))

    def test_link_fallback_outside_native_mode_keeps_existing_files(self):
        for code in (errno.ENOSYS, errno.EOPNOTSUPP, errno.EINVAL):
            unavailable = unittest.mock.Mock(side_effect=OSError(code, "unsupported"))
            with self.subTest(code=code), patch.dict(os.environ, DDNATV_ROOT=""), \
                    patch.dict(self.ns, rename_new=unavailable):
                self.ns["refresh"]()
                self.assertEqual(self.ns["ENTRY"], self.entry.read_text())
                with self.assertRaises(FileExistsError):
                    self.ns["publish"](self.entry, "other")
                self.assertEqual(self.ns["ENTRY"], self.entry.read_text())
                self.assertEqual([self.entry], list(self.entry.parent.iterdir()))
                self.entry.unlink()

    def test_missing_language_after_runtime_upgrade_restores_the_setup_action(self):
        selected = [*self.ns["PACKAGES"], "libreoffice-l10n-zh-cn"]
        (self.state / 'office.packages').write_text('\n'.join(selected))
        (self.state / 'packages.txt').write_text('\n'.join(selected))
        ns = runpy.run_path(str(SCRIPT))['installed'].__globals__
        ns.update(STATE=self.state, APT=self.apt, RESTORE=self.root / 'autostart', available=lambda: True)
        missing = ''.join(name + '\tinstalled\n' for name in selected[:-1])
        with patch.object(Path, 'is_file', return_value=True), patch.object(subprocess, 'run') as query:
            query.return_value = subprocess.CompletedProcess([], 0, stdout=missing)
            ns['refresh']()
            self.assertTrue(self.entry.exists())
            self.assertIn(selected[-1], query.call_args.args[0])
            query.return_value.stdout += selected[-1] + '\tinstalled\n'
            ns['refresh']()
            self.assertFalse(self.entry.exists())

    def test_installed_but_unrecorded_selection_keeps_the_setup_entry(self):
        selected = self.ns["PACKAGES"]
        (self.state / 'office.packages').write_text('\n'.join(selected))
        (self.state / 'packages.txt').write_text('\n'.join(selected[:-1]))
        ns = runpy.run_path(str(SCRIPT))['installed'].__globals__
        ns.update(STATE=self.state, APT=self.apt, RESTORE=self.root / 'autostart', available=lambda: True)
        with patch.object(Path, 'is_file', return_value=True), patch.dict(ns, configured=lambda names: True):
            ns['refresh']()
            self.assertTrue(self.entry.exists())
            (self.apt / 'system-manual.txt').write_text(selected[-1] + '\n')
            ns['refresh']()
            self.assertFalse(self.entry.exists())

    def test_user_file_created_during_publication_wins(self):
        link = os.link
        def race(temp, target):
            self.entry.write_text("custom")
            link(temp, target)
        unavailable = unittest.mock.Mock(side_effect=OSError(errno.ENOSYS, "unsupported"))
        with patch.dict(os.environ, DDNATV_ROOT=""), patch.dict(self.ns, rename_new=unavailable), \
                patch.object(os, 'link', side_effect=race):
            self.ns["refresh"]()
        self.assertEqual("custom", self.entry.read_text())
        self.assertEqual([self.entry], list(self.entry.parent.iterdir()))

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

    def test_user_entry_saved_during_retirement_survives(self):
        self.ns['refresh']()
        self.ns['installed'] = lambda: True
        read = Path.read_bytes
        def edit_after_read(path):
            data = read(path)
            if path == self.entry and data == self.ns['ENTRY'].encode():
                replacement = self.root / 'custom'
                replacement.write_text("personal launcher")
                replacement.replace(self.entry)
            return data
        with patch.object(Path, 'read_bytes', edit_after_read):
            self.ns['refresh']()
        self.assertEqual('personal launcher', self.entry.read_text())
        self.assertEqual([self.entry], list(self.entry.parent.iterdir()))

    def test_competing_edits_are_preserved_when_restoring_a_claimed_entry(self):
        self.ns['refresh']()
        self.ns['installed'] = lambda: True
        rename = Path.rename
        def replace_twice(source, claimed):
            source.write_text('first edit')
            rename(source, claimed)
            source.write_text('later edit')
        with patch.object(Path, 'rename', replace_twice), patch('sys.stderr') as log:
            self.ns['refresh']()
        self.assertEqual('later edit', self.entry.read_text())
        saved, = self.entry.parent.glob('.office-*/launcher')
        self.assertEqual('first edit', saved.read_text())
        self.assertIn(str(saved), str(log.write.call_args_list))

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
        self.ns["recorded"] = lambda selected: True
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as call:
            self.assertEqual(0, self.ns["packages"]())
            actual = call.call_args.args[0]
        self.assertEqual(["apt-get", "-q", "install"], actual[:3])
        self.assertIn("--no-remove", actual)
        self.assertIn("--no-upgrade", actual)
        self.assertIn("--no-install-recommends", actual)
        self.assertEqual(["libreoffice-writer", "libreoffice-calc", "libreoffice-impress",
                          "libreoffice-kf6", "libreoffice-l10n-zh-cn"], actual[-5:])
        self.assertEqual(actual[-5:], (self.state / 'office.packages').read_text().splitlines())
        self.assertFalse((self.state / 'office.pending').exists())

    def test_setup_waits_for_pending_restore_and_preserves_its_snapshot(self):
        (self.root / "autostart").touch()
        (self.state / "restored").write_text("previous\n")
        saved = self.state / "packages.txt"
        saved.write_text("vlc\n")
        self.ns["refresh"]()
        with patch.object(subprocess, 'run') as run:
            self.assertNotEqual(0, self.ns['packages']())
            run.assert_not_called()
            self.assertNotEqual(0, self.ns['install']())
            self.assertIn('--msgbox', run.call_args.args[0])
        self.assertTrue(self.entry.exists())
        self.assertEqual("vlc\n", saved.read_text())
        (self.state / "restored").write_text("current\n")
        self.assertFalse(self.ns["restoring"]())

    def test_incomplete_language_or_missing_snapshot_keeps_retry_and_original_locale(self):
        core = self.ns["PACKAGES"]
        language = "libreoffice-l10n-zh-cn"
        expected = [*core, language]
        saved = self.state / 'packages.txt'
        saved.write_text('\n'.join(core))
        ready = list(core)
        def apt(argv, **kwargs):
            status = ''.join(p + "\tinstalled\n" for p in ready)
            return subprocess.CompletedProcess(argv, 0, stdout=status)
        with patch.object(subprocess, 'run', side_effect=apt):
            self.assertNotEqual(0, self.ns["packages"]())
            self.ns['installed'] = runpy.run_path(str(SCRIPT))['installed']
            self.ns['installed'].__globals__.update(STATE=self.state, APT=self.apt, RESTORE=self.root / 'autostart')
            with patch.object(Path, "is_file", return_value=True):
                self.assertFalse(self.ns["installed"]())
            self.ns["refresh"]()
            self.assertTrue(self.entry.exists())
            ready.append(language)
            os.environ["LANG"] = "en_US.UTF-8"
            self.assertNotEqual(0, self.ns["packages"]())
            self.assertEqual(expected, (self.state / "office.pending").read_text().splitlines())
            saved.write_text('\n'.join(expected))
            self.assertEqual(0, self.ns["packages"]())
            self.assertEqual(expected, (self.state / 'office.packages').read_text().splitlines())
            with patch.object(Path, "is_file", return_value=True):
                self.ns['refresh']()
            self.assertFalse(self.entry.exists())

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
