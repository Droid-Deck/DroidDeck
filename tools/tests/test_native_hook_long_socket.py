import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

# Names whose rewritten form does not fit sun_path once the root is 92 characters
# (adopted storage). /tmp/pipewire-0 is 15 bytes and still fits (92+15 = 107); these do not.
LONG = ["/tmp/gamescope-0", "/tmp/wireplumber-0"]
FITS = "/tmp/ab"

PROBE = r"""
#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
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

int main(int argc, char **argv) {
  if (argc > 2 && strcmp(argv[1], "--unlink") == 0) return unlink(argv[2]) == 0 ? 0 : 1;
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
        subprocess.run([cls.cc, "-O1", "-o", str(cls.probe), str(tmp / "probe.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_probe(self, root, args):
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        hook_env = {"DDNATV_ROOT": str(root), "LD_PRELOAD": str(self.hook)}
        if self.prefix:
            cmd = list(self.prefix) + [arg for key, value in hook_env.items() for arg in ("-E", "%s=%s" % (key, value))]
        else:
            cmd = []
            env.update(hook_env)
        out = subprocess.run(cmd + [str(self.probe)] + args, env=env, capture_output=True, text=True, timeout=120)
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


if __name__ == "__main__":
    unittest.main()
