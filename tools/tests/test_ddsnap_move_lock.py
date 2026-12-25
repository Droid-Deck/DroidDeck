from pathlib import Path
import os
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
// Every write here is to the test's own memory.
#define VK_WRITEV(pid, local, remote) (memcpy((remote)->iov_base, (local)->iov_base, (local)->iov_len), (long)(local)->iov_len)
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>

static int32_t word[2];

static int64_t now(void) { return clock_ns(CLOCK_MONOTONIC) / 1000000; }

// Holds the move lock from another process: for `ms`, or until killed.
static pid_t hold(const char *path, int ms) {
  int ready[2];
  char c;
  assert(!pipe(ready));
  pid_t child = fork();
  if (!child) {
    // A failed assert must not leave it holding the test's output open.
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    int fd = open(path, O_RDONLY);
    assert(fd >= 0 && !flock(fd, LOCK_EX));
    assert(write(ready[1], "", 1) == 1);
    if (ms) usleep(ms * 1000); else pause();
    _exit(0);
  }
  assert(read(ready[0], &c, 1) == 1);
  close(ready[0]), close(ready[1]);
  return child;
}

static void release(pid_t holder) {
  kill(holder, SIGKILL);
  waitpid(holder, NULL, 0);
}

static int64_t rebuild(void) {
  word[0] = word[1] = 0;
  int64_t began = now();
  vk_rebuild_asked();
  assert(word[0] == 3 && word[1] == 5);
  return now() - began;
}

// How ddsnap ends when the shim in this process cannot be asked for its GPU state.
static int not_asked(int asked_before) {
  pid_t child = fork();
  if (!child) {
    vk_nasked = asked_before;
    word[0] = word[1] = 0;
    assert(vk_request(getpid(), (uint64_t)(uintptr_t)word) != 0);
    assert(!word[0]);
    vk_not_asked(getpid());
  }
  int status;
  assert(waitpid(child, &status, 0) == child && WIFEXITED(status));
  return WEXITSTATUS(status);
}

int main(void) {
  char path[PATH_LEN];
  snprintf(path, sizeof(path), "%s/tmp/.dd-zram.move", getenv("DDNATV_ROOT"));
  vk_asked_pid[0] = getpid();
  vk_asked_ctl[0] = (uint64_t)(uintptr_t)word;

  pid_t holder = hold(path, 0);
  assert(not_asked(0) == EXIT_UNTOUCHED);
  assert(not_asked(1) == 1);
  release(holder);

  vk_nasked = 1;
  // Longer than a first request waits.
  holder = hold(path, 2600);
  assert(rebuild() >= 2400);
  release(holder);
  // Longer than a rebuild waits: asked all the same.
  holder = hold(path, 0);
  assert(rebuild() >= VK_REBUILD_LOCK_MS);
  release(holder);
  // No descriptor left to open the lock with.
  struct rlimit was, none;
  assert(!getrlimit(RLIMIT_NOFILE, &was));
  none = was, none.rlim_cur = 0;
  assert(!setrlimit(RLIMIT_NOFILE, &none));
  assert(rebuild() < 2000);
  close(vk_lock), vk_lock = -1;
  assert(rebuild() < 2000);
  return 0;
}
"""


class DdsnapMoveLockTest(unittest.TestCase):
    def test_a_refused_lock_leaves_the_session_alone_and_a_rebuild_is_still_asked_for(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src, exe = Path(tmp, "t.c"), Path(tmp, "t")
            src.write_text(PROGRAM)
            Path(tmp, "tmp").mkdir()
            Path(tmp, "tmp/.dd-zram.move").touch()
            subprocess.run([cc, "-O1", "-w", "-DVK_REBUILD_LOCK_MS=4000", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=60, env={**os.environ, "DDNATV_ROOT": tmp})


if __name__ == "__main__":
    unittest.main()
