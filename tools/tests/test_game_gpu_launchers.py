import os
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
KEYS = ("TU_DEBUG", "DROIDDECK_GAME_TU_DEBUG", "MESA_LOADER_DRIVER_OVERRIDE", "GALLIUM_DRIVER",
        "LIBGL_KOPPER_DRI2", "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "MESA_NO_ERROR", "DROIDDECK_GAME_MESA_NO_ERROR")
SESSION = {"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": ""}
GPU_SESSION = {"MESA_LOADER_DRIVER_OVERRIDE": "zink", "GALLIUM_DRIVER": "zink",
               "LIBGL_KOPPER_DRI2": "true", "VK_ICD_FILENAMES": "/runtime/turnip.json",
               "VK_DRIVER_FILES": "/runtime/turnip.json"}


class GameGpuLaunchersTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.out = self.tmp / "env"
        self.tools = self.tmp / "tools"
        self.tools.mkdir()
        self.app = self.tmp / "app/org.example.App/x86_64/stable/active"
        (self.app / "files/bin").mkdir(parents=True)
        self.report = self.tools / "report"
        self.report.write_text("#!/bin/sh\nfor k in %s; do eval \"echo $k=\\${$k-unset}\"; done > %s\n"
                               % (" ".join(KEYS), self.out))
        self.report.chmod(0o755)
        flatpak = self.tools / "flatpak"
        self.permissions = self.tmp / "permissions"
        self.args = self.tmp / "args"
        self.overrides = self.tmp / "overrides"
        self.overrides.mkdir()
        flatpak.write_text("#!/bin/sh\n"
                           "if [ \"$1\" = override ]; then cat \"%s/${2#--}-${4:-global}\" 2>/dev/null; exit 0; fi\n"
                           "if [ \"$1\" = info ]; then\n"
                           "  shift; app=; show=; deployment=\n"
                           "  for a; do case $a in\n"
                           "    --arch=*) deployment=$deployment-${a#*=} ;;\n"
                           "    --show-permissions) show=1 ;;\n"
                           "    -*) ;;\n"
                           "    *) if [ -z \"$app\" ]; then app=$a; else deployment=$deployment-$a; fi ;;\n"
                           "  esac; done\n"
                           "  case $app in app/*/*) app=${app#app/}; app=${app%%%%/*} ;; esac\n"
                           "  [ \"$app\" = org.example.App ] || exit 0\n"
                           "  if [ -n \"$show\" ]; then cat %s$deployment 2>/dev/null; else echo %s; fi\n"
                           "  exit 0\n"
                           "fi\n"
                           "printf '%%s\\n' \"$@\" > %s\n"
                           "exec %s\n" % (self.overrides, self.permissions, self.app, self.args, self.report))
        flatpak.chmod(0o755)

    def chromium(self):
        (self.app / "files/lib/browser").mkdir(parents=True)
        (self.app / "files/lib/browser/chrome_100_percent.pak").write_bytes(b"")

    def run_env(self, command, session):
        env = {k: v for k, v in os.environ.items() if k not in KEYS + ("DBUS_SESSION_BUS_ADDRESS", "GAMESCOPE_WAYLAND_DISPLAY")}
        env.update(session, PATH="%s:%s" % (self.tools, env.get("PATH", "/usr/bin:/bin")),
                   DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        result = subprocess.run(command, env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        return dict(line.split("=", 1) for line in self.out.read_text().splitlines())

    def wrapper(self, *args, session=SESSION):
        return self.run_env([sys.executable, str(BIN / "droiddeck-game-gpu"), *args, "--", str(self.report)], session)

    def flatpak(self, session=SESSION, options=(), app="org.example.App"):
        return self.run_env(["bash", str(BIN / "droiddeck-flatpak-run"), *options, "--command=app", app], session)

    def test_the_wrapper_gives_a_program_the_game_setting(self):
        self.assertEqual({key: "unset" for key in KEYS}, self.wrapper())
        self.assertEqual("gmem", self.wrapper(session={"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "gmem"})["TU_DEBUG"])

    def test_non_flatpak_programs_keep_the_session_gpu_path(self):
        values = self.wrapper(session=GPU_SESSION)
        self.assertEqual(GPU_SESSION, {key: values[key] for key in GPU_SESSION})

    def test_the_wrapper_keeps_the_session_setting_for_chromium(self):
        values = self.wrapper("--chromium")
        self.assertEqual(("sysmem", "unset"), (values["TU_DEBUG"], values["DROIDDECK_GAME_TU_DEBUG"]))
        self.assertEqual("unset", self.wrapper("--for", str(self.app / "files"))["TU_DEBUG"])
        self.chromium()
        self.assertEqual("sysmem", self.wrapper("--for", str(self.app / "files"))["TU_DEBUG"])

    def test_programs_get_gl_error_checks_back_while_chromium_keeps_the_client_setting(self):
        session = dict(GPU_SESSION, MESA_NO_ERROR="1", DROIDDECK_GAME_MESA_NO_ERROR="")
        values = self.wrapper(session=session)
        self.assertEqual(("unset", "unset"), (values["MESA_NO_ERROR"], values["DROIDDECK_GAME_MESA_NO_ERROR"]))
        self.assertEqual(GPU_SESSION, {key: values[key] for key in GPU_SESSION})
        self.assertEqual("1", self.wrapper("--chromium", session=session)["MESA_NO_ERROR"])
        self.assertEqual("unset", self.flatpak(session)["MESA_NO_ERROR"])
        self.assertEqual("1", self.wrapper(session={"MESA_NO_ERROR": "1"})["MESA_NO_ERROR"])

    def test_without_the_game_setting_the_wrapper_changes_nothing(self):
        self.assertEqual("sysmem", self.wrapper(session={"TU_DEBUG": "sysmem"})["TU_DEBUG"])
        self.assertEqual("unset", self.wrapper(session={})["TU_DEBUG"])

    def test_the_wrapper_reports_a_missing_program(self):
        result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-gpu"), "--", str(self.tmp / "missing")],
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(127, result.returncode)
        self.assertEqual(2, subprocess.run([sys.executable, str(BIN / "droiddeck-game-gpu")], capture_output=True,
                                           timeout=30).returncode)

    def test_a_flatpak_app_gets_the_game_setting(self):
        self.assertEqual({key: "unset" for key in KEYS}, self.flatpak(session=dict(SESSION, **GPU_SESSION)))
        self.assertEqual("nolrz", self.flatpak({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "nolrz"})["TU_DEBUG"])

    def test_a_chromium_flatpak_keeps_the_session_setting(self):
        self.chromium()
        values = self.flatpak()
        self.assertEqual(("sysmem", "unset"), (values["TU_DEBUG"], values["DROIDDECK_GAME_TU_DEBUG"]))

    def test_a_flatpak_without_the_game_setting_is_unchanged(self):
        self.assertEqual("sysmem", self.flatpak({"TU_DEBUG": "sysmem"})["TU_DEBUG"])

    def grant(self, filesystems, deployment=""):
        Path("%s%s" % (self.permissions, deployment)).write_text(
            "[Context]\nshared=network;ipc;\nfilesystems=%s\n" % filesystems)

    def flatpak_filesystems(self, granted, options=()):
        self.grant(granted)
        self.flatpak(dict(SESSION, HOME="/root"), options=options)
        return [a for a in self.args.read_text().splitlines() if a.startswith("--filesystem=")]

    def test_host_access_reaches_the_home_folder_and_its_mounts(self):
        self.assertEqual(["--filesystem=home:ro"],
                         self.flatpak_filesystems("host:ro;xdg-run/gamescope-0:ro;xdg-desktop:create;"))
        self.assertEqual(["--filesystem=home"], self.flatpak_filesystems("xdg-desktop;host;"))
        self.assertEqual(["--filesystem=home"], self.flatpak_filesystems("host:create;"))

    def test_apps_without_host_access_or_with_their_own_home_grant_are_unchanged(self):
        self.assertEqual([], self.flatpak_filesystems("home:ro;host;"))
        self.assertEqual([], self.flatpak_filesystems("host;home;"))
        self.assertEqual([], self.flatpak_filesystems("host-os:ro;host-etc;xdg-download;"))
        self.assertEqual([], self.flatpak_filesystems(""))
        self.permissions.unlink()
        self.flatpak()
        args = self.args.read_text().splitlines()
        self.assertEqual(["--command=app", "org.example.App"], args[-2:])
        self.assertFalse([a for a in args if a.startswith("--filesystem=")])

    def override(self, layer, filesystems):
        (self.overrides / layer).write_text("[Context]\nfilesystems=%s\n" % filesystems)

    def test_a_stored_home_denial_keeps_the_home_folder_hidden(self):
        for layer in ("system-global", "system-org.example.App", "user-global", "user-org.example.App"):
            self.override(layer, "xdg-download;!home;")
            self.assertEqual([], self.flatpak_filesystems("host:ro;"), layer)
            (self.overrides / layer).unlink()

    def test_stored_overrides_without_a_home_denial_keep_the_home_grant(self):
        self.override("user-org.example.App", "xdg-download;!xdg-music;")
        self.override("system-global", "!home-extra;")
        self.assertEqual(["--filesystem=home:ro"], self.flatpak_filesystems("host:ro;"))

    def test_a_launch_time_host_or_home_denial_keeps_the_home_folder_hidden(self):
        for denial in ("--nofilesystem=host", "--nofilesystem=host:reset", "--nofilesystem=home", "--nofilesystem=home:ro"):
            self.assertEqual([], self.flatpak_filesystems("host;", options=(denial,)), denial)
        self.assertEqual(["--filesystem=home"], self.flatpak_filesystems("host;", options=("--nofilesystem=xdg-music",)))

    def test_a_denial_of_the_session_home_path_keeps_the_home_folder_hidden(self):
        for layer in ("system-global", "user-org.example.App"):
            self.override(layer, "!/root;")
            self.assertEqual([], self.flatpak_filesystems("host:ro;"), layer)
            (self.overrides / layer).unlink()
        for denial in ("--nofilesystem=/root", "--nofilesystem=/root/", "--nofilesystem=~", "--nofilesystem=~/"):
            self.assertEqual([], self.flatpak_filesystems("host;", options=(denial,)), denial)

    def test_unrelated_path_denials_keep_the_home_grant(self):
        self.override("user-org.example.App", "!/root/Games;!/home;")
        self.assertEqual(["--filesystem=home"], self.flatpak_filesystems("host;"))
        self.assertEqual(["--filesystem=home:ro"],
                         self.flatpak_filesystems("host:ro;", options=("--nofilesystem=/root/ROMs/private",)))

    def test_the_home_grant_follows_the_launch_time_host_mode(self):
        self.assertEqual(["--filesystem=home:ro", "--filesystem=host:ro"],
                         self.flatpak_filesystems("host;", options=("--filesystem=host:ro",)))
        self.assertEqual(["--filesystem=home", "--filesystem=host"],
                         self.flatpak_filesystems("host:ro;", options=("--filesystem=host",)))
        self.assertEqual(["--filesystem=home:ro", "--filesystem=host:ro"],
                         self.flatpak_filesystems("xdg-download;", options=("--filesystem=host:ro",)))
        self.assertEqual(["--filesystem=home", "--filesystem=xdg-music:ro"],
                         self.flatpak_filesystems("host;", options=("--filesystem=xdg-music:ro",)))

    def test_an_explicit_launch_time_home_grant_is_left_alone(self):
        for grant in ("--filesystem=home:ro", "--filesystem=/root:ro", "--filesystem=~"):
            self.assertEqual([grant], self.flatpak_filesystems("host;", options=(grant,)), grant)
        self.assertEqual(["--filesystem=host"], self.flatpak_filesystems("home:ro;host;", options=("--filesystem=host",)))

    def test_the_home_grant_follows_the_launched_deployment(self):
        self.grant("xdg-download;", "-x86_64")
        self.assertEqual([], self.flatpak_filesystems("host:ro;", options=("--arch=x86_64",)))
        self.grant("host:ro;", "-x86_64")
        self.assertEqual(["--filesystem=home:ro"], self.flatpak_filesystems("xdg-download;", options=("--arch=x86_64",)))
        self.grant("host;", "-beta")
        self.assertEqual(["--filesystem=home"], self.flatpak_filesystems("", options=("--branch=beta",)))
        self.grant("", "-x86_64-beta")
        self.assertEqual([], self.flatpak_filesystems("host;", options=("--branch=beta", "--arch=x86_64")))
        self.grant("host:ro;", "-stable")
        self.assertEqual(["--filesystem=home:ro"], self.flatpak_filesystems("", options=("--user", "--branch=stable")))

    def test_a_sandboxed_launch_ignores_the_stored_host_access(self):
        self.override("user-org.example.App", "!home;")
        self.assertEqual([], self.flatpak_filesystems("host;", options=("--sandbox",)))
        self.assertEqual(["--filesystem=home:ro", "--filesystem=host:ro"],
                         self.flatpak_filesystems("host;", options=("--sandbox", "--filesystem=host:ro")))
        self.assertEqual(["--filesystem=host"],
                         self.flatpak_filesystems("", options=("--sandbox", "--nofilesystem=home", "--filesystem=host")))
        self.assertEqual([], self.flatpak_filesystems("host;", options=("--nofilesystem=xdg-music",)))

    def test_a_launch_of_another_commit_gets_no_inferred_home_grant(self):
        self.assertEqual([], self.flatpak_filesystems("host;", options=("--commit=old",)))
        self.assertEqual(["--filesystem=host:ro"],
                         self.flatpak_filesystems("", options=("--commit=old", "--filesystem=host:ro")))
        self.assertEqual(["--filesystem=home"], self.flatpak_filesystems("host;", options=("--runtime-commit=old",)))

    def test_the_game_setting_follows_the_launched_commit(self):
        old = self.app.parent / "old/files/lib/browser"
        old.mkdir(parents=True)
        (old / "chrome_100_percent.pak").write_bytes(b"")
        game = {"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "nolrz"}
        self.assertEqual("nolrz", self.flatpak(game)["TU_DEBUG"])
        self.assertEqual("sysmem", self.flatpak(game, options=("--commit=old",))["TU_DEBUG"])

    def test_the_game_setting_follows_a_retained_removed_commit(self):
        kept = self.tmp / ".removed/org.example.App-kept/files/lib/browser"
        kept.mkdir(parents=True)
        (kept / "chrome_100_percent.pak").write_bytes(b"")
        game = {"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "nolrz"}
        self.assertEqual("sysmem", self.flatpak(game, options=("--commit=kept",))["TU_DEBUG"])
        self.assertEqual("nolrz", self.flatpak(game, options=("--commit=missing",))["TU_DEBUG"])
        ref = "app/org.example.App/x86_64/stable"
        self.assertEqual("sysmem", self.flatpak(game, options=("--commit=kept",), app=ref)["TU_DEBUG"])
        self.assertEqual("nolrz", self.flatpak(game, options=("--commit=missing",), app=ref)["TU_DEBUG"])

    def test_a_snap_gets_the_game_setting_unless_it_is_chromium(self):
        try:
            snap_run = runpy.run_path(str(BIN / "droiddeck-snap-run"))
        except ImportError:
            self.skipTest("PyYAML is not installed")
        gpu = snap_run["game_gpu"]
        snap = self.app / "files"
        self.assertEqual({"KEEP": "1"}, gpu(dict(SESSION, KEEP="1"), str(snap)))
        self.assertEqual({"TU_DEBUG": "nolrz"}, gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "nolrz"}, str(snap)))
        self.chromium()
        self.assertEqual({"TU_DEBUG": "sysmem"}, gpu(dict(SESSION), str(snap)))


if __name__ == "__main__":
    unittest.main()
