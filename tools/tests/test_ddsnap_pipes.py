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
  int32_t outside = 1;
  snprintf(path, sizeof(path), "%s/command", argv[1]);
  assert(mkfifo(path, 0600) == 0);
  assert(open_named_pipe(path, ends, &outside) == 0);
  assert(!outside);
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

  assert(open_named_pipe(path, ends, &outside) == 0);
  other = open(path, O_WRONLY | O_NONBLOCK);
  assert(other >= 0 && fcntl(other, F_SETPIPE_SZ, 4096) >= 4096);
  char *full = calloc(1, 1 << 21);
  struct snap_obj crowded = {.kind = OBJ_PIPE, .data_len = 2 << 20};
  int large = open("large", O_RDWR | O_CREAT, 0600);
  assert(write(large, full, 2 << 20) == 2 << 20);
  send_pending(ends[1], &crowded, large);
  int held = 0;
  assert(ioctl(ends[0], FIONREAD, &held) == 0 && held > 0);
  assert(!(fcntl(ends[1], F_GETFL) & O_NONBLOCK));
  close(large);
  close(other);
  close(ends[0]);
  close(ends[1]);
  int listening = open(path, O_RDONLY | O_NONBLOCK);
  assert(listening >= 0 && chmod(path, 0200) == 0);
  outside = 1;
  if (access(path, R_OK) != 0) assert(open_named_pipe(path, ends, &outside) != 0 && !outside);
  assert(chmod(path, 0600) == 0 && close(listening) == 0);

  setrlimit(RLIMIT_NOFILE, &(struct rlimit){40000, 40000});
  objs = calloc(2, sizeof(*objs));
  set.nobjs = 2;
  snapdir = ".";
  assert(rename("data", "objects.data") == 0);
  assert(mkfifo("unread", 0600) == 0);
  objs[0] = (struct snap_obj){.kind = OBJ_PIPE, .data_len = 3};
  objs[1] = objs[0];
  snprintf(objs[0].path, sizeof(objs[0].path), "%s/command", argv[1]);
  snprintf(objs[1].path, sizeof(objs[1].path), "%s/unread", argv[1]);
  int reader = open(path, O_RDONLY | O_NONBLOCK);
  assert(reader >= 0);
  create_objects();
  assert(objs[0].external && !objs[1].external);
  assert(read(reader, buf, sizeof(buf)) < 0 && errno == EAGAIN);
  assert(read(obj_fd(1), buf, sizeof(buf)) == 3 && !memcmp(buf, "old", 3));
  assert(keep_orphan_pipes() == 1);
  close(reader);
  assert(rename("objects.data", "data") == 0);

  struct snap_obj private_pipe = {.kind = OBJ_PIPE, .path = "pipe:[7]", .data_len = 1 << 20};
  int bytes = open("large", O_RDWR | O_CREAT, 0600), queued = 0;
  assert(bytes >= 0 && ftruncate(bytes, 1 << 20) == 0 && pipe(ends) == 0);
  assert(send_pending(ends[1], &private_pipe, bytes) && ioctl(ends[0], FIONREAD, &queued) == 0 && queued == 1 << 20);
  assert(send_pending(ends[1], &private_pipe, bytes));
  close(ends[0]);
  close(ends[1]);
  private_pipe.data_len = 64 << 20;
  assert(ftruncate(bytes, 64 << 20) == 0 && pipe(ends) == 0);
  int grown = fcntl(ends[1], F_SETPIPE_SZ, 64 << 20) >= 0;
  assert(send_pending(ends[1], &private_pipe, bytes) == grown);
  close(ends[0]);
  close(ends[1]);
  close(bytes);

  assert(open_named_pipe("pipe:[1234]", ends, &outside) != 0);
  snprintf(path, sizeof(path), "%s/command (deleted)", argv[1]);
  assert(open_named_pipe(path, ends, &outside) != 0);
  assert(access(path, F_OK) != 0);
  snprintf(path, sizeof(path), "%s/data", argv[1]);
  assert(open_named_pipe(path, ends, &outside) != 0);
  assert(symlink("command", "link") == 0);
  snprintf(path, sizeof(path), "%s/link", argv[1]);
  assert(open_named_pipe(path, ends, &outside) != 0);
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
