import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "app/src/main/cpp/fakeinput_steam.cpp"
RING_MAGIC = 0x46494252
DESCRIPTION_MAGIC = 0x46495544
HEADER = 64
EVENT = 24
CAPACITY = 4096
DESCRIPTION = 1824
MISSED_OVERLAP = 6
ATTEMPTS = 3

# The program's connect() and fork handler stand in for libddsession, which takes its own locks in
# both. Its fork handler is registered after fakeinput's, so it runs first, as it does in Steam.
PROGRAM = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static pthread_mutex_t other = PTHREAD_MUTEX_INITIALIZER;
static int armed, sending, forking, calling_fork, missed, fd;
static short effect;
static pid_t main_tid;

static void other_prepare(void) {
  pthread_mutex_lock(&other);
  __atomic_store_n(&forking, 1, __ATOMIC_RELEASE);
}
static void other_parent(void) { pthread_mutex_unlock(&other); }
static void other_child(void) { pthread_mutex_init(&other, NULL); }

static int wait_for(int *flag, int tries) {
  for (int i = 0; i < tries && !__atomic_load_n(flag, __ATOMIC_ACQUIRE); i++) usleep(10000);
  return __atomic_load_n(flag, __ATOMIC_ACQUIRE);
}

static int main_waits_on_lock(void) {
  char path[64], syscall_line[256];
  snprintf(path, sizeof(path), "/proc/self/task/%d/syscall", (int)main_tid);
  int f = open(path, O_RDONLY);
  if (f < 0) return 0;
  ssize_t n = read(f, syscall_line, sizeof(syscall_line) - 1);
  close(f);
  if (n <= 0) return 0;
  syscall_line[n] = 0;
  char *end;
  long nr = strtol(syscall_line, &end, 10);
  return end != syscall_line && nr == SYS_futex;
}

// The send overlaps the fork once the fork handlers have started, or once fork() waits on a lock before them.
static int wait_for_fork(void) {
  for (int i = 0; i < 100; i++) {
    if (__atomic_load_n(&forking, __ATOMIC_ACQUIRE)) return 1;
    if (__atomic_load_n(&calling_fork, __ATOMIC_ACQUIRE) && main_waits_on_lock()) return 1;
    usleep(10000);
  }
  return 0;
}

int connect(int s, const struct sockaddr *addr, socklen_t len) {
  static int (*real)(int, const struct sockaddr *, socklen_t);
  static const char rumble_name[] = "\0droiddeck-rumble";
  if (!real) real = dlsym(RTLD_NEXT, "connect");
  const struct sockaddr_un *unix_addr = (const struct sockaddr_un *)addr;
  if (addr->sa_family != AF_UNIX || len != offsetof(struct sockaddr_un, sun_path) + sizeof(rumble_name) - 1 ||
      memcmp(unix_addr->sun_path, rumble_name, sizeof(rumble_name) - 1) != 0)
    return real(s, addr, len);
  if (__atomic_load_n(&armed, __ATOMIC_ACQUIRE)) {
    __atomic_store_n(&sending, 1, __ATOMIC_RELEASE);
    if (!wait_for_fork()) __atomic_store_n(&missed, 1, __ATOMIC_RELEASE);
    pthread_mutex_lock(&other);
    pthread_mutex_unlock(&other);
  }
  // CI runs test_fakeinput_rumble_stop beside this test, and it listens on the same abstract name.
  errno = ECONNREFUSED;
  return -1;
}

static void *rumble(void *unused) {
  struct input_event play;
  memset(&play, 0, sizeof(play));
  play.type = EV_FF;
  play.code = effect;
  play.value = 1;
  if (write(fd, &play, sizeof(play)) != sizeof(play)) _exit(3);
  return unused;
}

int main(void) {
  main_tid = getpid();
  fd = open("/dev/input/event16", O_RDWR | O_NONBLOCK);
  if (fd < 0) return 1;
  struct ff_effect ff;
  memset(&ff, 0, sizeof(ff));
  ff.id = -1;
  ff.type = FF_RUMBLE;
  ff.u.rumble.strong_magnitude = 40000;
  if (ioctl(fd, EVIOCSFF, &ff) < 0) return 2;
  effect = ff.id;
  pthread_atfork(other_prepare, other_parent, other_child);
  __atomic_store_n(&armed, 1, __ATOMIC_RELEASE);
  pthread_t thread;
  pthread_create(&thread, NULL, rumble, NULL);
  if (!wait_for(&sending, 500)) return 5;
  __atomic_store_n(&calling_fork, 1, __ATOMIC_RELEASE);
  pid_t child = fork();
  if (child == 0) _exit(0);
  if (child < 0 || waitpid(child, NULL, 0) != child) return 4;
  pthread_join(thread, NULL);
  return __atomic_load_n(&missed, __ATOMIC_ACQUIRE) ? MISSED_OVERLAP : 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("g++") and shutil.which("gcc"), "needs Linux, gcc and g++")
class FakeinputForkLockTest(unittest.TestCase):
    def test_a_fork_while_a_rumble_is_sent_does_not_deadlock_with_another_preloads_fork_lock(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            library = path / "libfakeinput.so"
            subprocess.run(["g++", "-shared", "-fPIC", "-O2", "-Wno-attributes", "-pthread", "-std=c++17",
                            "-static-libstdc++", "-static-libgcc", "-Wl,--exclude-libs,ALL", "-o", str(library),
                            str(SOURCE), "-ldl"], check=True)
            (path / "program.c").write_text(PROGRAM)
            subprocess.run(["gcc", "-rdynamic", "-pthread", f"-DMISSED_OVERLAP={MISSED_OVERLAP}", "-o",
                            str(path / "program"), str(path / "program.c"), "-ldl"], check=True)
            hooks = path / "hooks"
            hooks.mkdir()
            (hooks / "event16").touch()
            ring = bytearray(HEADER + CAPACITY * EVENT + DESCRIPTION)
            struct.pack_into("<IIIIQQQ", ring, 0, RING_MAGIC, 2, EVENT, CAPACITY, 0, 0, 0)
            struct.pack_into("<IiHHHHI80s", ring, HEADER + CAPACITY * EVENT, DESCRIPTION_MAGIC, os.getpid(),
                             3, 0x28de, 0x11ff, 1, 16, b"Microsoft X-Box 360 pad 0")
            (hooks / ".uinput-event16").write_bytes(bytes(ring))
            env = dict(os.environ, LD_PRELOAD=str(library), FAKE_EVDEV_DIR=str(hooks), FAKE_EVDEV_VIBRATION="1")
            for _ in range(ATTEMPTS):
                try:
                    run = subprocess.run([str(path / "program")], env=env, capture_output=True, timeout=15)
                except subprocess.TimeoutExpired:
                    self.fail("fork and the rumble send deadlocked")
                if run.returncode != MISSED_OVERLAP:
                    break
            self.assertNotEqual(run.returncode, MISSED_OVERLAP, "the rumble send never overlapped the fork")
            self.assertEqual(run.returncode, 0, run.stderr)


if __name__ == "__main__":
    unittest.main()
