import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SHADERS = ROOT / "app/src/main/cpp/framegen/ddfg"
BASELINE = SHADERS / "synth_fallback.comp"
D5 = SHADERS / "synth_rc4_d5_experimental.comp"


def d5_selects_zero(motion_error, zero_error, margin=0.03, cap=0.18):
    return motion_error > cap and zero_error < cap and zero_error + margin < motion_error


class DdfgD5AbTest(unittest.TestCase):
    def test_d5_gate_keeps_good_motion(self):
        self.assertFalse(d5_selects_zero(0.08, 0.01))

    def test_d5_gate_selects_clearer_zero_motion_candidate(self):
        self.assertTrue(d5_selects_zero(0.35, 0.07))

    def test_d5_gate_rejects_bad_zero_motion_candidate(self):
        self.assertFalse(d5_selects_zero(0.35, 0.22))

    def test_d5_gate_rejects_insignificant_improvement(self):
        self.assertFalse(d5_selects_zero(0.21, 0.19))

    def test_production_shader_is_unchanged_baseline(self):
        base = BASELINE.read_text()
        d5 = D5.read_text()
        self.assertNotIn("d5Margin", base)
        self.assertIn("d5Margin", d5)
        self.assertIn("zeroPhotometricError", d5)

    def test_both_variants_compile_and_validate(self):
        compiler = shutil.which(os.environ.get("GLSLANG_VALIDATOR", "glslangValidator"))
        validator = shutil.which(os.environ.get("SPIRV_VAL", "spirv-val"))
        disassembler = shutil.which(os.environ.get("SPIRV_DIS", "spirv-dis"))
        if not compiler or not validator or not disassembler:
            self.skipTest("glslangValidator, spirv-val and spirv-dis are required")

        with tempfile.TemporaryDirectory(prefix="ddfg-d5-ab-") as temp:
            out = Path(temp)
            disassemblies = {}
            for name, source in (("A", BASELINE), ("B", D5)):
                spv = out / f"{name}.spv"
                asm = out / f"{name}.spvasm"
                subprocess.run(
                    [compiler, "-V", "--target-env", "vulkan1.1", str(source), "-o", str(spv)],
                    check=True, capture_output=True, text=True, timeout=120,
                )
                subprocess.run(
                    [validator, "--target-env", "vulkan1.1", str(spv)],
                    check=True, capture_output=True, text=True, timeout=30,
                )
                subprocess.run(
                    [disassembler, str(spv), "-o", str(asm)],
                    check=True, capture_output=True, text=True, timeout=30,
                )
                disassemblies[name] = asm.read_text()

            for name, asm in disassemblies.items():
                self.assertRegex(asm, r"OpExecutionMode %main LocalSize 16 16 1", name)
                for binding in (0, 32, 33, 34, 35, 48):
                    self.assertRegex(
                        asm,
                        rf"(?m)^\s*OpDecorate %\w+ Binding {binding}\s*$",
                        f"{name}: missing binding {binding}",
                    )
            self.assertNotEqual(
                (out / "A.spv").read_bytes(),
                (out / "B.spv").read_bytes(),
                "A and B unexpectedly compiled to identical SPIR-V",
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
