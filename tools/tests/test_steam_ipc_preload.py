import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static const char *kind(int fd) {
  int domain = 0;
  socklen_t size = sizeof(domain);
  getsockopt(fd, SOL_SOCKET, SO_DOMAIN, &domain, &size);
  return domain == AF_UNIX ? "unix" : domain == AF_INET ? "tcp" : "other";
}

static int port(int fd, int peer) {
  struct sockaddr_in name = {0};
  socklen_t size = sizeof(name);
  int rc = peer ? getpeername(fd, (struct sockaddr *)&name, &size) : getsockname(fd, (struct sockaddr *)&name, &size);
  if (rc || name.sin_family != AF_INET || size != sizeof(name) || name.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) return -1;
  return ntohs(name.sin_port);
}

static int whole(int fd, char *buffer, int size) {
  int got = 0;
  while (got < size) {
    struct pollfd wait = {fd, POLLIN, 0};
    if (poll(&wait, 1, 5000) != 1) return 0;
    int n = (int)recv(fd, buffer + got, (size_t)(size - got), 0);
    if (n <= 0) return 0;
    got += n;
  }
  return 1;
}

int main(int argc, char **argv) {
  int number = atoi(argv[2]), one = 1, fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_in address = {.sin_family = AF_INET, .sin_port = htons((unsigned short)number)};
  address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  char text[6] = {0};
  if (argc < 3) return 2;
  if (!strcmp(argv[1], "serve")) {
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (bind(fd, (struct sockaddr *)&address, sizeof(address)) || listen(fd, 8)) return 3;
    puts("ready");
    fflush(stdout);
    for (int left = atoi(argv[3]); left > 0; left--) {
      int c = accept(fd, NULL, NULL);
      if (c < 0 || !whole(c, text, 5) || send(c, "world", 5, MSG_NOSIGNAL) != 5) return 4;
      printf("%s %s %d %d %d\n", kind(c), text, port(c, 0), port(c, 1), setsockopt(c, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one)));
      fflush(stdout);
      close(c);
    }
    return 0;
  }
  int nonblocking = !strcmp(argv[1], "poll");
  if (nonblocking) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
  if (connect(fd, (struct sockaddr *)&address, sizeof(address)) && errno != EINPROGRESS) return 5;
  struct pollfd wait = {fd, POLLOUT, 0};
  if (poll(&wait, 1, 5000) != 1 || send(fd, "hello", 5, MSG_NOSIGNAL) != 5 || !whole(fd, text, 5)) return 6;
  int kept = !!(fcntl(fd, F_GETFL) & O_NONBLOCK) == nonblocking && (fcntl(fd, F_GETFD) & FD_CLOEXEC);
  printf("%s %s %d %d %d\n", kind(fd), text, port(fd, 1), port(fd, 0), kept);
  int end = (int)recv(fd, text, 1, nonblocking && poll(&(struct pollfd){fd, POLLIN, 0}, 1, 5000) != 1 ? MSG_DONTWAIT : 0);
  return end == 0 ? 0 : 7;
}
"""


@unittest.skipUnless(shutil.which("cc"), "needs a C compiler")
class SteamIpcPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.dir = Path(cls.temp.name)
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            cls.port = probe.getsockname()[1]
        (cls.dir / "program.c").write_text(PROGRAM)
        cls.program = cls.dir / "program"
        subprocess.run(["cc", "-O2", "-o", str(cls.program), str(cls.dir / "program.c")], check=True)
        cls.preload = cls.dir / "libddsession.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-pthread", f"-DSI_PORT={cls.port}", "-o", str(cls.preload),
                        *map(str, sorted(PRELOAD.glob("*.c"))), "-ldl"], check=True, stderr=subprocess.DEVNULL)

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def environment(self, preload=True, **extra):
        env = dict(os.environ, DD_SYSV_DIR=str(self.dir / "sysv"), **extra)
        if preload:
            env["LD_PRELOAD"] = str(self.preload)
        return env

    def talk(self, clients, server=None):
        serving = subprocess.Popen([str(self.program), "serve", str(self.port), str(len(clients))], text=True,
                                   stdout=subprocess.PIPE, env=server or self.environment())
        try:
            self.assertEqual(serving.stdout.readline(), "ready\n")
            pairs = []
            for mode, env in clients:
                client = subprocess.run([str(self.program), mode, str(self.port)], env=env, text=True,
                                        capture_output=True, timeout=30)
                self.assertEqual(client.returncode, 0, client.stderr)
                pairs.append((client.stdout.split(), serving.stdout.readline().split()))
            self.assertEqual(serving.wait(timeout=10), 0)
            return pairs
        finally:
            serving.kill()
            serving.wait()
            serving.stdout.close()

    def check(self, pair, kind):
        client, server = pair
        self.assertEqual(client[:3], [kind, "world", str(self.port)])
        self.assertEqual(server[:3], [kind, "hello", str(self.port)])
        self.assertGreater(int(client[3]), 0)
        self.assertEqual(client[3], server[3])
        self.assertEqual((client[4], server[4]), ("1", "0"))

    def test_both_ends_use_a_unix_socket_and_keep_their_tcp_names(self):
        for pair in self.talk([("call", self.environment())] * 3 + [("poll", self.environment())]):
            self.check(pair, "unix")

    def test_a_client_without_the_library_stays_on_tcp(self):
        plain = self.environment(preload=False)
        first, second, third = self.talk([("call", plain), ("call", self.environment()), ("poll", plain)])
        self.check(first, "tcp")
        self.check(second, "unix")
        self.check(third, "tcp")

    def test_a_server_without_the_library_stays_on_tcp(self):
        self.check(self.talk([("call", self.environment())], server=self.environment(preload=False))[0], "tcp")

    def test_it_can_be_turned_off_on_either_side(self):
        off = self.environment(DD_STEAM_IPC_UNIX="0")
        self.check(self.talk([("call", off)])[0], "tcp")
        self.check(self.talk([("call", self.environment())], server=off)[0], "tcp")


if __name__ == "__main__":
    unittest.main()
