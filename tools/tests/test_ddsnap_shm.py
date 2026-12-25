from pathlib import Path
import os
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define main ddsnap_main
#define rsys limited_rsys
#include "ddsnap.c"
#undef rsys
#undef main
#undef NDEBUG
#include <assert.h>

// ddsnap's raw system calls: a write takes 3 bytes at most, and a file below full/ has room for no more
static int full_memfd, no_memfd;
long kernel_rsys(long n, long a, long b, long c, long d, long e, long f) __asm__("rsys");
long limited_rsys(long n, long a, long b, long c, long d, long e, long f) {
  char path[64], target[PATH_LEN] = "";
  if (no_memfd && n == SYS_memfd_create) return -ENFILE;
  if (n == SYS_pwrite64) {
    snprintf(path, sizeof(path), "/proc/self/fd/%d", (int)a);
    if (readlink(path, target, sizeof(target) - 1) > 0 && (strstr(target, "/full/") || (full_memfd && !strncmp(target, "/memfd:", 7))) && d > 0) return -ENOSPC;
    if (c > 3) c = 3;
  }
  return kernel_rsys(n, a, b, c, d, e, f);
}

static void link_of(int fd, char *target, size_t size) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
  long n = readlink(path, target, size - 1);
  assert(n > 0);
  target[n] = 0;
}

int main(int argc, char **argv) {
  char target[PATH_LEN], buf[8];
  assert(chdir(argv[1]) == 0);
  full_memfd = argc > 2 && !strcmp(argv[2], "full-memfd");
  no_memfd = argc > 2 && !strcmp(argv[2], "no-memfd");
  setrlimit(RLIMIT_NOFILE, &(struct rlimit){40000, 40000});
  int data = open("objects.data", O_RDWR | O_CREAT, 0600);
  assert(write(data, "content", 7) == 7);
  close(data);
  snapdir = ".";
  objs = calloc(4, sizeof(*objs));
  set.nobjs = 4;
  for (int i = 0; i < 4; i++) objs[i] = (struct snap_obj){.kind = OBJ_MEMFILE, .size = 4096, .data_len = 7, .deleted = 1};
  snprintf(objs[0].path, sizeof(objs[0].path), "%s/shm/.steam.a1 (deleted)", argv[1]);
  snprintf(objs[1].path, sizeof(objs[1].path), "%s/gone/shm/.steam.b2 (deleted)", argv[1]);
  snprintf(objs[2].path, sizeof(objs[2].path), "/memfd:other (deleted)");
  snprintf(objs[3].path, sizeof(objs[3].path), "%s/full/shm/.steam.c3 (deleted)", argv[1]);
  create_objects();

  // a removed file again, in the folder it was in, and taken for shared memory by the next save
  char folder[PATH_LEN];
  snprintf(folder, sizeof(folder), "%s/shm/", argv[1]);
  link_of(obj_fd(0), target, sizeof(target));
  assert(!strncmp(target, folder, strlen(folder)) && strstr(target, " (deleted)") && memfile_link(target));
  for (int i = 0; i < 4; i++) {
    struct stat st;
    assert(fstat(obj_fd(i), &st) == 0 && st.st_size == 4096);
    assert(pread(obj_fd(i), buf, 7, 0) == 7 && !memcmp(buf, "content", 7));
    if (i == 0) continue;
    link_of(obj_fd(i), target, sizeof(target));
    assert(!strncmp(target, "/memfd:", 7));
  }

  nfds = 2;
  fds[0] = (struct snap_fd){.fd = 700, .kind = FD_OBJ, .obj = 0, .status_flags = O_RDONLY};
  fds[1] = (struct snap_fd){.fd = 701, .kind = FD_OBJ, .obj = 0, .status_flags = O_RDWR};
  restore_fds();
  assert((fcntl(700, F_GETFL) & O_ACCMODE) == O_RDONLY);
  assert((fcntl(701, F_GETFL) & O_ACCMODE) == O_RDWR);
  assert(pwrite(701, "renewed", 7, 0) == 7 && pread(700, buf, 7, 0) == 7 && !memcmp(buf, "renewed", 7));
  return 0;
}
"""


class DdsnapShmTest(unittest.TestCase):
    def test_removed_shared_memory_comes_back_as_a_file_that_opens_read_only(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "shm.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "shm"
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            work = Path(tmp) / "work"
            os.makedirs(work / "shm")
            os.makedirs(work / "full/shm")
            subprocess.run([*prefix, exe, work], check=True, timeout=30)
            # nowhere to put it: the load ends instead of going on with a part
            for without, why in (("full-memfd", "could not be written"), ("no-memfd", "could not be recreated: ")):
                with self.subTest(without):
                    ended = subprocess.run([*prefix, exe, work, without], capture_output=True, text=True, timeout=30)
                    self.assertEqual(1, ended.returncode, ended.stderr)
                    self.assertIn(why, ended.stderr)
            self.assertEqual([], os.listdir(work / "shm"))
            self.assertEqual([], os.listdir(work / "full/shm"))


if __name__ == "__main__":
    unittest.main()
