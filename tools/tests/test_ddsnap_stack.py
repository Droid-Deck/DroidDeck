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

static volatile int32_t *on_the_stack;
static int seen;

static int hook(int64_t mono, int64_t boot) {
  seen = *on_the_stack;
  return 0;
}

static void hooks_find_the_program_s_own_stack(void) {
  const size_t size = 1 << 20, room = 64 << 10;
  char *stack = mmap(NULL, size, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  char *aside = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  assert(stack != MAP_FAILED && aside != MAP_FAILED && munmap(stack, size) == 0);
  assert(mmap(stack + size / 2, room, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == stack + size / 2);
  on_the_stack = (int32_t *)(stack + size - 64);
  *(int32_t *)(aside + size - 64) = 42;
  struct snap_vma mapped = {.start = (uintptr_t)stack, .end = (uintptr_t)stack + size, .kind = VMA_ANON};
  vmas = &mapped;
  nvmas = 1;
  kernel_stack = (uintptr_t)stack + size / 2;
  kernel_stack_end = kernel_stack + room;
  left_stack = 1;
  deferred[0].vma = 0;
  deferred[0].at = (uintptr_t)aside;
  ndeferred = 1;
  static struct snap_proc p;
  p.shift_addr = (uintptr_t)hook;
  wake_program(&p, (struct stack_room){0});
  assert(seen == 42);
}

int main(void) {
  hooks_find_the_program_s_own_stack();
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
