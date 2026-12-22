import ctypes
import fcntl
import json
import os
import shutil
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

RUN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-appimage-run"
KEYS = ("DROIDDECK_APP_DIR", "APPDIR", "APPIMAGE", "TU_DEBUG", "DROIDDECK_GAME_TU_DEBUG", "QT_QPA_PLATFORM", "WAYLAND_DISPLAY", "SDL_VIDEODRIVER", "XDG_SESSION_TYPE", "QT_WAYLAND_DISABLE_WINDOWDECORATION", "DISABLE_GAMESCOPE_WSI", "QTWEBENGINE_DISABLE_SANDBOX")
QUICK = ("usr/lib/libQt6Quick.so.6", "usr/lib/libvulkan.so.1", "usr/plugins/platforms/libqwayland-generic.so")
RUN_MODE = {"GAMESCOPE_WAYLAND_DISPLAY": "gamescope-0", "WAYLAND_DISPLAY": "gamescope-0", "DISPLAY": ":0",
            "QT_QPA_PLATFORM": "xcb", "SDL_VIDEODRIVER": "x11", "XDG_SESSION_TYPE": "x11"}
DESKTOP = {"WAYLAND_DISPLAY": "wayland-1", "DISPLAY": ":1", "QT_QPA_PLATFORM": "wayland;xcb",
           "SDL_VIDEODRIVER": "wayland,x11", "XDG_SESSION_TYPE": "wayland"}


class AppImageRunTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.dir = self.tmp / "opennow"
        self.out = self.tmp / "env"
        app = self.dir / "app"
        app.mkdir(parents=True)
        run = app / "AppRun"
        run.write_text("#!/bin/sh\nfor k in %s; do eval \"echo $k=\\${$k-unset}\"; done > %s\n" % (" ".join(KEYS), self.out))
        run.chmod(0o755)

    def bundle(self, *paths):
        for path in paths:
            lib = self.dir / "app" / path
            lib.parent.mkdir(parents=True, exist_ok=True)
            lib.write_bytes(b"")

    def launch(self, session, *args):
        session_keys = KEYS + ("GAMESCOPE_WAYLAND_DISPLAY", "DISPLAY", "ELECTRON_RUN_AS_NODE",
                               "DD_MALI_RENDER_STANDIN", "DD_INSIDE", "DD_DESKTOP_GPU_CHILD")
        env = {k: v for k, v in os.environ.items() if k not in session_keys}
        env.update(session, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        result = subprocess.run(["bash", str(RUN), str(self.dir), *args], env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        return dict(line.split("=", 1) for line in self.out.read_text().splitlines()), result.stdout

    def test_a_start_meant_for_an_import_does_not_start_a_later_one(self):
        (self.dir / ".instance").write_text("first")
        self.launch({}, "x")
        env = dict(os.environ, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        for instance, code in (("first", 0), ("second", 127)):
            with self.subTest(instance=instance):
                (self.dir / ".instance").write_text(instance)
                self.out.unlink(missing_ok=True)
                result = subprocess.run(["bash", str(RUN), str(self.dir)], env=dict(env, DD_APPIMAGE_INSTANCE="first"),
                                        capture_output=True, text=True, timeout=30)
                self.assertEqual(code, result.returncode, result.stderr)
                self.assertEqual(code == 0, self.out.exists())

    def test_a_link_only_one_import_has_leads_to_it(self):
        (self.dir / ".import-of-first").symlink_to(".")
        env = dict(os.environ, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        start = lambda: subprocess.run(["bash", str(RUN), str(self.dir / ".import-of-first")], env=env, capture_output=True, text=True, timeout=30)
        result = start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("DROIDDECK_APP_DIR=%s\n" % self.dir, self.out.read_text())
        (self.dir / ".import-of-first").unlink()
        self.assertEqual(127, start().returncode)

    def test_an_app_from_before_versions_is_started_where_it_is(self):
        env, _ = self.launch({})
        self.assertEqual(str(self.dir / "app"), env["APPDIR"])
        self.assertFalse((self.dir / "app").is_symlink())

    def test_a_started_version_lists_what_it_starts_as_itself(self):
        self.launch({})
        self.assertEqual("AppRun", (self.dir / "app/.droiddeck-programs").read_text().splitlines()[0])

    def test_an_unpacked_copy_that_cannot_run_is_unpacked_again(self):
        image = self.dir / "image.AppImage"
        image.write_bytes(b"\x7fELF")
        state = subprocess.run(["stat", "-Lc", "%s %y %i", "--", str(image)], env=dict(os.environ, TZ="UTC0"),
                               capture_output=True, text=True, check=True).stdout
        (self.dir / "app/.droiddeck-image").write_text(state)
        (self.dir / "app/AppRun").chmod(0o644)
        result = subprocess.run(["bash", str(RUN), str(self.dir)], env=dict(os.environ, HOME=str(self.tmp / "home")),
                                capture_output=True, text=True, timeout=30)
        self.assertIn("unpacking it again", result.stdout)
        self.assertEqual(127, result.returncode)
        self.assertTrue((self.dir / "app/AppRun").is_file())

    def test_a_new_copy_that_cannot_be_put_in_place_leaves_the_one_before(self):
        (self.dir / "image.AppImage").write_bytes(b"\x7fELF")
        tools = self.tmp / "tools"
        tools.mkdir()
        (tools / "droiddeck-fex").write_text("#!/bin/bash\nmkdir squashfs-root && install -m755 /dev/null squashfs-root/AppRun\n")
        (tools / "mv").write_text('#!/bin/bash\ncase "$*" in *.unpack.*) exit 1 ;; esac\nexec /bin/mv "$@"\n')
        for tool in tools.iterdir():
            tool.chmod(0o755)
        (self.dir / "app/AppRun").write_text("#!/bin/bash\necho the one before\n")
        (self.dir / "app/AppRun").chmod(0o755)
        local = self.tmp / "run-local"
        local.write_text(RUN.read_text().replace("FEX_TOOL=/usr/local/bin/droiddeck-fex", f"FEX_TOOL={tools}/droiddeck-fex"))
        result = subprocess.run(["bash", str(local), str(self.dir)], capture_output=True, text=True, timeout=30,
                                env=dict(os.environ, HOME=str(self.tmp / "home"), PATH=f"{tools}:{os.environ['PATH']}"))
        self.assertIn("could not be put in place", result.stdout, result)
        self.assertTrue((self.dir / "app/AppRun").is_file(), result)
        self.assertFalse((self.dir / "app/.droiddeck-image").exists())
        self.assertEqual([], list(self.dir.glob(".old.*")) + list(self.dir.glob(".unpack.*")))

    def refresh(self, extract, image=b"\x7fELF", **extra):
        """The launcher with an image to unpack, by an extractor that runs `extract`"""
        (self.dir / "image.AppImage").write_bytes(image)
        tool = self.tmp / "droiddeck-fex"
        tool.write_text("#!/bin/bash\n" + extract)
        tool.chmod(0o755)
        local = self.tmp / "bin/droiddeck-appimage-run"
        local.parent.mkdir()
        for name in ("droiddeck-game-gpu", "droiddeck-session-bus"):
            (local.parent / name).symlink_to(RUN.with_name(name))
        local.write_text(RUN.read_text().replace("FEX_TOOL=/usr/local/bin/droiddeck-fex", f"FEX_TOOL={tool}"))
        return subprocess.run(["bash", str(local), str(self.dir)], capture_output=True, text=True, timeout=30,
                              env=dict(os.environ, HOME=str(self.tmp / "home"), **extra))

    def test_an_app_moved_by_a_start_that_was_stopped_is_put_back(self):
        (self.dir / "app/AppRun").write_text(f"#!/bin/bash\necho before > {self.out}\n")
        (self.dir / "app").rename(self.dir / "app-1")
        (self.dir / ".app.new").symlink_to("app-1")
        result = self.refresh("exit 1\n")
        self.assertIn("could not be unpacked", result.stdout, result)
        self.assertEqual("before\n", self.out.read_text())
        self.assertEqual("app-1", os.readlink(self.dir / "app"))

    def test_an_app_from_before_versions_is_there_all_the_while_it_becomes_one(self):
        (self.dir / "app-left").symlink_to("app-left")
        moves = self.tmp / "path"
        moves.mkdir()
        # every move is one that may be the last: "app" is there before and after it
        for name in ("mv", "python3"):
            (moves / name).write_text(f'#!/bin/bash\n[ "$1" != - ] || exec {shutil.which(name)} "$@"\n{shutil.which(name)} "$@"; code=$?\n'
                                      f'[ -x "{self.dir}/app/AppRun" ] || echo "{name} $*" >> "{self.tmp}/gone"\nexit $code\n')
            (moves / name).chmod(0o755)
        self.refresh("exit 1\n", PATH=f"{moves}:{os.environ['PATH']}")
        self.assertFalse((self.tmp / "gone").exists())
        version = os.readlink(self.dir / "app")
        self.assertEqual([version], [path.name for path in self.dir.glob("app-*")])
        self.assertTrue((self.dir / version / "AppRun").is_file())

    def test_an_app_from_before_versions_becomes_one_where_names_cannot_be_exchanged(self):
        path = self.tmp / "path"
        path.mkdir()
        (path / "python3").write_text("#!/bin/sh\nexit 1\n")
        (path / "python3").chmod(0o755)
        self.refresh("exit 1\n", PATH=f"{path}:{os.environ['PATH']}")
        version = os.readlink(self.dir / "app")
        self.assertEqual([version], [path.name for path in self.dir.glob("app-*")])
        self.assertTrue((self.dir / version / "AppRun").is_file())

    def test_a_new_image_that_cannot_be_unpacked_is_told_of(self):
        path = self.tmp / "path"
        path.mkdir()
        told = self.tmp / "told"
        (path / "notify-send").write_text(f'#!/bin/bash\n[ ! -e /proc/self/fd/7 ] || echo locked >> "{told}"\nprintf "%s\\n" "$@" >> "{told}"\n')
        (path / "notify-send").chmod(0o755)
        env = {"PATH": f"{path}:{os.environ['PATH']}", "DBUS_SESSION_BUS_ADDRESS": "unix:path=/dev/null"}
        self.refresh("exit 1\n", **env)
        self.until(lambda: told.exists() and "free space" in told.read_text())
        self.assertIn("opennow was not updated\n", told.read_text())
        self.assertNotIn("locked", told.read_text())

    def begin(self, *args):
        env = dict(os.environ, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        started = subprocess.Popen(["bash", str(args[0]) if args else str(RUN), str(self.dir)], env=env,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.addCleanup(started.stdout.close)
        self.addCleanup(started.wait)
        self.addCleanup(started.kill)
        return started

    def until(self, there, seconds=15):
        end = time.monotonic() + seconds
        while not there():
            self.assertLess(time.monotonic(), end, "it did not happen")
            time.sleep(0.02)

    def test_a_running_app_from_before_versions_stays_where_it_is(self):
        go = self.tmp / "go"
        self.addCleanup(go.touch)
        (self.dir / "app/AppRun").write_text(f"#!/bin/bash\necho run >> {self.out}\nuntil [ -e {go} ]; do sleep 0.05; done\n")
        first = self.begin()
        self.until(self.out.exists)
        (self.dir / "image.AppImage").write_bytes(b"\x7fELF")
        second = self.begin()
        self.until(lambda: self.out.read_text() == "run\nrun\n")
        self.assertFalse((self.dir / "app").is_symlink())
        go.touch()
        for start in (first, second):
            start.wait(20)

    def test_a_start_does_not_change_the_files_of_a_running_app(self):
        go, seen = self.tmp / "go", self.tmp / "seen"
        self.addCleanup(go.touch)
        (self.dir / "app").rename(self.dir / "app-1")
        (self.dir / "app").symlink_to("app-1")
        (self.dir / "app/data").write_text("old")
        (self.dir / "app/AppRun").write_text(
            f"#!/bin/bash\ntouch {self.out}\nuntil [ -e {go} ]; do sleep 0.05; done\ncat \"$APPDIR/data\" data > {seen}\n")
        first = self.begin()
        self.until(self.out.exists)
        result = self.refresh("mkdir squashfs-root && install -m755 /dev/null squashfs-root/AppRun && echo new > squashfs-root/data\n")
        self.assertIn("unpacking it again", result.stdout, result)
        self.assertEqual("new\n", (self.dir / "app/data").read_text())
        go.touch()
        first.wait(20)
        self.assertEqual("oldold", seen.read_text())

    def test_the_version_is_held_until_nothing_of_the_app_runs(self):
        go = self.tmp / "go"
        self.addCleanup(go.touch)
        (self.dir / "app/AppRun").write_text(f"#!/bin/bash\ntouch {self.out}\nuntil [ -e {go} ]; do sleep 0.05; done\n")
        started = self.begin()
        self.until(self.out.exists)
        def held():
            return subprocess.run(["flock", "-xn", str(self.dir / "app/"), "true"]).returncode != 0
        self.assertTrue(held())
        self.assertEqual(0, subprocess.run(["flock", "-xn", str(self.dir / ".lock"), "true"]).returncode)
        go.touch()
        started.wait(20)
        self.assertFalse(held())

    def test_a_start_waits_while_droiddeck_changes_the_import(self):
        with open(self.dir / ".lock", "w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            started = self.begin()
            time.sleep(1)
            self.assertFalse(self.out.exists())
            (self.dir / "app-2").mkdir()
            (self.dir / "app-2/AppRun").write_text(f"#!/bin/bash\necho new > {self.out}\n")
            (self.dir / "app-2/AppRun").chmod(0o755)
            shutil.rmtree(self.dir / "app")
            (self.dir / "app").symlink_to("app-2")
        self.assertEqual(0, started.wait(20))
        self.assertEqual("new\n", self.out.read_text())

    def test_an_import_whose_link_became_its_mark_does_not_start(self):
        (self.dir / "app").rename(self.dir / "app-1")
        (self.dir / "image.AppImage").write_bytes(b"\x7fELF")
        for version in ("app-1", "app-gone"):
            (self.dir / ".removed").unlink(missing_ok=True)
            (self.dir / ".removed").symlink_to(version)
            start = self.begin()
            output, _ = start.communicate(timeout=20)
            self.assertIn("was removed", output)
            self.assertFalse((self.dir / "app").exists() or self.out.exists())

    def test_an_import_removed_before_its_start_does_not_start(self):
        for how in ("marked", "deleted"):
            with self.subTest(how), open(self.dir / ".lock", "w") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                started = self.begin()
                time.sleep(1)
                if how == "marked":
                    (self.dir / ".removed").touch()
                else:
                    self.dir.rename(self.tmp / "gone")
                fcntl.flock(lock, fcntl.LOCK_UN)
                output, _ = started.communicate(timeout=20)
                self.assertEqual(127, started.returncode)
                self.assertIn("was removed", output)
                self.assertFalse(self.out.exists())

    def test_the_curseforge_helpers_launcher_is_not_changed_for_what_the_app_starts(self):
        (self.dir / "app/AppRun").write_text(f"#!/bin/bash\necho \"${{DD_APPIMAGE_RUN-unset}}\" > {self.out}\n")
        env = {k: v for k, v in os.environ.items() if k != "DD_APPIMAGE_RUN"}
        env.update(HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, timeout=30)
        self.assertEqual("unset\n", self.out.read_text())

    def test_an_updater_that_detached_itself_is_waited_for(self):
        done = self.tmp / "done"
        updater = self.tmp / "updater.py"
        updater.write_text("import sys, time\ntime.sleep(4)\nopen(sys.argv[2], 'w').close()\n")
        (self.dir / "app/AppRun").write_text(
            "#!/usr/bin/env python3\nimport subprocess, sys\n"
            f"subprocess.Popen([sys.executable, {str(updater)!r}, {str(self.dir / 'image.AppImage')!r}, {str(done)!r}], cwd='/',\n"
            "                 start_new_session=True, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)\n")
        for python in (True, False):
            with self.subTest(python=python):
                done.unlink(missing_ok=True)
                run = RUN
                if not python:
                    run = self.tmp / "without-python"
                    (self.tmp / "droiddeck-game-gpu").symlink_to(RUN.with_name("droiddeck-game-gpu"))
                    run.write_text(RUN.read_text().replace("command -v python3", "false"))
                self.assertEqual(0, self.begin(run).wait(30))
                self.assertTrue(done.exists())

    def state_of(self, image):
        return subprocess.run(["stat", "-Lc", "%s %y %i", "--", str(image)], env=dict(os.environ, TZ="UTC0"),
                              capture_output=True, text=True, check=True).stdout

    def test_an_image_of_the_same_size_and_time_is_unpacked_too(self):
        image = self.dir / "image.AppImage"
        result = self.refresh(self.TELLS % self.out, image=b"\x7fELF old")
        self.assertEqual("old\n", self.out.read_text(), result)
        new = self.dir / "new"
        new.write_bytes(b"\x7fELF new")
        times = image.stat()
        os.utime(new, ns=(times.st_atime_ns, times.st_mtime_ns))
        new.rename(image)
        subprocess.run(result.args, env=dict(os.environ, HOME=str(self.tmp / "home")), capture_output=True, timeout=30)
        self.assertEqual("new\n", self.out.read_text())

    # an extractor whose copy says which image it is of
    TELLS = ("mkdir squashfs-root && { echo '#!/bin/bash'; echo \"echo $(tail -c 3 \"$2\") > %s\"; } > squashfs-root/AppRun"
             " && chmod 755 squashfs-root/AppRun && chmod 555 squashfs-root\n")

    def test_an_image_replaced_while_it_is_unpacked_is_unpacked_again(self):
        image = self.dir / "image.AppImage"
        once = f"[ -e {self.tmp}/once ] || {{ touch {self.tmp}/once; printf '\\x7fELF two' > {self.tmp}/two; mv {self.tmp}/two {image}; }}\n"
        result = self.refresh(self.TELLS % self.out + once)
        self.assertEqual("two\n", self.out.read_text(), result)
        self.assertEqual(self.state_of(image), (self.dir / "app/.droiddeck-image").read_text())
        self.assertEqual([], list(self.dir.glob(".old.*")) + list(self.dir.glob(".unpack.*")))

    def update_to_x86(self, mv):
        """A start of an arm64 app that was given an x86_64 image, with `mv` in front of the real one"""
        (self.dir / "arch").write_text("arm64\n")
        (self.dir / "app/AppRun").write_text(f"#!/bin/bash\necho before > {self.out}\n")
        tools = self.tmp / "tools"
        tools.mkdir()
        (tools / "mv").write_text("#!/bin/bash\n%s\nexec /bin/mv \"$@\"\n" % mv)
        (tools / "mv").chmod(0o755)
        return self.refresh("mkdir squashfs-root && echo '#!/bin/bash' > squashfs-root/AppRun && chmod 755 squashfs-root/AppRun\n",
                            image=b"\x7fELF".ljust(18, b"\0") + b"\x3e\0", PATH=f"{tools}:{os.environ['PATH']}")

    def test_the_architecture_stays_that_of_the_copy_when_the_new_one_is_not_switched_to(self):
        (self.dir / "app").rename(self.dir / "app-1")
        (self.dir / "app").symlink_to("app-1")
        result = self.update_to_x86('case "$*" in *.app.new*) exit 1 ;; esac')
        self.assertIn("could not be put in place", result.stdout, result)
        self.assertEqual("before\n", self.out.read_text())
        self.assertEqual("arm64", (self.dir / "arch").read_text().strip())

    def test_the_architecture_follows_a_new_copy(self):
        result = self.update_to_x86(":")
        self.assertEqual(0, result.returncode, result)
        self.assertEqual("x86_64", (self.dir / "arch").read_text().strip())

    def test_an_old_copy_put_over_an_update_is_not_taken_for_it(self):
        # DroidDeck puts its update in place between the two moves of a start that unpacked the image before
        image, update = self.dir / "image.AppImage", self.tmp / "update"
        (update / "app").mkdir(parents=True)
        (update / "image.AppImage").write_bytes(b"\x7fELF new")
        (update / "app/AppRun").write_text(f"#!/bin/bash\necho new > {self.out}\n")
        (update / "app/AppRun").chmod(0o755)
        (update / "app/.droiddeck-image").write_text(self.state_of(update / "image.AppImage"))
        tools = self.tmp / "tools"
        tools.mkdir()
        (tools / "mv").write_text('#!/bin/bash\ncase "$*" in *.unpack.*) [ -d %s/app ] && { rm -rf %s/app\n/bin/mv "$@" || exit\n'
                                  '/bin/mv %s/image.AppImage %s; exit; } ;; esac\nexec /bin/mv "$@"\n' % (update, update, update, image))
        (tools / "mv").chmod(0o755)
        result = self.refresh(self.TELLS % self.out, PATH=f"{tools}:{os.environ['PATH']}")
        self.assertEqual("new\n", self.out.read_text(), result)
        self.assertEqual(self.state_of(image), (self.dir / "app/.droiddeck-image").read_text())

    def test_desktop_without_the_optional_helper_clears_the_marker_and_continues(self):
        script = (RUN.parents[4] / "desktop/droiddeck-desktop").read_text()
        block = script.split("export DD_DESKTOP=1", 1)[1].split("sh /usr/local/bin/droiddeck-diversion-stub", 1)[0]
        block = block.replace("/usr/local/bin/droiddeck-chromium-desktop", "./missing")
        result = subprocess.run(["bash", "-eu", "-c", block + '\necho ready-"${DD_MALI_RENDER_STANDIN:-unset}"'],
                                env=dict(os.environ, DD_MALI_RENDER_STANDIN="1"), cwd=self.tmp,
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "ready-unset")

    def test_missing_helper_preserves_appimage_classification_and_x11_default(self):
        local = self.tmp / RUN.name
        shutil.copyfile(RUN, local)
        gpu = self.tmp / "droiddeck-game-gpu"
        gpu.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
        gpu.chmod(0o755)
        env = dict(DESKTOP, PATH="/usr/bin:/bin", DD_MALI_RENDER_STANDIN="1",
                   HOME=str(self.tmp), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        for browser, partial in ((False, False), (True, False), (True, True)):
            if browser:
                self.bundle("chrome_100_percent.pak")
            if partial:
                (self.tmp / "droiddeck-chromium-desktop").write_text("dd_mali_wayland_desktop() { return 0; }\n")
            with self.subTest(browser=browser, partial=partial):
                result = subprocess.run(["bash", str(local), str(self.dir)], capture_output=True, text=True, timeout=10,
                                        env=env)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual("--chromium" in result.stdout.splitlines(), browser)
                self.assertEqual("--ozone-platform=x11" in result.stdout.splitlines(), browser)
                self.assertNotIn("--ozone-platform=wayland", result.stdout)

    def test_only_the_mali_character_device_masquerading_as_a_render_node_matches(self):
        dev = self.tmp / "dev"
        (dev / "dri").mkdir(parents=True)
        mali, node = dev / "mali0", dev / "dri/renderD292"
        cmd = ["bash", "-c", 'source "$1"; dd_mali_render_standin "$2"', "test",
               str(RUN.with_name("droiddeck-chromium-desktop")), str(dev)]
        mali.symlink_to("/dev/null")
        node.symlink_to("/dev/zero")
        self.assertEqual(1, subprocess.run(cmd).returncode)
        node.unlink()
        node.symlink_to("/dev/null")
        self.assertEqual(0, subprocess.run(cmd).returncode)
        (dev / "dri/renderD128").symlink_to("/dev/zero")
        self.assertEqual(1, subprocess.run(cmd).returncode)
        mali.unlink()
        mali.touch()
        self.assertEqual(1, subprocess.run(cmd).returncode)

    def test_mali_chromium_appimage_preserves_the_wayland_socket_and_caller_arguments(self):
        self.bundle("chrome_100_percent.pak")
        args_file = self.tmp / "args"
        with (self.dir / "app/AppRun").open("a") as f:
            f.write('printf "%s\\n" "$@" > "%s"\n' % ("%s", args_file))
        defaults = ["--ozone-platform=wayland", "--render-node-override="]
        for args, added in [([], defaults), ([defaults[0]], defaults[1:]), (["--ozone-platform=x11"], []),
                            (["--render-node-override=/dev/custom"], defaults[:1])]:
            with self.subTest(args=args):
                env, _ = self.launch(dict(DESKTOP, DD_MALI_RENDER_STANDIN="1"), *args, "file with spaces")
                self.assertEqual("wayland-1", env["WAYLAND_DISPLAY"])
                self.assertEqual(["--no-sandbox", *added, *args, "file with spaces"], args_file.read_text().splitlines())
        self.launch(dict(RUN_MODE, DD_MALI_RENDER_STANDIN="1"))
        self.assertEqual(["--no-sandbox", "--ozone-platform=x11"], args_file.read_text().splitlines())

    def test_a_vulkan_qt_quick_app_draws_on_gamescope_wayland(self):
        self.bundle(*QUICK)
        env, log = self.launch(RUN_MODE)
        self.assertEqual("wayland;xcb", env["QT_QPA_PLATFORM"])
        self.assertEqual("gamescope-0", env["WAYLAND_DISPLAY"])
        self.assertEqual("wayland", env["SDL_VIDEODRIVER"])
        self.assertEqual("wayland", env["XDG_SESSION_TYPE"])
        self.assertEqual("1", env["QT_WAYLAND_DISABLE_WINDOWDECORATION"])
        self.assertEqual("1", env["DISABLE_GAMESCOPE_WSI"])
        self.assertIn("Qt wayland (wayland;xcb)", log)

    def test_a_quick_app_that_loads_vulkan_itself_is_found_by_its_binary(self):
        self.bundle(QUICK[0], QUICK[2])
        binary = self.dir / "app/usr/bin/opennow-qt"
        binary.parent.mkdir(parents=True, exist_ok=True)
        binary.write_bytes(b"\x7fELF\0_ZN7QWindow17setVulkanInstanceEP15QVulkanInstance\0")
        env, _ = self.launch(RUN_MODE)
        self.assertEqual("wayland;xcb", env["QT_QPA_PLATFORM"])
        self.assertEqual("1", env["DISABLE_GAMESCOPE_WSI"])

    def test_other_apps_stay_on_xwayland(self):
        self.bundle("usr/lib/libQt6Widgets.so.6", "usr/lib/libvulkan.so.1", "usr/plugins/platforms/libqxcb.so")
        env, _ = self.launch(RUN_MODE)
        self.assertEqual("xcb", env["QT_QPA_PLATFORM"])
        self.assertEqual("x11", env["SDL_VIDEODRIVER"])
        self.assertEqual("unset", env["QT_WAYLAND_DISABLE_WINDOWDECORATION"])
        self.assertEqual("unset", env["DISABLE_GAMESCOPE_WSI"])

    def test_a_quick_app_without_the_wayland_plugin_stays_on_xwayland(self):
        self.bundle(*QUICK[:2])
        env, log = self.launch(RUN_MODE)
        self.assertEqual("xcb", env["QT_QPA_PLATFORM"])
        self.assertIn("stays on X11", log)

    def test_the_desktop_keeps_its_decorations(self):
        self.bundle(*QUICK)
        env, _ = self.launch(DESKTOP)
        self.assertEqual("wayland;xcb", env["QT_QPA_PLATFORM"])
        self.assertEqual("wayland-1", env["WAYLAND_DISPLAY"])
        self.assertEqual("wayland", env["SDL_VIDEODRIVER"])
        self.assertEqual("unset", env["QT_WAYLAND_DISABLE_WINDOWDECORATION"])
        self.assertEqual("unset", env["DISABLE_GAMESCOPE_WSI"])

    def test_how_the_program_ended_is_logged(self):
        run = self.dir / "app/AppRun"
        run.write_text("#!/bin/sh\nexit 3\n")
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        env.update(RUN_MODE, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        result = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(3, result.returncode)
        self.assertIn("exited with status 3", result.stdout)
        run.write_text("#!/bin/sh\nkill -SEGV $$\n")
        result = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(139, result.returncode)
        self.assertIn("ended by signal 11 (SEGV)", result.stdout)

    def test_a_failed_program_shows_the_log_it_wrote(self):
        home = self.tmp / "home"
        old = home / ".local/share/emulator/log/old.log"
        old.parent.mkdir(parents=True)
        old.write_text("from an earlier run\n")
        os.utime(old, (1, 1))
        (self.dir / "app/AppRun").write_text(
            "#!/bin/sh\nmkdir -p \"$HOME/.local/share/emulator/log\"\n"
            "printf 'Assertion failed: vulkan device\\n\\345\\001\\n' > \"$HOME/.local/share/emulator/log/emulator_log.txt\"\n"
            "kill -ILL $$\n")
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        env.update(RUN_MODE, HOME=str(home), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        result = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True, timeout=30)
        self.assertIn("ended by signal 4 (ILL)", result.stdout)
        self.assertIn("end of %s" % (home / ".local/share/emulator/log/emulator_log.txt"), result.stdout)
        self.assertIn("Assertion failed: vulkan device", result.stdout)
        self.assertNotIn("from an earlier run", result.stdout)
        (self.dir / "app/AppRun").write_text("#!/bin/sh\necho again > \"$HOME/.local/share/emulator/log/emulator_log.txt\"\n")
        result = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True, timeout=30)
        self.assertNotIn("end of", result.stdout)

    def test_the_per_app_choice_wins(self):
        self.bundle(*QUICK)
        (self.dir / "qt").write_text("xcb\n")
        env, log = self.launch(DESKTOP)
        self.assertEqual("xcb", env["QT_QPA_PLATFORM"])
        self.assertIn("Qt xcb (xcb)", log)
        (self.dir / "qt").write_text("wayland\n")
        (self.dir / "app/usr/lib/libQt6Quick.so.6").unlink()
        env, _ = self.launch(RUN_MODE)
        self.assertEqual("wayland;xcb", env["QT_QPA_PLATFORM"])


    def test_a_web_engine_app_starts_as_root_in_either_session(self):
        for session in (RUN_MODE, DESKTOP):
            env, _ = self.launch(session)
            self.assertEqual("1", env["QTWEBENGINE_DISABLE_SANDBOX"])

    def test_wait_loop_waits_for_background_app_without_forking_readlink(self):
        sleep_bin = shutil.which("sleep")
        if not sleep_bin:
            self.skipTest("sleep binary unavailable")
        bg = self.dir / "app/bg-sleep"
        shutil.copyfile(sleep_bin, bg)
        bg.chmod(0o755)
        marker = self.tmp / "bg-done"
        (self.dir / "app/AppRun").write_text(
            f"#!/bin/sh\n( {bg} 3 && : > {marker} ) >/dev/null 2>&1 &\nexit 7\n"
        )
        shim_dir = self.tmp / "shims"
        shim_dir.mkdir()
        readlink_log = self.tmp / "readlink.calls"
        real_readlink = shutil.which("readlink")
        shim = shim_dir / "readlink"
        shim.write_text(f"#!/bin/sh\ncase \"$*\" in */proc/*) echo x >> {readlink_log} ;; esac\nexec {real_readlink} \"$@\"\n")
        shim.chmod(0o755)
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        env.update(
            RUN_MODE,
            HOME=str(self.tmp / "home"),
            DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null",
            PATH=f"{shim_dir}:{os.environ.get('PATH', '/usr/bin:/bin')}",
        )
        result = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(7, result.returncode, result.stderr)
        self.assertTrue(marker.exists(), "wrapper exited before background app finished")
        self.assertFalse(readlink_log.exists(), "python3 wait loop must not fork external readlink")

        # When python3 fails to start (exit 1-127), fall back to the Bash wait loop
        marker.unlink()
        py_shim = shim_dir / "python3"
        py_shim.write_text("#!/bin/sh\nexit 1\n")
        py_shim.chmod(0o755)
        fallback = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(7, fallback.returncode, fallback.stderr)
        self.assertTrue(marker.exists(), "bash fallback exited before background app finished")
        self.assertTrue(readlink_log.exists(), "bash fallback should have run when python3 failed")

    def test_wait_loop_matches_direct_fex_cmdline_cwd_and_sibling_handoff(self):
        script_run = RUN.with_name("droiddeck-script-run")
        for script_path in (RUN, script_run):
            with self.subTest(script=script_path.name):
                src = script_path.read_text()
                py_body = src.split("<<'PY'\n", 1)[1].split("\nPY\n", 1)[0]
                fake_proc = self.tmp / f"proc-{script_path.name}"
                fake_proc.mkdir()
                app_root = self.tmp / f"app-{script_path.name}"
                app_root.mkdir()
                (app_root / "sub").mkdir()

                def add_proc(pid, exe, cmdline=None, cwd=None):
                    p = fake_proc / str(pid)
                    p.mkdir()
                    (p / "exe").symlink_to(exe)
                    if cmdline is not None:
                        (p / "cmdline").write_bytes(cmdline)
                    if cwd is not None:
                        (p / "cwd").symlink_to(cwd)

                add_proc(100, "/usr/bin/unrelated")
                add_proc(101, f"{app_root}/bin/game")
                add_proc(102, "/usr/bin/FEXInterpreter", b"/usr/bin/FEXInterpreter\0" + os.fsencode(f"{app_root}/bin/x86game") + b"\0\xffbad\0")
                add_proc(103, "/usr/bin/FEX", b"/usr/bin/FEX\0/other/bin\0", cwd=str(app_root / "sub"))
                add_proc(104, "/usr/bin/FEX", b"/usr/bin/FEX\0/other/bin\0", cwd=str(app_root))
                add_proc(105, "/usr/bin/FEX", b"/usr/bin/FEX\0/other/bin\0", cwd=f"{app_root}-sibling")

                # Execute the extracted waiter against fake_proc: remove the matched PID across ticks to verify
                # fast-path reuse and sibling handoff across direct exe, FEX cmdline, and FEX cwd matches.
                driver = (
                    "import os, shutil, sys, time\n"
                    "scandirs = 0\n"
                    "sleeps = 0\n"
                    "seen = set()\n"
                    "real_scandir = os.scandir\n"
                    "def counting_scandir(p):\n"
                    "    global scandirs\n"
                    "    if p == sys.argv[3]:\n"
                    "        scandirs += 1\n"
                    "    return real_scandir(p)\n"
                    "os.scandir = counting_scandir\n"
                    "def fake_sleep(_):\n"
                    "    global sleeps\n"
                    "    sleeps += 1\n"
                    "    seen.add(last)\n"
                    "    # Keep first matched PID alive for one extra tick to confirm O(1) fast-path skips os.scandir\n"
                    "    if sleeps == 1:\n"
                    "        return\n"
                    "    shutil.rmtree(os.path.join(sys.argv[3], last), ignore_errors=True)\n"
                    "time.sleep = fake_sleep\n"
                    + py_body.replace('proc = "/proc"', 'proc = sys.argv[3]')
                    + "\nprint(f'sleeps={sleeps} scandirs={scandirs} seen={sorted(seen)}')\n"
                )
                done = subprocess.run(
                    ["python3", "-c", driver, str(app_root), "999999", str(fake_proc)],
                    capture_output=True, text=True, timeout=15,
                )
                self.assertEqual(0, done.returncode, done.stderr)
                self.assertEqual("sleeps=5 scandirs=5 seen=['101', '102', '103', '104']", done.stdout.strip())

    def test_the_launcher_waits_for_a_helper_outside_the_app(self):
        marker = self.tmp / "helper-done"
        (self.dir / "app/AppRun").write_text(f"#!/bin/sh\n(sleep 3; : > {marker}) >/dev/null 2>&1 &\nexit 7\n")
        shims = self.tmp / "shims"
        shims.mkdir()
        python = shims / "python3"
        # Every session process is a child subreaper (preload/subreaper.c); exec keeps the mark.
        prctl = ctypes.CDLL(None).prctl
        for waiter in ("python3", "bash"):
            with self.subTest(waiter=waiter):
                if waiter == "bash":
                    python.write_text("#!/bin/sh\nexit 1\n")
                    python.chmod(0o755)
                env = dict(os.environ, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null",
                           PATH=f"{shims}:{os.environ['PATH']}")
                result = subprocess.run(["bash", str(RUN), str(self.dir)], env=env, capture_output=True, text=True,
                                        timeout=30, preexec_fn=lambda: prctl(36, 1, 0, 0, 0))
                self.assertEqual(7, result.returncode, result.stderr)
                self.assertTrue(marker.exists(), "the launcher ended before the helper")
                marker.unlink()

    def wait_on(self, processes, later=None, **env):
        """Runs the waiter on a made-up /proc; every sleep ends the first process, or starts [later] once none is left."""
        proc = self.tmp / "proc"
        shutil.rmtree(proc, True)
        proc.mkdir()
        driver = (
            "import json, os, shutil, sys, time\n"
            "fake, processes, later = sys.argv[3], json.loads(sys.argv[4]), json.loads(sys.argv[5])\n"
            "slept = []\n"
            "def add(pid, exe, comm, state, ppid):\n"
            "    os.mkdir(f'{fake}/{pid}')\n"
            "    os.symlink(exe, f'{fake}/{pid}/exe')\n"
            "    open(f'{fake}/{pid}/stat', 'w').write(f'{pid} ({comm}) {state} {ppid} 1 1')\n"
            "def sleep(_):\n"
            "    global later\n"
            "    if len(slept) > 20: sys.exit('never ends')\n"
            "    alive = [p[0] for p in processes if os.path.isdir(f'{fake}/{p[0]}')]\n"
            "    slept.append(alive[0] if alive else None)\n"
            "    if alive: shutil.rmtree(f'{fake}/{alive[0]}')\n"
            "    elif later: add(*later); processes.append(later); later = None\n"
            "for p in processes: add(*p)\n"
            "add(os.getpid(), '/usr/bin/python3', 'python3', 'S', sys.argv[2])\n"
            "time.sleep = sleep\n"
            + RUN.read_text().split("<<'PY'\n", 1)[1].split("\nPY\n", 1)[0].replace('proc = "/proc"', "proc = fake")
            + "\nprint(json.dumps(slept))\n"
        )
        environ = {k: v for k, v in os.environ.items() if k != "APPIMAGE"}
        done = subprocess.run(["python3", "-c", driver, "/app", "50", str(proc), json.dumps(processes), json.dumps(later)],
                              env=dict(environ, **env), capture_output=True, text=True, timeout=15)
        self.assertEqual(0, done.returncode, done.stderr)
        return json.loads(done.stdout)

    def test_the_waiter_follows_descendants_but_not_the_bus_zombies_or_itself(self):
        self.assertEqual([], self.wait_on([[60, "/usr/bin/other", "other", "S", 1]]))
        self.assertEqual([61], self.wait_on([[61, "/bin/sh", "a ) (b", "S", 50]]))
        self.assertEqual([62], self.wait_on([[62, "/bin/sh", "sh", "S", 63], [63, "/bin/sh", "sh", "S", 50]])[:1])
        self.assertEqual([], self.wait_on([[64, "/usr/bin/dbus-daemon", "dbus-daemon", "S", 50]]))
        self.assertEqual([], self.wait_on([[65, "/bin/sh", "sh", "Z", 50]]))

    def test_an_app_that_can_update_itself_gets_a_second_look(self):
        old, new = [70, "/app/AppRun", "AppRun", "S", 50], [71, "/app/AppRun", "AppRun", "S", 50]
        self.assertEqual([70, None, 71], self.wait_on([old], new, APPIMAGE="/image.AppImage"))
        self.assertEqual([70], self.wait_on([old], new))

    def test_a_program_drops_the_sessions_sysmem_like_a_steam_game(self):
        env, _ = self.launch(dict(RUN_MODE, TU_DEBUG="sysmem", DROIDDECK_GAME_TU_DEBUG=""))
        self.assertEqual("unset", env["TU_DEBUG"])
        self.assertEqual("unset", env["DROIDDECK_GAME_TU_DEBUG"])

    def test_a_program_gets_the_game_driver_setting(self):
        env, _ = self.launch(dict(RUN_MODE, TU_DEBUG="sysmem", DROIDDECK_GAME_TU_DEBUG="gmem"))
        self.assertEqual("gmem", env["TU_DEBUG"])

    def test_a_chromium_app_keeps_the_session_setting(self):
        self.bundle("chrome_100_percent.pak")
        env, _ = self.launch(dict(RUN_MODE, TU_DEBUG="sysmem", DROIDDECK_GAME_TU_DEBUG=""))
        self.assertEqual("sysmem", env["TU_DEBUG"])

    def test_without_the_game_setting_the_session_value_stays(self):
        env, _ = self.launch(dict(RUN_MODE, TU_DEBUG="sysmem"))
        self.assertEqual("sysmem", env["TU_DEBUG"])

    def test_an_arm64_app_uses_the_sessions_gl_libraries(self):
        (self.dir / "arch").write_text("arm64")
        self.bundle("usr/lib/libGLESv2.so.2", "usr/lib/libEGL.so.1", "usr/lib/libglfw.so.3", "usr/lib/libGLESv2.so.2.1.0")
        _, log = self.launch(RUN_MODE)
        lib = self.dir / "app/usr/lib"
        self.assertEqual(["libGLESv2.so.2.1.0", "libglfw.so.3"], sorted(p.name for p in lib.iterdir()))
        self.assertEqual(["libEGL.so.1", "libGLESv2.so.2"], sorted(p.name for p in (self.dir / "app/.droiddeck-gl/usr/lib").iterdir()))
        self.assertIn("the session's libGLESv2.so.2 replaces the bundled one", log)
        _, log = self.launch(RUN_MODE)
        self.assertNotIn("replaces the bundled one", log)

    def test_other_architectures_keep_their_gl_libraries(self):
        (self.dir / "arch").write_text("x86_64")
        (self.dir / "fex").write_text("off")
        self.bundle("usr/lib/libGLESv2.so.2")
        self.launch(RUN_MODE)
        self.assertTrue((self.dir / "app/usr/lib/libGLESv2.so.2").exists())
        self.assertFalse((self.dir / "app/.droiddeck-gl").exists())

    def test_exports_droiddeck_app_dir_and_unsets_appimage(self):
        env, _ = self.launch(dict(RUN_MODE, APPIMAGE="/tmp/old.AppImage"))
        self.assertEqual(str(self.dir), env["DROIDDECK_APP_DIR"])
        self.assertEqual(str((self.dir / "app").resolve()), env["APPDIR"])
        self.assertEqual("unset", env["APPIMAGE"])

        run_env = {k: v for k, v in os.environ.items() if k not in KEYS + ("GAMESCOPE_WAYLAND_DISPLAY", "DISPLAY")}
        run_env.update(RUN_MODE, HOME=str(self.tmp / "home"), DBUS_SESSION_BUS_ADDRESS="unix:path=/dev/null")
        result = subprocess.run(["bash", str(RUN), str(self.dir) + "/"], env=run_env, capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        trailing = dict(line.split("=", 1) for line in self.out.read_text().splitlines())
        self.assertEqual(str(self.dir), trailing["DROIDDECK_APP_DIR"])
        self.assertEqual(str((self.dir / "app").resolve()), trailing["APPDIR"])


if __name__ == "__main__":
    unittest.main()
