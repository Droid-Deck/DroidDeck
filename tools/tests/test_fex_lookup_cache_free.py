import unittest
from pathlib import Path

PATCH = Path(__file__).resolve().parents[1] / "fex/patches/0063-LookupCache-Unmark-the-overcommit-range-before-freeing-it.patch"


class LookupCacheFreeTest(unittest.TestCase):
    def test_the_range_leaves_the_overcommit_list_before_it_can_be_reused(self):
        hunk = PATCH.read_text().split("\n@@ ", 1)[1].split("\n-- \n")[0].splitlines()[1:]
        kept = [line[1:].strip() for line in hunk if not line.startswith("-")]
        body = kept[kept.index("LookupCache::~LookupCache() {") + 1:]
        self.assertEqual(
            body[:3],
            [
                "ctx->SyscallHandler->UnmarkOvercommitRange(PagePointer, TotalCacheSize);",
                "FEXCore::Allocator::VirtualFree(reinterpret_cast<void*>(PagePointer), TotalCacheSize);",
                "",
            ],
        )
        self.assertEqual(sum(line.startswith("+") for line in hunk), 1)
        self.assertEqual(sum(line.startswith("-") for line in hunk), 1)


if __name__ == "__main__":
    unittest.main()
