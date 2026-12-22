import fcntl
import os
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
SESSION = BIN / "droiddeck-session"
EXEC = BIN / "droiddeck-appimage-exec"
URUNTIME = "/usr/local/lib/droiddeck/uruntime"
FEX = "/usr/local/bin/droiddeck-fex"
REPORT = "#!/bin/sh\nprintf '%%s\\n' \"TARGET=${TARGET_APPIMAGE:-} EXTRACT=${APPIMAGE_EXTRACT_AND_RUN:-}\" %s \"$@\"\n"


def launcher():
    writes, sys.dont_write_bytecode = sys.dont_write_bytecode, True
    try:
        return runpy.run_path(str(EXEC), run_name="launcher")
    finally:
        sys.dont_write_bytecode = writes


def identity(path):
    return launcher()["identity"](os.stat(path))


def target_case():
    match = re.search(r"^    case \$\{target,,\} in\n.*?^    esac\n", SESSION.read_text(), re.M | re.S)
    return match.group(0)


class AppImageExecTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.image = self.dir / "rpcs3.AppImage"
        self.machine(183)
        self.uruntime = self.tool("uruntime", "uruntime")
        self.fex = self.tool("droiddeck-fex", "fex")

    def machine(self, number):
        self.image.write_bytes(b"\x7fELF" + bytes(14) + number.to_bytes(2, "little") + bytes(44))

    def tool(self, name, label):
        path = self.dir / name
        path.write_text(REPORT % label)
        path.chmod(0o755)
        return path

    def start(self, image=None, checked=None, args=("--no-gui",), before=(), stdin=None, **extra):
        """checked: the file the preload looked at, by its path or its descriptor"""
        script = self.dir / "exec"
        fresh = self.dir / ("exec.%d" % threading.get_ident())
        fresh.write_text(EXEC.read_text().replace(URUNTIME, str(self.uruntime)).replace(FEX, str(self.fex)))
        fresh.rename(script)  # another start may be reading it
        env = {k: v for k, v in os.environ.items() if k not in ("TARGET_APPIMAGE", "APPIMAGE_EXTRACT_AND_RUN", "DDNATV_ROOT")}
        env.update(extra)
        fds = (checked,) if isinstance(checked, int) else ()
        if fds:
            image = image or "/proc/self/fd/%d" % checked
        if checked is not None:
            env.setdefault("DD_APPIMAGE_CHECKED", identity(checked))
            env.setdefault("XDG_CACHE_HOME", str(self.dir / "cache"))
        return subprocess.run([*before, "/usr/bin/python3", "-I", str(script), str(image or self.image), *args], env=env, pass_fds=fds, stdin=stdin,
                              capture_output=True, text=True, timeout=30)

    def launch(self, *args, **extra):
        return self.start(*args, **extra).stdout.splitlines()

    def native(self, **extra):
        return self.launch(DDNATV_ROOT=str(self.dir / "rootfs"), XDG_CACHE_HOME=str(self.cache), **extra)

    def unpacker(self, works=True, apprun=None):
        self.cache = self.dir / "cache"
        self.unpacks = self.dir / "unpacks"
        apprun = apprun or "#!/bin/sh\nprintf '%s\\n' \"APPIMAGE=$APPIMAGE APPDIR=$APPDIR TARGET=${TARGET_APPIMAGE:-}\" apprun \"$@\"\n"
        self.fex.write_text(
            "#!/bin/sh\n[ \"$1\" = extract ] || exit 9\necho \"$2\" >> %s\n" % self.unpacks +
            ("mkdir -p squashfs-root\ncat > squashfs-root/AppRun <<'EOF'\n%sEOF\nchmod +x squashfs-root/AppRun\n" % apprun if works else "exit 1\n"))

    def unpacked_dirs(self):
        return [d for d in self.cache.glob("droiddeck-appimage/*") if d.is_dir()]

    def test_an_arm64_image_runs_through_the_shipped_runtime(self):
        self.assertEqual(["TARGET=%s EXTRACT=1" % self.image, "uruntime", "--no-gui"], self.launch())

    def test_an_image_that_may_run_keeps_its_mode(self):
        self.image.chmod(0o744)
        self.launch()
        self.assertEqual(0o744, self.image.stat().st_mode & 0o777)

    def test_without_the_shipped_runtime_the_image_runs_itself(self):
        self.uruntime.unlink()
        self.image.write_text(REPORT % "own")
        self.assertEqual(["TARGET= EXTRACT=1", "own", "--no-gui"], self.launch())

    def test_an_x86_image_still_starts_under_fex(self):
        self.machine(62)
        self.assertEqual(["TARGET= EXTRACT=1", "fex", "run", "--mode", "on", "--", str(self.image), "--no-gui"], self.launch())

    def test_an_x86_image_without_fex_uses_the_shipped_runtime(self):
        self.machine(62)
        self.fex.unlink()
        self.assertEqual(["TARGET=%s EXTRACT=1" % self.image, "uruntime", "--no-gui"], self.launch())

    def test_without_proot_an_arm64_image_is_unpacked_once_and_runs_from_its_apprun(self):
        self.unpacker()
        ran = ["APPIMAGE=%s APPDIR=%s/squashfs-root TARGET=" % (self.image, "%s"), "apprun", "--no-gui"]
        first = self.native()
        [unpacked] = self.unpacked_dirs()
        ran[0] = ran[0] % unpacked
        self.assertEqual(ran, first)
        self.assertEqual(ran, self.native())
        self.assertEqual(1, len(self.unpacks.read_text().splitlines()))

    def test_without_proot_a_changed_image_is_unpacked_again(self):
        self.unpacker()
        self.native()
        os.utime(self.image, (1, 1))
        self.assertEqual("apprun", self.native()[1])
        self.assertEqual(2, len(self.unpacks.read_text().splitlines()))
        self.assertEqual(1, len(self.unpacked_dirs()))

    def test_without_proot_a_same_size_change_within_one_second_is_unpacked_again(self):
        self.unpacker()
        os.utime(self.image, ns=(1_000_000_100_000_000, 1_000_000_100_000_000))
        self.native()
        os.utime(self.image, ns=(1_000_000_900_000_000, 1_000_000_900_000_000))
        self.assertEqual("apprun", self.native()[1])
        self.assertEqual(2, len(self.unpacks.read_text().splitlines()))
        self.assertEqual(1, len(self.unpacked_dirs()))

    def hold(self, unpacked):
        handle = os.open(unpacked, os.O_RDONLY)
        fcntl.flock(handle, fcntl.LOCK_SH)
        return handle

    def test_without_proot_a_running_copy_survives_an_update_until_it_exits(self):
        self.unpacker()
        self.native()
        [old] = self.unpacked_dirs()
        running = self.hold(old)
        os.utime(self.image, (1, 1))
        self.assertEqual("apprun", self.native()[1])
        self.assertTrue((old / "squashfs-root/AppRun").exists())
        [new] = [d for d in self.unpacked_dirs() if d != old]
        os.close(running)
        self.assertEqual("apprun", self.native()[1])
        self.assertEqual([new], self.unpacked_dirs())

    def test_without_proot_a_running_copy_of_a_removed_image_is_kept(self):
        self.unpacker()
        self.native()
        [old] = self.unpacked_dirs()
        self.addCleanup(os.close, self.hold(old))
        self.image.unlink()
        self.image = self.dir / "dolphin.AppImage"
        self.machine(183)
        self.native()
        self.assertTrue((old / "squashfs-root/AppRun").exists())
        self.assertEqual(2, len(self.unpacked_dirs()))

    def test_without_proot_the_running_application_holds_its_copy(self):
        self.unpacker(apprun="#!/bin/sh\nflock -n -x \"$APPDIR/..\" true && echo free || echo held\n")
        self.assertEqual(["held"], self.native())

    def test_without_proot_the_unpacked_copy_of_a_removed_image_is_dropped(self):
        self.unpacker()
        self.native()
        [old] = self.unpacked_dirs()
        self.image.unlink()
        self.image = self.dir / "dolphin.AppImage"
        self.machine(183)
        self.native()
        self.assertFalse(old.exists())
        self.assertEqual(1, len(self.unpacked_dirs()))

    def test_without_proot_a_linked_cache_entry_and_its_target_survive(self):
        self.unpacker()
        outside = self.dir / "outside"
        outside.mkdir()
        (outside / "source").write_text("%s\n" % (self.dir / "gone.AppImage"))
        (outside / "keep").write_text("data")
        link = self.cache / "droiddeck-appimage" / "0123456789abcdef"
        link.parent.mkdir(parents=True)
        link.symlink_to(outside, target_is_directory=True)
        self.assertEqual("apprun", self.native()[1])
        self.assertTrue(link.is_symlink())
        self.assertEqual("data", (outside / "keep").read_text())

    def test_without_proot_an_image_that_cannot_be_unpacked_runs_nothing(self):
        self.unpacker(works=False)
        out = self.native()
        self.assertNotIn("uruntime", out)
        self.assertNotIn("apprun", out)
        self.assertEqual([], self.unpacked_dirs())
        self.assertEqual([], list(self.cache.glob("droiddeck-appimage/.unpack.*")))

    def test_without_proot_an_x86_image_still_starts_under_fex(self):
        self.machine(62)
        self.cache = self.dir / "cache"
        self.assertEqual(["TARGET= EXTRACT=1", "fex", "run", "--mode", "on", "--", str(self.image), "--no-gui"], self.native())

    def reader(self):
        """Unpacks an AppRun that prints what the image given to it held"""
        self.unpacker(apprun="#!/bin/sh\ncat \"$APPDIR/read\"\nprintf '%s\\n' \"$APPIMAGE\" \"$@\"\n")
        self.fex.write_text(self.fex.read_text() + "tail -c 6 \"$2\" > squashfs-root/read\necho >> squashfs-root/read\n")

    def image_of(self, text):
        self.image.unlink(missing_ok=True)
        self.machine(183)
        self.image.write_bytes(self.image.read_bytes() + text)
        os.utime(self.image, (1, 1))

    def test_a_file_that_is_not_the_one_the_preload_looked_at_is_looked_at_again(self):
        self.reader()
        self.image_of(b"first.")
        looked_at = identity(self.image)
        self.image.unlink()
        self.image.write_text("#!/bin/sh\nprintf '%s\\n' anew \"${DD_APPIMAGE_CHECKED-unset}\" \"$DD_APPIMAGE_EXEC\" \"$@\"\n")
        self.image.chmod(0o755)
        self.assertEqual(["anew", "unset", "1", "--no-gui"], self.launch(checked=self.image, DD_APPIMAGE_CHECKED=looked_at))
        self.assertFalse(self.unpacks.exists())

    def test_a_file_that_always_looks_different_here_is_started(self):
        self.reader()
        self.image_of(b"first.")
        there = "1:2:3:4:5"
        self.assertEqual("first.", self.launch(checked=self.image, DD_APPIMAGE_CHECKED=there, DD_APPIMAGE_VIEWS="%s %s" % (there, identity(self.image)))[0])

    def test_two_files_without_a_name_do_not_share_an_unpacked_copy(self):
        self.reader()
        handles = []
        for text in (b"first.", b"second"):
            self.image_of(text)
            handles.append(self.image.open("rb"))
            self.addCleanup(handles[-1].close)
            self.image.unlink()
        for held, text in zip(handles, ("first.", "second")):
            self.assertEqual([text, str(self.image), "--no-gui"], self.launch(checked=held.fileno()))

    def test_an_image_written_to_while_it_is_unpacked_is_not_started(self):
        self.reader()
        self.image_of(b"first.")
        self.fex.write_text(self.fex.read_text() + 'printf more >> "$2"\n'.replace('"$2"', '"%s"' % self.image))
        self.assertNotIn("first.", self.launch(checked=self.image))
        self.assertEqual([], self.unpacked_dirs())

    def test_an_image_replaced_while_it_is_unpacked_is_started(self):
        self.reader()
        self.image_of(b"first.")
        shutil.copy(self.image, self.dir / "new")
        self.fex.write_text(self.fex.read_text() + 'mv "%s" "%s"\n' % (self.dir / "new", self.image))
        self.assertEqual(["first.", str(self.image), "--no-gui"], self.launch(checked=self.image))

    def test_the_folders_beside_an_image_keep_its_data(self):
        self.unpacker(apprun="#!/bin/sh\nprintf '%s\\n' \"$HOME\" \"$XDG_CONFIG_HOME\" \"$REAL_HOME\" \"$REAL_XDG_CONFIG_HOME\" \"${REAL_XDG_DATA_HOME-none}\"\n")
        for suffix in ("home", "config"):
            Path("%s.%s" % (self.image, suffix)).mkdir()
        self.assertEqual(["%s.home" % self.image, "%s.config" % self.image, "/users", "/users/.config", "none"],
                         [line for line in self.launch(checked=self.image, HOME="/users", XDG_CONFIG_HOME="/users/.config") if line])

    def test_the_held_file_is_not_left_open_in_the_program(self):
        self.unpacker(apprun="#!/bin/sh\nfor f in /proc/$$/fd/*; do readlink $f; done; env | grep ^DD_APPIMAGE_\n")
        out = self.launch(checked=self.image)
        self.assertNotIn(str(self.image), out)
        self.assertEqual(["DD_APPIMAGE_EXEC=1"], [line for line in out if line.startswith("DD_")])

    def test_a_held_x86_image_is_unpacked_from_the_open_file_and_runs_under_fex(self):
        self.reader()
        self.fex.write_text(self.fex.read_text().replace("[ \"$1\" = extract ] || exit 9\n",
                            "if [ \"$1\" = run ]; then echo \"$1 $2 $3 $4\"; shift 4; exec \"$@\"; fi\n"))
        self.machine(62)
        self.image.write_bytes(self.image.read_bytes() + b"first.")
        self.assertEqual(["run --mode on --", "first.", str(self.image), "--no-gui"], self.launch(checked=self.image))

    def test_options_for_the_runtime_are_left_to_it(self):
        self.unpacker()
        for machine in (183, 62):
            self.machine(machine)
            for option in ("--appimage-extract", "--uruntime-offset", "--appimage-updateinfo"):
                out = self.launch(checked=self.image, args=(option, "x"))
                self.assertRegex(out[0], r"^TARGET=/proc/self/fd/\d+ ")
                self.assertEqual(["uruntime", option, "x"], out[1:])
            self.assertEqual("TARGET=%s EXTRACT=1" % self.image, self.launch(checked=self.image, args=("--appimage-portable-home",))[0])
        self.assertFalse(self.unpacks.exists())

    def test_the_app_is_not_given_options_on_how_to_run_it(self):
        self.unpacker()
        args = ("--appimage-extract-and-run", "--appimage-unshare", "a", "", "--appimage-other", "--", "--appimage-unshare")
        self.assertEqual(["apprun", "a", "", "--appimage-other", "--appimage-unshare"], self.launch(checked=self.image, args=args)[1:])
        self.assertEqual(["apprun"], self.launch(checked=self.image, args=())[1:2])

    def printing(self, *lines):
        self.unpacker(apprun="#!/bin/sh\n" + "".join('printf "%%s\\n" "%s"\n' % line for line in lines))

    def test_an_app_gets_the_settings_of_the_file_that_was_opened(self):
        self.printing("$ONE", "$URUNTIME", "$URUNTIME_DIR", "${TARGET_APPIMAGE-unset}")
        self.uruntime.write_text("#!/bin/sh\ntail -c 6 \"$TARGET_APPIMAGE\"\necho\n")
        self.image_of(b"ONE=11")
        with self.image.open("rb") as held:
            self.image_of(b"ONE=22")
            self.assertEqual(["11", str(self.uruntime), str(self.dir), "unset"], self.launch(checked=held.fileno(), TARGET_APPIMAGE="another"))

    def test_an_apprun_is_started_by_its_own_name_and_without_an_interpreter_by_the_shell(self):
        self.unpacker()
        self.fex.write_text(self.fex.read_text() + "mkdir squashfs-root/bin\nprintf 'echo \"$0\"\\n' > squashfs-root/bin/app\n"
                            "chmod +x squashfs-root/bin/app\nln -sf bin/app squashfs-root/AppRun\n")
        out = self.launch(checked=self.image)
        [entry] = self.unpacked_dirs()
        self.assertEqual([str(entry / "squashfs-root/bin/app")], out)

    def test_an_image_without_an_apprun_to_start_is_named(self):
        self.unpacker()
        self.fex.write_text(self.fex.read_text() + "ln -sf missing squashfs-root/AppRun\n")
        ran = self.start(checked=self.image)
        self.assertIn("%s has no AppRun" % self.image, ran.stderr)
        self.assertEqual(1, ran.returncode)

    def test_an_unpacking_that_was_cut_short_is_done_again(self):
        self.unpacker()
        self.native()
        [entry] = self.unpacked_dirs()
        (entry / "source").unlink()
        (entry / "squashfs-root/AppRun").unlink()
        self.assertEqual("apprun", self.native()[1])
        self.assertEqual([entry], self.unpacked_dirs())

    def test_a_start_waits_for_the_unpacking_and_not_for_the_app(self):
        held, release = os.pipe()
        self.addCleanup(os.close, held)
        self.unpacker(apprun="#!/bin/sh\necho >> \"$STARTED\"\nread line\n")
        self.fex.write_text(self.fex.read_text().replace("mkdir", "sleep 0.3; mkdir", 1))
        started = self.dir / "started"
        starts = [threading.Thread(target=lambda: self.start(checked=self.image, stdin=held, STARTED=str(started))) for _ in range(6)]
        for start in starts:
            start.start()
        try:
            for _ in range(100):
                if started.exists() and len(started.read_text().splitlines()) == 6:
                    break
                time.sleep(0.1)
            self.assertEqual(6, len(started.read_text().splitlines()))
        finally:
            os.close(release)
            for start in starts:
                start.join()
        self.assertEqual(1, len(self.unpacks.read_text().splitlines()))

    def test_a_damaged_copy_is_replaced_and_left_to_the_apps_that_use_it(self):
        self.unpacker()
        self.native()
        [entry] = self.unpacked_dirs()
        for missing in ("squashfs-root/AppRun", "source"):
            with self.subTest(missing=missing):
                (entry / "squashfs-root/used").touch()
                (entry / missing).unlink()
                running = self.hold(entry)
                unpacks = len(self.unpacks.read_text().splitlines())
                try:
                    for _ in range(2):
                        ran = self.native()
                        self.assertEqual("apprun", ran[1])
                        self.assertNotIn("APPDIR=%s/" % entry, ran[0])
                        self.assertTrue((entry / "squashfs-root/used").exists())
                    self.assertEqual(unpacks + 1, len(self.unpacks.read_text().splitlines()))
                finally:
                    os.close(running)
                self.native()
                self.assertFalse(entry.exists())
                [entry] = self.unpacked_dirs()

    def test_a_start_that_could_not_replace_a_damaged_copy_uses_the_one_that_replaced_it(self):
        self.unpacker()
        self.native()
        [entry] = self.unpacked_dirs()
        (entry / "squashfs-root/AppRun").unlink()
        running = self.hold(entry)
        inner = launcher()["unpacked"].__globals__
        inner["FEX"] = str(self.fex)
        clean, cleans, others = inner["clean"], [], []

        def clean_after_another_start(cache, key):
            cleans.append(key)
            if len(cleans) == 2:
                os.close(running)
                others.append(self.native()[1])
            clean(cache, key)

        inner["clean"] = clean_after_another_start
        with open(self.image, "rb") as image:
            used, lock = inner["unpacked"](image.fileno(), str(self.image), {"XDG_CACHE_HOME": str(self.cache)})
        os.close(lock)
        self.assertEqual(["apprun"], others)
        self.assertEqual([Path(used)], self.unpacked_dirs())
        self.assertEqual(2, len(self.unpacks.read_text().splitlines()))

    def test_an_image_changed_while_its_start_waits_is_unpacked_as_what_it_is_now(self):
        self.reader()
        self.image_of(b"first.")
        self.cache = self.dir / "cache"
        parts = [int(part, 16 if i < 2 else 10) for i, part in enumerate(identity(self.image).split(":"))]
        entry = self.cache / "droiddeck-appimage" / "-".join("%x" % part for part in parts)
        entry.mkdir(parents=True)
        self.addCleanup(os.close, self.hold(entry))
        out = []
        with open(entry / "unpacking", "w") as unpacking:
            fcntl.flock(unpacking, fcntl.LOCK_EX)
            start = threading.Thread(target=lambda: out.append(self.launch(checked=self.image)))
            start.start()
            waiting = re.compile(r"-> FLOCK .*:%d " % os.fstat(unpacking.fileno()).st_ino)
            for _ in range(200):
                if waiting.search(Path("/proc/locks").read_text()):
                    break
                time.sleep(0.02)
            else:
                self.fail("the start does not wait")
            self.image.write_bytes(self.image.read_bytes().replace(b"first.", b"later."))
        start.join()
        self.assertEqual([["later.", str(self.image), "--no-gui"]], out)
        [entry] = self.unpacked_dirs()
        self.assertEqual(identity(self.image), (entry / "source").read_bytes().rpartition(b"\0")[2].decode())
        self.assertEqual("-".join("%x" % int(part, 16 if i < 2 else 10) for i, part in enumerate(identity(self.image).split(":"))), entry.name)

    def test_an_app_is_not_started_without_the_isolation_it_was_to_have(self):
        self.unpacker()
        for args, extra in ((("--appimage-unshare-root",), {}), (("--appimage-unshare-uid", "5"), {}), (("--uruntime-unshare-gid=5",), {}),
                            (("--appimage-unshare-drop-caps",), {}), ((), {"APPIMAGE_UNSHARE_UID": "5"}), ((), {"APPIMAGE_UNSHARE_ROOT": "1"})):
            with self.subTest(args=args, extra=extra):
                ran = self.start(checked=self.image, args=args, **extra)
                self.assertEqual((126, ""), (ran.returncode, ran.stdout))
                self.assertIn("is not supported here", ran.stderr)
        self.assertEqual("uruntime", self.launch(checked=self.image, args=("--appimage-unshare-root", "--appimage-extract"))[1])
        self.assertEqual("apprun", self.launch(checked=self.image, args=("--appimage-unshare",), APPIMAGE_UNSHARE_ROOT="0")[1])

    def test_an_images_settings_do_not_take_back_the_isolation_its_caller_asked_for(self):
        self.unpacker()
        settings = Path("%s.env" % self.image)
        for text in ("unset APPIMAGE_UNSHARE_ROOT APPIMAGE_UNSHARE_UID\n", "APPIMAGE_UNSHARE_ROOT=0\nAPPIMAGE_UNSHARE_UID=\n"):
            settings.write_text(text)
            for extra in ({"APPIMAGE_UNSHARE_UID": "5"}, {"APPIMAGE_UNSHARE_ROOT": "1"}):
                with self.subTest(text=text, extra=extra):
                    ran = self.start(checked=self.image, **extra)
                    self.assertEqual((126, ""), (ran.returncode, ran.stdout))
        settings.write_text("APPIMAGE_UNSHARE_ROOT=1\n")
        self.assertEqual(126, self.start(checked=self.image).returncode)

    def test_two_starts_at_once_unpack_an_image_once(self):
        self.unpacker()
        self.fex.write_text(self.fex.read_text().replace("mkdir", "sleep 0.5; mkdir", 1))
        out = []
        starts = [threading.Thread(target=lambda: out.append(self.native()[1])) for _ in range(3)]
        for start in starts:
            start.start()
        for start in starts:
            start.join()
        self.assertEqual(["apprun"] * 3, out)
        self.assertEqual(1, len(self.unpacks.read_text().splitlines()))

    def test_a_folder_nothing_can_be_deleted_from_is_deleted_with_its_copy(self):
        self.unpacker()
        self.fex.write_text(self.fex.read_text() + "mkdir squashfs-root/fixed\ntouch squashfs-root/fixed/file\nchmod 500 squashfs-root/fixed\n")
        self.native()
        [old] = self.unpacked_dirs()
        os.utime(self.image, (1, 1))
        self.native()
        self.assertFalse(old.exists())
        self.assertEqual([], [name for name in os.listdir(old.parent) if name.startswith(".")])

    def test_an_image_is_unpacked_elsewhere_when_home_takes_nothing(self):
        self.unpacker()
        elsewhere = self.dir / "elsewhere"
        elsewhere.mkdir()
        (self.dir / "file").write_text("")
        out = self.launch(checked=self.image, XDG_CACHE_HOME=str(self.dir / "file"), TMPDIR=str(elsewhere))
        self.assertIn("APPDIR=%s/" % elsewhere, out[0])

    def test_the_app_is_told_of_the_image_as_the_runtime_does(self):
        self.printing("$APPIMAGE", "$ARGV0", "$OWD", "$APPDIR", "${DD_APPIMAGE_ARGV0-none}", "${LC_CTYPE-none}", "$name")
        name = self.dir / "link"
        name.symlink_to(self.image)
        env = {k: "" for k in ("LC_ALL", "LC_CTYPE", "LANG")}
        out = self.launch(image=name, checked=self.image, before=("env", *("-u%s" % k for k in env)), DD_APPIMAGE_ARGV0="called", name="caller's")
        [entry] = self.unpacked_dirs()
        self.assertEqual([str(name), "called", os.getcwd(), str(entry / "squashfs-root"), "none", "none", "caller's"], out)

    def test_the_folders_beside_a_link_come_before_those_beside_its_image(self):
        self.printing("$HOME", "$XDG_CONFIG_HOME", "$XDG_CACHE_HOME", "$XDG_DATA_HOME", "$REAL_XDG_DATA_HOME")
        links = self.dir / "links"
        links.mkdir()
        (links / "app").symlink_to(self.image)
        for folder in ("%s.home" % self.image, "%s.config" % self.image, links / "app.config", "%s.cache" % self.image, "%s.share" % self.image):
            Path(folder).mkdir()
        self.assertEqual(["%s.home" % self.image, str(links / "app.config"), "%s.cache" % self.image, "%s.share" % self.image, "/users/share"],
                         self.launch(image=links / "app", checked=self.image, XDG_DATA_HOME="/users/share"))

    def test_the_app_gets_the_signals_the_caller_ignored_and_no_others(self):
        self.unpacker(apprun="#!/bin/sh\ngrep SigIgn /proc/self/status\n")
        ignored = lambda **extra: int(self.launch(checked=self.image, **extra)[0].split()[1], 16)
        sigpipe, sigxfsz = 1 << 12, 1 << 24
        self.assertEqual(0, ignored() & (sigpipe | sigxfsz))
        self.assertEqual(sigpipe, ignored(DD_APPIMAGE_IGNORED="SIGPIPE ") & (sigpipe | sigxfsz))

    def test_an_app_starts_with_its_output_closed(self):
        self.unpacker(apprun="#!/bin/sh\necho ran > \"$MARK\"\n")
        mark = self.dir / "mark"
        self.start(checked=self.image, before=("sh", "-c", 'exec "$@" <&- >&- 2>&-', "sh"), MARK=str(mark))
        self.assertEqual("ran\n", mark.read_text())
        mark.unlink()
        os.utime(self.image, (1, 1))
        read, write = os.pipe()
        os.close(read)
        self.start(checked=self.image, before=("sh", "-c", 'exec "$@" 2>&0', "sh"), MARK=str(mark), stdin=write)
        os.close(write)
        self.assertEqual("ran\n", mark.read_text())

    def test_settings_in_an_image_and_beside_it_reach_the_app(self):
        self.unpacker(apprun="#!/bin/sh\nprintf '%s\\n' \"$ONE\" \"$TWO\" \"${GONE-unset}\" \"$APPOFFSET\"\n")
        self.uruntime.write_text("#!/bin/sh\ncase $1 in --appimage-envs) printf 'ONE=image\\nTWO=image\\n' ;; esac\n")
        header = bytearray(self.image.read_bytes())
        header[4], header[0x28], header[0x3A], header[0x3C] = 2, 64, 32, 3
        self.image.write_bytes(header)
        Path("%s.env" % self.image).write_text("TWO='of $ONE' # note\nunset GONE\n")
        self.assertEqual(["image", "of $ONE", "unset", "160"], self.launch(checked=self.image, GONE="here", ONE="session"))

    def test_settings_are_read_as_the_shipped_runtime_reads_them(self):
        for text, expected in (
                ("A=1\nB=2\r\n", {"A": "1", "B": "2"}), ("# no\n\n export A = 4\n", {"A": "4"}), ("A=x#y", {"A": "x#y"}), ("A=x #y", {"A": "x"}),
                ("A=\"x\\n$H.\"", {"A": "x\nhome."}), ("A=\"$H\"", {}), ("A='$H'", {"A": "$H"}), ("A=${H}z$A$", {"A": "homez"}),
                ("B=1\nA=$B-$H.", {"B": "1", "A": "1-home."}), ("A=1\nB=x y\nC=3", {"A": "1"}), ("A=1\n1B=2\nC=3", {"A": "1"}), ("A=\"open", {}),
                ("A=", {"A": ""}), ("H=other", {"H": "other"}), ("A=1\nunset A H", {"H": None}), ("unset H\nA=1", {"H": None}), ("unset A=B", {}),
                ("a.b=1\n\x1cC=2\nD=3", {"a.b": "1"})):
            with self.subTest(text=text):
                env = {"H": "home"}
                launcher()["apply_settings"](text.encode(), env)
                self.assertEqual({k: v for k, v in {"H": "home", **expected}.items() if v is not None}, env)

    def test_only_the_app_writes_to_its_output(self):
        self.unpacker(apprun="#!/bin/sh\necho 1.0\n")
        self.assertEqual(["1.0"], self.launch(checked=self.image))

    def test_an_image_is_given_permission_to_run_only_when_the_user_picks_it(self):
        self.image.chmod(0o644)
        self.unpacker()
        # the preload judged the file as it opened it, as the kernel judges a program once
        self.assertIn("apprun", self.launch(checked=self.image))
        self.assertEqual(0o644, self.image.stat().st_mode & 0o777)
        self.assertEqual(["TARGET=%s EXTRACT=1" % self.image, "uruntime", "--no-gui"], self.launch())
        self.assertEqual(0o755, self.image.stat().st_mode & 0o777)

    def test_a_bare_name_is_the_file_in_the_current_folder(self):
        self.uruntime.unlink()
        elsewhere = self.dir / "elsewhere"
        elsewhere.mkdir()
        for folder in (self.dir, elsewhere):
            tool = folder / "tool"
            tool.write_text("#!/bin/sh\necho %s\n" % folder.name)
            tool.chmod(0o755)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.dir)
        self.assertEqual([self.dir.name], self.launch(image="tool", PATH="%s:/usr/bin:/bin" % elsewhere))

    def test_a_file_named_like_an_option_is_started(self):
        self.uruntime.unlink()
        tool = self.dir / "--seen"
        tool.write_text("#!/bin/sh\nprintf '%s\\n' started \"$@\"\n")
        tool.chmod(0o755)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.dir)
        self.assertEqual(["started", "--no-gui"], self.launch(image="--seen"))

    def test_the_session_starts_images_through_the_shared_launcher(self):
        script = ("set -u\n"
                  "run_program() { printf '%%s\\n' \"$@\"; exit 0; }\n"
                  "target=%s\nfex=()\nset -- --no-gui\n" % self.image + target_case())
        out = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=30).stdout.splitlines()
        self.assertEqual(["/usr/local/bin/droiddeck-appimage-exec", str(self.image), "--no-gui"], out)

    def test_steam_sends_the_appimages_it_starts_to_the_launcher(self):
        source = SESSION.read_text()
        steam = source[source.index("\n  steam)\n"):source.index("\n  *)\n", source.index("\n  steam)\n"))]
        self.assertIn("\n    export DD_APPIMAGE_EXEC=1 APPIMAGE_EXTRACT_AND_RUN=1\n", steam)

    def test_the_launcher_does_not_send_its_own_image_back_to_itself(self):
        self.uruntime.unlink()
        self.image.write_text("#!/bin/sh\nprintf '%s\\n' \"ROUTE=${DD_APPIMAGE_EXEC:-}\"\n")
        self.assertEqual(["ROUTE="], self.launch(DD_APPIMAGE_EXEC="1"))


if __name__ == "__main__":
    unittest.main()
