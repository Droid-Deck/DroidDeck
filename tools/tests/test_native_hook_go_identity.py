import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner, starts_programs

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

MAIN = r"""
package main

import (
	"fmt"
	"os"
	"probe/quiet"
	"syscall"
)

func main() {
	if len(os.Args) > 1 && os.Args[1] == "exe" {
		exe, err := os.Executable()
		fmt.Println(exe, err)
		return
	}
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

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def start(self, program, *args, **extra):
        """Starts the program through the hook, as the rootfs does; its output"""
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook), **extra}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        result = subprocess.run(cmd + [str(self.launcher), str(program), *args], env=env, capture_output=True, text=True, timeout=120)
        return result.stdout.split()

    def needs_started_programs(self):
        if not starts_programs(self.cc):
            self.skipTest("the kernel here cannot start an aarch64 program (no binfmt_misc)")

    def copy_of(self, program):
        """The patched copy the hook started in the program's place, or None"""
        st = program.stat()
        prefix = "%x-%x-" % (st.st_dev, st.st_ino)
        cache = self.root / "var/cache/droiddeck-programs"
        found = [p for p in cache.glob(prefix + "*") if not p.name.endswith((".none", ".src")) and ".tmp-" not in p.name] if cache.is_dir() else []
        self.assertLessEqual(len(found), 1, found)
        return found[0] if found else None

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
        original = program.read_bytes()
        # a dynamic program started from inside qemu-user finds no loader here: its copy is run directly
        self.start(program)
        # the program itself is never changed: its patched copy runs in its place
        self.assertEqual(program.read_bytes(), original)
        copy = self.copy_of(program)
        self.assertIsNotNone(copy)
        self.assertIn(b"CXGOSYS1", copy.read_bytes())
        self.assertEqual(self.run_go(copy), ["0", "0", "0", "true"])
        moved = self.root.with_name("root-away")
        self.root.rename(moved)
        try:
            away = self.run_go(moved / copy.relative_to(self.root))
        finally:
            moved.rename(self.root)
        if os.getuid() != 0:
            self.assertEqual(away, before)

    @staticmethod
    def fill_padding(program):
        """Makes each loadable segment reach the next one, so that no padding is left for the code"""
        data = bytearray(program.read_bytes())
        phoff = int.from_bytes(data[32:40], "little")
        phnum = int.from_bytes(data[56:58], "little")
        loads = []
        for i in range(phnum):
            e = phoff + 56 * i
            if int.from_bytes(data[e:e + 4], "little") == 1:
                loads.append((int.from_bytes(data[e + 16:e + 24], "little"), e))
        loads.sort()
        for (vaddr, e), (next_vaddr, n) in zip(loads, loads[1:]):
            offset = int.from_bytes(data[e + 8:e + 16], "little")
            filesz = int.from_bytes(data[e + 32:e + 40], "little")
            memsz = int.from_bytes(data[e + 40:e + 48], "little")
            if filesz != memsz:
                continue
            room = min(int.from_bytes(data[n + 8:n + 16], "little") - offset, (next_vaddr & ~0x3fff) - vaddr)
            if room > filesz and not any(data[offset + filesz:offset + room]):
                data[e + 32:e + 40] = room.to_bytes(8, "little")
                data[e + 40:e + 48] = room.to_bytes(8, "little")
        program.write_bytes(bytes(data))

    def test_a_go_program_without_room_for_the_code_runs_from_a_copy(self):
        self.needs_started_programs()
        program = self.root / "usr/bin/go-roomless"
        shutil.copy2(self.static, program)
        self.fill_padding(program)
        original = program.read_bytes()
        times = program.stat().st_mtime_ns
        self.assertEqual(self.start(program), ["0", "0", "0", "true"])
        self.assertEqual(program.read_bytes(), original)
        self.assertEqual(program.stat().st_mtime_ns, times)
        copy = self.copy_of(program)
        # this program's padding is smaller than the code: the copy has a segment of its own at its end
        self.assertGreater(copy.stat().st_size, len(original))
        patched = copy.read_bytes()
        self.assertEqual(self.start(program), ["0", "0", "0", "true"])
        self.assertEqual(self.copy_of(program), copy)
        self.assertEqual(copy.read_bytes(), patched)
        # with the code off the program runs as it was built
        if os.getuid() != 0:
            self.assertNotEqual(self.start(program, DDNATV_NO_GOSYS="1")[0], "0")
        self.assertEqual(program.read_bytes(), original)

    def test_a_go_program_run_from_its_copy_knows_its_own_path(self):
        self.needs_started_programs()
        program = self.root / "usr/bin/go-whereami"
        shutil.copy2(self.static, program)
        self.assertEqual(self.start(program, "exe"), ["/usr/bin/go-whereami", "<nil>"])
        self.assertIsNotNone(self.copy_of(program))
        # moved, it is copied again and says where it is now
        moved = self.root / "usr/bin/go-whereami-moved"
        program.rename(moved)
        self.assertEqual(self.start(moved, "exe"), ["/usr/bin/go-whereami-moved", "<nil>"])

    def test_a_go_program_an_older_hook_patched_where_it_is_is_left_as_it_is(self):
        self.needs_started_programs()
        program = self.root / "usr/bin/go-patched-in-place"
        shutil.copy2(self.static, program)
        self.start(program)
        patched = self.copy_of(program).read_bytes()
        # what an older hook left: the code in the program's own file
        program.write_bytes(patched)
        times = program.stat().st_mtime_ns
        self.assertEqual(self.start(program), ["0", "0", "0", "true"])
        # still never written: its copy is the one given the code again
        self.assertEqual(program.read_bytes(), patched)
        self.assertEqual(program.stat().st_mtime_ns, times)
        self.assertIn(b"CXGOSYS1", self.copy_of(program).read_bytes())

    def test_static_go_program_sees_the_session_identity(self):
        self.check_identity(self.static)

    def test_dynamic_go_program_sees_the_session_identity(self):
        if self.dynamic is None:
            self.skipTest("no cgo cross build")
        self.check_identity(self.dynamic)


if __name__ == "__main__":
    unittest.main()
