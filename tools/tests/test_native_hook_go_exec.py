import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_ddexec_reexec import SOURCE, ndk_clang
from tools.tests.test_native_hook_go_identity import HOOK_BUILD, LAUNCHER
from tools.tests.test_usr2_preload import runner

MAIN = r"""
package main

import (
	"bufio"
	"fmt"
	"os"
	"strconv"
	"syscall"
)

func main() {
	exe, _ := os.Readlink("/proc/self/exe")
	if os.Getenv("SHORT") != "" {
		buf := make([]byte, 8)
		n, _ := syscall.Readlink("/proc/self/exe", buf)
		exe = string(buf[:n])
	}
	fmt.Println(exe)
	bufio.NewReader(os.Stdin).ReadString('\n')
	env := os.Environ()
	if len(os.Args) > 1 {
		env = os.Args[1:]
	}
	args := []string{"called-as", "a b", ""}
	if many, _ := strconv.Atoi(os.Getenv("MANY")); many > 0 {
		args = append(args, make([]string, many-len(args))...)
	}
	fmt.Println(syscall.Exec("/usr/bin/tool", args, env))
}
"""

RECORDER = """#!/bin/sh
echo "self=$0"
for a in "$@"; do echo "arg=$a"; done
echo "root=$DDNATV_ROOT"
echo "loader=$DDNATV_EXEC"
echo "own=$OWN"
"""


class NativeHookGoExecTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        clang = ndk_clang()
        if cls.cc is None or clang is None or not cls.prefix:
            raise unittest.SkipTest("no aarch64 compiler and emulator")
        if not shutil.which("go"):
            raise unittest.SkipTest("no Go toolchain")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "launcher.c").write_text(LAUNCHER)
        cls.launcher = tmp / "launcher"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.launcher), str(tmp / "launcher.c")], check=True)
        cls.built_loader = tmp / "loader-build"
        subprocess.run([clang, "--target=aarch64-linux-android29", "-shared", "-fPIC", "-O2", "-ffreestanding",
                        "-fno-builtin", "-fno-stack-protector", "-fno-asynchronous-unwind-tables", "-nostdlib",
                        "-Wl,-e,_start", "-Wl,-z,noexecstack", "-Wl,--no-undefined", "-Wl,-Bsymbolic",
                        "-Wl,-z,max-page-size=16384", "-o", str(cls.built_loader), str(SOURCE)], check=True)
        cls.root = tmp / "root"
        cls.ldso = cls.root / "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"
        cls.bash = cls.root / "usr/bin/bash"
        for name in (cls.ldso, cls.bash, cls.root / "usr/bin/tool"):
            name.parent.mkdir(parents=True, exist_ok=True)
            name.write_text(RECORDER)
            name.chmod(0o755)
        src = tmp / "src"
        src.mkdir()
        (src / "go.mod").write_text("module probe\n\ngo 1.19\n")
        (src / "main.go").write_text(MAIN)
        cls.program = cls.root / "usr/bin/go-exec"
        subprocess.run(["go", "build", "-o", str(cls.program), "."], cwd=src, check=True, capture_output=True,
                       env={**os.environ, "GOOS": "linux", "GOARCH": "arm64", "CGO_ENABLED": "0",
                            "GOCACHE": str(tmp / "gocache"), "GOPATH": str(tmp / "gopath"),
                            "GOFLAGS": "-buildvcs=false", "GOTOOLCHAIN": "local"})
        hook_env = {"DDNATV_ROOT": str(cls.root), "LD_PRELOAD": str(cls.hook)}
        subprocess.run([*cls.prefix, *(arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")),
                        str(cls.launcher), str(cls.program)], stdin=subprocess.DEVNULL, capture_output=True, timeout=120,
                       env={k: v for k, v in os.environ.items() if not k.startswith(("DDNATV_", "LD_"))})
        if b"CXGOSYS1" not in cls.program.read_bytes():
            raise AssertionError("the program was not prepared")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_program(self, *child_env, loader="libddexec.so", real_exe=None, without_linker=False, linker=None, **extra):
        with tempfile.TemporaryDirectory(dir=self.tmp.name) as folder:
            started = Path(folder) / loader
            shutil.copy2(self.built_loader, started)
            env = {k: v for k, v in os.environ.items() if not k.startswith(("DDNATV_", "LD_"))}
            env.update(NOT_DDNATV_REAL_EXE="/wrong", OWN="parent", **extra)
            if real_exe != "":
                env["DDNATV_REAL_EXE"] = str(real_exe or self.program)
            running = subprocess.Popen([*self.prefix, str(started), str(self.program), "go-exec", *child_env],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                       text=True, env=env)
            exe = running.stdout.readline().strip()
            recorder = Path(folder) / "recorder"
            recorder.write_text(RECORDER)
            recorder.chmod(0o755)
            recorder.replace(started)
            hidden = self.ldso.with_name("hidden")
            if linker is None and loader == "libddexec.so" and "MANY" not in extra:
                linker = self.built_loader.read_bytes()
            replaced = without_linker or linker is not None
            if replaced:
                self.ldso.rename(hidden)
                if not without_linker:
                    self.ldso.write_bytes(linker)
            try:
                out, _ = running.communicate("\n", timeout=120)
            finally:
                if replaced:
                    hidden.replace(self.ldso)
            return str(started), exe, out.splitlines()

    def started_through(self, loader, own):
        args = [self.ldso, self.ldso, "--preload", None, "--library-path", None, self.bash, "-c",
                'exec -a "$0" "$@"', "called-as", "/usr/bin/tool", "a b", ""]
        return loader, args, [f"root={self.root}", f"loader={loader}", f"own={own}"]

    def check_started(self, loader, lines, own):
        name, args, tail = self.started_through(loader, own)
        self.assertEqual(lines[0], f"self={name}")
        self.assertEqual(lines[-3:], tail)
        got = [line.removeprefix("arg=") for line in lines[1:-3]]
        if "--preload" not in got:
            args = args[:2] + args[4:]
        self.assertEqual(len(got), len(args), got)
        for have, want in zip(got, args):
            if want is not None:
                self.assertEqual(have, str(want))

    def test_a_program_is_started_through_the_loader(self):
        loader, _, lines = self.run_program()
        self.check_started(loader, lines, "parent")

    def test_an_environment_of_its_own_does_not_lose_the_loader(self):
        loader, _, lines = self.run_program("OWN=child")
        self.check_started(loader, lines, "child")

    def test_a_loader_already_in_the_environment_is_kept(self):
        loader, _, lines = self.run_program("OWN=child", "DDNATV_EXEC=/kept/libddexec.so")
        self.assertEqual(lines[0], f"self={loader}")
        self.assertEqual(lines[-2:], ["loader=/kept/libddexec.so", "own=child"])

    def test_an_empty_loader_in_the_environment_is_replaced(self):
        loader, _, lines = self.run_program("OWN=child", "DDNATV_EXEC=")
        self.check_started(loader, lines, "child")

    def test_without_the_loader_the_linker_is_started_directly(self):
        _, _, lines = self.run_program(loader="other-loader")
        self.assertEqual(lines[0], f"self={self.ldso}")
        self.assertEqual(lines[-3:], [f"root={self.root}", "loader=", "own=parent"])

    def test_the_program_sees_itself_as_its_executable(self):
        self.assertEqual(self.run_program()[1], "/usr/bin/go-exec")

    def test_the_loader_is_never_reported_as_the_executable(self):
        self.assertEqual(self.run_program(real_exe="")[1], "")

    def test_the_executable_is_found_behind_a_long_environment(self):
        self.assertEqual(self.run_program(A_LONG="x" * 40000)[1], "/usr/bin/go-exec")

    def test_a_long_executable_path_is_returned_whole(self):
        long = self.root / ("d" * 200) / ("e" * 200)
        self.assertEqual(self.run_program(real_exe=long)[1], "/" + str(long.relative_to(self.root)))

    def test_a_short_buffer_gets_the_start_of_the_executable_path(self):
        self.assertEqual(self.run_program(SHORT="1")[1], "/usr/bin")

    def test_a_missing_linker_is_reported_to_the_program(self):
        self.assertEqual(self.run_program(without_linker=True)[2], ["no such file or directory"])

    def test_a_linker_that_is_not_a_program_is_reported_to_the_program(self):
        whole = self.built_loader.read_bytes()
        for name, linker in (("empty", b""), ("cut", whole[:40]), ("text", b"#!/bin/sh\n" * 20), ("zeros", bytes(4096)),
                             ("another processor", whole[:18] + b"\x3e\0" + whole[20:])):
            with self.subTest(name):
                self.assertEqual(self.run_program(linker=linker)[2], ["exec format error"])

    def test_without_the_loader_a_long_argument_list_still_uses_the_linker(self):
        self.assertEqual(self.run_program(loader="other-loader", MANY="987")[2][0], f"self={self.ldso}")

    def test_an_argument_list_too_long_for_the_loader_still_uses_the_linker(self):
        self.assertEqual(self.run_program(MANY="987")[2][0], f"self={self.ldso}")


if __name__ == "__main__":
    unittest.main()
