from concurrent.futures import ThreadPoolExecutor
import fcntl
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import time
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

MAIN = r"""
package main

import (
	"fmt"
	"probe/quiet"
	"syscall"
)

func main() {
	_, _, errno := syscall.RawSyscall(syscall.SYS_SETREUID, ^uintptr(0), 0, 0)
	euid, _ := quiet.Call(syscall.SYS_GETEUID, 0, 0, 0)
	fmt.Println(syscall.Getuid(), syscall.Getgid(), int(euid), errno == 0)
}
"""

QUIET = """#include "textflag.h"

TEXT ·Call(SB),NOSPLIT,$0-48
\tMOVD\ta1+8(FP), R0
\tMOVD\ta2+16(FP), R1
\tMOVD\ta3+24(FP), R2
\tMOVD\t$0, R3
\tMOVD\t$0, R4
\tMOVD\t$0, R5
\tMOVD\ttrap+0(FP), R8
\tSVC
\tMOVD\tR0, r1+32(FP)
\tMOVD\tR1, r2+40(FP)
\tRET
"""

QUIET_GO = """package quiet

func Call(trap, a1, a2, a3 uintptr) (r1, r2 uintptr)
"""

CGO = """package main

import "C"
"""

LAUNCHER = r"""
#include <unistd.h>

int main(int argc, char **argv) {
  execv(argv[1], argv + 1);
  return 0;
}
"""


def with_only_a_go_note(source, target):
    data = bytearray(source.read_bytes())
    table, = struct.unpack_from("<Q", data, 32)
    count, = struct.unpack_from("<H", data, 56)
    kept = 0
    for i in range(count):
        kind, _, offset, _, _, filesz = struct.unpack_from("<IIQQQQ", data, table + i * 56)
        if kind != 4:
            continue
        if b"Go\0\0" in data[offset:offset + filesz]:
            kept += 1
        else:
            struct.pack_into("<I", data, table + i * 56, 0x6fffff00)
    struct.pack_into("<Q", data, 40, 0)
    struct.pack_into("<HH", data, 60, 0, 0)
    target.write_bytes(data)
    target.chmod(0o755)
    return kept


def with_unused_go_section_name(program):
    data = bytearray(program.read_bytes())
    table, = struct.unpack_from("<Q", data, 40)
    count, names_index = struct.unpack_from("<HH", data, 60)
    names, = struct.unpack_from("<Q", data, table + names_index * 64 + 24)
    wanted = b".go.buildinfo\0"
    renamed = 0
    for i in range(count):
        name, = struct.unpack_from("<I", data, table + i * 64)
        if data[names + name:names + name + len(wanted)] == wanted:
            struct.pack_into("<I", data, table + i * 64, name + 1)
            renamed += 1
    program.write_bytes(data)
    return renamed


def without_note_or_padding(source, target, keep_note=False):
    data = bytearray(source.read_bytes())
    table, = struct.unpack_from("<Q", data, 32)
    count, = struct.unpack_from("<H", data, 56)
    loads = []
    for i in range(count):
        kind, flags, offset, _, _, filesz, memsz = struct.unpack_from("<IIQQQQQ", data, table + i * 56)
        if kind == 4 and not keep_note:
            data[offset:offset + filesz] = data[offset:offset + filesz].replace(b"Go\0\0", b"XX\0\0")
        elif kind == 1:
            loads.append((offset, flags, filesz))
    loads.sort()
    for (offset, flags, filesz), (following, _, _) in zip(loads, loads[1:]):
        if not flags & 2:
            data[offset + filesz:following] = b"\xa5" * (following - offset - filesz)
    target.write_bytes(data)
    target.chmod(0o755)


class NativeHookGoIdentityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        if not shutil.which("go"):
            raise unittest.SkipTest("no Go toolchain")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "launcher.c").write_text(LAUNCHER)
        cls.launcher = tmp / "launcher"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.launcher), str(tmp / "launcher.c")], check=True)
        src = tmp / "src"
        src.mkdir()
        (src / "go.mod").write_text("module probe\n\ngo 1.19\n")
        (src / "main.go").write_text(MAIN)
        (src / "quiet").mkdir()
        (src / "quiet/quiet.go").write_text(QUIET_GO)
        (src / "quiet/quiet_arm64.s").write_text(QUIET)
        (src / "cgo.go").write_text(CGO)
        cls.root = tmp / "root"
        (cls.root / "usr/bin").mkdir(parents=True)
        cls.go_env = {**os.environ, "GOOS": "linux", "GOARCH": "arm64", "GOCACHE": str(tmp / "gocache"),
                      "GOPATH": str(tmp / "gopath"), "GOFLAGS": "-buildvcs=false", "GOTOOLCHAIN": "local"}
        cls.static = cls.root / "usr/bin/go-static"
        subprocess.run(["go", "build", "-o", str(cls.static), "."], cwd=src, check=True, capture_output=True,
                       env={**cls.go_env, "CGO_ENABLED": "0"})
        cls.dynamic = cls.root / "usr/bin/go-dynamic"
        built = subprocess.run(["go", "build", "-o", str(cls.dynamic), "."], cwd=src, capture_output=True,
                               env={**cls.go_env, "CGO_ENABLED": "1", "CC": cls.cc})
        if built.returncode != 0:
            cls.dynamic = None
        cls.packed = {}
        for name, flags in (("static", "-static "), ("dynamic", "")):
            plain = cls.root / f"usr/bin/go-{name}-plain"
            link = f"-linkmode external -extldflags '{flags}-Wl,-z,max-page-size=0x200000'"
            built = subprocess.run(["go", "build", "-ldflags", link, "-o", str(plain), "."], cwd=src,
                                   capture_output=True, env={**cls.go_env, "CGO_ENABLED": "1", "CC": cls.cc})
            if built.returncode == 0:
                cls.packed[name] = plain

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def prepare(self, program, **extra):
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook), **extra}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        subprocess.run(cmd + [str(self.launcher), str(program)], env=env, capture_output=True, timeout=120)
        data = program.read_bytes()
        return b"CXGOSYS1" in data and b"CXLIBEND" not in data

    def run_go(self, program):
        cmd = list(self.prefix) + [str(program)]
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout.split()

    def check_identity(self, program):
        before = self.run_go(program)
        if os.getuid() != 0:
            self.assertNotEqual(before[0], "0")
            self.assertEqual(before[3], "false")
        self.assertTrue(self.prepare(program))
        self.assertEqual(self.run_go(program), ["0", "0", "0", "true"])
        moved = self.root.with_name("root-away")
        self.root.rename(moved)
        try:
            away = self.run_go(moved / program.relative_to(self.root))
        finally:
            moved.rename(self.root)
        if os.getuid() != 0:
            self.assertEqual(away, before)

    def test_static_go_program_sees_the_session_identity(self):
        self.check_identity(self.static)

    def test_dynamic_go_program_sees_the_session_identity(self):
        if self.dynamic is None:
            self.skipTest("no cgo cross build")
        self.check_identity(self.dynamic)

    def check_without_note_or_padding(self, name):
        if name not in self.packed:
            self.skipTest("no cgo cross build")
        plain = self.packed[name]
        packed = plain.with_name(f"go-{name}-packed")
        without_note_or_padding(plain, packed)
        original = packed.read_bytes()
        size = len(original)
        self.check_identity(packed)
        patched = packed.read_bytes()
        self.assertGreater(len(patched), size)
        self.assertTrue(self.prepare(packed))
        self.assertEqual(packed.read_bytes(), patched)
        untouched = self.run_go(plain)
        self.assertFalse(self.prepare(packed, DDNATV_NO_GOSYS="1"))
        self.assertEqual(packed.read_bytes(), original)
        self.assertEqual(self.run_go(packed), untouched)
        self.assertTrue(self.prepare(packed))
        self.assertEqual(packed.stat().st_size, len(patched))
        self.assertEqual(self.run_go(packed), ["0", "0", "0", "true"])

    def test_first_starts_at_the_same_time_patch_it_once(self):
        for name, plain in self.packed.items():
            packed = plain.with_name(f"go-{name}-together")
            without_note_or_padding(plain, packed)
            original = packed.read_bytes()
            self.assertTrue(self.prepare(packed))
            patched = packed.read_bytes()
            for attempt in range(5):
                with self.subTest(name=name, attempt=attempt):
                    fresh = plain.with_name(f"go-{name}-together-{attempt}")
                    fresh.write_bytes(original)
                    fresh.chmod(0o755)
                    with ThreadPoolExecutor(8) as pool:
                        list(pool.map(lambda _: self.prepare(fresh), range(8)))
                    self.assertEqual(fresh.read_bytes(), patched)

    def test_undo_keeps_what_was_added_to_the_file_later(self):
        for name, plain in self.packed.items():
            with self.subTest(name=name):
                packed = plain.with_name(f"go-{name}-longer")
                without_note_or_padding(plain, packed)
                original = packed.read_bytes()
                self.assertTrue(self.prepare(packed))
                with packed.open("ab") as out:
                    out.write(b"later")
                self.assertFalse(self.prepare(packed, DDNATV_NO_GOSYS="1"))
                undone = packed.read_bytes()
                self.assertEqual(undone[:len(original)], original)
                self.assertEqual(undone[len(original):].strip(b"\0"), b"later")

    def test_an_undo_that_was_cut_short_is_finished_later(self):
        program = self.static.with_name("go-static-cut")
        shutil.copy2(self.static, program)
        self.assertFalse(self.prepare(program, DDNATV_NO_GOSYS="1"))
        original = program.read_bytes()
        self.assertTrue(self.prepare(program))
        patched = program.read_bytes()
        start = patched.index(b"CXGOSYS1")
        trailer = patched.index(b"CXGOEND1", start)
        table, = struct.unpack_from("<Q", patched, 32)
        count, = struct.unpack_from("<H", patched, 56)
        flags = [table + i * 56 + 4 for i in range(count)]
        body = bytearray(patched)
        body[start:trailer] = bytes(trailer - start)
        headers = bytearray(body)
        for at in flags:
            headers[at:at + 4] = original[at:at + 4]
        for name, cut in (("body", body), ("headers", headers)):
            with self.subTest(name=name):
                program.write_bytes(cut)
                self.assertFalse(self.prepare(program, DDNATV_NO_GOSYS="1"))
                self.assertEqual(program.read_bytes(), original)

    def test_starts_at_the_same_time_prepare_a_program_once(self):
        for name, plain in self.packed.items():
            with self.subTest(name=name):
                packed = plain.with_name(f"go-{name}-together")
                without_note_or_padding(plain, packed)
                original = packed.read_bytes()
                with ThreadPoolExecutor(8) as pool:
                    with packed.open("rb") as held:
                        fcntl.flock(held, fcntl.LOCK_EX)
                        starts = [pool.submit(self.prepare, packed) for _ in range(8)]
                        time.sleep(1)
                        self.assertEqual(packed.read_bytes(), original)
                    for start in starts:
                        start.result()
                together = packed.read_bytes()
                self.assertEqual(together.count(b"CXGOEND1"), original.count(b"CXGOEND1") + 1)
                self.assertEqual(self.run_go(packed), ["0", "0", "0", "true"])
                self.assertFalse(self.prepare(packed, DDNATV_NO_GOSYS="1"))
                self.assertEqual(packed.read_bytes(), original)

    def test_static_go_program_without_note_or_padding(self):
        self.check_without_note_or_padding("static")

    def test_dynamic_go_program_without_note_or_padding(self):
        self.check_without_note_or_padding("dynamic")

    def test_a_program_known_only_by_its_go_note_keeps_it(self):
        for name, plain in self.packed.items():
            with self.subTest(name=name):
                packed = plain.with_name(f"go-{name}-only-note")
                without_note_or_padding(plain, packed, keep_note=True)
                self.assertEqual(with_only_a_go_note(packed, packed), 1)
                before = packed.read_bytes()
                self.assertFalse(self.prepare(packed))
                self.assertEqual(packed.read_bytes(), before)

    def test_an_unused_go_section_name_does_not_make_a_go_program(self):
        for name, plain in self.packed.items():
            with self.subTest(name=name):
                packed = plain.with_name(f"go-{name}-other-section")
                without_note_or_padding(plain, packed)
                self.assertEqual(with_unused_go_section_name(packed), 1)
                self.assertFalse(self.prepare(packed))


if __name__ == "__main__":
    unittest.main()
