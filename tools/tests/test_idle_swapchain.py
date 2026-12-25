import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / 'app/src/main/cpp/waylandcomp/src/vk_present.c'

HARNESS = r'''
#include <assert.h>
#include <stdatomic.h>
#include <stdint.h>
static atomic_int g_display_rotated;
typedef struct { uint32_t width, height; } VkExtent2D;
typedef void ANativeWindow;
static int g_dev_state=1, g_fifo_fault, g_fifo_backdrop=1, g_swap_is_hdr=1;
static int g_swap_released, g_released_w=1080, g_released_h=1920;
static uint32_t g_nimg=5;
static int64_t g_surface_checked_ns, now_ns=1000000000LL;
static uintptr_t g_swapchain=2;
static int window_w=1080, window_h=1920, a_window;
static ANativeWindow *g_window=&a_window;
static VkExtent2D g_extent={1920, 1080};
static int framegen, covers, cover_fails, destroyed, idle_fails;
static int64_t perf_now(void) { return now_ns; }
static int ANativeWindow_getWidth(ANativeWindow *w) { (void)w; return window_w; }
static int ANativeWindow_getHeight(ANativeWindow *w) { (void)w; return window_h; }
static int vkp_quest_layer_presentation(void) { return 0; }
static int vkp_framegen_active(void) { return framegen; }
static int vkp_cardboard_active(void) { return 0; }
static int sc_layer_base_black(int w, int h) {
    assert(w==1920 && h==1080 && g_swapchain);
    if (cover_fails) return -1;
    ++covers; return 0;
}
static void destroy_swapchain(void) {
    if (idle_fails) { g_dev_state=-3; return; }
    ++destroyed; g_swapchain=0;
}
static void droiddeck_log(const char *tag, const char *fmt, uint32_t n, uint32_t w, uint32_t h) {
    (void)tag; (void)fmt; assert(n==5 && w==1920 && h==1080);
}
/* PRODUCTION_FUNCTIONS */
int main(void) {
    assert(!swapchain_still_released());
    framegen=1; assert(!vkp_release_idle_swapchain()); framegen=0;
    g_fifo_fault=1; assert(!vkp_release_idle_swapchain()); g_fifo_fault=0;
    cover_fails=1; assert(!vkp_release_idle_swapchain() && !destroyed); cover_fails=0;

    assert(vkp_release_idle_swapchain() && covers==1 && destroyed==1);
    assert(g_swap_released && !g_fifo_backdrop && !g_swap_is_hdr);
    assert(!vkp_release_idle_swapchain() && destroyed==1);
    assert(swapchain_still_released());
    now_ns+=200000000LL; assert(swapchain_still_released());
    window_w=2000; assert(swapchain_still_released());
    now_ns+=200000000LL; assert(!swapchain_still_released() && !g_swap_released);

    g_swapchain=2; atomic_store(&g_display_rotated, 1);
    /* A turn that no new swapchain has read yet survives the release. */
    assert(vkp_release_idle_swapchain() && !swapchain_still_released() && !g_swap_released);

    g_swapchain=2; idle_fails=1;
    assert(!vkp_release_idle_swapchain() && !g_swap_released && g_dev_state==-3);
    return 0;
}
'''


def function(text, name):
    start = text.index(name + '(')
    while True:
        line = text.rindex('\n', 0, start) + 1
        brace = text.index('{', start)
        if not text[line].isspace() and ';' not in text[start:brace]:
            return text[line:text.index('\n}\n', brace) + 3]
        start = text.index(name + '(', start + 1)


class IdleSwapchainTest(unittest.TestCase):
    def test_idle_swapchain_goes_behind_the_cover_and_a_new_size_ends_the_release(self):
        cc = shutil.which(os.environ.get('CC', 'cc'))
        self.assertIsNotNone(cc, 'A C compiler is required')
        text = SOURCE.read_text()
        production = '\n'.join(function(text, n) for n in ('swapchain_still_released', 'vkp_release_idle_swapchain'))
        with tempfile.TemporaryDirectory(prefix='droiddeck-idle-swapchain-') as tmp:
            source = Path(tmp) / 'probe.c'
            binary = Path(tmp) / 'probe'
            source.write_text(HARNESS.replace('/* PRODUCTION_FUNCTIONS */', production))
            built = subprocess.run([cc, '-std=c11', '-Wall', '-Wextra', '-Werror', '-UNDEBUG', str(source), '-o', str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(built.returncode, 0, built.stdout + built.stderr)
            ran = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)

    def test_the_first_display_change_is_not_taken_for_a_turn(self):
        root = Path(__file__).resolve().parents[2]
        text = (root / 'app/src/main/java/com/droiddeck/launcher/SessionActivity.kt').read_text(encoding='utf-8')
        self.assertIn('for (shown in displayManager.displays) noteDisplayRotation(shown.displayId)\n'
                      '        displayManager.registerDisplayListener(', text)
        self.assertIn('override fun onDisplayAdded(displayId: Int) {\n            noteDisplayRotation(displayId)', text)
        self.assertIn('override fun onDisplayRemoved(displayId: Int) {\n            seenRotations.delete(displayId)', text)
        self.assertIn('if (before != -1) com.droiddeck.launcher.wayland.WaylandCompositor.nativeDisplayRotated()', text)


if __name__ == '__main__':
    unittest.main()
