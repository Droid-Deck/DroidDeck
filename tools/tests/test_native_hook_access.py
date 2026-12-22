import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "do")) {
    for (int i = 2; i < argc; i++) {
      char op = argv[i][0], *a = argv[i] + 2, *b = strchr(a, ':'), *c = NULL;
      if (b) { *b++ = 0; c = strchr(b, ':'); if (c) *c++ = 0; }
      struct stat st;
      struct statx sx;
      char v[64];
      int r = 0;
      switch (op) {
        case 'c': r = chown(a, (uid_t)atoi(b), (gid_t)atoi(c)); printf("%d ", r ? errno : 0); break;
        case 'l': r = lchown(a, (uid_t)atoi(b), (gid_t)atoi(c)); printf("%d ", r ? errno : 0); break;
        case 'f': { int fd = open(a, O_RDONLY); r = fchown(fd, (uid_t)atoi(b), (gid_t)atoi(c)); close(fd); printf("%d ", r ? errno : 0); break; }
        case 's': stat(a, &st); printf("%u:%u ", st.st_uid, st.st_gid); break;
        case 'L': lstat(a, &st); printf("%u:%u ", st.st_uid, st.st_gid); break;
        case 'x': statx(AT_FDCWD, a, AT_SYMLINK_NOFOLLOW, STATX_BASIC_STATS, &sx); printf("%u:%u ", sx.stx_uid, sx.stx_gid); break;
        case 'g': printf("%d:%d ", (int)getxattr(a, "user.droiddeck.owner", v, sizeof(v)), errno); break;
        case 'n': printf("%d ", (int)listxattr(a, v, sizeof(v))); break;
        case 'm': printf("%d ", rename(a, b) ? errno : 0); break;
        case 'k': printf("%d ", link(a, b) ? errno : 0); break;
      }
    }
    printf("\n");
    return 0;
  }
  if (argc > 1 && !strcmp(argv[1], "chown")) {
    for (int i = 2; i < argc; i++) printf("%d ", chown(argv[i], 0, 0) == 0 ? 0 : errno);
    printf("%d\n", fchown(1000, 0, 0) == 0 ? 0 : errno);
    return 0;
  }
  for (int i = 1; i < argc; i++) printf("%d ", access(argv[i], X_OK) == 0 ? 0 : errno);
  printf("\n");
  return 0;
}
"""


class NativeHookAccessTest(unittest.TestCase):
    """access(X_OK) without exec bits says yes only for what the hook starts anyway."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "program.c").write_text(PROGRAM)
        cls.program = tmp / "program"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.program), str(tmp / "program.c")], check=True)
        cls.root = tmp / "root"
        (cls.root / "usr/bin").mkdir(parents=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_program(self, *args, cwd=None, user=False, extra=None):
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root), **(extra or {})}
        cmd = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"] if user else []
        if self.prefix:
            cmd += list(self.prefix) + [a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v))]
        else:
            # for the program only: setpriv still changes the user as root
            cmd += ["env"] + ["%s=%s" % (k, v) for k, v in env.items()]
        run_env = dict(os.environ)
        return subprocess.run(cmd + [str(self.program), *args], env=run_env, capture_output=True, text=True, timeout=120, cwd=cwd)

    def test_chown_reports_files_that_are_not_there(self):
        own = self.root / "usr/bin/owned"
        own.write_text("x")
        result = self.run_program("chown", "/usr/bin/owned", "/usr/bin/missing")
        self.assertEqual(result.stdout.split(), ["0", "2", "9"], result)

    def test_owners_set_as_root_are_kept_and_shown(self):
        owned = self.root / "usr/bin/kept"
        owned.write_text("x")
        result = self.run_program("do", "c:/usr/bin/kept:42:43", "s:/usr/bin/kept", "x:/usr/bin/kept", "g:/usr/bin/kept",
                                  "n:/usr/bin/kept", "c:/usr/bin/kept:-1:0", "s:/usr/bin/kept")
        self.assertEqual(result.stdout.split(), ["0", "42:43", "42:43", "-1:61", "0", "0", "42:0"], result)
        self.assertEqual(os.getxattr(owned, "user.droiddeck.owner"), b"42:0")
        self.assertEqual(self.run_program("do", "m:/usr/bin/kept:/usr/bin/moved", "s:/usr/bin/moved").stdout.split(), ["0", "42:0"])
        result = self.run_program("do", "c:/usr/bin/moved:0:0", "s:/usr/bin/moved")
        self.assertEqual(result.stdout.split(), ["0", "0:0"], result)
        self.assertNotIn("user.droiddeck.owner", os.listxattr(self.root / "usr/bin/moved"))

    def user_files(self):
        if os.getuid() != 0 or not shutil.which("setpriv"):
            self.skipTest("needs root, to run the program as another user")
        for d in (Path(self.tmp.name), self.root, self.root / "usr", self.root / "usr/bin"):
            d.chmod(0o755)
        self.hook.chmod(0o755)
        self.program.chmod(0o755)
        home = self.root / "home"
        home.mkdir(exist_ok=True)
        os.chown(home, 65534, 65534)
        # the app's one user owns the rootfs on a phone, its records too
        (self.root / "var/lib").mkdir(parents=True, exist_ok=True)
        for d in [self.root / "var"] + list((self.root / "var").rglob("*")):
            os.lchown(d, 65534, 65534)
        return home

    def make(self, home, name, mode):
        f = home / name
        f.write_text("x")
        os.chown(f, 65534, 65534)
        f.chmod(mode)
        return f

    def test_owners_of_files_without_their_owner_s_rights_are_kept(self):
        home = self.user_files()
        ro = self.make(home, "read-only", 0o444)
        hidden = self.make(home, "unreadable", 0o600)
        result = self.run_program("do", "c:/home/read-only:42:43", "s:/home/read-only", "c:/home/unreadable:44:45", user=True)
        self.assertEqual(result.stdout.split(), ["0", "42:43", "0"], result)
        # its owner's rights are given to it for good, and the mode it had is kept and shown (hook/lend.c)
        self.assertEqual(ro.stat().st_mode & 0o7777, 0o1644)
        self.assertEqual(os.getxattr(ro, "user.droiddeck.mode"), b"444 1644")
        hidden.chmod(0)
        result = self.run_program("do", "s:/home/unreadable", "x:/home/unreadable", user=True)
        self.assertEqual(result.stdout.split(), ["44:45", "44:45"], result)
        # an ordinary user sees the kernel's owners, which it can change
        result = self.run_program("do", "s:/home/read-only", "c:/home/read-only:65534:65534", user=True, extra={"DDNATV_USER": "app"})
        self.assertEqual(result.stdout.split(), ["65534:65534", "0"], result)

    def test_an_emulated_hard_link_has_the_owner_of_its_file(self):
        home = self.user_files()
        # a file of another user, which the kernel does not link for this one (protected_hardlinks)
        theirs = home / "theirs"
        theirs.write_text("x")
        theirs.chmod(0o644)
        os.setxattr(theirs, "user.droiddeck.owner", b"42:43")
        (self.root / "var/lib/droiddeck-owners").mkdir(parents=True, exist_ok=True)
        os.chown(self.root / "var/lib/droiddeck-owners", 65534, 65534)
        result = self.run_program("do", "k:/home/theirs:/home/linked", "s:/home/linked", "c:/home/linked:50:51", "s:/home/theirs",
                                  user=True)
        self.assertEqual(result.stdout.split(), ["0", "42:43", "0", "50:51"], result)
        self.assertNotEqual(os.stat(home / "linked").st_ino, theirs.stat().st_ino)

    def test_a_symlink_keeps_its_own_owner(self):
        target = self.root / "usr/bin/pointed"
        target.write_text("x")
        link = self.root / "usr/bin/pointer"
        link.symlink_to("pointed")
        result = self.run_program("do", "l:/usr/bin/pointer:7:8", "L:/usr/bin/pointer", "s:/usr/bin/pointer",
                                  "m:/usr/bin/pointer:/usr/bin/pointer2", "L:/usr/bin/pointer2", "x:/usr/bin/pointer2")
        self.assertEqual(result.stdout.split(), ["0", "7:8", "0:0", "0", "7:8", "7:8"], result)
        # a link removed without the hook leaves its record, which the next link to take the inode does not get
        link2 = self.root / "usr/bin/pointer2"
        ino = os.lstat(link2).st_ino
        link2.unlink()
        link2.symlink_to("elsewhere")
        if os.lstat(link2).st_ino == ino:
            self.assertEqual(self.run_program("do", "L:/usr/bin/pointer2").stdout.split(), ["0:0"])

    def test_a_script_the_hook_does_not_start_needs_its_exec_bit(self):
        outside = Path(self.tmp.name) / "outside"
        outside.mkdir(exist_ok=True)
        script = outside / "script-no-x"
        script.write_text("#!/bin/sh\necho hi\n")
        script.chmod(0o644)
        result = self.run_program("script-no-x", cwd=outside)
        self.assertEqual(result.stdout.split(), ["13"], result)

    def test_files_without_exec_bits_in_bin(self):
        dynamic = self.root / "usr/bin/dynamic-no-x"
        shutil.copy(self.program, dynamic)
        dynamic.chmod(0o644)
        script = self.root / "usr/bin/script-no-x"
        script.write_text("#!/bin/sh\necho hi\n")
        script.chmod(0o644)
        data = self.root / "usr/bin/data-no-x"
        data.write_text("not a program\n")
        data.chmod(0o644)
        marked = self.root / "usr/bin/data-x"
        marked.write_text("not a program\n")
        marked.chmod(0o755)
        result = self.run_program("/usr/bin/dynamic-no-x", "/usr/bin/script-no-x", "/usr/bin/data-no-x", "/usr/bin/data-x")
        self.assertEqual(result.stdout.split(), ["0", "0", "13", "0"], result)


if __name__ == "__main__":
    unittest.main()
