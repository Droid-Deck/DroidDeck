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
        self.assertIn('pipelines_ensure(cw > nw || ch > nh ? 4 : 0, &after)', preflight)
        self.assertNotIn('pipelines_ensure(out_w > nw || out_h > nh', preflight)

    def test_three_late_runs_disable_the_filter_until_its_directory_changes(self):
        source = (SOURCES / 'npu_sr.c').read_text()
        ready = source[source.index('int npu_sr_ready('):source.index('int npu_sr_execute(')]
        run = source[source.index('int npu_sr_execute('):]
        set_dir = source[source.index('void npu_sr_set_dir('):source.index('int npu_sr_in_use(')]
        self.assertIn('if (!again) g_timeout_disabled = 1;', run)
        self.assertIn('!g_timeout_disabled', ready)
        self.assertIn('g_timeout_disabled = 0;', set_dir)
        self.assertIn('g_failed_w = w;', source[source.index('static void run_graph('):source.index('static void *worker(')])

    def test_split_prefix_commits_layout_and_abort_returns_client_images(self):
        source = (REPO / 'app/src/main/cpp/waylandcomp/src/vk_present.c').read_text()
        self.assertIn('g_split_submitted = 1;', source)
        self.assertIn('split_commit_layouts();', source)
        self.assertIn('release_external_client_draws(cmd, g_split_draws, g_split_n);', source)
        self.assertIn('if (k == 0 && qr != VK_ERROR_DEVICE_LOST) split_abort(cmd);', source)
        self.assertIn('split_abort(g_cmds[0]);', source)

    def test_lsfg_vtcm_wait_uses_one_monotonic_clock(self):
        source = (REPO / 'app/src/main/cpp/framegen/lsfg/npu/lsfg_npu_local.c').read_text()
        wait = source[source.index('int lsfg_npu_local_wait_full_vtcm_release('):source.index('static int handle_dead(')]
        self.assertIn('pthread_condattr_setclock(&attr, CLOCK_MONOTONIC)', source)
        self.assertIn('clock_gettime(CLOCK_MONOTONIC, &until)', wait)
        self.assertNotIn('CLOCK_REALTIME', wait)

    def test_builtin_quicksrnet_does_not_trust_an_existing_graph_cache(self):
        source = (REPO / 'tools/upscale/layer/fsr4_qnn.c').read_text()
        self.assertIn('int ok = built ? 0 : graph_load_locked(', source)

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
