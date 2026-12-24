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
#include <assert.h>

int main(int argc, char **argv) {
  assert(argc == 3);
  pid_t self = getpid();
  struct { int32_t word[4]; uint64_t memory; } control = {{0}, 700ull << 20};
  uint64_t with = (uint64_t)(uintptr_t)&control, without = 0;
  uint64_t base = save_size(&self, &without, 1);
  assert(base > 0 && base < (512ull << 20));
  uint64_t seen = 0;
  struct iovec l = {&seen, sizeof(seen)}, r = {&control.memory, sizeof(seen)};
  if (process_vm_readv(self, &l, 1, &r, 1, 0) == sizeof(seen)) {
    uint64_t gpu = save_size(&self, &with, 1) - base;
    assert(gpu >= (690ull << 20) && gpu <= (710ull << 20));
  }
  refuse_without_room(argv[1], strtoull(argv[2], NULL, 10));
  return 0;
}
"""


class DdsnapStorageTest(unittest.TestCase):
    def test_a_save_that_does_not_fit_is_refused_before_the_session_is_touched(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "storage.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "storage"
            subprocess.run([cc, "-O1", "-I", SNAPSHOT, src, "-o", exe], check=True)
            fits = subprocess.run([*prefix, exe, tmp, "0"], capture_output=True, text=True, timeout=30)
            self.assertEqual(0, fits.returncode, fits.stderr)
            full = subprocess.run([*prefix, exe, tmp, str(1 << 60)], capture_output=True, text=True, timeout=30)
            self.assertEqual(76, full.returncode, full.stderr)
            self.assertIn("not enough storage to freeze", full.stderr)


if __name__ == "__main__":
    unittest.main()
