from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


@unittest.skipUnless(shutil.which('cc'), 'needs a C compiler')
class QuestBackdropTest(unittest.TestCase):
    def test_first_frame_requires_client_content(self):
        source = (ROOT / 'app/src/main/cpp/waylandcomp/src/vk_present.c').read_text()
        start = source.index('\nint vkp_render_keeps_layers(')
        end = source.index('\n}', source.index('\nint vkp_render(', start)) + 2
        with tempfile.TemporaryDirectory() as folder:
            work = Path(folder)
            (work / 'vkp_render_under_test.inc').write_text(source[start:end])
            compositor = (ROOT / 'app/src/main/cpp/waylandcomp/src/compositor.c').read_text()
            route_start = compositor.index('    if (hdr_route == 0 && !g_mirror_capture && vkp_quest_layer_presentation()')
            route_end = compositor.index('    } else if (hdr_route == 0 || hdr_route == 3)', route_start)
            (work / 'quest_route_under_test.inc').write_text(
                compositor[route_start:route_end] + '    }\n')
            hide_start = compositor.index('static void hide_unless_layered(void) {')
            hide_end = compositor.index('\n}', hide_start) + 2
            copy_start = compositor.index('static int render_without_layers(')
            copy_end = compositor.index('\n}', copy_start) + 2
            (work / 'hide_under_test.inc').write_text(
                compositor[hide_start:hide_end] + '\n' + compositor[copy_start:copy_end])
            stream_start = compositor.index('static void render_stream(void) {')
            stream_end = compositor.index('\n}', stream_start) + 2
            (work / 'render_stream_under_test.inc').write_text(compositor[stream_start:stream_end])
            branch_start = compositor.index('    if (atomic_load(&g_stream_on)) {\n        g_dirty_since_ns')
            branch_end = compositor.index('\n    }\n', branch_start) + 7
            (work / 'stream_route_under_test.inc').write_text(compositor[branch_start:branch_end])
            binary = work / 'test-first-frame'
            subprocess.run(['cc', '-std=c11', '-Wall', '-Wextra',
                            '-Wno-unused-parameter', '-Wno-unused-function', f'-I{work}',
                            str(ROOT / 'tools/quest/test_first_frame.c'), '-o', str(binary)],
                           check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('PASS: Quest first-frame', result.stdout)

    def test_backdrop_lifecycle_and_failed_buffer_initialization(self):
        with tempfile.TemporaryDirectory() as folder:
            work = Path(folder)
            android = work / 'android'
            android.mkdir()
            (android / 'rect.h').write_text('''#pragma once
#include <stdint.h>
typedef struct ARect { int32_t left, top, right, bottom; } ARect;
''')
            (android / 'native_window.h').write_text('''#pragma once
typedef struct ANativeWindow ANativeWindow;
''')
            (android / 'hardware_buffer.h').write_text('''#pragma once
#include <stdint.h>
#include "rect.h"
typedef struct AHardwareBuffer AHardwareBuffer;
typedef struct { uint32_t width,height,layers,format; uint64_t usage;
    uint32_t stride,rfu0; uint64_t rfu1; } AHardwareBuffer_Desc;
#define AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM 1
#define AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM 0x2b
#define AHARDWAREBUFFER_USAGE_CPU_READ_RARELY 2ULL
#define AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY 32ULL
#define AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE 256ULL
#define AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT 512ULL
#define AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY 2048ULL
int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *, AHardwareBuffer **);
void AHardwareBuffer_describe(const AHardwareBuffer *, AHardwareBuffer_Desc *);
int AHardwareBuffer_lock(AHardwareBuffer *, uint64_t, int32_t, const ARect *, void **);
int AHardwareBuffer_unlock(AHardwareBuffer *, int32_t *);
void AHardwareBuffer_release(AHardwareBuffer *);
''')
            vulkan = work / 'vulkan'
            vulkan.mkdir()
            (vulkan / 'vulkan.h').write_text('''#pragma once
#include <stdint.h>
typedef void *VkInstance;
typedef void *VkPhysicalDevice;
typedef void *VkDevice;
typedef void *VkQueue;
typedef void *VkCommandBuffer;
typedef void *VkImage;
typedef void *VkImageView;
typedef void *VkFence;
#define VK_NULL_HANDLE ((void *)0)
typedef int VkFormat;
typedef void (*PFN_vkGetInstanceProcAddr)(void);
''')
            binary = work / 'test-presentation'
            subprocess.run(['cc', '-std=c11', '-O1', '-g', '-Wall', '-Wextra',
                            '-Wno-unused-parameter', '-Wno-unused-function',
                            '-ffunction-sections', '-fdata-sections', '-Wl,--gc-sections',
                            '-fsanitize=address,undefined', f'-I{work}',
                            f'-I{ROOT}/app/src/main/cpp/waylandcomp/prebuilt/include',
                            str(ROOT / 'tools/quest/test_presentation.c'), '-ldl', '-pthread',
                            '-o', str(binary)], check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('PASS: Quest backdrop', result.stdout)


if __name__ == '__main__':
    unittest.main()
