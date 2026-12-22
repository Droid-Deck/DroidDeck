import fcntl
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
SESSION = BIN / "droiddeck-session"
EXEC = BIN / "droiddeck-appimage-exec"
URUNTIME = "/usr/local/lib/droiddeck/uruntime"
FEX = "/usr/local/bin/droiddeck-fex"
REPORT = "#!/bin/sh\nprintf '%%s\\n' \"TARGET=${TARGET_APPIMAGE:-} EXTRACT=${APPIMAGE_EXTRACT_AND_RUN:-}\" %s \"$@\"\n"


def settings(text, **environment):
    """What droiddeck-appimage-env makes of the settings, as uruntime 0.8.1 was seen to read them"""
    with tempfile.NamedTemporaryFile() as file:
        file.write(text.encode())
        file.flush()
        out = subprocess.run(["python3", str(EXEC.with_name("droiddeck-appimage-env")), "", file.name], env={"PATH": os.environ["PATH"], **environment},
                             capture_output=True, check=True).stdout.decode()
    return out.split("\0")[:-1]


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

    def launch(self, image=None, held=None, args=("--no-gui",), **extra):
        """held: the file the preload holds open"""
        script = self.dir / "exec"
        script.write_text(EXEC.read_text().replace(URUNTIME, str(self.uruntime)).replace(FEX, str(self.fex)))
        shutil.copy(EXEC.with_name("droiddeck-appimage-env"), self.dir)
        env = {k: v for k, v in os.environ.items() if k not in ("TARGET_APPIMAGE", "APPIMAGE_EXTRACT_AND_RUN", "DDNATV_ROOT")}
        env.update(extra)
        fds = []
        if held:
            fds = [fcntl.fcntl(held, fcntl.F_DUPFD, 10)]
            self.addCleanup(os.close, fds[0])
            env["DD_APPIMAGE_FD"] = str(fds[0])
        return subprocess.run(["bash", str(script), str(image or self.image), *args], env=env, pass_fds=fds,
                              capture_output=True, text=True, timeout=30).stdout.splitlines()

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
        self.assertEqual([str(self.image)], self.unpacks.read_text().splitlines())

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
        handle = open(unpacked / "source")
        self.addCleanup(handle.close)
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
        running.close()
        self.assertEqual("apprun", self.native()[1])
        self.assertEqual([new], self.unpacked_dirs())

    def test_without_proot_a_running_copy_of_a_removed_image_is_kept(self):
        self.unpacker()
        self.native()
        [old] = self.unpacked_dirs()
        self.hold(old)
        self.image.unlink()
        self.image = self.dir / "dolphin.AppImage"
        self.machine(183)
        self.native()
        self.assertTrue((old / "squashfs-root/AppRun").exists())
        self.assertEqual(2, len(self.unpacked_dirs()))

    def test_without_proot_the_running_application_holds_its_copy(self):
        self.unpacker(apprun="#!/bin/sh\nflock -n -x \"$APPDIR/../source\" true && echo free || echo held\n")
        self.assertEqual(["held"], self.native())

    def test_without_proot_nothing_runs_when_the_cache_cannot_be_locked(self):
        self.unpacker()
        tools = self.dir / "tools"
        tools.mkdir()
        (tools / "flock").write_text("#!/bin/sh\nexit 1\n")
        (tools / "flock").chmod(0o755)
        self.assertEqual([], self.native(PATH="%s:%s" % (tools, os.environ["PATH"])))
        self.assertFalse(self.unpacks.exists())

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
        link = self.cache / "droiddeck-appimage" / "linked"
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

    def held_launch(self, held, **extra):
        return self.launch(held=held, XDG_CACHE_HOME=str(self.cache), **extra)

    def image_of(self, text):
        self.image.unlink(missing_ok=True)
        self.machine(183)
        self.image.write_bytes(self.image.read_bytes() + text)
        os.utime(self.image, (1, 1))

    def test_the_file_the_preload_checked_is_started_wherever_its_path_leads(self):
        self.reader()
        self.image_of(b"first.")
        with self.image.open("rb") as held:
            for given in (self.image, "/proc/self/fd/99", self.dir / "other"):
                with self.subTest(given=given):
                    self.assertEqual(["first.", str(self.image), "--no-gui"], self.held_launch(held, image=given))
            # replaced by one of the same size and time, which the app is still named by
            self.image_of(b"second")
            self.assertEqual(["first.", str(self.image), "--no-gui"], self.held_launch(held))
        with self.image.open("rb") as held:
            self.assertEqual(["second", str(self.image), "--no-gui"], self.held_launch(held))

    def test_a_file_replaced_once_it_was_compared_is_not_the_one_that_is_read(self):
        self.reader()
        self.image_of(b"first.")
        tools = self.dir / "tools"
        tools.mkdir()
        (tools / "flock").write_text(f'#!/bin/sh\n[ -e "{self.dir}/new" ] && mv "{self.dir}/new" "{self.image}"\nexec {shutil.which("flock")} "$@"\n')
        (tools / "flock").chmod(0o755)
        with self.image.open("rb") as held:
            shutil.copy2(self.image, self.dir / "new")
            (self.dir / "new").write_bytes(self.image.read_bytes()[:-6] + b"second")
            self.assertEqual(["first.", str(self.image), "--no-gui"], self.held_launch(held, PATH="%s:%s" % (tools, os.environ["PATH"])))

    def test_two_files_without_a_name_do_not_share_an_unpacked_copy(self):
        self.reader()
        handles = []
        for text in (b"first.", b"second"):
            self.image_of(text)
            handles.append(self.image.open("rb"))
            self.addCleanup(handles[-1].close)
            self.image.unlink()
        for held, text in zip(handles, ("first.", "second")):
            self.assertEqual([text, str(self.image), "--no-gui"], self.held_launch(held))

    def test_an_image_written_to_while_it_is_unpacked_is_not_started(self):
        self.reader()
        self.image_of(b"first.")
        self.fex.write_text(self.fex.read_text() + 'printf more >> "$2"\n'.replace('"$2"', '"%s"' % self.image))
        with self.image.open("rb") as held:
            self.assertNotIn("first.", self.held_launch(held))
        self.assertEqual([], self.unpacked_dirs())

    def test_an_image_replaced_while_it_is_unpacked_is_started(self):
        self.reader()
        self.image_of(b"first.")
        shutil.copy(self.image, self.dir / "new")
        self.fex.write_text(self.fex.read_text() + 'mv "%s" "%s"\n' % (self.dir / "new", self.image))
        with self.image.open("rb") as held:
            self.assertEqual(["first.", str(self.image), "--no-gui"], self.held_launch(held))

    def test_the_folders_beside_an_image_keep_its_data(self):
        self.unpacker(apprun="#!/bin/sh\nprintf '%s\\n' \"$HOME\" \"$XDG_CONFIG_HOME\" \"$REAL_HOME\" \"$REAL_XDG_CONFIG_HOME\" \"${REAL_XDG_DATA_HOME-none}\"\n")
        for suffix in ("home", "config"):
            Path("%s.%s" % (self.image, suffix)).mkdir()
        with self.image.open("rb") as held:
            self.assertEqual(["%s.home" % self.image, "%s.config" % self.image, "/users", "/users/.config", "none"],
                             [line for line in self.held_launch(held, HOME="/users", XDG_CONFIG_HOME="/users/.config") if line])

    def test_the_held_file_is_not_left_open_in_the_program(self):
        self.unpacker(apprun="#!/bin/sh\nfor f in /proc/$$/fd/*; do readlink $f; done; echo \"FD=${DD_APPIMAGE_FD:-}\"\n")
        with self.image.open("rb") as held:
            out = self.held_launch(held)
        self.assertNotIn(str(self.image), out)
        self.assertEqual("FD=", out[-1])

    def test_a_held_x86_image_is_unpacked_from_the_open_file_and_runs_under_fex(self):
        self.reader()
        self.fex.write_text(self.fex.read_text().replace("[ \"$1\" = extract ] || exit 9\n",
                            "if [ \"$1\" = run ]; then echo \"$1 $2 $3 $4\"; shift 4; exec \"$@\"; fi\n"))
        self.machine(62)
        self.image.write_bytes(self.image.read_bytes() + b"first.")
        with self.image.open("rb") as held:
            self.image.unlink()
            self.assertEqual(["run --mode on --", "first.", str(self.image), "--no-gui"], self.held_launch(held))

    def test_options_for_the_runtime_are_left_to_it(self):
        self.unpacker()
        for machine in (183, 62):
            self.machine(machine)
            with self.image.open("rb") as held:
                for option in ("--appimage-extract", "--uruntime-offset", "--appimage-updateinfo"):
                    out = self.held_launch(held, args=(option, "x"))
                    self.assertRegex(out[0], r"^TARGET=/proc/self/fd/\d+ ")
                    self.assertEqual(["uruntime", option, "x"], out[1:])
                self.assertEqual("TARGET=%s EXTRACT=1" % self.image, self.held_launch(held, args=("--appimage-portable-home",))[0])
        self.assertFalse(self.unpacks.exists())

    def test_the_app_is_not_given_options_on_how_to_run_it(self):
        self.unpacker()
        args = ("--appimage-unshare-uid", "0", "--appimage-extract-and-run", "--appimage-unshare", "a", "", "--appimage-other", "--", "--appimage-unshare")
        with self.image.open("rb") as held:
            self.assertEqual(["apprun", "a", "", "--appimage-other", "--", "--appimage-unshare"], self.held_launch(held, args=args)[1:])
            self.assertEqual(["apprun"], self.held_launch(held, args=())[1:2])

    def test_settings_in_an_image_and_beside_it_reach_the_app(self):
        self.unpacker(apprun="#!/bin/sh\nprintf '%s\\n' \"$ONE\" \"$TWO\" \"${GONE-unset}\" \"$APPOFFSET\"\n")
        self.uruntime.write_text("#!/bin/sh\ncase $1 in --appimage-envs) printf 'ONE=image\\nTWO=image\\n' ;; --appimage-offset) echo 64 ;; esac\n")
        Path("%s.env" % self.image).write_text("TWO='of $ONE' # note\nunset GONE\n")
        with self.image.open("rb") as held:
            self.assertEqual(["image", "of $ONE", "unset", "64"], self.held_launch(held, GONE="here", ONE="session"))

    def test_settings_are_read_as_the_shipped_runtime_reads_them(self):
        for text, expected in (
                ("A=1\nB=2\r\n", ["A=1", "B=2"]), ("# no\n\n export A = 4\n", ["A=4"]), ("A=x#y", ["A=x#y"]), ("A=x #y", ["A=x"]),
                ("A=\"x\\n$H.\"", ["A=x\nhome."]), ("A=\"$H\"", []), ("A='$H'", ["A=$H"]), ("A=${H}z$A$", ["A=homez"]), ("B=1\nA=$B-$H.", ["B=1", "A=1-home."]),
                ("A=1\nB=x y\nC=3", ["A=1"]), ("A=1\n1B=2\nC=3", ["A=1"]), ("A=\"open", []), ("A=", ["A="]), ("H=other", ["H=other"]),
                ("A=1\nunset A H", ["A", "H"]), ("unset H\nA=1", ["H"]), ("unset A=B", [])):
            with self.subTest(text=text):
                self.assertEqual(expected, settings(text, H="home"))

    def test_only_the_app_writes_to_its_output(self):
        self.unpacker(apprun="#!/bin/sh\necho 1.0\n")
        with self.image.open("rb") as held:
            self.assertEqual(["1.0"], self.held_launch(held))

    def test_an_image_is_given_permission_to_run_only_when_the_user_picks_it(self):
        self.image.chmod(0o644)
        self.unpacker()
        # the preload judged the file as it opened it, as the kernel judges a program once
        with self.image.open("rb") as held:
            self.assertIn("apprun", self.held_launch(held))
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
