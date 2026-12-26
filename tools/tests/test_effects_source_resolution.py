"""Exercise the renderer's source selection and both presentation paths without a GPU."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[2]


def function(source, signature):
    start = source.rindex(signature)
    return source[start:source.index('\n}\n', start) + 3]


class EffectsSourceResolutionTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            raise unittest.SkipTest('A host C compiler is required')
        source = (REPO / 'app/src/main/cpp/waylandcomp/src/vk_present.c').read_text()
        header = (REPO / 'app/src/main/cpp/waylandcomp/src/vk_present.h').read_text()
        effects = (REPO / 'app/src/main/cpp/waylandcomp/src/effects_chain.c').read_text()
        functions = '\n'.join(function(source, signature) for signature in (
            'static int foreign_image(', 'static void release_external_client_image(', 'static void release_external_client_draws(',
            'static int map_draw(', 'static int draw_to_blit(',
            'static int draw_to_scene_blit(', 'static int find_opaque_cover(',
            'static int scene_fully_replaced(', 'static int upscale_after_generation(', 'static int effects_source_draw(',
            'static void effects_source_note(',
            'static void effects_overlay_draws(', 'static VkImage run_effects(',
            'static void shm_draws_in_general(', 'static void moved_add(', 'static void moved_submitted(',
            'static int render_impl(', 'static int pass_begin_impl(', 'static int pass_finish(', 'int vkp_pass_copy_generated(',
            'int vkp_pass_t2_size('))
        # The lines of effects_run that decide whether a chain runs. One that runs hands back its target, made at the
        # output size; without one the scene comes back at its input size.
        run = function(effects, 'static VkImage effects_run(')
        decision = run[run.index('    int cw = out_w > 0 ? out_w : scene_w'):run.index('    const int nfx = effect_count(s);') + 37]
        assert run.index('*res_w = scene_w; *res_h = scene_h;') < run.index(decision)
        chain = run[run.index('    if ((spatial || nfx) && objects_ensure() == 0'):]
        assert 'target_ensure(&g_t[0], cw, ch, FX_TARGET_USAGE, "chain") == 0' in chain
        assert chain.count('*res_w = cur->w; *res_h = cur->h;') == 1 and chain.count('*res_w') == 1
        functions += ('\n' + re.search(r'#define FX_MAX_DIM \d+', effects).group() +
                      '\nstatic int nis_falls_back(int w, int h, int ow, int oh) { return 0; }\n'
                      'static int chain_runs(int scene_w, int scene_h, int out_w, int out_h) {\n'
                      '    const struct fx_settings *s = &g_cur;\n' + decision + '    return spatial || nfx;\n}\n')
        functions = (re.search(r'static int spatial_mode\([^\n]+', effects).group() + '\n' +
                     re.search(r'static int cas_active\([^\n]+', effects).group() + '\n' +
                     function(effects, 'int vkp_effects_upscaling(') +
                     function(effects, 'int vkp_effects_sharpening(') +
                     function(effects, 'int vkp_effects_light_upscaler(') +
                     function(effects, 'int vkp_effects_framegen_order(') +
                     function(effects, 'int vkp_effects_postprocessing(') + functions)
        image = source[source.index('struct vkp_image {'):source.index('\n};', source.index('struct vkp_image {')) + 3]
        draw = header[header.index('struct vkp_draw {'):header.index('\n};', header.index('struct vkp_draw {')) + 3]
        hdr = header[header.index('struct vkp_hdr_frame {'):header.index('\n};', header.index('struct vkp_hdr_frame {')) + 3]
        sync = (REPO / 'app/src/main/cpp/waylandcomp/src/vk_external_image_sync.h').read_text()
        sync = re.sub(r'^#(include|ifndef|define|endif).*$', '', sync, flags=re.M)
        constants = sorted(set(re.findall(r'\bVK_[A-Z0-9_]+\b', functions + image + sync)) -
                           {'VK_FORMAT_R8G8B8A8_UNORM'})
        definitions = '\n'.join(f'#define {name} {0 if name in ("VK_SUCCESS", "VK_NULL_HANDLE") else i + 1}'
                                for i, name in enumerate(constants))
        code = TYPES + definitions + '\n' + sync + '\n' + image + '\n' + draw + '\n' + hdr + STUBS + functions + CASES
        cls.temp = tempfile.TemporaryDirectory(prefix='droiddeck-effects-resolution-')
        cls.addClassCleanup(cls.temp.cleanup)
        folder = Path(cls.temp.name)
        (folder / 'resolution.c').write_text(code)
        cls.binary = folder / 'resolution'
        build = subprocess.run([compiler, '-std=c11', '-Wall', '-Wextra',
                                '-Wno-unused-parameter', '-Wno-unused-function',
                                str(folder / 'resolution.c'), '-o', str(cls.binary)],
                               capture_output=True, text=True)
        if build.returncode:
            raise RuntimeError(build.stderr)

    def check_case(self, case):
        result = subprocess.run([str(self.binary), case], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stdout.strip(), 'PASS')

    def test_low_resolution_viewport_is_copied_at_native_buffer_size(self):
        self.check_case('helper')

    def test_a_source_within_a_pixel_of_the_buffer_is_still_upscaled(self):
        self.check_case('near-full')

    def test_ineligible_compositions_keep_the_logical_scene(self):
        self.check_case('rejections')

    def test_swapchain_path_uses_the_game_buffer_as_effects_input(self):
        self.check_case('render')

    def test_a_frame_the_effects_lose_does_not_keep_its_screen_image(self):
        self.check_case('lost-frame')

    def test_nothing_is_recorded_once_the_effects_wait_for_the_gpu_failed(self):
        self.check_case('begin-frame-quarantine')

    def test_offscreen_pass_uses_the_game_buffer_as_effects_input(self):
        self.check_case('pass')

    def test_hdr_and_non_upscaling_effects_keep_the_logical_scene(self):
        self.check_case('gates')

    def test_each_scaling_mode_selects_the_correct_input(self):
        self.check_case('modes')

    def test_fullscreen_source_occludes_unrelated_background_draws(self):
        self.check_case('occlusion')

    def test_foreground_overlays_keep_their_geometry_after_upscaling(self):
        self.check_case('overlay')

    def test_failed_intermediate_allocation_draws_all_original_layers(self):
        self.check_case('allocation')

    def test_effects_failure_maps_overlays_to_the_returned_image_size(self):
        self.check_case('effect-failure')

    def test_offscreen_pass_acquires_foreground_sources_and_restores_result_layout(self):
        self.check_case('overlay-barriers')

    def test_postprocessing_keeps_foreground_inside_the_effect_chain(self):
        self.check_case('postprocessing')

    def test_frame_generation_keeps_upscaling_and_sharpening_at_panel_size(self):
        self.check_case('framegen-sharpening')

    def test_frame_generation_runs_spatial_post_upscale(self):
        self.check_case('framegen-upscale')

    def test_tier2_is_sized_as_tier1_generates_when_the_engine_refuses_it(self):
        result = subprocess.run([str(self.binary), 'tier2-size'], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertRegex(result.stdout, r'^\d+ compared, 0 unequal, \d+ left to the upscale after generation\nPASS$')

    def test_display_layer_interpolates_before_the_spatial_upscale(self):
        self.check_case('framegen-layer-upscale')

    def test_explicit_scaler_order_moves_spatial_upscaler_before_or_after_framegen(self):
        self.check_case('framegen-order')


TYPES = r'''
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
typedef int VkImage, VkDeviceMemory, VkFormat, VkCommandBuffer, VkResult, VkFilter, VkBuffer;
typedef int VkImageLayout, VkPipelineStageFlags, VkImageUsageFlags;
typedef uint64_t VkDeviceSize;
typedef struct { unsigned width, height; } VkExtent2D;
typedef struct { int x, y, z; } VkOffset3D;
typedef struct { unsigned aspectMask, mipLevel, baseArrayLayer, layerCount; } VkImageSubresourceLayers;
typedef struct { unsigned aspectMask, baseMipLevel, levelCount, baseArrayLayer, layerCount; } VkImageSubresourceRange;
typedef struct {
    VkImageSubresourceLayers srcSubresource;
    VkOffset3D srcOffsets[2];
    VkImageSubresourceLayers dstSubresource;
    VkOffset3D dstOffsets[2];
} VkImageBlit;
typedef struct {
    VkDeviceSize bufferOffset;
    unsigned bufferRowLength, bufferImageHeight;
    VkImageSubresourceLayers imageSubresource;
    VkOffset3D imageOffset;
    struct { unsigned width, height, depth; } imageExtent;
} VkBufferImageCopy;
typedef struct { int sType, flags; } VkCommandBufferBeginInfo;
typedef struct {
    int sType, oldLayout, newLayout, srcQueueFamilyIndex, dstQueueFamilyIndex;
    VkImage image;
    VkImageSubresourceRange subresourceRange;
    unsigned srcAccessMask, dstAccessMask;
} VkImageMemoryBarrier;
typedef struct { int sType; unsigned srcAccessMask, dstAccessMask; } VkMemoryBarrier;
typedef union { float float32[4]; } VkClearColorValue;
typedef struct {
    int sType;
    unsigned waitSemaphoreCount, commandBufferCount, signalSemaphoreCount;
    const int *pWaitSemaphores, *pWaitDstStageMask, *pCommandBuffers, *pSignalSemaphores;
} VkSubmitInfo;
typedef struct {
    int sType;
    unsigned waitSemaphoreCount, swapchainCount;
    const int *pWaitSemaphores, *pSwapchains;
    const unsigned *pImageIndices;
} VkPresentInfoKHR;
#define SCENE_FMT 100
#define HDR_FMT 101
#define FG_HDR_FMT 102
#define VK_FORMAT_R8G8B8A8_UNORM SCENE_FMT
#define VKP_FX_FG_ORDER_AUTO 0
#define VKP_FX_FG_ORDER_BEFORE 1
#define VKP_FX_FG_ORDER_AFTER 2
#define VKP_FG_MAX_GENERATIONS 3
#define HDRC_OUT_PQ 1
#define HDRC_OUT_SDR 2
#define droiddeck_log(...) ((void)0)
#define LOGE(...) ((void)0)
struct droiddeck_color { uint32_t identity; };
enum vkp_image_source {
    VKP_IMAGE_SOURCE_NONE = 0,
    VKP_IMAGE_SOURCE_DMABUF,
    VKP_IMAGE_SOURCE_AHB_WLEGL,
    VKP_IMAGE_SOURCE_AHB_SOURCE,
    VKP_IMAGE_SOURCE_AHB_TARGET,
    VKP_IMAGE_SOURCE_SHM
};
typedef struct AHardwareBuffer AHardwareBuffer;
'''


STUBS = r'''
static void zfg_discard_history_update(void) {}
static void zfg_commit_history_update(void) {}
static void stage_linear_dmabufs(VkCommandBuffer cmd, const struct vkp_draw *draws, int count) { (void)cmd; (void)draws; (void)count; }
static int vkp_linear_dmabuf_foreign_image(int dmabuf, int staged) { return dmabuf && !staged; }
static void quarantine_pending_work(VkResult result, const char *where) { (void)result; (void)where; }
static int noop(int handle, ...) { return VK_SUCCESS; }
static VkImageMemoryBarrier recorded_barriers[64];
static int barrier_count;
static int note_barriers(int cmd, int src_stage, int dst_stage, int flags,
                          unsigned memory_count, const VkMemoryBarrier *memory,
                          unsigned buffer_count, const void *buffers,
                          unsigned image_count, const VkImageMemoryBarrier *images) {
    for (unsigned i = 0; i < image_count; i++) {
        assert(barrier_count < 64);
        recorded_barriers[barrier_count++] = images[i];
    }
    return VK_SUCCESS;
}
static struct {
    int (*ResetCommandBuffer)(int, ...), (*BeginCommandBuffer)(int, ...);
    int (*CmdPipelineBarrier)(int, int, int, int, unsigned, const VkMemoryBarrier *,
                              unsigned, const void *, unsigned, const VkImageMemoryBarrier *);
    int (*CmdClearColorImage)(int, ...);
    int (*EndCommandBuffer)(int, ...), (*ResetFences)(int, ...);
    int (*QueueSubmit)(int, ...), (*QueuePresentKHR)(int, ...);
} g_vk = {noop, noop, note_barriers, noop, noop, noop, noop, noop};
static int g_dev_state = 1, g_window = 1, g_swapchain, g_swap_extra;
static int g_colorspace_ext, g_swap_hdr_unavailable, g_swap_is_hdr, g_swap_hdr_want;
static enum { PLAIN_NONE, PLAIN_BLACK, PLAIN_BACKDROP } g_plain_frame;
static int g_first_frame_done, g_base_black, g_fifo_backdrop, g_fifo_fault;
#define VKP_FIFO_DECLINED 1
static int fifo_available;
static int vkp_fifo_available(void) { return fifo_available; }
static int64_t g_backdrop_retry_ns;
static int64_t g_surface_checked_ns;
static int g_qfam, g_queue, g_dev, g_fence, g_swap_fmt = SCENE_FMT;
static int g_cmds[4], g_acqs[4], g_rnds[4] = {11, 12, 13, 14}, g_rnd_count = 4, images[1] = {2}, *g_images = images;
static uint32_t g_swap_md_identity;
static VkExtent2D g_extent = {1920, 1080};
static struct { float kx, ky, off_x, off_y; int rx, ry, rw, rh; } g_map;
static struct { VkImage img; int w, h; } g_scene;
struct vkp_img_slot { VkImage img; int w, h; };
static struct vkp_img_slot g_hdrscene, g_fgscene;
static struct { int active, rw, rh, ow, oh, post_upscale, ngen, from_queue, queueable, direct_gens; VkImage result; VkImage gens[VKP_FG_MAX_GENERATIONS]; VkImage direct_dst[VKP_FG_MAX_GENERATIONS]; } g_pass;
#define VKP_FX_QUEUED_SLOT (VKP_FG_MAX_GENERATIONS + 1)
static struct queued_upscale { int w, h, ow, oh; } g_queued_upscale;
static struct { int64_t present_ns, present_max_ns; unsigned presents; } g_perf;
static int effects_active = 1, framegen, cardboard;
struct fx_settings { int scaling, cas_on, cas_pct, fg_order, crt; };
static struct fx_settings g_cur = {4, 0, 0, 0, 0};
static int copy_count, effects_count, screen_count, hdr_count, fail_scene, fail_effects, postprocessing;
static int copied_w, copied_h, target_w, target_h;
static int effects_w, effects_h, output_w, output_h, logical_w, logical_h;
static VkImageBlit copied;
static struct vkp_draw recorded_draws[16];
static VkImageBlit recorded_blits[16];
static VkImage recorded_targets[16];
static int recorded_after_effects[16], recorded_barrier_marks[16];
static void vkp_apply_window_request(void) {}
static void sc_layer_hide_base(void) {}
static void sc_layer_share_npu(void) {}
static void check_surface_changed(int defer) {}
static int dev_init(void) { return 0; }
static int vkp_framegen_extra_images(void) { return 0; }
static int swapchains_destroyed, lose_frame;
static const struct vkp_draw *g_effects_draws;
static int g_effects_draw_count;
static struct vkp_image *g_moved;
static const struct vkp_draw *effects_got_draws;
static int effects_got_count;
static void destroy_swapchain(void) { swapchains_destroyed++; }
static int acquire_image(int k, int wait, uint32_t *image, VkResult *result, int poll_only) {
    assert(!poll_only || fifo_available);
    *image = 0; *result = VK_SUCCESS; return 0;
}
static void update_map(int w, int h) {
    g_map.kx = (float)g_extent.width / w; g_map.ky = (float)g_extent.height / h;
    g_map.rw = g_extent.width; g_map.rh = g_extent.height;
}
static int vkp_update_map(int w, int h) { update_map(w, h); return 0; }
static void send_hdr_metadata(const struct droiddeck_color *color) {}
static int vkp_effects_active(void) { return effects_active; }
static int vkp_effects_sync(void) { return 0; }
static int effect_count(const void *settings) { return postprocessing; }
static int vkp_framegen_active(void) { return framegen; }
static int npu;
static int vkp_framegen_lsfg_npu(void) { return npu; }
static VkImage vkp_framegen_queued_image(int w, int h, VkFormat fmt) { return VK_NULL_HANDLE; }
static int send_queued_pass(int cmd, int gpu_wait) { return 0; }
static int pass_fail(VkCommandBuffer cmd, int from_queue) { return -1; }
static int vkp_cardboard_active(void) { return cardboard; }
static void vkp_cardboard_begin_frame(void) {}
static int vkp_framegen_format_ok(VkFormat format) { return 0; }
static int ensure_img(struct vkp_img_slot *slot, int w, int h, int format, int usage, const char *name) {
    slot->img = 3; slot->w = w; slot->h = h; return 0;
}
static void vk_format_short(int format, char *out, size_t size) { *out = 0; }
static int ensure_scene_image(int w, int h) {
    if (fail_scene) return -1;
    g_scene.img = 1; g_scene.w = w; g_scene.h = h; return 0;
}
static VkFilter vkp_effects_blit_filter(void) { return 0; }
static void blendp_begin_frame(void) {}
static int begin_frame_quarantines;
static void vkp_effects_begin_frame(void) { if (begin_frame_quarantines) g_dev_state = -3; }
static int record_bars_clear(int cmd, int target, const VkImageBlit *blit) { return 1; }
static int compose_hdr(int cmd, const struct vkp_draw *draws, int n, const struct vkp_hdr_frame *hdr,
                       int w, int h, int target, int format, int output) {
    hdr_count++; return 0;
}
static void record_draw(int cmd, const struct vkp_draw *draw, const VkImageBlit *blit, int target,
                        int format, int w, int h, int filter) {
    assert(copy_count < 16);
    recorded_draws[copy_count] = *draw; recorded_blits[copy_count] = *blit;
    recorded_targets[copy_count] = target; recorded_after_effects[copy_count] = effects_count > 0;
    recorded_barrier_marks[copy_count] = barrier_count;
    copy_count++; copied = *blit;
    copied_w = draw->dw; copied_h = draw->dh; target_w = w; target_h = h;
}
static void vkp_effects_set_formats(int input, int output, int scene_is_pq) {}
static int chain_rule;
static int chain_runs(int scene_w, int scene_h, int out_w, int out_h);
static VkImage vkp_effects_run(int cmd, int source, int w, int h, int ow, int oh, int *rw, int *rh) {
    effects_count++; effects_w = w; effects_h = h; output_w = ow; output_h = oh;
    if (!hdr_count) assert(g_scene.w == w && g_scene.h == h);
    effects_got_draws = g_effects_draws; effects_got_count = g_effects_draw_count;
    if (lose_frame) return VK_NULL_HANDLE;
    if (fail_effects || (chain_rule && !chain_runs(w, h, ow, oh))) { *rw = w; *rh = h; return source; }
    *rw = ow; *rh = oh; return 4;
}
static int vkp_effects_prepare_generated(int in_w, int in_h, int out_w, int out_h) {
    (void)in_w; (void)in_h; (void)out_w; (void)out_h;
    return g_cur.scaling >= 3 && g_cur.scaling <= 8 && g_cur.scaling != 6 && !postprocessing;
}
static VkImage vkp_effects_run_before_generated(int cmd, int source, int w, int h, int *rw, int *rh) {
    return vkp_effects_run(cmd, source, w, h, w, h, rw, rh);
}
static int generations, post_count, fg_w, fg_h;
static int post_sources[4], screen_widths[4], screen_heights[4], screen_images[4];
static int vkp_framegen_run(int cmd, int result, int depth, int w, int h, int format, int *generated) {
    fg_w = w; fg_h = h;
    for (int i = 0; i < generations; i++) generated[i] = 20 + i;
    return generations;
}
static void vkp_effects_release_generated_sources(void) {}
static void vkp_framegen_set_layer_timing(int layer) {}
static int g_wait_sem, blit_count, blit_src_w[4], blit_src_h[4], blit_dst_w[4], blit_dst_h[4];
static VkImage blit_src_images[4], blit_dst_images[4];
static VkImageLayout blit_layouts[4];
static int take_wait_fd(int fd) { return fd < 0 ? 0 : fd; }
static void blit_to_layer(int cmd, VkImage src, VkImageLayout layout, struct vkp_image *dst,
                          const VkImageBlit *blit, VkFilter filter) {
    assert(blit_count < 4);
    blit_src_images[blit_count] = src; blit_dst_images[blit_count] = dst->image;
    blit_layouts[blit_count] = layout;
    blit_src_w[blit_count] = blit->srcOffsets[1].x; blit_src_h[blit_count] = blit->srcOffsets[1].y;
    blit_dst_w[blit_count] = blit->dstOffsets[1].x; blit_dst_h[blit_count] = blit->dstOffsets[1].y;
    blit_count++;
}
static void vkp_framegen_completed(void) {}
static void vkp_framegen_timing_submitted(void) {}
static void vkp_framegen_timing_completed(void) {}
static void vkp_framegen_timing_aborted(void) {}
static VkImage vkp_effects_run_generated(int cmd, int source, int w, int h, int ow, int oh,
                                         int slot, int *rw, int *rh) {
    assert(slot == post_count && slot < 4);
    assert(w == fg_w && h == fg_h);
    post_sources[post_count++] = source;
    *rw = fail_effects ? w : ow; *rh = fail_effects ? h : oh;
    return fail_effects ? source : 40 + slot;
}
static void record_screen_blit(int cmd, int result, int w, int h, int sw, int sh, int image, int filter, int cb) {
    assert(screen_count < 4);
    screen_widths[screen_count] = w; screen_heights[screen_count] = h;
    screen_images[screen_count] = result;
    screen_count++; logical_w = sw; logical_h = sh;
}
static void device_lost(const char *reason) {}
static int64_t perf_now(void) { return 0; }
static void perf_add(int64_t *sum, int64_t *max, unsigned *count, int64_t duration) {}
static VkResult timed_wait(int fence, uint64_t timeout) { return VK_SUCCESS; }
static void vkp_framegen_presented(int frames) {}
static const char *vk_result_name(int result) { return "success"; }
static void droiddeck_on_first_frame(void) {}
static void vkp_pass_abort(void) { g_pass.active = 0; }
'''


CASES = r'''
static struct vkp_image image = {.image = 10, .w = 1280, .h = 720, .sampled = 1};
static struct vkp_draw fullscreen(void) {
    return (struct vkp_draw){.img = &image, .sw = image.w, .sh = image.h, .dw = 1920, .dh = 1080};
}
static void reset(void) {
    copy_count = effects_count = screen_count = hdr_count = barrier_count = 0;
    effects_active = 1; g_cur = (struct fx_settings){4};
    framegen = cardboard = fail_scene = fail_effects = postprocessing = g_plain_frame = chain_rule = 0;
    g_pass.active = 0; g_extent = (VkExtent2D){1920, 1080};
    generations = post_count = fg_w = fg_h = 0;
    image.w = 1280; image.h = 720;
}
static void check_helper(void) {
    struct vkp_draw original = fullscreen(), before = original, selected;
    struct vkp_image image_before = image;
    assert(effects_source_draw(1920, 1080, &original, 1, &selected));
    assert(memcmp(&original, &before, sizeof(original)) == 0);
    assert(memcmp(&image, &image_before, sizeof(image)) == 0);
    assert(selected.img == original.img && selected.sw == 1280 && selected.sh == 720);
    assert(selected.dw == 1280 && selected.dh == 720);
    VkImageBlit blit;
    assert(draw_to_scene_blit(&selected, 1280, 720, &blit));
    assert(blit.srcOffsets[0].x == 0 && blit.srcOffsets[0].y == 0);
    assert(blit.dstOffsets[0].x == 0 && blit.dstOffsets[0].y == 0);
    assert(blit.srcOffsets[1].x == 1280 && blit.srcOffsets[1].y == 720);
    assert(blit.dstOffsets[1].x == 1280 && blit.dstOffsets[1].y == 720);
    image.w = 1920; image.h = 720;
    original = fullscreen();
    assert(effects_source_draw(1920, 1080, &original, 1, &selected));
    assert(selected.dw == 1920 && selected.dh == 720);
}
static void rejected(struct vkp_draw draw, int n) {
    struct vkp_draw selected = {0}, before = selected;
    assert(!effects_source_draw(1920, 1080, &draw, n, &selected));
    assert(memcmp(&selected, &before, sizeof(selected)) == 0);
}
static void check_rejections(void) {
    struct vkp_draw draw = fullscreen(), unused;
    assert(!effects_source_draw(1920, 1080, NULL, 1, &unused));
    rejected(draw, 0); rejected(draw, -1);
    draw.img = NULL; rejected(draw, 1);
    draw = fullscreen(); draw.blend = 1; rejected(draw, 1);
    draw = fullscreen(); draw.dx = 1; rejected(draw, 1);
    draw = fullscreen(); draw.dy = -1; rejected(draw, 1);
    draw = fullscreen(); draw.dw--; rejected(draw, 1);
    draw = fullscreen(); draw.dh++; rejected(draw, 1);
    draw = fullscreen(); draw.sx = 1; rejected(draw, 1);
    draw = fullscreen(); draw.sy = 0.5f; rejected(draw, 1);
    draw = fullscreen(); draw.sw--; rejected(draw, 1);
    draw = fullscreen(); draw.sh--; rejected(draw, 1);
    const int sizes[][2] = {{1920, 1080}, {1921, 720}, {1280, 1081}, {0, 720}, {1280, 0}, {-1, 720}};
    for (unsigned i = 0; i < sizeof(sizes) / sizeof(sizes[0]); i++) {
        image.w = sizes[i][0]; image.h = sizes[i][1]; rejected(fullscreen(), 1);
    }
    reset();
    struct vkp_image native = {.image = 13, .w = 1920, .h = 1080};
    struct vkp_draw layers[] = {fullscreen(), fullscreen()};
    layers[1].img = &native; layers[1].sw = 1920; layers[1].sh = 1080;
    assert(!effects_source_draw(1920, 1080, layers, 2, &unused));
    layers[1] = fullscreen(); layers[1].sx = 1; layers[1].sw--;
    assert(!effects_source_draw(1920, 1080, layers, 2, &unused));
    struct vkp_image pixel = {.image = 14, .w = 1, .h = 1};
    layers[0] = fullscreen(); layers[0].img = &pixel; layers[0].sw = 1; layers[0].sh = 1;
    layers[1] = fullscreen(); layers[1].dx = 240; layers[1].dw = 1440;
    assert(!effects_source_draw(1920, 1080, layers, 2, &unused));
    layers[1] = fullscreen(); layers[1].dx = 320; layers[1].dy = 180; layers[1].dw = 1280; layers[1].dh = 720;
    assert(!effects_source_draw(1920, 1080, layers, 2, &unused));
    layers[0] = fullscreen();
    layers[1] = fullscreen(); layers[1].dx = 10; layers[1].dy = 10; layers[1].dw = 24; layers[1].dh = 24;
    assert(effects_source_draw(1920, 1080, layers, 2, &unused) == 1);
}
static void check_near_full_source(void) {
    struct vkp_draw draw = fullscreen(), selected;
    draw.sw = 1279.5f;
    assert(effects_source_draw(1920, 1080, &draw, 1, &selected));
    assert(selected.dw == 1280 && selected.dh == 720 && selected.sw == 1279.5f);
    draw = fullscreen(); draw.sh = 720.5f;
    assert(effects_source_draw(1920, 1080, &draw, 1, &selected));
}
static void run_path(int offscreen, const struct vkp_draw *draw, int n, const struct vkp_hdr_frame *hdr) {
    struct vkp_draw before[4];
    assert(n > 0 && n <= 4);
    memcpy(before, draw, n * sizeof(*draw));
    int rw = 0, rh = 0;
    assert((offscreen ? pass_begin_impl(1920, 1080, draw, n, hdr, 0, &rw, &rh)
                      : render_impl(1920, 1080, draw, n, hdr, NULL, 0)) == 0);
    assert(memcmp(draw, before, n * sizeof(*draw)) == 0);
    if (offscreen) assert(rw == (fail_effects ? effects_w : (int)g_extent.width) &&
                          rh == (fail_effects ? effects_h : (int)g_extent.height));
}
static void check_lost_frame(void) {
    struct vkp_draw draw = fullscreen();
    lose_frame = 1;
    swapchains_destroyed = 0;
    assert(render_impl(1920, 1080, &draw, 1, NULL, NULL, 0) == -1);
    assert(swapchains_destroyed == 1 && !g_fifo_fault && screen_count == 0);
    /* A split frame gives back the images of this frame, and knows of none once the effects are recorded. */
    assert(effects_got_draws == &draw && effects_got_count == 1 && !g_effects_draws && !g_effects_draw_count);
    fifo_available = 1;
    assert(render_impl(1920, 1080, &draw, 1, NULL, NULL, 1) == -1);
    assert(swapchains_destroyed == 1 && g_fifo_fault);
    int rw, rh;
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 0, &rw, &rh) == -1 && swapchains_destroyed == 1);
}
static void check_begin_frame_quarantine(void) {
    struct vkp_draw draw = fullscreen();
    int rw, rh;
    begin_frame_quarantines = 1;
    assert(render_impl(1920, 1080, &draw, 1, NULL, NULL, 0) == -1);
    assert(g_dev_state == -3 && !effects_count && !copy_count && !screen_count);
    g_dev_state = 1;
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 0, &rw, &rh) == -1);
    assert(g_dev_state == -3 && !effects_count && !copy_count);
}
static void check_input(int w, int h) {
    assert(effects_count == 1 && effects_w == w && effects_h == h);
    assert(output_w == (int)g_extent.width && output_h == (int)g_extent.height);
}
static void check_path(int offscreen) {
    struct vkp_draw draw = fullscreen();
    run_path(offscreen, &draw, 1, NULL);
    check_input(1280, 720);
    assert(copy_count == 1 && copied_w == 1280 && copied_h == 720);
    assert(target_w == 1280 && target_h == 720);
    assert(copied.srcOffsets[1].x == copied.dstOffsets[1].x);
    assert(copied.srcOffsets[1].y == copied.dstOffsets[1].y);
    if (!offscreen) assert(screen_count == 1 && logical_w == 1920 && logical_h == 1080);
    reset(); image.w = 1920; image.h = 1080; draw = fullscreen();
    run_path(offscreen, &draw, 1, NULL); check_input(1920, 1080);
    reset(); g_extent = (VkExtent2D){2560, 1440}; draw = fullscreen();
    run_path(offscreen, &draw, 1, NULL); check_input(1280, 720);
    reset(); draw = fullscreen(); draw.dw = 1280; draw.dh = 720;
    int rw, rh;
    assert((offscreen ? pass_begin_impl(1280, 720, &draw, 1, NULL, 0, &rw, &rh)
                      : render_impl(1280, 720, &draw, 1, NULL, NULL, 0)) == 0);
    check_input(1280, 720);
}
static void check_gates(void) {
    for (int offscreen = 0; offscreen < 2; offscreen++) {
        reset(); g_cur.scaling = 0;
        struct vkp_draw draw = fullscreen();
        run_path(offscreen, &draw, 1, NULL); check_input(1920, 1080);
        assert(target_w == 1920 && target_h == 1080);
        reset();
        struct vkp_hdr_frame hdr = {0};
        run_path(offscreen, &draw, 1, &hdr); check_input(1920, 1080);
        assert(hdr_count == 1 && copy_count == 0);
        reset();
        struct vkp_draw desktop[] = {fullscreen(), fullscreen()};
        desktop[0].dw = 960;
        desktop[1].dx = 40; desktop[1].dy = 30; desktop[1].dw = 640; desktop[1].dh = 480;
        run_path(offscreen, desktop, 2, NULL); check_input(1920, 1080);
        reset(); draw = fullscreen(); draw.blend = 1;
        run_path(offscreen, &draw, 1, NULL); check_input(1920, 1080);
    }
    reset(); effects_active = 0; framegen = 1;
    struct vkp_draw draw = fullscreen();
    run_path(0, &draw, 1, NULL);
    assert(effects_count == 0 && target_w == 1920 && target_h == 1080);
    reset(); fail_scene = 1;
    run_path(0, &draw, 1, NULL);
    assert(effects_count == 0 && copied.dstOffsets[1].x == 1920 && copied.dstOffsets[1].y == 1080);
}
static void check_modes(void) {
    for (int mode = 0; mode <= 8; mode++) {
        for (int offscreen = 0; offscreen < 2; offscreen++) {
            reset(); g_cur.scaling = mode;
            int upscale = mode == 3 || mode == 4 || mode == 5 || mode == 7 || mode == 8;
            assert(vkp_effects_upscaling() == upscale);
            struct vkp_draw draw = fullscreen();
            run_path(offscreen, &draw, 1, NULL);
            check_input(upscale ? 1280 : 1920, upscale ? 720 : 1080);
        }
    }
}
static struct vkp_image background = {.image = 11, .w = 320, .h = 240, .sampled = 1};
static struct vkp_image cursor = {.image = 12, .w = 24, .h = 24, .dmabuf = 1, .sampled = 1};
static struct vkp_draw background_draw(void) {
    return (struct vkp_draw){.img = &background, .sw = 320, .sh = 240,
                            .dx = 40, .dy = 30, .dw = 640, .dh = 480, .blend = 1};
}
static struct vkp_draw cursor_draw(void) {
    return (struct vkp_draw){.img = &cursor, .sw = 24, .sh = 24,
                            .dx = 480, .dy = 270, .dw = 24, .dh = 24, .blend = 1};
}
static void check_occlusion(void) {
    struct vkp_draw layers[] = {background_draw(), fullscreen()}, selected;
    struct vkp_draw before[2];
    memcpy(before, layers, sizeof(layers));
    assert(effects_source_draw(1920, 1080, layers, 2, &selected) == 2);
    assert(selected.img == &image && selected.dw == 1280 && selected.dh == 720);
    assert(memcmp(layers, before, sizeof(layers)) == 0);
    for (int offscreen = 0; offscreen < 2; offscreen++) {
        reset();
        run_path(offscreen, layers, 2, NULL); check_input(1280, 720);
        assert(copy_count == 1 && recorded_draws[0].img == &image);
        assert(recorded_draws[0].dw == 1280 && recorded_draws[0].dh == 720);
        assert(target_w == 1280 && target_h == 720);
        assert(copied.srcOffsets[1].x == 1280 && copied.dstOffsets[1].x == 1280);
        assert(copied.srcOffsets[1].y == 720 && copied.dstOffsets[1].y == 720);
        if (!offscreen) assert(logical_w == 1920 && logical_h == 1080);
        reset(); g_cur.scaling = 6;
        run_path(offscreen, layers, 2, NULL); check_input(1920, 1080);
        assert(copy_count == 2);
        reset();
        struct vkp_hdr_frame hdr = {0};
        run_path(offscreen, layers, 2, &hdr); check_input(1920, 1080);
        assert(hdr_count == 1 && copy_count == 0);
    }
}
static void check_overlay(void) {
    for (int offscreen = 0; offscreen < 2; offscreen++) {
        for (int larger_output = 0; larger_output <= 1; larger_output++) {
            reset();
            if (larger_output) g_extent = (VkExtent2D){2560, 1440};
            struct vkp_draw layers[] = {background_draw(), fullscreen(), cursor_draw()}, selected;
            assert(effects_source_draw(1920, 1080, layers, 3, &selected) == 2);
            run_path(offscreen, layers, 3, NULL); check_input(1280, 720);
            assert(copy_count == 2 && recorded_draws[0].img == &image);
            assert(!recorded_after_effects[0] && recorded_targets[0] == g_scene.img);
            assert(recorded_draws[1].img == &cursor && recorded_draws[1].blend);
            assert(recorded_after_effects[1] && recorded_targets[1] == 4);
            assert(recorded_blits[1].dstOffsets[0].x == (larger_output ? 640 : 480));
            assert(recorded_blits[1].dstOffsets[0].y == (larger_output ? 360 : 270));
            assert(recorded_blits[1].dstOffsets[1].x - recorded_blits[1].dstOffsets[0].x ==
                   (larger_output ? 32 : 24));
            assert(recorded_blits[1].dstOffsets[1].y - recorded_blits[1].dstOffsets[0].y ==
                   (larger_output ? 32 : 24));
        }
        for (int blend = 0; blend <= 1; blend++) {
            reset();
            struct vkp_draw layers[] = {background_draw(), fullscreen(), background_draw(), cursor_draw()};
            layers[2].blend = blend;
            layers[3].sx = 4; layers[3].sy = 2; layers[3].sw = 12; layers[3].sh = 18;
            run_path(offscreen, layers, 4, NULL); check_input(1280, 720);
            assert(copy_count == 3 && recorded_draws[0].img == &image);
            assert(recorded_draws[1].img == &background);
            assert(recorded_draws[1].blend == blend && recorded_after_effects[1]);
            assert(recorded_draws[2].img == &cursor && recorded_after_effects[2]);
            assert(recorded_blits[1].dstOffsets[0].x == 40);
            assert(recorded_blits[1].dstOffsets[0].y == 30);
            assert(recorded_blits[2].srcOffsets[0].x == 4 && recorded_blits[2].srcOffsets[0].y == 2);
            assert(recorded_blits[2].srcOffsets[1].x == 16 && recorded_blits[2].srcOffsets[1].y == 20);
            assert(recorded_targets[1] == 4 && recorded_targets[2] == 4);
            assert(target_w == 1920 && target_h == 1080);
        }
    }
}
static void check_effect_failure(void) {
    for (int offscreen = 0; offscreen < 2; offscreen++) {
        reset(); fail_effects = 1;
        struct vkp_draw layers[] = {background_draw(), fullscreen(), cursor_draw()};
        run_path(offscreen, layers, 3, NULL); check_input(1280, 720);
        assert(copy_count == 2 && recorded_targets[1] == g_scene.img && recorded_after_effects[1]);
        assert(target_w == 1280 && target_h == 720);
        assert(recorded_blits[1].dstOffsets[0].x == 320 && recorded_blits[1].dstOffsets[0].y == 180);
        assert(recorded_blits[1].dstOffsets[1].x == 336 && recorded_blits[1].dstOffsets[1].y == 196);
    }
}
static int find_barrier(VkImage image, int from, int to) {
    for (int i = 0; i < barrier_count; i++)
        if (recorded_barriers[i].image == image && recorded_barriers[i].oldLayout == from &&
            recorded_barriers[i].newLayout == to) return i;
    return -1;
}
static void check_overlay_barriers(void) {
    for (int offscreen = 0; offscreen < 2; offscreen++) {
        reset();
        struct vkp_draw layers[] = {background_draw(), fullscreen(), cursor_draw()};
        run_path(offscreen, layers, 3, NULL); check_input(1280, 720);
        int acquired = find_barrier(cursor.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        assert(acquired >= 0 && recorded_barriers[acquired].srcQueueFamilyIndex == VK_QUEUE_FAMILY_FOREIGN_EXT);
        int writable = find_barrier(4, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        int readable = find_barrier(4, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        assert(writable > acquired && readable > writable);
        int released = find_barrier(cursor.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
        assert(released > acquired && recorded_barriers[released].dstQueueFamilyIndex == VK_QUEUE_FAMILY_FOREIGN_EXT);
        int last_cursor_draw = -1;
        for (int i = 0; i < copy_count; i++) if (recorded_draws[i].img == &cursor) last_cursor_draw = i;
        assert(last_cursor_draw >= 0 && released >= recorded_barrier_marks[last_cursor_draw]);
    }
}
static void check_postprocessing(void) {
    for (int offscreen = 0; offscreen < 2; offscreen++) {
        reset(); postprocessing = 1;
        struct vkp_draw layers[] = {background_draw(), fullscreen(), cursor_draw()}, selected;
        assert(vkp_effects_postprocessing());
        assert(effects_source_draw(1920, 1080, layers, 2, &selected) == 2);
        assert(!effects_source_draw(1920, 1080, layers, 3, &selected));
        run_path(offscreen, layers, 3, NULL); check_input(1920, 1080);
        assert(copy_count == 3);
        for (int i = 0; i < copy_count; i++)
            assert(!recorded_after_effects[i] && recorded_targets[i] == g_scene.img);
    }
}
static void check_allocation(void) {
    fail_scene = 1;
    struct vkp_draw layers[] = {background_draw(), fullscreen()};
    run_path(0, layers, 2, NULL);
    assert(effects_count == 0 && copy_count == 2);
    assert(recorded_draws[0].img == &background && recorded_draws[1].img == &image);
    assert(recorded_draws[0].dw == 640 && recorded_draws[0].dh == 480);
    assert(recorded_draws[1].dw == 1920 && recorded_draws[1].dh == 1080);
    assert(recorded_blits[0].dstOffsets[0].x == 40 && recorded_blits[0].dstOffsets[0].y == 30);
    assert(recorded_blits[1].dstOffsets[1].x == 1920 && recorded_blits[1].dstOffsets[1].y == 1080);
    assert(target_w == 1920 && target_h == 1080);
}
static void check_framegen_output(int scaling, int cas, int grading, int panel, int post_upscale) {
    reset(); framegen = 1; postprocessing = grading;
    g_cur = (struct fx_settings){scaling, cas, cas ? 60 : 0};
    g_extent = (VkExtent2D){2880, 1620};
    struct vkp_draw draw = fullscreen();
    run_path(0, &draw, 1, NULL);
    assert(effects_count == 1);
    if (post_upscale) {
        assert(output_w == 1280 && output_h == 720);
        assert(screen_count == 1);
        assert(screen_widths[0] == 2880 && screen_heights[0] == 1620);
    } else {
        assert(output_w == (panel ? 2880 : 1920) && output_h == (panel ? 1620 : 1080));
    }
}
static void check_framegen_sharpening(void) {
    check_framegen_output(4, 0, 0, 1, 1);
    check_framegen_output(3, 0, 0, 1, 1);
    check_framegen_output(8, 0, 0, 1, 1);
    check_framegen_output(0, 1, 1, 1, 0);
    check_framegen_output(1, 1, 1, 1, 0);
    check_framegen_output(0, 0, 1, 0, 0);
    check_framegen_output(6, 0, 0, 0, 0);
    check_framegen_output(2, 0, 1, 0, 0);
}
static void check_framegen_upscale(void) {
    for (int count = 0; count <= VKP_FG_MAX_GENERATIONS; count++) {
        reset(); framegen = 1; generations = count;
        struct vkp_draw draw = fullscreen();
        run_path(0, &draw, 1, NULL);
        assert(fg_w == 1280 && fg_h == 720);
        assert(post_count == count + 1 && screen_count == count + 1);
        for (int k = 0; k < screen_count; k++) {
            assert(screen_widths[k] == 1920 && screen_heights[k] == 1080);
            assert(post_sources[k] == (k < count ? 20 + k : 4));
            assert(screen_images[k] == 40 + k);
        }
    }
    for (int mode = 0; mode <= 8; mode++) {
        reset(); framegen = 1; g_cur.scaling = mode;
        struct vkp_draw draw = fullscreen();
        run_path(0, &draw, 1, NULL);
        assert(post_count == (mode >= 3 && mode != 6));
    }
    reset(); framegen = 1; fail_effects = 1;
    struct vkp_draw draw = fullscreen();
    run_path(0, &draw, 1, NULL);
    assert(post_count == 1 && screen_widths[0] == 1280 && screen_heights[0] == 720);
    assert(screen_images[0] == 1);
    reset(); framegen = 1; postprocessing = 1;
    run_path(0, &draw, 1, NULL); assert(post_count == 0);
    reset(); framegen = 1; cardboard = 1;
    run_path(0, &draw, 1, NULL); assert(post_count == 0);
    reset(); framegen = 1;
    struct vkp_hdr_frame hdr = {0};
    run_path(0, &draw, 1, &hdr); assert(post_count == 0);
}
static void check_framegen_layer_upscale(void) {
    reset(); framegen = 1; generations = 2;
    struct vkp_draw draw = fullscreen();
    int rw = 0, rh = 0;
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 1, &rw, &rh) == 0);
    assert(effects_count == 1 && output_w == 1280 && output_h == 720);
    assert(fg_w == 1280 && fg_h == 720);
    assert(g_pass.post_upscale && g_pass.rw == 1280 && g_pass.rh == 720);
    assert(rw == 1920 && rh == 1080);
    struct vkp_image generated_dst[2] = {{.image = 50, .w = 1920, .h = 1080, .blit_dst = 1}, {.image = 51, .w = 1920, .h = 1080, .blit_dst = 1}};
    struct vkp_image real_dst = {.image = 52, .w = 1920, .h = 1080, .blit_dst = 1};
    struct vkp_image *generated_ptrs[2] = {&generated_dst[0], &generated_dst[1]};
    g_pass.gens[0] = 20; g_pass.gens[1] = 21; g_pass.result = 4; g_pass.ngen = 2;
    assert(vkp_pass_copy_generated(generated_ptrs, 2, &real_dst, -1) == 0);
    assert(post_count == 3 && blit_count == 3);
    assert(post_sources[0] == 20 && post_sources[1] == 21 && post_sources[2] == 4);
    for (int i = 0; i < 3; i++) {
        assert(blit_src_images[i] == 40 + i);
        assert(blit_dst_images[i] == 50 + i);
        assert(blit_layouts[i] == VK_IMAGE_LAYOUT_GENERAL);
    }
    for (int i = 0; i < 3; i++) {
        assert(blit_src_w[i] == 1920 && blit_src_h[i] == 1080);
        assert(blit_dst_w[i] == 1920 && blit_dst_h[i] == 1080);
    }
    reset(); framegen = 1; postprocessing = 1;
    draw = fullscreen();
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 1, &rw, &rh) == 0);
    assert(!g_pass.post_upscale && rw == g_pass.rw && rh == g_pass.rh);
    reset(); framegen = 1;
    draw = fullscreen();
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 0, &rw, &rh) == 0);
    assert(!g_pass.post_upscale);
    reset(); framegen = 1; npu = 1;
    draw = fullscreen();
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 1, &rw, &rh) == 0);
    assert(!g_pass.post_upscale && rw == g_pass.rw && rh == g_pass.rh);
    run_path(0, &draw, 1, NULL); assert(post_count == 0);
    reset(); framegen = 1; npu = 1; g_cur.scaling = 3;
    assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 1, &rw, &rh) == 0);
    assert(g_pass.post_upscale && g_pass.rw == 1280 && g_pass.rh == 720 && rw == 1920 && rh == 1080);
    g_pass.active = 0;
    run_path(0, &draw, 1, NULL); assert(post_count == 1);
    npu = 0;
}
static void check_framegen_order(void) {
    struct vkp_draw draw = fullscreen();
    int rw = 0, rh = 0;
    const int spatials[] = {3, 4, 5, 7, 8};

    /* Explicit BEFORE moves every spatial upscaler before frame generation on both GPU and NPU. */
    for (int use_npu = 0; use_npu <= 1; use_npu++) {
        for (int i = 0; i < 5; i++) {
            reset(); framegen = 1; npu = use_npu;
            g_cur = (struct fx_settings){spatials[i], 0, 0, VKP_FX_FG_ORDER_BEFORE};
            run_path(0, &draw, 1, NULL);
            assert(post_count == 0 && fg_w == 1920 && fg_h == 1080);
            reset(); framegen = 1; npu = use_npu;
            g_cur = (struct fx_settings){spatials[i], 0, 0, VKP_FX_FG_ORDER_BEFORE};
            assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 1, &rw, &rh) == 0);
            assert(!g_pass.post_upscale && fg_w == 1920 && fg_h == 1080 && rw == 1920 && rh == 1080);
        }
    }

    /* Explicit AFTER moves every spatial upscaler after frame generation on both GPU and NPU. */
    for (int use_npu = 0; use_npu <= 1; use_npu++) {
        for (int i = 0; i < 5; i++) {
            reset(); framegen = 1; npu = use_npu; generations = 2;
            g_cur = (struct fx_settings){spatials[i], 0, 0, VKP_FX_FG_ORDER_AFTER};
            run_path(0, &draw, 1, NULL);
            assert(post_count == 3 && fg_w == 1280 && fg_h == 720);
            reset(); framegen = 1; npu = use_npu; generations = 2;
            g_cur = (struct fx_settings){spatials[i], 0, 0, VKP_FX_FG_ORDER_AFTER};
            assert(pass_begin_impl(1920, 1080, &draw, 1, NULL, 1, &rw, &rh) == 0);
            assert(g_pass.post_upscale && fg_w == 1280 && fg_h == 720 && rw == 1920 && rh == 1080);
        }
    }

    /* Post-processing effects still keep the combined chain before framegen even with AFTER. */
    reset(); framegen = 1; npu = 1; postprocessing = 1;
    g_cur = (struct fx_settings){4, 0, 0, VKP_FX_FG_ORDER_AFTER};
    run_path(0, &draw, 1, NULL);
    assert(post_count == 0);
    npu = 0;
}
/* The bridge builds one chain. vkp_pass_t2_size names the size the Tier 2 check asks it for; when the engine refuses,
 * Tier 1 generates from the picture the effects run hands back. Two sizes for one frame rebuild the chain twice on
 * every frame and nothing is generated, so the two have to agree whatever the screen effects are. */
static void check_tier2_size(void) {
    static const int scenes[][2] = {{1920, 1080}, {1280, 720}, {960, 540}, {2560, 1440}, {1920, 1200}, {3840, 2160}};
    static const int buffers[][2] = {{0, 0}, {1280, 720}, {960, 540}, {2560, 1440}};
    int compared = 0, unequal = 0, not_asked = 0;
    for (int scaling = 0; scaling <= 8; scaling++)
    for (int cas = 0; cas <= 1; cas++)
    for (int grading = 0; grading <= 1; grading++)
    for (size_t sc = 0; sc < sizeof(scenes) / sizeof(scenes[0]); sc++)
    for (size_t b = 0; b < sizeof(buffers) / sizeof(buffers[0]); b++) {
        const int sw = scenes[sc][0], sh = scenes[sc][1];
        if (buffers[b][0] >= sw) continue;
        reset(); chain_rule = 1; framegen = 1; npu = 1; generations = 1;
        g_cur = (struct fx_settings){scaling, cas, cas ? 60 : 0};
        postprocessing = grading || cas;
        effects_active = scaling >= 3 || postprocessing;
        image.w = buffers[b][0] ? buffers[b][0] : sw; image.h = buffers[b][0] ? buffers[b][1] : sh;
        struct vkp_draw draw = {.img = &image, .sw = image.w, .sh = image.h, .dw = sw, .dh = sh};
        int t2_w = 0, t2_h = 0, rw = 0, rh = 0;
        const int asked = vkp_pass_t2_size(sw, sh, &draw, 1, &t2_w, &t2_h);
        assert(pass_begin_impl(sw, sh, &draw, 1, NULL, 1, &rw, &rh) == 0);
        assert(asked == !g_pass.post_upscale);
        g_pass.active = 0;
        if (!asked) { not_asked++; continue; }
        compared++;
        if (t2_w == fg_w && t2_h == fg_h) continue;
        unequal++;
        printf("scaling %d, CAS %d, another effect %d, a %dx%d scene drawn from %dx%d on a 1920x1080 screen: "
               "Tier 2 is asked at %dx%d, Tier 1 generates at %dx%d\n", scaling, cas, grading, sw, sh, image.w, image.h,
               t2_w, t2_h, fg_w, fg_h);
    }
    npu = 0;
    printf("%d compared, %d unequal, %d left to the upscale after generation\n", compared, unequal, not_asked);
    fflush(stdout);
    assert(compared > 300 && not_asked > 0 && !unequal);
}
int main(int argc, char **argv) {
    assert(argc == 2); reset();
    if (!strcmp(argv[1], "helper")) check_helper();
    else if (!strcmp(argv[1], "near-full")) check_near_full_source();
    else if (!strcmp(argv[1], "rejections")) check_rejections();
    else if (!strcmp(argv[1], "render")) check_path(0);
    else if (!strcmp(argv[1], "pass")) check_path(1);
    else if (!strcmp(argv[1], "gates")) check_gates();
    else if (!strcmp(argv[1], "modes")) check_modes();
    else if (!strcmp(argv[1], "occlusion")) check_occlusion();
    else if (!strcmp(argv[1], "overlay")) check_overlay();
    else if (!strcmp(argv[1], "allocation")) check_allocation();
    else if (!strcmp(argv[1], "effect-failure")) check_effect_failure();
    else if (!strcmp(argv[1], "overlay-barriers")) check_overlay_barriers();
    else if (!strcmp(argv[1], "postprocessing")) check_postprocessing();
    else if (!strcmp(argv[1], "framegen-sharpening")) check_framegen_sharpening();
    else if (!strcmp(argv[1], "framegen-upscale")) check_framegen_upscale();
    else if (!strcmp(argv[1], "framegen-layer-upscale")) check_framegen_layer_upscale();
    else if (!strcmp(argv[1], "framegen-order")) check_framegen_order();
    else if (!strcmp(argv[1], "tier2-size")) check_tier2_size();
    else if (!strcmp(argv[1], "lost-frame")) check_lost_frame();
    else if (!strcmp(argv[1], "begin-frame-quarantine")) check_begin_frame_quarantine();
    else assert(0);
    puts("PASS");
}
'''


if __name__ == '__main__':
    unittest.main()
