import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_native_hook_phone_folders import FakeBridge
from tools.tests.test_usr2_preload import runner, starts_programs

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

MAIN = """package main

import (
	"encoding/binary"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// The number the file's directory gives it
func entry(name string) uint64 {
	dir, err := os.Open(filepath.Dir(name))
	if err != nil {
		return 0
	}
	buf := make([]byte, 8192)
	for {
		n, err := syscall.Getdents(int(dir.Fd()), buf)
		if err != nil || n <= 0 {
			return 0
		}
		for at := 0; at < n; at += int(binary.LittleEndian.Uint16(buf[at+16:])) {
			if strings.HasPrefix(string(buf[at+19:n]), filepath.Base(name)+string([]byte{0})) {
				return binary.LittleEndian.Uint64(buf[at:])
			}
		}
	}
}

func identity(name string, again string) {
	first, err := os.Stat(name)
	if err != nil {
		fmt.Println(err)
		return
	}
	f, err := os.OpenFile(name, os.O_WRONLY|os.O_CREATE, 0644)
	if err != nil {
		fmt.Println(err)
		return
	}
	for i := 0; i < 3; i++ {
		if i > 0 {
			if err := os.Mkdir(again, 0755); err != nil {
				fmt.Println(err)
				return
			}
		}
		a, _ := f.Stat()
		b, err := os.Stat(name)
		if err != nil {
			fmt.Println(err)
			return
		}
		fmt.Print(os.SameFile(a, b) && os.SameFile(first, b), " ")
	}
	fmt.Print(entry(name) == first.Sys().(*syscall.Stat_t).Ino)
	fmt.Println()
}

func main() {
	if os.Args[1] == "identity" {
		identity(os.Args[2], os.Args[3])
		return
	}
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
        if not starts_programs(cls.cc):
            raise unittest.SkipTest("the kernel here cannot start an aarch64 program (no binfmt_misc)")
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

    def stat(self, bridge, *paths, wrap=()):
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook), "DDNATV_PHONE_BRIDGE": bridge}
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        if self.prefix:
            cmd = [*wrap, *self.prefix] + [a for k, v in hook_env.items() for a in ("-E", f"{k}={v}")]
        else:
            cmd = list(wrap)
            env.update(hook_env)
        return subprocess.run(cmd + [str(self.launcher), str(self.program), *paths], env=env, capture_output=True, text=True, timeout=120)

    def test_dot_dot_at_the_top_of_a_nested_folder_reaches_the_outer_one(self):
        bridge = "ddtest-none-%d|%s|%s=a|%s/sub=b" % (os.getpid(), self.base, DOCS, DOCS)
        result = self.stat(bridge, f"{DOCS}/sub/../save.txt", f"{DOCS}/sub/missing/../../save.txt", f"{DOCS}/sub/..", f"{DOCS}/save.txt")
        self.assertEqual(result.stdout.split(), ["0", "2", "0", "0"], result)

    def test_dot_dot_walks_out_of_as_many_nested_folders_as_can_be_chosen(self):
        # PhoneFolders.MAX_FOLDERS, one inside another
        guest, mounts = DOCS, [f"{DOCS}=a"]
        for i in range(19):
            guest += f"/n{i}"
            (self.base / f"n{i}").mkdir()
            mounts.append(f"{guest}=n{i}")
        bridge = "|".join(["ddtest-none-%d" % os.getpid(), str(self.base), *mounts])
        result = self.stat(bridge, guest + "/.." * 19 + "/save.txt", guest + "/.." * 19 + "/missing.txt")
        self.assertEqual(result.stdout.split(), ["0", "2"], result)

    def test_dot_dot_through_a_folder_not_listed_yet_reaches_the_outer_one(self):
        base = self.base.with_name("phone-unlisted")
        real = self.base.with_name("real")
        for d in (base / "a", base / "b", real / "deep/nested"):
            d.mkdir(parents=True)
        (base / "a/save.txt").write_text("")
        (real / "deep/file").write_text("")
        name = "ddtest-unlisted-%d" % os.getpid()
        app = FakeBridge(name, base, real)
        self.addCleanup(app.close)
        bridge = "%s|%s|%s=a|%s/sub=b" % (name, base, DOCS, DOCS)
        result = self.stat(bridge, f"{DOCS}/sub/deep/nested/../../../save.txt")
        self.assertEqual(result.stdout.split(), ["0"], result)
        self.assertIn("LIST", app.seen)
        # below folders not listed yet, by way of others
        (real / "one/two").mkdir(parents=True)
        (real / "three/four").mkdir(parents=True)
        result = self.stat(bridge, f"{DOCS}/sub/one/two/../../three/./four/../../../save.txt")
        self.assertEqual(result.stdout.split(), ["0"], result)
        self.assertEqual(app.refused, [])
        # a file, or a name the phone does not have, is still not walked through
        result = self.stat(bridge, f"{DOCS}/sub/deep/file/../../../save.txt", f"{DOCS}/sub/deep/none/../../../save.txt")
        self.assertEqual((result.returncode, result.stdout.split()), (0, ["20", "2"]), result)

    @unittest.skipUnless(os.getuid() == 0 and shutil.which("setpriv"), "needs root, to run the program as another user")
    def test_an_open_file_is_still_its_name_when_its_placeholder_was_replaced(self):
        base, real = self.base.with_name("phone-replaced"), self.base.with_name("real-replaced")
        (base / "k").mkdir(parents=True)
        (base / "k").chmod(0o555)
        real.mkdir()
        (real / "save.dat").touch()
        self.base.parent.chmod(0o755)
        # its copy, which has the code, is made here
        shutil.rmtree(self.root / "var", ignore_errors=True)
        (self.root / "var/cache").mkdir(parents=True)
        (self.root / "var/cache").chmod(0o777)
        name = "ddtest-replaced-%d" % os.getpid()
        app = FakeBridge(name, base, real)
        app.replace = "k/save.dat"
        self.addCleanup(app.close)
        result = self.stat("%s|%s|%s=k" % (name, base, DOCS), "identity", f"{DOCS}/save.dat", f"{DOCS}/again",
                           wrap=("setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"))
        self.assertEqual(result.stdout.split(), ["true"] * 4, result)


if __name__ == "__main__":
    unittest.main()
