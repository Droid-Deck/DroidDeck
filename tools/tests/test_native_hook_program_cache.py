import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import time
import unittest

from tools.tests.test_usr2_preload import runner, starts_programs

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "later")) {
    char buf[PATH_MAX];
    puts("started");
    fflush(stdout);
    getchar();
    ssize_t n = readlink("/proc/self/exe", buf, sizeof(buf) - 1);
    buf[n > 0 ? n : 0] = 0;
    puts(buf);
    return 0;
  }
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

# its end far beyond its code's reach (a branch reaches 128 MiB)
FAR = r"""
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <unistd.h>

static char big[300 << 20];

int main(int argc, char **argv) {
  char buf[PATH_MAX], other[PATH_MAX], pid[64];
  ssize_t n = readlink("/proc/self/exe", buf, sizeof(buf) - 1);
  buf[n > 0 ? n : 0] = 0;
  snprintf(pid, sizeof(pid), "/proc/%d/exe", (int)getpid());
  ssize_t m = readlink(pid, other, sizeof(other) - 1);
  other[m > 0 ? m : 0] = 0;
  errno = 0;
  ssize_t none = readlink("/proc/self/exe", buf + PATH_MAX - 1, 0);
  int none_errno = errno;
  char *volatile bad = (char *)8;
  errno = 0;
  ssize_t fault = readlink("/proc/self/exe", bad, 100);
  big[argc] = 1;
  printf("%s %s %zd %d %zd %d\n", buf, other, none, none_errno, fault, errno);
  return big[0];
}
"""

# 32-bit ARM, in ARM code: readlink and readlinkat as glibc and musl make them; set_robust_list first,
# for the hook to make a copy
ARM = r"""
.syntax unified
.arm
.globl _start
_start:
  movw r7, #338
  svc #0
  adr r0, self
  ldr r1, =buf
  mov r2, #256
  mov r7, #85
  svc #0
  bl out
  mvn r0, #99
  adr r1, self
  ldr r2, =buf
  mov r3, #256
  movw r7, #332
  svc #0
  bl out
  mov r0, #0
  mov r7, #1
  svc #0
out:
  push {r4, r7, lr}
  mov r2, r0
  ldr r1, =buf
  mov r0, #1
  mov r7, #4
  svc #0
  adr r1, nl
  mov r2, #1
  mov r0, #1
  mov r7, #4
  svc #0
  pop {r4, r7, pc}
self: .asciz "/proc/self/exe"
nl: .ascii "\n"
.ltorg
.bss
buf: .space 256
"""

# Thumb code: glibc's (the number in ip, the call made by __libc_do_syscall), r7 set just before the
# svc and with an instruction between, and musl's (the number in another register)
THUMB = r"""
.syntax unified
.thumb
.globl _start
.thumb_func
_start:
  movw r7, #338
  svc #0
  ldr r0, =self
  ldr r1, =buf
  mov.w r2, #256
  mov.w ip, #85
  bl __libc_do_syscall
  bl out
  mvn r0, #99
  ldr r1, =self
  ldr r2, =buf
  mov.w r3, #256
  movw ip, #332
  bl __libc_do_syscall
  bl out
  ldr r0, =self
  ldr r1, =buf
  mov.w r2, #256
  movs r7, #85
  svc #0
  bl out
  ldr r1, =self
  ldr r2, =buf
  mov.w r3, #256
  movw r7, #332
  mvn r0, #99
  svc #0
  bl out
  ldr r0, =self
  ldr r1, =buf
  mov.w r2, #256
  movs r3, #85
  mov r4, r7
  mov r7, r3
  svc #0
  mov r7, r4
  bl out
  movs r0, #0
  movs r7, #1
  svc #0
.thumb_func
out:
  push {r4, r7, lr}
  mov r2, r0
  ldr r1, =buf
  movs r0, #1
  movs r7, #4
  svc #0
  ldr r1, =nl
  movs r2, #1
  movs r0, #1
  movs r7, #4
  svc #0
  pop {r4, r7, pc}
.thumb_func
__libc_do_syscall:
  push {r7, lr}
  mov r7, ip
  svc #0
  pop {r7, pc}
.ltorg
self: .asciz "/proc/self/exe"
nl: .ascii "\n"
.bss
buf: .space 256
"""


def loads(path):
    """The loadable segments of an ELF: (address, size in memory, flags)."""
    data = path.read_bytes()
    wide = data[4] == 2
    phoff = int.from_bytes(data[32:40] if wide else data[28:32], "little")
    phnum = int.from_bytes(data[56:58] if wide else data[44:46], "little")
    size = 56 if wide else 32
    out = []
    for i in range(phnum):
        e = data[phoff + size * i:phoff + size * (i + 1)]
        if int.from_bytes(e[0:4], "little") != 1:
            continue
        if wide:
            out.append((int.from_bytes(e[16:24], "little"), int.from_bytes(e[40:48], "little"), int.from_bytes(e[4:8], "little")))
        else:
            out.append((int.from_bytes(e[8:12], "little"), int.from_bytes(e[20:24], "little"), int.from_bytes(e[24:28], "little")))
    return out


def without_notes(data):
    data = bytearray(data)
    wide = data[4] == 2
    phoff = int.from_bytes(data[32:40] if wide else data[28:32], "little")
    phnum = int.from_bytes(data[56:58] if wide else data[44:46], "little")
    for i in range(phnum):
        at = phoff + (56 if wide else 32) * i
        if int.from_bytes(data[at:at + 4], "little") == 4:
            data[at:at + 4] = (0).to_bytes(4, "little")
    return bytes(data)


def ndk_clang():
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or Path.home() / "Android/Sdk")
    for ndk in sorted((sdk / "ndk").glob("*"), reverse=True):
        clang = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
        if clang.exists():
            return str(clang)
    return shutil.which("clang")


def runs(program):
    """Whether this machine runs `program`: a 32-bit ARM one needs a kernel or a registered emulator for it"""
    try:
        return subprocess.run([str(program)], capture_output=True).returncode == 0
    except OSError:
        return False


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
        (tmp / "far.c").write_text(FAR)
        cls.far = tmp / "far"
        subprocess.run([cls.cc, "-O1", "-static", "-o", str(cls.far), str(tmp / "far.c")], check=True, capture_output=True)
        cls.arm = {}
        clang = ndk_clang()
        for name, source in (("arm", ARM), ("thumb", THUMB)):
            (tmp / f"{name}.S").write_text(source)
            built = clang and subprocess.run([clang, "--target=armv7a-linux-gnueabihf", "-nostdlib", "-static", "-no-pie", "-fuse-ld=lld",
                                              "-o", str(tmp / name), str(tmp / f"{name}.S")], capture_output=True)
            if built and built.returncode == 0 and runs(tmp / name):
                cls.arm[name] = tmp / name
        cls.root = tmp / "root"
        (cls.root / "usr/bin").mkdir(parents=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def command(self, program, *args):
        if not starts_programs(self.cc):
            self.skipTest("the kernel here cannot start an aarch64 program (no binfmt_misc)")
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook)}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", f"{key}={value}")]
        else:
            cmd = []
            env.update(hook_env)
        return cmd + [str(self.launcher), str(program), *args], env

    def start(self, program, *args):
        cmd, env = self.command(program, *args)
        return subprocess.run(cmd, env=env, capture_output=True, text=True, timeout=120)

    def cache_entries(self, program):
        st = program.stat()
        cache = self.root / "var/cache/droiddeck-programs"
        return sorted(p for p in cache.glob("%x-%x-*" % (st.st_dev, st.st_ino)) if not p.name.endswith((".src", ".exe"))) if cache.is_dir() else []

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
        program.write_bytes(without_notes(self.static.read_bytes()))
        program.chmod(0o755)
        link = self.root / "usr/bin/b-link"
        link.symlink_to("somewhere/else")
        result = self.start(program, "exe", str(link))
        self.assertEqual(result.stdout.split(), [str(program), "somewhere/else", "4", str(program)], result)

    def far_program_knows_its_own_path(self, program):
        program.chmod(0o755)
        result = self.start(program)
        # readlink with no room says EINVAL, into memory that is not there EFAULT, as for the program
        self.assertEqual(result.stdout.split(), [str(program), str(program), "-1", "22", "-1", "14"], result)
        entries = self.cache_entries(program)
        self.assertEqual(len(entries), 1, entries)
        segments = loads(entries[0])
        data = [s for s in segments if s[2] & 2]
        added = [s for s in segments if s not in loads(program)]
        # the code it was given is between its segments, where its calls reach it
        self.assertTrue(any(v < data[0][0] for v, _, _ in added), segments)
        return segments

    def test_a_static_program_whose_end_its_calls_do_not_reach_knows_its_own_path(self):
        program = self.root / "usr/bin/static-far"
        shutil.copy2(self.far, program)
        self.far_program_knows_its_own_path(program)

    def test_a_static_program_without_a_note_whose_end_its_calls_do_not_reach_knows_its_own_path(self):
        program = self.root / "usr/bin/static-far-no-note"
        program.write_bytes(without_notes(self.far.read_bytes()))
        segments = self.far_program_knows_its_own_path(program)
        # and the table of its segments, with the new ones, in another
        self.assertEqual(len(segments), len(loads(program)) + 2, segments)

    def arm_program_knows_its_own_path(self, name, lines):
        if name not in self.arm:
            self.skipTest("no 32-bit ARM compiler and runner")
        for kind, data in (("", self.arm[name].read_bytes()), ("-no-note", without_notes(self.arm[name].read_bytes()))):
            program = self.root / f"usr/bin/{name}{kind}"
            program.write_bytes(data)
            program.chmod(0o755)
            result = self.start(program)
            self.assertEqual(result.stdout.split("\n"), [str(program)] * lines + [""], result)
            entries = self.cache_entries(program)
            # run from a copy, which the kernel names
            self.assertEqual([e.name.endswith(".none") for e in entries], [False], entries)
            self.assertGreater(len(loads(entries[0])), len(loads(program)))

    def test_a_32_bit_arm_program_knows_its_own_path(self):
        self.arm_program_knows_its_own_path("arm", 2)

    def test_a_32_bit_thumb_program_knows_its_own_path_however_its_library_asks(self):
        self.arm_program_knows_its_own_path("thumb", 5)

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

    def test_a_program_changed_while_it_runs_still_knows_its_own_path(self):
        program = self.root / "usr/bin/static-updating"
        shutil.copy2(self.static, program)
        cmd, env = self.command(program, "later")
        with subprocess.Popen(cmd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as running:
            self.assertEqual(running.stdout.readline(), "started\n")
            [first] = self.cache_entries(program)
            new = program.with_name("static-updating.new")
            new.write_bytes(self.static.read_bytes() + b"\0" * 16)
            new.chmod(0o755)
            # written in place, as an update that keeps the file: the copy made of it before goes once it has ended
            program.write_bytes(new.read_bytes())
            self.assertEqual(self.start(program).stdout, "ran\n")
            self.assertTrue(first.exists())
            self.assertEqual(running.communicate("\n", timeout=60)[0], str(program) + "\n")
        program.write_bytes(new.read_bytes() + b"\0" * 16)
        self.assertEqual(self.start(program).stdout, "ran\n")
        self.assertFalse(first.exists())
        self.assertFalse(Path(str(first) + ".exe").is_symlink())

    def test_links_of_copies_that_are_gone_are_removed(self):
        program = self.root / "usr/bin/static-links"
        shutil.copy2(self.static, program)
        self.start(program)
        [first] = self.cache_entries(program)
        link = Path(str(first) + ".exe")
        with open(program, "ab") as f:
            f.write(b"\0" * 16)
        self.start(program)
        self.assertFalse(link.is_symlink())
        # one whose copy a killed program had already taken out
        link.symlink_to(program)
        with open(program, "ab") as f:
            f.write(b"\0" * 16)
        self.start(program)
        self.assertFalse(link.is_symlink())

    def test_programs_started_at_once_while_they_are_replaced_all_run(self):
        programs = [self.root / ("usr/bin/static-busy%d" % i) for i in range(2)]
        for program in programs:
            shutil.copy2(self.static, program)
        failed, done = [], threading.Event()

        def start(program):
            while not done.is_set():
                result = self.start(program)
                if result.stdout != "ran\n":
                    failed.append(result)

        def replace():
            for n in range(1, 400):
                program = programs[n % len(programs)]
                new = program.with_name("new")
                new.write_bytes(self.static.read_bytes() + b"\0" * 16 * n)
                new.chmod(0o755)
                new.rename(program)
                time.sleep(0.01)
            done.set()

        threads = [threading.Thread(target=start, args=(p,)) for p in programs * 6] + [threading.Thread(target=replace)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(failed, [])

    def test_a_copy_that_cannot_be_made_leaves_the_link_another_uses(self):
        program = self.root / "usr/bin/static-shared"
        shutil.copy2(self.static, program)
        self.start(program)
        [copy] = self.cache_entries(program)
        link, source = Path(str(copy) + ".exe"), Path(str(copy) + ".src")
        copy.unlink()
        source.unlink()
        source.mkdir()
        self.assertEqual(self.start(program).stdout, "ran\n")
        self.assertFalse(copy.exists())
        self.assertEqual(os.readlink(link), str(program))
        source.rmdir()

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
