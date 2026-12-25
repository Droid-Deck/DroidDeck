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
  close(ready[1]);
  assert(read(ready[0], &c, 1) == 1);
  close(ready[0]);
  return child;
}

static void release(pid_t holder) {
  kill(holder, SIGKILL);
  waitpid(holder, NULL, 0);
}

static void rebuild(void) {
  word[0] = word[1] = 0;
  vk_rebuild_asked();
  assert(word[0] == 3 && word[1] == 5);
}

// How a save ends that finds the lock held by a mover.
static int save_while_moving(void) {
  pid_t child = fork();
  if (!child) {
    vk_lock_for_save();
    _exit(0);
  }
  int status;
  assert(waitpid(child, &status, 0) == child && WIFEXITED(status));
  return WEXITSTATUS(status);
}

static int mover_gets_it(const char *path) {
  int fd = open(path, O_RDONLY);
  int got = flock(fd, LOCK_EX | LOCK_NB) == 0;
  close(fd);
  return got;
}

int main(void) {
  char path[PATH_LEN];
  snprintf(path, sizeof(path), "%s/tmp/.dd-zram.move", getenv("DDNATV_ROOT"));
  vk_asked_pid[0] = getpid();
  vk_asked_ctl[0] = (uint64_t)(uintptr_t)word;

  // The session's loop starts no further mover once this file is there.
  char end[PATH_LEN];
  snprintf(end, sizeof(end), "%s/tmp/.dd-zram.store.end", getenv("DDNATV_ROOT"));
  assert(access(end, F_OK));
  end_spill_job();
  assert(!access(end, F_OK));

  pid_t holder = hold(path, 0);
  assert(save_while_moving() == EXIT_UNTOUCHED);
  release(holder);
  // A mover holds it for a few ms.
  holder = hold(path, 300);
  assert(save_while_moving() == 0);
  release(holder);

  assert(mover_gets_it(path));
  vk_lock_for_save();
  assert(vk_request(getpid(), (uint64_t)(uintptr_t)word) == 0 && word[0] == 1);
  vk_nasked = 1;
  // No mover comes between the first request and the last, and the rebuild needs no descriptor.
  assert(!mover_gets_it(path));
  struct rlimit was, none;
  assert(!getrlimit(RLIMIT_NOFILE, &was));
  none = was, none.rlim_cur = 0;
  assert(!setrlimit(RLIMIT_NOFILE, &none));
  vk_lock_for_save();
  rebuild();
  assert(!setrlimit(RLIMIT_NOFILE, &was));
  assert(!mover_gets_it(path));
  // A session without movers has no lock.
  vk_nasked = 0, close(vk_lock), vk_lock = -1;
  assert(!unlink(path));
  vk_lock_for_save();
  vk_nasked = 1;
  rebuild();
  return 0;
}
"""


class DdsnapMoveLockTest(unittest.TestCase):
    def test_a_save_holds_the_move_lock_from_before_its_first_request(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src, exe = Path(tmp, "t.c"), Path(tmp, "t")
            src.write_text(PROGRAM)
            Path(tmp, "tmp").mkdir()
            Path(tmp, "tmp/.dd-zram.move").touch()
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=60, env={**os.environ, "DDNATV_ROOT": tmp})


if __name__ == "__main__":
    unittest.main()
