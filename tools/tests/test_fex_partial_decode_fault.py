import platform
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

FEX = Path(__file__).resolve().parents[1] / "fex"
PATCH = FEX / "patches/0050-Frontend-report-a-partial-decode-at-the-first-unread.patch"
PROBE = FEX / "probes/page-split-fault.c"
FRONTEND = "FEXCore/Source/Interface/Core/Frontend.cpp"


def files():
    sections = re.split(r"^diff --git a/(\S+) \S+\n", PATCH.read_text(), flags=re.M)
    return {sections[i]: sections[i + 1] for i in range(1, len(sections), 2)}


def changed(prefix):
    return [line[1:].strip() for line in files()[FRONTEND].splitlines()
            if line.startswith(prefix) and not line.startswith(prefix * 3)]


class PartialDecodeFaultPatchTest(unittest.TestCase):
    def test_only_the_decoder_changes(self):
        self.assertEqual(list(files()), [FRONTEND])

    def test_the_fault_offset_is_the_count_of_readable_bytes(self):
        self.assertEqual(changed("-"), ["return DecodeInst->InstSize ? DecodedBlockStatus::PARTIAL_DECODE_INST : DecodedBlockStatus::NOEXEC_INST;"])
        self.assertEqual(changed("+"), [
            "DecodeInst->InstSize = InstructionSize;",
            "return InstructionSize ? DecodedBlockStatus::PARTIAL_DECODE_INST : DecodedBlockStatus::NOEXEC_INST;",
        ])

    def test_the_change_is_in_the_non_executable_branch(self):
        self.assertIn("    if (HitNonExecutableRange) {\n-", files()[FRONTEND])

    def test_patch_is_not_marked_fixed_upstream(self):
        self.assertNotIn("Fixed-upstream", PATCH.read_text())


@unittest.skipUnless(platform.machine() == "x86_64", "the probe is x86 code")
class PageSplitFaultProbeTest(unittest.TestCase):
    def test_native_faults_name_the_first_byte_on_the_closed_page(self):
        compiler = shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")
        if not compiler:
            self.skipTest("no C compiler")
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "probe"
            subprocess.run([compiler, "-O2", "-o", str(binary), str(PROBE)], check=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=60)
        self.assertEqual(result.stdout.split("\n")[:-1], ["vex2 2", "vex3 3", "rex 2", "nop 1"])
        self.assertEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
