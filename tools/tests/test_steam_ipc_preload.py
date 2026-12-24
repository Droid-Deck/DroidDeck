import os
from pathlib import Path
import shutil
import signal
import socket
import struct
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
#include <sys/epoll.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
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

static int short_names(int fd) {
  for (socklen_t room = 0; room < 3; room++) {
    char bytes[4] = {9, 9, 9, 9};
    socklen_t size = room;
    if (getsockname(fd, (struct sockaddr *)bytes, &size) || size != sizeof(struct sockaddr_in) || bytes[room] != 9) return 0;
    if (room && bytes[0] != AF_INET) return 0;
  }
  return 1;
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

static int options(int fd) {
  int one = 1, room[4] = {0}, big[64];
  socklen_t size = sizeof(room), info = sizeof(big);
  if (setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one))) return 0;
  if (getsockopt(fd, IPPROTO_TCP, TCP_NODELAY, room, &size) || !room[0] || size != sizeof(int)) return 0;
  if (setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, 1) != -1 || errno != EINVAL) return 0;
  return strcmp(kind(fd), "unix") || (getsockopt(fd, IPPROTO_TCP, TCP_INFO, big, &info) == -1 && errno == ENOPROTOOPT);
}

// Every other holder of the connection gives the same addresses: a copy, a forked child, another program.
static int holders(int fd, const char *program) {
  int copy = dup(fd), local = port(fd, 0), status;
  char number[16], expected[16];
  if (port(copy, 0) != local || port(copy, 1) != port(fd, 1)) return 0;
  snprintf(number, sizeof(number), "%d", copy);
  snprintf(expected, sizeof(expected), "%d", local);
  pid_t child = fork();
  if (child == 0) {
    if (port(fd, 0) != local) _exit(1);
    execl(program, program, "names", number, expected, (char *)NULL);
    _exit(2);
  }
  close(copy);
  return waitpid(child, &status, 0) == child && status == 0;
}

int main(int argc, char **argv) {
  if (argc < 3) return 2;
  int number = atoi(argv[2]), one = 1;
  if (!strcmp(argv[1], "names")) return port(number, 0) != atoi(argv[3]);
  int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_in address = {.sin_family = AF_INET, .sin_port = htons((unsigned short)number)};
  address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  char text[6] = {0};
  if (!strcmp(argv[1], "serve")) {
    int hold = argc > 4 ? atoi(argv[4]) : 0;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (bind(fd, (struct sockaddr *)&address, sizeof(address)) || listen(fd, 64)) return 3;
    if (hold < 0) close(fd);
    puts("ready");
    fflush(stdout);
    if (hold < 0) pause();
    for (int left = atoi(argv[3]), i = 0; left > 0; left--, i++) {
      if (hold) {
        struct pollfd wait = {fd, POLLIN, 0};
        poll(&wait, 1, -1);
        usleep((useconds_t)(argc > 5 ? (i * 137) % hold : hold));
      }
      int c = accept(fd, NULL, NULL);
      if (c < 0 || !whole(c, text, 5) || send(c, "world", 5, MSG_NOSIGNAL) != 5) return 4;
      printf("%s %s %d %d %d\n", kind(c), text, port(c, 0), port(c, 1), options(c));
      fflush(stdout);
      close(c);
    }
    return 0;
  }
  int nonblocking = !strcmp(argv[1], "poll"), set = -1;
  if (nonblocking) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
  if (!strcmp(argv[1], "epoll")) {
    set = epoll_create1(EPOLL_CLOEXEC);
    epoll_ctl(set, EPOLL_CTL_ADD, fd, &(struct epoll_event){.events = EPOLLIN});
  }
  int copy = strcmp(argv[1], "copy") ? -1 : dup(fd);
  if (!strcmp(argv[1], "other")) {
    struct sockaddr_in own = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK + 1)};
    if (bind(fd, (struct sockaddr *)&own, sizeof(own))) return 13;
  }
  if (!strcmp(argv[1], "linger")) setsockopt(fd, SOL_SOCKET, SO_LINGER, &(struct linger){1, 5}, sizeof(struct linger));
  setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &one, sizeof(one));
  struct timespec before, after;
  clock_gettime(CLOCK_MONOTONIC, &before);
  if (connect(fd, (struct sockaddr *)&address, sizeof(address)) && errno != EINPROGRESS) return errno == ECONNREFUSED ? 20 : 5;
  clock_gettime(CLOCK_MONOTONIC, &after);
  if ((after.tv_sec - before.tv_sec) * 1000 + (after.tv_nsec - before.tv_nsec) / 1000000 > (nonblocking ? 200 : 800)) return 8;
  struct pollfd wait = {fd, POLLOUT, 0};
  int error = 0;
  socklen_t size = sizeof(error);
  if (poll(&wait, 1, 5000) != 1 || getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &size)) return 6;
  if (error) return error == ECONNREFUSED ? 20 : 6;
  if (connect(fd, (struct sockaddr *)&address, sizeof(address)) == 0 ? !nonblocking : errno != EISCONN) return 9;
  if (send(copy < 0 ? fd : copy, "hello", 5, MSG_NOSIGNAL) != 5) return 6;
  if (set >= 0 && epoll_wait(set, &(struct epoll_event){0}, 1, 5000) != 1) return 10;
  if (!whole(copy < 0 ? fd : copy, text, 5)) return 6;
  int kept = !!(fcntl(fd, F_GETFL) & O_NONBLOCK) == nonblocking && (fcntl(fd, F_GETFD) & FD_CLOEXEC);
  if (!options(fd) || !short_names(fd)) return 11;
  int alive = 0;
  socklen_t length = sizeof(alive);
  if (getsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &alive, &length) || !alive) return 14;
  if (!strcmp(argv[1], "hold") && !holders(fd, argv[0])) return 12;
  printf("%s %s %d %d %d\n", kind(fd), text, port(fd, 1), port(fd, 0), kept);
  if (nonblocking && poll(&(struct pollfd){fd, POLLIN, 0}, 1, 5000) != 1) return 7;
  return recv(fd, text, 1, 0) == 0 ? 0 : 7;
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
        cls.program, cls.preload = cls.build("native")

    @classmethod
    def build(cls, name, *flags):
        program, preload = cls.dir / f"program-{name}", cls.dir / f"libddsession-{name}.so"
        subprocess.run(["cc", "-O2", *flags, "-o", str(program), str(cls.dir / "program.c")], check=True,
                       stderr=subprocess.DEVNULL)
        subprocess.run(["cc", "-shared", "-fPIC", "-O2", "-pthread", *flags, f"-DSI_PORT={cls.port}", "-o", str(preload),
                        *map(str, sorted(PRELOAD.glob("*.c"))), "-ldl"], check=True, stderr=subprocess.DEVNULL)
        return program, preload

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def environment(self, preload=True, **extra):
        env = dict(os.environ, DD_SYSV_DIR=str(self.dir / "sysv"), **extra)
        if preload:
            env["LD_PRELOAD"] = str(self.preload if preload is True else preload)
        return env

    def serve(self, count, *extra, env=None):
        serving = subprocess.Popen([str(self.program), "serve", str(self.port), str(count), *map(str, extra)], text=True,
                                   stdout=subprocess.PIPE, env=env or self.environment())

        def stop():
            serving.kill()
            serving.wait()
            serving.stdout.close()
        self.addCleanup(stop)
        self.assertEqual(serving.stdout.readline(), "ready\n")
        return serving

    def client(self, mode, env=None, program=None):
        return subprocess.Popen([str(program or self.program), mode, str(self.port)], env=env or self.environment(), text=True,
                                stdout=subprocess.PIPE)

    def finish(self, client, code=0):
        out, _ = client.communicate(timeout=30)
        self.assertEqual(client.returncode, code)
        return out.split()

    def talk(self, clients, server=None):
        serving = self.serve(len(clients), env=server)
        pairs = [(self.finish(self.client(mode, env)), serving.stdout.readline().split()) for mode, env in clients]
        self.assertEqual(serving.wait(timeout=10), 0)
        return pairs

    def check(self, pair, kind):
        client, server = pair
        self.assertEqual(client[:3], [kind, "world", str(self.port)])
        self.assertEqual(server[:3], [kind, "hello", str(self.port)])
        self.assertGreater(int(client[3]), 0)
        self.assertEqual(client[3], server[3])
        self.assertEqual((client[4], server[4]), ("1", "1"))

    def check_all(self, clients, serving):
        """Both ends of every connection agree on what carries it. Returns the kinds."""
        ours = {out[3]: out for out in map(self.finish, clients)}
        theirs = {line.split()[3]: line.split() for line in serving.stdout}
        self.assertEqual(len(ours), len(clients))
        self.assertEqual(ours.keys(), theirs.keys())
        for name, pair in ours.items():
            self.check((pair, theirs[name]), pair[0])
        return [pair[0] for pair in ours.values()]

    def test_both_ends_use_a_unix_socket_and_keep_their_tcp_names(self):
        for pair in self.talk([("call", None)] * 3 + [("hold", None)]):
            self.check(pair, "unix")

    def test_a_client_without_the_library_stays_on_tcp(self):
        plain = self.environment(preload=False)
        first, second, third = self.talk([("call", plain), ("call", None), ("poll", plain)])
        self.check(first, "tcp")
        self.check(second, "unix")
        self.check(third, "tcp")

    def test_a_server_without_the_library_stays_on_tcp(self):
        self.check(self.talk([("call", None)], server=self.environment(preload=False))[0], "tcp")

    def test_it_can_be_turned_off_on_either_side(self):
        off = self.environment(DD_STEAM_IPC_UNIX="0")
        self.check(self.talk([("call", off)])[0], "tcp")
        self.check(self.talk([("call", None)], server=off)[0], "tcp")

    def test_a_socket_that_cannot_be_replaced_or_must_not_wait_stays_on_tcp(self):
        for pair in self.talk([(mode, None) for mode in ("epoll", "copy", "linger", "poll")]):
            self.check(pair, "tcp")

    def test_a_socket_on_another_loopback_address_stays_on_tcp(self):
        client, server = self.talk([("other", None)])[0]
        self.assertEqual((client[:2], server[:2]), (["tcp", "world"], ["tcp", "hello"]))

    def test_an_announcement_with_wrong_descriptors_does_not_stop_the_server(self):
        serving = self.serve(4)
        kept, counts = os.pipe(), [os.eventfd(1, os.EFD_NONBLOCK) for _ in range(2)]
        for descriptors in ([], kept[:1], list(kept), counts):
            with socket.socket() as tcp, socket.socket(socket.AF_UNIX) as announcing:
                tcp.bind(("127.0.0.1", 0))
                own = tcp.getsockname()[1]
                announcing.bind(b"\0ddsteam\0" + struct.pack("=IIQ", own, os.getpid(), own))
                announcing.connect(str(self.dir / f"sysv/net/ipc{self.port}"))
                socket.send_fds(announcing, [b"1"], descriptors)
                tcp.settimeout(5)
                tcp.connect(("127.0.0.1", self.port))
                tcp.sendall(b"hello")
                self.assertEqual(tcp.recv(5), b"world")
                self.assertEqual(serving.stdout.readline().split()[0], "tcp")
        for descriptor in [*kept, *counts]:
            os.close(descriptor)

    def test_a_server_that_is_slow_to_accept_gets_the_tcp_connection(self):
        serving = self.serve(2, 1000000)
        for mode in ("call", "poll"):
            self.check((self.finish(self.client(mode)), serving.stdout.readline().split()), "tcp")

    def test_a_refused_connection_stays_refused_while_the_announcements_are_still_taken(self):
        self.serve(1, -1)
        for mode in ("call", "poll"):
            self.finish(self.client(mode), 20)

    def test_a_restarted_server_is_found_again(self):
        first = self.serve(9)
        self.check((self.finish(self.client("call")), first.stdout.readline().split()), "unix")
        first.send_signal(signal.SIGKILL)
        first.wait()
        self.assertTrue((self.dir / f"sysv/net/ipc{self.port}").exists())
        self.finish(self.client("call"), 20)
        self.check(self.talk([("call", None)])[0], "unix")

    def test_silent_visitors_do_not_hold_up_a_game(self):
        serving = self.serve(2)
        visitors = []
        for _ in range(5):
            visitors.append(socket.socket(socket.AF_UNIX))
            self.addCleanup(visitors[-1].close)
            visitors[-1].connect(str(self.dir / f"sysv/net/ipc{self.port}"))
        for _ in range(2):
            self.check((self.finish(self.client("call")), serving.stdout.readline().split()), "unix")

    def test_many_clients_at_once_each_get_their_own_connection(self):
        serving = self.serve(40)
        self.assertIn("unix", self.check_all([self.client("call") for _ in range(40)], serving))

    def test_both_ends_agree_when_steam_answers_as_the_client_gives_up(self):
        type(self).hasty = getattr(self, "hasty", None) or self.build("hasty", "-DSI_WAIT_MS=2")[1]
        env = self.environment(self.hasty)
        kinds = []
        for _ in range(5):
            serving = self.serve(40, 4000, "vary")
            for _ in range(8):
                kinds += [self.finish(client)[0] for client in [self.client("call", env) for _ in range(5)]]
            self.assertEqual(sorted(line.split()[0] for line in serving.stdout), sorted(kinds[-40:]))
        self.assertEqual(set(kinds), {"tcp", "unix"})

    def test_a_32_bit_game_reaches_a_64_bit_steam(self):
        probe = subprocess.run(["cc", "-m32", "-x", "c", "-", "-o", str(self.dir / "probe")], text=True, capture_output=True,
                               input="#include <stdio.h>\nint main(void) { return puts(\"32\") < 0; }")
        if probe.returncode or subprocess.run([str(self.dir / "probe")], capture_output=True).returncode:
            self.skipTest("no 32-bit C library")
        program, preload = self.build("32", "-m32")
        serving = self.serve(2)
        for mode in ("call", "hold"):
            client = self.client(mode, self.environment(preload), program)
            self.check((self.finish(client), serving.stdout.readline().split()), "unix")


if __name__ == "__main__":
    unittest.main()
