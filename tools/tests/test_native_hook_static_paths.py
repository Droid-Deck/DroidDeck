from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest

from tools.tests.test_native_hook_go_identity import HOOK_BUILD, LAUNCHER
from tools.tests.test_usr2_preload import runner

PROGRAM = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static int found(void) {
  struct stat st;
  return stat("/etc/only-in-root", &st) == 0;
}

static volatile sig_atomic_t handled;

static void on_signal(int sig) {
  (void)sig;
  handled += found();
}

static void *worker(void *arg) {
  long good = 0;
  (void)arg;
  for (int i = 0; i < 300; i++) good += found();
  return (void *)good;
}

static void files(void) {
  char text[64] = "", link[256] = "", cwd[256] = "";
  int fd = open("/etc/only-in-root", O_RDONLY);
  ssize_t n = read(fd, text, sizeof(text) - 1);
  printf("open=%.*s\n", (int)(n > 0 ? n : 0), text);
  close(fd);
  printf("stat=%d\n", found());
  printf("access=%d\n", access("/etc/only-in-root", R_OK));
  int missing = access("/etc/not-there", F_OK), error = errno;
  printf("missing=%d,%d\n", missing, error);
  n = readlink("/etc/link", link, sizeof(link) - 1);
  printf("readlink=%.*s\n", (int)(n > 0 ? n : 0), link);
  printf("chdir=%d\n", chdir("/etc"));
  printf("getcwd=%s\n", getcwd(cwd, sizeof(cwd)) ? cwd : "none");
  fd = syscall(SYS_openat, AT_FDCWD, "/etc/only-in-root", O_RDONLY);
  printf("syscall=%d\n", fd >= 0);
  close(fd);
  if (chdir("/") != 0) return;
  printf("short=%d\n", getcwd(cwd, 2) ? !strcmp(cwd, "/") : -errno);
  if (chdir("/etc") != 0) return;
  printf("shorter=%d\n", getcwd(cwd, 4) ? 1 : -errno);
  printf("getpid=%d\n", syscall(SYS_getpid) == getpid());
  printf("mkdir=%d\n", mkdir("/tmp/made", 0755));
}

static void threads(void) {
  pthread_t t[8];
  long good = 0;
  struct sigaction sa = {.sa_handler = on_signal, .sa_flags = SA_RESTART};
  sigaction(SIGUSR1, &sa, NULL);
  for (int i = 0; i < 8; i++) pthread_create(&t[i], NULL, worker, NULL);
  for (int i = 0; i < 20; i++) raise(SIGUSR1);
  for (int i = 0; i < 8; i++) {
    void *r;
    pthread_join(t[i], &r);
    good += (long)r;
  }
  printf("threads=%ld signals=%d\n", good, (int)handled);
  fflush(stdout);
  pid_t child = fork();
  if (child == 0) _exit(found() ? 5 : 6);
  int status = 0;
  waitpid(child, &status, 0);
  printf("fork=%d\n", WEXITSTATUS(status));
}

static int opening;

static void *open_waits(void *arg) {
  (void)arg;
  __atomic_fetch_add(&opening, 1, __ATOMIC_SEQ_CST);
  int fd = open("/tmp/pipe", O_RDONLY);
  return (void *)(long)(fd >= 0);
}

static int spawned(char **args) {
  pid_t child;
  int status = 1;
  if (posix_spawn(&child, "/usr/bin/tool", NULL, NULL, args, environ) != 0) return 0;
  waitpid(child, &status, 0);
  return status == 0;
}

static void waiting(char **args) {
  enum { WAITING = 70 };
  pthread_t t[WAITING];
  int spawns = 0, opened = 0, status = 0;
  alarm(60);
  if (mkfifo("/tmp/pipe", 0600) != 0) return;
  for (int i = 0; i < WAITING; i++) pthread_create(&t[i], NULL, open_waits, NULL);
  while (__atomic_load_n(&opening, __ATOMIC_SEQ_CST) < WAITING) usleep(1000);
  usleep(300000);
  fprintf(stderr, "stat=%d\n", found());
  for (int i = 0; i < 70; i++) spawns += spawned(args);
  fprintf(stderr, "spawns=%d\n", spawns);
  pid_t child = fork();
  if (child == 0) _exit(found() && spawned(args) ? 5 : 6);
  waitpid(child, &status, 0);
  fprintf(stderr, "fork=%d\n", WEXITSTATUS(status));
  int fd = open("/tmp/pipe", O_RDWR);
  for (int i = 0; i < WAITING; i++) {
    void *r;
    pthread_join(t[i], &r);
    opened += (int)(long)r;
  }
  close(fd);
  fprintf(stderr, "opened=%d stat=%d\n", opened, found());
}

static void on_timer(int sig) {
  int kept = errno;
  (void)sig;
  handled += access("/etc/not-there", F_OK) != 0;
  errno = kept;
}

int main(int argc, char **argv) {
  char *args[] = {"called-as", "a b", NULL};
  const char *mode = argc > 1 ? argv[1] : "";
  setvbuf(stdout, NULL, _IOLBF, 0);
  if (!strcmp(mode, "files")) files();
  if (!strcmp(mode, "threads")) threads();
  if (!strcmp(mode, "exec")) {
    execve("/usr/bin/tool", args, environ);
    printf("exec=%d\n", errno);
  }
  if (!strcmp(mode, "exec-here")) {
    if (chdir("/usr/bin") == 0) execve("tool", args, environ);
    printf("exec=%d\n", errno);
  }
  if (!strcmp(mode, "exec-self")) {
    execve("/proc/self/exe", args, environ);
    printf("exec=%d\n", errno);
  }
  if (!strcmp(mode, "exec-missing")) {
    execve("/usr/bin/not-there", args, environ);
    printf("exec=%d stat=%d\n", errno, found());
  }
  if (!strcmp(mode, "exec-denied")) {
    execve("/usr/bin/denied", args, environ);
    printf("exec=%d stat=%d\n", errno, found());
  }
  if (!strcmp(mode, "exec-data")) {
    execve("/usr/bin/data", args, environ);
    printf("data=%d\n", errno);
    execve("/usr/bin", args, environ);
    printf("folder=%d stat=%d\n", errno, found());
    execve("/usr/bin/orphan", args, environ);
    printf("orphan=%d\n", errno);
    execve("/usr/bin/stub", args, environ);
    printf("stub=%d\n", errno);
  }
  if (!strcmp(mode, "waiting")) waiting(args);
  if (!strcmp(mode, "exec-signals")) {
    struct sigaction sa = {.sa_handler = on_timer, .sa_flags = SA_RESTART};
    struct itimerval every = {{0, 100}, {0, 100}};
    int wrong = 0;
    sigaction(SIGALRM, &sa, NULL);
    setitimer(ITIMER_REAL, &every, NULL);
    for (int i = 0; i < 20000; i++) wrong += execve("/usr/bin/denied", args, environ) != -1 || errno != EACCES;
    memset(&every, 0, sizeof(every));
    setitimer(ITIMER_REAL, &every, NULL);
    printf("wrong=%d signals=%d\n", wrong, handled > 20);
  }
  if (!strcmp(mode, "spawn-many")) {
    int good = 0;
    for (int i = 0; i < 80; i++) {
      pid_t child;
      int status = 1;
      if (posix_spawn(&child, "/usr/bin/tool", NULL, NULL, args, environ) == 0) waitpid(child, &status, 0);
      good += status == 0 && found();
    }
    fprintf(stderr, "many=%d\n", good);
    return good == 80 ? 0 : 1;
  }
  if (!strcmp(mode, "spawn")) {
    pid_t child;
    int status = 0, rc = posix_spawn(&child, "/usr/bin/tool", NULL, NULL, args, environ);
    if (rc == 0) waitpid(child, &status, 0);
    printf("spawn=%d,%d stat=%d\n", rc, WEXITSTATUS(status), found());
  }
  return 0;
}
"""

PRELOADER = r"""
void _start(void) {
  register long nr __asm__("x8") = 56;
  register long a0 __asm__("x0") = -100;
  register const char *a1 __asm__("x1") = "/etc/only-in-root";
  register long a2 __asm__("x2") = 0;
  __asm__ volatile("svc #0" : "+r"(a0) : "r"(nr), "r"(a1), "r"(a2) : "memory");
  register long nr2 __asm__("x8") = 94;
  a0 = a0 < 0;
  __asm__ volatile("svc #0" : : "r"(nr2), "r"(a0));
  __builtin_unreachable();
}
"""

FAILING_WRITES = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <stdlib.h>
#include <stdlib.h>
#include <sys/syscall.h>
#include <unistd.h>

static int writes;
ssize_t pwrite(int fd, const void *buf, size_t len, off_t off) {
  if (off == 64 && len >= 56 && !getenv("SHORT_WRITES")) {
    syscall(SYS_pwrite64, fd, buf, len / 112 * 56, off);
    errno = EIO;
    return -1;
  }
  if (len == 4 && getenv("SHORT_WRITES") && ++writes >= 3) {
    syscall(SYS_pwrite64, fd, buf, 2, off);
    errno = EIO;
    return -1;
  }
  return syscall(SYS_pwrite64, fd, buf, len, off);
}
ssize_t pwrite64(int fd, const void *buf, size_t len, off_t off) { return pwrite(fd, buf, len, off); }
"""

SPAWNER = r"""
#include <errno.h>
#include <spawn.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
extern char **environ;
int main(int argc, char **argv) {
  pid_t child;
  if (argc > 2 && !strcmp(argv[1], "spawn")) printf("%d\n", posix_spawn(&child, argv[2], NULL, NULL, argv + 2, environ));
  else {
    execve(argv[2], argv + 2, environ);
    printf("%d\n", errno);
  }
  return 0;
}
"""

RECORDER = """#!/bin/sh
echo "self=$0"
for a in "$@"; do echo "arg=$a"; done
"""


class NativeHookStaticPathsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None or not cls.prefix:
            raise unittest.SkipTest("no aarch64 compiler and emulator")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "launcher.c").write_text(LAUNCHER)
        (tmp / "program.c").write_text(PROGRAM)
        (tmp / "preloader.c").write_text(PRELOADER)
        cls.launcher = tmp / "launcher"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.launcher), str(tmp / "launcher.c")], check=True)
        for name, source, flags in (("spawner", SPAWNER, []), ("failing.so", FAILING_WRITES, ["-shared", "-fPIC"])):
            (tmp / f"{name}.c").write_text(source)
            subprocess.run([cls.cc, "-O1", *flags, "-o", str(tmp / name), str(tmp / f"{name}.c")], check=True)
        cls.spawner, cls.failing = tmp / "spawner", tmp / "failing.so"
        cls.built = {}
        for kind, flag in (("static", "-static"), ("static-pie", "-static-pie")):
            cls.built[kind] = tmp / f"built-{kind}"
            subprocess.run([cls.cc, "-O2", flag, "-pthread", "-o", str(cls.built[kind]), str(tmp / "program.c")], check=True)
        cls.preloader = tmp / "preloader"
        subprocess.run([cls.cc, "-O2", "-static", "-nostdlib", "-ffreestanding", "-o", str(cls.preloader),
                        str(tmp / "preloader.c")], check=True)
        cls.child_exec = subprocess.run([*cls.prefix, str(cls.launcher), str(cls.preloader)]).returncode == 1

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def setUp(self):
        folder = tempfile.TemporaryDirectory(dir=self.tmp.name)
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name) / "root"
        for name in ("etc", "tmp", "usr/bin", "usr/lib/aarch64-linux-gnu"):
            (self.root / name).mkdir(parents=True)
        (self.root / "bin").symlink_to("usr/bin")
        (self.root / "usr/bin/sh").symlink_to("/bin/sh")
        (self.root / "etc/only-in-root").write_text("inside")
        (self.root / "etc/link").symlink_to("/etc/only-in-root")
        self.ldso = self.root / "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"
        for name in (self.ldso, self.root / "usr/bin/bash", self.root / "usr/bin/tool"):
            name.write_text(RECORDER)
            name.chmod(0o755)

    def install(self, source, tail=b"", name="program"):
        program = self.root / "usr/bin" / name
        program.write_bytes(source.read_bytes() + tail)
        program.chmod(0o755)
        return program

    def start(self, program, *args, errors=subprocess.DEVNULL, **extra):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("DDNATV_", "LD_"))}
        guest = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook), **extra}
        emulator = [*self.prefix, *(part for k, v in guest.items() for part in ("-E", f"{k}={v}"))]
        for command in ([str(self.launcher), str(program), *args], [str(program), *args]):
            ran = subprocess.run([*emulator, *command], stdin=subprocess.DEVNULL, text=True,
                                 stdout=subprocess.PIPE, stderr=errors, env=env, timeout=120)
            if self.child_exec:
                break
        self.last = ran.stdout
        return ran

    def each_kind(self):
        return [self.install(source, name=kind) for kind, source in self.built.items()]

    def test_files_are_found_in_the_root(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                made = self.root / "tmp/made"
                if made.exists():
                    made.rmdir()
                ran = self.start(program, "files")
                self.assertEqual(ran.stdout.splitlines(), [
                    "open=inside", "stat=1", "access=0", "missing=-1,2", "readlink=/etc/only-in-root", "chdir=0",
                    "getcwd=/etc", "syscall=1", "short=1", "shorter=-34", "getpid=1", "mkdir=0"])
                self.assertTrue(made.is_dir())

    def test_threads_signals_and_forks_see_the_root(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertEqual(self.start(program, "threads").stdout.splitlines(), ["threads=2400 signals=20", "fork=5"])

    def test_other_programs_are_started_through_the_linker(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                lines = self.start(program, "exec").stdout.splitlines()
                self.assertEqual(lines[0], f"self={self.ldso}")
                self.assertEqual(lines[-3:], ["arg=called-as", "arg=/usr/bin/tool", "arg=a b"])

    def test_a_name_without_a_folder_is_the_file_in_the_current_one(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                lines = self.start(program, "exec-here").stdout.splitlines()
                self.assertEqual(lines[0], f"self={self.ldso}")
                self.assertEqual(lines[-3:], ["arg=called-as", "arg=./tool", "arg=a b"])

    def test_a_program_that_starts_itself_again_goes_through_the_linker(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                lines = self.start(program, "exec-self").stdout.splitlines()
                self.assertEqual(lines[0], f"self={self.ldso}")
                self.assertEqual(lines[-3:], ["arg=called-as", f"arg={program}", "arg=a b"])

    def test_a_missing_program_is_reported(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertEqual(self.start(program, "exec-missing").stdout.splitlines(), ["exec=2 stat=1"])

    def test_a_program_that_may_not_be_run_is_reported(self):
        denied = self.root / "usr/bin/denied"
        denied.write_text(RECORDER)
        denied.chmod(0o644)
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertEqual(self.start(program, "exec-denied").stdout.splitlines(), ["exec=13 stat=1"])

    def test_a_file_that_is_no_program_is_reported(self):
        data = self.root / "usr/bin/data"
        data.write_text("echo hello\n")
        data.chmod(0o755)
        orphan = self.root / "usr/bin/orphan"
        orphan.write_text("#! /usr/bin/not-there -x\n")
        orphan.chmod(0o755)
        stub = self.root / "usr/bin/stub"
        stub.write_bytes(b"\x7fELF")
        stub.chmod(0o755)
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertEqual(self.start(program, "exec-data").stdout.splitlines(),
                                 ["data=8", "folder=13 stat=1", "orphan=2", "stub=8"])

    def test_calls_go_on_while_many_threads_wait_in_theirs(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                pipe = self.root / "tmp/pipe"
                if pipe.exists():
                    pipe.unlink()
                self.assertEqual(self.start(program, "waiting", errors=subprocess.STDOUT).stdout.splitlines()[-1:],
                                 ["opened=70 stat=1"])
                lines = [line for line in self.last.splitlines() if line.startswith(("stat=", "spawns=", "fork="))]
                self.assertEqual(lines, ["stat=1", "spawns=70", "fork=5"])

    def test_a_program_left_half_changed_is_not_started(self):
        for way in ("exec", "spawn"):
            for program in self.each_kind():
                with self.subTest(way=way, kind=program.name):
                    before = program.read_bytes()
                    env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": f"{self.failing}:{self.hook}"}
                    emulator = [*self.prefix, *(part for k, v in env.items() for part in ("-E", f"{k}={v}"))]
                    ran = subprocess.run([*emulator, str(self.spawner), way, str(program), "files"], text=True,
                                         capture_output=True, timeout=60)
                    self.assertEqual(ran.stdout, "5\n")
                    self.assertNotEqual(program.read_bytes(), before)
                    self.assertIn("open=inside", self.start(program, "files").stdout)

    def test_a_program_left_half_restored_is_repaired(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertIn("open=inside", self.start(program, "files").stdout)
                env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": f"{self.failing}:{self.hook}", "DDNATV_NO_GOSYS": "1"}
                emulator = [*self.prefix, *(part for k, v in env.items() for part in ("-E", f"{k}={v}"))]
                ran = subprocess.run([*emulator, str(self.spawner), "exec", str(program), "files"], text=True,
                                     capture_output=True, timeout=60)
                self.assertEqual(ran.stdout, "5\n")
                self.assertIn("open=inside", self.start(program, "files").stdout)

    def without_added_code(self, kind):
        plain = self.install(self.built[kind], name=kind + "-plain")
        self.start(plain, "files", DDNATV_NO_GOSYS="1")
        self.assertNotIn(b"CXLIBEND", plain.read_bytes())
        return plain.read_bytes()

    def test_a_program_with_a_half_written_instruction_is_not_started(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": f"{self.failing}:{self.hook}", "SHORT_WRITES": "1"}
                emulator = [*self.prefix, *(part for k, v in env.items() for part in ("-E", f"{k}={v}"))]
                ran = subprocess.run([*emulator, str(self.spawner), "exec", str(program), "files"], text=True,
                                     capture_output=True, timeout=60)
                self.assertEqual(ran.stdout, "5\n")
                self.assertIn("open=inside", self.start(program, "files").stdout)
                self.start(program, "files", DDNATV_NO_GOSYS="1")
                self.assertEqual(program.read_bytes(), self.without_added_code(program.name))

    def test_a_marked_program_without_write_access_can_be_changed(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertIn("open=inside", self.start(program, "files").stdout)
                program.chmod(0o555)
                self.start(program, "files", DDNATV_NO_GOSYS="1")
                self.assertEqual(program.read_bytes(), self.without_added_code(program.name))
                self.assertEqual(program.stat().st_mode & 0o7777, 0o555)

    def test_a_signal_during_a_start_keeps_its_path(self):
        denied = self.root / "usr/bin/denied"
        denied.write_text(RECORDER)
        denied.chmod(0o644)
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertEqual(self.start(program, "exec-signals").stdout.splitlines(), ["wrong=0 signals=1"])

    def test_more_programs_than_slots_can_be_spawned(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.assertEqual(self.start(program, "spawn-many").returncode, 0)

    def headers(self, data):
        table, = struct.unpack_from("<Q", data, 32)
        count, = struct.unpack_from("<H", data, 56)
        return table, [struct.unpack_from("<I", data, table + 56 * i)[0] for i in range(count)]

    def test_headers_that_protect_the_program_are_kept(self):
        protecting = (0x6474E551, 0x6474E552, 0x6474E553)
        for program in self.each_kind():
            with self.subTest(program.name):
                before = [kind for kind in self.headers(program.read_bytes())[1] if kind in protecting]
                self.start(program, "files")
                self.assertIn(b"CXLIBEND", program.read_bytes())
                after = [kind for kind in self.headers(program.read_bytes())[1] if kind in protecting]
                self.assertEqual(after, before)

    def test_a_program_without_a_spare_header_is_left_alone(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                data = bytearray(program.read_bytes())
                table, kinds = self.headers(data)
                for i, kind in enumerate(kinds):
                    if kind in (0, 4):
                        struct.pack_into("<I", data, table + 56 * i, 0x6474E553)
                program.write_bytes(data)
                self.start(program, "files")
                self.assertNotIn(b"CXLIBEND", program.read_bytes())

    def test_programs_started_together_are_patched_once(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                with ThreadPoolExecutor(8) as pool:
                    ran = list(pool.map(lambda _: self.start(program, "files").stdout, range(8)))
                self.assertTrue(all("open=inside" in out for out in ran), ran)
                self.assertEqual(program.read_bytes().count(b"CXLIBEND"), 1)

    def test_spawned_programs_are_started_through_the_linker(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                lines = self.start(program, "spawn").stdout.splitlines()
                self.assertEqual(lines[0], f"self={self.ldso}")
                self.assertEqual(lines[-1], "spawn=0,0 stat=1")

    def test_a_second_start_changes_nothing(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.start(program, "files")
                first = program.read_bytes()
                self.assertIn(b"CXLIBEND", first)
                self.start(program, "files")
                self.assertEqual(program.read_bytes(), first)

    def test_a_copy_without_its_marker_is_not_changed_again(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.start(program, "files")
                first = program.read_bytes()
                copy = program.with_name(program.name + "-copy")
                copy.write_bytes(first)
                copy.chmod(0o755)
                self.assertIn("open=inside", self.start(copy, "files").stdout)
                self.assertEqual(copy.read_bytes(), first)

    def test_times_and_mode_are_kept(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                program.chmod(0o555)
                os.utime(program, ns=(10**18, 10**18))
                self.start(program, "files")
                self.assertIn(b"CXLIBEND", program.read_bytes())
                self.assertEqual(program.stat().st_mtime_ns, 10**18)
                self.assertEqual(program.stat().st_mode & 0o777, 0o555)

    def test_switching_it_off_restores_the_file(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.start(program, "files", DDNATV_NO_GOSYS="1")
                plain = program.read_bytes()
                self.assertNotIn(b"CXLIBEND", plain)
                copy = program.with_name(program.name + "-copy")
                copy.write_bytes(plain)
                copy.chmod(0o755)
                self.start(copy, "files")
                patched = copy.read_bytes()
                self.assertIn(b"CXLIBEND", patched)
                again = program.with_name(program.name + "-again")
                again.write_bytes(patched)
                again.chmod(0o755)
                self.start(again, "files", DDNATV_NO_GOSYS="1")
                self.assertEqual(again.read_bytes(), plain)

    def test_a_program_without_a_c_library_is_left_alone(self):
        program = self.install(self.preloader)
        before = program.read_bytes()
        self.start(program)
        self.assertEqual(program.read_bytes(), before)

    def test_a_program_with_data_behind_it_is_left_alone(self):
        program = self.install(self.built["static"], b"PAYLOAD" * 1000)
        self.start(program, "files")
        self.assertNotIn(b"CXLIBEND", program.read_bytes())
        self.assertTrue(program.read_bytes().endswith(b"PAYLOAD"))

    def test_a_dynamic_program_and_the_linker_are_left_alone(self):
        for source in (self.launcher, Path("/usr/aarch64-linux-gnu/lib/ld-linux-aarch64.so.1")):
            with self.subTest(source.name):
                program = self.install(source)
                self.start(program, "--help")
                self.assertNotIn(b"CXLIBEND", program.read_bytes())

    def test_the_load_segments_stay_in_order(self):
        for program in self.each_kind():
            with self.subTest(program.name):
                self.start(program, "files")
                data = program.read_bytes()
                table, = struct.unpack_from("<Q", data, 32)
                count, = struct.unpack_from("<H", data, 56)
                loads = [struct.unpack_from("<IIQQQQQQ", data, table + 56 * i) for i in range(count)]
                loads = [p for p in loads if p[0] == 1]
                starts = [p[3] for p in loads]
                self.assertEqual(starts, sorted(starts))
                for one, two in zip(loads, loads[1:]):
                    self.assertLessEqual(one[3] + one[6], two[3])
                for p in loads:
                    self.assertEqual(p[2] % p[7], p[3] % p[7])
                    self.assertNotEqual(p[1] & 3, 3)


if __name__ == "__main__":
    unittest.main()
