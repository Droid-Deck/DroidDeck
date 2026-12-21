import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


HELPER = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-kwin-qpainter"
NAME = "org.kde.plasmashell.desktop"
INSTALLED = "installed 4:6.6.7-0ubuntu0.1+droiddeck1"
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
                        XDG_RUNTIME_DIR=str(self.runtime), DD_DESKTOP="1", DD_KWIN_QPAINTER_HOOK="1", KWIN_COMPOSE="O2")
        self.env.pop("QT_QUICK_BACKEND", None)
        for name in ("DD_VKBRIDGE", "VKBRIDGE_SOCKET", "DD_VKBRIDGE_FALLBACK_ICD", "DD_XWAYLAND_PANVK_ROUTE"):
            self.env.pop(name, None)
        self.query = self.root / "dpkg-query"
        self.query.write_text("""#!/bin/sh
case "$3" in
    kwin-wayland) echo "$TEST_KWIN" ;;
    libkwin6) echo "$TEST_LIBKWIN" ;;
    *) exit 1 ;;
esac
exit "${TEST_QUERY_RC:-0}"
""")
        self.query.chmod(0o755)
        self.env.update(PATH=f"{self.root}:{os.environ['PATH']}",
                        TEST_KWIN=INSTALLED, TEST_LIBKWIN=INSTALLED)

    def command(self, op, ok=True, **changes):
        result = subprocess.run([self.tool, op], env=self.env | changes, text=True, capture_output=True)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result.stdout.strip()

    def start(self, **changes):
        command = '. "$1"; printf "%s\\n" "$KWIN_COMPOSE" "${QT_QUICK_BACKEND-unset}" "$XDG_CONFIG_DIRS"'
        result = subprocess.run(["/bin/sh", "-eu", "-c", command, "sh", self.hook],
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

    def test_saved_hook_stays_dormant_after_rolling_back_the_launcher(self):
        launcher = Path(__file__).resolve().parents[1] / "linuxfs/desktop/droiddeck-desktop"
        self.assertIn("export DD_KWIN_QPAINTER_HOOK=1", launcher.read_text().splitlines())
        self.command("enable")
        saved = self.hook.read_bytes()
        self.env.pop("DD_KWIN_QPAINTER_HOOK")
        self.assertEqual(self.start(), ["O2", "unset", self.dirs])
        self.assertFalse(self.override.exists())
        self.assertEqual(self.hook.read_bytes(), saved)
        self.assertEqual(self.command("status"), "enabled")
        self.assertEqual(self.start(DD_KWIN_QPAINTER_HOOK="1")[0], "Q")
        self.command("disable")
        self.assertFalse(self.hook.exists())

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

    def test_unsupported_or_incomplete_runtime_does_not_install_a_hook(self):
        for changes in ({"TEST_KWIN": "installed 6.8.3"}, {"TEST_LIBKWIN": "installed 4:6.6.7-0ubuntu0.1"},
                        {"TEST_LIBKWIN": ""}, {"TEST_KWIN": INSTALLED.replace("installed", "unpacked")},
                        {"TEST_QUERY_RC": "1"}):
            with self.subTest(**changes):
                self.command("enable", ok=False, **changes)
                self.assertFalse(self.hook.exists())

    def test_existing_preference_survives_an_incompatible_upgrade_and_can_be_disabled(self):
        self.command("enable")
        saved = self.hook.read_bytes()
        self.env["TEST_LIBKWIN"] = "installed 4:6.8.3-1"
        self.assertEqual(self.start(), ["O2", "unset", self.dirs])
        self.assertFalse(self.override.exists())
        self.assertEqual(self.hook.read_bytes(), saved)
        self.assertEqual(self.command("status"), "enabled")
        self.command("disable")
        self.assertEqual(self.command("status"), "disabled")

    def test_missing_package_tool_keeps_the_configured_route(self):
        self.command("enable")
        self.query.unlink()
        for tool in ("sh", "awk", "mkdir", "mktemp", "mv", "rm"):
            (self.root / tool).symlink_to(shutil.which(tool))
        self.assertEqual(self.start(PATH=str(self.root)), ["O2", "unset", self.dirs])
        self.assertFalse(self.override.exists())

    def test_bridge_and_split_routes_keep_their_compositor(self):
        self.command("enable")
        for changes in ({"DD_VKBRIDGE": "1"}, {"VKBRIDGE_SOCKET": "/bridge"},
                        {"DD_VKBRIDGE": "0", "DD_VKBRIDGE_FALLBACK_ICD": "/panvk"},
                        {"DD_XWAYLAND_PANVK_ROUTE": "1"}):
            with self.subTest(**changes):
                self.assertEqual(self.start(**changes), ["O2", "unset", self.dirs])
                self.assertFalse(self.override.exists())
        self.assertEqual(self.start(DD_VKBRIDGE="0"), ["Q", "unset", f"{self.override.parents[1]}:{self.dirs}"])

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
