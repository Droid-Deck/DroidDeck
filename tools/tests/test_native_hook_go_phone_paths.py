import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

MAIN = """package main

import (
	"errors"
	"fmt"
	"os"
	"syscall"
)

func main() {
	for _, p := range os.Args[1:] {
		_, err := os.Stat(p)
		var e syscall.Errno
		if err == nil {
			fmt.Print("0 ")
		} else if errors.As(err, &e) {
			fmt.Printf("%d ", int(e))
		} else {
			fmt.Print("? ")
		}
	}
	fmt.Println()
}
"""

LAUNCHER = r"""
#include <unistd.h>

int main(int argc, char **argv) {
  execv(argv[1], argv + 1);
  return 127;
}
"""

DOCS = "/storage/emulated/0/Documents"


class NativeHookGoPhonePathsTest(unittest.TestCase):
    """A Go program walks out of a folder chosen inside another into that one, as the guest path says."""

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
        cls.root = tmp / "root"
        (cls.root / "usr/bin").mkdir(parents=True)
        cls.program = cls.root / "usr/bin/go-stat"
        env = {**os.environ, "GOOS": "linux", "GOARCH": "arm64", "GOCACHE": str(tmp / "gocache"), "GOPATH": str(tmp / "gopath"),
               "GOFLAGS": "-buildvcs=false", "GOTOOLCHAIN": "local", "CGO_ENABLED": "0"}
        subprocess.run(["go", "build", "-o", str(cls.program), "."], cwd=src, check=True, capture_output=True, env=env)
        cls.base = tmp / "phone"
        (cls.base / "a").mkdir(parents=True)
        (cls.base / "b").mkdir()
        (cls.base / "a/save.txt").write_text("")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_dot_dot_at_the_top_of_a_nested_folder_reaches_the_outer_one(self):
        bridge = "ddtest-none-%d|%s|%s=a|%s/sub=b" % (os.getpid(), self.base, DOCS, DOCS)
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook), "DDNATV_PHONE_BRIDGE": bridge}
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        if self.prefix:
            cmd = list(self.prefix) + [a for k, v in hook_env.items() for a in ("-E", f"{k}={v}")]
        else:
            cmd = []
            env.update(hook_env)
        paths = [f"{DOCS}/sub/../save.txt", f"{DOCS}/sub/missing/../../save.txt", f"{DOCS}/sub/..", f"{DOCS}/save.txt"]
        result = subprocess.run(cmd + [str(self.launcher), str(self.program), *paths], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout.split(), ["0", "2", "0", "0"], result)


if __name__ == "__main__":
    unittest.main()
