import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

if __package__:
    from .test_vk_pending_completion import function
else:
    from test_vk_pending_completion import function


class FramegenStorageViewsTest(unittest.TestCase):
    """The LSFG engine keeps a descriptor set for each view it draws into, found again by the view's handle. Drivers give
    a new view the handle of a destroyed one, so the engine has to forget its views before the presenter destroys one."""

    def run_c(self, code):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory() as tmp:
            probe, binary = Path(tmp) / 'views.c', Path(tmp) / 'views'
            probe.write_text(code)
            subprocess.run([compiler, '-std=c11', '-Wall', '-Werror', str(probe), '-o', str(binary)], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)

    def source(self, name):
        root = Path(__file__).resolve().parents[2]
        return (root / 'app/src/main/cpp/waylandcomp/src' / name).read_text()

    def test_a_reused_handle_is_bound_to_the_new_image(self):
        present = self.source('vk_present.c')
        code = r'''
#include <assert.h>
#include <stddef.h>
#include <string.h>
typedef int VkImage, VkImageView, VkFormat, VkResult, VkDevice;
enum { VK_NULL_HANDLE, VK_SUCCESS = 0, VK_FORMAT_UNDEFINED = 0, SCENE_FMT = 37, VK_IMAGE_VIEW_TYPE_2D = 1,
       VK_IMAGE_ASPECT_COLOR_BIT = 1, VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO = 15 };
typedef struct { int sType, image, viewType, format; struct { int a, b, c, d, e; } subresourceRange; } VkImageViewCreateInfo;
struct vkp_image { int storage_ok, staged; VkImage image; VkFormat fmt; };
#define VKP_STORAGE_VIEWS_MAX 32
static struct { struct vkp_image *owner; VkImage image; VkImageView view; } g_storage_views[VKP_STORAGE_VIEWS_MAX];
static int g_dev = 1, g_dev_state = 1, busy, settles, forgets;
static int live[4];      /* the driver: the image behind each handle, the lowest free handle first */
static int bound[4];     /* the engine: the image its descriptor set for a handle draws into */
static VkResult create_view(VkDevice d, const VkImageViewCreateInfo *ci, const void *a, VkImageView *out) {
    for (int h = 1; h < 4; h++) if (!live[h]) { live[h] = ci->image; *out = h; return VK_SUCCESS; }
    return 1;
}
static void destroy_view(VkDevice d, VkImageView v, const void *a) {
    assert(live[v] && !busy && !bound[v]);
    live[v] = 0;
}
static struct {
    VkResult (*CreateImageView)(VkDevice, const VkImageViewCreateInfo *, const void *, VkImageView *);
    void (*DestroyImageView)(VkDevice, VkImageView, const void *);
} g_vk = {create_view, destroy_view};
static void vkp_queue_settle(void) { settles++; busy = 0; }
static void vkp_framegen_forget_views(void) { forgets++; memset(bound, 0, sizeof(bound)); }
static int draw(VkImageView v) { if (!bound[v]) bound[v] = live[v]; busy = 1; return bound[v]; }
'''
        for name in ('drop_storage_view', 'forget_storage_view', 'clear_storage_views', 'vkp_image_forget_storage_view',
                     'vkp_image_storage_view'):
            code += function(present, name) + '\n'
        code += r'''
int main(void) {
    struct vkp_image a = {1, 0, 101}, b = {1, 0, 102}, c = {1, 0, 103};
    const VkImageView va = vkp_image_storage_view(&a), vb = vkp_image_storage_view(&b);
    assert(va && vb && va != vb && vkp_image_storage_view(&a) == va);
    assert(draw(va) == 101 && draw(vb) == 102 && !forgets);

    vkp_image_forget_storage_view(&a);                       /* its display buffer is freed */
    assert(settles == 1 && forgets == 1);
    const VkImageView vc = vkp_image_storage_view(&c);
    assert(vc == va && draw(vc) == 103 && draw(vb) == 102);

    b.image = 104;                                           /* the same owner with another image */
    assert(draw(vkp_image_storage_view(&b)) == 104);

    busy = 0;
    clear_storage_views();
    for (int h = 1; h < 4; h++) assert(!live[h] && !bound[h]);
    const int before = forgets;
    clear_storage_views();
    vkp_image_forget_storage_view(&a);
    assert(forgets == before);                               /* nothing destroyed, nothing forgotten */
}
'''
        self.run_c(code)

    def test_only_a_running_lsfg_engine_is_told(self):
        code = r'''
#include <assert.h>
enum { VKP_FG_ENGINE_DDFG = 1, VKP_FG_ENGINE_LSFG, VKP_FG_ENGINE_ZEROFG };
static int g_engine_ok, g_engine_kind, told;
static void fge_forget_targets(void) { told++; }
'''
        code += function(self.source('framegen_bridge.c'), 'vkp_framegen_forget_views')
        code += r'''
int main(void) {
    g_engine_kind = VKP_FG_ENGINE_LSFG;
    vkp_framegen_forget_views();
    assert(!told);
    g_engine_ok = 1;
    vkp_framegen_forget_views();
    assert(told == 1);
    g_engine_kind = VKP_FG_ENGINE_ZEROFG;    /* it draws into no view of a display buffer, and would lose its history */
    vkp_framegen_forget_views();
    assert(told == 1);
}
'''
        self.run_c(code)


if __name__ == '__main__':
    unittest.main()
