from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>

static const uint32_t call __attribute__((section(".text"), aligned(4))) = SVC_0;
static const uint32_t other __attribute__((section(".text"), aligned(4))) = 0xd503201f;

static long retargeted(const uint32_t *pc, long nr, long a0, long a1, int at) {
  nthreads = 1;
  memset(&threads[0], 0, sizeof(threads[0]));
  threads[0].regs.pc = (uint64_t)(uintptr_t)pc;
  threads[0].regs.regs[8] = (uint64_t)nr;
  threads[0].regs.regs[0] = (uint64_t)a0;
  threads[0].regs.regs[1] = (uint64_t)a1;
  retarget_waits();
  return (long)threads[0].regs.regs[at];
}

int main(void) {
  static struct pm_table table = {.magic = PM_MAGIC, .count = 3, .e = {{100, 4100}, {101, 4101}, {102, 4102}}};
  pm_table = &table;
  set.nprocs = 1;
  procs = calloc(1, sizeof(*procs));
  procs[0].vpid = 100;
  zombies[0].vpid = 101;
  nzombies = 1;
  vmas = calloc(1, sizeof(*vmas));
  vmas[0].start = (uintptr_t)&call & ~4095UL;
  vmas[0].end = vmas[0].start + 65536;
  vmas[0].prot = PROT_READ | PROT_EXEC;
  nvmas = 1;

  assert(retargeted(&call, SYS_wait4, 100, 0, 0) == 4100);
  assert(retargeted(&call, SYS_wait4, -100, 0, 0) == -4100);
  assert(retargeted(&call, SYS_wait4, 101, 0, 0) == 4101);
  assert(retargeted(&call, SYS_wait4, 0xffffffff, 0, 0) == 0xffffffff);
  assert(retargeted(&call, SYS_wait4, 0, 100, 1) == 100);
  assert(retargeted(&call, SYS_wait4, 102, 0, 0) == 102);
  assert(retargeted(&call, SYS_waitid, P_PID, 100, 1) == 4100);
  assert(retargeted(&call, SYS_waitid, P_PGID, 100, 1) == 4100);
  assert(retargeted(&call, SYS_waitid, P_ALL, 100, 1) == 100);
  assert(retargeted(&call, SYS_read, 100, 100, 0) == 100);
  assert(retargeted(&other, SYS_wait4, 100, 0, 0) == 100);

  // stopped in the vdso, which is moved to its saved address only later: nothing is mapped there
  char *gone = mmap(NULL, 4096, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  assert(gone != MAP_FAILED && munmap(gone, 4096) == 0);
  vmas[0].start = (uintptr_t)gone;
  vmas[0].end = vmas[0].start + 4096;
  vmas[0].kind = VMA_VDSO;
  assert(retargeted((uint32_t *)(gone + 0x308), SYS_wait4, 100, 0, 0) == 100);
  return 0;
}
"""


class DdsnapWaitsTest(unittest.TestCase):
    def test_a_wait_made_again_after_a_load_names_the_restored_child(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "waits.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "waits"
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
