import os
from pathlib import Path
import subprocess
import tempfile
import unittest


HELPER = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-kwin-qpainter"
NAME = "org.kde.plasmashell.desktop"
ENTRY = "[Desktop Entry]\nType=Application\nExec=/usr/bin/plasmashell --no-respawn\nOnlyShowIn=KDE;\n"


class KWinQPainterTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.user = self.root / "user"
        self.runtime = self.root / "runtime"
        self.system = self.root / "KDE defaults"
        self.stock = self.root / "system"
        self.entry = self.stock / "autostart" / NAME
        self.entry.parent.mkdir(parents=True)
        self.entry.write_text(ENTRY)
        self.hook = self.user / "plasma-workspace/env/99-droiddeck-kwin-qpainter.sh"
        self.override = self.runtime / "droiddeck-qpainter/autostart" / NAME
        self.tool = self.root / "droiddeck-kwin-qpainter"
        self.tool.write_text(HELPER.read_text().replace("/usr/local/bin/droiddeck-kwin-qpainter --prepare",
                                                       f'"{self.tool}" --prepare'))
        self.tool.chmod(0o755)
        self.dirs = f"{self.system}:{self.stock}"
        self.env = dict(os.environ, HOME=str(self.root), XDG_CONFIG_HOME=str(self.user), XDG_CONFIG_DIRS=self.dirs,
                        XDG_RUNTIME_DIR=str(self.runtime), DD_DESKTOP="1", KWIN_COMPOSE="O2")
        self.env.pop("QT_QUICK_BACKEND", None)

    def command(self, op, ok=True):
        result = subprocess.run([self.tool, op], env=self.env, text=True, capture_output=True)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result.stdout.strip()

    def start(self, **changes):
        command = '. "$1"; printf "%s\\n" "$KWIN_COMPOSE" "${QT_QUICK_BACKEND-unset}" "$XDG_CONFIG_DIRS"'
        result = subprocess.run(["sh", "-eu", "-c", command, "sh", self.hook],
                                env={**self.env, **changes}, capture_output=True, check=True, text=True)
        return result.stdout.splitlines()

    def test_start_selects_only_the_plasma_process_and_preserves_other_entries(self):
        self.entry.write_text(ENTRY + "[Desktop Action Help]\nExec=helper\n")
        self.assertEqual(self.command("status"), "disabled")
        self.command("enable")
        self.command("enable")
        self.assertEqual(self.command("status"), "enabled")
        self.assertEqual(self.start(), ["Q", "unset", f"{self.override.parents[1]}:{self.dirs}"])
        self.assertEqual(self.override.read_text(), self.entry.read_text().replace("--no-respawn", "--no-respawn -- --device=software"))
        self.command("disable")
        self.command("disable")
        self.assertEqual(self.command("status"), "disabled")

    def test_other_sessions_keep_their_compositor_and_config_paths(self):
        self.command("enable")
        for env in ({"DD_DESKTOP": "0"}, {"KWIN_COMPOSE": "Q"}, {"XDG_RUNTIME_DIR": ""}):
            with self.subTest(env=env):
                self.assertEqual(self.start(**env), [env.get("KWIN_COMPOSE", "O2"), "unset", self.dirs])
                self.assertFalse(self.override.exists())

    def test_respects_higher_priority_configuration_and_custom_user_entries(self):
        vendor = self.system / "autostart" / NAME
        vendor.parent.mkdir(parents=True)
        vendor.write_text(ENTRY.replace("--no-respawn", "--replace"))
        self.command("enable")
        self.start()
        self.assertIn("plasmashell --replace -- --device=software", self.override.read_text())
        user_entry = self.user / "autostart" / NAME
        user_entry.parent.mkdir()
        user_entry.symlink_to(self.root / "missing")
        self.assertEqual(self.start(), ["O2", "unset", self.dirs])
        self.command("disable")
        self.command("enable", ok=False)
        self.assertTrue(user_entry.is_symlink())

    def test_missing_hidden_or_unrecognized_shell_keeps_both_settings(self):
        self.command("enable")
        for text in (None, ENTRY + "Hidden=true\n", ENTRY.replace("/usr/bin/plasmashell", "/opt/custom-shell"),
                     ENTRY + "Exec=/usr/bin/plasmashell\n", ENTRY.replace("--no-respawn", "--device=custom")):
            with self.subTest(entry=text):
                if text is None:
                    self.entry.unlink()
                else:
                    self.entry.write_text(text)
                self.assertEqual(self.start(), ["O2", "unset", self.dirs])
                self.assertFalse(self.override.exists())

    def test_foreign_file_and_dangling_link_are_preserved(self):
        self.hook.parent.mkdir(parents=True)
        self.hook.write_text("user hook")
        for symlink in (False, True):
            with self.subTest(symlink=symlink):
                if symlink:
                    self.hook.unlink()
                    self.hook.symlink_to(self.root / "missing")
                self.assertEqual(self.command("status"), "conflict")
                self.command("enable", ok=False)
                self.command("disable", ok=False)
                self.assertTrue(self.hook.is_symlink() if symlink else self.hook.read_text() == "user hook")
