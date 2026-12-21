import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "exe")) {
    char buf[PATH_MAX], other[PATH_MAX], small[4];
    ssize_t n = readlink("/proc/self/exe", buf, sizeof(buf) - 1);
    buf[n > 0 ? n : 0] = 0;
    ssize_t m = readlink(argv[2], other, sizeof(other) - 1);
    other[m > 0 ? m : 0] = 0;
    ssize_t s = readlink("/proc/self/exe", small, sizeof(small));
    char *real = realpath("/proc/self/exe", NULL);
    printf("%s %s %zd %s\n", buf, other, s, real ? real : "-");
    return 0;
  }
  puts("ran");
  return 0;
}
"""

# write() and exit() only: nothing the hook patches
PLAIN = r"""
void _start(void) {
  register long x0 __asm__("x0") = 1;
  register const char *x1 __asm__("x1") = "ran\n";
  register long x2 __asm__("x2") = 4;
  register long x8 __asm__("x8") = 64;
  __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
  register long code __asm__("x0") = 0;
  register long nr __asm__("x8") = 93;
  __asm__ volatile("svc #0" : : "r"(code), "r"(nr));
  for (;;) {}
}
"""

LAUNCHER = r"""
#include <unistd.h>

int main(int argc, char **argv) {
  execv(argv[1], argv + 1);
  return 127;
}
"""


class NativeHookProgramCacheTest(unittest.TestCase):
    """A static program is patched in a copy in the rootfs' program cache, never in its own file."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "launcher.c").write_text(LAUNCHER)
        cls.launcher = tmp / "launcher"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.launcher), str(tmp / "launcher.c")], check=True)
        (tmp / "program.c").write_text(PROGRAM)
        cls.static = tmp / "static"
        built = subprocess.run([cls.cc, "-O1", "-static", "-o", str(cls.static), str(tmp / "program.c")], capture_output=True)
        if built.returncode != 0:
            raise unittest.SkipTest("no static aarch64 C library")
        (tmp / "plain.c").write_text(PLAIN)
        cls.plain = tmp / "plain"
        subprocess.run([cls.cc, "-O1", "-static", "-nostdlib", "-o", str(cls.plain), str(tmp / "plain.c")], check=True)
        cls.root = tmp / "root"
        (cls.root / "usr/bin").mkdir(parents=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def start(self, program, *args):
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook)}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        return subprocess.run(cmd + [str(self.launcher), str(program), *args], env=env, capture_output=True, text=True, timeout=120)

    def cache_entries(self, program):
        st = program.stat()
        cache = self.root / "var/cache/droiddeck-programs"
        return sorted(p for p in cache.glob("%x-%x-*" % (st.st_dev, st.st_ino)) if not p.name.endswith(".src")) if cache.is_dir() else []

    def test_a_static_program_runs_from_a_patched_copy(self):
        program = self.root / "usr/bin/static-tool"
        shutil.copy2(self.static, program)
        original = program.read_bytes()
        times = program.stat().st_mtime_ns
        self.assertEqual(self.start(program).stdout, "ran\n")
        self.assertEqual(program.read_bytes(), original)
        self.assertEqual(program.stat().st_mtime_ns, times)
        self.assertEqual(os.listxattr(program), [])
        entries = self.cache_entries(program)
        self.assertEqual(len(entries), 1, entries)
        copy = entries[0]
        self.assertFalse(copy.name.endswith(".none"))
        self.assertNotEqual(copy.read_bytes(), original)
        # the code that tells it its own path is added at its end
        self.assertGreater(len(copy.read_bytes()), len(original))
        # started again, the same copy serves
        self.assertEqual(self.start(program).stdout, "ran\n")
        self.assertEqual(self.cache_entries(program), [copy])

    def test_a_static_program_run_from_its_copy_knows_its_own_path(self):
        program = self.root / "usr/bin/static-whereami"
        shutil.copy2(self.static, program)
        link = self.root / "usr/bin/a-link"
        link.symlink_to("somewhere/else")
        result = self.start(program, "exe", str(link))
        self.assertEqual(result.stdout.split(), [str(program), "somewhere/else", "4", str(program)], result)
        self.assertEqual(len(self.cache_entries(program)), 1)

    def test_a_static_program_without_a_note_still_knows_its_own_path(self):
        program = self.root / "usr/bin/static-no-note"
        data = bytearray(self.static.read_bytes())
        phoff = int.from_bytes(data[32:40], "little")
        phnum = int.from_bytes(data[56:58], "little")
        for i in range(phnum):
            at = phoff + 56 * i
            if int.from_bytes(data[at:at + 4], "little") == 4:
                data[at:at + 4] = (0).to_bytes(4, "little")
        program.write_bytes(bytes(data))
        program.chmod(0o755)
        link = self.root / "usr/bin/b-link"
        link.symlink_to("somewhere/else")
        result = self.start(program, "exe", str(link))
        self.assertEqual(result.stdout.split(), [str(program), "somewhere/else", "4", str(program)], result)

    def test_a_static_program_without_its_exec_bits_is_not_run_from_a_copy(self):
        program = self.root / "usr/bin/static-no-x"
        shutil.copy2(self.static, program)
        program.chmod(0o644)
        result = self.start(program)
        self.assertEqual(result.returncode, 127, result)
        self.assertEqual(self.cache_entries(program), [])

    def test_a_changed_program_gets_a_new_copy_and_the_old_one_goes(self):
        program = self.root / "usr/bin/static-changing"
        shutil.copy2(self.static, program)
        self.start(program)
        [first] = self.cache_entries(program)
        with open(program, "ab") as f:
            f.write(b"\0" * 16)
        self.assertEqual(self.start(program).stdout, "ran\n")
        [second] = self.cache_entries(program)
        self.assertNotEqual(first, second)

    def test_copies_of_programs_that_are_gone_are_removed(self):
        gone = self.root / "usr/bin/static-gone"
        shutil.copy2(self.static, gone)
        self.start(gone)
        [copy] = self.cache_entries(gone)
        gone.unlink()
        other = self.root / "usr/bin/static-other"
        shutil.copy2(self.static, other)
        other.write_bytes(other.read_bytes() + b"\0")
        self.assertEqual(self.start(other).stdout, "ran\n")
        self.assertFalse(copy.exists())
        self.assertFalse(Path(str(copy) + ".src").exists())

    def test_a_program_rewritten_with_its_size_and_time_kept_gets_a_new_copy(self):
        program = self.root / "usr/bin/static-rewritten"
        shutil.copy2(self.static, program)
        self.start(program)
        [first] = self.cache_entries(program)
        st = program.stat()
        with open(program, "r+b") as f:
            f.seek(st.st_size - 1)
            f.write(b"\1")
        os.utime(program, ns=(st.st_atime_ns, st.st_mtime_ns))
        self.assertEqual(self.start(program).stdout, "ran\n")
        [second] = self.cache_entries(program)
        self.assertNotEqual(first, second)

    def test_a_program_with_nothing_to_patch_runs_as_it_is(self):
        program = self.root / "usr/bin/plain"
        shutil.copy2(self.plain, program)
        before = program.read_bytes()
        result = self.start(program)
        self.assertEqual(result.stdout, "ran\n", result)
        self.assertEqual(program.read_bytes(), before)
        self.assertEqual([e.name.endswith(".none") for e in self.cache_entries(program)], [True])


if __name__ == "__main__":
    unittest.main()
