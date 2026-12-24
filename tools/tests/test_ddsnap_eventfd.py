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

static uint64_t take(int fd) {
  uint64_t got = 0;
  return read(fd, &got, sizeof(got)) == (ssize_t)sizeof(got) ? got : 0;
}

static void probe(unsigned count, int flags) {
  int fd = eventfd(count, flags | EFD_NONBLOCK);
  assert(fd >= 0);
  assert(eventfd_semaphore(fd, NULL, count) == !!flags);
  if (flags) {
    for (unsigned i = 0; i < count; i++) assert(take(fd) == 1);
  } else if (count) {
    assert(take(fd) == count);
  }
  assert(take(fd) == 0);
  close(fd);
}

static void restored(int flags) {
  objs = calloc(1, sizeof(*objs));
  objs[0] = (struct snap_obj){.id = 0, .kind = OBJ_EVENTFD, .evcount = 3, .flags = flags};
  set.nobjs = 1;
  create_objects();
  int fd = obj_fd(0);
  assert(fcntl(fd, F_SETFL, O_NONBLOCK) == 0);
  assert(take(fd) == (flags ? 1 : 3));
  assert(take(fd) == (flags ? 1 : 0));
  assert(take(fd) == (flags ? 1 : 0));
  assert(take(fd) == 0);
  close(fd);
}

int main(int argc, char **argv) {
  assert(argc == 2);
  snapdir = argv[1];
  close(open_out(snapdir, "objects.data"));
  for (unsigned count = 0; count < 5; count++) {
    probe(count, 0);
    probe(count, EFD_SEMAPHORE);
  }
  int fd = eventfd(2, EFD_NONBLOCK);
  assert(eventfd_semaphore(fd, " 1", 2) == 1 && eventfd_semaphore(fd, " 0", 2) == 0);
  assert(eventfd_semaphore(fd, NULL, UINT64_MAX - 1) == 0);
  int drained = eventfd(0, 0);
  uint64_t none = 0;
  assert(drained >= 0 && !take_eventfd(drained, &none));
  assert(take(fd) == 2);
  close(fd);
  struct rlimit files = {40000, 40000};
  setrlimit(RLIMIT_NOFILE, &files);
  restored(0);
  restored(EFD_SEMAPHORE);
  return 0;
}
"""


class DdsnapEventfdTest(unittest.TestCase):
    def test_a_counting_eventfd_is_recognised_and_restored_as_one(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "eventfd.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "eventfd"
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe, tmp], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
