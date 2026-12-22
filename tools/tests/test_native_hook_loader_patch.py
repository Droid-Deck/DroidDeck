from pathlib import Path
import os
import struct
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

LOADER_PATCH = Path(__file__).resolve().parents[1] / "nativeguest/hook/loader_patch.c"

HARNESS = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#define RENAME_EXCHANGE (1 << 1)
#define RENAME_NOREPLACE (1 << 0)
static char g_ddnatv_root[PATH_MAX];
static size_t g_ddnatv_root_len;
static void init_ddnatv_hook(void) {}
static int lent_present_stat(struct stat *st, int dirfd, const char *path, int flags) { (void)st, (void)dirfd, (void)path, (void)flags; return 0; }
#include "loader_patch.c"

int main(int argc, char **argv) {
  g_ddnatv_root_len = strlen(argv[1]);
  memcpy(g_ddnatv_root, argv[1], g_ddnatv_root_len + 1);
  if (argc == 3) {
    char first[PATH_MAX], second[PATH_MAX];
    int a = loader_temp_open(first, sizeof(first), argv[2], strlen(argv[2]), ".ddpatch", 0644);
    if (a < 0 || write(a, "first", 5) != 5) return 1;
    close(a);
    int b = loader_temp_open(second, sizeof(second), argv[2], strlen(argv[2]), ".ddpatch", 0644);
    if (b < 0 || write(b, "second", 6) != 6) return 1;
    close(b);
    printf("%s%c%s", first, 0, second);
    return 0;
  }
  if (argc == 5) {
    struct stat st;
    struct loader_sig expected, made;
    if (stat(argv[4], &st) != 0) return 1;
    loader_sig_of(&st, &expected);
    if (stat(argv[2], &st) != 0) return 1;
    loader_sig_of(&st, &made);
    printf("%d\n", loader_install(argv[2], argv[3], &expected, &made));
    return 0;
  }
  ddnatv_repatch_loader();
  printf("%d\n", g_loader_known_count);
  return 0;
}
"""

SVC = 0xD4000001
NOP = 0xD503201F
ENOSYS = 0x928004A0
MOV_X8 = lambda nr: 0xD2800008 | (nr << 5)

CODE = [
    MOV_X8(99), SVC,
    MOV_X8(293), NOP, SVC,
    MOV_X8(435), SVC,
    MOV_X8(63), SVC,
    0x52800000 | (0x542A << 5) | 1, 0x72A00000 | (0x802C << 5) | 1,
]
PATCHED = [
    MOV_X8(99), NOP,
    MOV_X8(293), NOP, ENOSYS,
    MOV_X8(435), ENOSYS,
    MOV_X8(63), SVC,
    0x52800000 | (0x5401 << 5) | 1, NOP,
]


def elf(words):
    code = struct.pack("<%dI" % len(words), *words)
    header = bytearray(64)
    header[0:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<HHIQQQIHHHHHH", header, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    phdr = struct.pack("<IIQQQQQQ", 1, 5, 120, 120, 120, len(code), len(code), 4)
    return bytes(header) + phdr + code


def words_of(path):
    data = path.read_bytes()[120:]
    return list(struct.unpack("<%dI" % (len(data) // 4), data))


class NativeHookLoaderPatchTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        (tmp / "harness.c").write_text(HARNESS)
        cls.harness = tmp / "harness"
        subprocess.run([cls.cc, "-O1", "-Wall", "-Wno-unused-function", "-I", str(LOADER_PATCH.parent), "-o", str(cls.harness),
                        str(tmp / "harness.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(dir=self.tmp.name))
        self.lib = self.root / "usr/lib/aarch64-linux-gnu"
        self.lib.mkdir(parents=True)
        (self.root / "etc/droiddeck").mkdir(parents=True)
        (self.lib / "ld-linux-aarch64.so.1").write_bytes(elf(CODE))
        (self.lib / "libc.so.6").write_bytes(elf(CODE))
        (self.lib / "libm.so.6").write_bytes(elf(CODE))
        os.symlink("aarch64-linux-gnu/ld-linux-aarch64.so.1", self.root / "usr/lib/ld-linux-aarch64.so.1")

    def run_hook(self):
        out = subprocess.run(list(self.prefix or []) + [str(self.harness), str(self.root)], capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        return int(out.stdout.strip())

    def test_a_replaced_loader_and_libc_answer_the_blocked_calls_again(self):
        mode = (self.lib / "libc.so.6").stat().st_mode
        self.assertEqual(2, self.run_hook())
        self.assertEqual(PATCHED, words_of(self.lib / "ld-linux-aarch64.so.1"))
        self.assertEqual(PATCHED, words_of(self.lib / "libc.so.6"))
        self.assertTrue((self.root / "usr/lib/ld-linux-aarch64.so.1").is_symlink())
        self.assertEqual(oct(mode), oct((self.lib / "libc.so.6").stat().st_mode))
        self.assertEqual([], [p.name for p in self.lib.iterdir() if ".ddpatch" in p.name])
        self.assertEqual(["loader-patched"], sorted(p.name for p in (self.root / "etc/droiddeck").iterdir()))

        inode = (self.lib / "libc.so.6").stat().st_ino
        stamp = (self.root / "etc/droiddeck/loader-patched").read_bytes()
        self.assertEqual(2, self.run_hook())
        self.assertEqual(inode, (self.lib / "libc.so.6").stat().st_ino)
        self.assertEqual(stamp, (self.root / "etc/droiddeck/loader-patched").read_bytes())

        fresh = self.lib / "libc.so.6.dpkg-new"
        fresh.write_bytes(elf(CODE))
        fresh.rename(self.lib / "libc.so.6")
        self.assertEqual(2, self.run_hook())
        self.assertEqual(PATCHED, words_of(self.lib / "libc.so.6"))

    def test_other_libraries_and_patched_files_are_left_alone(self):
        (self.lib / "libc.so.6").write_bytes(elf(PATCHED))
        before = (self.lib / "libc.so.6").stat()
        self.run_hook()
        after = (self.lib / "libc.so.6").stat()
        self.assertEqual((before.st_ino, before.st_mtime_ns), (after.st_ino, after.st_mtime_ns))
        self.assertEqual(CODE, words_of(self.lib / "libm.so.6"))

    def test_a_program_header_table_past_the_end_is_ignored(self):
        broken = bytearray(elf(CODE))
        struct.pack_into("<Q", broken, 32, 2**64 - 31)
        (self.lib / "libc.so.6").write_bytes(bytes(broken))
        self.assertEqual(2, self.run_hook())
        self.assertEqual(bytes(broken), (self.lib / "libc.so.6").read_bytes())
        self.assertEqual(PATCHED, words_of(self.lib / "ld-linux-aarch64.so.1"))

    def test_a_file_replaced_before_the_install_is_kept(self):
        opened = self.root / "opened"
        opened.write_bytes(b"opened")
        target = self.lib / "libc.so.6"
        target.write_bytes(b"newer")
        temp = self.lib / "libc.so.6.ddpatch.1"
        temp.write_bytes(b"patched")
        out = subprocess.run(list(self.prefix or []) + [str(self.harness), str(self.root), str(temp), str(target), str(opened)],
                             capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        self.assertEqual("0", out.stdout.strip())
        self.assertEqual(b"newer", target.read_bytes())
        self.assertEqual(b"opened", opened.read_bytes())
        self.assertFalse(temp.exists())

    def test_a_file_left_at_the_temp_name_is_never_deleted(self):
        target = self.lib / "libc.so.6"
        out = subprocess.run(list(self.prefix or []) + [str(self.harness), str(self.root), str(target)],
                             capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        first, second = out.stdout.split("\0")
        self.assertNotEqual(first, second)
        self.assertEqual(b"first", Path(first).read_bytes())
        self.assertEqual(b"second", Path(second).read_bytes())

    def test_a_root_without_a_loader_changes_nothing(self):
        for name in ("ld-linux-aarch64.so.1", "libc.so.6"):
            (self.lib / name).unlink()
        self.assertEqual(0, self.run_hook())
        self.assertFalse((self.root / "etc/droiddeck/loader-patched").exists())


if __name__ == "__main__":
    unittest.main()
