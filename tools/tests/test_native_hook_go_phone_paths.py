import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_native_hook_phone_folders import check_swapped_folders, FakeBridge
from tools.tests.test_usr2_preload import runner, starts_programs

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

MAIN = """package main

import (
	"encoding/binary"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"unsafe"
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

// Whether files opened together are each still their name, and what statx says of one written to
func many(dir string) {
	same := 0
	var files []*os.File
	for i := 0; i < 100; i++ {
		f, err := os.OpenFile(filepath.Join(dir, fmt.Sprint("f", i)), os.O_WRONLY|os.O_CREATE, 0644)
		if err != nil {
			fmt.Println(err)
			return
		}
		files = append(files, f)
	}
	for _, f := range files {
		a, _ := f.Stat()
		b, err := os.Stat(f.Name())
		if err == nil && os.SameFile(a, b) {
			same++
		}
	}
	files[99].WriteString("12345")
	var x [256]byte
	name, _ := syscall.BytePtrFromString(files[99].Name())
	at := -100
	syscall.Syscall6(291, uintptr(at), uintptr(unsafe.Pointer(name)), 0, 0x7ff, uintptr(unsafe.Pointer(&x[0])), 0)
	now, _ := files[99].Stat()
	fmt.Println(same, binary.LittleEndian.Uint64(x[40:]), int64(binary.LittleEndian.Uint64(x[112:])) == now.ModTime().Unix())
}

func rename(from, to string, flags uintptr) {
	a, _ := syscall.BytePtrFromString(from)
	b, _ := syscall.BytePtrFromString(to)
	at := -100
	_, _, e := syscall.Syscall6(276, uintptr(at), uintptr(unsafe.Pointer(a)), uintptr(at), uintptr(unsafe.Pointer(b)), flags, 0)
	fmt.Println(int(e))
}

// stat of names relative to a folder: as the current one, then by its descriptor
func relative(dir string, names []string) {
	d, err := os.Open(dir)
	if err != nil {
		fmt.Println(err)
		return
	}
	if err := os.Chdir(dir); err != nil {
		fmt.Println(err)
		return
	}
	for _, at := range []int{-100, int(d.Fd())} {
		for _, name := range names {
			var st syscall.Stat_t
			p, _ := syscall.BytePtrFromString(name)
			_, _, e := syscall.Syscall6(79, uintptr(at), uintptr(unsafe.Pointer(p)), uintptr(unsafe.Pointer(&st)), 0, 0, 0)
			fmt.Print(int(e), " ")
		}
	}
	fmt.Println()
}

func inFolder(action, dir, way string) {
	d, err := syscall.Open(dir, 0x4000, 0)
	if err != nil {
		fmt.Println(err)
		return
	}
	if way == "cwd" {
		syscall.Fchdir(d)
		d = -100
	}
	switch action {
	case "create":
		_, err = syscall.Openat(d, "./sub/../new", syscall.O_WRONLY|syscall.O_CREAT|syscall.O_EXCL, 0644)
	case "truncate":
		_, err = syscall.Openat(d, "f", syscall.O_WRONLY|syscall.O_TRUNC, 0)
	case "mkdir":
		err = syscall.Mkdirat(d, "new", 0755)
	case "unlink":
		err = syscall.Unlinkat(d, "f")
	case "rename":
		err = syscall.Renameat(d, "f", d, "new")
	}
	e, _ := err.(syscall.Errno)
	fmt.Println(int(e))
}

func main() {
	switch os.Args[1] {
	case "many":
		many(os.Args[2])
		return
	case "renamein":
		if err := os.Chdir(os.Args[2]); err != nil {
			fmt.Println(err)
			return
		}
		rename(os.Args[3], os.Args[4], 0)
		return
	case "rename":
		rename(os.Args[2], os.Args[3], 1)
		rename(os.Args[2], os.Args[3], 0)
		return
	case "opendir":
		_, err := syscall.Open(os.Args[2], syscall.O_RDWR|syscall.O_CREAT|0x4000, 0644)
		fmt.Println(int(err.(syscall.Errno)))
		return
	case "dup":
		// the number of a folder reached by one path is given to the other's
		a, _ := syscall.Open(os.Args[2], 0x4000, 0)
		b, _ := syscall.Open(os.Args[3], 0x4000, 0)
		syscall.Dup3(b, a, 0)
		syscall.Fchdir(a)
		_, err := os.Stat(os.Args[4])
		fmt.Println(err == nil)
		return
	case "fchdir":
		d, _ := os.Open(os.Args[2])
		os.Chdir(os.Args[3])
		d.Chdir()
		_, err := os.Stat(os.Args[4])
		// a child started in another folder leaves this program's as it is
		c := exec.Command(os.Args[0], "/")
		c.Dir = os.Args[3]
		c.Run()
		_, again := os.Stat(os.Args[4])
		fmt.Println(err == nil, again == nil)
		return
	case "moves":
		// two threads change folder at once; ".." is then of the path the one that came last gave
		wrong := 0
		for i := 0; i < 8000; i++ {
			var done sync.WaitGroup
			for _, dir := range os.Args[2:4] {
				done.Add(1)
				go func(dir string) {
					syscall.Chdir(dir)
					done.Done()
				}(dir)
			}
			done.Wait()
			_, deep := os.Stat("in-deep")
			up, found := "../save.txt", true
			if deep == nil {
				up, found = "../../save.txt", false
			}
			if _, err := os.Stat(up); (err == nil) != found {
				wrong++
			}
		}
		fmt.Println(wrong)
		return
	case "infolder":
		inFolder(os.Args[2], os.Args[3], os.Args[4])
		return
	case "relative":
		relative(os.Args[2], os.Args[3:])
		return
	}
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

    def stat(self, bridge, *paths, wrap=(), cwd=None, pwd=None):
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook), "DDNATV_PHONE_BRIDGE": bridge}
        if pwd:
            hook_env["PWD"] = pwd
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        if self.prefix:
            cmd = [*wrap, *self.prefix] + [a for k, v in hook_env.items() for a in ("-E", f"{k}={v}")]
        else:
            # for the program only: setpriv still changes the user as root
            cmd = [*wrap, "env", *(f"{k}={v}" for k, v in hook_env.items())]
        return subprocess.run(cmd + [str(self.launcher), str(self.program), *paths], env=env, cwd=cwd, capture_output=True, text=True, timeout=120)

    def test_dot_dot_at_the_top_of_a_nested_folder_reaches_the_outer_one(self):
        bridge = "ddtest-none-%d|%s|%s=a|%s/sub=b" % (os.getpid(), self.base, DOCS, DOCS)
        result = self.stat(bridge, f"{DOCS}/sub/../save.txt", f"{DOCS}/sub/missing/../../save.txt", f"{DOCS}/sub/..", f"{DOCS}/save.txt")
        self.assertEqual(result.stdout.split(), ["0", "2", "0", "0"], result)

    def test_dot_dot_of_a_relative_name_reaches_the_outer_folder(self):
        (self.base / "b/deep").mkdir(exist_ok=True)
        bridge = "ddtest-none-%d|%s|%s=a|%s/sub=b" % (os.getpid(), self.base, DOCS, DOCS)
        names = ("../save.txt", "../missing.txt", "deep/../../save.txt", "missing/../../save.txt")
        result = self.stat(bridge, "relative", f"{DOCS}/sub", *names)
        self.assertEqual(result.stdout.split(), ["0", "2", "0", "2"] * 2, result)
        result = self.stat(bridge, "relative", f"{DOCS}/sub/deep", "../../save.txt", "../deep", "../save.txt")
        self.assertEqual(result.stdout.split(), ["0", "0", "2"] * 2, result)

    def both_paths(self):
        """The folders as the app mounts them, each at its Android path and in ~/Storage"""
        (self.root / "root/Storage/sub").mkdir(parents=True, exist_ok=True)
        return "ddtest-none-%d|%s|%s=a|/root/Storage/Documents=a|%s/sub=b|/root/Storage/sub=b" % (os.getpid(), self.base, DOCS, DOCS)

    def test_dot_dot_goes_where_the_path_the_folder_was_reached_by_says(self):
        bridge = self.both_paths()
        (self.base / "b/deep").mkdir(exist_ok=True)
        for folder, found in ((f"{DOCS}/sub", "0"), ("/root/Storage/sub", "2")):
            result = self.stat(bridge, "relative", folder, "../save.txt", "deep/../../save.txt")
            self.assertEqual(result.stdout.split(), [found] * 4, (folder, result))
        # by a descriptor of the one while in the other
        result = self.stat(bridge, "fchdir", f"{DOCS}/sub", "/root/Storage/sub", "../save.txt")
        self.assertEqual(result.stdout.split(), ["true", "true"], result)
        result = self.stat(bridge, "fchdir", "/root/Storage/sub", f"{DOCS}/sub", "../save.txt")
        self.assertEqual(result.stdout.split(), ["false", "false"], result)

    def test_dot_dot_after_two_threads_changed_folder_at_once(self):
        bridge = self.both_paths()
        (self.base / "b/deep").mkdir(exist_ok=True)
        (self.base / "b/deep/in-deep").touch()
        result = self.stat(bridge, "moves", f"{DOCS}/sub", "/root/Storage/sub/deep")
        self.assertEqual(result.stdout.split(), ["0"], result)

    def test_dot_dot_from_a_descriptor_given_to_the_other_path(self):
        bridge = self.both_paths()
        paths = [f"{DOCS}/sub", "/root/Storage/sub"]
        self.assertEqual(self.stat(bridge, "dup", *paths, "../save.txt").stdout.split(), ["false"])
        self.assertEqual(self.stat(bridge, "dup", *paths[::-1], "../save.txt").stdout.split(), ["true"])

    def test_dot_dot_from_the_folder_a_program_is_started_in(self):
        bridge = self.both_paths()
        for pwd, found in ((f"{DOCS}/sub", "0"), ("/root/Storage/sub", "2"), ("/elsewhere", "2")):
            result = self.stat(bridge, "../save.txt", cwd=self.base / "b", pwd=pwd)
            self.assertEqual(result.stdout.split(), [found], (pwd, result))

    def test_a_rename_out_of_a_nested_folder_keeps_both_names(self):
        # the outer folder is not chosen; it is under a path that is the same for programs and the system
        real = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, real, True)
        outer = Path("/proc/%d/root%s" % (os.getpid(), real))
        (outer / "sub").mkdir()
        (outer / "old.txt").write_text("x")
        bridge = "ddtest-none-%d|%s|%s/sub=b" % (os.getpid(), self.base, outer)
        result = self.stat(bridge, "renamein", f"{outer}/sub", "../old.txt", "../new.txt")
        self.assertEqual(result.stdout.split(), ["0"], result)
        self.assertEqual(sorted(p.name for p in outer.iterdir()), ["new.txt", "sub"])

    def test_a_folder_is_not_made_as_a_file(self):
        _, real, bridge = self.served("opendir")
        self.assertEqual(self.as_user(bridge, "opendir", f"{DOCS}/new").stdout.split(), ["22"])
        self.assertEqual(list(real.iterdir()), [])

    def served(self, name):
        base, real = self.base.with_name("phone-" + name), self.base.with_name("real-" + name)
        (base / "k").mkdir(parents=True)
        (base / "k").chmod(0o555)
        real.mkdir()
        self.base.parent.chmod(0o755)
        shutil.rmtree(self.root / "var", ignore_errors=True)
        (self.root / "var/cache").mkdir(parents=True)
        (self.root / "var/cache").chmod(0o777)
        app = FakeBridge("ddtest-%s-%d" % (name, os.getpid()), base, real)
        self.addCleanup(app.close)
        return app, real, "ddtest-%s-%d|%s|%s=k" % (name, os.getpid(), base, DOCS)

    def as_user(self, bridge, *args):
        wrap = ("setpriv", "--reuid=65534", "--regid=65534", "--clear-groups") if os.getuid() == 0 else ()
        return self.stat(bridge, *args, wrap=wrap)

    def test_many_open_files_are_each_still_their_name(self):
        _, _, bridge = self.served("many")
        result = self.as_user(bridge, "many", DOCS)
        self.assertEqual(result.stdout.split(), ["100", "5", "true"], result)

    def test_a_rename_that_may_not_replace_leaves_a_file_another_app_just_made(self):
        app, real, bridge = self.served("rename")
        (real / "a.txt").write_text("mine")
        app.arrives = "b.txt"
        result = self.as_user(bridge, "rename", f"{DOCS}/a.txt", f"{DOCS}/b.txt")
        self.assertEqual(result.stdout.split(), ["17", "0"], result)
        self.assertEqual((real / "b.txt").read_text(), "mine")
        self.assertIn("RENAME_NOREPLACE", app.seen)

    def test_a_change_is_made_in_the_folder_that_is_open_whatever_has_its_name(self):
        app, real, bridge = self.served("swapped")
        check_swapped_folders(self, app, real, lambda *args: self.as_user(bridge, "infolder", *args), DOCS)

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
