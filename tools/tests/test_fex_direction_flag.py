import re
import unittest
from pathlib import Path

PATCHES = Path(__file__).resolve().parents[1] / "fex/patches"
VERSION = r"^{}.* FormatVersion = (.+);$"


def patch(number):
    [path] = PATCHES.glob(f"{number}-*.patch")
    return path


def cache_version(expression):
    total = 0
    for term in expression.split("|"):
        value, _, shift = term.strip(" ()").partition("<<")
        total |= int(value, 0) << int(shift or "0", 0)
    return total


class DirectionFlagTest(unittest.TestCase):
    def setUp(self):
        text = patch("0064").read_text()
        self.author = re.search(r"^From: (.+)$", text, re.M).group(1)
        self.hunk = text.split("a/FEXCore/Source/Interface/Core/OpcodeDispatcher.h b/")[1].split("\ndiff --git ")[0]

    def test_direction_flag_joins_the_flush_before_each_instruction(self):
        after = " ".join(" ".join(line[1:] for line in self.hunk.splitlines() if line[:1] in ("+", " ")).split())
        self.assertIn("const uint64_t DFMask = 1ull << DFIndex;", after)
        self.assertIn("Mask &= (GPRMask | FPRMask | DFMask); Bits &= Mask;", after)

    def test_registers_flushed_before_stay_flushed(self):
        removed = [line[1:].strip() for line in self.hunk.splitlines() if line.startswith("-") and not line.startswith("---")]
        self.assertEqual(removed, ["Mask &= (GPRMask | FPRMask);"])

    def test_later_string_instructions_reuse_the_flushed_value(self):
        lines = patch("0066").read_text().splitlines()
        added = [line[1:].strip() for line in lines if line.startswith("+") and not line.startswith("+++")]
        removed = [line[1:].strip() for line in lines if line.startswith("-") and line.endswith(";")]
        self.assertIn("RegCache.Cached &= ~(SRAOnly ? Mask & ~(1ull << DFIndex) : Mask);", added)
        self.assertEqual(removed, ["RegCache.Cached &= ~Mask;"])

    def test_authorship_is_kept(self):
        self.assertTrue(self.author.startswith("Utkarsh Dalal <"))


class CachedCodeTest(unittest.TestCase):
    def test_code_cached_before_the_change_is_dropped(self):
        own = patch("0065")
        [old], [new] = (re.findall(VERSION.format(re.escape(sign)), own.read_text(), re.M) for sign in "-+")
        earlier = [found for path in sorted(PATCHES.glob("*.patch")) if path.name < own.name
                   for found in re.findall(VERSION.format(re.escape("+")), path.read_text(), re.M)]
        self.assertEqual(earlier[-1], old)
        self.assertGreater(cache_version(new), cache_version(old))
        self.assertLessEqual(cache_version(new), 0xFFFF)


if __name__ == "__main__":
    unittest.main()
