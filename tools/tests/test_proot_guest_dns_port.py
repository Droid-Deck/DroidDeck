import platform
import shutil
import subprocess
import tempfile
from pathlib import Path
import unittest

PROOT = Path(__file__).resolve().parents[1] / "proot"

PROGRAM = r"""
#include <arpa/inet.h>
#include <stdio.h>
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
  guest_dns_forget(&sockets, other);
  printf("%d\\n", guest_dns_was_redirected(sockets, other, 40123));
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
            subprocess.run(["cc", "-D_GNU_SOURCE", "-Wall", "-Wextra", "-Werror", "-I", str(PROOT),
                            "-o", str(program), str(source)], check=True)
            (root / "port").write_text("40123\n")
            (root / "empty").write_text("")
            (root / "large").write_text("70000\n")
            (root / "link").symlink_to(root / "port")
            files = [str(root / name) for name in ("port", "empty", "large", "link", "missing")]
            out = subprocess.run([str(program), *files], check=True, capture_output=True, text=True, timeout=10)
            self.assertEqual("111\\n000\\n00000\\n1000011110\\n40123\\n0\\n0\\n0\\n0\\n", out.stdout)


if __name__ == "__main__":
    unittest.main()
