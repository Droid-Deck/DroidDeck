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

static int dead_socket(void) {
  int sv[2];
  assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  close(sv[1]);
  return sv[0];
}

int main(void) {
  static struct snap_epoll entries[5];
  int epfd = epoll_create1(0), idle[2];
  assert(pipe(idle) == 0);
  int off_socket = dead_socket(), on_socket = dead_socket(), off_counter = eventfd(1, 0), on_counter = eventfd(1, 0);
  const uint32_t off = EPOLLONESHOT, on = EPOLLONESHOT | EPOLLIN | EPOLLERR | EPOLLHUP;
  entries[0] = (struct snap_epoll){.epoll_obj = 7, .tfd = on_socket, .events = on, .data = 11};
  entries[1] = (struct snap_epoll){.epoll_obj = 7, .tfd = off_socket, .events = off, .data = 12};
  entries[2] = (struct snap_epoll){.epoll_obj = 7, .tfd = off_counter, .events = off, .data = 13};
  entries[3] = (struct snap_epoll){.epoll_obj = 7, .tfd = on_counter, .events = on, .data = 14};
  entries[4] = (struct snap_epoll){.epoll_obj = 7, .tfd = idle[0], .events = off, .data = 15};
  epolls = entries;
  set.nepoll = 5;
  fds[0] = (struct snap_fd){.fd = epfd, .obj = 7, .kind = FD_OBJ};
  nfds = 1;
  restore_epolls(0);

  struct epoll_event got[8];
  int n = epoll_wait(epfd, got, 8, 0);
  assert(n == 2);
  assert(got[0].data.u64 + got[1].data.u64 == 25 && (got[0].data.u64 == 11 || got[0].data.u64 == 14));
  assert(epoll_wait(epfd, got, 8, 0) == 0);

  struct epoll_event ask = {.events = EPOLLONESHOT | EPOLLIN, .data.u64 = 21};
  assert(epoll_ctl(epfd, EPOLL_CTL_MOD, off_socket, &ask) == 0);
  assert(epoll_wait(epfd, got, 8, 0) == 1 && got[0].data.u64 == 21);
  assert(write(idle[1], "x", 1) == 1);
  assert(epoll_wait(epfd, got, 8, 0) == 0);
  ask.data.u64 = 22;
  assert(epoll_ctl(epfd, EPOLL_CTL_MOD, idle[0], &ask) == 0);
  assert(epoll_wait(epfd, got, 8, 0) == 1 && got[0].data.u64 == 22);
  return 0;
}
"""


class DdsnapEpollTest(unittest.TestCase):
    def test_a_registration_that_was_off_reports_nothing_until_it_is_asked_again(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "epoll.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "epoll"
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
