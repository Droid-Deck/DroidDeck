import re
import unittest
from pathlib import Path

PATCH = Path(__file__).resolve().parents[1] / "fex/patches/0059-LookupCache-Never-match-address-zero-against-an-empty-entry.patch"
CORE = "FEXCore/Source/Interface/Core/"


def files():
    sections = re.split(r"^diff --git a/(\S+) \S+\n", PATCH.read_text(), flags=re.M)
    return {sections[i]: sections[i + 1].split("\n-- \n")[0] for i in range(1, len(sections), 2)}


def lines(section, sign):
    return [line[1:].strip() for line in section.splitlines() if line.startswith(sign) and not line.startswith(sign * 3)]


class NullLookupTest(unittest.TestCase):
    def test_empty_l1_slot_is_tagged_on_creation_clear_and_growth(self):
        self.assertEqual(lines(files()[CORE + "LookupCache.cpp"], "+").count("MarkNullL1EntryEmpty();"), 2)
        header = files()[CORE + "LookupCache.h"]
        self.assertEqual(lines(header, "+").count("MarkNullL1EntryEmpty();"), 1)
        self.assertRegex(header, r"VirtualDontNeed\([^\n]*L1Pointer[^\n]*\n\+\s+MarkNullL1EntryEmpty\(\);")
        self.assertIn("reinterpret_cast<LookupCacheEntry*>(L1Pointer)->GuestCode = ~0ULL;", lines(header, "+"))

    def test_invalidated_l1_entry_cannot_match_address_zero(self):
        header = files()[CORE + "LookupCache.h"]
        self.assertIn("L1Entry.GuestCode = 0;", lines(header, "-"))
        self.assertIn("L1Entry.GuestCode = ~Address;", lines(header, "+"))

    def test_l2_match_requires_host_code(self):
        self.assertIn(
            "if (BlockPointers[PageOffset].GuestCode == Address && BlockPointers[PageOffset].HostCode) {",
            lines(files()[CORE + "LookupCache.h"], "+"),
        )

    def test_return_stack_match_requires_host_code(self):
        self.assertIn("(void)cbz(ARMEmitter::Size::i64Bit, TMP2, &LoopTop);", lines(files()[CORE + "Dispatcher/Dispatcher.cpp"], "+"))
        jit = files()[CORE + "JIT/BranchOps.cpp"]
        self.assertIn("(void)cbz(ARMEmitter::Size::i64Bit, TMP1, &SkipFullLookup);", lines(jit, "-"))
        self.assertIn("(void)cbnz(ARMEmitter::Size::i64Bit, TMP1, &CallRetMiss);", lines(jit, "+"))
        self.assertIn("(void)cbnz(ARMEmitter::Size::i64Bit, TMP2, &SkipFullLookup);", lines(jit, "+"))

    def test_added_code_has_no_comments(self):
        for name, section in files().items():
            for line in lines(section, "+"):
                self.assertNotIn("//", line, name)


if __name__ == "__main__":
    unittest.main()
