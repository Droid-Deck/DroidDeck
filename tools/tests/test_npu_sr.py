"""The NPU scaling filter's runtime against an NPU that answers, answers late, or does not."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[2]
SOURCES = REPO / 'app/src/main/cpp/waylandcomp/src'


class NpuSrTest(unittest.TestCase):
    def test_preflight_uses_clamped_output_dimensions(self):
        source = (SOURCES / 'effects_chain.c').read_text()
        start = source.index('static int npu_upscale(')
        end = source.index('\n}', start) + 2
        preflight = source[start:end]
        self.assertIn('const int cw = out_w > FX_MAX_DIM ? FX_MAX_DIM : out_w < 1 ? 1 : out_w;', preflight)
        self.assertIn('const int ch = out_h > FX_MAX_DIM ? FX_MAX_DIM : out_h < 1 ? 1 : out_h;', preflight)
        self.assertIn('const int beyond = (cw > nw && nw < FX_MAX_DIM) || (ch > nh && nh < FX_MAX_DIM);', preflight)
        self.assertIn('pipelines_ensure(beyond ? 4 : 0, &after)', preflight)
        self.assertNotIn('(out_w <= *w && out_h <= *h)', preflight)

    def test_an_npu_that_does_not_answer_holds_nobody_up(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            self.skipTest('A host C compiler is required')
        candidates = [Path('/usr/include/vulkan'), Path('/opt/homebrew/include/vulkan')]
        for name in ('ANDROID_NDK_HOME', 'ANDROID_NDK_ROOT', 'NDK_HOME'):
            if os.environ.get(name):
                candidates.extend(Path(os.environ[name]).glob('toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan'))
        for sdk in {Path(os.environ.get('ANDROID_HOME', '/nonexistent')),
                    Path(os.environ.get('ANDROID_SDK_ROOT', '/nonexistent')),
                    Path.home() / 'Library/Android/sdk', Path.home() / 'Android/Sdk'}:
            candidates.extend(sdk.glob('ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan'))
        headers = next((p for p in candidates if (p / 'vulkan.h').is_file()), None)
        if headers is None:
            self.skipTest('Vulkan headers from the Android NDK or system SDK are required')
        with tempfile.TemporaryDirectory(prefix='droiddeck-npu-sr-') as tmp:
            folder = Path(tmp)
            shutil.copytree(headers, folder / 'include/vulkan', ignore=shutil.ignore_patterns('*.hpp'))
            if (headers.parent / 'vk_video').is_dir():
                shutil.copytree(headers.parent / 'vk_video', folder / 'include/vk_video')
            (folder / 'include/android').mkdir()
            (folder / 'include/android/hardware_buffer.h').write_text(
                '#pragma once\ntypedef struct AHardwareBuffer AHardwareBuffer;\n')
            binary = folder / 'npu-sr'
            build = subprocess.run([compiler, '-std=c11', '-pthread', '-Wall', '-Wextra', f'-I{folder / "include"}',
                                    f'-I{SOURCES}', f'-I{REPO / "tools/upscale/layer"}',
                                    str(REPO / 'tools/tests/npu_sr_harness.c'), '-o', str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=60)
            self.assertEqual((run.returncode, run.stdout.strip()), (0, 'PASS'), run.stderr)


if __name__ == '__main__':
    unittest.main()
