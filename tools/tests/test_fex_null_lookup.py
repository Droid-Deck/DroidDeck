import re
import unittest
from pathlib import Path

PATCH = Path(__file__).resolve().parents[1] / "fex/patches/0059-ARM64EC-Deliver-a-guest-jump-to-address-zero-as-a-guest-fault.patch"
CACHE = "FEXCore/Source/Interface/Core/LookupCache.h"
MODULE = "Source/Windows/ARM64EC/Module.cpp"


def files():
    sections = re.split(r"^diff --git a/(\S+) \S+\n", PATCH.read_text(), flags=re.M)
    return {sections[i]: sections[i + 1].split("\n-- \n")[0] for i in range(1, len(sections), 2)}


def lines(section, sign):
    return [line[1:].strip() for line in section.splitlines() if line.startswith(sign) and not line.startswith(sign * 3)]


class NullLookupTest(unittest.TestCase):
    def test_emitted_call_return_and_lookup_code_is_unchanged(self):
        self.assertEqual(sorted(files()), sorted([CACHE, MODULE]))

    def test_only_a_host_jump_to_zero_from_emulated_code_is_redirected(self):
        added = " ".join(lines(files()[MODULE], "+"))
        self.assertEqual(lines(files()[MODULE], "-"), [])
        self.assertTrue(
            added.startswith(
                "if (!NativeContext->Pc && NativeContext->X28 == reinterpret_cast<uint64_t>(Thread->CurrentFrame) && "
                "IsEmulatorStackAddress(CPUArea, NativeContext->Sp)) {"
            ),
            added,
        )
        self.assertIn("Thread->CurrentFrame->State.rip = 0;", added)
        self.assertIn("NativeContext->Pc = Thread->CurrentFrame->Pointers.DispatcherLoopTop;", added)

    def test_invalidated_l1_entry_cannot_match_address_zero(self):
        self.assertEqual(lines(files()[CACHE], "-"), ["L1Entry.GuestCode = 0;"])
        self.assertEqual(lines(files()[CACHE], "+"), ["L1Entry.GuestCode = ~Address;"])

    def test_added_code_has_no_comments(self):
        for name, section in files().items():
            for line in lines(section, "+"):
                self.assertNotIn("//", line, name)


if __name__ == "__main__":
    unittest.main()
