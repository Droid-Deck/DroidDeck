import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

# The kernel's answer while every core but the first allowed one is parked.
KERNEL = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <sched.h>
#include <stdlib.h>
#include <string.h>

int sched_getaffinity(pid_t pid, size_t size, cpu_set_t *set) {
  (void)pid;
  if (getenv("REFUSE")) { errno = ESRCH; return -1; }
  memset(set, 0, size);
  CPU_SET_S(atoi(getenv("AWAKE")), size, set);
  return 0;
}
"""

PROGRAM = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
  unsigned char room[256];
  cpu_set_t *set = (cpu_set_t *)room;
  size_t size = argc > 1 ? (size_t)atoi(argv[1]) : sizeof(cpu_set_t);
  for (size_t i = 0; i < sizeof(room); i++) room[i] = 0xa5;
  if (sched_getaffinity(argc > 2 ? getpid() : 0, size, set) != 0) { printf("errno %d\n", errno); return 0; }
  for (size_t cpu = 0; cpu < size * 8; cpu++) if (CPU_ISSET_S(cpu, size, set)) printf("%zu ", cpu);
  for (size_t i = size; i < sizeof(room); i++) if (room[i] != 0xa5) { printf("overrun"); break; }
  printf("\n");
  return 0;
}
"""


@unittest.skipUnless(hasattr(os, "sched_getaffinity") and len(os.sched_getaffinity(0)) >= 3, "needs three cores")
class ParkedCoresTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc, cls.prefix = runner()
        if cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        tmp = Path(temporary.name)
        cls.online = tmp / "online"
        cls.program = tmp / "program"
        (tmp / "kernel.c").write_text(KERNEL)
        (tmp / "program.c").write_text(PROGRAM)
        subprocess.run([cc, "-shared", "-fPIC", "-o", tmp / "libkernel.so", tmp / "kernel.c"], check=True)
        subprocess.run([cc, "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-Werror", f'-DCPUS_ONLINE="{cls.online}"',
                        "-o", tmp / "libpidmap.so", PRELOAD / "affinity.c", PRELOAD / "pidmap.c", "-ldl"], check=True)
        subprocess.run([cc, "-o", cls.program, tmp / "program.c", "-L", tmp, "-Wl,--no-as-needed", "-lpidmap", "-lkernel",
                        f"-Wl,-rpath,{tmp}"], check=True)
        cls.cores = sorted(os.sched_getaffinity(0))[:3]

    def ask(self, *args, online=None, allowed=None, **env):
        self.online.write_text(",".join(map(str, self.cores if online is None else online)) + "\n")
        result = subprocess.run([*self.prefix, self.program, *args], capture_output=True, text=True, timeout=20,
                                env={**os.environ, "AWAKE": str(self.cores[0]), **env},
                                preexec_fn=lambda: os.sched_setaffinity(0, allowed or self.cores), check=True)
        return result.stdout.strip()

    def test_parked_cores_are_in_the_answer(self):
        everything = " ".join(map(str, self.cores))
        self.assertEqual(self.ask(), everything)
        self.assertEqual(self.ask("128", "pid"), everything)

    def test_a_chosen_set_of_cores_stays_chosen(self):
        self.assertEqual(self.ask(allowed=self.cores[:2]), " ".join(map(str, self.cores[:2])))

    def test_cores_that_are_off_stay_out(self):
        self.assertEqual(self.ask(online=self.cores[:2]), " ".join(map(str, self.cores[:2])))

    def test_without_the_list_of_cores_the_kernels_answer_stands(self):
        self.assertEqual(self.ask(online=[]), str(self.cores[0]))

    def test_a_small_set_is_not_overrun(self):
        self.assertNotIn("overrun", self.ask("8"))

    def test_an_error_is_passed_on(self):
        self.assertEqual(self.ask(REFUSE="1"), "errno 3")


if __name__ == "__main__":
    unittest.main()
