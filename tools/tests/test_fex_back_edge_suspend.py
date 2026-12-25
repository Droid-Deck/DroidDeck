import re
import unittest
from pathlib import Path

PATCHES = Path(__file__).resolve().parents[1] / "fex/patches"
PATCH = PATCHES / "0064-Arm64JIT-Check-for-a-suspend-on-a-conditional-back-edge.patch"


def added(path):
    section = PATCH.read_text().split(f"diff --git a/{path} b/{path}\n", 1)[1].split("\ndiff --git ", 1)[0]
    return "\n".join(line[1:] for line in section.splitlines() if line.startswith("+") and not line.startswith("+++"))


class BackEdgeSuspendTest(unittest.TestCase):
    def test_every_kind_of_conditional_branch_has_the_checked_form(self):
        ops = added("FEXCore/Source/Interface/Core/JIT/BranchOps.cpp")
        for inverse in ("(void)cbnz(", "(void)cbz(", "(void)tbnz(", "(void)tbz(", "^ 1), &NotTaken"):
            self.assertIn(inverse, ops)
        self.assertIn("EmitSuspendInterruptCheck(TrueTargetLabel);", ops)

    def test_cached_code_without_the_check_is_not_reused(self):
        header = added("FEXCore/Source/Interface/Core/DiskCache.h")
        revision = int(re.search(r"\((\d+) << 8\)", header).group(1))
        self.assertGreaterEqual(revision, 2)


if __name__ == "__main__":
    unittest.main()
