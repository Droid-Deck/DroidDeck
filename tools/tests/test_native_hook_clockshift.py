from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

CLOCKSHIFT = Path(__file__).resolve().parents[1] / "nativeguest/hook/clockshift.c"

# The trapped timerfd_settime, called as the SIGSYS handler would, in a session whose clock is a minute
# behind the kernel's.
HARNESS = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/timerfd.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>
#include "clockshift.c"

int main(void) {
  g_shift_mono_ns = -60LL * 1000000000LL;
  int t = timerfd_create(CLOCK_MONOTONIC, 0);
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  struct itimerspec at = {{0, 0}, {now.tv_sec - 60 + 30, now.tv_nsec}}, left;
  unsigned long long x[6] = {(unsigned long long)t, TFD_TIMER_ABSTIME, (unsigned long long)(uintptr_t)&at, 0, 0, 0};
  long r = shift_trapped(86, x);
  timerfd_gettime(t, &left);
  printf("armed %ld %ld\n", r, (long)left.it_value.tv_sec);

  // one descriptor left, which the duplicate takes: the timer's clock cannot be read
  int last = dup(0);
  close(last);
  struct rlimit lim;
  getrlimit(RLIMIT_NOFILE, &lim);
  lim.rlim_cur = (rlim_t)last + 1;
  setrlimit(RLIMIT_NOFILE, &lim);
  struct itimerspec off = {{0, 0}, {0, 0}};
  timerfd_settime(t, 0, &off, NULL);
  r = shift_trapped(86, x);
  timerfd_gettime(t, &left);
  printf("starved %ld %d\n", r, left.it_value.tv_sec || left.it_value.tv_nsec);
  return 0;
}
"""


class NativeHookClockShiftTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        (tmp / "harness.c").write_text(HARNESS)
        cls.harness = tmp / "harness"
        subprocess.run([cls.cc, "-O1", "-Wall", "-Wno-unused-function", "-I", str(CLOCKSHIFT.parent), "-o", str(cls.harness),
                        str(tmp / "harness.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_timerfd_deadline_moves_onto_the_kernel_clock_or_the_call_fails(self):
        out = subprocess.run(list(self.prefix or []) + [str(self.harness)], capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        seen = {line.split()[0]: line.split()[1:] for line in out.stdout.splitlines()}
        self.assertEqual("0", seen["armed"][0])
        self.assertIn(int(seen["armed"][1]), (28, 29, 30))
        # armed unmoved, the deadline would be half a minute in the past and fire at once
        self.assertEqual(["-24", "0"], seen["starved"])


if __name__ == "__main__":
    unittest.main()
