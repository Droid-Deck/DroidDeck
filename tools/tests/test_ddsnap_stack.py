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

int main(void) {
  const uint64_t low = 0x70000000, base = low + 7928 * 1024, top = low + 8 * 1024 * 1024;
  struct stack_room full = {low, base}, partial = {base - 65536, base}, none = {0};
  struct snap_vma mapped[2] = {0};
  vmas = mapped;
  nvmas = 1;
  vmas[0] = (struct snap_vma){.start = base, .end = top, .kind = VMA_ANON};

  assert(guest_mapping(base, top, none));
  assert(!guest_mapping(low, base, none));
  assert(guest_mapping(low, base, full));
  assert(guest_mapping(low, top, full));
  assert(guest_mapping(low, low + 4096, full));
  assert(!guest_mapping(low - 4096, low, full));
  assert(!guest_mapping(top, top + 4096, full));
  assert(guest_mapping(partial.start, partial.end, partial));
  assert(!guest_mapping(low, partial.start, partial));

  vmas[nvmas++] = (struct snap_vma){.start = low, .end = base, .kind = VMA_ANON};
  assert(guest_mapping(low, base, none));
  return 0;
}
"""


class DdsnapStackTest(unittest.TestCase):
    def test_a_second_save_keeps_the_room_mapped_below_the_guest_stack(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "stack.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "stack"
            subprocess.run([cc, "-O1", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=30)
