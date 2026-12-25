import platform
import shutil
import subprocess
import tempfile
from pathlib import Path
import unittest

PROOT = Path(__file__).resolve().parents[1] / "proot"

PROGRAM = r"""
#include <arpa/inet.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include "guest_dns_port.h"

static int redirected(int family, const char *host, size_t size) {
  union guest_dns_address address = {0};
  address.any.sa_family = family;
  if (family == AF_INET) inet_pton(family, host, &address.in.sin_addr);
  if (family == AF_INET6) inet_pton(family, host, &address.in6.sin6_addr);
  return guest_dns_loopback_port(&address, size ? size : sizeof(address)) != NULL;
}

static struct guest_dns_socket *sockets;

static void print_sockets(void) {
  int asked = socket(AF_INET, SOCK_DGRAM, 0);
  int direct = socket(AF_INET, SOCK_DGRAM, 0);
  ino_t inode = guest_dns_socket_inode(getpid(), asked);
  ino_t other = guest_dns_socket_inode(getpid(), direct);
  guest_dns_remember(&sockets, inode, 40123);
  printf("%d%d%d%d", guest_dns_was_redirected(sockets, inode, 40123), guest_dns_was_redirected(sockets, other, 40123),
         guest_dns_was_redirected(sockets, inode, 40124), guest_dns_was_redirected(sockets, 0, 0));
  guest_dns_remember(&sockets, inode, 40124);
  printf("%d%d", guest_dns_was_redirected(sockets, inode, 40123), guest_dns_was_redirected(sockets, inode, 40124));
  for (ino_t i = 1; i < 2048; i++) guest_dns_remember(&sockets, inode + other + i, 40123);
  printf("%d", guest_dns_was_redirected(sockets, inode, 40124));
  guest_dns_remember(&sockets, other, 40123);
  printf("%d%d", guest_dns_was_redirected(sockets, inode, 40124), guest_dns_was_redirected(sockets, other, 40123));
  printf("\n");
}

static int records(void) {
  int count = 0;
  for (const struct guest_dns_socket *entry = sockets; entry != NULL; entry = entry->next) count++;
  return count;
}

static ino_t ask(int *fd) {
  *fd = socket(AF_INET, SOCK_DGRAM, 0);
  ino_t inode = guest_dns_socket_inode(getpid(), *fd);
  guest_dns_remember(&sockets, inode, 40123);
  return inode;
}

static void print_reclaimed(void) {
  int fd, most = 0, held[600], ready[2], done[2];
  char byte = 0;
  ino_t closed = ask(&fd);
  close(fd);
  ino_t copied = ask(&fd);
  int copy = dup(fd);
  close(fd);
  ino_t inherited = ask(&fd);
  if (pipe(ready) != 0 || pipe(done) != 0) return;
  pid_t child = fork();
  if (child == 0) {
    close(done[1]);
    if (write(ready[1], &byte, 1) != 1 || read(done[0], &byte, 1) != 0) _exit(1);
    _exit(0);
  }
  close(fd);
  if (read(ready[0], &byte, 1) != 1) return;
  for (int i = 0; i < 5000; i++) {
    ask(&fd);
    close(fd);
    if (records() > most) most = records();
  }
  printf("%d%d%d%d", most < 600, guest_dns_was_redirected(sockets, closed, 40123),
         guest_dns_was_redirected(sockets, copied, 40123), guest_dns_was_redirected(sockets, inherited, 40123));
  close(done[1]);
  waitpid(child, NULL, 0);
  close(copy);
  ino_t inodes[600];
  int kept = 0;
  for (int i = 0; i < 600; i++) inodes[i] = ask(&held[i]);
  for (int i = 0; i < 2000; i++) {
    ask(&fd);
    close(fd);
  }
  for (int i = 0; i < 600; i++) kept += guest_dns_was_redirected(sockets, inodes[i], 40123);
  printf(" %d\n", kept);
}

static int told[2];

static void *hold_socket(void *unused) {
  int fd = socket(AF_INET, SOCK_DGRAM, 0);
  struct stat status;
  (void) unused;
  if (fd < 0 || fstat(fd, &status) != 0) _exit(1);
  for (int i = 0; guest_dns_socket_inode(getpid(), fd) != 0; i++) {
    if (i == 5000) _exit(1);
    usleep(1000);
  }
  if (write(told[1], &status.st_ino, sizeof(status.st_ino)) != sizeof(status.st_ino)) _exit(1);
  pause();
  return NULL;
}

static void print_outlived(void) {
  ino_t inode = 0;
  int fd;
  if (pipe(told) != 0) return;
  pid_t child = fork();
  if (child == 0) {
    pthread_t thread;
    pthread_create(&thread, NULL, hold_socket, NULL);
    pthread_exit(NULL);
  }
  if (read(told[0], &inode, sizeof(inode)) != sizeof(inode)) return;
  guest_dns_remember(&sockets, inode, 40123);
  for (int i = 0; i < 3000; i++) {
    ask(&fd);
    close(fd);
  }
  printf("%d\n", guest_dns_was_redirected(sockets, inode, 40123));
  kill(child, SIGKILL);
  waitpid(child, NULL, 0);
}

static void print_kept_without_descriptors(int spare) {
  int full[4096], count = 0, fd;
  struct rlimit limit = {2048, 2048};
  ino_t inode = ask(&fd);
  if (setrlimit(RLIMIT_NOFILE, &limit) != 0) return;
  while (count < 4096 && (full[count] = dup(fd)) >= 0) count++;
  for (int i = 0; i < spare; i++) close(full[--count]);
  guest_dns_drop_closed(&sockets);
  printf("%d", guest_dns_was_redirected(sockets, inode, 40123));
  while (count > 0) close(full[--count]);
  close(fd);
}

int main(int argc, char **argv) {
  printf("%d%d%d\n", redirected(AF_INET, "127.0.0.1", 0), redirected(AF_INET6, "::1", 0),
         redirected(AF_INET6, "::ffff:127.0.0.1", 0));
  printf("%d%d%d\n", redirected(AF_INET, "127.0.0.53", 0), redirected(AF_INET, "127.0.1.1", 0),
         redirected(AF_INET6, "::ffff:127.0.0.53", 0));
  printf("%d%d%d%d%d\n", redirected(AF_INET, "192.168.1.1", 0), redirected(AF_INET6, "2001:db8::1", 0),
         redirected(AF_INET6, "::ffff:192.168.1.1", 0), redirected(AF_UNIX, "127.0.0.1", 0),
         redirected(AF_INET, "127.0.0.1", 4));
  print_sockets();
  print_reclaimed();
  print_outlived();
  for (int spare = 0; spare < 4; spare++) print_kept_without_descriptors(spare);
  printf("\n");
  for (int i = 1; i < argc; i++) printf("%d\n", ntohs(guest_dns_read_port(argv[i])));
  return 0;
}
"""


@unittest.skipUnless(platform.system() == "Linux" and shutil.which("cc"), "requires Linux and cc")
class ProotGuestDnsPortTest(unittest.TestCase):
    def test_only_loopback_queries_on_redirected_sockets_use_a_published_port(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            source = root / "probe.c"
            source.write_text(PROGRAM)
            program = root / "probe"
            subprocess.run(["cc", "-D_GNU_SOURCE", "-Wall", "-Wextra", "-Werror", "-pthread", "-I", str(PROOT),
                            "-o", str(program), str(source)], check=True)
            ports = ["40123", "", "70000", "40123junk", "0", "-1"]
            out = subprocess.run([str(program), *ports], check=True, capture_output=True, text=True, timeout=60)
            self.assertEqual("111\n000\n00000\n100001111\n1011 600\n1\n1111\n40123\n0\n0\n0\n0\n0\n", out.stdout)


if __name__ == "__main__":
    unittest.main()
