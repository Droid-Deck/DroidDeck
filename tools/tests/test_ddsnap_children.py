from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>

int main(int argc, char **argv) {
  if (argc == 2) {
    snapdir = argv[1];
    set.magic = SNAP_MAGIC;
    set.nprocs = MAX_PROCS + 1;
    int fd = open_out(snapdir, "set");
    write_all(fd, &set, sizeof(set));
    close(fd);
    load_set();
    return 2;
  }
  bar = mmap(NULL, sizeof(*bar), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  assert(bar != MAP_FAILED);
  set.nprocs = 3;
  assert(failed_restore_child() == -1);
  bar->children[0] = getpid();
  struct rlimit limit;
  assert(getrlimit(RLIMIT_NOFILE, &limit) == 0);
  struct rlimit full = {0, limit.rlim_max};
  assert(setrlimit(RLIMIT_NOFILE, &full) == 0);
  assert(failed_restore_child() == -1);
  assert(setrlimit(RLIMIT_NOFILE, &limit) == 0);

  int exited[2], release[2], status;
  char byte;
  assert(pipe(exited) == 0 && pipe(release) == 0);
  pid_t parent = fork();
  assert(parent >= 0);
  if (!parent) {
    close(exited[0]);
    close(release[1]);
    strcpy(self_path, "/bin/true");
    snapdir = ".";
    spawn_process(2);
    pid_t child = bar->children[2];
    assert(child > 0);
    siginfo_t info;
    assert(waitid(P_PID, child, &info, WEXITED | WNOWAIT) == 0);
    assert(write(exited[1], "x", 1) == 1);
    assert(read(release[0], &byte, 1) == 1);
    assert(waitpid(child, &status, 0) == child);
    _exit(0);
  }
  close(exited[1]);
  close(release[0]);
  assert(read(exited[0], &byte, 1) == 1);
  pid_t child = bar->children[2];
  assert(child > 0 && kill(child, 0) == 0);
  assert(waitpid(child, &status, WNOHANG) == -1 && errno == ECHILD);
  assert(failed_restore_child() == 2);
  assert(write(release[1], "x", 1) == 1);
  assert(waitpid(parent, &status, 0) == parent && WIFEXITED(status) && !WEXITSTATUS(status));
  assert(failed_restore_child() == 2);
  bar->children[2] = 0;
  assert(failed_restore_child() == -1);
  return 0;
}
"""


class DdsnapChildrenTest(unittest.TestCase):
    def test_coordinator_sees_a_child_that_its_parent_cannot_reap_yet(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "children.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "children"
            subprocess.run([cc, "-O1", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=30)
            bad = subprocess.run([*prefix, exe, tmp], capture_output=True, text=True, timeout=30)
            self.assertEqual(1, bad.returncode)
            self.assertIn("invalid snapshot process count", bad.stderr)
