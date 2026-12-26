#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define VK_PRESENT_H
const char *vkp_gpu_name(void) { return "cache test"; }
void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
static unsigned settles, barrier_calls;
static int fail_settle, completion_unknown;
void vkp_queue_settle(void) {
    settles++;
    if (fail_settle) completion_unknown = 1;
}
int vkp_completion_unknown(void) { return completion_unknown; }
static char npu_steps[16];
static int npu_ready, npu_submit = 0, npu_ok = 1, npu_asked, npu_releases;
static void npu_step(char step) {
    npu_steps[strlen(npu_steps)] = step;
}
#include "vk_loader.h"
struct vk_api g_vk;
int vkp_submit_recorded(VkCommandBuffer cmd) {
    (void)cmd;
    npu_step('S');
    return npu_submit;
}
static int can_split = 1;
int vkp_can_split_frame(void) { return can_split; }
#include "effects_chain.c"

static int npu_picks, npu_unused;
void npu_sr_unused(void) { npu_unused++; }
void npu_sr_picked(void) { npu_picks++; }
int npu_sr_ready(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp, int w, int h, struct npu_sr_frame *frame) {
    (void)dev; (void)mp;
    npu_asked++;
    *frame = (struct npu_sr_frame){(VkBuffer)(uintptr_t)90, 0, (VkDeviceSize)(w * h * 4), 4096 * 1024, (VkDeviceSize)(w * h * 16)};
    return npu_ready;
}
int npu_sr_execute(void) {
    npu_step('X');
    return npu_ok;
}
void npu_sr_release(VkDevice dev) {
    (void)dev;
    npu_releases++;
}

static unsigned views, sets, freed_views, freed_sets;
static VkImageView bound_view;
static VkImage target_image;
static unsigned target_events, target_forgot_at, target_destroyed_at;

static int chain_ends;
void blendp_forget_image(VkImage image) {
    if (chain_ends) return;
    assert(image == target_image && target_forgot_at == 0);
    target_forgot_at = ++target_events;
}

static void VKAPI_CALL destroy_image(VkDevice dev, VkImage image, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)alloc;
    assert(image == target_image && target_forgot_at > 0);
    target_destroyed_at = ++target_events;
}

static void check_blend_cache_target_lifetime(void) {
    target_image = (VkImage)(uintptr_t)50;
    struct fx_target target = {.img = target_image};
    g_vk.DestroyImage = destroy_image;
    target_destroy(&target);
    assert(target_forgot_at == 1 && target_destroyed_at == 2);
    assert(target.img == VK_NULL_HANDLE);
    target_destroy(&target);
    assert(target_events == 2);
}

static VkResult VKAPI_CALL create_view(VkDevice dev, const VkImageViewCreateInfo *info,
                                      const VkAllocationCallbacks *alloc, VkImageView *out) {
    (void)dev; (void)alloc;
    assert(info->image != VK_NULL_HANDLE);
    *out = (VkImageView)(uintptr_t)(100 + ++views);
    return VK_SUCCESS;
}
static VkResult VKAPI_CALL allocate_set(VkDevice dev, const VkDescriptorSetAllocateInfo *info,
                                       VkDescriptorSet *out) {
    (void)dev;
    assert(info->descriptorPool != VK_NULL_HANDLE && info->descriptorSetCount == 1);
    *out = (VkDescriptorSet)(uintptr_t)(200 + ++sets);
    return VK_SUCCESS;
}

static VkImageLayout restored_layout;
static VkPipelineStageFlags restored_stage;
static void VKAPI_CALL pipeline_barrier(VkCommandBuffer cmd, VkPipelineStageFlags src, VkPipelineStageFlags dst,
    VkDependencyFlags flags, uint32_t nm, const VkMemoryBarrier *m, uint32_t nb,
    const VkBufferMemoryBarrier *b, uint32_t ni, const VkImageMemoryBarrier *images) {
    barrier_calls++;
    for (uint32_t k = 0; k < ni; k++) {
        if (images[k].image == (VkImage)(uintptr_t)10 && images[k].newLayout == VK_IMAGE_LAYOUT_GENERAL) {
            restored_layout = images[k].oldLayout;
            restored_stage = src;
        }
    }
}
static void VKAPI_CALL begin_pass(VkCommandBuffer c, const VkRenderPassBeginInfo *i, VkSubpassContents s) {}
static void VKAPI_CALL viewport(VkCommandBuffer c, uint32_t f, uint32_t n, const VkViewport *v) {}
static void VKAPI_CALL scissor(VkCommandBuffer c, uint32_t f, uint32_t n, const VkRect2D *v) {}
static unsigned area_copies, search_copies, weight_passes;
static VkPipeline last_bound_pipeline;
static void VKAPI_CALL bind_pipeline(VkCommandBuffer c, VkPipelineBindPoint b, VkPipeline p) {
    last_bound_pipeline = p;
    if (p != g_pipe[P_SMAA_WEIGHTS]) return;
    weight_passes++;
    assert(area_copies == weight_passes && search_copies == weight_passes);
}
static void VKAPI_CALL bind_sets(VkCommandBuffer c, VkPipelineBindPoint b, VkPipelineLayout l, uint32_t f,
    uint32_t n, const VkDescriptorSet *s, uint32_t nd, const uint32_t *d) {}
static void VKAPI_CALL push(VkCommandBuffer c, VkPipelineLayout l, VkShaderStageFlags s, uint32_t o,
    uint32_t n, const void *v) {}
static void VKAPI_CALL draw(VkCommandBuffer c, uint32_t n, uint32_t i, uint32_t f, uint32_t fi) {}
static void VKAPI_CALL end_pass(VkCommandBuffer c) {}
static void VKAPI_CALL blit(VkCommandBuffer c, VkImage a, VkImageLayout al, VkImage b, VkImageLayout bl,
    uint32_t n, const VkImageBlit *r, VkFilter f) {}

static void VKAPI_CALL copy_table(VkCommandBuffer c, VkBuffer b, VkImage i, VkImageLayout l,
    uint32_t n, const VkBufferImageCopy *r) {
    assert(i == g_smaa_area.img || i == g_smaa_search.img);
    if (i == g_smaa_area.img) area_copies++;
    else search_copies++;
}

static void record_into_stubs(void) {
    g_vk.CmdPipelineBarrier = pipeline_barrier;
    g_vk.CmdBeginRenderPass = begin_pass;
    g_vk.CmdSetViewport = viewport; g_vk.CmdSetScissor = scissor;
    g_vk.CmdBindPipeline = bind_pipeline; g_vk.CmdBindDescriptorSets = bind_sets;
    g_vk.CmdPushConstants = push; g_vk.CmdDraw = draw; g_vk.CmdEndRenderPass = end_pass;
    g_vk.CmdBlitImage = blit;
    g_vk.CmdCopyBufferToImage = copy_table;
}

static void check_smaa_tables(void) {
    record_into_stubs();
    g_rp = g_smaa_edge_rp = g_smaa_weights_rp = (VkRenderPass)(uintptr_t)5;
    for (int k = P_FXAA; k <= P_SMAA_BLEND; k++) g_pipe[k] = (VkPipeline)(uintptr_t)(60 + k);
    g_smaa_buf = (VkBuffer)(uintptr_t)7;
    g_smaa_area.img = (VkImage)(uintptr_t)40;
    g_smaa_search.img = (VkImage)(uintptr_t)41;
    g_ready = 1;
    struct fx_target *targets[] = {&g_t[0], &g_smaa_edges, &g_smaa_weights};
    for (int k = 0; k < 3; k++) {
        targets[k]->img = (VkImage)(uintptr_t)(30 + k); targets[k]->w = 1280; targets[k]->h = 720;
    }
    vkp_effects_set_screen(0, 0, 1, 100, 2, 0, 0, 0, 0);
    for (unsigned frame = 1; frame <= 2; frame++) {
        int w, h;
        assert(vkp_effects_run(VK_NULL_HANDLE, (VkImage)(uintptr_t)10, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
        assert(weight_passes == frame && area_copies == frame && search_copies == frame);
    }
}

static uint32_t npu_w = 960, npu_h = 540;
static void VKAPI_CALL npu_copy_in(VkCommandBuffer c, VkImage i, VkImageLayout l, VkBuffer b, uint32_t n,
                                   const VkBufferImageCopy *r) {
    (void)c;
    assert(i == (VkImage)(uintptr_t)10 && l == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL && b == (VkBuffer)(uintptr_t)90);
    assert(n == 1 && r->bufferOffset == 0 && r->imageExtent.width == npu_w && r->imageExtent.height == npu_h);
    npu_step('I');
}
static void VKAPI_CALL npu_copy_out(VkCommandBuffer c, VkBuffer b, VkImage i, VkImageLayout l, uint32_t n,
                                    const VkBufferImageCopy *r) {
    (void)c;
    assert(i == g_npu.img && l == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL && b == (VkBuffer)(uintptr_t)90);
    assert(n == 1 && r->bufferOffset == 4096 * 1024 && r->imageExtent.width == npu_w * 2 && r->imageExtent.height == npu_h * 2);
    npu_step('O');
}
static void VKAPI_CALL destroy_npu_image(VkDevice dev, VkImage image, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)alloc;
    assert(image == (VkImage)(uintptr_t)45);
}

static VkImage npu_frame(int out_w, int out_h, int *w, int *h) {
    memset(npu_steps, 0, sizeof(npu_steps));
    npu_asked = 0;
    last_bound_pipeline = VK_NULL_HANDLE;
    return vkp_effects_run(VK_NULL_HANDLE, (VkImage)(uintptr_t)10, (int)npu_w, (int)npu_h, out_w, out_h, w, h);
}

static VkResult VKAPI_CALL refuse_shader(VkDevice dev, const VkShaderModuleCreateInfo *info,
                                         const VkAllocationCallbacks *alloc, VkShaderModule *out) {
    (void)dev; (void)info; (void)alloc;
    *out = VK_NULL_HANDLE;
    return VK_ERROR_OUT_OF_HOST_MEMORY;
}
static void VKAPI_CALL destroy_any_image(VkDevice dev, VkImage image, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)image; (void)alloc;
}
static void VKAPI_CALL destroy_any_pipeline(VkDevice dev, VkPipeline pipe, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)pipe; (void)alloc;
}
static void VKAPI_CALL destroy_any_pool(VkDevice dev, VkDescriptorPool pool, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)pool; (void)alloc;
}
static void VKAPI_CALL destroy_any_pass(VkDevice dev, VkRenderPass pass, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)pass; (void)alloc;
}

static void check_npu(void) {
    record_into_stubs();
    g_vk.CmdCopyImageToBuffer = npu_copy_in;
    g_vk.CmdCopyBufferToImage = npu_copy_out;
    g_rp = (VkRenderPass)(uintptr_t)5;
    g_pipe[P_EASU] = (VkPipeline)(uintptr_t)6;
    g_pipe[P_RCAS] = (VkPipeline)(uintptr_t)7;
    g_ready = 1;
    const VkImage input = (VkImage)(uintptr_t)10, doubled = (VkImage)(uintptr_t)45;
    g_npu = (struct fx_target){.img = doubled, .w = 1920, .h = 1080};
    g_t[0] = (struct fx_target){.img = (VkImage)(uintptr_t)30, .w = 1920, .h = 1080};
    g_mid = (struct fx_target){.img = (VkImage)(uintptr_t)32, .w = 1920, .h = 1080};
    vkp_effects_set_scaling(9);
    vkp_effects_begin_frame();
    assert(g_npu.img == doubled && !npu_releases && !npu_unused);
    assert(vkp_effects_prepare_generated(960, 540, 1920, 1080) == 0);
    int w, h;

    /* The GPU's work goes out before the NPU reads it, and an output of twice the size needs no GPU filter. */
    npu_ready = 1;
    assert(npu_frame(1920, 1080, &w, &h) == doubled && w == 1920 && h == 1080);
    assert(!strcmp(npu_steps, "ISXO") && last_bound_pipeline == VK_NULL_HANDLE);

    /* FSR scales the doubled picture on to a larger output, without its sharpening pass. */
    g_t[0].w = 2560; g_t[0].h = 1440;
    assert(npu_frame(2560, 1440, &w, &h) == g_t[0].img && w == 2560 && h == 1440);
    assert(!strcmp(npu_steps, "ISXO") && last_bound_pipeline == g_pipe[P_EASU] && g_scene.img == doubled);

    /* The filters neither output needs are not built: one that cannot be would end the whole chain. */
    const VkPipeline easu = g_pipe[P_EASU], rcas = g_pipe[P_RCAS];
    g_vk.CreateShaderModule = refuse_shader;
    g_pipe[P_RCAS] = VK_NULL_HANDLE;
    assert(npu_frame(2560, 1440, &w, &h) == g_t[0].img && !strcmp(npu_steps, "ISXO"));
    g_pipe[P_EASU] = VK_NULL_HANDLE;
    assert(npu_frame(1920, 1080, &w, &h) == doubled && !strcmp(npu_steps, "ISXO") && g_ready == 1);
    npu_w = 2048; npu_h = 1024;
    g_npu.w = 4096; g_npu.h = 2048;
    assert(npu_frame(8192, 2048, &w, &h) == doubled && w == 4096 && h == 2048 && g_ready == 1);
    npu_w = 960; npu_h = 540;
    g_npu.w = 1920; g_npu.h = 1080;
    g_pipe[P_EASU] = easu;
    g_pipe[P_RCAS] = rcas;

    /* No graph yet, or the NPU fails: FSR on the game's own picture, not sharpened either. */
    g_t[0].w = 1920; g_t[0].h = 1080;
    npu_ready = 0;
    assert(npu_frame(1920, 1080, &w, &h) == g_t[0].img && w == 1920 && h == 1080);
    assert(!npu_steps[0] && npu_asked == 1 && last_bound_pipeline == g_pipe[P_EASU] && g_scene.img == input);
    npu_ready = 1;
    npu_ok = 0;
    assert(npu_frame(1920, 1080, &w, &h) == g_t[0].img);
    assert(!strcmp(npu_steps, "ISX") && last_bound_pipeline == g_pipe[P_EASU] && g_scene.img == input);
    npu_ok = 1;

    /* A device that cannot send half a frame gets FSR, not a lost frame. */
    can_split = 0;
    assert(npu_frame(1920, 1080, &w, &h) == g_t[0].img && !npu_steps[0] && !npu_asked && g_scene.img == input);
    can_split = 1;

    /* The frame cannot be finished once its first half is lost. */
    npu_submit = -1;
    assert(npu_frame(1920, 1080, &w, &h) == VK_NULL_HANDLE);
    npu_submit = 0;

    /* Nothing to enlarge, and HDR, leave the NPU alone. */
    assert(npu_frame(960, 540, &w, &h) == input && w == 960 && !npu_asked);
    g_scene_is_pq = 1;
    npu_frame(1920, 1080, &w, &h);
    assert(!npu_asked);
    g_scene_is_pq = 0;

    /* Only choosing the filter in place of another one is picking it. */
    vkp_effects_set_scaling(4);
    npu_picks = 0;
    vkp_effects_set_scaling(SCALING_NPU);
    vkp_effects_set_scaling(SCALING_NPU);
    assert(npu_picks == 1);

    /* Another filter frees the picture and the shared memory at the next frame. */
    g_vk.DestroyImage = destroy_npu_image;
    target_image = doubled;
    vkp_effects_set_scaling(4);
    vkp_effects_begin_frame();
    assert(!g_npu.img && npu_releases == 1 && npu_unused == 1);
    /* The shared memory can be there without the picture, whose allocation may have failed. */
    vkp_effects_begin_frame();
    assert(npu_releases == 2);
    target_events = target_forgot_at = 0;

    /* A pass that cannot be built ends the chain, and with it the NPU's picture: nothing may be recorded to it before. */
    vkp_effects_set_scaling(9);
    vkp_effects_set_cas(1, 50);
    g_npu = (struct fx_target){.img = doubled, .w = 1920, .h = 1080};
    g_vk.CreateShaderModule = refuse_shader;
    g_vk.DestroyImage = destroy_any_image;
    g_vk.DestroyPipeline = destroy_any_pipeline;
    g_vk.DestroyRenderPass = destroy_any_pass;
    g_vk.DestroyDescriptorPool = destroy_any_pool;
    g_dsl = VK_NULL_HANDLE;
    g_sampler = VK_NULL_HANDLE;
    chain_ends = 1;
    assert(npu_frame(1920, 1080, &w, &h) == input && w == 960 && h == 540);
    assert(!npu_steps[0] && !npu_asked && g_ready == -1);
    chain_ends = 0;
}

static VkResult VKAPI_CALL fail_create_image(VkDevice dev, const VkImageCreateInfo *info,
                                             const VkAllocationCallbacks *alloc, VkImage *out) {
    (void)dev; (void)info; (void)alloc;
    *out = (VkImage)(uintptr_t)0xdead;
    return VK_ERROR_OUT_OF_DEVICE_MEMORY;
}

static void check_settle_quarantine(void) {
    record_into_stubs();
    g_vk.CreateImage = fail_create_image;
    g_vk.DestroyImage = destroy_image;
    g_rp = (VkRenderPass)(uintptr_t)5;
    g_pipe[P_COLOR] = (VkPipeline)(uintptr_t)7;
    g_ready = 1;
    vkp_effects_set_screen(0.1f, 0, 1, 100, 0, 0, 0, 0, 0);
    VkImage input = (VkImage)(uintptr_t)10;
    int w = 0, h = 0;

    /* Normal allocation failure while device is ready still falls back to returning scene. */
    barrier_calls = 0;
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1920, 1080, &w, &h) == input);
    assert(w == 1280 && h == 720 && barrier_calls == 1);

    /* Resize target with a failing settle: device becomes quarantined, no barrier recorded, returns NULL. */
    VkImage old_target = (VkImage)(uintptr_t)77;
    g_t[0].img = old_target;
    g_t[0].w = 1280;
    g_t[0].h = 720;
    fail_settle = 1;
    barrier_calls = 0;
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1920, 1080, &w, &h) == VK_NULL_HANDLE);
    assert(completion_unknown == 1);
    assert(barrier_calls == 0);
    assert(g_t[0].img == old_target);
    assert(vkp_effects_prepare_generated(1280, 720, 1920, 1080) == 0);
    assert(vkp_effects_run_generated(VK_NULL_HANDLE, input, 1280, 720, 1920, 1080, 0, &w, &h) == VK_NULL_HANDLE);

    fail_settle = 0;
    completion_unknown = 0;
    g_t[0] = (struct fx_target){0};
}

static int fail_shader_create;
static VkResult VKAPI_CALL stub_create_shader(VkDevice dev, const VkShaderModuleCreateInfo *info,
                                              const VkAllocationCallbacks *alloc, VkShaderModule *out) {
    (void)dev; (void)info; (void)alloc;
    if (fail_shader_create) {
        *out = (VkShaderModule)(uintptr_t)0xbeef;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    *out = (VkShaderModule)(uintptr_t)55;
    return VK_SUCCESS;
}
static void VKAPI_CALL stub_destroy_shader(VkDevice dev, VkShaderModule mod, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)mod; (void)alloc;
}
static int succeed_pipeline_create;
static int pipeline_create_calls;
static VkResult VKAPI_CALL stub_create_pipeline(VkDevice dev, VkPipelineCache cache, uint32_t count,
                                                const VkGraphicsPipelineCreateInfo *infos,
                                                const VkAllocationCallbacks *alloc, VkPipeline *out) {
    (void)dev; (void)cache; (void)count; (void)infos; (void)alloc;
    pipeline_create_calls++;
    if (succeed_pipeline_create) {
        *out = (VkPipeline)(uintptr_t)74;
        return VK_SUCCESS;
    }
    *out = VK_NULL_HANDLE;
    return VK_ERROR_OUT_OF_HOST_MEMORY;
}

static void check_crt_fallback(void) {
    record_into_stubs();
    g_vk.CreateShaderModule = stub_create_shader;
    g_vk.DestroyShaderModule = stub_destroy_shader;
    g_vk.CreateGraphicsPipelines = stub_create_pipeline;
    g_vk.CreateImage = fail_create_image;
    g_vk.DestroyImage = destroy_image;
    g_rp = (VkRenderPass)(uintptr_t)5;
    g_pipe[P_CRT] = (VkPipeline)(uintptr_t)70;
    g_ready = 1;
    g_t[0].img = (VkImage)(uintptr_t)30;
    g_t[0].w = 1280;
    g_t[0].h = 720;
    VkImage input = (VkImage)(uintptr_t)10;
    int w = 0, h = 0;

    /* Vertex shader failure for an optional CRT preset keeps Classic active instead of disabling the chain. */
    fail_shader_create = 1;
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 6, 0, 0);
    last_bound_pipeline = VK_NULL_HANDLE;
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(g_ready == 1 && g_pipe[P_CRT] == (VkPipeline)(uintptr_t)70 && last_bound_pipeline == g_pipe[P_CRT]);
    fail_shader_create = 0;

    /* Selecting Off with no other effects resets failed attempts so reselecting LCD retries once creation can succeed. */
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 0, 0, 0);
    assert(vkp_effects_active() == 0);
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == input);
    pipeline_create_calls = 0;
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 6, 0, 0);
    last_bound_pipeline = VK_NULL_HANDLE;
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(pipeline_create_calls == 1 && last_bound_pipeline == g_pipe[P_CRT]);
    /* Staying on LCD does not retry every frame. */
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(pipeline_create_calls == 1 && last_bound_pipeline == g_pipe[P_CRT]);
    /* Switching LCD -> Off (inactive path) -> LCD retries and succeeds without dropping built pipelines later. */
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 0, 0, 0);
    assert(vkp_effects_active() == 0);
    succeed_pipeline_create = 1;
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 6, 0, 0);
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(pipeline_create_calls == 2 && g_pipe[P_CRT_LCD] == (VkPipeline)(uintptr_t)74 && last_bound_pipeline == g_pipe[P_CRT_LCD]);
    /* Successful pipelines are preserved across Off -> LCD without rebuilding. */
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 0, 0, 0);
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == input);
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 6, 0, 0);
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(pipeline_create_calls == 2 && g_pipe[P_CRT_LCD] == (VkPipeline)(uintptr_t)74 && last_bound_pipeline == g_pipe[P_CRT_LCD]);
    succeed_pipeline_create = 0;

    /* Failing to compile an optional CRT variant falls back to Classic, and switching modes recovers. */
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 8, 1, 0);
    last_bound_pipeline = VK_NULL_HANDLE;
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(g_ready == 1 && last_bound_pipeline == g_pipe[P_CRT]);
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 1, 0, 0);
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(last_bound_pipeline == g_pipe[P_CRT]);

    /* Failed glow vkCreateImage leaves target handle NULL (never commits undefined Vulkan output). */
    g_pipe[P_CRT_GLOW_H] = (VkPipeline)(uintptr_t)71;
    g_pipe[P_CRT_GLOW_V] = (VkPipeline)(uintptr_t)72;
    g_pipe[P_CRT_GEOM] = (VkPipeline)(uintptr_t)73;
    vkp_effects_set_screen(0, 0, 1, 100, 0, 0, 8, 1, 0);
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == g_t[0].img);
    assert(g_crt_glow_a.img == VK_NULL_HANDLE && last_bound_pipeline == g_pipe[P_CRT]);

    /* If CRT glow target resize quarantines the device during settle, stop immediately instead of running Classic. */
    g_crt_glow_a.img = (VkImage)(uintptr_t)81;
    g_crt_glow_a.w = 320;
    g_crt_glow_a.h = 180;
    fail_settle = 1;
    barrier_calls = 0;
    last_bound_pipeline = VK_NULL_HANDLE;
    assert(vkp_effects_run(VK_NULL_HANDLE, input, 1280, 720, 1280, 720, &w, &h) == VK_NULL_HANDLE);
    assert(completion_unknown == 1);
    assert(barrier_calls == 0);
    assert(last_bound_pipeline == VK_NULL_HANDLE);

    fail_settle = 0;
    completion_unknown = 0;
    g_crt_glow_a = (struct fx_target){0};
    g_t[0] = (struct fx_target){0};
}

static void check_generated_settings_and_layout(void) {
    record_into_stubs();
    g_rp = (VkRenderPass)(uintptr_t)5;
    g_pipe[P_SGSR] = (VkPipeline)(uintptr_t)6;
    g_pipe[P_COLOR] = (VkPipeline)(uintptr_t)7;
    g_ready = 1;
    for (int k = 0; k < 2; k++) {
        struct fx_target *t = &g_contexts[1].targets[k];
        t->img = (VkImage)(uintptr_t)(30 + k); t->w = 1920; t->h = 1080;
    }
    vkp_effects_set_scaling(3);
    assert(vkp_effects_framegen_order() == VKP_FX_FG_ORDER_AUTO);
    vkp_effects_set_framegen_order(VKP_FX_FG_ORDER_BEFORE);
    assert(vkp_effects_framegen_order() == VKP_FX_FG_ORDER_BEFORE);
    vkp_effects_set_framegen_order(VKP_FX_FG_ORDER_AFTER);
    assert(vkp_effects_framegen_order() == VKP_FX_FG_ORDER_AFTER);
    vkp_effects_set_framegen_order(99);
    assert(vkp_effects_framegen_order() == VKP_FX_FG_ORDER_AUTO);
    assert(vkp_effects_prepare_generated(1280, 720, 1920, 1080));
    vkp_effects_set_scaling(0);
    vkp_effects_set_cas(1, 75);
    vkp_effects_sync();
    assert(g_cur.scaling == 0 && cas_active(&g_cur));
    assert(g_generated_settings.scaling == 3 && !effect_count(&g_generated_settings));
    int w, h;
    VkImage input = (VkImage)(uintptr_t)10;
    assert(vkp_effects_run_before_generated(VK_NULL_HANDLE, input, 1280, 720, &w, &h) == input);
    assert(w == 1280 && h == 720);
    assert(vkp_effects_run_generated(VK_NULL_HANDLE, input, 1280, 720, 1920, 1080, 0, &w, &h) != input);
    assert(w == 1920 && h == 1080);
    assert(restored_layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    assert(restored_stage == VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    g_generated_settings.scaling = 0;
    g_generated_settings.color_on = 1;
    assert(vkp_effects_run_generated(VK_NULL_HANDLE, input, 1280, 720, 1920, 1080, 0, &w, &h) != input);
    assert(restored_layout == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
    assert(restored_stage == VK_PIPELINE_STAGE_TRANSFER_BIT);
    g_ready = -1;
    assert(vkp_effects_run_generated(VK_NULL_HANDLE, input, 1280, 720, 1920, 1080, 0, &w, &h) == input);
    assert(w == 1280 && h == 720);
    assert(restored_layout == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
    assert(g_context == 0);
}
static void VKAPI_CALL update_set(VkDevice dev, uint32_t count, const VkWriteDescriptorSet *writes,
                                 uint32_t copies, const VkCopyDescriptorSet *copy) {
    (void)dev; (void)copies; (void)copy;
    assert(count == 1);
    bound_view = writes->pImageInfo->imageView;
}
static VkResult VKAPI_CALL free_set(VkDevice dev, VkDescriptorPool pool, uint32_t count,
                                   const VkDescriptorSet *set) {
    (void)dev; (void)pool;
    assert(pool != VK_NULL_HANDLE && count == 1 && *set != VK_NULL_HANDLE);
    freed_sets++;
    return VK_SUCCESS;
}
static void VKAPI_CALL destroy_view(VkDevice dev, VkImageView view, const VkAllocationCallbacks *alloc) {
    (void)dev; (void)alloc;
    assert(view != VK_NULL_HANDLE);
    freed_views++;
}

int main(int argc, char **argv) {
    assert(argc == 2);
    g_dev = (VkDevice)(uintptr_t)1;
    g_dpool = (VkDescriptorPool)(uintptr_t)2;
    g_dsl = (VkDescriptorSetLayout)(uintptr_t)3;
    g_sampler = (VkSampler)(uintptr_t)4;
    g_vk.CreateImageView = create_view;
    g_vk.AllocateDescriptorSets = allocate_set;
    g_vk.UpdateDescriptorSets = update_set;
    g_vk.FreeDescriptorSets = free_set;
    g_vk.DestroyImageView = destroy_view;
    VkImage source = (VkImage)(uintptr_t)10;
    assert(scene_ensure(source, 1280, 720) == 0);
    VkImageView original = bound_view;
    if (!strcmp(argv[1], "generated-layout")) {
        check_generated_settings_and_layout();
    } else if (!strcmp(argv[1], "settle-quarantine")) {
        check_settle_quarantine();
    } else if (!strcmp(argv[1], "crt-fallback")) {
        check_crt_fallback();
    } else if (!strcmp(argv[1], "npu")) {
        check_npu();
    } else if (!strcmp(argv[1], "smaa-tables")) {
        check_smaa_tables();
    } else if (!strcmp(argv[1], "generated")) {
        for (int k = 1; k < FX_CONTEXTS; k++) {
            g_context = k;
            assert(scene_ensure((VkImage)(uintptr_t)(10 + k), 1280, 720) == 0);
        }
        assert(sets == FX_CONTEXTS && !freed_sets);
        vkp_effects_release_generated_sources();
        assert(g_context == 0 && freed_sets == FX_CONTEXTS - 1);
        assert(g_scene.img == source && g_scene.view == original);
        vkp_effects_release_generated_sources();
        assert(freed_sets == FX_CONTEXTS - 1);
    } else if (!strcmp(argv[1], "queued")) {
        g_context = VKP_FX_QUEUED_SLOT + 1;
        for (int k = 0; k < 4 * VKP_QUEUE_FRAMES; k++) {
            VkImage picture = (VkImage)(uintptr_t)(60 + k % VKP_QUEUE_FRAMES);
            queued_scene(picture);
            assert(scene_ensure(picture, 1280, 720) == 0 && g_scene.img == picture);
        }
        assert(views == 1 + VKP_QUEUE_FRAMES && sets == views && !freed_views && !freed_sets && !settles);
        g_context = 0;
        for (int k = 0; k < VKP_QUEUE_FRAMES; k++) {
            vkp_effects_forget_image((VkImage)(uintptr_t)(60 + k));
            assert(freed_views == (unsigned)k + 1 && freed_sets == freed_views && settles == freed_views);
        }
        assert(g_scene.img == source && g_scene.view == original);
    } else if (!strcmp(argv[1], "recycled")) {
        vkp_effects_forget_image(source);
        assert(freed_sets == 1 && freed_views == 1);
        assert(scene_ensure(source, 1280, 720) == 0);
        assert(bound_view != original && views == 2 && sets == 2);
    } else if (!strcmp(argv[1], "unrelated")) {
        vkp_effects_forget_image((VkImage)(uintptr_t)11);
        vkp_effects_forget_image(VK_NULL_HANDLE);
        assert(scene_ensure(source, 1280, 720) == 0);
        assert(bound_view == original && views == 1 && !freed_views && !freed_sets);
    } else if (!strcmp(argv[1], "repeated")) {
        vkp_effects_forget_image(source);
        vkp_effects_forget_image(source);
        assert(freed_sets == 1 && freed_views == 1);
    } else {
        assert(!strcmp(argv[1], "resize"));
        assert(scene_ensure(source, 1920, 1080) == 0);
        assert(bound_view != original && views == 2 && freed_views == 1 && freed_sets == 1);
    }
    check_blend_cache_target_lifetime();
    puts("PASS");
    return 0;
}
