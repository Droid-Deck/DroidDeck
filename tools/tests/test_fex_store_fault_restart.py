import re
import unittest
from pathlib import Path

PATCHES = Path(__file__).resolve().parents[1] / "fex/patches"
PROBE = PATCHES.parent / "probes/store-fault-restart.c"
DISPATCHER = "FEXCore/Source/Interface/Core/OpcodeDispatcher.cpp"
MOVE_STACK = "StoreGPRRegister(X86State::REG_RSP, Add(GPRSize, SP, Increment));"


def body(number):
    [patch] = PATCHES.glob(f"{number}-*.patch")
    parts = re.split(r"^diff --git a/(\S+) \S+\n", patch.read_text(), flags=re.M)
    assert parts[1::2] == [DISPATCHER], parts[1::2]
    return parts[2].split("\n-- \n")[0]


def after(text):
    return " ".join(line[1:].strip() for line in text.splitlines() if line[:1] in ("+", " ") and not line.startswith("+++"))


class MemoryPopTest(unittest.TestCase):
    def setUp(self):
        self.pop = after(body("0060")).split("void OpDispatchBuilder::POPOp(")[1].split("void OpDispatchBuilder::")[0]

    def test_register_pop_is_unchanged(self):
        self.assertIn("if (Op->Dest.IsGPR()) { StoreResultGPR(Op, Pop(Size)); return; }", self.pop)

    def test_stack_pointer_is_written_once_and_after_the_store(self):
        self.assertEqual(self.pop.count("StoreGPRRegister("), 1)
        self.assertTrue(self.pop.rstrip().endswith(f"_StoreMemGPRAutoTSO(Size, Address, Value, Size); {MOVE_STACK} }}"), self.pop)

    def test_stack_relative_destination_uses_the_incremented_stack_pointer(self):
        self.assertIn("if (BaseIsSP) { Address.Offset += Increment; }", self.pop)
        for base in ("Dest.Data.GPR.GPR", "Dest.Data.GPRIndirect.GPR", "Dest.Data.SIB.Base"):
            self.assertIn(f"{base} == X86State::REG_RSP", self.pop)

    def test_probe_covers_stack_relative_destinations(self):
        for name in ("pop dword [esp]", "pop word [esp]", "pop dword [esp + 8]", "pop word [esp + 8]"):
            self.assertIn(f'"{name}"', PROBE.read_text())


class CarryTest(unittest.TestCase):
    def test_add_and_subtract_with_carry_store_to_plain_memory_first(self):
        text = after(body("0061"))
        self.assertEqual(text.count("!DestRAX && !Op->Dest.IsGPR() && !DestIsLockedMem(Op);"), 2)
        for operation in ("Add", "Sub"):
            self.assertIn(f"StoreResultGPR(Op, {operation}(OpSize, Before, IncrementByCarry(OpSize, Src)));", text)

    def test_rotates_store_to_memory_before_the_carry(self):
        text = after(body("0061"))
        self.assertEqual(text.count("if (!StoresToGPR) { StoreResultGPR(Op, Res); SetCFDirect("), 3)

    def test_register_forms_keep_carry_first(self):
        text = after(body("0061"))
        self.assertEqual(text.count("if (StoresToGPR) { SetCFDirect("), 4)
        self.assertEqual(text.count("if (StoresToGPR) { StoreResultGPR(Op, Res); }"), 3)


if __name__ == "__main__":
    unittest.main()
