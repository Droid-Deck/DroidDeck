import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "bionic-runtime"))
from check_armv8_a import parse_lse_instructions


class Armv8BaselineOpcodeTest(unittest.TestCase):
    def test_all_lse_atomic_families_and_aliases_are_rejected(self):
        mnemonics = [
            "cas", "casa", "casal", "casl", "casp", "caspa", "caspal", "caspl",
            "swp", "swpa", "swpal", "swpl",
            "ldadd", "ldadda", "ldaddal", "ldaddl",
            "ldclr", "ldeor", "ldset", "ldsmax", "ldsmin", "ldumax", "ldumin",
            "stadd", "staddl", "staddal", "stclr", "steor", "stset",
            "stsmax", "stsmin", "stumax", "stumin",
        ]
        disassembly = "\n".join(
            f"  {index * 4:08x}: c89ffc20  {mnemonic} x0, x1, [x2]"
            for index, mnemonic in enumerate(mnemonics)
        )
        found = parse_lse_instructions(disassembly)
        self.assertEqual([mnemonic for _, mnemonic in found], mnemonics)

    def test_non_lse_instructions_are_accepted(self):
        disassembly = """\
00000000:  aa0103e0  mov x0, x1
00000004:  885f7c20  ldxr w0, [x1]
00000008:  88027c20  stxr w2, w0, [x1]
0000000c:  d65f03c0  ret
"""
        self.assertEqual(parse_lse_instructions(disassembly), [])

    def test_byte_oriented_objdump_output_is_parsed(self):
        disassembly = "00000010: 20 fc 9f c8  ldaddal x0, x1, [x2]"
        self.assertEqual(parse_lse_instructions(disassembly), [(1, "ldaddal")])


if __name__ == "__main__":
    unittest.main()
