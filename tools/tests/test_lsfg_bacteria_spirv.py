"""Check the two BacterIA shaders that ship in the LSFG NPU path."""
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
LSFG = ROOT / "app/src/main/cpp/framegen/lsfg"


def ndk_glslc():
    version = next(line.split("=", 1)[1] for line in (ROOT / "tools/ci/toolchains.env").read_text().splitlines()
                   if line.startswith("CI_ANDROID_NDK_VERSION="))
    roots = [Path(os.environ[key]) for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT") if os.environ.get(key)]
    roots += [Path(os.environ[key]) / "ndk" / version for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT") if os.environ.get(key)]
    for root in roots:
        properties = root / "source.properties"
        if properties.is_file() and f"Pkg.Revision = {version}" in properties.read_text().splitlines():
            for folder in (root / "shader-tools").glob("*"):
                compiler = shutil.which("glslc", path=str(folder))
                if compiler:
                    return compiler
    return None


class BacteriaShaders(unittest.TestCase):
    def test_shipped_modules(self):
        header = (LSFG / "lsfg_bacteria_spv.hpp").read_text()
        validator = shutil.which("spirv-val")
        compiler = ndk_glslc()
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
                        subprocess.run([compiler, "--target-env=vulkan1.1", "-O", source, "-o", spv], check=True)
                        self.assertEqual(data, spv.read_bytes(), "Regenerate with tools/lsfg-npu/gen_bacteria_spv.py")
