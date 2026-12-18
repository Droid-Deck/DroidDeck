"""Check the two BacterIA shaders that ship in the LSFG NPU path."""
import os
from pathlib import Path
import re
import runpy
import shutil
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
LSFG = ROOT / "app/src/main/cpp/framegen/lsfg"
GENERATOR = runpy.run_path(str(ROOT / "tools/lsfg-npu/gen_bacteria_spv.py"))


class BacteriaShaders(unittest.TestCase):
    def test_regeneration_requires_pinned_ndk_even_with_path_compilers(self):
        version = GENERATOR["NDK_VERSION"]
        with tempfile.TemporaryDirectory() as folder:
            sdk = Path(folder)
            ndk = sdk / "ndk" / version
            tools = ndk / "shader-tools" / "host"
            tools.mkdir(parents=True)
            suffix = ".exe" if os.name == "nt" else ""
            (tools / ("glslc" + suffix)).touch(mode=0o755)
            for name in ("glslc", "glslangValidator"):
                (sdk / (name + suffix)).touch(mode=0o755)
            properties = ndk / "source.properties"
            with patch.dict(os.environ, {"PATH": str(sdk), "ANDROID_HOME": str(sdk)}, clear=True):
                properties.write_text("Pkg.Revision = wrong\n")
                with self.assertRaisesRegex(SystemExit, re.escape(version)):
                    GENERATOR["main"]()
                properties.write_text(f"Pkg.Revision = {version}\n")
                self.assertEqual(GENERATOR["ndk_glslc"]().parent, tools.resolve())

    def test_shipped_modules(self):
        header = (LSFG / "lsfg_bacteria_spv.hpp").read_text()
        validator = shutil.which("spirv-val")
        compiler = GENERATOR["ndk_glslc"]()
        with tempfile.TemporaryDirectory() as folder:
            for name in ("Pack", "Blend"):
                with self.subTest(shader=name):
                    match = re.search(rf"kBac{name}Spv\[(\d+)\] = \{{([^}}]*)\}};", header)
                    self.assertIsNotNone(match)
                    words = [int(word, 16) for word in re.findall(r"0x([0-9a-f]+)u", match[2])]
                    self.assertEqual(len(words), int(match[1]))
                    self.assertEqual(words[:2], [0x07230203, 0x00010300])
                    data = struct.pack(f"<{len(words)}I", *words)
                    spv = Path(folder) / f"{name}.spv"
                    if validator:
                        spv.write_bytes(data)
                        subprocess.run([validator, "--target-env", "vulkan1.1", spv], check=True)
                    if compiler:
                        source = LSFG / "shaders" / f"bac_{name.lower()}.comp"
                        spv = Path(folder) / f"{name}.rebuilt.spv"
                        GENERATOR["compile_spv"](compiler, source, spv)
                        self.assertEqual(data, spv.read_bytes(), "Regenerate with tools/lsfg-npu/gen_bacteria_spv.py")
