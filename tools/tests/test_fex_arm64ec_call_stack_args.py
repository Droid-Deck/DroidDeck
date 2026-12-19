import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

PATCH = Path(__file__).resolve().parents[1] / "fex/patches/0049-ARM64EC-point-x4-past-the-return-address-on-misaligned-calls.patch"
SYSROOT = Path("/usr/aarch64-linux-gnu")

HARNESS_S = r"""
.data
.balign 8
.global X64ReturnInstr
X64ReturnInstr: .quad 0x52657475726e3634
saved_sp: .quad 0
.global seen
seen: .quad 0, 0, 0, 0

.text
.global run_exit
run_exit:
  stp x29, x30, [sp, #-16]!
  stp x19, x20, [sp, #-16]!
  mov x19, sp
  adrp x20, saved_sp
  str x19, [x20, #:lo12:saved_sp]
  mov sp, x0
  adrp x17, entry_thunk
  add x17, x17, #:lo12:entry_thunk
EXTRACTED

entry_thunk:
  adrp x20, seen
  add x20, x20, #:lo12:seen
  str x4, [x20]
  mov x9, sp
  str x9, [x20, #8]
  str lr, [x20, #16]
  ldr x9, [x4, #0x20]
  str x9, [x20, #24]
  adrp x20, saved_sp
  ldr x19, [x20, #:lo12:saved_sp]
  mov sp, x19
  ldp x19, x20, [sp], #16
  ldp x29, x30, [sp], #16
  ret
"""

HARNESS_C = r"""
#include <stdint.h>
#include <stdio.h>
#include <string.h>

extern uint64_t seen[4];
extern uint64_t X64ReturnInstr;
void run_exit(uint64_t* x64_rsp);

static int check(const char* name, size_t rsp_offset) {
  static uint64_t stack[64] __attribute__((aligned(16)));
  memset(stack, 0, sizeof(stack));
  uint64_t* rsp = (uint64_t*)((char*)&stack[16] + rsp_offset);
  rsp[0] = 0x1111111111111111;  /* return address pushed by the x64 call */
  rsp[1] = rsp[2] = rsp[3] = rsp[4] = 0x4848484848484848;  /* home space */
  rsp[5] = 0x5555555555555555;  /* fifth argument */
  run_exit(rsp);
  int aligned_call = rsp_offset == 8;
  uint64_t want_sp = aligned_call ? (uint64_t)(rsp + 1) : (uint64_t)rsp;
  uint64_t want_lr = aligned_call ? rsp[0] : X64ReturnInstr;
  printf("%s x4=%+ld sp=%s lr=%s arg5=%s\n", name, (long)(seen[0] - (uint64_t)rsp),
         seen[1] == want_sp ? "ok" : "wrong", seen[2] == want_lr ? "ok" : "wrong",
         seen[3] == rsp[5] ? "ok" : "wrong");
  return seen[1] == want_sp && seen[2] == want_lr && seen[3] == rsp[5];
}

int main(void) {
  int ok = check("aligned", 8);
  ok &= check("misaligned", 0);
  return ok ? 0 : 1;
}
"""


def patched_sides(text):
    hunk = text.split("+++ b/Source/Windows/ARM64EC/Module.S", 1)[1]
    hunk = hunk.split("\ndiff --git", 1)[0].split("\n-- \n", 1)[0]
    before, after = [], []
    for line in hunk.splitlines()[1:]:
        if line.startswith("@@"):
            continue
        if line.startswith("-"):
            before.append(line[1:])
        elif line.startswith("+"):
            after.append(line[1:])
        else:
            before.append(line[1:])
            after.append(line[1:])
    return "\n".join(before), "\n".join(after)


def transition(source):
    found = re.search(r"^  mov x4, sp\n.*?^ret_sp_misaligned:\n.*?^  br x17\n", source + "\n", re.S | re.M)
    if not found:
        raise AssertionError("ExitFunctionEC's return-address handling is not in the patch's hunk")
    return found.group(0)


def qemu():
    for name in ("qemu-aarch64", "qemu-aarch64-static"):
        if shutil.which(name):
            return name
    return None


class FexArm64ecCallStackArgsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not (shutil.which("aarch64-linux-gnu-gcc") and qemu() and SYSROOT.is_dir()):
            if os.environ.get("CI"):
                raise AssertionError("CI must install gcc-aarch64-linux-gnu, libc6-dev-arm64-cross and qemu-user")
            raise unittest.SkipTest("needs aarch64-linux-gnu-gcc, libc6-dev-arm64-cross and qemu-user")
        cls.before, cls.after = patched_sides(PATCH.read_text())
        cls.tmp = tempfile.TemporaryDirectory(prefix="droiddeck-fex-ec-")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_transition(self, name, source):
        out = Path(self.tmp.name)
        (out / f"{name}.S").write_text(HARNESS_S.replace("EXTRACTED", transition(source)))
        (out / "main.c").write_text(HARNESS_C)
        program = out / name
        subprocess.run(["aarch64-linux-gnu-gcc", "-O1", "-Wall", "-Werror", "-static", str(out / "main.c"),
                        str(out / f"{name}.S"), "-o", str(program)], check=True)
        return subprocess.run([qemu(), "-L", str(SYSROOT), str(program)], capture_output=True, text=True, timeout=60)

    def test_unpatched_misaligned_call_reads_stack_arguments_one_slot_low(self):
        lines = self.run_transition("before", self.before).stdout.splitlines()
        self.assertIn("aligned x4=+8 sp=ok lr=ok arg5=ok", lines)
        self.assertIn("misaligned x4=+0 sp=ok lr=ok arg5=wrong", lines)

    def test_patched_entry_thunk_finds_the_fifth_argument_for_both_alignments(self):
        result = self.run_transition("after", self.after)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        lines = result.stdout.splitlines()
        self.assertIn("aligned x4=+8 sp=ok lr=ok arg5=ok", lines)
        self.assertIn("misaligned x4=+8 sp=ok lr=ok arg5=ok", lines)

    def test_patch_applies_to_module_s_only(self):
        text = PATCH.read_text()
        self.assertEqual(re.findall(r"^diff --git a/(\S+)", text, re.M), ["Source/Windows/ARM64EC/Module.S"])


if __name__ == "__main__":
    unittest.main()
