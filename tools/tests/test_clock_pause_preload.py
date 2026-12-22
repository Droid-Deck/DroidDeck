import os
from pathlib import Path
import queue
import re
import shlex
import shutil
import struct
import subprocess
import tempfile
import threading
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"


def clock_reset_command(control):
    script = (PRELOAD.parent / "overlay/usr/local/bin/droiddeck-session").read_text()
    start = script.index('if [ -z "${DD_INSIDE:-}" ]; then\n  if [ "${DD_ZRAM:-0}"')
    end = script.index("\nfi", start) + len("\nfi")
    paths = {"/tmp/.dd-clock": shlex.quote(str(control)),
             "/tmp/.dd-zram": shlex.quote(str(control.parent / "zram"))}
    pattern = "|".join(re.escape(token) for token in paths)
    return 'DD_INSIDE=; DD_ZRAM=0; ' + re.sub(pattern, lambda match: paths[match.group(0)], script[start:end])

PROGRAM = r"""
#define _GNU_SOURCE
#include <linux/futex.h>
#include <pthread.h>
#include <semaphore.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <sys/timerfd.h>
#include <time.h>
#include <unistd.h>

static int64_t ns(clockid_t clock) {
  struct timespec ts;
  clock_gettime(clock, &ts);
  return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static struct timespec in(clockid_t clock, int64_t delay) {
  int64_t t = ns(clock) + delay;
  struct timespec ts = {(time_t)(t / 1000000000LL), (long)(t % 1000000000LL)};
  return ts;
}

static int64_t start;
static void begin(void) { start = ns(CLOCK_BOOTTIME); }
static void end(const char *name) { printf("%s %lld\n", name, (long long)((ns(CLOCK_BOOTTIME) - start) / 1000000LL)); }

static unsigned long long memory_probe(void) {
  static volatile unsigned char memory[4 * 1024 * 1024];
  unsigned long long checksum = 0;
  for (size_t i = 0; i < sizeof(memory); i += 4096) memory[i] = (unsigned char)(i / 4096 + 1);
  for (size_t i = 0; i < sizeof(memory); i += 4096) checksum += memory[i];
  return checksum;
}

int main(void) {
  const int64_t wait = 60000000LL;
  printf("gap %lld\n", (long long)((ns(CLOCK_BOOTTIME) - ns(CLOCK_MONOTONIC)) / 1000000LL));
  struct timespec raw;
  syscall(SYS_clock_gettime, CLOCK_MONOTONIC, &raw);
  printf("rawgap %lld\n", (long long)((ns(CLOCK_BOOTTIME) - ((int64_t)raw.tv_sec * 1000000000LL + raw.tv_nsec)) / 1000000LL));
  printf("memory %llu\n", memory_probe());
  if (getenv("CLOCK_PAUSE_WAIT")) { puts("ready"); fflush(stdout); getchar(); }
  if (getenv("CLOCK_PAUSE_WAIT")) {
    printf("livegap %lld\n", (long long)((ns(CLOCK_BOOTTIME) - ns(CLOCK_MONOTONIC)) / 1000000LL));
    printf("livememory %llu\n", memory_probe());
  }

  pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
  pthread_condattr_t attr;
  pthread_cond_t mono, real;
  pthread_condattr_init(&attr);
  pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
  pthread_cond_init(&mono, &attr);
  pthread_cond_init(&real, NULL);
  struct timespec ts;

  pthread_mutex_lock(&mutex);
  ts = in(CLOCK_MONOTONIC, wait); begin(); pthread_cond_timedwait(&mono, &mutex, &ts); end("cond_mono");
  ts = in(CLOCK_REALTIME, wait); begin(); pthread_cond_timedwait(&real, &mutex, &ts); end("cond_real");
  ts = in(CLOCK_MONOTONIC, wait); begin(); pthread_cond_clockwait(&real, &mutex, CLOCK_MONOTONIC, &ts); end("clockwait");
  pthread_mutex_unlock(&mutex);

  sem_t sem;
  sem_init(&sem, 0, 0);
  ts = in(CLOCK_MONOTONIC, wait); begin(); sem_clockwait(&sem, CLOCK_MONOTONIC, &ts); end("sem");

  ts = in(CLOCK_MONOTONIC, wait); begin(); clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL); end("nanosleep");

  int fd = timerfd_create(CLOCK_MONOTONIC, 0);
  struct itimerspec it = {{0, 0}, in(CLOCK_MONOTONIC, wait)};
  uint64_t ticks;
  timerfd_settime(fd, TFD_TIMER_ABSTIME, &it, NULL);
  begin(); if (read(fd, &ticks, sizeof(ticks)) < 0) ticks = 0; end("timerfd");

  static uint32_t word;
  ts = in(CLOCK_MONOTONIC, wait); begin();
  syscall(SYS_futex, &word, FUTEX_WAIT_BITSET | FUTEX_PRIVATE_FLAG, 0, &ts, NULL, FUTEX_BITSET_MATCH_ANY);
  end("futex");
  return 0;
}
"""

EARLY_LIBRARY = r"""
#include <pthread.h>
#include <time.h>

pthread_mutex_t early_lock = PTHREAD_MUTEX_INITIALIZER;

__attribute__((constructor)) static void early_start(void) {
  struct timespec ts;
  pthread_mutex_lock(&early_lock);
  clock_gettime(CLOCK_MONOTONIC, &ts);
  pthread_mutex_unlock(&early_lock);
}
"""

EARLY_PROGRAM = r"""
#define _GNU_SOURCE
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

extern pthread_mutex_t early_lock;

int open(const char *path, int flags, ...) {
  va_list args;
  va_start(args, flags);
  mode_t mode = (mode_t)va_arg(args, int);
  va_end(args);
  pthread_mutex_lock(&early_lock);
  pthread_mutex_unlock(&early_lock);
  return (int)syscall(SYS_openat, AT_FDCWD, path, flags, mode);
}

int main(void) {
  struct timespec mono, boot;
  clock_gettime(CLOCK_MONOTONIC, &mono);
  clock_gettime(CLOCK_BOOTTIME, &boot);
  printf("gap %lld\n", (long long)(((boot.tv_sec - mono.tv_sec) * 1000000000LL + boot.tv_nsec - mono.tv_nsec) / 1000000LL));
  return 0;
}
"""

NTSYNC_HEADER = r"""
#include <stdint.h>
#include <sys/ioctl.h>
struct ntsync_wait_args { uint64_t timeout, objs; uint32_t count, index, flags, owner, alert, pad; };
#define WAIT_ANY _IOWR('N', 0x82, struct ntsync_wait_args)
#define WAIT_ALL _IOWR('N', 0x83, struct ntsync_wait_args)
"""

# Stands in for the kernel: it waits on the real clocks and signals object 7 of a wait that names objects.
# Owner 2 finds it abandoned.
NTSYNC_KERNEL = NTSYNC_HEADER + r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdarg.h>
#include <time.h>

int ioctl(int fd, unsigned long request, ...) {
  int (*sleep_until)(clockid_t, int, const struct timespec *, struct timespec *) = dlsym(RTLD_NEXT, "clock_nanosleep");
  va_list ap;
  va_start(ap, request);
  struct ntsync_wait_args *args = va_arg(ap, void *);
  va_end(ap);
  if (request != WAIT_ANY && request != WAIT_ALL) { errno = ENOTTY; return -1; }
  if (args->count) {
    args->index = 7;
    if (args->owner != 2) return 0;
    errno = EOWNERDEAD;
    return -1;
  }
  struct timespec ts = {(time_t)(args->timeout / 1000000000ull), (long)(args->timeout % 1000000000ull)};
  sleep_until((args->flags & 1) ? CLOCK_REALTIME : CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
  errno = ETIMEDOUT;
  return -1;
}
"""

NTSYNC_PROGRAM = NTSYNC_HEADER + r"""
#include <errno.h>
#include <stdio.h>
#include <time.h>

static uint64_t ns(clockid_t clock) {
  struct timespec ts;
  clock_gettime(clock, &ts);
  return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void timed(const char *name, unsigned long request, clockid_t clock) {
  struct ntsync_wait_args args = {ns(clock) + 60000000ull, 0, 0, 0, clock == CLOCK_REALTIME, 1, 0, 0};
  uint64_t deadline = args.timeout, start = ns(CLOCK_BOOTTIME);
  int rc = ioctl(0, request, &args);
  int expired = rc == -1 && errno == ETIMEDOUT;
  printf("%s %llu\n", name, (unsigned long long)((ns(CLOCK_BOOTTIME) - start) / 1000000ull));
  printf("%s_ok %d\n", name, expired && args.timeout == deadline);
}

static void signaled(const char *name, unsigned long request, uint64_t timeout, uint32_t owner) {
  struct ntsync_wait_args args = {timeout, 0, 1, 0, 0, owner, 0, 0};
  int rc = ioctl(0, request, &args);
  int acquired = owner == 2 ? rc == -1 && errno == EOWNERDEAD : rc == 0;
  printf("%s_ok %d\n", name, acquired && args.index == 7 && args.timeout == timeout);
}

int main(void) {
  timed("any", WAIT_ANY, CLOCK_MONOTONIC);
  timed("all", WAIT_ALL, CLOCK_MONOTONIC);
  timed("wall", WAIT_ANY, CLOCK_REALTIME);
  signaled("any_signaled", WAIT_ANY, ns(CLOCK_MONOTONIC) + 60000000ull, 1);
  signaled("all_signaled", WAIT_ALL, ns(CLOCK_MONOTONIC) + 60000000ull, 1);
  signaled("any_abandoned", WAIT_ANY, ns(CLOCK_MONOTONIC) + 60000000ull, 2);
  signaled("all_abandoned", WAIT_ALL, ns(CLOCK_MONOTONIC) + 60000000ull, 2);
  signaled("forever", WAIT_ANY, UINT64_MAX, 1);
  return 0;
}
"""

SHIFT_MS = 10000


@unittest.skipUnless(shutil.which("cc"), "needs a C compiler")
class ClockPausePreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.dir = Path(cls.temp.name)
        cls.control = cls.dir / "clock"
        build = cls.dir / "build"
        build.mkdir()
        (build / "program.c").write_text(PROGRAM)
        cls.preload = build / "libddsession.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-Wall", "-pthread", "-DDD_CLOCK_ANY_ARCH",
                        '-DCP_CTL="%s"' % cls.control, "-o", str(cls.preload),
                        *map(str, sorted(PRELOAD.glob("*.c"))), "-ldl"], check=True)
        cls.shell = build / "plasmashell"
        subprocess.run(["cc", "-O2", "-pthread", "-o", str(cls.shell), str(build / "program.c")], check=True)
        cls.other = build / "kwin_wayland"
        shutil.copy(cls.shell, cls.other)
        (build / "early.c").write_text(EARLY_LIBRARY)
        (build / "early_program.c").write_text(EARLY_PROGRAM)
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-pthread", "-o", str(build / "libearly.so"),
                        str(build / "early.c")], check=True)
        cls.early = build / "early_program"
        subprocess.run(["cc", "-O2", "-pthread", "-o", str(cls.early), str(build / "early_program.c"),
                        "-L", str(build), "-learly", "-Wl,-rpath," + str(build)], check=True)
        (build / "kernel.c").write_text(NTSYNC_KERNEL)
        (build / "ntsync.c").write_text(NTSYNC_PROGRAM)
        cls.kernel = build / "libkernel.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-o", str(cls.kernel), str(build / "kernel.c"), "-ldl"], check=True)
        cls.ntsync = build / "ntsync"
        subprocess.run(["cc", "-O2", "-o", str(cls.ntsync), str(build / "ntsync.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def run_program(self, program, shift_ms, preload=True):
        self.control.write_bytes(struct.pack("<q", shift_ms * 1000000))
        env = dict(os.environ)
        if preload:
            env["LD_PRELOAD"] = str(self.preload)
        result = subprocess.run([str(program)], env=env, capture_output=True, text=True, check=True, timeout=30)
        return {name: int(value) for name, value in (line.split() for line in result.stdout.splitlines())}

    def test_the_shell_sees_monotonic_time_stopped_for_the_pause(self):
        plain = self.run_program(self.shell, 0)
        paused = self.run_program(self.shell, SHIFT_MS)
        self.assertAlmostEqual(paused["gap"] - plain["gap"], SHIFT_MS, delta=50)
        self.assertAlmostEqual(paused["rawgap"] - plain["rawgap"], SHIFT_MS, delta=50)

    def test_timed_waits_last_as_long_as_asked_after_a_pause(self):
        paused = self.run_program(self.shell, SHIFT_MS)
        for name in ("cond_mono", "cond_real", "clockwait", "sem", "nanosleep", "timerfd", "futex"):
            self.assertGreaterEqual(paused[name], 50, name)
            self.assertLess(paused[name], 1000, name)

    def test_kernel_ntsync_waits_last_as_long_as_asked_after_a_pause(self):
        for shift in (0, SHIFT_MS):
            self.control.write_bytes(struct.pack("<q", shift * 1000000))
            env = dict(os.environ, LD_PRELOAD=f"{self.preload}:{self.kernel}")
            result = subprocess.run([str(self.ntsync)], env=env, capture_output=True, text=True, check=True, timeout=60)
            waited = {name: int(value) for name, value in (line.split() for line in result.stdout.splitlines())}
            for name in ("any", "all", "wall"):
                self.assertGreaterEqual(waited[name], 50, (name, shift))
                self.assertLess(waited[name], 1000, (name, shift))
                self.assertEqual(waited[name + "_ok"], 1, (name, shift))
            for name in ("any_signaled", "all_signaled", "any_abandoned", "all_abandoned", "forever"):
                self.assertEqual(waited[name + "_ok"], 1, (name, shift))

    def test_clock_read_inside_a_library_constructor_does_not_reenter_the_program(self):
        plain = self.run_program(self.early, 0)
        paused = self.run_program(self.early, SHIFT_MS)
        self.assertAlmostEqual(paused["gap"] - plain["gap"], SHIFT_MS, delta=50)

    def test_program_without_preload_keeps_the_real_clock(self):
        plain = self.run_program(self.other, 0, preload=False)
        paused = self.run_program(self.other, SHIFT_MS, preload=False)
        self.assertAlmostEqual(paused["gap"], plain["gap"], delta=50)
        for name in ("cond_mono", "clockwait", "sem", "nanosleep", "timerfd", "futex"):
            self.assertGreaterEqual(paused[name], 50, name)
            self.assertLess(paused[name], 1000, name)

    def test_every_session_program_stops_monotonic_clock_and_keeps_memory_access(self):
        plain = self.run_program(self.other, 0)
        paused = self.run_program(self.other, SHIFT_MS)
        self.assertAlmostEqual(paused["gap"] - plain["gap"], SHIFT_MS, delta=50)
        self.assertAlmostEqual(paused["rawgap"] - plain["rawgap"], SHIFT_MS, delta=50)
        self.assertEqual(plain["memory"], 130560)
        self.assertEqual(paused["memory"], 130560)

    def test_running_session_program_observes_pause_offset_update(self):
        self.check_running_offset_update(False)

    def test_session_reset_preserves_live_guest_mapping(self):
        self.check_running_offset_update(True)

    def check_running_offset_update(self, reset):
        self.control.write_bytes(struct.pack("<q", 0))
        env = dict(os.environ)
        env["LD_PRELOAD"] = str(self.preload)
        env["CLOCK_PAUSE_WAIT"] = "1"
        with tempfile.TemporaryFile(mode="w+") as errors:
            process = subprocess.Popen([str(self.other)], env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       stderr=errors, text=True)
            lines = queue.Queue()

            def read_handshake():
                for _ in range(4):
                    line = process.stdout.readline()
                    lines.put(line)
                    if not line:
                        break

            threading.Thread(target=read_handshake, daemon=True).start()
            try:
                handshake = []
                for _ in range(4):
                    try:
                        line = lines.get(timeout=5)
                    except queue.Empty:
                        line = ""
                    if not line:
                        if process.poll() is None:
                            process.kill()
                        process.wait(timeout=5)
                        errors.seek(0)
                        self.fail(f"child handshake timed out or ended early (exit {process.returncode}): {errors.read()}")
                    handshake.append(line.strip())
                self.assertEqual(handshake[3], "ready")
                self.assertTrue(handshake[0].startswith("gap "))
                initial_gap = int(handshake[0].split()[1])
                rawgap = handshake[1]
                memory = handshake[2]
                self.assertTrue(rawgap.startswith("rawgap "))
                self.assertEqual(memory, "memory 130560")
                if reset:
                    inode = self.control.stat().st_ino
                    subprocess.run(["bash", "-c", clock_reset_command(self.control)],
                                   check=True, timeout=5)
                    self.assertEqual(self.control.stat().st_ino, inode)
                    self.assertEqual(self.control.read_bytes(), struct.pack("<q", 0))
                with self.control.open("r+b") as control:
                    control.write(struct.pack("<q", SHIFT_MS * 1000000))
                    control.flush()
                process.stdin.write("\n")
                process.stdin.flush()
                output, _ = process.communicate(timeout=5)
                errors.seek(0)
                self.assertEqual(process.returncode, 0, errors.read())
                values = dict(line.split() for line in output.splitlines())
                self.assertAlmostEqual(int(values["livegap"]) - initial_gap, SHIFT_MS, delta=50)
                self.assertEqual(int(values["livememory"]), 130560)
            finally:
                if process.poll() is None:
                    process.kill()
                    process.communicate()


class ClockResetCommandTest(unittest.TestCase):
    def test_reset_keeps_paths_with_spaces_and_shell_syntax_as_single_arguments(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            folder = root / "session dir; touch injected $(touch substituted) 'quoted'"
            folder.mkdir()
            control = folder / "clock"
            control.write_bytes(struct.pack("<q", 10_000_000_000) + b"tail")
            (folder / "zram").write_text("1")
            bystander = root / "session"
            bystander.write_text("keep")
            inode = control.stat().st_ino
            subprocess.run(["bash", "-c", clock_reset_command(control)], cwd=root, check=True, timeout=5)
            self.assertEqual(control.stat().st_ino, inode)
            self.assertEqual(control.read_bytes(), struct.pack("<q", 0) + b"tail")
            self.assertFalse((folder / "zram").exists())
            self.assertEqual(bystander.read_text(), "keep")
            self.assertEqual(sorted(path.name for path in root.iterdir()), sorted([folder.name, bystander.name]))

    def test_reset_does_not_rewrite_placeholders_inside_substituted_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            folder = root / "tmp/.dd-zram/$(touch injected)"
            folder.mkdir(parents=True)
            control = folder / "clock"
            control.write_bytes(struct.pack("<q", 10_000_000_000))
            (folder / "zram").write_text("1")
            inode = control.stat().st_ino
            subprocess.run(["bash", "-c", clock_reset_command(control)], cwd=root, check=True, timeout=5)
            self.assertEqual(control.stat().st_ino, inode)
            self.assertEqual(control.read_bytes(), struct.pack("<q", 0))
            self.assertFalse((folder / "zram").exists())
            self.assertEqual([path.name for path in root.iterdir()], ["tmp"])


if __name__ == "__main__":
    unittest.main()
