import contextlib
import fcntl
import errno
import gzip
import io
import json
import lzma
import os
import runpy
import shutil
import stat
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
FEX = runpy.run_path(str(BIN / "droiddeck-fex"))
G = FEX["main"].__globals__


def elf(machine, data=1, size=64):
    head = bytearray(size)
    head[0:4] = b"\x7fELF"
    head[4] = 1 if machine == 3 else 2
    head[5] = data
    struct.pack_into("<H" if data == 1 else ">H", head, 18, machine)
    return bytes(head)


def elf_with_soname(machine, soname):
    cls = 1 if machine == 3 else 2
    strs = b"\0" + soname.encode("utf-8") + b"\0"
    if cls == 1:
        head = bytearray(52)
        str_off = 52
        dyn = struct.pack("<iIiI", 14, 1, 0, 0)
        dyn_off = (str_off + len(strs) + 7) & ~7
        shoff = dyn_off + len(dyn)
        head[0:6] = b"\x7fELF\x01\x01"
        struct.pack_into("<H", head, 18, machine)
        struct.pack_into("<I", head, 32, shoff)
        struct.pack_into("<HH", head, 46, 40, 3)
        shdrs = (b"\0" * 40
                 + struct.pack("<10I", 0, 3, 0, 0, str_off, len(strs), 0, 0, 1, 0)
                 + struct.pack("<10I", 0, 6, 0, 0, dyn_off, len(dyn), 1, 0, 4, 8))
    else:
        head = bytearray(64)
        str_off = 64
        dyn = struct.pack("<qQqQ", 14, 1, 0, 0)
        dyn_off = (str_off + len(strs) + 7) & ~7
        shoff = dyn_off + len(dyn)
        head[0:6] = b"\x7fELF\x02\x01"
        struct.pack_into("<H", head, 18, machine)
        struct.pack_into("<Q", head, 40, shoff)
        struct.pack_into("<HH", head, 58, 64, 3)
        shdrs = (b"\0" * 64
                 + struct.pack("<IIQQQQIIQQ", 0, 3, 0, 0, str_off, len(strs), 0, 0, 1, 0)
                 + struct.pack("<IIQQQQIIQQ", 0, 6, 0, 0, dyn_off, len(dyn), 1, 0, 8, 16))
    return bytes(head) + strs + b"\0" * (dyn_off - str_off - len(strs)) + dyn + shdrs


class FexTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.home = self.tmp / "home"
        self.steam = self.home / ".local/share/Steam"
        (self.steam / "steamapps/common").mkdir(parents=True)
        state = self.home / ".local/share/droiddeck-fex"
        patches = {
            "HOME": str(self.home),
            "STEAM_ROOT": str(self.steam),
            "LIBRARIES": (str(self.tmp / "sd"),),
            "STATE": str(state),
            "CONFIG_DIR": str(state / "config"),
            "DATA_DIR": str(state / "data"),
            "CACHE_DIR": str(self.home / ".cache/droiddeck-fex"),
            "STATUS_FILE": str(state / "status.json"),
            "WANTED": str(self.home / ".config/droiddeck/fex-wanted"),
            "PRELOADS": str(self.tmp / "preloads"),
            "HOST_PRELOAD": str(self.tmp / "ld.so.preload"),
            "DEVICE_FONTS": str(self.tmp / "android-fonts"),
            "FONT_RULES": str(self.tmp / "66-droiddeck-device-fonts.conf"),
            "OWN_FEX": str(self.tmp / "own"),
            "OWN_FEX_TAG": str(self.tmp / "own/share/fex-emu/.droiddeck-tag"),
            "CPUINFO": str(self.tmp / "cpuinfo"),
        }
        patcher = mock.patch.dict(G, patches)
        patcher.start()
        self.addCleanup(patcher.stop)

    def write(self, path, data=b"", mode=0o644):
        path = Path(path)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data if isinstance(data, bytes) else data.encode())
        path.chmod(mode)
        return path

    def fex_tool(self, library=None, server=True, thunks=True):
        tool = Path(library or self.steam) / "steamapps/common/FEX-Emu"
        self.write(tool / "usr/bin/FEX", elf(183), 0o755)
        if server:
            self.write(tool / "usr/bin/FEXServer", elf(183), 0o755)
        if thunks:
            (tool / "usr/lib/aarch64-linux-gnu/fex-emu/HostThunks").mkdir(parents=True)
            (tool / "usr/share/fex-emu/GuestThunks").mkdir(parents=True)
            self.write(tool / "usr/share/fex-emu/ThunksDB.json", "{}")
        self.write(Path(library or self.steam) / "steamapps/appmanifest_3127680.acf", '"AppState" { "installdir" "FEX-Emu" }')
        return tool

    def runtime(self, version="3.0.20260805.254768", lines=None, app="1628350", folder="SteamLinuxRuntime_sniper",
                prefix="sniper_platform_"):
        runtime = self.steam / "steamapps/common" / folder
        platform = runtime / (prefix + version)
        files = platform / "files"
        self.write(files / "lib/x86_64-linux-gnu/libc.so.6", elf(62))
        self.write(files / "ab/cdef-1.bin", b"blob")
        self.write(files / "share/ca/real.crt", b"cert")
        mtree = lines or [
            "#mtree",
            ". type=dir",
            "./bin type=dir",
            "./lib64 type=dir",
            "./lib64/ld-linux-x86-64.so.2 type=link link=/usr/lib/x86_64-linux-gnu/ld-2.31.so",
            "./lib/x86_64-linux-gnu/libc.so.6 type=file mode=644 size=64",
            "./bin/\\133 type=file mode=755 size=4 contents=./ab/cdef-1.bin",
            "./share/ca/Na\\075me.crt type=link link=real.crt",
            "./etc/ssl/cert.pem type=link link=/etc/ssl/certs/ca.pem",
        ]
        with gzip.open(platform / "usr-mtree.txt.gz", "wt") as out:
            out.write("\n".join(mtree) + "\n")
        self.write(self.steam / ("steamapps/appmanifest_%s.acf" % app), '"AppState" { "installdir" "%s" }' % folder)
        return platform

    def steamrt4(self):
        return self.runtime("4.0.20260928.262390", app="4183110", folder="SteamLinuxRuntime_4", prefix="steamrt4_platform_")

    def proton(self, require):
        proton = self.steam / "steamapps/common/Proton - Experimental"
        self.write(proton / "toolmanifest.vdf", '"manifest"\n{\n  "commandline" "/proton %%verb%%"\n  "require_tool_appid" "%s"\n}\n' % require)
        return self.write(proton / "proton", "#!/usr/bin/env python3\n", 0o755)
    def graphics(self, sniper, libc=b"GLIBC_2.2.5 GLIBC_2.31 GLIBC_2.34 GLIBC_2.41", libstdcxx=b"GLIBCXX_3.4.28 GLIBCXX_3.4.33"):
        files = Path(sniper) / "files"
        x86 = files / "lib/x86_64-linux-gnu"
        self.write(x86 / "libc-2.31.so", b"GLIBC_2.2.5 GLIBC_2.31")
        os.unlink(x86 / "libc.so.6")
        os.symlink("libc-2.31.so", x86 / "libc.so.6")
        self.write(x86 / "ld-2.31.so", b"old ld")
        os.symlink("ld-2.31.so", x86 / "ld-linux-x86-64.so.2")
        self.write(x86 / "libstdc++.so.6", b"GLIBCXX_3.4.28")
        self.write(x86 / "libSegFault.so", b"old")
        self.write(x86 / "libSDL2-2.0.so.0", b"sdl")
        self.write(x86 / "libfoo.so.1.2", b"foo")
        os.symlink("libfoo.so.1.2", x86 / "libfoo.so.1")
        self.write(x86 / "gconv/OLD.so", b"old gconv")
        self.write(files / "lib/i386-linux-gnu/libc.so.6", b"GLIBC_2.31")
        self.write(files / "lib/i386-linux-gnu/ld-2.31.so", b"old ld32")
        os.symlink("i386-linux-gnu/ld-2.31.so", files / "lib/ld-linux.so.2")
        os.unlink(files / "lib64/ld-linux-x86-64.so.2")
        os.symlink("../lib/x86_64-linux-gnu/ld-2.31.so", files / "lib64/ld-linux-x86-64.so.2")
        platform = self.steam / "steamapps/common/SteamLinuxRuntime_4/steamrt4_platform_4.0.20260928.262390"
        provided = platform / "files/lib/x86_64-linux-gnu"
        self.write(provided / "libc.so.6", libc)
        self.write(provided / "libstdc++.so.6", libstdcxx)
        self.write(provided / "ld-linux-x86-64.so.2", b"new ld")
        self.write(provided / "gconv/NEW.so", b"new gconv")
        self.write(platform / "files/lib/i386-linux-gnu/libc.so.6", b"GLIBC_2.41")
        self.write(platform / "files/lib/i386-linux-gnu/ld-linux.so.2", b"new ld32")
        for arch in ("x86_64", "i386"):
            for name in ("libssl.so.3", "libcrypto.so.3"):
                self.write(platform / "files/lib" / (arch + "-linux-gnu") / name, arch.encode() + name.encode())
        with gzip.open(platform / "usr-mtree.txt.gz", "wt") as out:
            out.write("#mtree\n. type=dir\n")
        self.write(self.steam / "steamapps/appmanifest_4183110.acf", '"AppState" { "installdir" "SteamLinuxRuntime_4" }')
        return platform

    def quiet(self, function, *args):
        with contextlib.redirect_stderr(io.StringIO()) as err:
            return function(*args), err.getvalue()


class ArchitectureTest(FexTestCase):
    def test_elf_machines(self):
        self.assertEqual(FEX["elf_arch"](self.write(self.tmp / "a", elf(62))), "x86_64")
        self.assertEqual(FEX["elf_arch"](self.write(self.tmp / "b", elf(3))), "i386")
        self.assertEqual(FEX["elf_arch"](self.write(self.tmp / "c", elf(183))), "arm64")
        self.assertEqual(FEX["elf_arch"](self.write(self.tmp / "d", elf(62, data=2))), "x86_64")
        self.assertEqual(FEX["elf_arch"](self.write(self.tmp / "e", elf(8))), "other")
        self.assertIsNone(FEX["elf_arch"](self.write(self.tmp / "f", "#!/bin/sh\n")))
        self.assertIsNone(FEX["elf_arch"](self.tmp / "missing"))

    def test_a_script_follows_the_programs_beside_it(self):
        game = self.tmp / "game"
        script = self.write(game / "start.sh", "#!/bin/bash\n./bin/game\n")
        self.assertFalse(FEX["needs_fex"](str(script)))
        self.write(game / "bin/game.x86_64", elf(62), 0o755)
        self.assertTrue(FEX["needs_fex"](str(script)))
        self.assertTrue(FEX["needs_fex"](str(game)))
        self.write(game / "bin/game.arm64", elf(183), 0o755)
        self.assertFalse(FEX["needs_fex"](str(script)))
        self.assertTrue(FEX["needs_fex"](str(game / "bin/game.x86_64")))
        self.assertFalse(FEX["needs_fex"](str(game / "bin/game.arm64")))

    def test_the_scan_stops_at_its_depth(self):
        game = self.tmp / "deep"
        self.write(game / "a/b/c/d/e/game", elf(62), 0o755)
        self.assertFalse(FEX["needs_fex"](str(game)))
        self.write(game / "a/b/game", elf(62), 0o755)
        self.assertTrue(FEX["needs_fex"](str(game)))

    def test_appimage_offset_is_the_end_of_the_section_headers(self):
        head = bytearray(elf(62))
        struct.pack_into("<Q", head, 0x28, 1000)
        struct.pack_into("<HH", head, 0x3A, 64, 30)
        self.assertEqual(FEX["appimage_offset"](self.write(self.tmp / "x.AppImage", bytes(head))), 1000 + 64 * 30)
        head = bytearray(elf(3))
        head[4] = 1
        struct.pack_into("<I", head, 0x20, 500)
        struct.pack_into("<HH", head, 0x2E, 40, 10)
        self.assertEqual(FEX["appimage_offset"](self.write(self.tmp / "y.AppImage", bytes(head))), 900)

    def test_run_options(self):
        self.assertEqual(FEX["parse_run"](["--mode", "on", "--for", "/x", "--", "a", "--mode"]), ("on", "/x", ["a", "--mode"]))
        self.assertEqual(FEX["parse_run"](["a"]), ("auto", None, ["a"]))
        with self.assertRaises(ValueError):
            FEX["parse_run"](["--mode", "maybe", "a"])
        with self.assertRaises(ValueError):
            FEX["parse_run"](["--bogus", "a"])


class LocateTest(FexTestCase):
    def test_tools_are_found_in_any_library(self):
        self.assertIsNone(FEX["fex_install"]() if not os.access("/usr/bin/FEX", os.X_OK) else None)
        sd = self.tmp / "sd"
        (sd / "steamapps/common").mkdir(parents=True)
        tool = self.fex_tool(sd)
        fex = FEX["fex_install"]()
        self.assertEqual((fex["bin"], fex["server"], fex["portable"]), (str(tool / "usr/bin/FEX"), str(tool / "usr/bin/FEXServer"), True))
        self.assertTrue(fex["host_thunks"].endswith("HostThunks") and fex["guest_thunks"].endswith("GuestThunks") and fex["thunks_db"])

    def own_fex(self, tag, loads=True):
        own = self.tmp / "own"
        self.write(own / "bin/FEX", mode=0o755)
        self.write(own / "bin/FEXServer", mode=0o755)
        self.write(own / "share/fex-emu/.droiddeck-tag", tag + "\n")
        listing = b"libc.so.6 => /usr/lib/libc.so.6\n" if loads else b"libxxhash.so.0 => not found\n"
        patcher = mock.patch.object(G["subprocess"], "run", lambda args, **kw: subprocess.CompletedProcess(args, 0, listing))
        patcher.start()
        self.addCleanup(patcher.stop)
        return own

    def test_an_own_build_that_no_longer_loads_is_installed_again_and_skipped(self):
        tool = self.fex_tool(self.steam)
        self.own_fex("fex-2610-r7", loads=False)
        calls = []
        with mock.patch.dict(os.environ, {"DD_FEX_TAG": "fex-2610-r7"}), \
                mock.patch.object(G["subprocess"], "call", lambda args, **kw: calls.append(args) or 1):
            FEX["update_own_fex"]()
        self.assertEqual([[str(BIN / "droiddeck-fex-update")]], calls)
        self.assertEqual(FEX["fex_install"]()["bin"], str(tool / "usr/bin/FEX"))

    def test_droiddeck_s_own_build_comes_before_the_steam_tool(self):
        self.fex_tool(self.steam)
        own = self.own_fex("fex-2610-r7")
        fex = FEX["fex_install"]()
        self.assertEqual((fex["bin"], fex["server"], fex["portable"]), (str(own / "bin/FEX"), str(own / "bin/FEXServer"), False))

    def test_the_build_the_session_names_is_installed_once(self):
        self.own_fex("fex-2610-r6")
        calls = []
        with mock.patch.dict(os.environ, {"DD_FEX_TAG": "fex-2610-r7"}), \
                mock.patch.object(G["subprocess"], "call", lambda args, **kw: calls.append(args) or 0):
            FEX["update_own_fex"]()
            self.write(self.tmp / "own/share/fex-emu/.droiddeck-tag", "fex-2610-r7\n")
            FEX["update_own_fex"]()
        self.assertEqual([[str(BIN / "droiddeck-fex-update")]], calls)

    def test_a_failed_build_waits_an_hour_unless_the_session_names_another(self):
        self.own_fex("fex-2610-r6")
        Path(G["STATE"]).mkdir(parents=True, exist_ok=True)
        calls = []
        tag = {"DD_FEX_TAG": "fex-2610-r7"}
        with mock.patch.dict(os.environ, tag), \
                mock.patch.object(G["subprocess"], "call", lambda args, **kw: calls.append(os.environ["DD_FEX_TAG"]) or 1):
            FEX["update_own_fex"]()
            FEX["update_own_fex"]()
            failed = Path(G["STATE"]) / "update-failed"
            os.utime(failed, (failed.stat().st_atime, failed.stat().st_mtime - 3601))
            FEX["update_own_fex"]()
            os.environ["DD_FEX_TAG"] = "fex-2610-r8"
            FEX["update_own_fex"]()
        self.assertEqual(["fex-2610-r7", "fex-2610-r7", "fex-2610-r8"], calls)

    def test_a_missing_updater_falls_back_to_the_fex_already_here(self):
        self.fex_tool(self.steam)
        Path(G["STATE"]).mkdir(parents=True, exist_ok=True)
        with mock.patch.dict(os.environ, {"DD_FEX_TAG": "fex-2610-r7"}), \
                mock.patch.object(G["subprocess"], "call", mock.Mock(side_effect=FileNotFoundError)):
            FEX["update_own_fex"]()
        self.assertEqual(FEX["fex_install"]()["bin"], str(self.steam / "steamapps/common/FEX-Emu/usr/bin/FEX"))

    def test_no_build_is_installed_without_one_from_the_session(self):
        calls = []
        with mock.patch.dict(os.environ, {}, clear=False), \
                mock.patch.object(G["subprocess"], "call", lambda args, **kw: calls.append(args) or 0):
            os.environ.pop("DD_FEX_TAG", None)
            FEX["update_own_fex"]()
        self.assertEqual([], calls)

    def test_library_folders_are_read(self):
        other = self.tmp / "other"
        (other / "steamapps/common").mkdir(parents=True)
        self.write(self.steam / "steamapps/libraryfolders.vdf", '"libraryfolders" { "1" { "path" "%s" } }' % other)
        tool = self.fex_tool(other)
        self.assertEqual(FEX["app_dir"]("3127680"), str(tool))

    def test_the_newest_runtime_platform_wins(self):
        self.runtime("3.0.20260805.254768")
        newer = self.runtime("3.0.20261001.1")
        self.assertEqual(FEX["runtime_platform"](), str(newer))


class PrepareTest(FexTestCase):
    def test_materialize_links_the_tree_in_place(self):
        platform = self.runtime()
        files = platform / "files"
        self.assertTrue(FEX["materialize"](str(platform)))
        self.assertEqual(os.readlink(files / "lib64/ld-linux-x86-64.so.2"), "../lib/x86_64-linux-gnu/ld-2.31.so")
        self.assertEqual(os.readlink(files / "bin/["), "../ab/cdef-1.bin")
        self.assertEqual((files / "bin/[").read_bytes(), b"blob")
        self.assertEqual((files / "share/ca/Na=me.crt").read_bytes(), b"cert")
        self.assertEqual(os.readlink(files / "etc/ssl/cert.pem"), "certs/ca.pem")
        self.assertEqual(os.readlink(files / "usr"), ".")
        self.assertEqual((files / "usr/lib/x86_64-linux-gnu/libc.so.6").read_bytes()[:4], b"\x7fELF")
        self.assertFalse(FEX["materialize"](str(platform)))
        os.unlink(files / "bin/[")
        os.utime(platform / "usr-mtree.txt.gz", ns=(1, 1))
        self.assertTrue(FEX["materialize"](str(platform)))
        self.assertTrue(os.path.islink(files / "bin/["))

    def test_materialize_ignores_paths_outside_the_tree(self):
        platform = self.runtime(lines=["./../escape type=link link=x", "/abs type=dir", "./ok type=link link=x"])
        FEX["materialize"](str(platform))
        self.assertFalse((platform / "escape").exists() or os.path.islink(platform / "escape"))
        self.assertTrue(os.path.islink(platform / "files/ok"))

    def test_preloads_mirror_the_host_list(self):
        root = self.tmp / "root"
        for arch in ("x86_64", "i386"):
            for name in ("libddsession.so", "libfakeinput.so"):
                self.write(self.tmp / "preloads" / arch / name, arch.encode() + name.encode())
        self.write(self.tmp / "preloads/x86_64/libvulkan-thunk.so", b"pin")
        self.write(self.tmp / "ld.so.preload", "/usr/local/lib/libddsession.so\n/usr/local/lib/libfakeinput.so\n")
        FEX["install_preloads"](str(root))
        self.assertEqual((root / "lib/x86_64-linux-gnu/droiddeck/vulkan/libvulkan.so.1").read_bytes(), b"pin")
        self.assertEqual(os.readlink(root / "lib/x86_64-linux-gnu/droiddeck/vulkan/libvulkan.so"), "libvulkan.so.1")
        self.assertEqual((root / "etc/ld.so.preload").read_text(),
                         "/usr/$LIB/droiddeck/libddsession.so\n/usr/$LIB/droiddeck/libfakeinput.so\n")
        self.assertEqual((root / "lib/i386-linux-gnu/droiddeck/libfakeinput.so").read_bytes(), b"i386libfakeinput.so")
        self.assertEqual((root / "etc/asound.conf").read_text(),
                         "pcm.!default {\n    type pulse\n}\nctl.!default {\n    type pulse\n}\n")
        self.write(self.tmp / "ld.so.preload", "/usr/local/lib/libddsession.so\n")
        FEX["install_preloads"](str(root))
        self.assertEqual((root / "etc/ld.so.preload").read_text(), "/usr/$LIB/droiddeck/libddsession.so\n")

    def test_proot_name_service_resolves_to_each_guest_preload(self):
        root = self.tmp / "root"
        for arch, _ in FEX["GUEST_LIBDIRS"]:
            self.write(self.tmp / "preloads" / arch / "libddsession.so", arch)
        FEX["install_preloads"](str(root))
        for arch, directory in FEX["GUEST_LIBDIRS"]:
            module = root / directory / "libnss_droiddeck_proot.so.2"
            self.assertEqual("droiddeck/libddsession.so", os.readlink(module))
            self.assertEqual(arch, module.read_text())

    def test_only_x86_loaders_preload_the_fault_report(self):
        root = self.tmp / "root"
        self.write(self.tmp / "preloads/x86_64/libfaultreport.so", b"report64")
        FEX["install_preloads"](str(root))
        self.assertNotIn("libfaultreport.so", (root / "etc/ld.so.preload").read_text())
        self.write(self.tmp / "preloads/i386/libfaultreport.so", b"report32")
        FEX["install_preloads"](str(root))
        self.assertEqual((root / "lib/x86_64-linux-gnu/droiddeck/libfaultreport.so").read_bytes(), b"report64")
        self.assertEqual((root / "lib/i386-linux-gnu/droiddeck/libfaultreport.so").read_bytes(), b"report32")
        self.assertEqual((root / "etc/ld.so.preload").read_text(), "/usr/$LIB/droiddeck/libfaultreport.so\n")

    def test_device_fonts_reach_the_x86_runtime(self):
        root = self.tmp / "root"
        conf = root / str(self.tmp / "66-droiddeck-device-fonts.conf").lstrip("/")
        rules = '<?xml version="1.0"?><fontconfig>\n<match target="pattern"></match>\n</fontconfig>\n'
        self.write(self.tmp / "66-droiddeck-device-fonts.conf", rules)
        FEX["install_fonts"](str(root))
        self.assertFalse(conf.exists())
        (self.tmp / "android-fonts").mkdir()
        FEX["install_fonts"](str(root))
        self.assertEqual(conf.read_text(), '<?xml version="1.0"?><fontconfig>\n<dir>%s</dir>\n<match target="pattern"></match>\n</fontconfig>\n'
                         % (self.tmp / "android-fonts"))
        (self.tmp / "66-droiddeck-device-fonts.conf").unlink()
        FEX["install_fonts"](str(root))
        self.assertFalse(conf.exists())

    def test_config_turns_thunks_on_only_when_complete(self):
        FEX["write_config"]({"host_thunks": "/h", "guest_thunks": "/g", "thunks_db": "/db"}, "/root")
        config = json.loads((self.home / ".local/share/droiddeck-fex/config/Config.json").read_text())
        self.assertEqual(config, {"Config": {"RootFS": "/root", "ThunkHostLibs": "/h", "ThunkGuestLibs": "/g"}, "ThunksDB": {"GL": 1, "Vulkan": 1}})
        FEX["write_config"]({"host_thunks": None, "guest_thunks": "/g", "thunks_db": "/db"}, "/root")
        config = json.loads((self.home / ".local/share/droiddeck-fex/config/Config.json").read_text())
        self.assertEqual(config, {"Config": {"RootFS": "/root"}})

    def test_missing_pieces_are_asked_for(self):
        with mock.patch.dict(G, {"fex_install": lambda: None, "steam_running": lambda: False}):
            fex, said = self.quiet(FEX["prepare"])
        self.assertIsNone(fex)
        self.assertIn("FEX (Steam app 3127680)", said)
        self.assertIn("Steam Linux Runtime 3.0", said)
        self.assertTrue(said.startswith("droiddeck-fex: x86 Linux programs need "))
        self.assertTrue((self.home / ".config/droiddeck/fex-wanted").is_file())
        status = json.loads((self.home / ".local/share/droiddeck-fex/status.json").read_text())
        self.assertFalse(status["ready"])

    def test_a_kernel_without_cpuid_stops_before_fex_is_installed(self):
        self.write(self.tmp / "cpuinfo", "processor : 0\nFeatures : fp asimd evtstrm aes pmull sha1 sha2 crc32\n")
        installs = []
        with mock.patch.dict(G, {"fex_install": lambda: installs.append(1), "update_own_fex": lambda: installs.append(1)}):
            fex, said = self.quiet(FEX["prepare"])
        self.assertIsNone(fex)
        self.assertEqual(installs, [])
        self.assertTrue(said.startswith("droiddeck-fex: DROIDDECK_FEX_KERNEL_REJECTED: x86 Linux programs require kernel support for reading CPU ID registers"))
        self.assertIn("no cpuid", said)

    def test_every_core_must_report_the_exact_cpuid_flag(self):
        for features in ("Features : fp asimd cpuid\nFeatures : fp asimd\n", "Features : fp nocpuid cpuid_x\n",
                         "Features :\n"):
            self.write(self.tmp / "cpuinfo", features)
            self.assertTrue(FEX["kernel_hides_cpu_features"](), features)

    def test_cpuid_or_no_feature_data_prepares_as_before(self):
        tool = self.fex_tool()
        self.runtime()
        for cpuinfo in ("Features : fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid\n", "processor : 0\n", None):
            with contextlib.suppress(FileNotFoundError):
                (self.tmp / "cpuinfo").unlink()
            if cpuinfo is not None:
                self.write(self.tmp / "cpuinfo", cpuinfo)
            fex, said = self.quiet(FEX["prepare"])
            self.assertEqual(fex["bin"], str(tool / "usr/bin/FEX"), cpuinfo)
            self.assertNotIn("4.11", said)

    def test_a_missing_steam_runtime_4_is_named(self):
        self.fex_tool()
        self.runtime()
        with mock.patch.dict(G, {"steam_running": lambda: False}):
            fex, said = self.quiet(FEX["prepare"], "4183110")
        self.assertIsNone(fex)
        self.assertIn("Steam Linux Runtime 4.0 (steamrt4, Steam app 4183110)", said)
        self.assertNotIn("FEX (Steam app", said)

    def test_the_x86_runtime_gets_its_own_steam_client_link(self):
        self.fex_tool()
        platform = self.runtime()
        self.write(self.steam / "linuxarm64/steamclient.so", elf(183))
        self.write(self.steam / "linux64/steamclient.so", elf(62))
        self.write(self.steam / "linux32/steamclient.so", elf(3))
        (self.home / ".steam").mkdir()
        os.symlink(self.steam / "linuxarm64", self.home / ".steam/sdk64")
        self.quiet(FEX["prepare"])
        guest = platform / "files" / str(self.home).lstrip("/") / ".steam"
        self.assertEqual(os.readlink(guest / "sdk64"), str(self.steam / "linux64"))
        self.assertEqual(os.readlink(guest / "sdk32"), str(self.steam / "linux32"))
        self.assertEqual(os.readlink(self.home / ".steam/sdk64"), str(self.steam / "linux64"))

    def test_a_ready_install_is_prepared(self):
        tool = self.fex_tool()
        platform = self.runtime()
        self.write(self.home / ".config/droiddeck/fex-wanted", "1\n")
        fex, said = self.quiet(FEX["prepare"])
        self.assertEqual(fex["bin"], str(tool / "usr/bin/FEX"))
        self.assertIn("prepared sniper_platform_", said)
        self.assertTrue(os.path.islink(platform / "files/usr"))
        status = json.loads((self.home / ".local/share/droiddeck-fex/status.json").read_text())
        self.assertEqual((status["ready"], status["runtime"], status["thunks"]), (True, str(platform), True))
        self.assertFalse((self.home / ".config/droiddeck/fex-wanted").exists())
        self.assertNotIn("prepared", self.quiet(FEX["prepare"])[1])

    def test_a_newer_runtime_supplies_the_c_and_cxx_libraries(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        fex, said = self.quiet(FEX["prepare"])
        root = self.home / ".local/share/droiddeck-fex/rootfs"
        self.assertIn("built the x86 runtime from sniper_platform_", said)
        self.assertEqual(fex["rootfs"], str(root))
        config = json.loads((self.home / ".local/share/droiddeck-fex/config/Config.json").read_text())
        self.assertEqual(config["Config"]["RootFS"], str(root))
        x86 = root / "lib/x86_64-linux-gnu"
        self.assertEqual((x86 / "libc.so.6").read_bytes(), b"GLIBC_2.2.5 GLIBC_2.31 GLIBC_2.34 GLIBC_2.41")
        self.assertEqual((x86 / "libstdc++.so.6").read_bytes(), b"GLIBCXX_3.4.28 GLIBCXX_3.4.33")
        self.assertEqual((x86 / "ld-linux-x86-64.so.2").read_bytes(), b"new ld")
        self.assertEqual((x86 / "gconv/NEW.so").read_bytes(), b"new gconv")
        self.assertEqual((root / "lib/i386-linux-gnu/libc.so.6").read_bytes(), b"GLIBC_2.41")
        self.assertEqual((x86 / "libssl.so.3").read_bytes(), b"x86_64libssl.so.3")
        self.assertEqual((x86 / "libcrypto.so.3").read_bytes(), b"x86_64libcrypto.so.3")
        self.assertEqual((root / "lib/i386-linux-gnu/libssl.so.3").read_bytes(), b"i386libssl.so.3")
        self.assertEqual((root / "lib/i386-linux-gnu/libcrypto.so.3").read_bytes(), b"i386libcrypto.so.3")
        self.assertEqual((x86 / "libSDL2-2.0.so.0").read_bytes(), b"sdl")
        self.assertEqual(os.readlink(x86 / "libfoo.so.1"), "libfoo.so.1.2")
        self.assertEqual((x86 / "libfoo.so.1").read_bytes(), b"foo")
        for stale in ("libc-2.31.so", "ld-2.31.so", "libSegFault.so"):
            self.assertFalse(os.path.lexists(x86 / stale), stale)
        self.assertEqual(os.readlink(root / "lib/ld-linux.so.2"), "i386-linux-gnu/ld-linux.so.2")
        self.assertEqual((root / "lib/ld-linux.so.2").read_bytes(), b"new ld32")
        self.assertEqual(os.readlink(root / "lib64/ld-linux-x86-64.so.2"), "../lib/x86_64-linux-gnu/ld-linux-x86-64.so.2")
        self.assertEqual((root / "lib64/ld-linux-x86-64.so.2").read_bytes(), b"new ld")
        self.assertEqual(os.readlink(root / "usr"), ".")
        self.assertEqual((root / "usr/bin/[").read_bytes(), b"blob")
        self.assertEqual((sniper / "files/lib/x86_64-linux-gnu/libc.so.6").read_bytes(), b"GLIBC_2.2.5 GLIBC_2.31")
        status = json.loads((self.home / ".local/share/droiddeck-fex/status.json").read_text())
        self.assertEqual(status["graphics"], str(provider))
        self.assertNotIn("built", self.quiet(FEX["prepare"])[1])
        os.utime(provider / "usr-mtree.txt.gz", ns=(1, 1))
        self.assertIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
        self.assertEqual(sorted(os.listdir(root.parent)), ["config", "lock", "rootfs", "status.json"])

    def test_wayland_and_its_ffi_dependency_come_from_the_newer_runtime(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        names = ("libwayland-client.so.0", "libwayland-cursor.so.0", "libwayland-egl.so.1",
                 "libwayland-server.so.0", "libffi.so.8")
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in names:
                base = sniper / "files/lib" / arch / name
                if name != "libffi.so.8":
                    self.write(base, b"old ABI")
                source = provider / "files/lib" / arch / name
                self.write(str(source) + ".new", b"new ABI " + name.encode())
                os.symlink(name + ".new", source)
            self.write(sniper / "files/lib" / arch / "libffi.so.7", b"old ffi")
        fex, _ = self.quiet(FEX["prepare"])
        root = Path(fex["rootfs"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in names:
                library = root / "lib" / arch / name
                expected = sniper if name == "libwayland-cursor.so.0" else provider
                self.assertEqual(library.read_bytes(), b"old ABI" if expected == sniper else b"new ABI " + name.encode())
            self.assertEqual((root / "lib" / arch / "libffi.so.7").read_bytes(), b"old ffi")
        self.assertEqual((sniper / "files/lib/x86_64-linux-gnu/libwayland-client.so.0").read_bytes(), b"old ABI")

    @unittest.skipUnless(shutil.which("cc"), "C compiler unavailable")
    def test_bundled_library_resolves_the_new_wayland_symbol(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        base = sniper / "files/lib/x86_64-linux-gnu"
        newer = provider / "files/lib/x86_64-linux-gnu"
        source = self.tmp / "library.c"
        self.write(newer / "libffi.so.8", b"ffi")
        for folder, symbol in ((base, "wl_proxy_marshal"), (newer, "wl_proxy_marshal_flags")):
            source.write_text("void *%s(void) { return 0; }\n" % symbol)
            subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-Wl,-soname,libwayland-client.so.0",
                            "-o", str(folder / "libwayland-client.so.0"), str(source)], check=True, capture_output=True)
        fex, _ = self.quiet(FEX["prepare"])
        root = Path(fex["rootfs"]) / "lib/x86_64-linux-gnu"
        source.write_text("extern void *wl_proxy_marshal_flags(void);\nvoid *probe(void) { return wl_proxy_marshal_flags(); }\n")
        probe = self.tmp / "libprobe.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-o", str(probe), str(source),
                        "-L" + str(newer), "-l:libwayland-client.so.0", "-Wl,-rpath," + str(root)],
                       check=True, capture_output=True)
        command = [sys.executable, "-c",
                   "import ctypes,sys; "
                   "ctypes.CDLL(sys.argv[2], mode=ctypes.RTLD_GLOBAL) if len(sys.argv) > 2 else None; "
                   "ctypes.CDLL(sys.argv[1]).probe()",
                   str(probe)]
        env = {k: v for k, v in os.environ.items() if not k.startswith("LD_")}
        broken = subprocess.run(command + [str(base / "libwayland-client.so.0")], env=env, capture_output=True, text=True)
        self.assertNotEqual(broken.returncode, 0)
        self.assertIn("undefined symbol: wl_proxy_marshal_flags", broken.stderr)
        fixed = subprocess.run(command, env=env, capture_output=True, text=True)
        self.assertEqual(fixed.returncode, 0, fixed.stderr)

    def test_gbm_and_its_dependencies_use_the_newer_runtime_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        names = ("libgbm.so.1", "libdrm.so.2", "libexpat.so.1")
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in names:
                self.write(sniper / "files/lib" / arch / name, b"old ABI")
                self.write(provider / "files/lib" / arch / name, b"new ABI " + name.encode())
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in names:
                self.assertEqual((Path(fex["rootfs"]) / "lib" / arch / name).read_bytes(), b"new ABI " + name.encode())

    def test_opengl_dispatch_library_comes_from_the_newer_runtime_when_the_base_lacks_it(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            self.write(sniper / "files/lib" / arch / "libGLdispatch.so.0", b"base dispatch")
            self.write(provider / "files/lib" / arch / "libOpenGL.so.0.0.0", b"opengl " + arch.encode())
            os.symlink("libOpenGL.so.0.0.0", provider / "files/lib" / arch / "libOpenGL.so.0")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            root = Path(fex["rootfs"]) / "lib" / arch
            self.assertEqual((root / "libOpenGL.so.0").read_bytes(), b"opengl " + arch.encode())
            self.assertEqual((root / "libGLdispatch.so.0").read_bytes(), b"base dispatch")

    def test_gbm_requires_usable_provider_dependencies_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in ("libgbm.so.1", "libdrm.so.2"):
                self.write(sniper / "files/lib" / arch / name, b"base")
                self.write(provider / "files/lib" / arch / name, b"provider")
            os.symlink("missing-expat.so", provider / "files/lib" / arch / "libexpat.so.1")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            root = Path(fex["rootfs"]) / "lib" / arch
            self.assertEqual((root / "libgbm.so.1").read_bytes(), b"base")
            self.assertEqual((root / "libdrm.so.2").read_bytes(), b"provider")

    @unittest.skipUnless(shutil.which("cc"), "C compiler unavailable")
    def test_bundled_library_resolves_the_new_gbm_symbol(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        base = sniper / "files/lib/x86_64-linux-gnu"
        newer = provider / "files/lib/x86_64-linux-gnu"
        source = self.tmp / "gbm.c"
        self.write(newer / "libdrm.so.2", b"drm")
        self.write(newer / "libexpat.so.1", b"expat")
        for folder, symbol in ((base, "gbm_bo_create_with_modifiers"), (newer, "gbm_bo_create_with_modifiers2")):
            source.write_text("void *%s(void) { return 0; }\n" % symbol)
            subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-Wl,-soname,libgbm.so.1",
                            "-o", str(folder / "libgbm.so.1"), str(source)], check=True, capture_output=True)
        fex, _ = self.quiet(FEX["prepare"])
        root = Path(fex["rootfs"]) / "lib/x86_64-linux-gnu"
        source.write_text("extern void *gbm_bo_create_with_modifiers2(void);\n"
                          "void *probe(void) { return gbm_bo_create_with_modifiers2(); }\n")
        probe = self.tmp / "libgbmprobe.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-o", str(probe), str(source),
                        "-L" + str(newer), "-l:libgbm.so.1", "-Wl,-rpath," + str(root)],
                       check=True, capture_output=True)
        command = [sys.executable, "-c",
                   "import ctypes,sys; "
                   "ctypes.CDLL(sys.argv[2], mode=ctypes.RTLD_GLOBAL) if len(sys.argv) > 2 else None; "
                   "ctypes.CDLL(sys.argv[1]).probe()",
                   str(probe)]
        env = {k: v for k, v in os.environ.items() if not k.startswith("LD_")}
        broken = subprocess.run(command + [str(base / "libgbm.so.1")], env=env, capture_output=True, text=True)
        self.assertNotEqual(broken.returncode, 0)
        self.assertIn("undefined symbol: gbm_bo_create_with_modifiers2", broken.stderr)
        fixed = subprocess.run(command, env=env, capture_output=True, text=True)
        self.assertEqual(fixed.returncode, 0, fixed.stderr)

    def test_freetype_and_dependencies_use_the_newer_runtime_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        names = ("libfreetype.so.6", "libpng16.so.16", "libbrotlidec.so.1",
                 "libbrotlicommon.so.1", "libbz2.so.1.0", "libz.so.1")
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in names:
                self.write(sniper / "files/lib" / arch / name, b"base")
                self.write(provider / "files/lib" / arch / name, b"new")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in names:
                self.assertEqual((Path(fex["rootfs"]) / "lib" / arch / name).read_bytes(), b"new")
                self.assertEqual((sniper / "files/lib" / arch / name).read_bytes(), b"base")

    @unittest.skipUnless(shutil.which("cc"), "C compiler unavailable")
    def test_bundled_library_resolves_the_new_freetype_symbol(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        base = sniper / "files/lib/x86_64-linux-gnu"
        newer = provider / "files/lib/x86_64-linux-gnu"
        source = self.tmp / "freetype.c"
        for folder, symbol in ((base, "FT_Init_FreeType"), (newer, "FT_Get_Color_Glyph_Paint")):
            source.write_text("void *%s(void) { return 0; }\n" % symbol)
            subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-Wl,-soname,libfreetype.so.6",
                            "-o", str(folder / "libfreetype.so.6"), str(source)], check=True, capture_output=True)
        fex, _ = self.quiet(FEX["prepare"])
        root = Path(fex["rootfs"]) / "lib/x86_64-linux-gnu"
        source.write_text("extern void *FT_Get_Color_Glyph_Paint(void);\nvoid *probe(void) { return FT_Get_Color_Glyph_Paint(); }\n")
        probe = self.tmp / "libprobe.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-o", str(probe), str(source),
                        "-L" + str(newer), "-l:libfreetype.so.6", "-Wl,-rpath," + str(root)],
                       check=True, capture_output=True)
        command = [sys.executable, "-c",
                   "import ctypes,sys; "
                   "ctypes.CDLL(sys.argv[2], mode=ctypes.RTLD_GLOBAL) if len(sys.argv) > 2 else None; "
                   "ctypes.CDLL(sys.argv[1]).probe()", str(probe)]
        env = {k: v for k, v in os.environ.items() if not k.startswith("LD_")}
        broken = subprocess.run(command + [str(base / "libfreetype.so.6")], env=env, capture_output=True, text=True)
        self.assertNotEqual(broken.returncode, 0)
        self.assertIn("undefined symbol: FT_Get_Color_Glyph_Paint", broken.stderr)
        fixed = subprocess.run(command, env=env, capture_output=True, text=True)
        self.assertEqual(fixed.returncode, 0, fixed.stderr)

    def test_harfbuzz_uses_the_newer_runtime_with_its_freetype_and_falls_back_per_architecture(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in ("libharfbuzz.so.0", "libfreetype.so.6", "libgraphite2.so.3"):
                self.write(sniper / "files/lib" / arch / name, b"base")
            self.write(provider / "files/lib" / arch / "libfreetype.so.6", b"new")
        self.write(provider / "files/lib/x86_64-linux-gnu/libharfbuzz.so.0.61020.0", b"new harfbuzz")
        os.symlink("libharfbuzz.so.0.61020.0", provider / "files/lib/x86_64-linux-gnu/libharfbuzz.so.0")
        fex, _ = self.quiet(FEX["prepare"])
        x86 = Path(fex["rootfs"]) / "lib/x86_64-linux-gnu"
        i386 = Path(fex["rootfs"]) / "lib/i386-linux-gnu"
        self.assertEqual((x86 / "libharfbuzz.so.0").read_bytes(), b"new harfbuzz")
        self.assertEqual((x86 / "libgraphite2.so.3").read_bytes(), b"base")
        self.assertEqual((i386 / "libharfbuzz.so.0").read_bytes(), b"base")
        self.assertEqual((i386 / "libfreetype.so.6").read_bytes(), b"new")
        self.assertEqual((sniper / "files/lib/x86_64-linux-gnu/libharfbuzz.so.0").read_bytes(), b"base")

    def test_harfbuzz_requires_a_usable_provider_freetype_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            for name in ("libharfbuzz.so.0", "libfreetype.so.6"):
                self.write(sniper / "files/lib" / arch / name, b"base")
            self.write(provider / "files/lib" / arch / "libharfbuzz.so.0", b"provider")
            os.symlink("missing-freetype.so", provider / "files/lib" / arch / "libfreetype.so.6")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            root = Path(fex["rootfs"]) / "lib" / arch
            self.assertEqual((root / "libharfbuzz.so.0").read_bytes(), b"base")
            self.assertEqual((root / "libfreetype.so.6").read_bytes(), b"base")

    @unittest.skipUnless(shutil.which("cc"), "C compiler unavailable")
    def test_bundled_library_resolves_the_new_harfbuzz_symbol(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        base = sniper / "files/lib/x86_64-linux-gnu"
        newer = provider / "files/lib/x86_64-linux-gnu"
        source = self.tmp / "harfbuzz.c"
        self.write(newer / "libfreetype.so.6", b"freetype")
        for folder, symbol in ((base, "hb_ot_color_has_png"), (newer, "hb_ot_color_has_paint")):
            source.write_text("int %s(void *face) { return 0; }\n" % symbol)
            subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-Wl,-soname,libharfbuzz.so.0",
                            "-o", str(folder / "libharfbuzz.so.0"), str(source)], check=True, capture_output=True)
        fex, _ = self.quiet(FEX["prepare"])
        root = Path(fex["rootfs"]) / "lib/x86_64-linux-gnu"
        source.write_text("extern int hb_ot_color_has_paint(void *face);\nint probe(void) { return hb_ot_color_has_paint(0); }\n")
        probe = self.tmp / "libpangoprobe.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-o", str(probe), str(source),
                        "-L" + str(newer), "-l:libharfbuzz.so.0", "-Wl,-rpath," + str(root)],
                       check=True, capture_output=True)
        command = [sys.executable, "-c",
                   "import ctypes,sys; "
                   "ctypes.CDLL(sys.argv[2], mode=ctypes.RTLD_GLOBAL) if len(sys.argv) > 2 else None; "
                   "ctypes.CDLL(sys.argv[1]).probe()", str(probe)]
        env = {k: v for k, v in os.environ.items() if not k.startswith("LD_")}
        broken = subprocess.run(command + [str(base / "libharfbuzz.so.0")], env=env, capture_output=True, text=True)
        self.assertNotEqual(broken.returncode, 0)
        self.assertIn("undefined symbol: hb_ot_color_has_paint", broken.stderr)
        fixed = subprocess.run(command, env=env, capture_output=True, text=True)
        self.assertEqual(fixed.returncode, 0, fixed.stderr)

    def test_missing_freetype_provider_keeps_base_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            self.write(sniper / "files/lib" / arch / "libfreetype.so.6", b"base")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            self.assertEqual((Path(fex["rootfs"]) / "lib" / arch / "libfreetype.so.6").read_bytes(), b"base")

    def test_missing_provider_libraries_keep_the_base_runtime_libraries(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        base = self.write(sniper / "files/lib/x86_64-linux-gnu/libwayland-client.so.0", b"base wayland")
        fex, _ = self.quiet(FEX["prepare"])
        self.assertEqual((Path(fex["rootfs"]) / "lib/x86_64-linux-gnu/libwayland-client.so.0").read_bytes(), b"base wayland")

    def test_provider_symlinks_require_existing_targets_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            base = sniper / "files/lib" / arch
            newer = provider / "files/lib" / arch
            self.write(base / "libwayland-client.so.0", b"base")
            os.symlink("missing-client.so", newer / "libwayland-client.so.0")
            os.symlink("missing-ffi.so", newer / "libffi.so.8")
            self.write(newer / "wayland-server-real.so", b"provider")
            os.symlink("wayland-server-real.so", newer / "libwayland-server.so.0")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            root = Path(fex["rootfs"]) / "lib" / arch
            self.assertEqual((root / "libwayland-client.so.0").read_bytes(), b"base")
            self.assertFalse(os.path.lexists(root / "libffi.so.8"))
            self.assertFalse(os.path.lexists(root / "libwayland-server.so.0"))

    def test_wayland_requires_usable_provider_ffi_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for ffi_state in ("missing", "dangling"):
            with self.subTest(ffi_state=ffi_state):
                for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
                    base = sniper / "files/lib" / arch
                    newer = provider / "files/lib" / arch
                    for name in ("libwayland-client.so.0", "libwayland-server.so.0", "libwayland-cursor.so.0"):
                        self.write(base / name, b"base")
                        self.write(newer / name, b"provider")
                    if ffi_state == "dangling":
                        os.symlink("missing-ffi.so", newer / "libffi.so.8")
                marker = self.home / ".local/share/droiddeck-fex/rootfs/.droiddeck-fex"
                if marker.exists():
                    marker.unlink()
                fex, _ = self.quiet(FEX["prepare"])
                for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
                    root = Path(fex["rootfs"]) / "lib" / arch
                    for name in ("libwayland-client.so.0", "libwayland-server.so.0", "libwayland-cursor.so.0"):
                        self.assertEqual((root / name).read_bytes(), b"base")
                    self.assertFalse(os.path.lexists(root / "libffi.so.8"))

    def test_wayland_cursor_requires_usable_provider_client_on_both_architectures(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for client_state in ("missing", "dangling"):
            with self.subTest(client_state=client_state):
                for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
                    base = sniper / "files/lib" / arch
                    newer = provider / "files/lib" / arch
                    self.write(base / "libwayland-client.so.0", b"base client")
                    self.write(base / "libwayland-cursor.so.0", b"base cursor")
                    self.write(newer / "libwayland-cursor.so.0", b"provider cursor")
                    self.write(newer / "libffi.so.8", b"provider ffi")
                    if client_state == "dangling":
                        os.symlink("missing-client.so", newer / "libwayland-client.so.0")
                marker = self.home / ".local/share/droiddeck-fex/rootfs/.droiddeck-fex"
                if marker.exists():
                    marker.unlink()
                fex, _ = self.quiet(FEX["prepare"])
                for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
                    root = Path(fex["rootfs"]) / "lib" / arch
                    self.assertEqual((root / "libwayland-client.so.0").read_bytes(), b"base client")
                    self.assertEqual((root / "libwayland-cursor.so.0").read_bytes(), b"base cursor")
                    self.assertEqual((root / "libffi.so.8").read_bytes(), b"provider ffi")

    def test_restored_provider_clients_rebuild_the_rootfs_without_marker_changes(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            self.write(sniper / "files/lib" / arch / "libwayland-client.so.0", b"base")
            self.write(provider / "files/lib" / arch / "libffi.so.8", b"ffi")
            os.symlink("client-real.so", provider / "files/lib" / arch / "libwayland-client.so.0")
        fex, _ = self.quiet(FEX["prepare"])
        for arch in ("x86_64-linux-gnu", "i386-linux-gnu"):
            self.assertEqual((Path(fex["rootfs"]) / "lib" / arch / "libwayland-client.so.0").read_bytes(), b"base")
            self.write(provider / "files/lib" / arch / "client-real.so", b"restored")
            fex, said = self.quiet(FEX["prepare"])
            self.assertIn("built the x86 runtime", said)
            self.assertEqual((Path(fex["rootfs"]) / "lib" / arch / "libwayland-client.so.0").read_bytes(), b"restored")
        self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
        client = provider / "files/lib/i386-linux-gnu/client-real.so"
        client.write_bytes(b"updated client")
        fex, said = self.quiet(FEX["prepare"])
        self.assertIn("built the x86 runtime", said)
        self.assertEqual((Path(fex["rootfs"]) / "lib/i386-linux-gnu/libwayland-client.so.0").read_bytes(), b"updated client")

    @unittest.skipUnless(shutil.which("cc"), "C compiler unavailable")
    def test_base_cursor_works_with_guest_selected_old_client(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        provider = self.graphics(sniper)
        base = sniper / "files/lib/x86_64-linux-gnu"
        newer = provider / "files/lib/x86_64-linux-gnu"
        source = self.tmp / "cursor.c"
        self.write(newer / "libffi.so.8", b"ffi")
        for folder, symbol in ((base, "wl_proxy_marshal"), (newer, "wl_proxy_marshal_flags")):
            source.write_text("void %s(void) {}\n" % symbol)
            subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-Wl,-soname,libwayland-client.so.0",
                            "-o", str(folder / "libwayland-client.so.0"), str(source)], check=True, capture_output=True)
            source.write_text("extern void %s(void); void probe(void) { %s(); }\n" % (symbol, symbol))
            subprocess.run(["cc", "-shared", "-fPIC", "-nostdlib", "-o", str(folder / "libwayland-cursor.so.0"),
                            str(source), "-L" + str(folder), "-l:libwayland-client.so.0"], check=True, capture_output=True)
        fex, _ = self.quiet(FEX["prepare"])
        cursor = Path(fex["rootfs"]) / "lib/x86_64-linux-gnu/libwayland-cursor.so.0"
        command = [sys.executable, "-c", "import ctypes,sys; ctypes.CDLL(sys.argv[1], mode=ctypes.RTLD_GLOBAL); ctypes.CDLL(sys.argv[2]).probe()", str(base / "libwayland-client.so.0")]
        env = {k: v for k, v in os.environ.items() if not k.startswith("LD_")}
        broken = subprocess.run(command + [str(newer / "libwayland-cursor.so.0")], env=env, capture_output=True, text=True)
        self.assertNotEqual(broken.returncode, 0)
        self.assertIn("undefined symbol: wl_proxy_marshal_flags", broken.stderr)
        fixed = subprocess.run(command + [str(cursor)], env=env, capture_output=True, text=True)
        self.assertEqual(fixed.returncode, 0, fixed.stderr)

    def test_the_old_rootfs_layout_is_rebuilt(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        with mock.patch.dict(G, {"ROOTFS_LAYOUT": 6}):
            self.quiet(FEX["prepare"])
        _, said = self.quiet(FEX["prepare"])
        self.assertIn("built the x86 runtime", said)
        self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])

    def test_the_built_x86_runtime_holds_nothing_that_leaves_it(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        os.chmod(sniper / "files/share/ca", 0o750)
        self.quiet(FEX["prepare"])
        root = (self.home / ".local/share/droiddeck-fex/rootfs").resolve()
        self.assertEqual(stat.S_IMODE(os.stat(root / "share/ca").st_mode), 0o750)
        entries = 0
        for directory, dirs, files in os.walk(root):
            for name in dirs + files:
                path = Path(directory) / name
                entries += 1
                if path.is_symlink():
                    self.assertFalse(os.path.isabs(os.readlink(path)), path)
                    self.assertTrue(path.resolve().is_relative_to(root), path)
        self.assertGreater(entries, 10)
        self.assertEqual((root / "bin/[").read_bytes(), b"blob")
        self.assertEqual((root / "share/ca/real.crt").read_bytes(), b"cert")
        self.assertFalse(os.path.lexists(root / "ab"))

    def test_library_paths_to_one_runtime_file_are_stored_once(self):
        self.fex_tool()
        sniper = self.runtime(lines=[
            "#mtree",
            ". type=dir",
            "./lib64 type=dir",
            "./lib64/ld-linux-x86-64.so.2 type=link link=/usr/lib/x86_64-linux-gnu/ld-2.31.so",
            "./lib/x86_64-linux-gnu/libc.so.6 type=file mode=644 size=64",
            "./lib/x86_64-linux-gnu/libsame.so.1 type=file mode=644 size=6 contents=./ab/same.bin",
            "./lib/i386-linux-gnu/libsame.so.1 type=file mode=644 size=6 contents=./ab/same.bin",
            "./lib64/libsame.so.1 type=file mode=644 size=6 contents=./ab/same.bin",
        ])
        self.write(sniper / "files/ab/same.bin", b"shared")
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        self.quiet(FEX["prepare"])
        root = (self.home / ".local/share/droiddeck-fex/rootfs").resolve()
        paths = [root / "lib/i386-linux-gnu/libsame.so.1", root / "lib/x86_64-linux-gnu/libsame.so.1", root / "lib64/libsame.so.1"]
        self.assertEqual([path.read_bytes() for path in paths], [b"shared"] * 3)
        self.assertEqual([path.is_symlink() for path in paths], [False, True, True])
        for path in paths[1:]:
            self.assertFalse(os.path.isabs(os.readlink(path)), path)
            self.assertEqual(path.resolve(), paths[0])

    def test_guest_writes_do_not_mutate_runtime_blob_files(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        self.quiet(FEX["prepare"])
        root = self.home / ".local/share/droiddeck-fex/rootfs"
        marker = root / ".droiddeck-fex"
        stamp = marker.read_text()
        marker.write_text("3\n" + stamp.partition("\n")[2])
        source = sniper / "files/ab/cdef-1.bin"
        guest = root / "bin/["
        guest.unlink()
        os.link(source, guest)
        self.assertEqual(os.stat(source).st_ino, os.stat(guest).st_ino)
        self.assertIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
        self.assertNotEqual(os.stat(source).st_ino, os.stat(guest).st_ino)
        guest.write_bytes(b"guest mutation")
        self.assertEqual(source.read_bytes(), b"blob")
        self.assertEqual(guest.read_bytes(), b"guest mutation")

    def test_a_rebuilt_x86_runtime_refreshes_the_steam_client_links_and_drops_read_only_trees(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        base = sniper / "files"
        (base / str(self.home).lstrip("/") / ".steam").mkdir(parents=True)
        os.symlink(self.steam / "linuxarm64", base / str(self.home).lstrip("/") / ".steam/sdk64")
        self.write(self.steam / "linuxarm64/steamclient.so", elf(183))
        os.chmod(base / "share/ca", 0o500)
        self.addCleanup(os.chmod, base / "share/ca", 0o700)
        self.quiet(FEX["prepare"])
        rootfs = self.home / ".local/share/droiddeck-fex/rootfs"
        os.chmod(rootfs / "share/ca", 0o000)
        self.write(self.steam / "linux64/steamclient.so", elf(62))
        self.write(self.steam / "linux32/steamclient.so", elf(3))
        os.utime(self.steam / "steamapps/common/SteamLinuxRuntime_4/steamrt4_platform_4.0.20260928.262390/usr-mtree.txt.gz", ns=(1, 1))
        self.assertIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
        guest = rootfs / str(self.home).lstrip("/") / ".steam"
        self.assertEqual(os.readlink(guest / "sdk64"), str(self.steam / "linux64"))
        self.assertEqual(os.readlink(guest / "sdk32"), str(self.steam / "linux32"))
        self.assertEqual(sorted(os.listdir(rootfs.parent)), ["config", "lock", "rootfs", "status.json"])

    def test_a_runtime_that_is_not_newer_is_left_out(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper, libc=b"GLIBC_2.2.5 GLIBC_2.31", libstdcxx=b"GLIBCXX_3.4.28")
        fex, said = self.quiet(FEX["prepare"])
        self.assertEqual(fex["rootfs"], str(sniper / "files"))
        self.assertIn("has no newer C and C++ libraries than sniper_platform_", said)
        self.assertFalse((self.home / ".local/share/droiddeck-fex/rootfs").exists())

    def test_x86_steamworks_finds_the_x86_client(self):
        for directory, machine in (("linux64", 62), ("linux32", 3), ("linuxarm64", 183)):
            self.write(self.steam / directory / "steamclient.so", elf(machine))
        sdk = self.home / ".steam"
        sdk.mkdir(parents=True)
        os.symlink(self.steam / "linuxarm64", sdk / "sdk64")
        os.symlink(self.steam / "linuxarm64", sdk / "sdkarm64")
        FEX["link_steam_sdk"]()
        self.assertEqual(os.readlink(sdk / "sdk64"), str(self.steam / "linux64"))
        self.assertEqual(os.readlink(sdk / "sdk32"), str(self.steam / "linux32"))
        self.assertEqual(os.readlink(sdk / "sdkarm64"), str(self.steam / "linuxarm64"))
        os.unlink(sdk / "sdk32")
        os.symlink(self.tmp / "elsewhere", sdk / "sdk32")
        self.write(self.tmp / "elsewhere/steamclient.so", elf(3))
        FEX["link_steam_sdk"]()
        self.assertEqual(os.readlink(sdk / "sdk32"), str(self.tmp / "elsewhere"))
        self.assertEqual(sorted(os.listdir(sdk)), ["sdk32", "sdk64", "sdkarm64"])

    def test_status_refreshes_what_the_app_reads_once_steam_installed_fex(self):
        with mock.patch.dict(G, {"steam_running": lambda: False}):
            self.quiet(FEX["prepare"])
        status_file = self.home / ".local/share/droiddeck-fex/status.json"
        self.assertFalse(json.loads(status_file.read_text())["ready"])
        self.fex_tool()
        self.runtime()
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(0, FEX["main"](["status"]))
        self.assertTrue(json.loads(out.getvalue())["ready"])
        self.assertTrue(json.loads(status_file.read_text())["ready"])

    def test_fex_is_found_at_the_tool_root_too(self):
        tool = self.steam / "steamapps/common/FEX-Emu"
        self.write(tool / "bin/FEX", elf(183), 0o755)
        self.write(tool / "bin/FEXServer", elf(183), 0o755)
        self.write(self.steam / "steamapps/appmanifest_3127680.acf", '"AppState" { "installdir" "FEX-Emu" }')
        fex = FEX["fex_install"]()
        self.assertEqual((fex["bin"], fex["server"], fex["portable"]), (str(tool / "bin/FEX"), str(tool / "bin/FEXServer"), True))

    def test_an_installed_tool_without_fex_says_what_it_holds(self):
        tool = self.steam / "steamapps/common/FEX-Emu"
        self.write(tool / "toolmanifest.vdf", "")
        self.write(self.steam / "steamapps/appmanifest_3127680.acf", '"AppState" { "installdir" "FEX-Emu" }')
        with mock.patch.dict(G, {"steam_running": lambda: False}), mock.patch("shutil.which", return_value=None), \
                mock.patch("os.access", lambda path, mode: False):
            fex, said = self.quiet(FEX["prepare"])
        self.assertIsNone(fex)
        self.assertIn("holds no FEX or FEXInterpreter", said)
        self.assertIn("toolmanifest.vdf", said)

    def test_a_missing_server_is_not_ready(self):
        self.fex_tool(server=False)
        self.runtime()
        with mock.patch.dict(G, {"steam_running": lambda: False}), mock.patch("shutil.which", return_value=None):
            fex, said = self.quiet(FEX["prepare"])
        self.assertIsNone(fex)
        self.assertIn("FEXServer beside", said)

    def test_scout_directory_overlays_only_missing_sonames_and_compat_aliases(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        self.write(sniper / "files/lib/i386-linux-gnu/libcurl.so.4", b"sniper-curl")

        scout = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
        self.write(self.steam / "steamapps/appmanifest_1070560.acf",
                   '"AppState" { "installdir" "Steam Linux Runtime 1.0 (scout)" }')
        self.write(scout / "version.txt", "steam-runtime_1.0.1\n")
        png_bytes = elf_with_soname(3, "libpng12.so.0")
        gtk_bytes = elf_with_soname(62, "libgtk-x11-2.0.so.0")
        curl_bytes = elf_with_soname(3, "libcurl.so.4")
        self.write(scout / "lib/i386-linux-gnu/libpng12.so.0.46.0", png_bytes)
        os.symlink("libpng12.so.0.46.0", scout / "lib/i386-linux-gnu/libpng12.so.0")
        self.write(scout / "usr/lib/x86_64-linux-gnu/libgtk-x11-2.0.so.0.2400.10", gtk_bytes)
        os.symlink("libgtk-x11-2.0.so.0.2400.10", scout / "usr/lib/x86_64-linux-gnu/libgtk-x11-2.0.so.0")
        self.write(scout / "usr/lib/i386-linux-gnu/libcurl.so.4.2.0", curl_bytes)
        os.symlink("libcurl.so.4.2.0", scout / "usr/lib/i386-linux-gnu/libcurl.so.4")
        os.symlink("libcurl.so.4", scout / "usr/lib/i386-linux-gnu/libcurl.so.3")
        self.write(scout / "lib/i386-linux-gnu/libc.so.6", elf_with_soname(3, "libc.so.6"))
        self.write(scout / "lib/x86_64-linux-gnu/libGL.so.1", elf_with_soname(62, "libGL.so.1"))
        self.write(scout / "usr/lib/i386-linux-gnu/libsteam-runtime-fake.so.0",
                   elf_with_soname(3, "libsteam-runtime-fake.so.0"))

        fex, said = self.quiet(FEX["prepare"])
        rootfs = Path(fex["rootfs"])
        i386 = rootfs / "lib/i386-linux-gnu"
        x64 = rootfs / "lib/x86_64-linux-gnu"
        self.assertEqual((i386 / "libpng12.so.0").read_bytes(), png_bytes)
        self.assertFalse((i386 / "libpng12.so.0.46.0").exists())
        self.assertEqual((x64 / "libgtk-x11-2.0.so.0").read_bytes(), gtk_bytes)
        self.assertEqual((i386 / "libcurl.so.4").read_bytes(), b"sniper-curl")
        self.assertTrue((i386 / "libcurl.so.3").is_symlink())
        self.assertEqual(os.readlink(i386 / "libcurl.so.3"), "libcurl.so.4")
        self.assertEqual((i386 / "libc.so.6").read_bytes(), b"GLIBC_2.41")
        self.assertFalse((x64 / "libGL.so.1").exists())
        self.assertFalse((i386 / "libsteam-runtime-fake.so.0").exists())
        self.assertIn("built the x86 runtime", said)
        _, second = self.quiet(FEX["prepare"])
        self.assertNotIn("built the x86 runtime", second)

    def test_partial_scout_sources_fill_gaps_in_priority_order_and_invalidate_the_cache(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        primary = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
        fallback = self.steam / "ubuntu12_32/steam-runtime"
        arch = "lib/i386-linux-gnu"
        png = elf_with_soname(3, "libpng12.so.0")
        gtk = elf_with_soname(3, "libgtk-x11-2.0.so.0")
        self.write(primary / arch / "libpng12.so.0", png)
        self.write(fallback / arch / "libpng12.so.0", png + b"fallback")
        self.write(fallback / arch / "libgtk-x11-2.0.so.0", gtk)
        fex, _ = self.quiet(FEX["prepare"])
        installed = Path(fex["rootfs"]) / arch
        self.assertEqual(png, (installed / "libpng12.so.0").read_bytes())
        self.assertEqual(gtk, (installed / "libgtk-x11-2.0.so.0").read_bytes())

        self.write(fallback / "version.txt", "updated")
        self.write(fallback / arch / "libgtk-x11-2.0.so.0", gtk + b"updated")
        self.quiet(FEX["prepare"])
        self.assertEqual(gtk + b"updated", (installed / "libgtk-x11-2.0.so.0").read_bytes())
        self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])

    def test_scout_waits_for_steam_to_finish_a_paused_in_place_repair(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      manifest = self.steam / "steamapps/appmanifest_1070560.acf"
      installed = self.steam / "steamapps/common/SteamLinuxRuntime/steam-runtime"
      arch = "lib/i386-linux-gnu"
      libraries = ("libfirst.so.1", "libsecond.so.1")

      def state(flags):
        self.write(manifest, f'"AppState" {{ "installdir" "SteamLinuxRuntime" "StateFlags" "{flags}" }}')

      state(4)
      for name in libraries:
        self.write(installed / arch / name, elf_with_soname(3, name) + b"old")
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"]) / arch
      client = self.steam / "ubuntu12_32/steam-runtime"
      client.parent.mkdir()
      client.symlink_to(installed)
      first, second = libraries
      self.write(installed / arch / first, elf_with_soname(3, first) + b"new")

      def start_update(*args):
        copied = FEX["overlay_scout"](*args)
        state(4 | 256)
        return copied

      with mock.patch.dict(G, overlay_scout=start_update):
        self.quiet(FEX["prepare"])
      self.assertEqual([b"old", b"old"], [(root / name).read_bytes()[-3:] for name in libraries])
      for flags in (2, 4 | 256, 4 | 512, 4 | 1024, 4 | 2048):
        with self.subTest(flags=flags):
          state(flags)
          self.quiet(FEX["prepare"])
          self.assertEqual([b"old", b"old"], [(root / name).read_bytes()[-3:] for name in libraries])
      self.write(installed / arch / second, elf_with_soname(3, second) + b"new")
      state(4)
      self.quiet(FEX["prepare"])
      self.assertEqual([b"new", b"new"], [(root / name).read_bytes()[-3:] for name in libraries])

    def test_scout_pending_install_allows_an_independent_client_fallback(self):
      installed = self.steam / "steamapps/common/SteamLinuxRuntime/steam-runtime"
      client = self.steam / "ubuntu12_32/steam-runtime"
      for source in (client, installed):
        (source / "lib/i386-linux-gnu").mkdir(parents=True)
      manifest = self.steam / "steamapps/appmanifest_1070560.acf"
      self.write(manifest, '"AppState" { "installdir" "SteamLinuxRuntime" "StateFlags" "260" }')
      self.assertEqual([("dir", str(client))], list(FEX["scout_sources"]()))
      self.write(manifest, '"AppState" { "installdir" "SteamLinuxRuntime" "StateFlags" "6" }')
      self.assertEqual([("dir", str(installed)), ("dir", str(client))], list(FEX["scout_sources"]()))

    def test_scout_in_place_repair_refreshes_a_link_target_without_reading_unchanged_elfs(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      scout = self.steam / "ubuntu12_32/steam-runtime"
      library = "lib/i386-linux-gnu/libpng12.so.0"
      payload = elf_with_soname(3, "libpng12.so.0")
      source = self.write(scout / "lib/i386-linux-gnu/versions/png", payload + b"old")
      (scout / library).symlink_to("versions/png")
      fex, _ = self.quiet(FEX["prepare"])
      source.write_bytes(payload + b"new")
      os.utime(source, (1, 1))
      self.quiet(FEX["prepare"])
      self.assertEqual(payload + b"new", (Path(fex["rootfs"]) / library).read_bytes())
      with mock.patch.dict(G, elf_soname=mock.Mock(side_effect=AssertionError("unexpected ELF read"))):
        self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])

    def test_scout_in_place_repair_retries_a_deferred_fallback(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      installed = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
      library = "lib/i386-linux-gnu/libpng12.so.0"
      payload = elf_with_soname(3, "libpng12.so.0")
      self.write(installed / library, payload)
      client = self.write(self.steam / "ubuntu12_32/steam-runtime" / library, b"incomplete")
      fex, _ = self.quiet(FEX["prepare"])
      target = Path(fex["rootfs"]) / library
      installed.rename(installed.with_name("removed"))
      self.quiet(FEX["prepare"])
      self.assertEqual(payload, target.read_bytes())
      client.write_bytes(payload + b"fixed")
      self.quiet(FEX["prepare"])
      self.assertEqual(payload + b"fixed", target.read_bytes())

    def test_scout_aliases_wait_for_other_sources_and_keep_priority(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      arch = "lib/i386-linux-gnu"
      primary = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime" / arch
      fallback = self.steam / "ubuntu12_32/steam-runtime" / arch
      library = elf_with_soname(3, "libexample.so.1")
      self.write(primary / "libexample.so.1.2", library)
      (primary / "libexample.so.0").symlink_to("libexample.so.1.2")
      (primary / "libcompat.so.0").symlink_to("libexample.so.1.2")
      self.write(primary / "liblost.so.1.2", elf_with_soname(3, "liblost.so.1"))
      (primary / "libfallback.so.0").symlink_to("liblost.so.1.2")
      (primary / "libexisting.so.0").symlink_to("libexample.so.1.2")
      self.write(sniper / "files" / arch / "libexisting.so.0", b"base")
      self.write(fallback / "libexample.so.1", library + b"client")
      self.write(fallback / "libexample.so.2", elf_with_soname(3, "libexample.so.2"))
      (fallback / "libexample.so.0").symlink_to("libexample.so.2")
      self.write(fallback / "libcompat.so.0", elf_with_soname(3, "libcompat.so.0"))
      canonical = elf_with_soname(3, "libfallback.so.0")
      self.write(fallback / "libfallback.so.0", canonical)

      fex, _ = self.quiet(FEX["prepare"])
      installed = Path(fex["rootfs"]) / arch
      self.assertEqual("libexample.so.1", os.readlink(installed / "libexample.so.0"))
      self.assertEqual("libexample.so.1", os.readlink(installed / "libcompat.so.0"))
      self.assertEqual(canonical, (installed / "libfallback.so.0").read_bytes())
      self.assertEqual(library + b"client", (installed / "libexample.so.0").read_bytes())
      self.assertEqual(b"base", (installed / "libexisting.so.0").read_bytes())
      self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])

    def test_scout_alias_chain_beats_a_lower_priority_direct_alias(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      arch = "lib/i386-linux-gnu"
      primary = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime" / arch
      client = self.steam / "ubuntu12_32/steam-runtime" / arch
      self.write(primary / "libmiddle.so.1.2", elf_with_soname(3, "libmiddle.so.1"))
      (primary / "libfirst.so.1").symlink_to("libmiddle.so.1.2")
      (primary / "libcompat.so.1").symlink_to("libmiddle.so.1.2")
      preferred = elf_with_soname(3, "libcurrent.so.1")
      self.write(client / "libcurrent.so.1", preferred)
      (client / "libmiddle.so.1").symlink_to("libcurrent.so.1")
      self.write(client / "libother.so.1", elf_with_soname(3, "libother.so.1"))
      (client / "libcompat.so.1").symlink_to("libother.so.1")

      fex, _ = self.quiet(FEX["prepare"])
      folder = Path(fex["rootfs"]) / arch
      self.assertEqual(preferred, (folder / "libfirst.so.1").read_bytes())
      self.assertEqual(preferred, (folder / "libcompat.so.1").read_bytes())

    def test_scout_cyclic_aliases_preserve_the_only_canonical_fallback(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      arch = "lib/i386-linux-gnu"
      primary = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime" / arch
      client = self.steam / "ubuntu12_32/steam-runtime" / arch
      self.write(primary / "libold.so.1.2", elf_with_soname(3, "libnew.so.1"))
      (primary / "libold.so.1").symlink_to("libold.so.1.2")
      library = elf_with_soname(3, "libold.so.1")
      self.write(client / "libold.so.1", library)
      (client / "libnew.so.1").symlink_to("libold.so.1")
      fex, _ = self.quiet(FEX["prepare"])
      folder = Path(fex["rootfs"]) / arch
      self.assertEqual(library, (folder / "libold.so.1").read_bytes())
      self.assertEqual(library, (folder / "libnew.so.1").read_bytes())

    def test_shared_scout_overlay_uses_client_files_not_secondary_library_files(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      runtime = "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
      arch = "lib/i386-linux-gnu"
      card = self.tmp / "sd" / runtime / arch
      client = self.steam / "ubuntu12_32/steam-runtime" / arch
      png = elf_with_soname(3, "libpng12.so.0")
      self.write(card / "libpng12.so.0", png + b"card")
      self.write(client / "libpng12.so.0", png)
      self.write(card / "libextra.so.0", elf_with_soname(3, "libextra.so.0"))
      (client / "libextra.so.0").symlink_to(card / "libextra.so.0")
      fex, _ = self.quiet(FEX["prepare"])
      installed = Path(fex["rootfs"]) / arch
      self.assertEqual(png, (installed / "libpng12.so.0").read_bytes())
      self.assertFalse((installed / "libextra.so.0").exists())
      (self.steam / runtime).parent.mkdir()
      (self.steam / runtime).symlink_to(self.tmp / "sd" / runtime)
      self.assertEqual([("dir", str(client.parent.parent))], list(FEX["scout_sources"]()))

    def test_incomplete_source_set_keeps_a_compatible_scout_root_without_repeated_walks(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      installed = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
      client = self.steam / "ubuntu12_32/steam-runtime"
      png = "lib/i386-linux-gnu/libpng12.so.0"
      gtk = "lib/i386-linux-gnu/libgtk.so.0"
      self.write(installed / png, elf_with_soname(3, "libpng12.so.0"))
      self.write(client / gtk, elf_with_soname(3, "libgtk.so.0"))
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      marker = root / ".droiddeck-fex"
      original = marker.read_text()
      offline = installed.rename(installed.with_name("offline"))
      self.write(client / "version.txt", "updated")
      self.assertIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])
      with mock.patch.dict(G, overlay_scout=mock.Mock(side_effect=AssertionError("unexpected rebuild"))):
        self.assertIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])
      self.assertEqual(original, marker.read_text())
      self.assertTrue((root / png).is_file() and (root / gtk).is_file())
      offline.rename(installed)
      self.assertIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
      self.assertNotEqual(original, marker.read_text())

    def test_scout_subtree_loss_does_not_drop_libraries_from_the_other_architecture(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      scout = self.steam / "ubuntu12_32/steam-runtime"
      png32 = "lib/i386-linux-gnu/libpng12.so.0"
      png64 = "lib/x86_64-linux-gnu/libpng12.so.0"
      original = elf_with_soname(3, "libpng12.so.0")
      self.write(scout / png32, original)
      self.write(scout / png64, elf_with_soname(62, "libpng12.so.0"))
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      folder = (scout / png32).parent
      offline = folder.rename(folder.with_name("offline"))
      self.quiet(FEX["prepare"])
      self.assertEqual(original, (root / png32).read_bytes())
      self.assertTrue((root / png64).is_file())
      self.write(offline / "libpng12.so.0", original + b"updated")
      offline.rename(folder)
      self.quiet(FEX["prepare"])
      self.assertEqual(original + b"updated", (root / png32).read_bytes())

    def test_scout_complete_client_fallback_replaces_a_removed_install(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      installed = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
      client = self.steam / "ubuntu12_32/steam-runtime"
      png = "lib/i386-linux-gnu/libpng12.so.0"
      library = elf_with_soname(3, "libpng12.so.0")
      self.write(installed / png, library)
      self.write(client / png, library + b"fallback")
      self.write(Path(G["PRELOADS"]) / "i386/libddsession.so", b"preload")
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      self.assertEqual(library, (root / png).read_bytes())
      installed.rename(installed.with_name("removed"))
      self.assertIn("refreshed the Scout", self.quiet(FEX["prepare"])[1])
      self.assertEqual(library + b"fallback", (root / png).read_bytes())
      self.assertNotIn(str(installed), (root / ".droiddeck-fex").read_text())
      with mock.patch.dict(G, overlay_scout=mock.Mock(side_effect=AssertionError("unexpected rebuild"))):
        self.quiet(FEX["prepare"])

    def test_scout_partial_root_survives_a_missing_source_and_an_interrupted_retry(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      installed = self.steam / "steamapps/common/Steam Linux Runtime 1.0 (scout)/steam-runtime"
      client = self.steam / "ubuntu12_32/steam-runtime"
      png = "lib/i386-linux-gnu/libpng12.so.0"
      library = elf_with_soname(3, "libpng12.so.0")
      self.write(installed / png, library)
      archive = self.write(client.with_suffix(".tar.xz"), b"not a runtime")
      fex, status = self.quiet(FEX["prepare"])
      self.assertIn("partial Scout", status)
      root = Path(fex["rootfs"])
      self.assertIn("scout incomplete", (root / ".droiddeck-fex").read_text())
      archive.unlink()
      installed.rename(installed.with_name("removed"))
      self.write(client / "lib/i386-linux-gnu/libgtk.so.0", elf_with_soname(3, "libgtk.so.0"))
      self.quiet(FEX["prepare"])
      self.assertEqual(library, (root / png).read_bytes())
      root.rename(root.with_name("rootfs.42.old"))
      self.quiet(FEX["prepare"])
      self.assertEqual(library, (root / png).read_bytes())
      self.write(client / png, library + b"repaired")
      self.quiet(FEX["prepare"])
      self.assertEqual(library + b"repaired", (root / png).read_bytes())
      self.assertNotIn("scout incomplete", (root / ".droiddeck-fex").read_text())

    def test_scout_source_lost_after_discovery_does_not_replace_a_working_root(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      scout = self.steam / "ubuntu12_32/steam-runtime"
      library = "lib/i386-linux-gnu/libpng12.so.0"
      png = elf_with_soname(3, "libpng12.so.0")
      self.write(scout / library, png)
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      marker = root / ".droiddeck-fex"
      previous = marker.read_bytes()
      self.write(scout / "version.txt", "refresh")

      def disconnect(*args):
        scout.rename(scout.with_name("offline"))
        return FEX["overlay_scout"](*args)

      with mock.patch.dict(G, overlay_scout=disconnect):
        self.assertIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])
      self.assertEqual(previous, marker.read_bytes())
      self.assertEqual(png, (root / library).read_bytes())
      self.assertFalse(list(root.parent.glob("rootfs.*")))

    def test_scout_tarball_fallback_overlays_missing_sonames(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        png_bytes = elf_with_soname(3, "libpng12.so.0")
        archive = self.steam / "ubuntu12_32/steam-runtime.tar.xz"
        (archive.parent / "steam-runtime/lib/x86_64-linux-gnu").mkdir(parents=True)
        with tarfile.open(archive, "w:xz") as tf:
            real = tarfile.TarInfo("steam-runtime/lib/i386-linux-gnu/libpng12.so.0.46.0")
            real.size = len(png_bytes)
            real.mode = 0o755
            tf.addfile(real, io.BytesIO(png_bytes))
            link = tarfile.TarInfo("steam-runtime/lib/i386-linux-gnu/libpng12.so.0")
            link.type = tarfile.SYMTYPE
            link.linkname = "libpng12.so.0.46.0"
            tf.addfile(link)
        fex, _ = self.quiet(FEX["prepare"])
        root = Path(fex["rootfs"])
        self.assertEqual((root / "lib/i386-linux-gnu/libpng12.so.0").read_bytes(), png_bytes)
        self.assertFalse(list(root.parent.glob("rootfs.*")))

    def test_scout_tarball_rejects_absolute_and_parent_links(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      outside = self.write(self.tmp / "outside.so", elf_with_soname(3, "liboutside.so.0"))
      archive = self.steam / "ubuntu12_32/steam-runtime.tar.xz"
      archive.parent.mkdir(parents=True)
      folder = "steam-runtime/lib/i386-linux-gnu/"
      with tarfile.open(archive, "w:xz") as tar:
        for top in ("lib", "usr/lib"):
          for arch in G["ARCH_DIRS"]:
            directory = tarfile.TarInfo(f"steam-runtime/{top}/{arch}")
            directory.type = tarfile.DIRTYPE
            directory.mode = 0o755
            tar.addfile(directory)
        valid = elf_with_soname(3, "libvalid.so.0")
        library = tarfile.TarInfo(folder + "libvalid.so.0")
        library.size = len(valid)
        tar.addfile(library, io.BytesIO(valid))
        body = elf_with_soname(3, "libparent.so.0")
        library = tarfile.TarInfo(folder + "libparent.so.0.1")
        library.size = len(body)
        tar.addfile(library, io.BytesIO(body))
        for name, target in (("liboutside.so.0", str(outside)), ("libparent.so.0", "../i386-linux-gnu/libparent.so.0.1")):
          link = tarfile.TarInfo(folder + name)
          link.type = tarfile.SYMTYPE
          link.linkname = target
          tar.addfile(link)

      fex, _ = self.quiet(FEX["prepare"])
      installed = Path(fex["rootfs"]) / "lib/i386-linux-gnu"
      self.assertEqual(valid, (installed / "libvalid.so.0").read_bytes())
      self.assertFalse((installed / "liboutside.so.0").exists())
      self.assertFalse((installed / "libparent.so.0").exists())

    def test_scout_tarball_failure_marks_rootfs_incomplete_and_retries(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        png_bytes = elf_with_soname(3, "libpng12.so.0")
        archive = self.steam / "ubuntu12_32/steam-runtime.tar.xz"
        archive.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(archive, "w:xz") as tf:
            real = tarfile.TarInfo("steam-runtime/lib/i386-linux-gnu/libpng12.so.0")
            real.size = len(png_bytes)
            real.mode = 0o755
            tf.addfile(real, io.BytesIO(png_bytes))

        with mock.patch("tarfile.open", side_effect=OSError("no space left on device")):
            fex, said = self.quiet(FEX["prepare"])
        rootfs = Path(fex["rootfs"])
        self.assertIn("could not read Steam Linux Runtime 1.0 (scout) libraries", said)
        self.assertIn("scout incomplete", (rootfs / ".droiddeck-fex").read_text())
        self.assertFalse((rootfs / "lib/i386-linux-gnu/libpng12.so.0").exists())

        fex, retry = self.quiet(FEX["prepare"])
        self.assertIn("built the x86 runtime", retry)
        self.assertNotIn("scout incomplete", (rootfs / ".droiddeck-fex").read_text())
        self.assertEqual((rootfs / "lib/i386-linux-gnu/libpng12.so.0").read_bytes(), png_bytes)
        _, steady = self.quiet(FEX["prepare"])
        self.assertNotIn("built the x86 runtime", steady)

    def test_scout_refresh_failure_keeps_a_compatible_rootfs_until_retry(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        scout = self.steam / "ubuntu12_32/steam-runtime"
        library = "lib/i386-linux-gnu/libpng12.so.0"
        original = elf_with_soname(3, "libpng12.so.0")
        self.write(scout / library, original)
        fex, _ = self.quiet(FEX["prepare"])
        rootfs = Path(fex["rootfs"])
        marker = rootfs / ".droiddeck-fex"
        good = marker.read_text()

        offline = scout.rename(scout.with_name("offline"))
        self.quiet(FEX["prepare"])
        self.assertEqual(good, marker.read_text())
        offline.rename(scout)
        self.write(scout / "version.txt", "updated")
        self.write(scout / library, original + b"new")
        with mock.patch.dict(G, elf_soname=mock.Mock(side_effect=PermissionError("unreadable"))):
            self.quiet(FEX["prepare"])
        self.assertEqual(original, (rootfs / library).read_bytes())
        self.assertEqual(good, marker.read_text())
        self.assertFalse(list(rootfs.parent.glob("rootfs.*")))
        self.quiet(FEX["prepare"])
        self.assertEqual(original + b"new", (rootfs / library).read_bytes())

        with mock.patch.dict(G, ROOTFS_LAYOUT=G["ROOTFS_LAYOUT"] + 1,
                             elf_soname=mock.Mock(side_effect=PermissionError("unreadable"))):
            self.quiet(FEX["prepare"])
        self.assertIn("scout incomplete", marker.read_text())
        self.assertFalse((rootfs / library).exists())

    def scout_refresh(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      library = "lib/i386-linux-gnu/libpng12.so.0"
      payload = elf_with_soname(3, "libpng12.so.0")
      source = self.write(self.steam / "ubuntu12_32/steam-runtime" / library, payload)
      fex, _ = self.quiet(FEX["prepare"])
      source.write_bytes(payload + b"updated")
      return Path(fex["rootfs"]), library, payload

    def test_scout_refresh_can_fall_back_to_a_compatible_base_only_root(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      marker = root / G["MARKER"]
      missing = marker.read_text()
      self.assertTrue(missing.endswith("\nscout missing"))
      library = "lib/i386-linux-gnu/libpng12.so.0"
      payload = elf_with_soname(3, "libpng12.so.0")
      self.write(self.steam / "ubuntu12_32/steam-runtime" / library, payload)
      rename = os.rename

      def refuse_promotion(source, destination):
        if str(source).endswith(".tmp") and Path(destination) == root:
          raise OSError(errno.ENOSPC, "cannot promote")
        rename(source, destination)

      for suffix in ("missing", "unavailable\nscout incomplete"):
        original = missing.removesuffix("missing") + suffix
        marker.write_text(original)
        for failure in ("stage", "promote", "interrupted"):
          if failure == "interrupted":
            root.rename(root.with_name("rootfs.42.old"))
          fault = mock.patch("os.rename", side_effect=refuse_promotion) if failure == "promote" else \
            mock.patch.dict(G, stage_base=mock.Mock(side_effect=OSError(errno.ENOSPC, "cannot stage")))
          with self.subTest(marker=suffix, failure=failure), fault:
            self.assertIn("retained the previous base", self.quiet(FEX["prepare"])[1])
            self.assertEqual(original, marker.read_text())
            self.assertTrue((root / "lib/i386-linux-gnu/libc.so.6").is_file())
            self.assertFalse(list(root.parent.glob("rootfs.*")))
      self.quiet(FEX["prepare"])
      self.assertEqual(payload, (root / library).read_bytes())

    def test_scout_rename_failure_restores_the_current_launch_and_retries(self):
      root, library, payload = self.scout_refresh()
      rename = os.rename
      for failed_step in ("backup", "install"):
        def fail_step(source, target):
          if (Path(source) == root and failed_step == "backup") or (
              str(source).endswith(".tmp") and Path(target) == root and failed_step == "install"):
            raise OSError("cannot promote")
          rename(source, target)

        with self.subTest(step=failed_step), mock.patch("os.rename", side_effect=fail_step):
          self.assertIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])
          self.assertEqual(payload, (root / library).read_bytes())
          self.assertFalse(list(root.parent.glob("rootfs.*")))
      self.quiet(FEX["prepare"])
      self.assertEqual(payload + b"updated", (root / library).read_bytes())

    def test_scout_failed_rollback_does_not_claim_a_missing_root_is_live(self):
      root, library, payload = self.scout_refresh()
      rename = os.rename

      def fail_restore(source, target):
        if Path(target) == root:
          raise OSError("cannot restore")
        rename(source, target)

      with mock.patch("os.rename", side_effect=fail_restore), self.assertRaisesRegex(OSError, "cannot restore"):
        self.quiet(FEX["prepare"])
      self.assertFalse(root.exists())
      (self.steam / "ubuntu12_32/steam-runtime").rename(self.steam / "offline")
      self.quiet(FEX["prepare"])
      self.assertEqual(payload, (root / library).read_bytes())

    def test_scout_old_cleanup_error_does_not_abort_the_new_launch(self):
      root, library, payload = self.scout_refresh()
      def fail_cleanup(path):
        if str(path).endswith(".old"):
          raise PermissionError("old tree busy")
        FEX["remove_tree"](path)

      with mock.patch.dict(G, remove_tree=fail_cleanup):
        self.assertIn("old tree busy", self.quiet(FEX["prepare"])[1])
      self.assertEqual(payload + b"updated", (root / library).read_bytes())

    def test_interrupted_scout_promotion_recovers_the_last_compatible_root_before_cleanup(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      scout = self.steam / "ubuntu12_32/steam-runtime"
      library = "lib/i386-linux-gnu/libpng12.so.0"
      original = elf_with_soname(3, "libpng12.so.0")
      self.write(scout / library, original)
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      rename = os.rename

      def stop_after_backup(source, destination):
        rename(source, destination)
        if Path(source) == root:
          raise SystemExit("interrupted")

      self.write(scout / "version.txt", "updated")
      self.write(scout / library, original + b"unpublished")
      with mock.patch("os.rename", side_effect=stop_after_backup), self.assertRaises(SystemExit):
        self.quiet(FEX["prepare"])
      self.assertFalse(root.exists())
      scout.rename(scout.with_name("offline"))
      self.quiet(FEX["prepare"])
      self.assertEqual(original, (root / library).read_bytes())
      self.assertFalse(list(root.parent.glob("rootfs.*")))

      root.rename(root.with_name("rootfs.42.old"))
      with mock.patch.dict(G, ROOTFS_LAYOUT=G["ROOTFS_LAYOUT"] + 1):
        self.quiet(FEX["prepare"])
      self.assertFalse((root / library).exists())

    def test_scout_corrupt_tarball_xz_errors_are_best_effort(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        archive = self.steam / "ubuntu12_32/steam-runtime.tar.xz"
        archive.parent.mkdir(parents=True, exist_ok=True)
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:xz") as tf:
            payload = elf_with_soname(3, "libpng12.so.0") + (b"\x01\x02\x03\x04" * 4096)
            real = tarfile.TarInfo("steam-runtime/lib/i386-linux-gnu/libpng12.so.0")
            real.size = len(payload)
            real.mode = 0o755
            tf.addfile(real, io.BytesIO(payload))
        full = buf.getvalue()
        archive.write_bytes(full[:len(full) // 2])

        for label, patch_cm, expected in (
            ("truncated", contextlib.nullcontext(), "end-of-stream"),
            ("lzma", mock.patch("tarfile.open", side_effect=lzma.LZMAError("corrupt input")), "corrupt input"),
        ):
            with self.subTest(label=label):
                state_rootfs = self.home / ".local/share/droiddeck-fex/rootfs"
                if state_rootfs.exists():
                    shutil.rmtree(state_rootfs)
                with patch_cm:
                    fex, said = self.quiet(FEX["prepare"])
                self.assertIsNotNone(fex)
                self.assertIn("could not read Steam Linux Runtime 1.0 (scout) libraries", said)
                self.assertIn(expected, said)
                self.assertIn("scout incomplete", (Path(fex["rootfs"]) / ".droiddeck-fex").read_text())

    def test_scout_candidate_failure_keeps_a_compatible_root_and_retries(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      library = "lib/i386-linux-gnu/libpng12.so.0"
      original = elf_with_soname(3, "libpng12.so.0")
      source = self.write(self.steam / "ubuntu12_32/steam-runtime" / library, original)
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      previous = (root / ".droiddeck-fex").read_bytes()
      source.write_bytes(original + b"new")

      def full_on_marker(path, *args):
        if Path(path).name == ".droiddeck-fex":
          raise OSError("disk full")
        return FEX["write_if_changed"](path, *args)

      for operation in ("clone", "mirror", "write_if_changed"):
        failure = full_on_marker if operation == "write_if_changed" else OSError("disk full")
        with self.subTest(operation=operation), mock.patch.dict(G, {operation: mock.Mock(side_effect=failure)}):
          self.assertIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])
          self.assertEqual(previous, (root / ".droiddeck-fex").read_bytes())
          self.assertEqual(original, (root / library).read_bytes())
          self.assertFalse(list(root.parent.glob("rootfs.*")))
      self.quiet(FEX["prepare"])
      self.assertEqual(original + b"new", (root / library).read_bytes())
      with mock.patch.dict(G, ROOTFS_LAYOUT=G["ROOTFS_LAYOUT"] + 1, clone=mock.Mock(side_effect=OSError("disk full"))):
        with self.assertRaisesRegex(OSError, "disk full"):
          self.quiet(FEX["prepare"])

    def test_scout_marker_out_of_space_retries_base_only_on_first_build_and_upgrade(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      library = "lib/i386-linux-gnu/libpng12.so.0"
      payload = elf_with_soname(3, "libpng12.so.0")
      self.write(self.steam / "ubuntu12_32/steam-runtime" / library, payload)

      def limited_space(path, *args):
        marker = Path(path)
        if marker.name == ".droiddeck-fex" and (marker.parent / library).exists():
          raise OSError(code, os.strerror(code))
        return FEX["write_if_changed"](path, *args)

      for revision, code in enumerate((errno.ENOSPC, errno.EDQUOT), start=G["ROOTFS_LAYOUT"]):
        with self.subTest(code=code), mock.patch.dict(G, ROOTFS_LAYOUT=revision):
          with mock.patch.dict(G, write_if_changed=limited_space):
            fex, status = self.quiet(FEX["prepare"])
          root = Path(fex["rootfs"])
          self.assertIn("without Scout", status)
          self.assertFalse((root / library).exists())
          self.assertIn("scout unavailable", (root / ".droiddeck-fex").read_text())
          self.assertEqual(b"GLIBC_2.41", (root / "lib/i386-linux-gnu/libc.so.6").read_bytes())
          self.quiet(FEX["prepare"])
          self.assertEqual(payload, (root / library).read_bytes())

    def test_scout_must_leave_room_for_the_vulkan_pin_before_promotion(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      library = "lib/i386-linux-gnu/libpng12.so.0"
      payload = elf_with_soname(3, "libpng12.so.0")
      source = self.write(self.steam / "ubuntu12_32/steam-runtime" / library, payload)
      pin = self.write(Path(G["PRELOADS"]) / "x86_64" / G["VULKAN_PIN"], b"pin")
      loader = Path(G["VULKAN_PIN_DIR"]) / "libvulkan.so.1"
      root = Path(G["STATE"]) / "rootfs"

      def limited_space(source_file, destination):
        if Path(source_file) == pin and not Path(destination).exists():
          candidate = Path(destination).parents[len(loader.parts) - 1]
          if (candidate / library).exists():
            raise OSError(errno.ENOSPC, "no room for Vulkan")
        return FEX["copy_if_changed"](source_file, destination)

      with mock.patch.dict(G, copy_if_changed=limited_space):
        self.quiet(FEX["prepare"])
      self.assertFalse((root / library).exists())
      self.assertEqual(b"pin", (root / loader).read_bytes())
      self.assertIn("scout unavailable", (root / G["MARKER"]).read_text())
      self.quiet(FEX["prepare"])
      self.assertEqual(payload, (root / library).read_bytes())
      previous = (root / G["MARKER"]).read_bytes()
      source.write_bytes(payload + b"updated")
      with mock.patch.dict(G, copy_if_changed=limited_space):
        self.assertIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])
      self.assertEqual(previous, (root / G["MARKER"]).read_bytes())
      self.assertEqual(payload, (root / library).read_bytes())
      self.assertEqual(b"pin", (root / loader).read_bytes())
      self.assertFalse(list(root.parent.glob("rootfs.*")))
      self.quiet(FEX["prepare"])
      self.assertEqual(payload + b"updated", (root / library).read_bytes())
      pin.write_bytes(b"updated pin")
      self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
      self.assertEqual(b"updated pin", (root / loader).read_bytes())

    def test_scout_does_not_replace_a_working_root_if_required_setup_fails(self):
      root, library, payload = self.scout_refresh()
      previous = root.stat()

      def fail_setup(candidate):
        if (Path(candidate) / library).read_bytes() != payload:
          raise PermissionError("cannot install font rules")
        FEX["install_fonts"](candidate)

      with mock.patch.dict(G, install_fonts=fail_setup):
        self.assertIn("cannot install font rules", self.quiet(FEX["prepare"])[1])
      self.assertTrue(os.path.samestat(previous, root.stat()))
      self.assertFalse(list(root.parent.glob("rootfs.*")))
      with mock.patch.dict(G, ROOTFS_LAYOUT=G["ROOTFS_LAYOUT"] + 1, install_fonts=fail_setup):
        with self.assertRaisesRegex(PermissionError, "cannot install font rules"):
          self.quiet(FEX["prepare"])
      self.assertTrue(os.path.samestat(previous, root.stat()))
      self.assertFalse(list(root.parent.glob("rootfs.*")))

    def test_scout_full_status_file_does_not_block_a_prepared_runtime(self):
      root, library, payload = self.scout_refresh()
      status = Path(G["STATUS_FILE"])
      status.unlink()
      replace = os.replace

      def no_space(source, destination):
        if Path(destination) == status:
          raise OSError(errno.EDQUOT, "status quota")
        replace(source, destination)

      with mock.patch("os.replace", side_effect=no_space):
        fex, log = self.quiet(FEX["prepare"])
      self.assertIn("status quota", log)
      self.assertFalse(list(status.parent.glob("status.json.*.tmp")))
      self.assertEqual(str(root), fex["rootfs"])
      self.assertEqual(payload + b"updated", (root / library).read_bytes())
      self.assertNotIn("built the x86 runtime", self.quiet(FEX["prepare"])[1])
      self.assertTrue(json.loads(status.read_text())["ready"])

    def test_scout_rejected_after_copy_is_absent_on_first_build_and_upgrade(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      installed = self.steam / "steamapps/common/SteamLinuxRuntime/steam-runtime"
      manifest = self.steam / "steamapps/appmanifest_1070560.acf"
      arch = "lib/i386-linux-gnu"
      library = "libpng12.so.0"
      alias = "libpng12.so.1"
      payload = elf_with_soname(3, library)
      source = self.write(installed / arch / library, payload)
      (source.parent / alias).symlink_to(library)
      ready = '"AppState" { "installdir" "SteamLinuxRuntime" "StateFlags" "4" }'

      def invalidate(*args):
        self.assertTrue(FEX["overlay_scout"](*args))
        if upgrade:
          source.write_bytes(payload + b"changed")
          return False
        self.write(manifest, ready.replace('"4"', '"260"'))
        return True

      for upgrade in (False, True):
        with self.subTest(upgrade=upgrade), mock.patch.dict(G, ROOTFS_LAYOUT=G["ROOTFS_LAYOUT"] + int(upgrade)):
          self.write(manifest, ready)
          with mock.patch.dict(G, overlay_scout=invalidate):
            fex, _ = self.quiet(FEX["prepare"])
          root = Path(fex["rootfs"])
          self.assertFalse(os.path.lexists(root / arch / library))
          self.assertFalse(os.path.lexists(root / arch / alias))
          self.assertEqual(b"GLIBC_2.41", (root / arch / "libc.so.6").read_bytes())
          self.assertIn("scout unavailable", (root / ".droiddeck-fex").read_text())
          self.write(manifest, ready)
          self.quiet(FEX["prepare"])
          self.assertEqual(source.read_bytes(), (root / arch / alias).read_bytes())

    def test_scout_unavailable_marker_is_not_a_retained_overlay(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      scout = self.steam / "ubuntu12_32/steam-runtime"
      library = "lib/i386-linux-gnu/libpng12.so.0"
      self.write(scout / library, elf_with_soname(3, "libpng12.so.0"))
      with mock.patch.dict(G, scout_stamps=mock.Mock(side_effect=PermissionError("no stat"))):
        fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      self.assertFalse((root / library).exists())
      self.assertIn("scout unavailable", (root / ".droiddeck-fex").read_text())
      scout.rename(scout.with_name("offline"))
      self.assertNotIn("retained the previous Scout", self.quiet(FEX["prepare"])[1])

    def test_scout_child_stat_failure_preserves_the_root_and_retries_without_another_update(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      scout = self.steam / "ubuntu12_32/steam-runtime"
      library = "lib/i386-linux-gnu/libpng12.so.0"
      original = elf_with_soname(3, "libpng12.so.0")
      source = self.write(scout / library, original)
      (source.parent / "libfolder.so.1").mkdir()
      (source.parent / "libbroken.so.1").symlink_to("absent")
      fex, _ = self.quiet(FEX["prepare"])
      root = Path(fex["rootfs"])
      marker = root / ".droiddeck-fex"
      previous = marker.read_bytes()
      self.assertNotIn(b"scout incomplete", previous)
      self.write(scout / "version.txt", "refresh")
      self.write(source, original + b"new")
      inspect = os.stat

      def denied(path, *args, **options):
        if path == str(source):
          raise PermissionError("directory search denied")
        return inspect(path, *args, **options)

      with mock.patch("os.stat", side_effect=denied):
        _, said = self.quiet(FEX["prepare"])
      self.assertIn("directory search denied", said)
      self.assertEqual(previous, marker.read_bytes())
      self.assertEqual(original, (root / library).read_bytes())
      self.quiet(FEX["prepare"])
      self.assertEqual(original + b"new", (root / library).read_bytes())

    def test_scout_directory_error_is_best_effort_and_retries(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        scout = self.steam / "ubuntu12_32/steam-runtime"
        png_bytes = elf_with_soname(3, "libpng12.so.0")
        self.write(scout / "lib/i386-linux-gnu/libpng12.so.0", png_bytes)

        copy = shutil.copy2

        def failing_copy(source, target):
            if str(source).startswith(str(scout)):
                Path(target).write_bytes(b"partial")
                raise OSError("simulated read error")
            return copy(source, target)

        with mock.patch("shutil.copy2", side_effect=failing_copy):
            fex, said = self.quiet(FEX["prepare"])
        rootfs = Path(fex["rootfs"])
        self.assertIn("could not read Steam Linux Runtime 1.0 (scout) libraries", said)
        self.assertIn("scout incomplete", (rootfs / ".droiddeck-fex").read_text())
        self.assertFalse((rootfs / "lib/i386-linux-gnu/libpng12.so.0").exists())

        fex, retry = self.quiet(FEX["prepare"])
        self.assertIn("built the x86 runtime", retry)
        self.assertNotIn("scout incomplete", (rootfs / ".droiddeck-fex").read_text())
        self.assertEqual((rootfs / "lib/i386-linux-gnu/libpng12.so.0").read_bytes(), png_bytes)
        _, steady = self.quiet(FEX["prepare"])
        self.assertNotIn("built the x86 runtime", steady)

    def test_scout_truncated_section_table_identifies_the_skipped_library(self):
      source = self.write(self.tmp / "libbroken.so.1", elf_with_soname(3, "libbroken.so.1")[:-1])
      soname, diagnostic = self.quiet(FEX["elf_soname"], source)
      self.assertIsNone(soname)
      self.assertIn("truncated section table", diagnostic)
      self.assertIn(source.name, diagnostic)

    def test_scout_unreadable_library_marks_rootfs_incomplete_and_retries(self):
        self.fex_tool()
        sniper = self.runtime()
        FEX["materialize"](str(sniper))
        self.graphics(sniper)
        scout = self.steam / "ubuntu12_32/steam-runtime"
        png_bytes = elf_with_soname(3, "libpng12.so.0")
        png = self.write(scout / "lib/i386-linux-gnu/libpng12.so.0", png_bytes)
        self.write(scout / "lib/i386-linux-gnu/libmalformed.so.0", elf(62, size=56))

        real_open = open

        def denied_open(file, *args, **kwargs):
            if str(file) == str(png):
                raise PermissionError("permission denied")
            return real_open(file, *args, **kwargs)

        with mock.patch("builtins.open", side_effect=denied_open):
            fex, said = self.quiet(FEX["prepare"])
        rootfs = Path(fex["rootfs"])
        self.assertIn("could not read Steam Linux Runtime 1.0 (scout) libraries", said)
        self.assertIn("scout incomplete", (rootfs / ".droiddeck-fex").read_text())
        self.assertFalse((rootfs / "lib/i386-linux-gnu/libpng12.so.0").exists())

        fex, retry = self.quiet(FEX["prepare"])
        self.assertIn("built the x86 runtime", retry)
        self.assertNotIn("scout incomplete", (rootfs / ".droiddeck-fex").read_text())
        self.assertEqual((rootfs / "lib/i386-linux-gnu/libpng12.so.0").read_bytes(), png_bytes)
        self.assertFalse((rootfs / "lib/i386-linux-gnu/libmalformed.so.0").exists())
        _, steady = self.quiet(FEX["prepare"])
        self.assertNotIn("built the x86 runtime", steady)


class ExtractTest(FexTestCase):
    def setUp(self):
        super().setUp()
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.image = self.write(self.work / "image.AppImage", elf(62) + b"payload", 0o755)
        chdir = contextlib.chdir(self.work)
        chdir.__enter__()
        self.addCleanup(chdir.__exit__, None, None, None)

    def uruntime(self, body):
        return str(self.write(self.tmp / "uruntime", "#!/bin/sh\n" + body, 0o755))

    def test_uruntime_unpacks_an_x86_image_without_fex(self):
        tool = self.uruntime('[ "$1" = --appimage-extract ] && [ "$TARGET_APPIMAGE" = "%s" ] || exit 9\nmkdir -p AppDir && touch AppDir/AppRun\n' % self.image)
        with mock.patch.dict(G, {"URUNTIME": tool, "fex_install": lambda: None, "steam_running": lambda: False}):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual((status, said), (0, ""))
        self.assertEqual(os.readlink("squashfs-root"), "AppDir")
        self.assertTrue(Path("squashfs-root/AppRun").is_file())
        self.assertTrue((self.home / ".config/droiddeck/fex-wanted").is_file())
        self.assertFalse(json.loads((self.home / ".local/share/droiddeck-fex/status.json").read_text())["ready"])

    def test_uruntime_that_only_drops_extended_attributes_still_unpacks(self):
        tool = self.uruntime(
            "mkdir -p AppDir && touch AppDir/AppRun\n"
            "echo 'Failed to exec memfd: EACCES: Permission denied. Trying tmpfile in /tmp...' >&2\n"
            "echo 'write_xattr: could not write xattr security.selinux for file ./AppDir/.DirIcon because you are not superuser!' >&2\n"
            "echo 'Further error messages of this type are suppressed!' >&2\n"
            "exit 2\n")
        with mock.patch.dict(G, {"URUNTIME": tool, "fex_install": lambda: None, "steam_running": lambda: False}):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual(status, 0)
        self.assertIn("could not keep the image's extended attributes", said)
        self.assertTrue(Path("squashfs-root/AppRun").is_file())

    def test_an_attribute_only_failure_without_apprun_is_not_taken_as_unpacked(self):
        tool = self.uruntime(
            "mkdir -p AppDir\n"
            "echo 'write_xattr: could not write xattr security.selinux for file ./AppDir/.DirIcon because you are not superuser!' >&2\n"
            "exit 2\n")
        with mock.patch.dict(G, {"URUNTIME": tool, "fex_install": lambda: None, "steam_running": lambda: False, "prepare": lambda: None}):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertIn("uruntime could not extract it (status 2)", said)
        self.assertNotIn("could not keep the image's extended attributes", said)
        self.assertFalse(os.path.lexists("squashfs-root/AppRun"))

    def test_other_uruntime_errors_are_not_taken_as_unpacked(self):
        self.assertFalse(FEX["only_xattrs_failed"]("write_xattr: could not write xattr\nwrite_file: failed to create file x\n"))
        self.assertFalse(FEX["only_xattrs_failed"](""))
        self.assertTrue(FEX["only_xattrs_failed"]("proot error: execveat() failed\nwrite_xattr: could not write xattr\n"))

    def test_an_arm64_image_does_not_ask_for_fex(self):
        self.write(self.image, elf(183) + b"payload", 0o755)
        tool = self.uruntime("mkdir -p squashfs-root\n")
        with mock.patch.dict(G, {"URUNTIME": tool}):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual((status, said), (0, ""))
        self.assertFalse((self.home / ".config/droiddeck/fex-wanted").exists())

    def test_nothing_to_unpack_with_says_so(self):
        tool = self.uruntime("mkdir -p squashfs-root\nexit 1\n")
        with mock.patch.dict(G, {"URUNTIME": tool, "fex_install": lambda: None, "steam_running": lambda: False}), \
                mock.patch("shutil.which", return_value=None):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual(status, 1)
        self.assertIn("uruntime could not extract it (status 1)", said)
        self.assertIn("no AppImage runtime for ARM64, no FEX yet and no unsquashfs", said)
        self.assertFalse(os.path.lexists("squashfs-root"))

    def test_unsquashfs_fallback_disables_unwritable_xattrs(self):
        tool = self.uruntime("exit 1\n")
        commands = []

        def call(argv, **kwargs):
            commands.append(argv)
            if argv[0] == tool:
                return 1
            (self.work / "squashfs-root").mkdir()
            (self.work / "squashfs-root/AppRun").touch()
            return 0

        with mock.patch.dict(G, {
            "URUNTIME": tool,
            "prepare": lambda: None,
            "fex_install": lambda: None,
            "steam_running": lambda: False,
            "want_fex": lambda: None,
        }), mock.patch("shutil.which", return_value="/usr/bin/unsquashfs"), \
                mock.patch("subprocess.call", side_effect=call):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual(status, 0)
        self.assertIn("uruntime could not extract it (status 1)", said)
        self.assertEqual(commands[-1][0], "/usr/bin/unsquashfs")
        self.assertIn("-no-xattrs", commands[-1])
        self.assertTrue(Path("squashfs-root/AppRun").is_file())

    def seven_zip(self, tool, which, works=True):
        commands = []

        def call(argv, **kwargs):
            commands.append(argv)
            if argv[0] != "/usr/bin/7z" or not works:
                return 2
            (self.work / "squashfs-root").mkdir()
            (self.work / "squashfs-root/AppRun").touch()
            return 0

        with mock.patch.dict(G, {
            "URUNTIME": tool,
            "prepare": lambda: None,
            "fex_install": lambda: None,
            "steam_running": lambda: False,
            "want_fex": lambda: None,
        }), mock.patch("shutil.which", side_effect=lambda name: which.get(name)), \
                mock.patch("subprocess.call", side_effect=call):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        return status, said, commands

    def test_without_proot_the_shipped_runtime_reads_the_open_image(self):
        self.write(self.image, elf(183) + b"payload", 0o755)
        tool = self.uruntime('cmp "$TARGET_APPIMAGE" "%s" || exit 9\nmkdir -p AppDir && touch AppDir/AppRun\n' % self.image)
        with mock.patch.dict(os.environ, {"DDNATV_ROOT": str(self.tmp / "rootfs")}):
            status, said, commands = self.seven_zip(tool, {"7z": "/usr/bin/7z"})
        self.assertEqual((status, said), (0, ""))
        self.assertEqual([], commands)
        self.assertTrue(Path("squashfs-root/AppRun").is_file())

    def test_without_proot_runtime_failure_falls_back_to_7zip(self):
        self.write(self.image, elf(183) + b"payload", 0o755)
        tool = self.uruntime("exit 1\n")
        with mock.patch.dict(os.environ, {"DDNATV_ROOT": str(self.tmp / "rootfs")}):
            status, said, commands = self.seven_zip(tool, {"7z": "/usr/bin/7z"})
        self.assertEqual(status, 0)
        self.assertIn("uruntime could not extract it (status 1)", said)
        self.assertEqual("/usr/bin/7z", commands[-1][0])
        self.assertTrue(Path("squashfs-root/AppRun").is_file())

    def test_with_proot_the_shipped_runtime_is_still_tried_first(self):
        ran = self.tmp / "uruntime-ran"
        tool = self.uruntime("touch %s\nexit 1\n" % ran)
        env = {k: v for k, v in os.environ.items() if k != "DDNATV_ROOT"}
        with mock.patch.dict(os.environ, env, clear=True):
            status, said, commands = self.seven_zip(tool, {"7z": "/usr/bin/7z"})
        self.assertEqual(status, 0)
        self.assertTrue(ran.exists())
        self.assertIn("uruntime could not extract it (status 1)", said)
        self.assertEqual("/usr/bin/7z", commands[-1][0])

    def test_unsquashfs_is_preferred_over_7zip(self):
        tool = self.uruntime("exit 1\n")
        status, said, commands = self.seven_zip(tool, {"unsquashfs": "/usr/bin/unsquashfs", "7z": "/usr/bin/7z"})
        self.assertEqual(status, 0)
        self.assertIn("unsquashfs could not extract it (status 2)", said)
        self.assertEqual(["/usr/bin/unsquashfs", "/usr/bin/7z"], [c[0] for c in commands])

    def test_a_7zip_failure_leaves_nothing_unpacked(self):
        tool = self.uruntime("exit 1\n")
        status, said, _ = self.seven_zip(tool, {"7z": "/usr/bin/7z"}, works=False)
        self.assertEqual(status, 1)
        self.assertIn("7-Zip could not extract it (status 2)", said)
        self.assertNotIn("no unsquashfs", said)
        self.assertFalse(os.path.lexists("squashfs-root"))

    def runtime_elf(self):
        head = bytearray(elf(183))
        struct.pack_into("<Q", head, 0x28, len(head))
        return bytes(head)

    def dwarfs(self, body):
        self.write(self.image, self.runtime_elf() + b"DWARFS\x02\x05payload", 0o755)
        self.ran = self.tmp / "dwarfsextract-ran"
        return str(self.write(self.tmp / "dwarfsextract", "#!/bin/sh\ntouch %s\n%s" % (self.ran, body), 0o755))

    def test_a_dwarfs_image_the_runtime_cannot_unpack_is_read_through_its_open_descriptor(self):
        reader = self.dwarfs(
            '[ "$1 $3 $4 $5" = "--input --image-offset=64 --output squashfs-root" ] || exit 9\n'
            'case $2 in /proc/self/fd/*) ;; *) exit 8 ;; esac\n'
            'cmp -s "$2" "%s" || exit 7\ntouch squashfs-root/AppRun\n' % self.image)
        tool = self.uruntime("echo 'Failed to execute dwarfsextract: EACCES: Permission denied' >&2\nexit 1\n")
        with mock.patch.dict(os.environ, {"DDNATV_ROOT": str(self.tmp / "rootfs")}), \
                mock.patch.dict(G, {"URUNTIME": tool, "DWARFSEXTRACT": reader}), \
                mock.patch("shutil.which", return_value=None):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual(status, 0)
        self.assertIn("uruntime could not extract it (status 1)", said)
        self.assertNotIn("dwarfsextract could not", said)
        self.assertTrue(Path("squashfs-root/AppRun").is_file())
        self.assertFalse((self.home / ".config/droiddeck/fex-wanted").exists())

    def test_a_dwarfs_image_the_runtime_unpacks_never_runs_dwarfsextract(self):
        reader = self.dwarfs("touch squashfs-root/AppRun\n")
        tool = self.uruntime("mkdir -p AppDir && touch AppDir/AppRun\n")
        with mock.patch.dict(G, {"URUNTIME": tool, "DWARFSEXTRACT": reader}):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual((status, said), (0, ""))
        self.assertFalse(self.ran.exists())

    def test_a_dwarfsextract_failure_leaves_nothing_unpacked(self):
        reader = self.dwarfs("mkdir -p squashfs-root/usr\nexit 3\n")
        tool = self.uruntime("exit 1\n")
        with mock.patch.dict(G, {"URUNTIME": tool, "DWARFSEXTRACT": reader}), \
                mock.patch("shutil.which", return_value=None):
            status, said = self.quiet(FEX["extract"], "image.AppImage")
        self.assertEqual(status, 1)
        self.assertTrue(self.ran.exists())
        self.assertIn("dwarfsextract could not extract it (status 3)", said)
        self.assertFalse(os.path.lexists("squashfs-root"))

    def test_a_squashfs_image_still_goes_to_unsquashfs(self):
        reader = self.dwarfs("exit 0\n")
        self.write(self.image, self.runtime_elf() + b"hsqs" + b"payload", 0o755)
        tool = self.uruntime("exit 1\n")
        with mock.patch.dict(G, {"DWARFSEXTRACT": reader}):
            status, said, commands = self.seven_zip(tool, {"unsquashfs": "/usr/bin/unsquashfs", "7z": "/usr/bin/7z"})
        self.assertEqual(status, 0)
        self.assertNotIn("dwarfsextract", said)
        self.assertEqual(["/usr/bin/unsquashfs", "/usr/bin/7z"], [c[0] for c in commands])


class LaunchTest(FexTestCase):
    def test_the_guest_environment(self):
        arm = self.write(self.tmp / "arm.so", elf(183))
        x86 = self.write(self.tmp / "x86.so", elf(62))
        env = {"LD_PRELOAD": "%s:%s %s libMelonLoader.Bootstrap.so" % (arm, x86, self.tmp / "gone.so"),
               "LD_LIBRARY_PATH": "/steam/steamrtarm64:/usr/lib/aarch64-linux-gnu:/game/lib:/steam/linuxarm64",
               "FEX_ROOTFS": "/usr/share/guestos/fex-mesa", "FEX_TSOENABLED": "1"}
        guest = FEX["guest_environment"]({"portable": True}, env)
        self.assertEqual((guest["LD_PRELOAD"], guest["LD_LIBRARY_PATH"], guest["FEX_PORTABLE"]),
                         ("%s:libMelonLoader.Bootstrap.so" % x86, "/game/lib", "1"))
        self.assertNotIn("FEX_ROOTFS", guest)
        self.assertEqual(guest["FEX_TSOENABLED"], "1")
        self.assertTrue(guest["FEX_APP_CONFIG_LOCATION"].endswith("/config/"))
        self.assertEqual((guest["FEX_SILENTLOG"], guest["FEX_OUTPUTLOG"]), ("0", "stderr"))
        self.assertEqual(guest["GC_DISABLE_INCREMENTAL"], "1")
        self.assertEqual(guest["DOTNET_INTERNAL_ThreadSuspendInjection"], "0")
        self.assertEqual(guest["COMPlus_INTERNAL_ThreadSuspendInjection"], "0")
        legacy = FEX["guest_environment"]({"portable": False}, {"COMPlus_INTERNAL_ThreadSuspendInjection": "1"})
        self.assertEqual(legacy["COMPlus_INTERNAL_ThreadSuspendInjection"], "1")
        self.assertNotIn("DOTNET_INTERNAL_ThreadSuspendInjection", legacy)
        blank = FEX["guest_environment"]({"portable": False}, {"COMPlus_INTERNAL_ThreadSuspendInjection": "",
                                                               "DOTNET_INTERNAL_ThreadSuspendInjection": ""})
        self.assertEqual(blank["DOTNET_INTERNAL_ThreadSuspendInjection"], "0")
        self.assertEqual(blank["COMPlus_INTERNAL_ThreadSuspendInjection"], "0")
        guest = FEX["guest_environment"]({"portable": False}, {"LD_PRELOAD": str(arm), "FEX_PORTABLE": "1", "FEX_OUTPUTLOG": "/tmp/fex.log",
                                                               "GC_DISABLE_INCREMENTAL": "0", "DOTNET_INTERNAL_ThreadSuspendInjection": "1"})
        self.assertEqual((guest["FEX_OUTPUTLOG"], guest["GC_DISABLE_INCREMENTAL"]), ("/tmp/fex.log", "0"))
        self.assertEqual(guest["DOTNET_INTERNAL_ThreadSuspendInjection"], "1")
        self.assertEqual(guest["COMPlus_INTERNAL_ThreadSuspendInjection"], "1")
        self.assertNotIn("LD_PRELOAD", guest)
        self.assertNotIn("FEX_PORTABLE", guest)

    def test_the_server_socket_stays_under_the_runtime_directory(self):
        runtime = self.tmp / "run"
        runtime.mkdir()
        guest = FEX["guest_environment"]({"portable": True}, {"XDG_RUNTIME_DIR": str(runtime)})
        self.assertEqual(guest["FEX_APP_DATA_LOCATION"], str(runtime / "fex") + "/")
        self.assertTrue((runtime / "fex").is_dir())
        guest = FEX["guest_environment"]({"portable": True}, {"XDG_RUNTIME_DIR": str(self.tmp / "missing")})
        self.assertEqual(guest["FEX_APP_DATA_LOCATION"], G["DATA_DIR"] + "/")

    def test_the_runtime_and_thunks_are_passed_to_fex(self):
        fex = {"portable": True, "rootfs": "/rt/files", "host_thunks": "/h", "guest_thunks": "/g", "thunks_db": "/db"}
        guest = FEX["guest_environment"](fex, {})
        self.assertEqual((guest["FEX_ROOTFS"], guest["FEX_THUNKHOSTLIBS"], guest["FEX_THUNKGUESTLIBS"]), ("/rt/files", "/h", "/g"))
        self.assertTrue(guest["FEX_THUNKCONFIG"].endswith("/config/ThunksConfig.json"))
        guest = FEX["guest_environment"](dict(fex, host_thunks=None), {})
        self.assertEqual(guest["FEX_ROOTFS"], "/rt/files")
        self.assertNotIn("FEX_THUNKCONFIG", guest)
        FEX["write_config"](fex, "/rt/files")
        thunks = json.loads((self.home / ".local/share/droiddeck-fex/config/ThunksConfig.json").read_text())
        self.assertEqual(thunks, {"ThunksDB": {"GL": 1, "Vulkan": 1}})

    def test_wayland_and_egl_thunks_turn_on_only_when_the_build_ships_all_of_them(self):
        guest = self.tmp / "guest-thunks"
        guest.mkdir()
        fex = {"host_thunks": "/h", "guest_thunks": str(guest), "thunks_db": "/db"}
        thunks_file = self.home / ".local/share/droiddeck-fex/config/ThunksConfig.json"
        for name in ("libwayland-client-guest.so", "libEGL-guest.so"):
            (guest / name).write_bytes(b"")
        FEX["write_config"](fex, "/root")
        self.assertEqual({"GL": 1, "Vulkan": 1}, json.loads(thunks_file.read_text())["ThunksDB"])
        (guest / "libwayland-egl-guest.so").write_bytes(b"")
        FEX["write_config"](fex, "/root")
        expected = {"GL": 1, "Vulkan": 1, "WaylandClient": 1, "EGL": 1, "WaylandEGL": 1}
        self.assertEqual(expected, json.loads(thunks_file.read_text())["ThunksDB"])
        config = json.loads((self.home / ".local/share/droiddeck-fex/config/Config.json").read_text())
        self.assertEqual(expected, config["ThunksDB"])

    def test_host_libc_tunables_stay_on_the_host(self):
        guest = FEX["guest_environment"]({"portable": True}, {"GLIBC_TUNABLES": "glibc.pthread.rseq=0"})
        self.assertNotIn("GLIBC_TUNABLES", guest)

    def test_host_iconv_modules_stay_on_the_host(self):
        guest = FEX["guest_environment"]({"portable": True}, {"GCONV_PATH": "/r/usr/lib/aarch64-linux-gnu/gconv"})
        self.assertEqual(guest["GCONV_PATH"], "")
        own = FEX["guest_environment"]({"portable": True}, {"GCONV_PATH": "/opt/gconv"})
        self.assertEqual(own["GCONV_PATH"], "/opt/gconv")

    def test_ld_library_path_preserves_spaces(self):
        guest = FEX["guest_environment"](
            {"portable": True},
            {"LD_LIBRARY_PATH": "/games/Left 4 Dead 2/bin:/usr/lib/aarch64-linux-gnu:/opt/my libs"},
        )
        self.assertEqual(guest["LD_LIBRARY_PATH"], "/games/Left 4 Dead 2/bin:/opt/my libs")
        tool = self.fex_tool()
        self.runtime()
        self.write(tool / "usr/share/fex-emu/GuestThunks/libvulkan-guest.so",
                   elf(62) + b"\0libc.so.6\0GLIBC_2.2.5\0")
        self.write(self.tmp / "preloads/x86_64/libvulkan-thunk.so", elf(62) + b"\0libc.so.6\0GLIBC_2.2.5\0")
        run = self.write(self.tmp / "My Game/game.x86_64", elf(62), 0o755)
        self.write(self.tmp / "My Game/libc.so.6", elf(62) + b"\0GLIBC_2.2.5\0")
        with mock.patch("os.execve") as emulated:
            self.quiet(FEX["launch"], [str(run)], {"LD_LIBRARY_PATH": "/games/Left 4 Dead 2/bin:/opt/lib"}, "auto")
        self.assertEqual(emulated.call_args[0][2]["LD_LIBRARY_PATH"],
                         "/usr/lib/x86_64-linux-gnu/droiddeck/vulkan:/games/Left 4 Dead 2/bin:/opt/lib")

    def test_proton_runs_in_the_runtime_its_manifest_requires(self):
        self.fex_tool()
        self.runtime()
        platform = self.steamrt4()
        proton = self.proton("4183110")
        with mock.patch("os.execve") as emulated:
            self.quiet(FEX["launch"], [str(proton), "waitforexitandrun", "game.exe"], {}, "on")
        self.assertEqual(emulated.call_args[0][2]["FEX_ROOTFS"], str(platform / "files"))
        self.assertEqual(FEX["required_runtime"](str(self.proton("1391110"))), "1628350")

    def test_an_adopted_proton_keeps_the_runtime_of_its_original_manifest(self):
        proton = self.proton("4183110")
        folder = proton.parent
        os.rename(folder / "toolmanifest.vdf", folder / "toolmanifest.vdf.droiddeck-orig")
        self.write(folder / "toolmanifest.vdf", '"manifest"\n{\n  "commandline" "/droiddeck-proton-wrap %verb%"\n}\n')
        self.assertEqual(FEX["required_runtime"](str(proton)), "4183110")
        os.unlink(folder / "toolmanifest.vdf.droiddeck-orig")
        self.assertEqual(FEX["required_runtime"](str(proton)), "1628350")

    def test_proton_action_keeps_the_prefix_and_runs_under_fex(self):
        self.fex_tool()
        self.runtime()
        proton = self.proton("1628350")
        prefix = str(self.tmp / "compatdata" / "730")
        env = {"STEAM_COMPAT_DATA_PATH": prefix}
        with mock.patch.dict(os.environ, env, clear=False), mock.patch("os.execve") as emulated:
            self.quiet(FEX["main"], ["proton", str(proton), "waitforexitandrun", "game.exe"])
        command, guest = emulated.call_args[0][1], emulated.call_args[0][2]
        self.assertEqual(command[1:], [str(proton), "waitforexitandrun", "game.exe"])
        self.assertEqual(guest["STEAM_COMPAT_DATA_PATH"], prefix)
        self.assertNotEqual(FEX["guest_environment"]({"portable": True}, env)["STEAM_COMPAT_DATA_PATH"], prefix)
        self.assertEqual(FEX["main"](["proton", str(proton)]), 2)

    def test_native_programs_run_directly(self):
        program = self.write(self.tmp / "native", elf(183), 0o755)
        with mock.patch("os.execvpe") as native, mock.patch("os.execve") as emulated:
            FEX["launch"]([str(program), "--flag"], {"PATH": "/usr/bin"}, "auto")
        native.assert_called_once_with(str(program), [str(program), "--flag"], {"PATH": "/usr/bin"})
        emulated.assert_not_called()

    def test_x86_programs_run_under_fex(self):
        tool = self.fex_tool()
        self.runtime()
        program = self.write(self.tmp / "game.x86_64", elf(62), 0o755)
        with mock.patch("os.execvpe") as native, mock.patch("os.execve") as emulated:
            self.quiet(FEX["launch"], [str(program), "-w"], {"PATH": "/usr/bin"}, "auto")
        native.assert_not_called()
        binary, argv, env = emulated.call_args[0]
        self.assertEqual((binary, argv), (str(tool / "usr/bin/FEX"), [str(tool / "usr/bin/FEX"), str(program), "-w"]))
        self.assertEqual(env["FEX_PORTABLE"], "1")
        self.assertNotIn("LD_PRELOAD", env)
        self.assertEqual(env["FEX_ROOTFS"], str(self.steam / "steamapps/common/SteamLinuxRuntime_sniper/sniper_platform_3.0.20260805.254768/files"))
        for arch in ("x86_64", "i386"):
            self.write(self.tmp / "preloads" / arch / "libfaultreport.so", elf(62 if arch == "x86_64" else 3))
        x86 = self.write(self.tmp / "x86.so", elf(62))
        with mock.patch("os.execve") as emulated:
            self.quiet(FEX["launch"], [str(program)], {"LD_PRELOAD": str(x86)}, "auto")
        self.assertEqual(emulated.call_args[0][2]["LD_PRELOAD"], str(x86))
        old = self.write(self.tmp / "game.i386", elf(3), 0o755)
        with mock.patch("os.execve") as emulated:
            self.quiet(FEX["launch"], [str(old)], {}, "auto")
        self.assertNotIn("LD_PRELOAD", emulated.call_args[0][2])
        with mock.patch("os.execvpe") as native, mock.patch("os.execve") as emulated:
            self.quiet(FEX["launch"], [str(program)], {}, "off")
        native.assert_called_once()
        emulated.assert_not_called()

    def test_scout_refresh_cannot_move_the_root_during_vulkan_version_checks(self):
      self.fex_tool()
      sniper = self.runtime()
      FEX["materialize"](str(sniper))
      self.graphics(sniper)
      fex, _ = self.quiet(FEX["prepare"])
      self.write(Path(fex["guest_thunks"]) / G["VULKAN_THUNK"], b"GLIBC_2.34 GLIBCXX_3.4.33")
      folder = self.tmp / "game"
      folder.mkdir()
      checked = []

      def versions(path):
        if Path(fex["rootfs"]) in Path(path).parents:
          with open(Path(G["STATE"]) / "lock") as writer, self.assertRaises(BlockingIOError):
            fcntl.flock(writer, fcntl.LOCK_EX | fcntl.LOCK_NB)
          checked.append(Path(path).name)
        return FEX["version_names"](path)

      with mock.patch.dict(G, version_names=versions):
        self.assertTrue(FEX["vulkan_thunk_loads"](fex, str(folder)))
      self.assertEqual(["libc.so.6", "libstdc++.so.6"], checked)
      with open(Path(G["STATE"]) / "lock") as writer:
        fcntl.flock(writer, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def test_programs_that_bring_a_new_enough_runtime_get_the_vulkan_thunk(self):
        tool = self.fex_tool()
        self.runtime()
        self.write(tool / "usr/share/fex-emu/GuestThunks/libvulkan-guest.so",
                   elf(62) + b"\0libstdc++.so.6\0GLIBCXX_3.4\0GLIBCXX_3.4.29\0libc.so.6\0GLIBC_2.2.5\0GLIBC_2.34\0")
        pin = self.write(self.tmp / "preloads/x86_64/libvulkan-thunk.so", elf(62) + b"\0libc.so.6\0GLIBC_2.2.5\0")
        pinned = "/usr/lib/x86_64-linux-gnu/droiddeck/vulkan"

        def app(name, glibc=b"GLIBC_2.34\0GLIBC_2.44", glibcxx=b"GLIBCXX_3.4.29\0GLIBCXX_3.4.36", bundled=True):
            run = self.write(self.tmp / name / "AppRun", elf(62), 0o755)
            if bundled:
                self.write(self.tmp / name / "shared/lib/libc.so.6", elf(62) + b"\0GLIBC_2.2.5\0" + glibc + b"\0")
                self.write(self.tmp / name / "shared/lib/libstdc++.so.6",
                           elf(62) + b"\0GLIBCXX_3.4\0" + glibcxx + b"\0GLIBC_2.34\0")
            return run

        def started(program, env=None, decide=None):
            with mock.patch("os.execve") as emulated:
                _, said = self.quiet(FEX["launch"], [str(program)], dict(env or {}), "on", decide)
            return emulated.call_args[0][2], said

        def search(env):
            return env.get("LD_LIBRARY_PATH", "").split(":")[0]

        env, said = started(app("new"))
        self.assertEqual(search(env), pinned)
        self.assertNotIn("LD_AUDIT", env)
        self.assertNotIn("LD_BIND_NOW", env)
        self.assertIn("thunks on, its own Vulkan loader too", said)
        env, _ = started(app("kept"), {"LD_LIBRARY_PATH": "/game/lib"})
        self.assertEqual(env["LD_LIBRARY_PATH"], pinned + ":/game/lib")
        env, _ = started(self.write(self.tmp / "elsewhere/run.sh", "#!/bin/sh\n", 0o755), decide=str(self.tmp / "new"))
        self.assertEqual(search(env), pinned)
        env, said = started(app("old-cxx", glibcxx=b"GLIBCXX_3.4.28"))
        self.assertNotEqual(search(env), pinned)
        self.assertIn("thunks on)", said)
        self.assertNotEqual(search(started(app("old-libc", glibc=b"GLIBC_2.31"))[0]), pinned)
        self.assertNotEqual(search(started(app("runtime-only", bundled=False))[0]), pinned)
        i386 = self.write(self.tmp / "new/game.i386", elf(3), 0o755)
        self.assertNotEqual(search(started(i386)[0]), pinned)
        self.write(pin, elf(62) + b"\0libc.so.6\0GLIBC_2.45\0")
        self.assertNotEqual(search(started(app("new"))[0]), pinned)
        pin.unlink()
        self.assertNotEqual(search(started(app("no-pin"))[0]), pinned)
        self.write(pin, elf(62))
        (tool / "usr/share/fex-emu/GuestThunks/libvulkan-guest.so").unlink()
        self.assertNotEqual(search(started(app("no-thunk"))[0]), pinned)

    def test_steam_verbs(self):
        with mock.patch.dict(G, {"launch": mock.Mock(return_value=0)}):
            self.assertEqual(FEX["main"](["steam", "getcompatpath", "/x"]), 0)
            G["launch"].assert_not_called()
            FEX["main"](["steam", "waitforexitandrun", "/game/run.sh", "-a"])
            command, env, mode = G["launch"].call_args[0]
            self.assertEqual((command, mode), (["/game/run.sh", "-a"], "auto"))

    def test_steam_games_get_their_settings_and_linux_unity_keeps_tso(self):
        config = self.home / ".config/droiddeck/game-environment.json"
        unity = self.write(self.tmp / "Megabonk/Megabonk.x86_64", elf(62), 0o755)
        self.write(self.tmp / "Megabonk/UnityPlayer.so", elf(62))
        self.write(self.tmp / "Megabonk/GameAssembly.so", elf(62))
        other = self.write(self.tmp / "Other/game.x86_64", elf(62), 0o755)
        self.write(config, json.dumps({"version": 1, "shared": {"FEX_TSOENABLED": "0", "FEX_MULTIBLOCK": "1"},
                                       "games": {"20": {"FEX_TSOENABLED": "0"}}}))

        def started(program, app):
            with mock.patch.dict(G, {"launch": mock.Mock(return_value=0), "GAME_ENVIRONMENT": str(config)}), \
                    mock.patch.dict(os.environ, {"SteamAppId": app}, clear=True):
                _, said = self.quiet(FEX["main"], ["steam", "waitforexitandrun", str(program), "-arg"])
                command, env, _ = G["launch"].call_args[0]
            self.assertEqual(command, [str(program), "-arg"])
            return env.get("FEX_TSOENABLED"), env.get("FEX_MULTIBLOCK"), said

        tso, multiblock, said = started(unity, "10")
        self.assertEqual((tso, multiblock), ("1", "1"))
        self.assertIn("Unity: FEX with TSO", said)
        self.assertEqual(started(other, "10")[:2], ("0", "1"))
        self.assertEqual(started(unity, "20")[:2], ("0", "1"))
        config.unlink()
        self.assertEqual(started(unity, "10")[:2], ("1", None))
        self.assertEqual(started(other, "10")[:2], (None, None))

    def test_x86_64_proton_launches_keep_the_game_debug_and_graphics_logs(self):
        config = self.home / ".config/droiddeck/game-environment.json"
        session = self.tmp / "session"
        session.mkdir()
        proton = str(self.tmp / "Proton x86-64/proton")

        def started(verb, debug, extra=None):
            self.write(config, json.dumps({"version": 1, "gameDebugLogs": debug,
                                           "games": {"976730": {"DXVK_HUD": "fps"}}}))
            env = {"SteamAppId": "976730", "SteamGameId": "976730", "DD_DEBUG_DIR": str(session), **(extra or {})}
            with mock.patch.dict(G, {"launch": mock.Mock(return_value=0), "GAME_ENVIRONMENT": str(config)}), \
                    mock.patch.dict(os.environ, env, clear=True), mock.patch("subprocess.Popen") as capped:
                _, said = self.quiet(FEX["main"], ["proton", proton, verb, "C:/game/game.exe"])
                command, guest, mode = G["launch"].call_args[0]
            self.assertEqual((command, mode), ([proton, verb, "C:/game/game.exe"], "on"))
            return guest, said, capped

        guest, said, capped = started("waitforexitandrun", True)
        self.assertEqual((guest["PROTON_LOG"], guest["PROTON_LOG_DIR"]), ("1", str(session)))
        self.assertIn("+seh", guest["WINEDEBUG"])
        self.assertEqual(guest["DXVK_HUD"], "fps")
        self.assertIn("game debug logs enabled for this launch", said)
        self.assertIn(str(session / "steam-976730.log"), capped.call_args[0][0])

        guest, said, _ = started("waitforexitandrun", False, {"DD_GAME_LOGS": "1"})
        folder = Path(guest["PROTON_LOG_DIR"])
        self.assertEqual((guest["PROTON_LOG"], folder.parent), ("1", session / "games"))
        self.assertTrue(folder.name.endswith("-976730"))
        self.assertNotIn("game debug logs enabled", said)

        guest, _, capped = started("waitforexitandrun", False)
        self.assertNotIn("PROTON_LOG", guest)
        self.assertEqual(guest["DXVK_HUD"], "fps")
        capped.assert_not_called()

        guest, _, capped = started("run", True)
        self.assertNotIn("PROTON_LOG", guest)
        capped.assert_not_called()

        guest, _, _ = started("waitforexitandrun", True, {"PROTON_LOG": "1", "PROTON_LOG_DIR": "/mine"})
        self.assertEqual(guest["PROTON_LOG_DIR"], str(session))


class AppInfoTest(unittest.TestCase):
    COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))

    @staticmethod
    def appinfo(apps, magic=0x07564429):
        strings = []

        def key(name):
            if magic != 0x07564429:
                return name.encode() + b"\0"
            if name not in strings:
                strings.append(name)
            return struct.pack("<I", strings.index(name))

        def section(items):
            out = b""
            for name, value in items.items():
                if isinstance(value, dict):
                    out += b"\x00" + key(name) + section(value)
                else:
                    out += b"\x01" + key(name) + value.encode() + b"\0"
            return out + b"\x08"

        body = b""
        records = apps.items() if isinstance(apps, dict) else apps
        for app, entry in records:
            if isinstance(entry, dict):
                data = section({"appinfo": dict(entry, appid=str(app))})
            else:
                oslist, osarch, kind = entry
                data = section({"appinfo": {"appid": str(app), "common": {"type": kind, "oslist": oslist, "osarch": osarch}}})
            header = struct.pack("<IIQ", 2, 0, 0) + b"\0" * 20 + struct.pack("<I", 1) + (b"\0" * 20 if magic >= 0x07564428 else b"")
            body += struct.pack("<II", app, len(header) + len(data)) + header + data
        body += struct.pack("<I", 0)
        if magic != 0x07564429:
            return struct.pack("<II", magic, 1) + body
        table_at = 16 + len(body)
        table = struct.pack("<I", len(strings)) + b"".join(s.encode() + b"\0" for s in strings)
        return struct.pack("<IIq", magic, 1, table_at) + body + table

    def test_linux_only_titles_are_sent_to_fex_and_dual_platform_is_deferred(self):
        for magic in (0x07564427, 0x07564428, 0x07564429):
            with tempfile.TemporaryDirectory() as tmp:
                steam = Path(tmp)
                (steam / "appcache").mkdir()
                (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({
                    10: ("windows", "", "Game"), 20: ("linux", "64", "Game"), 30: ("windows,linux,macos", "", "game"),
                    40: ("linux", "arm64", "game"), 41: ("windows,linux", "aarch64", "game"),
                    50: ("linux", "", "Demo"), 70: ("linux", "", "Tool"), 80: ("linux", "", "config"),
                    90: ("linux", "", ""),
                }, magic))
                self.COMPAT["APPINFO_CACHE"].clear()
                targets = self.COMPAT["native_targets"](str(steam), ["10", "20", "30", "40", "41", "50", "70", "80", "90", "1628350", "60"])
                self.assertEqual(targets, {
                    "20": "droiddeck-fex", "30": self.COMPAT["NATIVE_CHOICE"],
                    "40": None, "41": None, "50": "droiddeck-fex",
                }, hex(magic))

    @staticmethod
    def manifest(steam, app, flags="4"):
        (steam / "steamapps").mkdir(exist_ok=True)
        (steam / ("steamapps/appmanifest_%s.acf" % app)).write_text('"AppState" { "appid" "%s" "StateFlags" "%s" }' % (app, flags))

    def test_dual_platform_titles_keep_the_proton_default_unless_the_user_picks_fex(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            (steam / "appcache").mkdir(parents=True)
            (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({
                10: ("windows,linux", "", "game"), 20: ("windows,linux", "", "game"), 30: ("windows,linux", "", "game"),
                40: ("linux", "", "game"),
            }))
            self.COMPAT["APPINFO_CACHE"].clear()
            for app in ("3127680", "1628350", "4183110"):
                self.manifest(steam, app)
            tool, fex = self.COMPAT["TOOL"], self.COMPAT["FEX_TOOL"]
            state = Path(tmp) / "state"
            state.mkdir()
            (state / "state.json").write_text(json.dumps({"auto": {"20": fex}}))
            catalog = [{"name": tool, "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": True}]
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                              '"0" { "name" "%s" "config" "" "priority" "75" } '
                              '"20" { "name" "%s" "config" "" "priority" "250" } '
                              '"30" { "name" "%s" "config" "" "priority" "250" } } } } } }' % (tool, fex, fex))
            self.COMPAT["register_default"](str(config), ["10", "20", "30", "40"], catalog=catalog, directory=str(state))
            self.assertEqual(self.COMPAT["read_config_mapping"](str(config)),
                             {"0": tool, "10": tool, "20": tool, "30": fex, "40": fex})

    def test_a_native_choice_runs_its_x86_linux_build_through_fex(self):
        def dual(installdir, linux, generic=False):
            entry = {"executable": linux} if generic else {"executable": linux, "config": {"oslist": "linux"}}
            return {"common": {"type": "game", "oslist": "windows,linux"},
                    "config": {"installdir": installdir, "launch": {
                        "0": {"executable": "game.exe", "config": {"oslist": "windows"}}, "1": entry}}}
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            (steam / "appcache").mkdir(parents=True)
            (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({
                30: dual("X86", "game.x86_64"), 31: dual("Arm", "bin/game"), 32: dual("Script", "Start"),
                33: dual("Fresh", "game.x86_64"), 34: dual("Missing", "game.x86_64"),
                35: dual("Generic", "game.x86_64", generic=True),
            }))
            self.COMPAT["APPINFO_CACHE"].clear()
            common = steam / "steamapps/common"
            for folder, name, data in (("X86", "game.x86_64", elf(62)), ("Arm", "bin/game", elf(183)),
                                       ("Script", "Start", b"#!/bin/sh\n"), ("Script", "lib/libgame.so", elf(62)),
                                       ("Fresh", "game.x86_64", elf(62)), ("Generic", "game.x86_64", elf(62))):
                (common / folder / name).parent.mkdir(parents=True, exist_ok=True)
                (common / folder / name).write_bytes(data)
            for app in ("30", "31", "32", "33", "34", "35"):
                self.manifest(steam, app)
            tool, fex = self.COMPAT["TOOL"], self.COMPAT["FEX_TOOL"]
            state = Path(tmp) / "state"
            state.mkdir()
            (state / "state.json").write_text(json.dumps({"native_choices": ["30", "31", "32", "34", "35"]}))
            catalog = [{"name": tool, "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": True}]
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                              '"0" { "name" "%s" "config" "" "priority" "75" } } } } } }' % tool)
            for _ in range(2):
                self.COMPAT["register_default"](str(config), ["30", "31", "32", "33", "34", "35"], catalog=catalog, directory=str(state))
                self.assertEqual(self.COMPAT["read_config_mapping"](str(config)),
                                 {"0": tool, "30": fex, "32": fex, "33": tool, "35": fex})
                self.assertEqual(json.loads((state / "state.json").read_text())["native_choices"], ["30", "31", "32", "34", "35"])

    def linux_shortcut_mapping(self, **options):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            (steam / "appcache").mkdir(parents=True)
            (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({}))
            self.COMPAT["APPINFO_CACHE"].clear()
            tool = self.COMPAT["TOOL"]
            state = Path(tmp) / "state"
            state.mkdir()
            catalog = [{"name": tool, "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": True}]
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                              '"0" { "name" "%s" "config" "" "priority" "75" } } } } } }' % tool)
            self.COMPAT["register_default"](str(config), ["3141378902", "2147483650", "2147483651"], catalog=catalog, directory=str(state), **options)
            return self.COMPAT["read_config_mapping"](str(config)), tool

    def test_a_linux_shortcut_goes_to_fex_and_the_other_shortcuts_keep_the_default(self):
        mapping, tool = self.linux_shortcut_mapping(linux=["3141378902"], owned=["3141378902", "2147483650", "2147483651"])
        self.assertEqual(mapping.get("3141378902"), "droiddeck-fex")
        self.assertEqual(mapping.get("2147483650", tool), tool)
        self.assertEqual(mapping.get("2147483651", tool), tool)

    def test_a_macos_shortcut_goes_to_machlator_and_the_other_shortcuts_keep_the_default(self):
        mapping, tool = self.linux_shortcut_mapping(linux=[], mac=["3141378902"], owned=["3141378902", "2147483650", "2147483651"])
        self.assertEqual(mapping.get("3141378902"), "machlator")
        self.assertEqual(mapping.get("2147483650", tool), tool)

    def test_a_linux_shortcut_goes_to_the_given_linux_tool_in_the_x64_client(self):
        mapping, tool = self.linux_shortcut_mapping(linux=["3141378902"], linux_tool="droiddeck-direct")
        self.assertEqual(mapping.get("3141378902"), "droiddeck-direct")
        self.assertEqual(mapping.get("2147483650", tool), tool)

    def test_a_shortcut_no_longer_linux_returns_to_the_default(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            (steam / "appcache").mkdir(parents=True)
            (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({}))
            self.COMPAT["APPINFO_CACHE"].clear()
            tool = self.COMPAT["TOOL"]
            state = Path(tmp) / "state"
            state.mkdir()
            catalog = [{"name": tool, "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": True}]
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                              '"0" { "name" "%s" "config" "" "priority" "75" } '
                              '"3141378902" { "name" "droiddeck-fex" "config" "" "priority" "250" } } } } } }' % tool)
            apps = ["3141378902", "2147483650"]
            self.COMPAT["register_default"](str(config), apps, catalog=catalog, directory=str(state), owned=apps, linux=["3141378902"])
            self.assertEqual(self.COMPAT["read_config_mapping"](str(config)).get("3141378902"), "droiddeck-fex")
            self.COMPAT["register_default"](str(config), apps, catalog=catalog, directory=str(state), owned=apps, linux=[])
            self.assertEqual(self.COMPAT["read_config_mapping"](str(config)).get("3141378902"), tool)

    def test_without_the_linux_list_nothing_changes(self):
        mapping, tool = self.linux_shortcut_mapping()
        self.assertEqual(mapping.get("3141378902", tool), tool)

    def test_tools_are_fetched_until_fully_installed_and_up_to_date(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp)
            (steam / "steamapps").mkdir()
            downloads = self.COMPAT["tool_downloads"]
            self.assertEqual(downloads(str(steam)), [
                ("4427310", "install"), ("3127680", "install"), ("1628350", "install"), ("4183110", "install")])
            self.manifest(steam, "4427310", flags="6")
            self.manifest(steam, "3127680", flags="1026")
            self.manifest(steam, "1628350", flags="4")
            (steam / "steamapps/appmanifest_4183110.acf").write_text('"AppState" { "appid" "4183110" }')
            self.assertEqual(downloads(str(steam)), [("4427310", "update"), ("3127680", "update"), ("4183110", "update")])
            for app in ("4427310", "3127680", "4183110"):
                self.manifest(steam, app)
            self.assertEqual(downloads(str(steam)), [])

    def test_valve_proton_on_demand_waits_for_a_title_that_uses_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp)
            for app in ("3127680", "1628350", "4183110"):
                self.manifest(steam, app)
            downloads, needed, tool = self.COMPAT["tool_downloads"], self.COMPAT["valve_proton_needed"], self.COMPAT["TOOL"]
            own = steam / "compatibilitytools.d/DroidDeck-Proton 11-14.1"
            with mock.patch.dict(os.environ, {"DD_VALVE_PROTON": "0"}):
                self.assertEqual(downloads(str(steam)), [("4427310", "install")])
                ge = steam / "compatibilitytools.d/GE-Proton10-25"
                ge.mkdir(parents=True)
                (ge / "droiddeck-proton-wrap").write_text("")
                (ge / "compatibilitytool.vdf").write_text(
                    '"compatibilitytools" { "compat_tools" { "GE-Proton10-25" { "install_path" "." } } }')
                self.assertEqual(downloads(str(steam)), [("4427310", "install")])
                own.mkdir(parents=True)
                (own / "droiddeck-proton-wrap").write_text("")
                (own / "compatibilitytool.vdf").write_text(
                    '"compatibilitytools" { "compat_tools" { "DroidDeck-Proton-11-14.1" { "install_path" "." } } }')
                self.assertEqual(downloads(str(steam)), [])
                self.assertFalse(needed(str(steam), {"DroidDeck-Proton-11-14.1", None}))
                self.assertTrue(needed(str(steam), {"DroidDeck-Proton-11-14.1", tool}))
                self.assertTrue(needed(str(steam), {"proton-experimental-arm64"}))
                self.assertEqual(downloads(str(steam), True), [("4427310", "install")])
                config = steam / "config/config.vdf"
                config.parent.mkdir()
                config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                                  '"0" { "name" "DroidDeck-Proton-11-14.1" "config" "" "priority" "75" } '
                                  '"10" { "name" "%s" "config" "" "priority" "250" } } } } } }' % tool)
                self.assertEqual(downloads(str(steam)), [("4427310", "install")])
                config.unlink()
                self.manifest(steam, "4427310", flags="6")
                self.assertEqual(downloads(str(steam), False), [("4427310", "update")])
            with mock.patch.dict(os.environ, {"DD_VALVE_PROTON": "1"}):
                (steam / "steamapps/appmanifest_4427310.acf").unlink()
                self.assertEqual(downloads(str(steam)), [("4427310", "install")])

    def test_droiddeck_bionic_counts_as_own_proton_only_without_proot(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp)
            needed = self.COMPAT["valve_proton_needed"]
            bionic = steam / "compatibilitytools.d/DroidDeck-Bionic-14.1-r223"
            bionic.mkdir(parents=True)
            (bionic / "droiddeck-proton-wrap").write_text("")
            (bionic / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "DroidDeck-Bionic-14.1-r223" { "install_path" "." } } }')
            with mock.patch.dict(os.environ, {"DD_VALVE_PROTON": "0"}):
                os.environ.pop("DDNATV_ROOT", None)
                self.assertTrue(needed(str(steam), {"DroidDeck-Bionic-14.1-r223"}))
                os.environ["DDNATV_ROOT"] = "/data/rootfs"
                self.assertFalse(needed(str(steam), {"DroidDeck-Bionic-14.1-r223"}))
                self.assertTrue(needed(str(steam), {self.COMPAT["TOOL"]}))

    def test_titles_with_a_valve_pick_are_found_installed_or_not(self):
        def deck(oslist, runtime, kind="game"):
            common = {"type": kind, "oslist": oslist, "steam_deck_compatibility": {"configuration": {"recommended_runtime": runtime}}}
            if oslist is None:
                del common["oslist"]
            return {"common": common}
        for magic in (0x07564427, 0x07564428, 0x07564429):
            with tempfile.TemporaryDirectory() as tmp:
                steam = Path(tmp)
                (steam / "appcache").mkdir()
                (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({
                    10: deck("windows", "proton-stable"), 11: deck("windows,linux", "native"), 12: deck(None, "proton-7.0-5"),
                    13: deck("linux", "native"), 14: deck("windows", "proton-stable", "Tool"), 15: ("windows", "", "game"),
                    16: ("windows", "", "game"), 1628350: deck("linux", "native", "game"),
                    891390: {"common": {"type": "Config"}, "extended": {"app_mappings": {
                        "16": {"appid": "16", "tool": "proton-stable"}, "17": {"appid": "17", "tool": ""}}}},
                }, magic))
                self.COMPAT["APPINFO_CACHE"].clear()
                self.assertEqual(self.COMPAT["valve_picks"](str(steam)), ["10", "11", "12", "16"], hex(magic))

    def test_valve_proton_picks_are_titles_whose_steam_default_is_a_proton(self):
        def deck(oslist, runtime):
            return {"common": {"type": "game", "oslist": oslist,
                               "steam_deck_compatibility": {"configuration": {"recommended_runtime": runtime}}}}
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp)
            (steam / "appcache").mkdir()
            (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({
                10: deck("windows", "proton-stable"), 11: deck("windows,linux", "native"),
                12: deck("windows,linux", "proton-stable"), 13: deck("windows,linux", "native"),
                14: deck("windows,linux", "Proton-Experimental"), 15: deck("linux", "proton-stable"),
                891390: {"common": {"type": "Config"}, "extended": {"app_mappings": {
                    "13": {"appid": "13", "tool": "proton_9"}, "14": {"appid": "14", "tool": "steamlinuxruntime"}}}},
            }))
            self.COMPAT["APPINFO_CACHE"].clear()
            self.assertEqual(self.COMPAT["valve_picks"](str(steam)), ["10", "11", "12", "13", "14"])
            self.assertEqual(self.COMPAT["valve_proton_picks"](str(steam)), ["10", "12", "13"])

    def test_a_native_choice_whose_steam_default_is_valve_proton_gets_the_default(self):
        tool, fex = self.COMPAT["TOOL"], self.COMPAT["FEX_TOOL"]
        native = {app: self.COMPAT["NATIVE_CHOICE"] for app in ("30", "31", "32", "33")}
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool, "30": "", "31": "", "33": fex}, ["30", "31", "32", "33"], [tool, fex], tool, {}, native,
            ["30", "31", "33"], managed=(), native_choices=["30", "31", "33"], proton_picks=["30", "32", "33"])
        self.assertEqual(changes, {"30": tool, "32": tool})
        self.assertEqual(auto, {"30": tool, "31": self.COMPAT["NATIVE_CHOICE"], "32": tool})

    def test_a_valve_proton_pick_whose_installed_linux_build_is_x86_runs_through_fex(self):
        tool, fex = self.COMPAT["TOOL"], self.COMPAT["FEX_TOOL"]
        native = {app: self.COMPAT["NATIVE_CHOICE"] for app in ("30", "31", "32")}
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool, "30": "", "31": "", "32": fex}, ["30", "31", "32"], [tool, fex], tool, {}, native,
            ["30", "31", "32"], managed=(), native_choices=["30", "31", "32"], proton_picks=["30", "31", "32"],
            needs_fex=lambda app: app in ("30", "32"))
        self.assertEqual(changes, {"30": fex, "31": tool})
        self.assertEqual(auto, {"30": self.COMPAT["NATIVE_CHOICE"], "31": tool, "32": self.COMPAT["NATIVE_CHOICE"]})

    def test_a_native_choice_with_a_valve_proton_pick_is_mapped_before_the_client_starts(self):
        def dual(runtime):
            return {"common": {"type": "game", "oslist": "windows,linux",
                               "steam_deck_compatibility": {"configuration": {"recommended_runtime": runtime}}}}
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            (steam / "appcache").mkdir(parents=True)
            (steam / "appcache/appinfo.vdf").write_bytes(self.appinfo({30: dual("proton-stable"), 31: dual("native")}))
            self.COMPAT["APPINFO_CACHE"].clear()
            for app in ("30", "31"):
                self.manifest(steam, app)
            tool = self.COMPAT["TOOL"]
            state = Path(tmp) / "state"
            state.mkdir()
            (state / "state.json").write_text(json.dumps({"native_choices": ["30", "31"]}))
            catalog = [{"name": tool, "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": True}]
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { '
                              '"0" { "name" "%s" "config" "" "priority" "75" } } } } } }' % tool)
            for _ in range(2):
                self.COMPAT["register_default"](str(config), ["30", "31"], catalog=catalog, directory=str(state))
                self.assertEqual(self.COMPAT["read_config_mapping"](str(config)), {"0": tool, "30": tool})
                saved = json.loads((state / "state.json").read_text())
                self.assertEqual(saved["native_choices"], ["31"])
                self.assertEqual(saved["auto"], {"30": tool})

    def test_titles_with_a_valve_pick_follow_the_default_until_the_user_picks(self):
        tool = self.COMPAT["TOOL"]
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool, "31": "GE-Proton11-7", "32": "proton_11_arm64", "33": "steamlinuxruntime"},
            ["40"], [tool, "GE-Proton11-7"], tool, {}, {}, ["30", "31", "32", "33"])
        self.assertEqual(changes, {"30": tool, "32": tool, "40": tool})
        self.assertEqual(auto, {"30": tool, "32": tool, "40": tool})
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": "GE-Proton11-7", "30": tool, "31": "GE-Proton11-7", "32": tool}, [], [tool, "GE-Proton11-7"], "GE-Proton11-7", auto, {}, ["30", "31", "32"])
        self.assertEqual(changes, {"30": "GE-Proton11-7", "32": "GE-Proton11-7"})
        self.assertEqual(auto, {"30": "GE-Proton11-7", "32": "GE-Proton11-7"})

    def test_automatic_native_mapping_uses_fex_and_keeps_explicit_tools(self):
        tool, fex = self.COMPAT["TOOL"], self.COMPAT["FEX_TOOL"]
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool, "20": "fex", "21": "steamlinuxruntime_sniper", "22": "GE-Proton11-7"},
            ["20", "21", "22", "23", "24"], [tool, "GE-Proton11-7"], tool, {},
            {"20": fex, "21": fex, "22": fex, "23": fex})
        self.assertEqual(changes, {"23": fex, "24": tool})
        self.assertEqual(auto, {"23": fex, "24": tool})

    def test_explicit_linux_runtime_and_fex_selections_survive_default_maintenance(self):
        tool, fex = self.COMPAT["TOOL"], self.COMPAT["FEX_TOOL"]
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool, "20": "steamlinuxruntime_arm64", "21": fex},
            ["20", "21"], [tool], tool, {}, {"20": None, "21": fex}, ["20", "21"])
        self.assertEqual(changes, {})
        self.assertEqual(auto, {})

    def test_native_arm64_default_stays_unmapped_and_old_auto_proton_is_cleared(self):
        tool = self.COMPAT["TOOL"]
        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool, "20": tool}, ["20"], [tool], tool, {"20": tool}, {"20": None}, ["20"])
        self.assertEqual(changes, {"20": None})
        self.assertEqual(auto, {})

        changes, auto = self.COMPAT["plan_mapping"](
            {"0": tool}, ["20"], [tool], tool, {}, {"20": None}, ["20"])
        self.assertEqual(changes, {})
        self.assertEqual(auto, {})

    def test_the_tool_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            tool = Path(tmp) / "droiddeck-fex"
            self.COMPAT["build_fex_tool"](str(tool))
            self.assertEqual(sorted(os.listdir(tool)), sorted(self.COMPAT["FEX_FILES"]))
            self.assertIn('"commandline" "/droiddeck-fex-tool %verb%"', (tool / "toolmanifest.vdf").read_text())
            self.assertTrue(os.access(tool / "droiddeck-fex-tool", os.X_OK))
            vdf = (tool / "compatibilitytool.vdf").read_text()
            self.assertIn('"from_oslist" "linux"', vdf)
            self.assertIn('"to_oslist" "linux"', vdf)

    def test_the_tool_runs_games_on_the_chosen_cores(self):
        with tempfile.TemporaryDirectory() as tmp:
            tool, bin_dir = Path(tmp) / "droiddeck-fex", Path(tmp) / "bin"
            self.COMPAT["build_fex_tool"](str(tool))
            bin_dir.mkdir()
            real_taskset = shutil.which("taskset")
            self.assertIsNotNone(real_taskset)
            inherited = sorted(os.sched_getaffinity(0))
            self.assertGreater(len(inherited), 1)
            chosen = str(inherited[0])
            (bin_dir / "taskset").symlink_to(real_taskset)
            fex = bin_dir / "fex"
            fex.write_text('#!' + sys.executable + '\nimport json, os, sys\nprint(json.dumps([sorted(os.sched_getaffinity(0)), sys.argv[1:]]))\nsys.exit(37)\n')
            fex.chmod(0o755)
            launcher = tool / "droiddeck-fex-tool"
            launcher.write_text(launcher.read_text().replace("/usr/local/bin/droiddeck-fex", str(fex)))
            env = {key: value for key, value in os.environ.items() if not key.startswith("DD_")}
            env.update(PATH="%s:%s" % (bin_dir, os.environ.get("PATH", "")), DD_GAME_CPUS=chosen)
            for refused in (False, True):
                with self.subTest(refused=refused):
                    if refused:
                        (bin_dir / "taskset").unlink()
                        (bin_dir / "taskset").write_text("#!/bin/sh\nexit 1\n")
                        (bin_dir / "taskset").chmod(0o755)
                    run = subprocess.run([str(launcher), "waitforexitandrun", "/games/a game", "", "*; argument"],
                                         env=env, capture_output=True, text=True, timeout=10)
                    self.assertEqual(run.returncode, 37, run.stderr)
                    self.assertEqual(json.loads(run.stdout),
                                     [inherited if refused else [inherited[0]],
                                      ["steam", "waitforexitandrun", "/games/a game", "", "*; argument"]])
                    self.assertIn("game cores " + chosen, run.stderr)
                    self.assertEqual("CPU affinity refused" in run.stderr, refused)
            self.assertIn('exec /usr/local/bin/droiddeck-steamvr-game "${DD_TASKSET[@]}" '
                          '/usr/local/bin/droiddeck-fex steam "$verb" "$@"', self.COMPAT["FEX_LAUNCHER_SH"])


class GameEnvironmentTest(FexTestCase):
    def test_a_mono_game_under_an_x86_64_proton_keeps_code_tracking(self):
        game = self.write(self.tmp / "ULTRAKILL/ULTRAKILL.exe")
        self.write(game.parent / "MonoBleedingEdge/EmbedRuntime/mono-2.0-bdwgc.dll")
        config = self.write(self.tmp / "game-environment.json",
                            json.dumps({"version": 1, "games": {"1229490": {"FEX_SMCCHECKS": "none"}}}))
        proton = ["/tool/proton", "waitforexitandrun", str(game)]
        with mock.patch.dict(G, {"GAME_ENVIRONMENT": str(config)}), contextlib.redirect_stderr(io.StringIO()):
            launched = G["game_environment"]({"SteamAppId": "1229490"}, proton[2:], proton)
            started = G["game_environment"]({"SteamAppId": "1229490"}, proton[2:], proton[:1] + ["run"] + proton[2:])
        self.assertEqual(launched["FEX_SMCCHECKS"], "mtrack")
        self.assertEqual(started["FEX_SMCCHECKS"], "none")

    def test_steam_launch_applies_extra_args_from_game_fixes_for_waitforexitandrun_only(self):
        self.fex_tool()
        self.runtime()
        l4d = self.tmp / "Left 4 Dead 2"
        hl2 = self.write(l4d / "hl2.sh", "#!/bin/sh\n", 0o755)
        self.write(l4d / "hl2_linux", elf(3), 0o755)
        self.write(l4d / "bin/libdxvk_d3d9.so", elf(3))
        self.write(l4d / "left4dead2/steam.inf", "appID=550\n")
        config = self.write(self.tmp / "game-environment.json", json.dumps({"version": 1}))
        with mock.patch.dict(G, {"GAME_ENVIRONMENT": str(config)}), \
                mock.patch.dict(os.environ, {"SteamAppId": "550"}, clear=False):
            with mock.patch("os.execve") as emulated:
                self.quiet(FEX["main"], ["steam", "waitforexitandrun", str(hl2), "-game", "left4dead2", "-steam"])
            self.assertEqual(emulated.call_args[0][1][1:], [str(hl2), "-game", "left4dead2", "-steam", "-vulkan"])

            with mock.patch("os.execve") as emulated:
                self.quiet(FEX["main"], ["steam", "run", str(hl2), "-game", "left4dead2"])
            self.assertEqual(emulated.call_args[0][1][1:], [str(hl2), "-game", "left4dead2"])

            with mock.patch("os.execve") as emulated:
                self.quiet(FEX["main"], ["steam", "waitforexitandrun", str(hl2), "-game", "left4dead2", "-gl"])
            self.assertEqual(emulated.call_args[0][1][1:], [str(hl2), "-game", "left4dead2", "-gl"])

    def test_proton_game_arguments_do_not_displace_the_prefix_repair_callback(self):
      game = self.write(self.tmp / "Bomb Rush Cyberfunk.exe")
      config = self.write(self.tmp / "game-environment.json", json.dumps({"version": 1}))
      with mock.patch.dict(os.environ, {"SteamAppId": "1353230"}, clear=True):
        for verb, extra in (("waitforexitandrun", ["-job-worker-count", "1"]), ("run", [])):
          with mock.patch.dict(G, {"GAME_ENVIRONMENT": str(config), "launch": mock.Mock(), "heal_launch_prefix": mock.Mock()}):
            proton = ["/tool/proton", verb, str(game)]
            self.quiet(FEX["main"], ["proton", *proton])
            args, kwargs = G["launch"].call_args
            self.assertEqual(proton + extra, args[0])
            G["heal_launch_prefix"].assert_not_called()
            kwargs["ready"]()
            G["heal_launch_prefix"].assert_called_once_with(args[1], proton)

    def pe(self, machine):
        image = bytearray(0x48)
        image[0:2] = b"MZ"
        struct.pack_into("<I", image, 60, 0x40)
        image[0x40:0x44] = b"PE\0\0"
        struct.pack_into("<H", image, 0x44, machine)
        return bytes(image)

    def x86_64_proton_and_prefix(self):
        proton = self.write(self.tmp / "DroidDeck-Proton x86-64/proton", "#!/usr/bin/python3\n", 0o755)
        wine = proton.parent / "files/lib/wine"
        (wine / "x86_64-unix").mkdir(parents=True)
        (wine / "i386-windows").mkdir(parents=True)
        builtin = self.write(wine / "x86_64-windows/dinput8.dll", self.pe(0x8664))
        compat = self.tmp / "compatdata/553850"
        dll = self.write(compat / "pfx/drive_c/windows/system32/dinput8.dll", self.pe(0xAA64))
        game = self.write(self.tmp / "Helldivers 2/bin/helldivers2.exe")
        config = self.write(self.tmp / "game-environment.json", json.dumps({"version": 1}))
        env = {"SteamAppId": "553850", "STEAM_COMPAT_DATA_PATH": str(compat) + "/"}
        return [str(proton), "waitforexitandrun", str(game)], env, config, builtin, dll

    def start_proton(self, proton, env, config):
        log = io.StringIO()
        with mock.patch.dict(G, {"launch": mock.Mock(return_value=0), "GAME_ENVIRONMENT": str(config)}), \
                mock.patch.dict(os.environ, env, clear=True), contextlib.redirect_stderr(log):
            FEX["main"](["proton"] + proton)
            args, kwargs = G["launch"].call_args
            kwargs["ready"]()
        return args[1], log.getvalue()

    def test_the_proton_route_puts_this_protons_system_dlls_back_in_the_prefix(self):
        proton, env, config, builtin, dll = self.x86_64_proton_and_prefix()
        _, log = self.start_proton(proton, env, config)
        self.assertTrue(dll.is_symlink())
        self.assertTrue(os.path.samefile(dll, builtin))
        self.assertEqual(dll.with_name("dinput8.dll.foreign-arch").read_bytes(), self.pe(0xAA64))
        self.assertIn("system32/dinput8.dll (machine 0xaa64)", log)

    def test_the_prefix_the_game_settings_choose_is_the_one_repaired(self):
        proton, env, config, builtin, dll = self.x86_64_proton_and_prefix()
        chosen = self.tmp / "profile/553850"
        chosen_dll = self.write(chosen / "pfx/drive_c/windows/system32/dinput8.dll", self.pe(0xAA64))
        config.write_text(json.dumps({"version": 1, "games": {"553850": {"STEAM_COMPAT_DATA_PATH": str(chosen)}}}))
        started, _ = self.start_proton(proton, env, config)
        self.assertEqual(str(chosen), started["STEAM_COMPAT_DATA_PATH"])
        self.assertTrue(os.path.samefile(chosen_dll, builtin))
        self.assertFalse(dll.is_symlink())
        self.assertEqual(dll.read_bytes(), self.pe(0xAA64))

    def test_unreadable_game_settings_still_repair_the_prefix(self):
        proton, env, config, builtin, dll = self.x86_64_proton_and_prefix()
        config.write_text("{")
        _, log = self.start_proton(proton, env, config)
        self.assertIn("game settings were not applied", log)
        self.assertTrue(os.path.samefile(dll, builtin))

    def test_the_prefix_is_repaired_only_once_fex_is_ready(self):
        proton = self.write(self.tmp / "Proton x86-64/proton", "#!/usr/bin/python3\n", 0o755)
        ready = mock.Mock()
        with mock.patch.dict(G, {"prepare": mock.Mock(return_value=None)}), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(126, G["launch"]([str(proton), "waitforexitandrun"], {}, "on", keep_compat=True, ready=ready))
        ready.assert_not_called()
        with mock.patch.dict(G, {"prepare": mock.Mock(return_value={"bin": "/fex"}),
                                 "guest_environment": mock.Mock(return_value={}), "elf_arch": mock.Mock(return_value="x86_64")}), \
                mock.patch("os.execve", side_effect=lambda *a: ready.started()) as execve, \
                contextlib.redirect_stderr(io.StringIO()):
            G["launch"]([str(proton), "waitforexitandrun"], {}, "on", keep_compat=True, ready=ready)
        self.assertEqual(["call()", "call.started()"], [str(c) for c in ready.mock_calls])
        execve.assert_called_once()

    def test_a_path_query_through_proton_leaves_the_prefix_alone(self):
        proton, env, config, builtin, dll = self.x86_64_proton_and_prefix()
        with mock.patch.dict(G, {"launch": mock.Mock(return_value=0), "GAME_ENVIRONMENT": str(config)}), \
                mock.patch.dict(os.environ, env, clear=True), contextlib.redirect_stderr(io.StringIO()):
            FEX["main"](["proton", proton[0], "getcompatpath", "C:\\"])
            self.assertIsNone(G["launch"].call_args[1]["ready"])

    def test_a_steam_launch_leaves_the_prefix_alone(self):
        proton, env, config, builtin, dll = self.x86_64_proton_and_prefix()
        with mock.patch.dict(G, {"launch": mock.Mock(return_value=0), "GAME_ENVIRONMENT": str(config)}), \
                mock.patch.dict(os.environ, env, clear=True), contextlib.redirect_stderr(io.StringIO()):
            FEX["main"](["steam", "waitforexitandrun"] + proton[2:])
            self.assertNotIn("ready", G["launch"].call_args[1])
        self.assertFalse(dll.is_symlink())
        self.assertEqual(dll.read_bytes(), self.pe(0xAA64))

    def test_shebang_ignores_inherited_python_home_and_path(self):
        script = BIN / "droiddeck-fex"
        self.assertEqual("#!/usr/bin/python3 -E", script.read_text().splitlines()[0])
        env = {
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "HOME": str(self.home),
            "PYTHONHOME": str(self.tmp / "missing-python-home"),
            "PYTHONPATH": str(self.tmp / "missing-python-path"),
        }
        sample = self.write(self.tmp / "sample.x86_64", elf(62), 0o755)
        result = subprocess.run([str(script), "needs", str(sample)],
                                env=env, capture_output=True, text=True, timeout=15)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("fex", result.stdout.strip())



if __name__ == "__main__":
    unittest.main()
