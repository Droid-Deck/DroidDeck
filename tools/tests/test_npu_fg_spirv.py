"""Check the three compositor shaders of the NPU frame generation engine."""
import os
from pathlib import Path
import re
import runpy
import shutil
import struct
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
NPU = ROOT / "app/src/main/cpp/framegen/npu"
GENERATOR = runpy.run_path(str(ROOT / "tools/npu-fg/gen_spv.py"))


class NpuFgShaders(unittest.TestCase):
    def test_shipped_modules(self):
        header = (NPU / "npu_fg_spv.hpp").read_text(encoding="utf-8")
        validator = shutil.which("spirv-val")
        compiler = GENERATOR["ndk_glslc"]()
        with tempfile.TemporaryDirectory() as folder:
            for name, source in (("Pack", "npu_fg_pack"), ("Decode", "npu_fg_decode"), ("Warp", "npu_fg_warp")):
                with self.subTest(shader=source):
                    match = re.search(rf"k{name}Spv\[(\d+)\] = \{{([^}}]*)\}};", header)
                    self.assertIsNotNone(match)
                    words = [int(word, 16) for word in re.findall(r"0x([0-9a-f]+)u", match[2])]
                    self.assertEqual(len(words), int(match[1]))
                    self.assertEqual(words[:2], [0x07230203, 0x00010300])
                    data = struct.pack(f"<{len(words)}I", *words)
                    spv = Path(folder) / f"{source}.spv"
                    if validator:
                        spv.write_bytes(data)
                        subprocess.run([validator, "--target-env", "vulkan1.1", spv], check=True)
                    if compiler:
                        spv = Path(folder) / f"{source}.rebuilt.spv"
                        GENERATOR["compile_spv"](compiler, NPU / "shaders" / f"{source}.comp", spv)
                        self.assertEqual(data, spv.read_bytes(), "Regenerate with tools/npu-fg/gen_spv.py")
