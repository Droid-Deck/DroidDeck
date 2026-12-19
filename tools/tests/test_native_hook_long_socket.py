import os
import select
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

LONG = ["/tmp/gamescope-0", "/tmp/wireplumber-0"]
FITS = "/tmp/ab"

PROBE = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

static int bind_listen(const char *path) {
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  strncpy(addr.sun_path, path, sizeof addr.sun_path - 1);
  if (bind(fd, (struct sockaddr *)&addr, sizeof addr) != 0 || listen(fd, 1) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

static int can_connect(const char *path) {
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  strncpy(addr.sun_path, path, sizeof addr.sun_path - 1);
  int ok = connect(fd, (struct sockaddr *)&addr, sizeof addr) == 0;
  close(fd);
  return ok;
}

static void ignore_alarm(int sig) { (void)sig; }

static int abstract_addr(struct sockaddr_un *addr, const char *name, socklen_t *len) {
  memset(addr, 0, sizeof *addr);
  addr->sun_family = AF_UNIX;
  addr->sun_path[0] = '\0';
  size_t n = strlen(name);
  if (n > sizeof addr->sun_path - 2) return -1;
  memcpy(addr->sun_path + 1, name, n);
  *len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
  return 0;
}

static int reply_main(const char *name) {
  int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un addr;
  socklen_t len = 0;
  if (fd < 0 || abstract_addr(&addr, name, &len) != 0 || bind(fd, (struct sockaddr *)&addr, len) != 0) return 1;
  printf("ready\n");
  fflush(stdout);
  char buf[16];
  struct sockaddr_un src;
  socklen_t sl = sizeof src;
  ssize_t n = recvfrom(fd, buf, sizeof buf, 0, (struct sockaddr *)&src, &sl);
  if (n < 0 || sendto(fd, "pong", 4, 0, (struct sockaddr *)&src, sl) < 0) return 1;
  return 0;
}

static int ping_main(const char *name, const char *path) {
  int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un local;
  memset(&local, 0, sizeof local);
  local.sun_family = AF_UNIX;
  strncpy(local.sun_path, path, sizeof local.sun_path - 1);
  if (fd < 0 || bind(fd, (struct sockaddr *)&local, sizeof local) != 0) return 1;
  struct sockaddr_un dest;
  socklen_t dlen = 0;
  if (abstract_addr(&dest, name, &dlen) != 0 || sendto(fd, "ping", 4, 0, (struct sockaddr *)&dest, dlen) < 0) return 1;
  struct timeval tv = {.tv_sec = 5};
  setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
  char buf[16];
  ssize_t n = recv(fd, buf, sizeof buf, 0);
  if (n != 4 || memcmp(buf, "pong", 4) != 0) return 1;
  printf("pong\n");
  return 0;
}

static int drop_main(const char *path) {
  int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  strncpy(addr.sun_path, path, sizeof addr.sun_path - 1);
  if (fd < 0 || bind(fd, (struct sockaddr *)&addr, sizeof addr) != 0) return 1;
  struct sockaddr_un bound;
  socklen_t len = sizeof bound;
  memset(&bound, 0, sizeof bound);
  if (getsockname(fd, (struct sockaddr *)&bound, &len) != 0 || bound.sun_path[0] == '\0') return 1;
  int rc = unlink(bound.sun_path);
  printf("unlink\t%d\t%s\n", rc == 0, bound.sun_path);
  close(fd);
  return rc == 0 ? 0 : 1;
}

static int dir_fds(const char *dir) {
  int n = 0;
  char proc[64], link[4096];
  for (int fd = 0; fd < 1024; fd++) {
    snprintf(proc, sizeof proc, "/proc/self/fd/%d", fd);
    ssize_t k = readlink(proc, link, sizeof link - 1);
    if (k < 0) continue;
    link[k] = '\0';
    if (strcmp(link, dir) == 0 || strcmp(link, "/tmp") == 0) n++;
  }
  return n;
}

static void *blocked_connect(void *arg) {
  const char *path = arg;
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  strncpy(addr.sun_path, path, sizeof addr.sun_path - 1);
  connect(fd, (struct sockaddr *)&addr, sizeof addr);
  close(fd);
  return NULL;
}

static int cancel_main(const char *dir, const char *path) {
  signal(SIGALRM, ignore_alarm);
  int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un addr;
  memset(&addr, 0, sizeof addr);
  addr.sun_family = AF_UNIX;
  strncpy(addr.sun_path, path, sizeof addr.sun_path - 1);
  if (srv < 0 || bind(srv, (struct sockaddr *)&addr, sizeof addr) != 0 || listen(srv, 0) != 0) return 1;
  int filler = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (filler < 0 || connect(filler, (struct sockaddr *)&addr, sizeof addr) != 0) return 1;
  int base = dir_fds(dir);
  pthread_t thread;
  if (pthread_create(&thread, NULL, blocked_connect, (void *)path) != 0) return 1;
  int held = base;
  for (int i = 0; i < 2000 && held == base; i++) {
    usleep(1000);
    held = dir_fds(dir);
  }
  printf("held\t%d\n", held - base);
  fflush(stdout);
  pthread_cancel(thread);
  pthread_join(thread, NULL);
  printf("left\t%d\n", dir_fds(dir) - base);
  close(filler);
  close(srv);
  return 0;
}

int main(int argc, char **argv) {
  if (argc > 2 && strcmp(argv[1], "--unlink") == 0) return unlink(argv[2]) == 0 ? 0 : 1;
  if (argc > 2 && strcmp(argv[1], "--reply") == 0) return reply_main(argv[2]);
  if (argc > 3 && strcmp(argv[1], "--ping") == 0) return ping_main(argv[2], argv[3]);
  if (argc > 2 && strcmp(argv[1], "--drop") == 0) return drop_main(argv[2]);
  if (argc > 3 && strcmp(argv[1], "--cancel") == 0) return cancel_main(argv[2], argv[3]);
  for (int i = 1; i < argc; i++) {
    int fd = bind_listen(argv[i]);
    printf("bind\t%s\t%d\n", argv[i], fd >= 0);
    printf("connect\t%s\t%d\n", argv[i], fd >= 0 && can_connect(argv[i]));
    if (fd >= 0) close(fd);
  }
  return 0;
}
"""


def fnv1a(text):
    value = 14695981039346656037
    for byte in text.encode():
        value ^= byte
        value = (value * 1099511628211) & ((1 << 64) - 1)
    return "%016x" % value


def root_of(parent, length):
    parent.mkdir(parents=True)
    base = parent / "b"
    base.mkdir()
    leaf = "a" * (length - len(str(base)) - 1)
    root = base / leaf
    root.mkdir()
    if len(str(root)) != length:
        raise AssertionError("%s is %d characters" % (root, len(str(root))))
    (root / "tmp").mkdir()
    return root


class NativeHookLongSocketTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        (tmp / "probe.c").write_text(PROBE)
        cls.probe = tmp / "probe"
        subprocess.run([cls.cc, "-O1", "-pthread", "-o", str(cls.probe), str(tmp / "probe.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def launch(self, root, args):
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook_env = {"DDNATV_ROOT": str(root), "LD_PRELOAD": str(self.hook)}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", "%s=%s" % (key, value))]
        else:
            cmd = []
            env.update(hook_env)
        return subprocess.Popen(cmd + [str(self.probe)] + args, env=env, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True)

    def run_probe(self, root, args):
        proc = self.launch(root, args)
        try:
            stdout, stderr = proc.communicate(timeout=120)
        except subprocess.TimeoutExpired:
            proc.kill()
            stdout, stderr = proc.communicate()
            self.fail(stderr)
        out = subprocess.CompletedProcess(proc.args, proc.returncode, stdout, stderr)
        self.assertEqual(out.returncode, 0, out.stderr)
        got = {}
        for line in out.stdout.splitlines():
            kind, path, ok = line.split("\t")
            got[(kind, path)] = int(ok)
        return got

    def test_a_long_root_keeps_a_distinct_socket_per_name(self):
        root = root_of(Path(self.tmp.name) / "long", 92)
        stale = root / "tmp" / ".ctx_sock_"
        stale.write_text("left by the truncated hash")
        paths = [FITS] + LONG
        self.assertLess(len(str(root)) + len(FITS), 108)
        for path in LONG:
            self.assertGreaterEqual(len(str(root)) + len(path), 108)
        got = self.run_probe(root, paths)
        for path in paths:
            self.assertEqual(1, got[("bind", path)], path)
            self.assertEqual(1, got[("connect", path)], path)
        self.assertTrue(stat.S_ISSOCK((root / "tmp" / "ab").stat().st_mode))
        names = sorted(p.name for p in (root / "tmp").iterdir())
        hashed = []
        for path in LONG:
            name = ".ctx_sock_" + fnv1a(str(root) + path)
            hashed.append(name)
            self.assertIn(name, names, path)
            self.assertTrue(stat.S_ISSOCK((root / "tmp" / name).stat().st_mode))
        self.assertEqual(len(set(hashed)), 2)
        self.assertNotEqual(hashed[0], ".ctx_sock_")
        self.assertTrue(stale.is_file(), "the old shared name was reused")

    def test_unlinking_the_guest_path_removes_the_hashed_file(self):
        root = root_of(Path(self.tmp.name) / "unlink", 92)
        path = LONG[0]
        self.run_probe(root, [path])
        name = ".ctx_sock_" + fnv1a(str(root) + path)
        hashed = root / "tmp" / name
        self.assertTrue(hashed.exists())
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook = ["-E", "DDNATV_ROOT=" + str(root), "-E", "LD_PRELOAD=" + str(self.hook)]
        cmd = (list(self.prefix) + hook if self.prefix else []) + [str(self.probe), "--unlink", path]
        if not self.prefix:
            env.update({"DDNATV_ROOT": str(root), "LD_PRELOAD": str(self.hook)})
        subprocess.run(cmd, env=env, capture_output=True, text=True, timeout=60, check=False)
        self.assertFalse(hashed.exists(), "unlink left the hashed socket behind")

    def test_a_short_root_still_uses_the_real_path_and_a_full_hash(self):
        root = root_of(Path(self.tmp.name) / "short", 49)
        literal = "/tmp/pw.sock"
        long_name = "/tmp/" + ("s" * 54)
        self.assertGreaterEqual(len(str(root)) + len(long_name), 108)
        self.assertLess(len(str(root)) + len(literal), 108)
        got = self.run_probe(root, [literal, long_name])
        self.assertEqual(1, got[("bind", literal)])
        self.assertEqual(1, got[("connect", literal)])
        self.assertEqual(1, got[("bind", long_name)])
        self.assertTrue(stat.S_ISSOCK((root / "tmp" / "pw.sock").stat().st_mode))
        hashed = root / "tmp" / (".ctx_sock_" + fnv1a(str(root) + long_name))
        self.assertTrue(stat.S_ISSOCK(hashed.stat().st_mode))
        self.assertLess(len(str(hashed)), 108)
        self.assertFalse((root / "tmp" / ".ctx_sock_").exists())

    def finish(self, proc, timeout=30):
        try:
            stdout, stderr = proc.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.kill()
            stdout, stderr = proc.communicate()
            self.fail("timed out\n%s\n%s" % (stdout, stderr))
        return proc.returncode, stdout, stderr

    def reply(self, root, path):
        name = "dd%d%s" % (os.getpid(), path.strip("/").replace("/", "")[-12:])
        server = self.launch(root, ["--reply", name])
        try:
            ready = ""
            if select.select([server.stdout], [], [], 10)[0]:
                ready = server.stdout.readline()
            if ready != "ready\n":
                server.kill()
                out, err = server.communicate()
                self.fail("server did not become ready (%r)\n%s\n%s" % (ready, out, err))
            client = self.launch(root, ["--ping", name, path])
            code, stdout, stderr = self.finish(client)
            self.assertEqual(0, code, stderr)
            self.assertIn("pong", stdout)
            scode, _, serr = self.finish(server)
            self.assertEqual(0, scode, serr)
        finally:
            if server.poll() is None:
                server.kill()
                server.communicate()

    def test_a_datagram_reply_reaches_the_other_process(self):
        root = root_of(Path(self.tmp.name) / "dgram", 92)
        self.assertGreaterEqual(len(str(root)) + len(LONG[0]), 108)
        self.assertLess(len(str(root)) + len(FITS), 108)
        self.reply(root, LONG[0])
        self.reply(root, FITS)

    def test_a_datagram_reply_on_a_short_root_uses_the_fitting_name(self):
        root = root_of(Path(self.tmp.name) / "dgram-short", 49)
        path = "/tmp/" + ("s" * 54)
        self.assertGreaterEqual(len(str(root)) + len(path), 108)
        self.assertLess(len(str(root)) + 31, 108)
        self.reply(root, path)

    def test_unlinking_the_bound_address_removes_the_hashed_file(self):
        root = root_of(Path(self.tmp.name) / "drop", 92)
        path = LONG[0]
        code, stdout, stderr = self.finish(self.launch(root, ["--drop", path]))
        self.assertEqual(0, code, stderr)
        name = ".ctx_sock_" + fnv1a(str(root) + path)
        self.assertIn("/proc/self/fd/", stdout)
        self.assertIn(name, stdout)
        self.assertFalse((root / "tmp" / name).exists())

    def test_unlinking_a_fitting_address_removes_that_file(self):
        root = root_of(Path(self.tmp.name) / "drop-fit", 92)
        code, stdout, stderr = self.finish(self.launch(root, ["--drop", FITS]))
        self.assertEqual(0, code, stderr)
        self.assertNotIn("/proc/self/fd/", stdout)
        self.assertFalse((root / "tmp" / "ab").exists())

    def test_a_canceled_connect_closes_its_directory(self):
        root = root_of(Path(self.tmp.name) / "cancel", 92)
        code, stdout, stderr = self.finish(self.launch(root, ["--cancel", str(root / "tmp"), LONG[0]]))
        self.assertEqual(0, code, stderr + stdout)
        held = left = None
        for line in stdout.splitlines():
            kind, value = line.split("\t")
            if kind == "held":
                held = int(value)
            elif kind == "left":
                left = int(value)
        self.assertGreater(held, 0, stdout + stderr)
        self.assertEqual(0, left, stdout + stderr)


if __name__ == "__main__":
    unittest.main()
