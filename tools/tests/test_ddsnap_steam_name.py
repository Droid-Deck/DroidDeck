from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

TOOLS = Path(__file__).resolve().parents[1]

PROGRAM = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>
#include <netinet/in.h>

int dd_is_wineserver(void) { return 0; }
void dd_steamipc_name(int fd, int peer, struct sockaddr *address, socklen_t *len, socklen_t room);

static int port(int fd, int peer) {
  struct sockaddr_in name = {.sin_family = AF_UNIX};
  socklen_t len = 0;
  dd_steamipc_name(fd, peer, (struct sockaddr *)&name, &len, sizeof(name));
  return len ? ntohs(name.sin_port) : -1;
}

int main(int argc, char **argv) {
  struct { char start, magic[8]; uint32_t port, process; uint64_t inode; } __attribute__((packed)) name =
      {0, "ddsteam", 45678, (uint32_t)getpid(), 1};
  assert(chdir(argv[1]) == 0);
  setrlimit(RLIMIT_NOFILE, &(struct rlimit){40000, 40000});
  objs = calloc(4, sizeof(*objs));
  set.nobjs = 4;
  snapdir = ".";
  close(open("objects.data", O_RDWR | O_CREAT, 0600));
  for (int i = 0; i < 4; i++)
    objs[i] = (struct snap_obj){.kind = OBJ_UNIX, .id = i, .sodomain = AF_UNIX, .sotype = SOCK_STREAM, .peer = i ^ 1};
  objs[1].namelen = sizeof(name);
  memcpy(objs[1].name, &name, sizeof(name));
  objs[0].namelen = objs[2].namelen = 11;
  memcpy(objs[0].name, "/run/ipc123", 11);
  memcpy(objs[2].name, "\0some-other", 11);
  create_objects();
  assert(port(obj_fd(1), 0) == 45678 && port(obj_fd(1), 1) == 57343);
  assert(port(obj_fd(0), 0) == 57343 && port(obj_fd(0), 1) == 45678);
  struct sockaddr_un a;
  socklen_t len = sizeof(a);
  assert(getsockname(obj_fd(2), (struct sockaddr *)&a, &len) == 0 && len == sizeof(sa_family_t));
  assert(port(obj_fd(2), 0) == -1 && port(obj_fd(3), 1) == -1);
  return 0;
}
"""


class DdsnapSteamNameTest(unittest.TestCase):
    def test_a_restored_connection_to_steam_keeps_its_tcp_addresses(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src, exe, work = Path(tmp) / "name.c", Path(tmp) / "name", Path(tmp) / "work"
            src.write_text(PROGRAM)
            work.mkdir()
            subprocess.run([cc, "-O1", "-w", "-pthread", "-I", TOOLS / "snapshot", src, TOOLS / "linuxfs/preload/steamipc.c",
                            "-o", exe, "-ldl"], check=True)
            subprocess.run([*prefix, exe, work], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
