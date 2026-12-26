import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SHIM = ROOT / "tools/snapshot/vkshim"


class VkshimCommandsTest(unittest.TestCase):
    def test_record_replay_and_reset(self):
        if sys.platform != "linux" or not shutil.which("cc"):
            self.skipTest("Linux host compiler required")
        headers = os.environ.get("VULKAN_HEADERS_DIR")
        if headers:
            vk = Path(headers)
        else:
            vk = next((ROOT / "external/MaliBridge/third_party").glob("Vulkan-Headers-1.4.*"), None)
            if not vk:
                self.skipTest("initialize MaliBridge or set VULKAN_HEADERS_DIR to a Vulkan-Headers checkout")
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            subprocess.run(["bash", SHIM / "platform.sh", work], check=True)
            shutil.copyfile(SHIM / "gen.py", work / "gen.py")
            subprocess.run([sys.executable, work / "gen.py", vk / "registry/vk.xml"], check=True,
                           stdout=subprocess.DEVNULL)
            executable = work / "commands"
            subprocess.run(["cc", "-std=gnu11", "-Wno-discarded-qualifiers", "-Wno-incompatible-pointer-types",
                            "-I", vk / "include", "-I", work / "platform", "-I", work, "-I", SHIM,
                            Path(__file__).with_name("vkshim_commands.c"), work / "vkshim_gen.c",
                            "-Wl,--wrap=malloc", "-Wl,--wrap=calloc", "-Wl,--wrap=connect",
                            "-pthread", "-ldl", "-o", executable], check=True)
            subprocess.run([executable], check=True, timeout=15)
