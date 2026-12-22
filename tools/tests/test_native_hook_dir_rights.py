import os
from pathlib import Path
import shutil
import stat
import subprocess
import tempfile
import time
import unittest

from tools.tests.test_usr2_preload import runner, starts_programs

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <ftw.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

static const char *folder;
static pthread_barrier_t together;
static void *set_owner(void *group) {
  char name[64];
  long failed = 0;
  for (int i = 0; i < 800; i++) {
    snprintf(name, sizeof(name), "%s/f%d", folder, i);
    pthread_barrier_wait(&together);
    failed += (group ? chown(name, -1, 5678) : chown(name, 1234, -1)) != 0;
  }
  return (void *)failed;
}

static unsigned walked;
static int walk(const char *path, const struct stat *st, int type, struct FTW *at) {
  if (at->level == 0) walked = st->st_mode & 07777;
  return 0;
}

int main(int argc, char **argv) {
  if (argc > 2 && !strcmp(argv[2], "mode")) {
    struct stat a, b, c, d, e;
    struct statx x;
    char names[512];
    int fd = open(argv[1], O_RDONLY);
    stat(argv[1], &a);
    lstat(argv[1], &b);
    fstat(fd, &c);
    fstatat(fd, "", &d, AT_EMPTY_PATH);
    syscall(SYS_fstat, fd, &e);
    statx(AT_FDCWD, argv[1], 0, STATX_BASIC_STATS, &x);
    nftw(argv[1], walk, 8, FTW_PHYS);
    printf("%o %o %o %o %o %o %o %d\n", a.st_mode & 07777, b.st_mode & 07777, c.st_mode & 07777, d.st_mode & 07777, e.st_mode & 07777,
           x.stx_mode & 07777, walked, (int)listxattr(argv[1], names, sizeof(names)));
    return 0;
  }
  // each mode that is set is the mode there is, whatever others do with the folder
  if (argc > 2 && !strcmp(argv[2], "chmod")) {
    static const mode_t modes[] = {0555, 04755, 0500, 0755, 04555, 0};
    long wrong = 0;
    for (int i = 0; i < atoi(argv[3]); i++) {
      struct stat st;
      int fd = open(argv[1], O_PATH);
      wrong += (i % 2 ? chmod(argv[1], modes[i % 6]) : fchmodat(AT_FDCWD, argv[1], modes[i % 6], 0)) != 0;
      wrong += stat(argv[1], &st) != 0 || (st.st_mode & 07777) != modes[i % 6];
      close(fd);
    }
    printf("%ld\n", wrong);
    return 0;
  }
  // with no descriptor left: what cannot be told or made safely fails, and does not wait for one
  if (argc > 2 && !strcmp(argv[2], "full")) {
    struct stat st;
    struct statx x;
    int last = -1, fd;
    while ((fd = open("/", O_PATH)) >= 0) last = fd;
    alarm(10);
    int a = stat(argv[1], &st) == 0 ? 0 : errno;
    int b = statx(AT_FDCWD, argv[1], 0, STATX_BASIC_STATS, &x) == 0 ? 0 : errno;
    int c = chmod(argv[1], 0700) == 0 ? 0 : errno;
    int d = chmod(argv[1], 04755) == 0 ? 0 : errno;
    int o = chown(argv[1], 42, -1) == 0 ? 0 : errno;
    close(last);
    int e = stat(argv[1], &st) == 0 ? 0 : errno;
    printf("%d %d %d %d %d %d %o\n", a, b, c, d, o, e, st.st_mode & 07777);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "swap")) {
    long failed = 0;
    for (int i = 0; i < 20000; i++) failed += renameat2(AT_FDCWD, argv[1], AT_FDCWD, argv[3], RENAME_EXCHANGE) != 0;
    printf("%ld\n", failed);
    return 0;
  }
  if (argc > 3 && !strcmp(argv[2], "watch-two")) {
    long other = 0, looks = 0;
    for (time_t end = time(NULL) + 4; time(NULL) < end; looks++) {
      struct stat st;
      other += lstat(argv[1], &st) != 0 || ((st.st_mode & 07777) != 0555 && (st.st_mode & 07777) != 0711);
    }
    printf("%ld %d\n", other, looks > 1000);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "loop")) {
    char name[64];
    int failed = 0;
    for (int i = 0; i < atoi(argv[3]); i++) {
      snprintf(name, sizeof(name), "%s/%d-%d", argv[1], (int)getpid(), i);
      int fd = open(name, O_WRONLY | O_CREAT, 0644);
      failed += fd < 0;
      if (fd >= 0) close(fd);
      failed += unlink(name) != 0;
    }
    printf("%d\n", failed);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "watch")) {
    struct stat st;
    long other = 0, looks = 0;
    for (time_t end = time(NULL) + 4; time(NULL) < end; looks++) other += stat(argv[1], &st) != 0 || (st.st_mode & 07777) != 0555;
    printf("%ld %d\n", other, looks > 1000);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "chown")) {
    pthread_t group;
    long failed = 0;
    void *other;
    folder = argv[1];
    pthread_barrier_init(&together, NULL, 2);
    pthread_create(&group, NULL, set_owner, (void *)1);
    failed = (long)set_owner(NULL);
    pthread_join(group, &other);
    printf("%ld\n", failed + (long)other);
    return 0;
  }
  if (argc > 2 && !strcmp(argv[2], "owners")) {
    char name[64];
    struct stat st;
    for (int i = 0; i < 800; i++) {
      snprintf(name, sizeof(name), "%s/f%d", argv[1], i);
      if (stat(name, &st) || st.st_uid != 1234 || st.st_gid != 5678) printf("%s %d:%d ", name, st.st_uid, st.st_gid);
    }
    return 0;
  }
  if (chdir(argv[1]) != 0) return 1;
  int fd = open("made", O_WRONLY | O_CREAT, 0644);
  printf("%d ", fd >= 0 ? 0 : errno);
  if (fd >= 0) close(fd);
  printf("%d ", unlink("old") == 0 ? 0 : errno);
  printf("%d ", mkdir("dir", 0755) == 0 ? 0 : errno);
  printf("%d\n", rename("made", "renamed") == 0 ? 0 : errno);
  return 0;
}
"""


GO = """package main

import (
	"fmt"
	"os"
	"probe/deep"
	"syscall"
	"time"
	"unsafe"
)

var path [256]byte
var found syscall.Stat_t

func modes(name string) [3]uint32 {
	var a, b syscall.Stat_t
	syscall.Stat(name, &a)
	fd, _ := syscall.Open(name, syscall.O_RDONLY, 0)
	syscall.Fstat(fd, &b)
	syscall.Close(fd)
	var x [256]byte
	p, _ := syscall.BytePtrFromString(name)
	at := -100
	syscall.Syscall6(291, uintptr(at), uintptr(unsafe.Pointer(p)), 0, 0x7ff, uintptr(unsafe.Pointer(&x[0])), 0)
	return [3]uint32{a.Mode & 07777, b.Mode & 07777, uint32(x[28]) | uint32(x[29]&15)<<8}
}

func main() {
	name := os.Args[1]
	switch os.Args[2] {
	case "mode":
		m := modes(name)
		fmt.Printf("%o %o %o\\n", m[0], m[1], m[2])
	case "watch":
		other, looks := 0, 0
		for end := time.Now().Add(4 * time.Second); time.Now().Before(end); looks++ {
			if modes(name) != [3]uint32{0555, 0555, 0555} {
				other++
			}
		}
		fmt.Println(other, looks > 1000)
	case "full":
		var st syscall.Stat_t
		last := -1
		for {
			fd, err := syscall.Open("/", 0x200000, 0)
			if err != nil {
				break
			}
			last = fd
		}
		a, _ := syscall.Stat(name, &st).(syscall.Errno)
		b, _ := syscall.Chmod(name, 0700).(syscall.Errno)
		c, _ := syscall.Chmod(name, 04755).(syscall.Errno)
		syscall.Close(last)
		d, _ := syscall.Stat(name, &st).(syscall.Errno)
		os.Stdout.WriteString(fmt.Sprintf("%d %d %d %d %o\\n", int(a), int(b), int(c), int(d), st.Mode&07777))
	case "chmod":
		wrong := 0
		for i := 0; i < 1500; i++ {
			mode := []uint32{0555, 04755, 0500, 0755, 04555}[i%5]
			var err error
			if fd, e := syscall.Open(name, syscall.O_RDONLY, 0); i%2 == 0 && e == nil {
				err = syscall.Fchmod(fd, mode)
				syscall.Close(fd)
			} else {
				syscall.Close(fd)
				err = syscall.Chmod(name, mode)
			}
			if m := modes(name); err != nil || m != [3]uint32{mode, mode, mode} {
				wrong++
			}
		}
		fmt.Println(wrong)
	case "deep":
		// not on the stack, which moves as it grows
		copy(path[:], name)
		at := -100
		used := deep.Used(79, uintptr(at), uintptr(unsafe.Pointer(&path)), uintptr(unsafe.Pointer(&found)))
		fmt.Println(found.Mode&syscall.S_IFMT == syscall.S_IFDIR, used)
	}
}
"""

# How much of the stack below it a system call writes to: more than Go keeps free there is another's
DEEP = """#include "textflag.h"

TEXT ·call(SB),NOSPLIT,$0-48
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

TEXT ·used(SB),0,$8192-40
\tMOVD\t$0x5a5a5a5a5a5a5a5a, R9
\tMOVD\tRSP, R10
\tADD\t$64, R10, R11
\tADD\t$8000, R10, R12
fill:
\tMOVD\tR9, (R11)
\tADD\t$8, R11
\tCMP\tR12, R11
\tBLT\tfill
\tMOVD\ttrap+0(FP), R0
\tMOVD\ta1+8(FP), R1
\tMOVD\ta2+16(FP), R2
\tMOVD\ta3+24(FP), R3
\tADD\t$8000, RSP, R4
\tMOVD\tR10, 48(R4)
\tMOVD\tR4, RSP
\tMOVD\tR0, 8(RSP)
\tMOVD\tR1, 16(RSP)
\tMOVD\tR2, 24(RSP)
\tMOVD\tR3, 32(RSP)
\tCALL\t·call(SB)
\tMOVD\tRSP, R4
\tSUB\t$8000, R4, R4
\tMOVD\tR4, RSP
\tMOVD\t$0x5a5a5a5a5a5a5a5a, R9
\tADD\t$64, R4, R11
\tADD\t$8000, R4, R12
look:
\tMOVD\t(R11), R5
\tCMP\tR9, R5
\tBNE\tdone
\tADD\t$8, R11
\tCMP\tR12, R11
\tBLT\tlook
done:
\tSUB\tR11, R12, R5
\tMOVD\tR5, ret+32(FP)
\tRET
"""

LAUNCHER = "#include <unistd.h>\nint main(int argc, char **argv) { execv(argv[1], argv + 1); return 1; }\n"


class NativeHookDirRightsTest(unittest.TestCase):
    """The programs are root: a read-only directory of the app's takes their names, and keeps its mode."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        if os.getuid() != 0 or not shutil.which("setpriv"):
            raise unittest.SkipTest("needs root, to run the program as another user")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name).resolve()
        tmp.chmod(0o755)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        cls.hook.chmod(0o755)
        (tmp / "program.c").write_text(PROGRAM)
        cls.program = tmp / "program"
        subprocess.run([cls.cc, "-O1", "-pthread", "-o", str(cls.program), str(tmp / "program.c")], check=True)
        cls.root = tmp / "root"
        cls.root.mkdir(mode=0o755)
        os.chown(cls.root, 65534, 65534)
        cls.go = None
        if shutil.which("go") and starts_programs(cls.cc):
            src = tmp / "src"
            (src / "deep").mkdir(parents=True)
            (src / "go.mod").write_text("module probe\n\ngo 1.19\n")
            (src / "main.go").write_text(GO)
            (src / "deep/deep.go").write_text("package deep\n\nfunc call(trap, a1, a2, a3 uintptr) (r1, r2 uintptr)\n\n"
                                              "func used(trap, a1, a2, a3 uintptr) int\n\n"
                                              "func Used(trap, a1, a2, a3 uintptr) int { return used(trap, a1, a2, a3) }\n")
            (src / "deep/deep_arm64.s").write_text(DEEP)
            cls.go = cls.root / "go-program"
            subprocess.run(["go", "build", "-o", str(cls.go), "."], cwd=src, check=True, env={
                **os.environ, "GOOS": "linux", "GOARCH": "arm64", "CGO_ENABLED": "0", "GOCACHE": str(tmp / "gocache"),
                "GOPATH": str(tmp / "gopath"), "GOFLAGS": "-buildvcs=false", "GOTOOLCHAIN": "local"})
            (tmp / "launcher.c").write_text(LAUNCHER)
            cls.launcher = tmp / "launcher"
            subprocess.run([cls.cc, "-O1", "-o", str(cls.launcher), str(tmp / "launcher.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def folder(self, name):
        folder = self.root / name
        folder.mkdir()
        os.chown(folder, 65534, 65534)
        (self.root / "var/lib").mkdir(parents=True, exist_ok=True)
        for d in ("var", "var/lib"):
            os.chown(self.root / d, 65534, 65534)
        return folder

    def start_go(self, *args, **env):
        if self.go is None:
            self.skipTest("no Go toolchain, or the kernel here cannot start an aarch64 program (no binfmt_misc)")
        return self.start(str(self.go), *args, program=self.launcher, **env)

    def start(self, *args, program=None, **env):
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root), **env}
        cmd = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"]
        cmd += [*self.prefix, *(a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v)))] if self.prefix else ["env", *("%s=%s" % e for e in env.items())]
        return subprocess.Popen([*cmd, str(program or self.program), *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)

    def shown(self, name):
        """The mode each way of asking gives the hooked programs, and the size of the list of attributes"""
        *modes, names = self.start(name, "mode").communicate(timeout=60)[0].split()
        self.assertEqual(names, "0")
        self.assertEqual(len(set(modes)), 1, modes)
        return int(modes[0], 8)

    @staticmethod
    def changes(folder, programs):
        """The modes a program without the hook sees while the others run, one after the other"""
        seen = [stat.S_IMODE(folder.stat().st_mode)]
        while any(p.poll() is None for p in programs):
            for _ in range(200):
                now = stat.S_IMODE(folder.stat().st_mode)
                if now != seen[-1]:
                    seen.append(now)
        return seen

    def test_a_program_without_the_hook_never_sees_a_mode_that_is_there_for_a_moment(self):
        folder = self.folder("seen")
        folder.chmod(0o555)
        loops = [self.start("/seen", "loop", "300") for _ in range(4)]
        self.assertEqual(self.changes(folder, loops), [0o555, 0o4755])
        self.assertEqual([p.communicate(timeout=60)[0] for p in loops], ["0\n"] * 4)
        loops = [self.start("/seen", "loop", "300")]
        self.assertEqual(self.changes(folder, loops), [0o4755])
        self.assertEqual(loops[0].communicate(timeout=60)[0], "0\n")
        self.assertEqual(self.shown("/seen"), 0o555)

    def test_programs_that_use_a_read_only_directory_at_once_all_can_and_it_keeps_its_mode(self):
        folder = self.folder("shared")
        folder.chmod(0o555)
        watching = self.start("/shared", "watch")
        loops = [self.start("/shared", "loop", "300") for _ in range(6)]
        self.assertEqual([p.communicate(timeout=60)[0] for p in loops], ["0\n"] * 6)
        self.assertEqual(watching.communicate(timeout=60)[0], "0 1\n")
        self.assertEqual(self.shown("/shared"), 0o555)

    def test_a_mode_that_is_set_is_the_mode_whatever_others_do_there(self):
        folder = self.folder("set")
        folder.chmod(0o555)
        loops = [self.start("/set", "loop", "1000000") for _ in range(3)]
        try:
            self.assertEqual(self.start("/set", "chmod", "3000").communicate(timeout=100)[0], "0\n")
        finally:
            for p in loops:
                p.kill()
                p.communicate()
        self.assertEqual(self.start("/set", "chmod", "6").communicate(timeout=60)[0], "0\n")

    def test_a_name_that_goes_to_another_folder_shows_the_mode_of_one_of_them(self):
        self.folder("two").chmod(0o755)
        for name, mode in (("two/a", 0o555), ("two/b", 0o711)):
            self.folder(name).chmod(mode)
        self.assertEqual(self.start("/two/a", "loop", "1").communicate(timeout=60)[0], "0\n")
        swapping, watching = self.start("/two/a", "swap", "/two/b"), self.start("/two/a", "watch-two", "")
        self.assertEqual(watching.communicate(timeout=60)[0], "0 1\n")
        self.assertEqual(swapping.communicate(timeout=60)[0], "0\n")

    def test_a_killed_program_leaves_the_mode_the_directory_had(self):
        folder = self.folder("killed")
        for i in range(40):
            folder.chmod(0o555)
            loop = self.start("/killed", "chmod" if i % 2 else "loop", "1000000")
            time.sleep(0.12 + i % 7 / 100)
            loop.kill()
            loop.communicate()
            if i % 2 == 0:
                self.assertEqual(self.shown("/killed"), 0o555)
        folder.chmod(0o555)
        self.assertEqual(self.start("/killed", "loop", "1").communicate(timeout=60)[0], "0\n")
        self.assertEqual(self.shown("/killed"), 0o555)
        self.assertEqual((self.root / "var/lib/droiddeck-lent").read_text(), "")

    def test_what_a_killed_program_was_giving_is_finished(self):
        folder = self.folder("noted")
        moved = self.folder("moved-since")
        notes = ""
        for d, path in ((folder, folder), (moved, self.root / "gone")):
            d.chmod(0o4755)
            st = d.stat()
            notes += "%d %d 555 4755 %s\n" % (st.st_dev, st.st_ino, path)
        lent = self.root / "var/lib/droiddeck-lent"
        lent.write_text(notes)
        os.chown(lent, 65534, 65534)
        self.assertEqual(self.shown("/noted"), 0o555)
        self.assertEqual(self.shown("/moved-since"), 0o555)
        self.assertEqual(os.getxattr(folder, "user.droiddeck.mode"), b"555 4755")
        self.assertEqual(self.start("/moved-since", "chmod", "6").communicate(timeout=60)[0], "0\n")
        lent.write_text("")

    def test_a_program_with_no_descriptor_left_is_told_so(self):
        folder = self.folder("full")
        folder.chmod(0o555)
        self.assertEqual(self.start("/full", "loop", "1").communicate(timeout=60)[0], "0\n")
        self.assertEqual(self.start("/full", "full").communicate(timeout=60)[0], "24 24 24 24 24 0 555\n")
        self.assertEqual(self.start_go("/full", "full").communicate(timeout=60)[0], "24 24 24 0 555\n")
        self.assertEqual(stat.S_IMODE(folder.stat().st_mode), 0o4755)

    def test_notes_that_were_being_moved_together_are_no_others(self):
        """A note is written as part of one page, and what is left after the last one is cut off or no line"""
        folders = [self.folder("moved%d" % i) for i in range(3)]
        notes = ""
        for i, d in enumerate(folders):
            d.chmod(0o4755)
            st = d.stat()
            notes += "%d %d 555 4755 %s\n" % (st.st_dev, st.st_ino, d if i % 2 else self.root / ("gone%d" % i))
        lent = self.root / "var/lib/droiddeck-lent"
        lent.write_text(notes)
        os.chown(lent, 65534, 65534)
        self.assertEqual([self.shown("/moved%d" % i) for i in range(3)], [0o555] * 3)
        self.assertEqual(len(lent.read_text().splitlines()), 2)
        lent.write_text("")

    def test_go_programs_see_the_mode_it_had(self):
        self.folder("go").chmod(0o555)
        watching = self.start_go("/go", "watch")
        loops = [self.start("/go", "loop", "300") for _ in range(4)]
        self.assertEqual([p.communicate(timeout=60)[0] for p in loops], ["0\n"] * 4)
        self.assertEqual(watching.communicate(timeout=60)[0], "0 true\n")
        self.assertEqual(self.start_go("/go", "mode").communicate(timeout=60)[0], "555 555 555\n")

    def test_a_mode_a_go_program_sets_is_the_mode_whatever_others_do_there(self):
        self.folder("goset").chmod(0o555)
        watching = self.start_go("/goset", "mode")
        watching.communicate(timeout=60)
        loops = [self.start("/goset", "loop", "1000000") for _ in range(3)]
        try:
            self.assertEqual(self.start_go("/goset", "chmod").communicate(timeout=100)[0], "0\n")
        finally:
            for p in loops:
                p.kill()
                p.communicate()
        self.assertEqual(self.shown("/goset"), 0o4555)

    def test_go_programs_keep_the_stack_below_them(self):
        self.folder("deep")
        shadow = self.root.with_name("shadow")
        (shadow / "a").mkdir(parents=True)
        os.chown(shadow / "a", 65534, 65534)
        phone = "ddphone-none|%s|/media/phone=a" % shadow
        for name, env in (("/deep", {}), ("/media/phone", {"DDNATV_PHONE_BRIDGE": phone})):
            found, used = self.start_go(name, "deep", **env).communicate(timeout=60)[0].split()
            self.assertEqual(found, "true", name)
            self.assertLess(int(used), 400, name)

    def test_a_folder_that_has_the_bit_of_its_own_shows_it(self):
        self.folder("own").chmod(0o4755)
        self.assertEqual(self.shown("/own"), 0o4755)

    def test_a_user_and_a_group_set_at_once_are_both_kept(self):
        folder = self.folder("owned")
        for i in range(800):
            (folder / ("f%d" % i)).write_text("x")
            os.chown(folder / ("f%d" % i), 65534, 65534)
            (folder / ("f%d" % i)).chmod(0o444 if i % 2 else 0o000)
        self.assertEqual(self.start("/owned", "chown").communicate(timeout=60)[0], "0\n")
        self.assertEqual(self.start("/owned", "owners").communicate(timeout=60)[0], "")
        self.assertEqual({(folder / ("f%d" % i)).stat().st_mode & 0o7777 for i in range(800)}, {0o1644, 0o1600})
        self.assertEqual([self.start("/owned/f%d" % i, "mode").communicate(timeout=60)[0].split()[0] for i in range(2)], ["0", "444"])

    def test_a_read_only_directory_keeps_its_mode(self):
        folder = self.folder("photos")
        (folder / "old").write_text("x")
        os.chown(folder / "old", 65534, 65534)
        folder.chmod(0o555)
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root)}
        cmd = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"]
        if self.prefix:
            cmd += list(self.prefix) + [a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v))]
            env = dict(os.environ)
        else:
            env = {**os.environ, **env}
        result = subprocess.run(cmd + [str(self.program), "/photos"], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout, "0 0 0 0\n", result)
        self.assertEqual(sorted(p.name for p in folder.iterdir()), ["dir", "renamed"])
        self.assertEqual(self.shown("/photos"), 0o555)


if __name__ == "__main__":
    unittest.main()
