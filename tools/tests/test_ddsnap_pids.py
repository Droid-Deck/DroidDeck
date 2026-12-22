from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#define _GNU_SOURCE
#include <assert.h>
#include <limits.h>
#include <stddef.h>
#include <stdio.h>
#include <unistd.h>
#include "pidmap.h"

extern int dd_pidmap_arm(int fd);
extern void dd_pidmap_off(void);
extern int dd_pid_real(int virt);
extern long dd_pid_arg(long pid);
extern long dd_pid_start(int virt, long live);

static void load(struct pm_table *table, size_t size) {
  FILE *file = tmpfile();
  assert(file && fwrite(table, size, 1, file) == 1 && fflush(file) == 0);
  assert(dd_pidmap_arm(fileno(file)) == 0);
  fclose(file);
}

int main(void) {
  const long saved = 5000000000L, first = 6000000000L, second = 7000000000L;
  static struct pm_table table = {.magic = PM_MAGIC, .count = 1, .e = {{111, 222}}};
  table.starts[3] = (struct pm_start){111, 222, saved, first};
  load(&table, sizeof(table));
  assert(dd_pid_real(111) == 222 && dd_pid_start(111, first) == saved);
  assert(dd_pid_arg(-111L) == -222);
  assert(dd_pid_arg((uint32_t)-111) == -222);
  assert(dd_pid_arg((uint32_t)-1) == -1 && dd_pid_arg(0) == 0);
  assert(dd_pid_arg((uint32_t)INT_MIN) == INT_MIN);
  assert(dd_pid_arg((uint32_t)-112) == -112);
  assert(dd_pid_start(111, first + 1) == first + 1);
  assert(dd_pid_start(112, first) == first && dd_pid_start(111, -1) == -1);
  assert(pm_start_time(table.starts, 111, 333, first) == (uint64_t)first);
  uint64_t next = pm_start_time(table.starts, 111, 222, first);
  table.e[0].real = 333;
  table.starts[3] = (struct pm_start){111, 333, next, second};
  load(&table, sizeof(table));
  assert(dd_pid_real(111) == 333 && dd_pid_start(111, second) == saved);
  assert(dd_pid_start(111, first) == first);
  load(&table, offsetof(struct pm_table, starts));
  assert(dd_pid_real(111) == 333 && dd_pid_start(111, second) == second);
  dd_pidmap_off();
  assert(dd_pid_real(111) == 111 && dd_pid_start(111, second) == second);
  return 0;
}
"""


class DdsnapPidTest(unittest.TestCase):
    def test_start_time_follows_the_same_worker_across_restores_but_not_pid_reuse(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            test = Path(tmp) / "pids.c"
            test.write_text(PROGRAM)
            exe = Path(tmp) / "pids"
            subprocess.run([cc, "-O2", "-I", PRELOAD, test, PRELOAD / "pidmap.c", "-ldl", "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=15)
