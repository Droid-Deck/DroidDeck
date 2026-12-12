import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

FAKE_X11 = r"""
#include <stdio.h>
#include <string.h>

int XChangeProperty(void *dpy, unsigned long w, unsigned long property, unsigned long type, int format, int mode,
                    const unsigned char *data, int nelements) {
  printf("change %lu %d %d\n", property, format, nelements);
  return 1;
}

unsigned long XInternAtom(void *dpy, const char *name, int only_if_exists) {
  return strcmp(name, "GAMESCOPE_XWAYLAND_MODE_CONTROL") == 0 ? 77 : 1;
}
"""

TOOLKIT = r"""
int XChangeProperty(void *, unsigned long, unsigned long, unsigned long, int, int, const unsigned char *, int);

void toolkit_run(void) {
  unsigned char c = 'a';
  long mode[4] = {0, 640, 480, 0};
  long other[4] = {1, 640, 480, 0};
  XChangeProperty((void *)1, 2, 300, 300, 8, 0, &c, 1);
  XChangeProperty((void *)1, 2, 77, 6, 32, 0, (const unsigned char *)mode, 4);
  XChangeProperty((void *)1, 2, 77, 6, 32, 0, (const unsigned char *)other, 4);
}
"""

MAIN = r"""
#include <dlfcn.h>
#include <stdio.h>

void toolkit_run(void);

int main(int argc, char **argv) {
#ifdef LOCAL
  void *h = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!h) { printf("dlopen %s\n", dlerror()); return 1; }
  ((void (*)(void))dlsym(h, "toolkit_run"))();
#else
  toolkit_run();
#endif
  fflush(stdout);
  return 0;
}
"""


@unittest.skipUnless(shutil.which("cc"), "needs a C compiler")
class X11LocalPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        d = Path(cls.tmp.name)
        for name, text in (("x11.c", FAKE_X11), ("toolkit.c", TOOLKIT), ("main.c", MAIN)):
            (d / name).write_text(text)
        cc = ["cc", "-O1", "-Wall"]
        subprocess.run(cc + ["-shared", "-fPIC", "-Wl,-soname,libX11.so.6", "-o", d / "libX11.so.6", d / "x11.c"], check=True)
        subprocess.run(cc + ["-shared", "-fPIC", "-o", d / "libtoolkit.so", d / "toolkit.c",
                             "-L", d, "-l:libX11.so.6", "-Wl,-rpath," + str(d)], check=True)
        subprocess.run(cc + ["-shared", "-fPIC", "-o", d / "libpreload.so",
                             PRELOAD / "xmode.c", PRELOAD / "realsym.c", "-ldl"], check=True)
        subprocess.run(cc + ["-DLOCAL", "-o", d / "local", d / "main.c", "-ldl"], check=True)
        subprocess.run(cc + ["-o", d / "linked", d / "main.c", "-L", d, "-ltoolkit",
                             "-Wl,-rpath," + str(d), "-ldl"], check=True)
        cls.dir = d

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_program(self, name, follow):
        env = dict(os.environ, LD_PRELOAD=str(self.dir / "libpreload.so"), DD_FOLLOW_OUTPUT=follow)
        args = [self.dir / name, self.dir / "libtoolkit.so"]
        return subprocess.run(args, env=env, capture_output=True, text=True, check=True).stdout.splitlines()

    def test_requests_reach_a_privately_loaded_x11(self):
        self.assertEqual(self.run_program("local", "0"), ["change 300 8 1", "change 77 32 4", "change 77 32 4"])

    def test_requests_reach_a_linked_x11(self):
        self.assertEqual(self.run_program("linked", "0"), ["change 300 8 1", "change 77 32 4", "change 77 32 4"])

    def test_follow_output_still_keeps_the_panel_size(self):
        for name in ("local", "linked"):
            self.assertEqual(self.run_program(name, "1"), ["change 300 8 1", "change 77 32 4"], name)


if __name__ == "__main__":
    unittest.main()
