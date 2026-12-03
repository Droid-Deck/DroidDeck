import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_output_refresh import ROOT, SOURCE, extract_function


WAYLAND = ROOT / 'app/src/main/cpp/waylandcomp/src'


class IndependentPresentationTest(unittest.TestCase):
    def compile_and_run(self, harness, include_vkp=False):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            source = folder / 'presentation.c'
            source.write_text(harness)
            binary = folder / 'presentation-test'
            includes = []
            if include_vkp:
                android = folder / 'android'
                android.mkdir()
                (android / 'native_window.h').write_text('typedef struct ANativeWindow ANativeWindow;\n')
                (android / 'hardware_buffer.h').write_text('typedef struct AHardwareBuffer AHardwareBuffer;\n')
                includes = ['-I', str(folder), '-I', str(WAYLAND)]
            subprocess.run([compiler, '-std=c11', '-Wall', '-Werror', *includes,
                            str(source), '-o', str(binary)], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)

    def test_target_copies_transfer_release_fences_and_present_only_after_success(self):
        source = (WAYLAND / 'sc_layer.c').read_text()
        functions = '\n'.join(extract_function(source, name) for name in
                              ('sc_target_present', 'sc_target_present_geometry'))
        harness = r'''
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>
#include "vk_present.h"

struct vkp_image { int width, height; };
struct droiddeck_color { int value; };
struct slot { struct vkp_image *img; AHardwareBuffer *ahb; };
struct layer { struct slot slots[2]; ANativeWindow *target_window; };
struct sc_target { struct layer layer; };
#define AHB_RGBA8 1
static struct vkp_image src = {800, 600}, dst = {800, 600};
static struct droiddeck_color color;
static struct sc_target target;
static const int geometry[8] = {0, 0, 800, 600, 10, 20, 700, 500};
static const int full_geometry[8] = {0, 0, 800, 600, 0, 0, 800, 600};
static int g_alloc_failed, slot_result = 1, release_fd, blit_result;
static int copies, presents, geometry_mode;
int vkp_image_width(const struct vkp_image *img) { return img->width; }
int vkp_image_height(const struct vkp_image *img) { return img->height; }
static int ANativeWindow_getWidth(ANativeWindow *window) { return 800; }
static int ANativeWindow_getHeight(ANativeWindow *window) { return 600; }
static void hide_layer(struct layer *l) { assert(0); }
static int ensure_sc(struct layer *l) { return 0; }
static void log_drop(struct layer *l) {}
static int take_free_slot(struct layer *l, int w, int h, int fmt, int *wait_fd) {
    assert(l == &target.layer && w == 800 && h == 600 && fmt == AHB_RGBA8);
    if (slot_result >= 0) *wait_fd = release_fd;
    return slot_result;
}
int vkp_blit_images(const struct vkp_blit *blits, int n) {
    assert(n == 1 && blits[0].src == &src && blits[0].dst == &dst);
    assert(blits[0].wait_fd == release_fd);
    if (release_fd >= 0) assert(close(release_fd) == 0);
    copies++;
    return blit_result;
}
static int present_slot(struct layer *l, int slot, const int geo[8],
                        const struct droiddeck_color *c, int translucent) {
    assert(l == &target.layer && slot == 1 && c == &color && translucent == 1);
    assert(!geometry_mode && !memcmp(geo, full_geometry, sizeof(full_geometry)));
    assert(copies == presents + 1);
    presents++;
    return 0;
}
static int target_buffer(struct sc_target *t, AHardwareBuffer *buffer, int acquire_fd,
                         int slot, void *token, const int geo[8], int translucent, int z,
                         const struct droiddeck_color *c) {
    assert(t == &target && buffer == target.layer.slots[1].ahb);
    assert(acquire_fd == -1 && slot == 1 && !token && translucent == 1 && z == 7 && c == &color);
    assert(geometry_mode && !memcmp(geo, geometry, sizeof(geometry)));
    assert(copies == presents + 1);
    presents++;
    return 1;
}
''' + functions + r'''
static int present(void) {
    if (geometry_mode)
        return sc_target_present_geometry(&target, &src, geometry, 1, 7, &color);
    return sc_target_present(&target, &src, 800, 600, &color, 1);
}
static void reset(void) { copies = presents = 0; }
static void with_fence(int failure) {
    int fds[2];
    assert(pipe(fds) == 0);
    release_fd = fds[0];
    blit_result = failure;
    reset();
    assert(present() == (failure ? -1 : 1));
    assert(copies == 1 && presents == (failure ? 0 : 1));
    errno = 0;
    assert(fcntl(release_fd, F_GETFD) == -1 && errno == EBADF);
    assert(close(fds[1]) == 0);
}
int main(void) {
    target.layer.slots[1].img = &dst;
    target.layer.slots[1].ahb = (AHardwareBuffer *)&dst;
    for (geometry_mode = 0; geometry_mode < 2; geometry_mode++) {
        with_fence(0);
        with_fence(-1);
        release_fd = -1;
        blit_result = 0;
        reset();
        assert(present() == 1 && copies == 1 && presents == 1);
        blit_result = -1;
        reset();
        assert(present() == -1 && copies == 1 && presents == 0);
        slot_result = -1;
        for (g_alloc_failed = 0; g_alloc_failed < 2; g_alloc_failed++) {
            reset();
            assert(present() == (g_alloc_failed ? -1 : 0));
            assert(copies == 0 && presents == 0);
        }
        g_alloc_failed = 0;
        slot_result = 1;
    }
}
'''
        self.compile_and_run(harness, include_vkp=True)

    def test_ahb_primary_does_not_require_or_attempt_vulkan_import(self):
        source = SOURCE.read_text()
        start = source.index('static struct surface *window_primary(')
        function = source[start:source.index('\nstatic void window_parts_destroy', start)]
        harness = r'''
#include <assert.h>
#include <stddef.h>
struct surface {
    struct surface *children, *next;
    int has_content, buf_w, buf_h, sub_x, sub_y, src_set, dst_set;
    int src[4], dst[2], img;
    void *dmabuf_buf;
};
#define wl_list_for_each(s, head, member) for (s = *(head); s; s = s->next)
static int imports;
static int ahb_swapchain_has_ahb(void *buffer) { return buffer != NULL; }
static void *surface_image(struct surface *s) { imports++; return s->img ? s : NULL; }
''' + function + r'''
int main(void) {
    int ahb;
    struct surface root = {.has_content = 1, .buf_w = 800, .buf_h = 600, .dmabuf_buf = &ahb};
    assert(window_primary(&root, 800, 600) == &root && imports == 0);
    struct surface child = root;
    root.children = &child;
    assert(window_primary(&root, 800, 600) == &child && imports == 0);
    child.sub_x = 1;
    assert(window_primary(&root, 800, 600) == &root && imports == 0);
    child.sub_x = 0; child.dmabuf_buf = NULL; child.img = 1;
    assert(window_primary(&root, 800, 600) == &child && imports == 1);
    child.img = 0; root.children = NULL; root.dmabuf_buf = NULL;
    assert(window_primary(&root, 800, 600) == NULL && imports == 2);
    root.has_content = 0; root.dmabuf_buf = &ahb;
    assert(window_primary(&root, 800, 600) == NULL && imports == 2);
}
'''
        self.compile_and_run(harness)

    def test_idle_and_independent_only_frames_do_not_arm_scene_retries(self):
        source = SOURCE.read_text()
        render = extract_function(source, 'render_scene')
        begin = render.index('    rendered |= render_independent_windows();')
        end = render.index('    free(dl.d);', begin)
        tail = render[begin:end]
        harness = r'''
#include <assert.h>
#include <stdint.h>
#include <stddef.h>
struct surface { int drawn; void *feedback; };
static struct surface *g_surfaces;
#define wl_list_for_each(s, head, member) for (s = *(head); s; s = NULL)
static void *g_display, *g_frame_timer;
static int g_scene_dirty, g_stat_frames, g_hud_new, timers, independent;
static struct { int undrawn; } g_pace;
static int render_independent_windows(void) { return independent; }
static int64_t presented_ns(int64_t t) { return t; }
static void hud_frame_shown(int64_t t) {}
static void feedback_present_all(void *feedback, int64_t t) {}
static int feedback_discard_all(void *feedback) { return 0; }
static void fire_all_frames(void) {}
static void pace_without_output(void) {}
static void *wl_display_get_event_loop(void *display) { return display; }
static int on_frame_timer(void *data) { return 0; }
static void *wl_event_loop_add_timer(void *loop, int (*func)(void *), void *data) { return &timers; }
static void wl_event_source_timer_update(void *timer, int ms) { timers++; }
static void finish(int scene_requested, int scene_ready, int rendered) {
    struct surface *s;
    int64_t t_scene = 0;
''' + tail + r'''
}
int main(void) {
    finish(0, 1, 0);
    finish(0, 0, 0);
    independent = 1;
    finish(0, 1, 0);
    assert(timers == 0);
    g_scene_dirty = 1;
    finish(1, 1, 0);
    assert(timers == 1);
    g_scene_dirty = 0;
    finish(1, 0, 0);
    assert(timers == 2);
    finish(1, 1, 1);
    assert(timers == 2);
}
'''
        self.compile_and_run(harness)
