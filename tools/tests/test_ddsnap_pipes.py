from pathlib import Path
import os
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
  assert(chdir(argv[1]) == 0);
  char path[PATH_LEN], buf[8];
  int ends[2];
  snprintf(path, sizeof(path), "%s/command", argv[1]);
  assert(mkfifo(path, 0600) == 0);
  assert(open_named_pipe(path, ends) == 0);
  assert(!(fcntl(ends[0], F_GETFL) & O_NONBLOCK));
  assert(!(fcntl(ends[1], F_GETFL) & O_NONBLOCK));
  assert((fcntl(ends[0], F_GETFL) & O_ACCMODE) == O_RDONLY);
  assert((fcntl(ends[1], F_GETFL) & O_ACCMODE) == O_WRONLY);

  struct snap_obj pending = {.kind = OBJ_PIPE, .data_len = 3};
  int data = open("data", O_RDWR | O_CREAT, 0600);
  assert(write(data, "old", 3) == 3);
  send_pending(ends[1], &pending, data);
  send_pending(ends[1], &pending, data);
  int other = open(path, O_WRONLY | O_NONBLOCK);
  assert(other >= 0);
  assert(write(other, "new", 3) == 3);
  assert(read(ends[0], buf, sizeof(buf)) == 6 && !memcmp(buf, "oldnew", 6));
  close(other);
  close(ends[1]);
  assert(read(ends[0], buf, sizeof(buf)) == 0);
  close(ends[0]);

  assert(open_named_pipe("pipe:[1234]", ends) != 0);
  snprintf(path, sizeof(path), "%s/command (deleted)", argv[1]);
  assert(open_named_pipe(path, ends) != 0);
  assert(access(path, F_OK) != 0);
  snprintf(path, sizeof(path), "%s/data", argv[1]);
  assert(open_named_pipe(path, ends) != 0);
  assert(symlink("command", "link") == 0);
  snprintf(path, sizeof(path), "%s/link", argv[1]);
  assert(open_named_pipe(path, ends) != 0);
  return 0;
}
"""


class DdsnapPipesTest(unittest.TestCase):
    def test_a_restored_named_pipe_is_reached_by_its_path_and_others_stay_private(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "pipes.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "pipes"
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            work = Path(tmp) / "work"
            os.mkdir(work)
            subprocess.run([*prefix, exe, work], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
