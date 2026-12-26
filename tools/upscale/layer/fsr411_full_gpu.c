// Winlator NeuralScale AMD FSR 4.1.1 Full INT8 Pipeline (Zero-Copy Hexagon HTP NPU + Optimized GPU DP4a)
//
// NPU Mode:
//   - Lazy background on-device QNN HTP compile of fsr411_full_zc_s8.wpack (109 ops, pure SFIXED_POINT_8,
//     with automatic fallback to fsr411_full_zc_i8.wpack).
//   - Zero-copy AHardwareBuffer imported into Vulkan with BDA so pass-01 writes straight to AHB+in_off
//     and pass-27 reads straight from AHB+out_off (0 pack/unpack shaders, 0 pass-02..26 GPU passes,
//     0 CPU civac_range cache flushes, 0 per-frame 20 MB scratch clears!).
//   - Supports both Sync (adaptive 3 ms sched_yield poll + honest 2-segment GPU timer) and Async!
// GPU Mode:
//   - Tier 1.1 direct output write from pass-27 straight to game out_img (0 CmdBlitImage!).
//   - Tier 1.2 conditional Auto-Exposure SPD skip when game supplies ExposureTexture / custom pre_exposure / LDR.
#define _GNU_SOURCE
#include "fsr411_full_gpu.h"
#include "fsr4_qnn.h"
#include "fsr_gpu_timer.h"

#include "dd_upscale_compat.h"
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define F411_TAG "DroidDeckUpscaleFSR411"
#define F411_LOGI(...) dd_upscale_log(DD_LOG_INFO, F411_TAG, __VA_ARGS__)
#define F411_LOGW(...) dd_upscale_log(DD_LOG_WARN, F411_TAG, __VA_ARGS__)
#define F411_LOGE(...) dd_upscale_log(DD_LOG_ERROR, F411_TAG, __VA_ARGS__)

enum {
    F411_UW            = 1920u,
    F411_UH            = 1080u,
    F411_DESC_COUNT    = 128u,
    F411_DESC_SLOTS    = 8u,   /* 4 frames x (pre + post descriptor buffers) */
    F411_DESC_SLOTS_MAX = 32u, /* the pairs grow to this while recordings still use every pair */
    F411_SCRATCH_BYTES = 20880256u,
    F411_CONST_BYTES   = 2048u,
    F411_PASS_COUNT    = 28u,
    F411_VIEW_CACHE    = 64u,
    F411_NPU_FAIL_MAX  = 8u,   /* NPU jobs failed or timed out in a row before the GPU path takes over (as Lite) */
    F411_NPU_FAIL_SHOW = 120u, /* frames whose reason names a failed NPU job after one (status written every 250 ms) */
};

typedef struct {
    float inv_size[2];
    float scale[2];
    float inv_scale[2];
    float jitter[2];
    float mv_scale[2];
    float tex_size[2];
    float max_render_size[2];
    float motion_vector_jitter_cancellation[2];
    uint32_t width;
    uint32_t height;
    uint32_t reset;
    uint32_t width_lr;
    uint32_t height_lr;
    float pre_exposure;
    float previous_pre_exposure;
    uint32_t rcas_enabled;
    float rcas_sharpness;
    float padding;
} F411Consts;

typedef struct {
    uint32_t mips;
    uint32_t groups;
    uint32_t offset[2];
    float inverse_size[2];
    float pre_exposure;
    float pad;
} F411Spd;

typedef struct {
    VkBuffer buf;
    VkDeviceMemory mem;
    VkDeviceAddress addr;
    void *mapped;
    VkDeviceSize size;
} F411Buf;

typedef struct {
    VkImage img;
    VkDeviceMemory mem;
    VkImageView view;
    uint32_t w, h;
    VkFormat fmt;
} F411Img;

typedef struct {
    int ready;
    int tried;
    VkPipeline pipes[F411_PASS_COUNT]; // 0 = SPD exposure, 1..27 = pre, border_0, model_1..12, border_12, post
    F411Buf init_buf;
} F411Preset;

typedef struct {
    VkImage img;
    VkFormat fmt;
    VkImageAspectFlags aspect;
    VkImageView view;
    WlRetireToken tok; // newest recording that may use the view
} F411ViewEnt;

struct WlFsr411FullGpu {
    WlVkDispatch vk;
    VkPhysicalDeviceMemoryProperties memp;
    VkPhysicalDeviceDescriptorBufferPropertiesEXT db_props;
    char dir[512];
    char power_mode[32];
    char fail_reason[64];
    int ready;
    int imgs_inited;
    int need_reset;
    int spd_was_run;
    int direct_out_logged;
    int skip_spd_logged;
    int color_no_copy_logged;
    int last_preset;
    int last_preset_slot[F411_DESC_SLOTS_MAX];

    VkSampler sampler;
    VkDescriptorSetLayout dsl[4];
    VkPipelineLayout pipe_lay;
    VkDeviceSize dsl_sizes[3], dsl_offs[3], mut_stride;

    F411Buf desc_buf[F411_DESC_SLOTS_MAX][3];
    F411Buf const_buf[F411_DESC_SLOTS_MAX];
    WlRetireToken pair_tok[F411_DESC_SLOTS_MAX / 2]; // recording that last used the pre/post slot pair
    uint32_t ndesc;                                   // slots created (always pairs)
    uint32_t pair_idx;
    F411Buf scratch_buf;

    F411Img img_hist, img_reproj, img_recurrent, img_out;
    F411Img img_exp_out, img_exp_at, img_exp_mip;

    F411Preset presets[2]; // 0 = quality, 1 = performance
    F411ViewEnt vcache[F411_VIEW_CACHE];
    int vcache_n;

    uint64_t dispatches;
    float prev_pre_exp;
    float prev_jx, prev_jy;
    int have_prev_j;
    WlGpuTimer timer;

    // ---- Zero-Copy Hexagon HTP NPU offload state ----
    volatile int npu_init_state; // 0=not started, 1=compiling, 2=ready, -1=failed
    int npu_init_thr_started;
    pthread_t npu_init_thr;
    wl_fsr4_qnn *npu_qnn;
    char npu_fail_reason[64];

    int npu_vk_bound;
    int npu_ahb_staging;
    int npu_scratch_inited;
    VkBuffer npu_ahb_buf;
    VkDeviceMemory npu_ahb_mem;
    VkDeviceAddress npu_ahb_addr;
    uint8_t *npu_ahb_mapped;

    F411Buf npu_retire_buf;
    F411Img npu_color_copy[2];
    WlRetireToken npu_color_tok[2]; // newest recording that writes or samples npu_color_copy[s]
    F411Consts npu_prev_c[2];
    int npu_slot_meta_valid[2];
    int npu_slot_submitted[2];
    int npu_slot_done[2];
    int npu_slot_ok[2];
    // Worker only: the slot's output region holds a network result, and the job and history epoch it came from.
    int npu_out_ok[2];
    uint32_t npu_out_seq[2];
    uint32_t npu_out_epoch[2];
    // Worker writes, recording thread reads: (epoch << 1) | 1 while the slot's output region holds a result, else 0.
    uint64_t npu_out_pub[2];
    // Recording thread: history epoch (every reset frame starts a new one), and the epoch of each slot's Async job.
    uint32_t npu_epoch;
    uint32_t npu_slot_epoch[2];
    // Set once both slots held a result: a failed job then always has one to stand in for its output.
    volatile int npu_out_ready;
    uint32_t npu_jobs_failed;   // NPU jobs that failed or timed out (worker adds, recording thread reads)
    uint32_t npu_fail_seen;     // recording thread: npu_jobs_failed at the last frame
    uint32_t npu_fail_frames;   // recording thread: frames left whose reason names a failed NPU job
    uint64_t npu_frame_idx;

    VkEvent ev_e1[2];
    VkEvent ev_e2[2];
    VkEvent ev_done[2];   // async: set by the NPU worker, waited on by the next frame on the GPU
    int gpu_wait;         // async waits on the GPU (default) instead of the recording thread

    pthread_t npu_thr;
    int npu_thr_started;
    volatile int npu_stop;
    pthread_mutex_t npu_mu;
    pthread_cond_t npu_cv;
    pthread_cond_t npu_done_cv;
    int npu_q_slot[8];
    int npu_q_sync[8];
    uint32_t npu_q_seq[8];
    uint32_t npu_q_epoch[8];
    uint32_t npu_q_head, npu_q_tail;
    uint32_t last_htp_us;
};

static uint32_t f411_round_up(uint32_t v, uint32_t m) { return (v + m - 1u) / m * m; }
static uint32_t f411_div_up(uint32_t v, uint32_t d) { return (v + d - 1u) / d; }

static int f411_fmt_storage_ok(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_R16G16B16A16_SFLOAT:
        case VK_FORMAT_B10G11R11_UFLOAT_PACK32:
        case VK_FORMAT_R32G32B32A32_SFLOAT:
        case VK_FORMAT_R8G8B8A8_UNORM:
        case VK_FORMAT_B8G8R8A8_UNORM:
        case VK_FORMAT_A2B10G10R10_UNORM_PACK32:
        case VK_FORMAT_A2R10G10B10_UNORM_PACK32:
            return 1;
        default:
            return 0;
    }
}

static uint32_t f411_pick_mem(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits, VkMemoryPropertyFlags want) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; i++) {
        if ((bits & (1u << i)) && (mp->memoryTypes[i].propertyFlags & want) == want) return i;
    }
    for (uint32_t i = 0; i < mp->memoryTypeCount; i++) {
        if (bits & (1u << i)) return i;
    }
    return UINT32_MAX;
}

static uint8_t *f411_load_bytes(const char *path, size_t *out_sz) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    if (sz <= 0 || sz > 16L * 1024L * 1024L) { fclose(f); return NULL; }
    rewind(f);
    uint8_t *b = (uint8_t *)malloc((size_t)sz);
    if (!b || fread(b, 1, (size_t)sz, f) != (size_t)sz) { fclose(f); free(b); return NULL; }
    fclose(f);
    *out_sz = (size_t)sz;
    return b;
}

static int f411_make_buf(WlFsr411FullGpu *p, VkDeviceSize sz, VkBufferUsageFlags usage,
                         VkMemoryPropertyFlags props, int bda, int map, F411Buf *out) {
    memset(out, 0, sizeof *out);
    VkBufferCreateInfo bi = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = sz,
        .usage = usage | (bda ? VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT : 0u),
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if (p->vk.CreateBuffer(p->vk.device, &bi, NULL, &out->buf) != VK_SUCCESS) return 0;
    VkMemoryRequirements mr;
    p->vk.GetBufferMemoryRequirements(p->vk.device, out->buf, &mr);
    uint32_t mt = f411_pick_mem(&p->memp, mr.memoryTypeBits, props);
    if (mt == UINT32_MAX) { p->vk.DestroyBuffer(p->vk.device, out->buf, NULL); out->buf = VK_NULL_HANDLE; return 0; }
    VkMemoryAllocateFlagsInfo afi = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO, NULL, bda ? VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT : 0u, 0u };
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, bda ? &afi : NULL, mr.size, mt };
    if (p->vk.AllocateMemory(p->vk.device, &ai, NULL, &out->mem) != VK_SUCCESS ||
        p->vk.BindBufferMemory(p->vk.device, out->buf, out->mem, 0) != VK_SUCCESS) {
        if (out->mem) p->vk.FreeMemory(p->vk.device, out->mem, NULL);
        p->vk.DestroyBuffer(p->vk.device, out->buf, NULL);
        memset(out, 0, sizeof *out);
        return 0;
    }
    if (map && p->vk.MapMemory(p->vk.device, out->mem, 0, sz, 0, &out->mapped) != VK_SUCCESS) {
        p->vk.FreeMemory(p->vk.device, out->mem, NULL);
        p->vk.DestroyBuffer(p->vk.device, out->buf, NULL);
        memset(out, 0, sizeof *out);
        return 0;
    }
    if (bda && p->vk.GetBufferDeviceAddress) {
        VkBufferDeviceAddressInfo bdi = { VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO, NULL, out->buf };
        out->addr = p->vk.GetBufferDeviceAddress(p->vk.device, &bdi);
    }
    out->size = sz;
    return 1;
}

static void f411_free_buf(WlFsr411FullGpu *p, F411Buf *b) {
    if (b->mapped && b->mem) p->vk.UnmapMemory(p->vk.device, b->mem);
    if (b->buf) p->vk.DestroyBuffer(p->vk.device, b->buf, NULL);
    if (b->mem) p->vk.FreeMemory(p->vk.device, b->mem, NULL);
    memset(b, 0, sizeof *b);
}

static void f411_free_img(WlFsr411FullGpu *p, F411Img *im);

// On failure nothing stays allocated and *out is zeroed, so a retry can call it again.
static int f411_make_img(WlFsr411FullGpu *p, uint32_t w, uint32_t h, VkFormat fmt, VkImageUsageFlags usage, F411Img *out) {
    memset(out, 0, sizeof *out);
    out->w = w; out->h = h; out->fmt = fmt;
    VkImageCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = fmt, .extent = {w, h, 1},
        .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = usage,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if (p->vk.CreateImage(p->vk.device, &ci, NULL, &out->img) != VK_SUCCESS) { out->img = VK_NULL_HANDLE; goto fail; }
    VkMemoryRequirements mr;
    p->vk.GetImageMemoryRequirements(p->vk.device, out->img, &mr);
    uint32_t mt = f411_pick_mem(&p->memp, mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mt == UINT32_MAX) goto fail;
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, mr.size, mt };
    if (p->vk.AllocateMemory(p->vk.device, &ai, NULL, &out->mem) != VK_SUCCESS) { out->mem = VK_NULL_HANDLE; goto fail; }
    if (p->vk.BindImageMemory(p->vk.device, out->img, out->mem, 0) != VK_SUCCESS) goto fail;
    VkImageViewCreateInfo vi = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = out->img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    if (p->vk.CreateImageView(p->vk.device, &vi, NULL, &out->view) != VK_SUCCESS) { out->view = VK_NULL_HANDLE; goto fail; }
    return 1;
fail:
    f411_free_img(p, out);
    return 0;
}

static void f411_free_img(WlFsr411FullGpu *p, F411Img *im) {
    if (im->view) p->vk.DestroyImageView(p->vk.device, im->view, NULL);
    if (im->img) p->vk.DestroyImage(p->vk.device, im->img, NULL);
    if (im->mem) p->vk.FreeMemory(p->vk.device, im->mem, NULL);
    memset(im, 0, sizeof *im);
}

static void f411_write_img_desc(WlFsr411FullGpu *p, int slot, uint32_t idx, VkDescriptorType ty, VkImageView view) {
    VkDescriptorImageInfo ii = { VK_NULL_HANDLE, view,
        (ty == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE) ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorGetInfoEXT gi = { VK_STRUCTURE_TYPE_DESCRIPTOR_GET_INFO_EXT, NULL, ty, { .pSampledImage = &ii } };
    if (ty == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE) gi.data.pStorageImage = &ii;
    size_t dsz = (ty == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE) ? p->db_props.storageImageDescriptorSize
                                                          : p->db_props.sampledImageDescriptorSize;
    uint8_t *dst = (uint8_t *)p->desc_buf[slot][1].mapped + p->dsl_offs[1] + (VkDeviceSize)idx * p->mut_stride;
    p->vk.GetDescriptorEXT(p->vk.device, &gi, dsz, dst);
}

static void f411_write_buf_desc_addr(WlFsr411FullGpu *p, int slot, uint32_t idx, VkDeviceAddress addr, VkDeviceSize size) {
    VkDescriptorAddressInfoEXT ai = { VK_STRUCTURE_TYPE_DESCRIPTOR_ADDRESS_INFO_EXT, NULL, addr, size, VK_FORMAT_UNDEFINED };
    VkDescriptorGetInfoEXT gi = { VK_STRUCTURE_TYPE_DESCRIPTOR_GET_INFO_EXT, NULL, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, { .pStorageBuffer = &ai } };
    size_t bsz = p->db_props.storageBufferDescriptorSize;
    uint8_t *dst = (uint8_t *)p->desc_buf[slot][2].mapped + p->dsl_offs[2] + (VkDeviceSize)idx * p->mut_stride;
    p->vk.GetDescriptorEXT(p->vk.device, &gi, bsz, dst);
}

static void f411_write_buf_desc(WlFsr411FullGpu *p, int slot, uint32_t idx, const F411Buf *b) {
    f411_write_buf_desc_addr(p, slot, idx, b->addr, b->size);
}

static void f411_bind_desc_slot(WlFsr411FullGpu *p, VkCommandBuffer cb, int slot) {
    VkDescriptorBufferBindingInfoEXT dbi[3];
    for (int i = 0; i < 3; i++) {
        dbi[i] = (VkDescriptorBufferBindingInfoEXT){
            .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_BUFFER_BINDING_INFO_EXT,
            .address = p->desc_buf[slot][i].addr,
            .usage = (i == 0) ? VK_BUFFER_USAGE_SAMPLER_DESCRIPTOR_BUFFER_BIT_EXT
                              : VK_BUFFER_USAGE_RESOURCE_DESCRIPTOR_BUFFER_BIT_EXT,
        };
    }
    p->vk.CmdBindDescriptorBuffersEXT(cb, 3, dbi);
    static const uint32_t idxs[3] = { 0, 1, 2 };
    static const VkDeviceSize offs[3] = { 0, 0, 0 };
    p->vk.CmdSetDescriptorBufferOffsetsEXT(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipe_lay, 0, 3, idxs, offs);
    p->vk.CmdBindDescriptorBufferEmbeddedSamplersEXT(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipe_lay, 3);
}

// Guard 4.1.1 prepass (pass-01.spv) 2x2 quad reduction against inactive edge lanes (fsr411-quad-bounds.hpp)
static uint32_t *f411_guard_prepass_quads(uint32_t *w, size_t *io_words) {
    size_t nwords = *io_words;
    if (!w || nwords < 5u || w[0] != 0x07230203u || w[3] > 0xffffff00u) return w;
    int local = 0, has_x = 0, has_y = 0, quad = 0;
    uint32_t u = 0;
    size_t fn_pos = 0, xc = 0, yc = 0;
    for (size_t i = 5u; i < nwords; ) {
        uint32_t n = w[i] >> 16, op = w[i] & 0xffffu;
        if (!n || n > nwords - i) return w;
        if (op == 16u && n == 6u && w[i + 2] == 17u && w[i + 3] == 256u && w[i + 4] == 1u && w[i + 5] == 1u) local = 1;
        if (op == 81u && n == 5u && w[i + 2] == 81u && w[i + 3] == 80u && w[i + 4] == 0u) { has_x = 1; u = w[i + 1]; }
        if (op == 81u && n == 5u && w[i + 2] == 84u && w[i + 3] == 80u && w[i + 4] == 1u) has_y = 1;
        if (op == 176u && n == 5u && w[i + 2] == 83u && w[i + 3] == 71u && w[i + 4] == 81u) xc = i;
        if (op == 176u && n == 5u && w[i + 2] == 85u && w[i + 3] == 72u && w[i + 4] == 84u) yc = i;
        if (op == 366u) quad = 1;
        if (op == 54u && !fn_pos) fn_pos = i;
        i += n;
    }
    if (!local || !has_x || !has_y || !quad || !fn_pos || !xc || !yc || !u) return w;
    uint32_t *out = (uint32_t *)malloc((nwords + 16u) * sizeof(uint32_t));
    if (!out) return w;
    uint32_t mask = w[3]++, width_id = w[3]++, height_id = w[3]++;
    memcpy(out, w, 5u * sizeof(uint32_t));
    size_t pos = 5u;
    for (size_t i = 5u; i < nwords; ) {
        uint32_t n = w[i] >> 16;
        if (i == fn_pos) {
            out[pos++] = (4u << 16) | 43u;
            out[pos++] = u;
            out[pos++] = mask;
            out[pos++] = 0xfffffffeu;
        }
        if (i == xc || i == yc) {
            out[pos++] = (5u << 16) | 199u;
            out[pos++] = u;
            out[pos++] = (i == xc) ? width_id : height_id;
            out[pos++] = (i == xc) ? 81u : 84u;
            out[pos++] = mask;
        }
        size_t start = pos;
        memcpy(out + pos, w + i, n * sizeof(uint32_t));
        pos += n;
        if (i == xc || i == yc) out[start + 4u] = (i == xc) ? width_id : height_id;
        i += n;
    }
    free(w);
    *io_words = pos;
    return out;
}

static VkPipeline f411_make_pipe(WlFsr411FullGpu *p, const char *path, int guard_quads) {
    size_t sz = 0;
    uint8_t *code = f411_load_bytes(path, &sz);
    if (!code || (sz & 3u) != 0) { free(code); return VK_NULL_HANDLE; }
    uint32_t *words = (uint32_t *)code;
    size_t nwords = sz / 4u;
    if (guard_quads) words = f411_guard_prepass_quads(words, &nwords);
    VkShaderModuleCreateInfo smi = { VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0, nwords * 4u, words };
    VkShaderModule sm = VK_NULL_HANDLE;
    VkResult r = p->vk.CreateShaderModule(p->vk.device, &smi, NULL, &sm);
    free(words);
    if (r != VK_SUCCESS || !sm) return VK_NULL_HANDLE;
    VkComputePipelineCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .flags = VK_PIPELINE_CREATE_DESCRIPTOR_BUFFER_BIT_EXT,
        .stage = { VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, NULL, 0, VK_SHADER_STAGE_COMPUTE_BIT, sm, "main", NULL },
        .layout = p->pipe_lay,
    };
    VkPipeline pipe = VK_NULL_HANDLE;
    r = p->vk.CreateComputePipelines(p->vk.device, VK_NULL_HANDLE, 1, &ci, NULL, &pipe);
    p->vk.DestroyShaderModule(p->vk.device, sm, NULL);
    return (r == VK_SUCCESS) ? pipe : VK_NULL_HANDLE;
}

static int f411_load_preset(WlFsr411FullGpu *p, int idx) {
    F411Preset *pr = &p->presets[idx];
    if (pr->ready) return 1;
    if (pr->tried) return 0;
    pr->tried = 1;

    const char *pname = (idx == 0) ? "quality" : "performance";
    char path[640];
    snprintf(path, sizeof path, "%s/fsr411_full/%s/initializers.bin", p->dir, pname);
    size_t isz = 0;
    uint8_t *idata = f411_load_bytes(path, &isz);
    if (!idata) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "missing_411_full_%s", pname);
        return 0;
    }
    if (!f411_make_buf(p, isz, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                       VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                       1, 1, &pr->init_buf)) {
        free(idata);
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_init_buf_fail");
        return 0;
    }
    memcpy(pr->init_buf.mapped, idata, isz);
    free(idata);

    for (uint32_t i = 0; i < F411_PASS_COUNT; i++) {
        snprintf(path, sizeof path, "%s/fsr411_full/%s/pass-%02u.spv", p->dir, pname, i);
        pr->pipes[i] = f411_make_pipe(p, path, (i == 1u) ? 1 : 0);
        if (!pr->pipes[i]) {
            snprintf(p->fail_reason, sizeof p->fail_reason, "411_pipe_%s_%02u", pname, i);
            F411_LOGE("Failed to build FSR 4.1.1 Full pipeline %s", path);
            for (uint32_t j = 0; j < i; j++) {
                if (pr->pipes[j]) p->vk.DestroyPipeline(p->vk.device, pr->pipes[j], NULL);
                pr->pipes[j] = VK_NULL_HANDLE;
            }
            f411_free_buf(p, &pr->init_buf);
            return 0;
        }
    }
    pr->ready = 1;
    F411_LOGI("AMD FSR 4.1.1 Full INT8 (%s, 28 passes) READY!", pname);
    return 1;
}

// ---- Optional Hexagon HTP NPU offload worker for FSR 4.1.1 Full (Zero-Copy AHB) ----
static void *f411_npu_init_worker(void *arg) {
    WlFsr411FullGpu *p = (WlFsr411FullGpu *)arg;
    const uint64_t in_offs[2]  = {
        0u,
        (uint64_t)WL_FSR411_FULL_SLOT_STRIDE
    };
    const uint64_t out_offs[2] = {
        (uint64_t)WL_FSR411_FULL_OUT_OFFSET,
        (uint64_t)WL_FSR411_FULL_SLOT_STRIDE + (uint64_t)WL_FSR411_FULL_OUT_OFFSET
    };
    // S8 first; when only the U8 fallback was prepared (S8 failed on this device), load that cache instead of
    // compiling S8 again under the runtime lock. A U8 cache QNN rejects is not compiled here: S8 then U8 as usual.
    static const char *const s8[3] = {"fsr411_full/performance/fsr411_full_zc_s8.wpack", "v81/fsr411_full_zc_s8_v2_cache.bin", "fsr411_full_zc_s8_v2"};
    static const char *const u8[3] = {"fsr411_full/performance/fsr411_full_zc_i8.wpack", "v81/fsr411_full_zc_i8_v2_cache.bin", "fsr411_full_zc_i8_v2"};
    const char *used_graph = "S8-v2 (unified HMX)";
    wl_fsr4_qnn *q = NULL;
    if (!wl_fsr4_qnn_cache_ready(p->dir, s8[1]) && wl_fsr4_qnn_cache_ready(p->dir, u8[1])) {
        q = wl_fsr4_qnn_load_cache_layout(p->dir, u8[1], u8[2], p->power_mode, WL_FSR411_FULL_AHB_BYTES, in_offs, out_offs);
        if (q) used_graph = "U8-v2 fallback (prepared)";
        else F411_LOGW("FSR 4.1.1 Full prepared %s NPU graph did not load (%s); trying %s", u8[2], wl_fsr4_qnn_last_error(), s8[2]);
    }
    if (!q) {
        q = wl_fsr4_qnn_init_wpack_layout(p->dir, s8[0], s8[1], s8[2],
                                          p->power_mode, WL_FSR411_FULL_AHB_BYTES, in_offs, out_offs);
        if (!q) {
            F411_LOGW("FSR 4.1.1 Full %s NPU graph failed (%s); trying %s", s8[2], wl_fsr4_qnn_last_error(), u8[2]);
            used_graph = "U8-v2 fallback";
            q = wl_fsr4_qnn_init_wpack_layout(p->dir, u8[0], u8[1], u8[2],
                                              p->power_mode, WL_FSR411_FULL_AHB_BYTES, in_offs, out_offs);
        }
    }
    if (!q) {
        snprintf(p->npu_fail_reason, sizeof p->npu_fail_reason, "%s", wl_fsr4_qnn_last_error());
        F411_LOGW("FSR 4.1.1 Full ZC NPU init failed (%s) — GPU DP4a path remains active", p->npu_fail_reason);
        __atomic_store_n(&p->npu_init_state, -1, __ATOMIC_RELEASE);
        return NULL;
    }
    p->npu_qnn = q;
    __atomic_store_n(&p->npu_init_state, 2, __ATOMIC_RELEASE);
    F411_LOGI("FSR 4.1.1 Full INT8 Zero-Copy Hexagon HTP NPU graph READY [%s] (12 blocks / 109 ops)!", used_graph);
    return NULL;
}

static const char *f411_htp_gear_mode(int gear, const char *base_mode) {
    if (gear <= 0) return "async_eco";
    if (gear == 1) return "async_mid";
    return (base_mode && *base_mode) ? base_mode : "balanced";
}

// Copies slot src's output region over slot dst's, where the GPU reads it.
static int f411_copy_npu_out(WlFsr411FullGpu *p, int dst, int src) {
    const uint64_t d = (uint64_t)dst * WL_FSR411_FULL_SLOT_STRIDE + WL_FSR411_FULL_OUT_OFFSET;
    const uint64_t s = (uint64_t)src * WL_FSR411_FULL_SLOT_STRIDE + WL_FSR411_FULL_OUT_OFFSET;
    if (p->npu_ahb_staging) {
        if (!p->npu_ahb_mapped) return 0;
        memcpy(p->npu_ahb_mapped + d, p->npu_ahb_mapped + s, WL_FSR411_FULL_OUT_BYTES);
        return 1;
    }
    return wl_fsr4_qnn_copy_zc(p->npu_qnn, d, s, WL_FSR411_FULL_OUT_BYTES);
}

// The worker, after job seq on slot s and before it sets the slot's events: pass 27 recorded in Sync and GPU-wait mode
// reads the slot's output whatever the job did. A job that ran and failed left the region as it was (staging) or perhaps
// partly written (zero-copy): the newer result of either slot from the job's history epoch goes there, one frame older
// than the job's would be (a result from before a reset never stands in). A job whose prepass never arrived did not
// run, and the GPU may still read the region: it stays as it is. Returns 1 when the region holds a result.
static int f411_npu_settle_out(WlFsr411FullGpu *p, int s, uint32_t seq, uint32_t epoch, int ran, int exec_ok) {
    const int o = s ^ 1;
    if (exec_ok) {
        p->npu_out_ok[s] = 1;
        p->npu_out_seq[s] = seq;
        p->npu_out_epoch[s] = epoch;
    } else if (ran) {
        const int own = p->npu_ahb_staging && p->npu_out_ok[s] && p->npu_out_epoch[s] == epoch;
        const int other = p->npu_out_ok[o] && p->npu_out_epoch[o] == epoch &&
                          (!own || (int32_t)(p->npu_out_seq[o] - p->npu_out_seq[s]) > 0);
        // A timed-out helper may still own the zero-copy dma-buf. Never repair that shared slot from the CPU.
        if (other && p->npu_ahb_staging && f411_copy_npu_out(p, s, o)) {
            p->npu_out_seq[s] = p->npu_out_seq[o];
            p->npu_out_epoch[s] = epoch;
            p->npu_out_ok[s] = 1;
        } else if (!own) {
            if (p->npu_out_ready) F411_LOGW("FSR 4.1.1 Full NPU job %u failed with no result of its history to stand in", seq);
            p->npu_out_ok[s] = 0;
        }
    }
    __atomic_store_n(&p->npu_out_pub[s], p->npu_out_ok[s] ? (((uint64_t)p->npu_out_epoch[s] << 1) | 1u) : 0u, __ATOMIC_RELEASE);
    if (p->npu_out_ok[0] && p->npu_out_ok[1] && !p->npu_out_ready) __atomic_store_n(&p->npu_out_ready, 1, __ATOMIC_RELEASE);
    return p->npu_out_ok[s];
}

// Recording thread: slot s's output region holds a finished result of history epoch e, so a job of epoch e on the
// other slot that fails has a stand-in.
static int f411_npu_out_has(WlFsr411FullGpu *p, int s, uint32_t e) {
    return __atomic_load_n(&p->npu_out_pub[s], __ATOMIC_ACQUIRE) == (((uint64_t)e << 1) | 1u);
}

static void *f411_npu_exec_worker(void *arg) {
    WlFsr411FullGpu *p = (WlFsr411FullGpu *)arg;
    wl_fsr4_pin_worker_non_prime("fsr411_full_npu");

    const int is_burst_override = (strcmp(p->power_mode, "burst") == 0);
    int htp_gear = is_burst_override ? 2 : 0; // Async starts in async_eco (0 -> async_mid -> balanced)
    int last_was_sync = -1;
    int htp_is_idle = 0;
    double ema_frame_ms = 22.0;
    double ema_htp_ms = 0.0;
    double ema_pre_us = 0.0;
    int high_pressure_frames = 0;
    int low_pressure_frames = 0;
    int64_t last_dispatch_ns = 0;
    uint32_t exec_fail_run = 0;

    for (;;) {
        pthread_mutex_lock(&p->npu_mu);
        while (p->npu_q_head == p->npu_q_tail && !p->npu_stop) {
            const int want_idle = !htp_is_idle && p->npu_qnn;
            if (want_idle || p->gpu_wait) {
                struct timespec dl;
                clock_gettime(CLOCK_REALTIME, &dl);
                // 500 ms idle drop-off -> release HTP/Bus/HMX vote; 250 ms watchdog tick in GPU-wait mode
                dl.tv_nsec += want_idle ? 500000000L : 250000000L;
                if (dl.tv_nsec >= 1000000000L) { dl.tv_sec++; dl.tv_nsec -= 1000000000L; }
                int wrc = pthread_cond_timedwait(&p->npu_cv, &p->npu_mu, &dl);
                if (wrc == ETIMEDOUT && p->npu_q_head == p->npu_q_tail && !p->npu_stop) {
                    if (p->gpu_wait) {
                        // No job queued: release any GPU wait left without a job (e.g. a command buffer run twice).
                        // Under npu_mu, so it cannot land after a newly queued frame's reset.
                        for (int s = 0; s < 2; s++) {
                            if (p->ev_done[s]) p->vk.SetEvent(p->vk.device, p->ev_done[s]);
                        }
                    }
                    if (want_idle) {
                        pthread_mutex_unlock(&p->npu_mu);
                        wl_fsr4_qnn_set_power_mode("idle");
                        htp_is_idle = 1;
                        pthread_mutex_lock(&p->npu_mu);
                    }
                }
            } else {
                pthread_cond_wait(&p->npu_cv, &p->npu_mu);
            }
        }
        if (p->npu_stop) {
            pthread_mutex_unlock(&p->npu_mu);
            break;
        }
        uint32_t qi = p->npu_q_head & 7u;
        int slot = p->npu_q_slot[qi];
        int is_sync = p->npu_q_sync[qi];
        uint32_t seq = p->npu_q_seq[qi];
        uint32_t epoch = p->npu_q_epoch[qi];
        p->npu_q_head++;
        pthread_mutex_unlock(&p->npu_mu);

        // Align HTP power profile to Sync vs Async and wake cleanly from idle vote drop
        if (p->npu_qnn) {
            if (is_sync) {
                if (last_was_sync != 1 || htp_is_idle) {
                    wl_fsr4_qnn_set_power_mode(p->power_mode);
                    last_was_sync = 1;
                    htp_is_idle = 0;
                    high_pressure_frames = 0;
                    low_pressure_frames = 0;
                }
            } else {
                if (last_was_sync != 0) {
                    htp_gear = is_burst_override ? 2 : 0;
                    last_was_sync = 0;
                    htp_is_idle = 0;
                    high_pressure_frames = 0;
                    low_pressure_frames = 0;
                    ema_frame_ms = 22.0;
                    ema_htp_ms = 0.0;
                    wl_fsr4_qnn_set_power_mode(f411_htp_gear_mode(htp_gear, p->power_mode));
                } else if (htp_is_idle) {
                    wl_fsr4_qnn_set_power_mode(f411_htp_gear_mode(htp_gear, p->power_mode));
                    htp_is_idle = 0;
                }
            }
        }

        int gpu_ready = 0;
        if (is_sync && p->ev_e1[slot] && p->vk.GetEventStatus) {
            // Sync mode: hybrid EMA sleep (0.70 * ema_pre_us) + short 200 us spin + 100 us fallback
            // Cuts CPU busy-spin by >90% compared to 3 ms sched_yield loop with zero added latency!
            if (p->vk.GetEventStatus(p->vk.device, p->ev_e1[slot]) == VK_EVENT_SET) {
                gpu_ready = 1;
            } else {
                struct timespec t0, now;
                clock_gettime(CLOCK_MONOTONIC, &t0);
                int64_t t0_ns = (int64_t)t0.tv_sec * 1000000000LL + (int64_t)t0.tv_nsec;
                if (ema_pre_us >= 250.0 && !p->npu_stop) {
                    int64_t sleep_us = (int64_t)(ema_pre_us * 0.70);
                    if (sleep_us < 100) sleep_us = 100;
                    if (sleep_us > 12000) sleep_us = 12000;
                    struct timespec st = { 0, (long)(sleep_us * 1000LL) };
                    clock_nanosleep(CLOCK_MONOTONIC, 0, &st, NULL);
                }
                clock_gettime(CLOCK_MONOTONIC, &now);
                int64_t spin_start_ns = (int64_t)now.tv_sec * 1000000000LL + (int64_t)now.tv_nsec;
                const int64_t spin_limit_ns = 200000LL;    // <= 200 us short spin
                const int64_t max_wait_ns   = 250000000LL; // 250 ms hard timeout
                while (!p->npu_stop) {
                    if (p->vk.GetEventStatus(p->vk.device, p->ev_e1[slot]) == VK_EVENT_SET) {
                        gpu_ready = 1;
                        clock_gettime(CLOCK_MONOTONIC, &now);
                        int64_t ready_ns = (int64_t)now.tv_sec * 1000000000LL + (int64_t)now.tv_nsec;
                        double wait_us = (double)(ready_ns - t0_ns) * 1e-3;
                        if (wait_us >= 50.0 && wait_us <= 25000.0) {
                            ema_pre_us = (ema_pre_us <= 0.0) ? wait_us : (0.80 * ema_pre_us + 0.20 * wait_us);
                        }
                        break;
                    }
                    clock_gettime(CLOCK_MONOTONIC, &now);
                    int64_t now_ns = (int64_t)now.tv_sec * 1000000000LL + (int64_t)now.tv_nsec;
                    if ((now_ns - t0_ns) >= max_wait_ns) break;
                    if ((now_ns - spin_start_ns) < spin_limit_ns) {
                        sched_yield();
                    } else {
                        struct timespec ts = { 0, 100000L }; // 100 us fallback sleep
                        clock_nanosleep(CLOCK_MONOTONIC, 0, &ts, NULL);
                    }
                }
            }
        } else if (p->npu_retire_buf.mapped) {
            // Async mode: 1 ms initial sleep + 250 us adaptive poll (~99% fewer CPU timer wakeups!)
            volatile uint32_t *rp = (volatile uint32_t *)p->npu_retire_buf.mapped;
            // GPU-wait mode: nothing blocks on the CPU here, so allow ~2 s for a slow or queued-up GPU frame.
            const int max_iter = p->gpu_wait ? 8000 : 1000;
            for (int iter = 0; iter < max_iter && !p->npu_stop; iter++) {
                uint32_t cur_seq = __atomic_load_n(&rp[slot], __ATOMIC_ACQUIRE);
                if ((int32_t)(cur_seq - seq) >= 0) {
                    gpu_ready = 1;
                    break;
                }
                struct timespec ts = { 0, (iter == 0) ? 1000000L : 250000L };
                clock_nanosleep(CLOCK_MONOTONIC, 0, &ts, NULL);
            }
        }

        int exec_ok = 0;
        if (gpu_ready && p->npu_qnn) {
            const uint64_t off_in  = (uint64_t)slot * (uint64_t)WL_FSR411_FULL_SLOT_STRIDE;
            const uint64_t off_out = off_in + (uint64_t)WL_FSR411_FULL_OUT_OFFSET;
            if (p->npu_ahb_staging && p->npu_ahb_mapped) {
                uint8_t *qptr = (uint8_t *)wl_fsr4_qnn_mapped(p->npu_qnn);
                if (qptr) memcpy(qptr + off_in, p->npu_ahb_mapped + off_in, WL_FSR411_FULL_IN_BYTES);
            }
            double ms = 0.0;
            if (wl_fsr4_qnn_exec_offsets_zc(p->npu_qnn, slot,
                                            off_in, WL_FSR411_FULL_IN_BYTES,
                                            off_out, WL_FSR411_FULL_OUT_BYTES,
                                            !p->npu_ahb_staging, &ms)) {
                exec_ok = 1;
                p->last_htp_us = (uint32_t)(ms * 1000.0 + 0.5);
                if (p->npu_ahb_staging && p->npu_ahb_mapped) {
                    uint8_t *qptr = (uint8_t *)wl_fsr4_qnn_mapped(p->npu_qnn);
                    if (qptr) memcpy(p->npu_ahb_mapped + off_out, qptr + off_out, WL_FSR411_FULL_OUT_BYTES);
                }

                // Closed-loop adaptive HTP gear shifting in Async mode (zero FPS loss, lowest voltage rail)
                struct timespec ts_now;
                clock_gettime(CLOCK_MONOTONIC, &ts_now);
                int64_t now_ns = (int64_t)ts_now.tv_sec * 1000000000LL + (int64_t)ts_now.tv_nsec;
                if (last_dispatch_ns > 0) {
                    double dt_ms = (double)(now_ns - last_dispatch_ns) * 1e-6;
                    if (dt_ms >= 4.0 && dt_ms <= 250.0) {
                        ema_frame_ms = 0.85 * ema_frame_ms + 0.15 * dt_ms;
                    }
                }
                last_dispatch_ns = now_ns;
                ema_htp_ms = (ema_htp_ms <= 0.0) ? ms : (0.80 * ema_htp_ms + 0.20 * ms);

                if (!is_sync && !is_burst_override) {
                    if (ema_htp_ms > 0.68 * ema_frame_ms) {
                        high_pressure_frames++;
                        low_pressure_frames = 0;
                        if (high_pressure_frames >= 10 && htp_gear < 2) {
                            htp_gear++;
                            high_pressure_frames = 0;
                            const char *next_mode = f411_htp_gear_mode(htp_gear, p->power_mode);
                            F411_LOGI("Async HTP upshift -> '%s' (ema_htp=%.2fms > 68%% of frame=%.2fms)",
                                      next_mode, ema_htp_ms, ema_frame_ms);
                            wl_fsr4_qnn_set_power_mode(next_mode);
                        }
                    } else if (ema_htp_ms < 0.42 * ema_frame_ms) {
                        low_pressure_frames++;
                        high_pressure_frames = 0;
                        if (low_pressure_frames >= 60 && htp_gear > 0) {
                            htp_gear--;
                            low_pressure_frames = 0;
                            const char *next_mode = f411_htp_gear_mode(htp_gear, p->power_mode);
                            F411_LOGI("Async HTP downshift -> '%s' (ema_htp=%.2fms < 42%% of frame=%.2fms)",
                                      next_mode, ema_htp_ms, ema_frame_ms);
                            wl_fsr4_qnn_set_power_mode(next_mode);
                        }
                    } else {
                        high_pressure_frames = 0;
                        low_pressure_frames = 0;
                    }
                }
            }
        }

        // Sync and GPU-wait pass 27 is recorded before the job runs: its output region gets a result first. A job whose
        // prepass never arrived in time failed too; a wait cut short by shutdown is not counted.
        if (gpu_ready || !p->npu_stop) {
            exec_fail_run = exec_ok ? 0u : exec_fail_run + 1u;
            const int has_out = p->npu_stop ? 0 : f411_npu_settle_out(p, slot, seq, epoch, gpu_ready && p->npu_qnn, exec_ok);
            if (!exec_ok) {
                const uint32_t n = __atomic_add_fetch(&p->npu_jobs_failed, 1u, __ATOMIC_RELAXED);
                if ((n & (n - 1u)) == 0u) {
                    F411_LOGW("FSR 4.1.1 Full NPU job %u %s (%u failed so far); its slot holds %s", seq,
                              gpu_ready ? "failed" : "timed out", n, has_out ? "an earlier result" : "no finished result");
                }
            }
            if (exec_fail_run == F411_NPU_FAIL_MAX) {
                snprintf(p->npu_fail_reason, sizeof p->npu_fail_reason, "npu_exec_failed");
                F411_LOGW("FSR 4.1.1 Full NPU job failed or timed out %u times in a row — GPU DP4a path takes over",
                          exec_fail_run);
                __atomic_store_n(&p->npu_init_state, -1, __ATOMIC_RELEASE);
            }
        }

        // ALWAYS signal E2 in sync mode (even on a failed job or timeout) so the GPU can never deadlock.
        if (is_sync && p->ev_e2[slot] && p->vk.SetEvent) {
            p->vk.SetEvent(p->vk.device, p->ev_e2[slot]);
        }
        // Always, also after a timeout, so the next frame's GPU wait on it cannot hang.
        if (p->ev_done[slot] && p->vk.SetEvent) {
            p->vk.SetEvent(p->vk.device, p->ev_done[slot]);
        }

        pthread_mutex_lock(&p->npu_mu);
        p->npu_slot_ok[slot] = exec_ok;
        p->npu_slot_done[slot] = 1;
        pthread_cond_broadcast(&p->npu_done_cv);
        pthread_mutex_unlock(&p->npu_mu);
    }
    return NULL;
}

static void f411_ensure_npu_started(WlFsr411FullGpu *p) {
    int expected = 0;
    if (__atomic_compare_exchange_n(&p->npu_init_state, &expected, 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        if (pthread_create(&p->npu_init_thr, NULL, f411_npu_init_worker, p) == 0) {
            p->npu_init_thr_started = 1;
        } else {
            __atomic_store_n(&p->npu_init_state, -1, __ATOMIC_RELEASE);
        }
    }
}

// Undoes the NPU buffer import (AHB, dma-buf or staging) of a bind that does not complete.
static void f411_release_npu_ahb(WlFsr411FullGpu *p) {
    const WlVkDispatch *vk = &p->vk;
    if (p->npu_ahb_staging && p->npu_ahb_mapped && p->npu_ahb_mem) vk->UnmapMemory(vk->device, p->npu_ahb_mem);
    if (p->npu_ahb_buf) vk->DestroyBuffer(vk->device, p->npu_ahb_buf, NULL);
    if (p->npu_ahb_mem) vk->FreeMemory(vk->device, p->npu_ahb_mem, NULL);
    p->npu_ahb_buf = VK_NULL_HANDLE;
    p->npu_ahb_mem = VK_NULL_HANDLE;
    p->npu_ahb_addr = 0;
    p->npu_ahb_mapped = NULL;
    p->npu_ahb_staging = 0;
}

static int f411_bind_npu_vk_resources(WlFsr411FullGpu *p) {
    if (p->npu_vk_bound) return 1;
    if (!p->npu_qnn) return 0;
    const WlVkDispatch *vk = &p->vk;

    // 1. Try true zero-copy AHardwareBuffer import into Vulkan with BDA!
    void *ahb = wl_fsr4_qnn_ahb(p->npu_qnn);
    int zc_ok = 0;
    if (ahb && vk->has_ext_ahb && vk->GetAndroidHardwareBufferPropertiesANDROID && vk->GetBufferDeviceAddress) {
        VkAndroidHardwareBufferPropertiesANDROID ahbp = {
            .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID,
        };
        if (vk->GetAndroidHardwareBufferPropertiesANDROID(vk->device, (const struct AHardwareBuffer *)ahb, &ahbp) == VK_SUCCESS &&
            ahbp.allocationSize >= WL_FSR411_FULL_AHB_BYTES) {
            VkExternalMemoryBufferCreateInfo embci = {
                .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
                .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
            };
            VkBufferCreateInfo bci = {
                .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                .pNext = &embci,
                .size = WL_FSR411_FULL_AHB_BYTES,
                .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT |
                         VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
            };
            VkBuffer abuf = VK_NULL_HANDLE;
            if (vk->CreateBuffer(vk->device, &bci, NULL, &abuf) == VK_SUCCESS) {
                VkMemoryRequirements mr;
                vk->GetBufferMemoryRequirements(vk->device, abuf, &mr);
                uint32_t valid_bits = mr.memoryTypeBits & ahbp.memoryTypeBits;
                if (!valid_bits) valid_bits = ahbp.memoryTypeBits;
                uint32_t mt = f411_pick_mem(&p->memp, valid_bits, 0u);
                if (mt != UINT32_MAX) {
                    VkMemoryAllocateFlagsInfo afi = {
                        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO,
                        .flags = VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT,
                    };
                    VkMemoryDedicatedAllocateInfo dai = {
                        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                        .pNext = &afi,
                        .buffer = abuf,
                    };
                    VkImportAndroidHardwareBufferInfoANDROID iahi = {
                        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID,
                        .pNext = &dai,
                        .buffer = (struct AHardwareBuffer *)ahb,
                    };
                    VkMemoryAllocateInfo mai = {
                        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                        .pNext = &iahi,
                        .allocationSize = ahbp.allocationSize,
                        .memoryTypeIndex = mt,
                    };
                    VkDeviceMemory amem = VK_NULL_HANDLE;
                    if (vk->AllocateMemory(vk->device, &mai, NULL, &amem) == VK_SUCCESS) {
                        if (vk->BindBufferMemory(vk->device, abuf, amem, 0) == VK_SUCCESS) {
                            VkBufferDeviceAddressInfo bdi = { VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO, NULL, abuf };
                            p->npu_ahb_buf = abuf;
                            p->npu_ahb_mem = amem;
                            p->npu_ahb_addr = vk->GetBufferDeviceAddress(vk->device, &bdi);
                            p->npu_ahb_staging = 0;
                            zc_ok = 1;
                            F411_LOGI("FSR 4.1.1 Full NPU bound TRUE ZERO-COPY AHB (addr=0x%llx, %u B, 0 copies)!",
                                      (unsigned long long)p->npu_ahb_addr, WL_FSR411_FULL_AHB_BYTES);
                        } else {
                            vk->FreeMemory(vk->device, amem, NULL);
                        }
                    }
                }
                if (!zc_ok) vk->DestroyBuffer(vk->device, abuf, NULL);
            }
        }
    }

#ifdef DD_UPSCALE_NO_ANDROID
    // 1b. DroidDeck-Proton (glibc): the NPU helper's shared buffer comes as a dma-buf fd. Same zero-copy layout.
    const int dfd = wl_fsr4_qnn_dmabuf_fd(p->npu_qnn);
    if (!zc_ok && dfd >= 0 && vk->has_ext_dmabuf && vk->GetBufferDeviceAddress) {
        VkExternalMemoryBufferCreateInfo embci = {
            .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
            .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
        };
        VkBufferCreateInfo bci = {
            .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
            .pNext = &embci,
            .size = WL_FSR411_FULL_AHB_BYTES,
            .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT |
                     VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        };
        VkBuffer abuf = VK_NULL_HANDLE;
        if (vk->CreateBuffer(vk->device, &bci, NULL, &abuf) == VK_SUCCESS) {
            VkMemoryAllocateFlagsInfo afi = {
                .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO,
                .flags = VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT,
            };
            VkMemoryDedicatedAllocateInfo dai = {
                .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                .pNext = &afi,
                .buffer = abuf,
            };
            VkDeviceMemory amem = VK_NULL_HANDLE;
            if (wl_vk_import_dmabuf(vk, dfd, WL_FSR411_FULL_AHB_BYTES, abuf, &dai, &amem) == VK_SUCCESS) {
                if (vk->BindBufferMemory(vk->device, abuf, amem, 0) == VK_SUCCESS) {
                    VkBufferDeviceAddressInfo bdi = { VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO, NULL, abuf };
                    p->npu_ahb_buf = abuf;
                    p->npu_ahb_mem = amem;
                    p->npu_ahb_addr = vk->GetBufferDeviceAddress(vk->device, &bdi);
                    p->npu_ahb_staging = 0;
                    zc_ok = 1;
                    F411_LOGI("FSR 4.1.1 Full NPU bound ZERO-COPY dma-buf from DroidDeck's NPU helper (addr=0x%llx, %u B)",
                              (unsigned long long)p->npu_ahb_addr, WL_FSR411_FULL_AHB_BYTES);
                } else {
                    vk->FreeMemory(vk->device, amem, NULL);
                }
            }
            if (!zc_ok) {
                vk->DestroyBuffer(vk->device, abuf, NULL);
                F411_LOGW("FSR 4.1.1 Full NPU: the NPU helper's buffer did not import; copying through the CPU instead");
            }
        }
    }
#endif

    // 2. Fallback: HOST_VISIBLE | HOST_COHERENT Vulkan BDA staging buffer
    if (!zc_ok) {
        F411Buf tmp;
        if (!f411_make_buf(p, WL_FSR411_FULL_AHB_BYTES,
                           VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                           VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                           1, 1, &tmp)) {
            F411_LOGE("Failed to allocate FSR 4.1.1 Full NPU staging buffer");
            return 0;
        }
        p->npu_ahb_buf = tmp.buf;
        p->npu_ahb_mem = tmp.mem;
        p->npu_ahb_addr = tmp.addr;
        p->npu_ahb_mapped = (uint8_t *)tmp.mapped;
        p->npu_ahb_staging = 1;
        memset(p->npu_ahb_mapped, 0, WL_FSR411_FULL_AHB_BYTES);
        F411_LOGW("FSR 4.1.1 Full NPU using HOST_COHERENT BDA staging fallback");
    }

    if (!f411_make_buf(p, 16u, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                       VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                       0, 1, &p->npu_retire_buf)) {
        f411_release_npu_ahb(p);
        return 0;
    }
    memset(p->npu_retire_buf.mapped, 0, 16u);

    if (vk->CreateEvent) {
        VkEventCreateInfo eci = { VK_STRUCTURE_TYPE_EVENT_CREATE_INFO };
        for (int s = 0; s < 2; s++) {
            vk->CreateEvent(vk->device, &eci, NULL, &p->ev_e1[s]);
            vk->CreateEvent(vk->device, &eci, NULL, &p->ev_e2[s]);
            vk->CreateEvent(vk->device, &eci, NULL, &p->ev_done[s]);
        }
    }
    p->gpu_wait = dd_upscale_npu_gpu_wait() && vk->CmdWaitEvents && vk->CmdResetEvent && vk->SetEvent &&
                  p->ev_done[0] && p->ev_done[1];
    F411_LOGI("FSR 4.1.1 Full NPU async wait: %s", p->gpu_wait ? "GPU, next frame" : "CPU, recording thread");

    if (!p->npu_thr_started) {
        if (pthread_create(&p->npu_thr, NULL, f411_npu_exec_worker, p) == 0) {
            p->npu_thr_started = 1;
        }
    }
    if (!p->npu_thr_started) {
        // Without the worker nothing runs NPU jobs or sets their events: undo the bind and stay on the GPU.
        for (int s = 0; s < 2; s++) {
            if (vk->DestroyEvent) {
                if (p->ev_e1[s]) vk->DestroyEvent(vk->device, p->ev_e1[s], NULL);
                if (p->ev_e2[s]) vk->DestroyEvent(vk->device, p->ev_e2[s], NULL);
                if (p->ev_done[s]) vk->DestroyEvent(vk->device, p->ev_done[s], NULL);
            }
            p->ev_e1[s] = p->ev_e2[s] = p->ev_done[s] = VK_NULL_HANDLE;
        }
        p->gpu_wait = 0;
        f411_free_buf(p, &p->npu_retire_buf);
        f411_release_npu_ahb(p);
        snprintf(p->npu_fail_reason, sizeof p->npu_fail_reason, "npu_worker_thread_failed");
        F411_LOGW("FSR 4.1.1 Full NPU worker thread failed to start — GPU DP4a path remains active");
        __atomic_store_n(&p->npu_init_state, -1, __ATOMIC_RELEASE);
        return 0;
    }

    p->npu_vk_bound = 1;
    return 1;
}

// Creates descriptor slot s (constants + 3 descriptor buffers). NULL on success, else the failure reason.
static const char *f411_make_desc_slot(WlFsr411FullGpu *p, uint32_t s) {
    VkMemoryPropertyFlags host = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    if (!f411_make_buf(p, F411_CONST_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                       host, 1, 1, &p->const_buf[s])) {
        return "411_const_fail";
    }
    for (int i = 0; i < 3; i++) {
        VkBufferUsageFlags u = (i == 0) ? VK_BUFFER_USAGE_SAMPLER_DESCRIPTOR_BUFFER_BIT_EXT
                                        : VK_BUFFER_USAGE_RESOURCE_DESCRIPTOR_BUFFER_BIT_EXT;
        if (!f411_make_buf(p, p->dsl_sizes[i] ? p->dsl_sizes[i] : 4096u, u, host, 1, 1, &p->desc_buf[s][i])) {
            return "411_desc_fail";
        }
        memset(p->desc_buf[s][i].mapped, 0, (size_t)p->desc_buf[s][i].size);
    }
    f411_write_buf_desc(p, (int)s, 11u, &p->scratch_buf);
    f411_write_buf_desc(p, (int)s, 62u, &p->scratch_buf);
    p->last_preset_slot[s] = -1;
    return NULL;
}

// Takes a pre/post descriptor slot pair whose last recording is done (never one the game can still run), growing up
// to F411_DESC_SLOTS_MAX slots when every pair is in use. -1 = none free: the caller falls back for this frame, and
// *why says whether every pair was in use or the new pair could not be made.
static int f411_acquire_pair(WlFsr411FullGpu *p, WlRetireToken tok, const char **why) {
    uint32_t npairs = p->ndesc / 2u;
    for (uint32_t n = 0; n < npairs; n++) {
        uint32_t k = (p->pair_idx + n) % npairs;
        if (wl_retire_done(p->vk.retire, p->pair_tok[k])) {
            p->pair_idx = (k + 1u) % npairs;
            p->pair_tok[k] = tok;
            return (int)k;
        }
    }
    *why = "411_slots_busy";
    if (p->ndesc < F411_DESC_SLOTS_MAX) {
        uint32_t s = p->ndesc;
        const char *err = f411_make_desc_slot(p, s);
        if (!err) err = f411_make_desc_slot(p, s + 1u);
        if (!err) {
            p->ndesc += 2u;
            p->pair_idx = 0u;
            p->pair_tok[s / 2u] = tok;
            return (int)(s / 2u);
        }
        *why = err;
        for (uint32_t i = s; i < s + 2u; i++) {
            f411_free_buf(p, &p->const_buf[i]);
            for (int j = 0; j < 3; j++) f411_free_buf(p, &p->desc_buf[i][j]);
        }
    }
    return -1;
}

WlFsr411FullGpu *wl_fsr411_full_gpu_create(const WlVkDispatch *vk, const char *fsr4_dir, const char *power_mode) {
    if (!vk || !vk->device || !fsr4_dir) return NULL;
    WlFsr411FullGpu *p = (WlFsr411FullGpu *)calloc(1, sizeof *p);
    if (!p) return NULL;
    p->vk = *vk;
    snprintf(p->dir, sizeof p->dir, "%s", fsr4_dir);
    snprintf(p->power_mode, sizeof p->power_mode, "%s", (power_mode && *power_mode) ? power_mode : "balanced");
    p->last_preset = -1;
    for (uint32_t i = 0; i < F411_DESC_SLOTS_MAX; i++) p->last_preset_slot[i] = -1;
    pthread_mutex_init(&p->npu_mu, NULL);
    pthread_cond_init(&p->npu_cv, NULL);
    pthread_cond_init(&p->npu_done_cv, NULL);
    wl_gpu_timer_init(&p->timer, vk);

    if (!vk->has_desc_buf || !vk->has_mut_desc || !vk->has_bda || !vk->has_f16 || !vk->has_i8 ||
        !vk->has_int_dot || !vk->has_compute_derivs || !vk->has_sync2 ||
        !vk->GetDescriptorSetLayoutSizeEXT || !vk->GetDescriptorEXT ||
        !vk->CmdBindDescriptorBuffersEXT || !vk->CmdSetDescriptorBufferOffsetsEXT ||
        !vk->CmdBindDescriptorBufferEmbeddedSamplersEXT || !vk->CmdPipelineBarrier2) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "missing_vk_db_%d_i8_%d_dot_%d_deriv_%d",
                 vk->has_desc_buf, vk->has_i8, vk->has_int_dot, vk->has_compute_derivs);
        F411_LOGW("FSR 4.1.1 Full unavailable on this driver (%s) — will fall back to FSR 4.1.2 Lite / FSR 3.1",
                  p->fail_reason);
        return p;
    }

    vk->GetPhysicalDeviceMemoryProperties(vk->phys_dev, &p->memp);
    memset(&p->db_props, 0, sizeof p->db_props);
    p->db_props.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_BUFFER_PROPERTIES_EXT;
    VkPhysicalDeviceProperties2 p2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &p->db_props };
    vk->GetPhysicalDeviceProperties2(vk->phys_dev, &p2);

    size_t m = p->db_props.uniformBufferDescriptorSize;
    if (p->db_props.storageBufferDescriptorSize > m) m = p->db_props.storageBufferDescriptorSize;
    if (p->db_props.sampledImageDescriptorSize > m) m = p->db_props.sampledImageDescriptorSize;
    if (p->db_props.storageImageDescriptorSize > m) m = p->db_props.storageImageDescriptorSize;
    if (p->db_props.uniformTexelBufferDescriptorSize > m) m = p->db_props.uniformTexelBufferDescriptorSize;
    if (p->db_props.storageTexelBufferDescriptorSize > m) m = p->db_props.storageTexelBufferDescriptorSize;
    p->mut_stride = m;

    VkSamplerCreateInfo sci = {
        .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
        .magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR,
        .mipmapMode = VK_SAMPLER_MIPMAP_MODE_LINEAR,
        .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .maxAnisotropy = 16.0f,
        .compareOp = VK_COMPARE_OP_NEVER,
        .maxLod = 1e30f,
        .borderColor = VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK,
    };
    if (vk->CreateSampler(vk->device, &sci, NULL, &p->sampler) != VK_SUCCESS) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_sampler_fail"); return p;
    }

    VkDescriptorBindingFlags var_flag = VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT;
    VkDescriptorSetLayoutBinding b0 = { 0, VK_DESCRIPTOR_TYPE_SAMPLER, F411_DESC_COUNT, VK_SHADER_STAGE_COMPUTE_BIT, NULL };
    VkDescriptorSetLayoutBindingFlagsCreateInfo bf0 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO, NULL, 1, &var_flag
    };
    VkDescriptorSetLayoutCreateInfo d0 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, &bf0,
        VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT, 1, &b0
    };

    static const VkDescriptorType k_mut_types[6] = {
        VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
        VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER,
        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
        VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER
    };
    VkMutableDescriptorTypeListEXT ml = { 6, k_mut_types };

    VkDescriptorSetLayoutBinding b1[2] = {
        { 0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 4, VK_SHADER_STAGE_COMPUTE_BIT, NULL },
        { 1, VK_DESCRIPTOR_TYPE_MUTABLE_EXT, F411_DESC_COUNT, VK_SHADER_STAGE_COMPUTE_BIT, NULL },
    };
    VkDescriptorBindingFlags bf1_vals[2] = { 0, var_flag };
    VkMutableDescriptorTypeListEXT ml1[2] = { { 0, NULL }, ml };
    VkMutableDescriptorTypeCreateInfoEXT mi1 = {
        VK_STRUCTURE_TYPE_MUTABLE_DESCRIPTOR_TYPE_CREATE_INFO_EXT, NULL, 2, ml1
    };
    VkDescriptorSetLayoutBindingFlagsCreateInfo bf1 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO, &mi1, 2, bf1_vals
    };
    VkDescriptorSetLayoutCreateInfo d1 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, &bf1,
        VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT, 2, b1
    };

    VkMutableDescriptorTypeCreateInfoEXT mi2 = {
        VK_STRUCTURE_TYPE_MUTABLE_DESCRIPTOR_TYPE_CREATE_INFO_EXT, NULL, 1, &ml
    };
    VkDescriptorSetLayoutBindingFlagsCreateInfo bf2 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO, &mi2, 1, &var_flag
    };
    VkDescriptorSetLayoutBinding b2 = { 0, VK_DESCRIPTOR_TYPE_MUTABLE_EXT, F411_DESC_COUNT, VK_SHADER_STAGE_COMPUTE_BIT, NULL };
    VkDescriptorSetLayoutCreateInfo d2 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, &bf2,
        VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT, 1, &b2
    };

    VkDescriptorSetLayoutBinding b3 = { 0, VK_DESCRIPTOR_TYPE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, &p->sampler };
    VkDescriptorSetLayoutCreateInfo d3 = {
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, NULL,
        VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT | VK_DESCRIPTOR_SET_LAYOUT_CREATE_EMBEDDED_IMMUTABLE_SAMPLERS_BIT_EXT,
        1, &b3
    };
    if (vk->CreateDescriptorSetLayout(vk->device, &d0, NULL, &p->dsl[0]) != VK_SUCCESS ||
        vk->CreateDescriptorSetLayout(vk->device, &d1, NULL, &p->dsl[1]) != VK_SUCCESS ||
        vk->CreateDescriptorSetLayout(vk->device, &d2, NULL, &p->dsl[2]) != VK_SUCCESS ||
        vk->CreateDescriptorSetLayout(vk->device, &d3, NULL, &p->dsl[3]) != VK_SUCCESS) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_dsl_fail"); return p;
    }

    for (int i = 0; i < 3; i++) {
        vk->GetDescriptorSetLayoutSizeEXT(vk->device, p->dsl[i], &p->dsl_sizes[i]);
        uint32_t bind = (i == 1) ? 1u : 0u;
        if (vk->GetDescriptorSetLayoutBindingOffsetEXT)
            vk->GetDescriptorSetLayoutBindingOffsetEXT(vk->device, p->dsl[i], bind, &p->dsl_offs[i]);
        VkDeviceSize align = p->db_props.descriptorBufferOffsetAlignment ? p->db_props.descriptorBufferOffsetAlignment : 64u;
        p->dsl_sizes[i] = (p->dsl_sizes[i] + align - 1u) / align * align;
    }

    VkPushConstantRange pcr = { VK_SHADER_STAGE_COMPUTE_BIT, 0, 16 };
    VkPipelineLayoutCreateInfo plci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount = 4, .pSetLayouts = p->dsl,
        .pushConstantRangeCount = 1, .pPushConstantRanges = &pcr,
    };
    if (vk->CreatePipelineLayout(vk->device, &plci, NULL, &p->pipe_lay) != VK_SUCCESS) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_pl_fail"); return p;
    }

    if (!f411_make_buf(p, F411_SCRATCH_BYTES,
                       VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                       VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, 1, 0, &p->scratch_buf)) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_scratch_fail"); return p;
    }
    for (uint32_t s = 0; s < F411_DESC_SLOTS; s++) {
        const char *err = f411_make_desc_slot(p, s);
        if (err) {
            snprintf(p->fail_reason, sizeof p->fail_reason, "%s", err); return p;
        }
    }
    p->ndesc = F411_DESC_SLOTS;

    VkImageUsageFlags rw = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT |
                           VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    if (!f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R16G16B16A16_SFLOAT, rw, &p->img_hist) ||
        !f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R16G16B16A16_SFLOAT, rw, &p->img_reproj) ||
        !f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R8G8B8A8_UNORM, rw, &p->img_recurrent) ||
        !f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R16G16B16A16_SFLOAT, rw, &p->img_out) ||
        !f411_make_img(p, 2u, 1u, VK_FORMAT_R32_SFLOAT, rw, &p->img_exp_out) ||
        !f411_make_img(p, 1u, 1u, VK_FORMAT_R32_UINT, rw, &p->img_exp_at) ||
        !f411_make_img(p, f411_div_up(F411_UW, 16u), f411_div_up(F411_UH, 16u), VK_FORMAT_R32_SFLOAT, rw, &p->img_exp_mip)) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_img_fail"); return p;
    }

    p->ready = 1;
    p->need_reset = 1;
    return p;
}

void wl_fsr411_full_gpu_reset(WlFsr411FullGpu *p) {
    if (!p) return;
    p->need_reset = 1;
    p->have_prev_j = 0;
    p->npu_slot_meta_valid[0] = 0;
    p->npu_slot_meta_valid[1] = 0;
}

void wl_fsr411_full_gpu_release_sync_events(WlFsr411FullGpu *p) {
    if (!p) return;
    p->npu_stop = 1;
    if (p->vk.SetEvent) {
        for (int s = 0; s < 2; s++) {
            if (p->ev_e2[s]) p->vk.SetEvent(p->vk.device, p->ev_e2[s]);
            if (p->ev_done[s]) p->vk.SetEvent(p->vk.device, p->ev_done[s]);
        }
    }
}

int wl_fsr411_full_gpu_is_ready(const WlFsr411FullGpu *p) { return p && p->ready; }
int wl_fsr411_full_gpu_is_npu_ready(const WlFsr411FullGpu *p) {
    return p && p->ready && __atomic_load_n(&p->npu_init_state, __ATOMIC_ACQUIRE) == 2;
}
const char *wl_fsr411_full_gpu_npu_state(const WlFsr411FullGpu *p) {
    if (!p) return "standby";
    int st = __atomic_load_n(&p->npu_init_state, __ATOMIC_ACQUIRE);
    if (st == 2) return "ready";
    if (st == 1) return "compiling";
    if (st < 0) return p->npu_fail_reason[0] ? p->npu_fail_reason : "failed";
    return "standby";
}
const char *wl_fsr411_full_gpu_fail_reason(const WlFsr411FullGpu *p) {
    return (p && p->fail_reason[0]) ? p->fail_reason : "ok";
}

static VkImageView f411_get_view(WlFsr411FullGpu *p, VkImage img, VkFormat fmt, VkImageAspectFlags asp, WlRetireToken tok) {
    for (int i = 0; i < p->vcache_n; i++) {
        if (p->vcache[i].img == img && p->vcache[i].fmt == fmt && p->vcache[i].aspect == asp) {
            if (tok > p->vcache[i].tok) p->vcache[i].tok = tok;
            return p->vcache[i].view;
        }
    }
    // Full cache: replace the entry with the oldest token once every recording up to it is done (then no recording
    // can use its view). Otherwise keep all views and decline: the caller falls back for this frame.
    int victim = -1;
    if (p->vcache_n >= (int)F411_VIEW_CACHE) {
        victim = 0;
        for (int i = 1; i < p->vcache_n; i++) {
            if (p->vcache[i].tok < p->vcache[victim].tok) victim = i;
        }
        if (!wl_retire_done_through(p->vk.retire, p->vcache[victim].tok)) return VK_NULL_HANDLE;
    }
    VkImageViewCreateInfo ci = {
        VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, NULL, 0, img, VK_IMAGE_VIEW_TYPE_2D, fmt,
        {0,0,0,0}, { asp, 0, 1, 0, 1 }
    };
    VkImageView v = VK_NULL_HANDLE;
    if (p->vk.CreateImageView(p->vk.device, &ci, NULL, &v) != VK_SUCCESS) return VK_NULL_HANDLE;
    if (victim >= 0) {
        wl_retire_defer_destroy(p->vk.retire, p->vcache[victim].tok, WL_RETIRE_IMAGE_VIEW,
                                (uint64_t)(uintptr_t)p->vcache[victim].view);
        p->vcache[victim] = (F411ViewEnt){ img, fmt, asp, v, tok };
    } else {
        p->vcache[p->vcache_n++] = (F411ViewEnt){ img, fmt, asp, v, tok };
    }
    return v;
}

void wl_fsr411_full_gpu_forget_image(WlFsr411FullGpu *p, VkImage img) {
    if (!p || img == VK_NULL_HANDLE) return;
    for (int i = 0; i < p->vcache_n;) {
        if (p->vcache[i].img == img) {
            wl_retire_defer_destroy(p->vk.retire, p->vcache[i].tok, WL_RETIRE_IMAGE_VIEW,
                                    (uint64_t)(uintptr_t)p->vcache[i].view);
            p->vcache[i] = p->vcache[--p->vcache_n];
        } else {
            i++;
        }
    }
}

static void f411_img_bar2(WlFsr411FullGpu *p, VkCommandBuffer cb, VkImage img, VkImageAspectFlags asp,
                          VkImageLayout oldL, VkImageLayout newL,
                          VkPipelineStageFlags2 srcS, VkAccessFlags2 srcA,
                          VkPipelineStageFlags2 dstS, VkAccessFlags2 dstA) {
    VkImageMemoryBarrier2 b = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
        .srcStageMask = srcS, .srcAccessMask = srcA,
        .dstStageMask = dstS, .dstAccessMask = dstA,
        .oldLayout = oldL, .newLayout = newL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img, .subresourceRange = { asp, 0, 1, 0, 1 },
    };
    VkDependencyInfo dep = { VK_STRUCTURE_TYPE_DEPENDENCY_INFO, NULL, 0, 0, NULL, 0, NULL, 1, &b };
    p->vk.CmdPipelineBarrier2(cb, &dep);
}

static void f411_mem_bar2(WlFsr411FullGpu *p, VkCommandBuffer cb,
                          VkPipelineStageFlags2 srcS, VkAccessFlags2 srcA,
                          VkPipelineStageFlags2 dstS, VkAccessFlags2 dstA) {
    VkMemoryBarrier2 mb = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2,
        .srcStageMask = srcS, .srcAccessMask = srcA,
        .dstStageMask = dstS, .dstAccessMask = dstA,
    };
    VkDependencyInfo dep = { VK_STRUCTURE_TYPE_DEPENDENCY_INFO, NULL, 0, 1, &mb, 0, NULL, 0, NULL };
    p->vk.CmdPipelineBarrier2(cb, &dep);
}

static void f411_buf_bar2(WlFsr411FullGpu *p, VkCommandBuffer cb, VkBuffer buf,
                          VkDeviceSize offset, VkDeviceSize size,
                          VkPipelineStageFlags2 srcS, VkAccessFlags2 srcA,
                          VkPipelineStageFlags2 dstS, VkAccessFlags2 dstA) {
    VkBufferMemoryBarrier2 bb = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2,
        .srcStageMask = srcS, .srcAccessMask = srcA,
        .dstStageMask = dstS, .dstAccessMask = dstA,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .buffer = buf, .offset = offset, .size = size,
    };
    VkDependencyInfo dep = {
        .sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO,
        .bufferMemoryBarrierCount = 1,
        .pBufferMemoryBarriers = &bb,
    };
    p->vk.CmdPipelineBarrier2(cb, &dep);
}

static void f411_compute_bar2(WlFsr411FullGpu *p, VkCommandBuffer cb) {
    f411_mem_bar2(p, cb,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT);
}

static VkImageAspectFlags f411_dep_asp(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_D16_UNORM_S8_UINT:
        case VK_FORMAT_D24_UNORM_S8_UINT:
        case VK_FORMAT_D32_SFLOAT_S8_UINT:
            return VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        default:
            return VK_IMAGE_ASPECT_DEPTH_BIT;
    }
}

static void f411_ensure_color_copy(WlFsr411FullGpu *p, VkCommandBuffer cb, int s, VkFormat fmt, uint32_t rw, uint32_t rh,
                                   WlRetireToken tok) {
    if (p->npu_color_copy[s].img && p->npu_color_copy[s].fmt == fmt &&
        p->npu_color_copy[s].w == rw && p->npu_color_copy[s].h == rh) {
        if (tok > p->npu_color_tok[s]) p->npu_color_tok[s] = tok;
        return;
    }
    // The old copy may still be read by a recording the game can run (a render size change): release it once done.
    F411Img *old = &p->npu_color_copy[s];
    WlRetireToken otok = p->npu_color_tok[s];
    p->npu_color_tok[s] = tok;
    if (old->view) wl_retire_defer_destroy(p->vk.retire, otok, WL_RETIRE_IMAGE_VIEW, (uint64_t)(uintptr_t)old->view);
    if (old->img) wl_retire_defer_destroy(p->vk.retire, otok, WL_RETIRE_IMAGE, (uint64_t)(uintptr_t)old->img);
    if (old->mem) wl_retire_defer_destroy(p->vk.retire, otok, WL_RETIRE_MEMORY, (uint64_t)(uintptr_t)old->mem);
    memset(old, 0, sizeof *old);
    if (f411_make_img(p, rw, rh, fmt, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, &p->npu_color_copy[s])) {
        f411_img_bar2(p, cb, p->npu_color_copy[s].img, VK_IMAGE_ASPECT_COLOR_BIT,
                      VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_NONE, 0,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    }
}

static void f411_write_frame_descs(WlFsr411FullGpu *p, int slot, VkImageView vcol, VkImageView vdep, VkImageView vmv,
                                   VkImageView vpost_col, VkImageView vout_target,
                                   VkDeviceAddress scratch_addr, VkDeviceSize scratch_sz,
                                   const F411Preset *pr, int preset) {
    if (p->last_preset_slot[slot] != preset) {
        f411_write_buf_desc(p, slot, 30u, &pr->init_buf);
        p->last_preset_slot[slot] = preset;
    }
    f411_write_buf_desc_addr(p, slot, 11u, scratch_addr, scratch_sz);
    f411_write_buf_desc_addr(p, slot, 62u, scratch_addr, scratch_sz);
    f411_write_img_desc(p, slot, 12u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_hist.view);
    f411_write_img_desc(p, slot, 13u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vmv);
    f411_write_img_desc(p, slot, 14u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vdep);
    f411_write_img_desc(p, slot, 15u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);
    f411_write_img_desc(p, slot, 16u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_recurrent.view);
    f411_write_img_desc(p, slot, 29u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_exp_out.view);
    f411_write_img_desc(p, slot, 3u,  VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_reproj.view);
    f411_write_img_desc(p, slot, 66u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vpost_col);
    f411_write_img_desc(p, slot, 72u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_reproj.view);
    f411_write_img_desc(p, slot, 80u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_exp_out.view);
    f411_write_img_desc(p, slot, 52u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_hist.view);
    f411_write_img_desc(p, slot, 53u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, vout_target);
    f411_write_img_desc(p, slot, 57u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_recurrent.view);
    f411_write_img_desc(p, slot, 90u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_at.view);
    f411_write_img_desc(p, slot, 91u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_mip.view);
    f411_write_img_desc(p, slot, 92u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_out.view);
    f411_write_img_desc(p, slot, 93u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);
}

int wl_fsr411_full_gpu_dispatch(WlFsr411FullGpu *p, VkCommandBuffer cb,
                                const WlFsr4FrameDesc *frame,
                                VkImage color_img, VkFormat color_fmt,
                                VkImage depth_img, VkFormat depth_fmt,
                                VkImage motion_img, VkFormat motion_fmt,
                                VkImage exp_img, VkFormat exp_fmt,
                                VkImage out_img, VkFormat out_fmt, VkImageUsageFlags out_usage,
                                uint32_t ow, uint32_t oh,
                                int use_npu, int npu_sync, float sharpness,
                                int *out_used_npu,
                                uint32_t *out_gpu_us,
                                uint32_t *out_htp_us,
                                uint64_t *out_dispatches,
                                const char **out_reason) {
    if (out_used_npu) *out_used_npu = 0;
    if (!p || !p->ready || !frame || !color_img || !depth_img || !motion_img || !out_img) {
        if (out_reason) *out_reason = (p && p->fail_reason[0]) ? p->fail_reason : "411_full_unavailable";
        return 0;
    }
    uint32_t rw = frame->render_w, rh = frame->render_h;
    if (rw < 320u || rh < 180u || rw > F411_UW || rh > F411_UH) {
        if (out_reason) *out_reason = "411_full_res_unsupported";
        return 0;
    }
    // The output is written as ow x oh at the output origin (as Lite). The D3D11 NGX bridge passes the backing width as
    // the output size even with a non-zero origin, so keep the rectangle inside the image. Display-resolution motion
    // vectors and the preset's scale ratio stay with the size the frame gave: the cut does not change them.
    const uint32_t frame_ow = ow, frame_oh = oh;
    uint32_t bw = 0, bh = 0;
    const uint32_t ox = frame->output.subrect_x, oy = frame->output.subrect_y;
    if (!wl_fsr4_lookup_image_info(p->vk.device, out_img, NULL, &bw, &bh, NULL) && frame->api_source == WLFSR4_API_NGX_DX11) {
        // Not in the layer's table (it tracks a limited number): the D3D11 NGX bridge sends the image's own extent
        // (DXVK's create info) with the frame.
        bw = frame->output.width;
        bh = frame->output.height;
    }
    if (bw && bh) {
        if (ox >= bw || oy >= bh) {
            if (out_reason) *out_reason = "411_output_rect";
            return 0;
        }
        if (ow > bw - ox) ow = bw - ox;
        if (oh > bh - oy) oh = bh - oy;
    } else if (ox || oy) {
        // The extent is unknown, and a rectangle at a non-zero origin could reach past the edge: decline before
        // recording anything.
        if (out_reason) *out_reason = "411_output_rect_unknown";
        return 0;
    }

    // Lazily compile/load the FSR 4.1.1 Full Hexagon HTP NPU graph when NPU is requested
    int active_npu = 0;
    if (use_npu) {
        f411_ensure_npu_started(p);
        if (__atomic_load_n(&p->npu_init_state, __ATOMIC_ACQUIRE) == 2 && f411_bind_npu_vk_resources(p)) {
            active_npu = 1;
        }
    }
    // Sync alternates both ping-pong slots and needs every event. Without them run on the GPU, not Async.
    int use_sync = active_npu && npu_sync && p->vk.CmdSetEvent && p->vk.CmdWaitEvents &&
                   p->vk.SetEvent && p->vk.ResetEvent && p->vk.GetEventStatus &&
                   p->ev_e1[0] && p->ev_e1[1] && p->ev_e2[0] && p->ev_e2[1];
    if (active_npu && npu_sync && !use_sync) active_npu = 0;
    // A Sync frame records a GPU wait that only its own job releases, so the job's queue entry is taken before anything
    // is recorded (only this thread queues jobs, so the room stays). Recordings that ran 8 jobs ahead of the NPU leave
    // this frame to the GPU, with no wait recorded.
    int npu_q_full = 0;
    if (use_sync) {
        pthread_mutex_lock(&p->npu_mu);
        npu_q_full = p->npu_q_tail - p->npu_q_head >= 8u;
        pthread_mutex_unlock(&p->npu_mu);
        if (npu_q_full) use_sync = active_npu = 0;
    }
    // Async keeps each frame's color for the next frame's pass 27 with a transfer copy, which needs TRANSFER_SRC (a
    // native XeSS color input may be sampled only). Without it the GPU draws the frame with the NPU's preset, before
    // anything is recorded, and the Async slots keep their state. An image the layer does not track counts as
    // copyable, as in the bridge fallback: the table holds a limited number, and game images past it take the copy.
    int color_no_copy = 0;
    if (active_npu && !use_sync) {
        VkImageUsageFlags cu = 0u;
        if (wl_fsr4_lookup_image_info(p->vk.device, color_img, NULL, NULL, NULL, &cu) &&
            !(cu & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
            color_no_copy = 1;
            active_npu = 0;
            if (!p->color_no_copy_logged) {
                p->color_no_copy_logged = 1;
                F411_LOGI("FSR 4.1.1 Full Async: the color input has no TRANSFER_SRC, its frames run on the GPU");
            }
        }
    }
    // Pass 27 recorded before its job runs (Sync, GPU-wait Async) reads the job's output region whatever the job does.
    // Only once both slots held a result, so a failed job always has one to stand in; until then these frames queue
    // their jobs and wait as usual, and the GPU passes write the output.
    const int npu_out_ready = active_npu && __atomic_load_n(&p->npu_out_ready, __ATOMIC_ACQUIRE);

    wl_retire_poll(p->vk.retire);
    WlRetireToken tok = wl_retire_mark(p->vk.retire, cb);

    // NPU graph uses performance (1080p) weights; GPU mode selects quality or performance by ratio
    int preset = (active_npu || npu_q_full || color_no_copy) ? 1 : ((frame_ow * 10u >= rw * 18u) ? 1 : 0);
    if (!f411_load_preset(p, preset)) {
        if (!active_npu && f411_load_preset(p, preset ^ 1)) {
            preset ^= 1;
        } else {
            if (out_reason) *out_reason = p->fail_reason;
            return 0;
        }
    }
    F411Preset *pr = &p->presets[preset];

    VkImageView vcol = frame->color.vk_view ? (VkImageView)(uintptr_t)frame->color.vk_view
                                            : f411_get_view(p, color_img, color_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok);
    VkImageView vdep = frame->depth.vk_view ? (VkImageView)(uintptr_t)frame->depth.vk_view
                                            : f411_get_view(p, depth_img, depth_fmt, VK_IMAGE_ASPECT_DEPTH_BIT, tok);
    VkImageView vmv  = frame->motion.vk_view ? (VkImageView)(uintptr_t)frame->motion.vk_view
                                             : f411_get_view(p, motion_img, motion_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok);
    if (!vcol || !vdep || !vmv) {
        if (out_reason) *out_reason = "411_view_fail";
        return 0;
    }

    // Tier 1.1: Direct output write from pass-27 straight into game's out_img (skip CmdBlitImage!). Pass 27 writes
    // from texel (0,0), so a non-zero output origin takes the blit.
    int direct_out = (ow == F411_UW && oh == F411_UH &&
                      (out_usage & VK_IMAGE_USAGE_STORAGE_BIT) != 0u &&
                      f411_fmt_storage_ok(out_fmt) &&
                      frame->output.subrect_x == 0u && frame->output.subrect_y == 0u);
    VkImageView vout_target = p->img_out.view;
    if (direct_out) {
        VkImageView vdir = frame->output.vk_view ? (VkImageView)(uintptr_t)frame->output.vk_view
                                                 : f411_get_view(p, out_img, out_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok);
        if (vdir) {
            vout_target = vdir;
            if (!p->direct_out_logged) {
                p->direct_out_logged = 1;
                F411_LOGI("FSR 4.1.1 Full Tier 1.1 active: direct pass-27 output write -> game out_img (fmt=%d, 0 blit)", (int)out_fmt);
            }
        } else {
            direct_out = 0;
        }
    }
    // Otherwise the output is blitted, which needs TRANSFER_DST (a native XeSS output may lack it): decline before
    // recording anything, so the caller can try Lite and then its unsupported-output handling.
    VkImageUsageFlags known_usage = 0u;
    if (!direct_out && wl_fsr4_lookup_image_info(p->vk.device, out_img, NULL, NULL, NULL, &known_usage) &&
        !(known_usage & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        if (out_reason) *out_reason = "411_output_no_transfer";
        return 0;
    }

    // Nothing is recorded yet, so without a free slot pair this frame falls back and no pair a pending recording uses
    // changes.
    const char *pair_why = NULL;
    int pair = f411_acquire_pair(p, tok, &pair_why);
    if (pair < 0) {
        if (out_reason) *out_reason = pair_why;
        return 0;
    }

    uint32_t tslot = wl_gpu_timer_begin(&p->timer, &p->vk, cb);

    int first_imgs = !p->imgs_inited;
    int do_reset = first_imgs || p->need_reset || ((frame->flags & WLFSR4_FLAG_RESET) != 0) ||
                   (p->last_preset >= 0 && p->last_preset != preset);
    p->need_reset = 0;
    // A reset frame starts a new history epoch, and a result from before it never stands in for a failed job: Sync pass
    // 27 also waits until the other slot holds a finished result of this frame's epoch (after a reset the GPU passes
    // write the frames until then).
    const uint32_t epoch = p->npu_epoch + (do_reset ? 1u : 0u);
    p->npu_epoch = epoch;
    const int npu_post = npu_out_ready && (!use_sync || f411_npu_out_has(p, (int)(p->npu_frame_idx & 1u) ^ 1, epoch));

    int disp_res_mv = (frame->flags & WLFSR4_FLAG_DISPLAY_RES_MV) != 0;
    float mv_w = (float)(disp_res_mv ? frame_ow : rw);
    float mv_h = (float)(disp_res_mv ? frame_oh : rh);
    float mvsx = (frame->mv_scale_x != 0.0f ? frame->mv_scale_x : 1.0f) / mv_w;
    float mvsy = (frame->mv_scale_y != 0.0f ? frame->mv_scale_y : 1.0f) / mv_h;

    float jcx = 0.0f, jcy = 0.0f;
    if ((frame->flags & WLFSR4_FLAG_MV_JITTERED) && p->have_prev_j && !do_reset) {
        jcx = (p->prev_jx - frame->jitter_x) / (float)rw;
        jcy = (p->prev_jy - frame->jitter_y) / (float)rh;
    }
    p->prev_jx = frame->jitter_x; p->prev_jy = frame->jitter_y; p->have_prev_j = 1;

    float pe = (isfinite(frame->pre_exposure) && frame->pre_exposure > 1e-4f) ? frame->pre_exposure : 1.0f;
    float sh = sharpness;
    if (!isfinite(sh) || sh < 0.0f) sh = (isfinite(frame->sharpness) && frame->sharpness > 0.01f) ? frame->sharpness : 0.55f;
    if (sh > 1.0f) sh = 1.0f;

    // Tier 1.2: Skip pass-00 Auto-Exposure SPD when game gives ExposureTexture, custom pre_exposure, or LDR,
    // UNLESS per-game compatibility quirks explicitly force Auto-Exposure ON.
    int force_auto_exp = (frame->flags & WLFSR4_FLAG_AUTO_EXPOSURE) != 0u;
    int have_ext_exp  = !force_auto_exp && (exp_img != VK_NULL_HANDLE && exp_fmt != VK_FORMAT_UNDEFINED);
    // The texture is read with a blit, which needs TRANSFER_SRC (the NGX Vulkan bridge forwards it unchecked). Without
    // it the frame takes the fallback below as if no texture came: auto exposure for HDR without a custom
    // pre-exposure, else the default exposure. An image the layer does not track counts as readable, as in the bridge
    // fallback.
    if (have_ext_exp) {
        VkImageUsageFlags eu = 0u;
        if (wl_fsr4_lookup_image_info(p->vk.device, exp_img, NULL, NULL, NULL, &eu) &&
            !(eu & VK_IMAGE_USAGE_TRANSFER_SRC_BIT))
            have_ext_exp = 0;
    }
    int is_hdr        = (frame->flags & WLFSR4_FLAG_HDR) != 0u;
    int has_custom_pe = (isfinite(frame->pre_exposure) && frame->pre_exposure > 1e-4f && fabsf(frame->pre_exposure - 1.0f) > 1e-3f);
    int run_spd       = force_auto_exp || !(have_ext_exp || !is_hdr || has_custom_pe);

    F411Consts k;
    memset(&k, 0, sizeof k);
    k.inv_size[0] = 1.0f / F411_UW; k.inv_size[1] = 1.0f / F411_UH;
    k.scale[0] = (float)F411_UW / (float)rw; k.scale[1] = (float)F411_UH / (float)rh;
    k.inv_scale[0] = 1.0f / k.scale[0]; k.inv_scale[1] = 1.0f / k.scale[1];
    k.jitter[0] = frame->jitter_x; k.jitter[1] = frame->jitter_y;
    k.mv_scale[0] = mvsx; k.mv_scale[1] = mvsy;
    k.tex_size[0] = (float)F411_UW; k.tex_size[1] = (float)F411_UH;
    k.max_render_size[0] = (float)rw; k.max_render_size[1] = (float)rh;
    k.motion_vector_jitter_cancellation[0] = jcx;
    k.motion_vector_jitter_cancellation[1] = jcy;
    k.width = F411_UW; k.height = F411_UH;
    k.reset = do_reset ? 1u : 0u;
    k.width_lr = rw; k.height_lr = rh;
    k.pre_exposure = pe;
    k.previous_pre_exposure = (do_reset || p->prev_pre_exp <= 0.0f) ? pe : p->prev_pre_exp;
    // pass-27.spv skips inverse Mu-Law de-log if rcas_enabled != 0 (leaving raw log-space grey washout)
    k.rcas_enabled = 0u;
    k.rcas_sharpness = 0.0f;
    (void)sh;
    p->prev_pre_exp = pe;

    uint32_t mips = 0;
    for (uint32_t sz = rw > rh ? rw : rh; sz > 1u; sz >>= 1u) mips++;
    if (mips > 12u) mips = 12u;
    F411Spd spd = { mips, f411_div_up(rw, 64u) * f411_div_up(rh, 64u), {0, 0}, {1.0f / (float)rw, 1.0f / (float)rh}, pe, 0.0f };

    static const uint32_t k_div[17] = { 2,1,2,2,4,4,4,8,8,8,4,4,2,2,1,1,1 };
    static const uint32_t k_bdiv[13] = { 2,2,2,4,4,4,8,8,8,4,4,2,2 };
    uint32_t tensors[17][4];
    memset(tensors, 0, sizeof tensors);
    uint32_t aw = f411_round_up(F411_UW, 8u), ah = f411_round_up(F411_UH, 8u);
    for (int i = 0; i < 17; i++) {
        tensors[i][0] = aw / k_div[i];
        tensors[i][1] = ah / k_div[i];
    }

    VkImageLayout c_old = frame->color.vk_layout  ? (VkImageLayout)frame->color.vk_layout  : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout d_old = frame->depth.vk_layout  ? (VkImageLayout)frame->depth.vk_layout  : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkImageLayout m_old = frame->motion.vk_layout ? (VkImageLayout)frame->motion.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout o_old = frame->output.vk_layout ? (VkImageLayout)frame->output.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout e_old = frame->exposure.vk_layout ? (VkImageLayout)frame->exposure.vk_layout : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkImageAspectFlags dep_asp = f411_dep_asp(depth_fmt);

    if (first_imgs) {
        VkClearColorValue z; memset(&z, 0, sizeof z);
        VkClearColorValue ones = { .float32 = { 1.0f, 1.0f, 1.0f, 1.0f } };
        VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
        VkImage all[7] = { p->img_hist.img, p->img_reproj.img, p->img_recurrent.img, p->img_out.img,
                           p->img_exp_out.img, p->img_exp_at.img, p->img_exp_mip.img };
        for (int i = 0; i < 7; i++) {
            if (all[i] == p->img_out.img && direct_out) {
                f411_img_bar2(p, cb, all[i], VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
                              VK_PIPELINE_STAGE_2_NONE, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                continue;
            }
            f411_img_bar2(p, cb, all[i], VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                          VK_PIPELINE_STAGE_2_NONE, 0, VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
            p->vk.CmdClearColorImage(cb, all[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                     (all[i] == p->img_exp_out.img) ? &ones : &z, 1, &rng);
        }
        f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        VkImage gims[4] = { p->img_reproj.img, p->img_exp_at.img, p->img_exp_mip.img, p->img_out.img };
        for (int i = 0; i < 4; i++) {
            if (direct_out && gims[i] == p->img_out.img) continue;
            f411_img_bar2(p, cb, gims[i], VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                          VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        }
        p->imgs_inited = 1;
        p->spd_was_run = 0;
    } else {
        f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    }

    // One-time clear of NPU zero-copy AHB buffer so halo bytes start at 0
    if (active_npu && !p->npu_scratch_inited) {
        p->vk.CmdFillBuffer(cb, p->npu_ahb_buf, 0, VK_WHOLE_SIZE, 0u);
        f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT);
        p->npu_scratch_inited = 1;
    }

    // Transition game inputs -> SHADER_READ_ONLY_OPTIMAL (and out_img -> GENERAL for Tier 1.1 direct output!)
    f411_img_bar2(p, cb, color_img, VK_IMAGE_ASPECT_COLOR_BIT, c_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    f411_img_bar2(p, cb, depth_img, dep_asp, d_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    f411_img_bar2(p, cb, motion_img, VK_IMAGE_ASPECT_COLOR_BIT, m_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    if (direct_out) {
        f411_img_bar2(p, cb, out_img, VK_IMAGE_ASPECT_COLOR_BIT, o_old, VK_IMAGE_LAYOUT_GENERAL,
                      VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    }

    // Handle external ExposureTexture or Tier 1.2 SPD skip cleanly
    if (have_ext_exp) {
        f411_img_bar2(p, cb, exp_img, VK_IMAGE_ASPECT_COLOR_BIT, e_old, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
        f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                      VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT);
        if (!do_reset) {
            VkImageCopy shift = {
                .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .srcOffset = { 0, 0, 0 },
                .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .dstOffset = { 1, 0, 0 },
                .extent = { 1, 1, 1 },
            };
            p->vk.CmdCopyImage(cb, p->img_exp_out.img, VK_IMAGE_LAYOUT_GENERAL,
                               p->img_exp_out.img, VK_IMAGE_LAYOUT_GENERAL, 1, &shift);
            // The copy reads texel 0 before the blit below overwrites it.
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
        }
        VkImageBlit eblit = {
            .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .srcOffsets = { {0, 0, 0}, {1, 1, 1} },
            .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .dstOffsets = { {0, 0, 0}, { do_reset ? 2 : 1, 1, 1 } },
        };
        p->vk.CmdBlitImage(cb, exp_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                           p->img_exp_out.img, VK_IMAGE_LAYOUT_GENERAL, 1, &eblit, VK_FILTER_NEAREST);
        f411_img_bar2(p, cb, exp_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, e_old,
                      VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT,
                      VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
        f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        p->spd_was_run = 1;
        if (!p->skip_spd_logged) {
            p->skip_spd_logged = 1;
            F411_LOGI("FSR 4.1.1 Full Tier 1.2 active: skipped pass-00 SPD using game ExposureTexture");
        }
    } else if (!run_spd) {
        if (p->spd_was_run) {
            VkClearColorValue ones = { .float32 = { 1.0f, 1.0f, 1.0f, 1.0f } };
            VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                          VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
            p->vk.CmdClearColorImage(cb, p->img_exp_out.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &ones, 1, &rng);
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            p->spd_was_run = 0;
        }
        if (!p->skip_spd_logged) {
            p->skip_spd_logged = 1;
            F411_LOGI("FSR 4.1.1 Full Tier 1.2 active: skipped pass-00 SPD (hdr=%d pre_exp=%.3f)", is_hdr, pe);
        }
    }

    int base_slot = pair * 2;
    int slot_pre  = base_slot;
    int slot_post = base_slot + 1;

    uint8_t *cm = (uint8_t *)p->const_buf[slot_pre].mapped;
    memset(cm, 0, F411_CONST_BYTES);
    memcpy(cm, &k, sizeof k);
    memcpy(cm + 512, &spd, sizeof spd);
    memcpy(cm + 1024, tensors, sizeof tensors);

    int wrote_out = 0;
    int npu_out = 0;     // this frame's output came from the NPU: its pass 27 reads an NPU job's output
    int npu_job = 0;     // this frame queued an NPU job
    int cur_busy = 0;    // Async CPU wait: the slot's last job has not returned, so this frame skipped its prepass
    if (use_sync) {
        // ---- FSR 4.1.1 Full INT8 NPU (SYNC / ZERO-COPY AHB — ONLY 2-3 GPU SHADERS!) ----
        int ns = (int)(p->npu_frame_idx & 1u);
        uint32_t seq = (uint32_t)(++p->npu_frame_idx);
        p->npu_slot_meta_valid[ns] = 0;
        if (p->vk.ResetEvent) {
            p->vk.ResetEvent(p->vk.device, p->ev_e1[ns]);
            p->vk.ResetEvent(p->vk.device, p->ev_e2[ns]);
        }
        VkDeviceAddress in_addr  = p->npu_ahb_addr + (VkDeviceSize)ns * WL_FSR411_FULL_SLOT_STRIDE;
        VkDeviceAddress out_addr = in_addr + WL_FSR411_FULL_OUT_OFFSET;

        f411_write_frame_descs(p, slot_pre,  vcol, vdep, vmv, vcol, vout_target, in_addr,  WL_FSR411_FULL_IN_BYTES,  pr, preset);
        if (npu_post) {
            f411_write_frame_descs(p, slot_post, vcol, vdep, vmv, vcol, vout_target, out_addr, WL_FSR411_FULL_OUT_BYTES, pr, preset);
        }
        f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                      VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_DESCRIPTOR_BUFFER_READ_BIT_EXT);

        f411_bind_desc_slot(p, cb, slot_pre);

        // Optional pass-00 SPD
        if (run_spd) {
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            VkDeviceAddress spd_addr = p->const_buf[slot_pre].addr + 512u;
            uint32_t push_exp[4] = { (uint32_t)spd_addr, (uint32_t)(spd_addr >> 32), 90u, 93u };
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[0]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_exp);
            p->vk.CmdDispatch(cb, f411_div_up(rw, 64u), f411_div_up(rh, 64u), 1u);
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            p->spd_was_run = 1;
        }

        // Pass 1 (prepass) writes [1,542,962,16] S8 directly to AHB+in_off
        VkDeviceAddress caddr = p->const_buf[slot_pre].addr;
        uint32_t push_pre[4] = { (uint32_t)caddr, (uint32_t)(caddr >> 32), 0u, 12u };
        p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[1]);
        p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_pre);
        p->vk.CmdDispatch(cb, f411_div_up(F411_UW, 16u), f411_div_up(F411_UH, 16u), 1u);

        f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_READ_BIT);
        p->vk.CmdSetEvent(cb, p->ev_e1[ns], VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        pthread_mutex_lock(&p->npu_mu);
        p->npu_slot_done[ns] = 0;
        {
            uint32_t qi = p->npu_q_tail & 7u;
            p->npu_q_slot[qi] = ns;
            p->npu_q_sync[qi] = 1;
            p->npu_q_seq[qi] = seq;
            p->npu_q_epoch[qi] = epoch;
            p->npu_q_tail++;
        }
        pthread_cond_signal(&p->npu_cv);
        pthread_mutex_unlock(&p->npu_mu);

        // Honest 2-segment GPU timer: pause around Sync wait on Hexagon HTP!
        wl_gpu_timer_pause(&p->timer, &p->vk, cb, tslot);
        VkMemoryBarrier mb_e2 = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL, VK_ACCESS_HOST_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT };
        p->vk.CmdWaitEvents(cb, 1u, &p->ev_e2[ns], VK_PIPELINE_STAGE_HOST_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            1u, &mb_e2, 0u, NULL, 0u, NULL);
        wl_gpu_timer_resume(&p->timer, &p->vk, cb, tslot);

        if (npu_post) {
            // Transition history/recurrent/reproj for postpass (pass-27) + bind AHB+out_off
            f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

            f411_bind_desc_slot(p, cb, slot_post);
            uint32_t push_post[4] = { (uint32_t)caddr, (uint32_t)(caddr >> 32), 51u, 63u };
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[27]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_post);
            p->vk.CmdDispatch(cb, f411_div_up(F411_UW, 32u), f411_div_up(F411_UH, 32u), 1u);
            wrote_out = 1;
            npu_out = 1;
        }
        npu_job = 1;
    } else if (active_npu) {
        // ---- FSR 4.1.1 Full INT8 NPU (ASYNC PIPELINED / ZERO-COPY AHB — ONLY 2-3 GPU SHADERS!) ----
        int cur  = (int)(p->npu_frame_idx & 1u);
        int prev = cur ^ 1;
        uint32_t seq = (uint32_t)(++p->npu_frame_idx);

        int prev_ready = 0;
        const int gpu_wait = p->gpu_wait;
        if (p->npu_slot_submitted[prev] && p->npu_slot_meta_valid[prev]) {
            if (gpu_wait) {
                prev_ready = 1; // the GPU waits for ev_done[prev] below; the recording thread does not block
            } else {
                pthread_mutex_lock(&p->npu_mu);
                struct timespec dl;
                clock_gettime(CLOCK_REALTIME, &dl);
                dl.tv_nsec += 200000000L;
                if (dl.tv_nsec >= 1000000000L) { dl.tv_sec++; dl.tv_nsec -= 1000000000L; }
                while (!p->npu_slot_done[prev] && !p->npu_stop) {
                    if (pthread_cond_timedwait(&p->npu_done_cv, &p->npu_mu, &dl) == ETIMEDOUT) break;
                }
                prev_ready = p->npu_slot_done[prev] && p->npu_slot_ok[prev];
                pthread_mutex_unlock(&p->npu_mu);
            }
        }

        // 1. Run pass-27 (postpass) on prev slot's completed HTP output
        prev_ready = prev_ready && p->npu_color_copy[prev].view;
        if (prev_ready && gpu_wait) {
            // The NPU worker sets ev_done[prev] once frame N-1's result is in the buffer. Without pass 27 below (no
            // results yet) the wait still keeps the next prepass on that slot behind the job.
            wl_gpu_timer_pause(&p->timer, &p->vk, cb, tslot);
            VkMemoryBarrier mb_done = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL, VK_ACCESS_HOST_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT };
            p->vk.CmdWaitEvents(cb, 1u, &p->ev_done[prev], VK_PIPELINE_STAGE_HOST_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                1u, &mb_done, 0u, NULL, 0u, NULL);
            wl_gpu_timer_resume(&p->timer, &p->vk, cb, tslot);
            // Pass 27 reads the job's output whatever it does: only once the job succeeded, or with a stand-in of the
            // job's epoch in the other slot.
            prev_ready = npu_post && f411_npu_out_has(p, cur, p->npu_slot_epoch[prev]);
            if (npu_post && !prev_ready) {
                pthread_mutex_lock(&p->npu_mu);
                prev_ready = p->npu_slot_done[prev] && p->npu_slot_ok[prev];
                pthread_mutex_unlock(&p->npu_mu);
            }
        }
        if (prev_ready) {
            if (tok > p->npu_color_tok[prev]) p->npu_color_tok[prev] = tok;
            uint8_t *pcm = (uint8_t *)p->const_buf[slot_post].mapped;
            memset(pcm, 0, F411_CONST_BYTES);
            memcpy(pcm, &p->npu_prev_c[prev], sizeof(F411Consts));
            VkDeviceAddress prev_out = p->npu_ahb_addr + (VkDeviceSize)prev * WL_FSR411_FULL_SLOT_STRIDE + WL_FSR411_FULL_OUT_OFFSET;
            f411_write_frame_descs(p, slot_post, vcol, vdep, vmv, p->npu_color_copy[prev].view, vout_target,
                                   prev_out, WL_FSR411_FULL_OUT_BYTES, pr, preset);
            f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                          VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_DESCRIPTOR_BUFFER_READ_BIT_EXT);
            // Prepare hist/recurrent/reproj for postpass
            f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

            f411_bind_desc_slot(p, cb, slot_post);
            VkDeviceAddress pcaddr = p->const_buf[slot_post].addr;
            uint32_t push_post[4] = { (uint32_t)pcaddr, (uint32_t)(pcaddr >> 32), 51u, 63u };
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[27]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_post);
            p->vk.CmdDispatch(cb, f411_div_up(F411_UW, 32u), f411_div_up(F411_UH, 32u), 1u);
            wrote_out = 1;
            npu_out = 1;

            // Transition hist/recurrent back to SHADER_READ_ONLY & reproj back to GENERAL for Frame N's pass-01!
            f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        }

        // CPU wait: a job that outlived the wait above may still run on the NPU with this slot (its execute has no
        // deadline), and only its return frees the slot. Leave the slot to it: no prepass or job this frame (the GPU
        // passes below write the output) and the next frame does not use the slot.
        VkDeviceAddress caddr = p->const_buf[slot_pre].addr;
        if (!gpu_wait) {
            pthread_mutex_lock(&p->npu_mu);
            cur_busy = p->npu_slot_submitted[cur] && !p->npu_slot_done[cur];
            pthread_mutex_unlock(&p->npu_mu);
        }
        if (cur_busy) {
            p->npu_slot_meta_valid[cur] = 0;
        } else {
            // 2. Run pass-01 (prepass) for Frame N into AHB+cur_in_off + save color_copy[cur]
            VkDeviceAddress cur_in = p->npu_ahb_addr + (VkDeviceSize)cur * WL_FSR411_FULL_SLOT_STRIDE;
            f411_write_frame_descs(p, slot_pre, vcol, vdep, vmv, vcol, vout_target, cur_in, WL_FSR411_FULL_IN_BYTES, pr, preset);
            f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                          VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_DESCRIPTOR_BUFFER_READ_BIT_EXT);
            f411_bind_desc_slot(p, cb, slot_pre);

            if (run_spd) {
                f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                VkDeviceAddress spd_addr = p->const_buf[slot_pre].addr + 512u;
                uint32_t push_exp[4] = { (uint32_t)spd_addr, (uint32_t)(spd_addr >> 32), 90u, 93u };
                p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[0]);
                p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_exp);
                p->vk.CmdDispatch(cb, f411_div_up(rw, 64u), f411_div_up(rh, 64u), 1u);
                f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
                p->spd_was_run = 1;
            }

            uint32_t push_pre[4] = { (uint32_t)caddr, (uint32_t)(caddr >> 32), 0u, 12u };
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[1]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_pre);
            p->vk.CmdDispatch(cb, f411_div_up(F411_UW, 16u), f411_div_up(F411_UH, 16u), 1u);

            // Unsignal ev_done[cur] before the retire value that lets the worker start on this slot; it runs after all
            // earlier compute work, so the previous wait on this event has finished.
            if (gpu_wait) p->vk.CmdResetEvent(cb, p->ev_done[cur], VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
            p->vk.CmdFillBuffer(cb, p->npu_retire_buf.buf, (VkDeviceSize)cur * 4u, 4u, seq);
            f411_mem_bar2(p, cb,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                          VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_READ_BIT);

            // Save Frame N native color for Frame N+1's postpass
            f411_ensure_color_copy(p, cb, cur, color_fmt, rw, rh, tok);
            if (p->npu_color_copy[cur].img) {
                f411_img_bar2(p, cb, color_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                              VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
                f411_img_bar2(p, cb, p->npu_color_copy[cur].img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                              VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
                VkImageCopy ic = {
                    .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                    .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                    .extent = { rw, rh, 1 },
                };
                p->vk.CmdCopyImage(cb, color_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                                   p->npu_color_copy[cur].img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &ic);
                f411_img_bar2(p, cb, color_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                              VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
                f411_img_bar2(p, cb, p->npu_color_copy[cur].img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                              VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            }
            p->npu_prev_c[cur] = k;
            p->npu_slot_epoch[cur] = epoch;
            p->npu_slot_meta_valid[cur] = 1;

            pthread_mutex_lock(&p->npu_mu);
            if (p->npu_q_tail - p->npu_q_head >= 8u) {
                // Recording ran 8 frames ahead of the NPU: wait (bounded) for room instead of overwriting a queued job.
                struct timespec dl;
                clock_gettime(CLOCK_REALTIME, &dl);
                dl.tv_nsec += 200000000L;
                if (dl.tv_nsec >= 1000000000L) { dl.tv_sec++; dl.tv_nsec -= 1000000000L; }
                while (p->npu_q_tail - p->npu_q_head >= 8u && !p->npu_stop) {
                    if (pthread_cond_timedwait(&p->npu_done_cv, &p->npu_mu, &dl) == ETIMEDOUT) break;
                }
            }
            if (p->npu_q_tail - p->npu_q_head >= 8u) {
                // Still full: drop this frame's NPU job; the next frame neither waits for it nor uses its result.
                p->npu_slot_meta_valid[cur] = 0;
                p->npu_slot_submitted[cur] = 0;
            } else {
                p->npu_slot_submitted[cur] = 1;
                p->npu_slot_done[cur] = 0;
                npu_job = 1;
                uint32_t qi = p->npu_q_tail & 7u;
                p->npu_q_slot[qi] = cur;
                p->npu_q_sync[qi] = 0;
                p->npu_q_seq[qi] = seq;
                p->npu_q_epoch[qi] = epoch;
                p->npu_q_tail++;
            }
            pthread_cond_signal(&p->npu_cv);
            pthread_mutex_unlock(&p->npu_mu);
        }

        if (wrote_out) {
            // Keep invariant: next frame expects hist/recurrent in GENERAL and reproj in SHADER_READ_ONLY
            f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        }
    } else {
        // ---- FSR 4.1.1 Full INT8 GPU (OPTIMIZED ADRENO DP4a: Tier 1.1 direct-out + Tier 1.2 SPD skip) ----
        f411_write_frame_descs(p, slot_pre, vcol, vdep, vmv, vcol, vout_target,
                               p->scratch_buf.addr, p->scratch_buf.size, pr, preset);
        f411_buf_bar2(p, cb, p->scratch_buf.buf, 0, VK_WHOLE_SIZE,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                      VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
        p->vk.CmdFillBuffer(cb, p->scratch_buf.buf, 0, VK_WHOLE_SIZE, 0u);
        f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_CLEAR_BIT | VK_PIPELINE_STAGE_2_HOST_BIT,
                      VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                      VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_DESCRIPTOR_BUFFER_READ_BIT_EXT);
        f411_bind_desc_slot(p, cb, slot_pre);

        if (run_spd) {
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            VkDeviceAddress spd_addr = p->const_buf[slot_pre].addr + 512u;
            uint32_t push_exp[4] = { (uint32_t)spd_addr, (uint32_t)(spd_addr >> 32), 90u, 93u };
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[0]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_exp);
            p->vk.CmdDispatch(cb, f411_div_up(rw, 64u), f411_div_up(rh, 64u), 1u);
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            p->spd_was_run = 1;
        }

        VkDeviceAddress caddr = p->const_buf[slot_pre].addr;
        for (uint32_t i = 0; i < 27u; i++) {
            if (i == 26u) {
                f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            }
            int border = (i % 2u) == 1u;
            int main_p = (i == 0u || i == 26u);
            int root = main_p || border || (i != 6u && i != 12u && i != 14u && i != 16u);
            uint32_t push[4] = {0, 0, 0, 0};
            uint32_t cnt = 0;
            if (root) {
                VkDeviceAddress a = caddr + (main_p ? 0u : 1024u);
                push[cnt++] = (uint32_t)a; push[cnt++] = (uint32_t)(a >> 32);
            }
            push[cnt++] = (i == 26u) ? 51u : 0u;
            if (!border) push[cnt++] = (i == 26u) ? 63u : 12u;
            uint32_t gx = 1u, gy = 1u;
            if (i == 0u) { gx = f411_div_up(F411_UW, 16u); gy = f411_div_up(F411_UH, 16u); }
            else if (i == 26u) { gx = f411_div_up(F411_UW, 32u); gy = f411_div_up(F411_UH, 32u); }
            else if (border) {
                uint32_t d = k_bdiv[i / 2u];
                uint32_t w = aw / d, h = ah / d;
                uint32_t px = F411_UW / d + 1u - w; if (px > 5u) px = 5u;
                uint32_t py = F411_UH / d + 1u - h; if (py > 1u) py = 1u;
                gx = f411_div_up((w + 1u + px) * (1u + py) + h * (1u + px), 32u);
                gy = 1u;
            } else {
                uint32_t mdl = i / 2u;
                uint32_t d = (mdl <= 2u || mdl == 12u) ? 2u : ((mdl <= 5u || mdl >= 10u) ? 4u : 8u);
                gx = f411_div_up(aw / d, 64u); gy = ah / d;
            }
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[i + 1u]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, cnt * 4u, push);
            p->vk.CmdDispatch(cb, gx, gy, 1u);
            if (i != 26u) f411_compute_bar2(p, cb);
        }
        wrote_out = 1;
    }
    if (!wrote_out) {
        // NPU frame without pass 27 (warmup frame 0, a busy slot, or no NPU results yet): finish cleanly on GPU into
        // p->scratch_buf so the frame is never black
        VkDeviceAddress caddr = p->const_buf[slot_pre].addr;
        f411_write_frame_descs(p, slot_post, vcol, vdep, vmv, vcol, vout_target,
                               p->scratch_buf.addr, p->scratch_buf.size, pr, preset);
        // As on the GPU path: earlier frames' passes may still use scratch_buf, so the clear waits for them.
        f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
        p->vk.CmdFillBuffer(cb, p->scratch_buf.buf, 0, VK_WHOLE_SIZE, 0u);
        f411_mem_bar2(p, cb, VK_PIPELINE_STAGE_2_CLEAR_BIT | VK_PIPELINE_STAGE_2_HOST_BIT,
                      VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                      VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_DESCRIPTOR_BUFFER_READ_BIT_EXT);
        f411_bind_desc_slot(p, cb, slot_post);
        if (run_spd && cur_busy) {
            // A busy slot skipped the prepass and its SPD: run SPD here so auto-exposure stays current.
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
            VkDeviceAddress spd_addr = caddr + 512u;
            uint32_t push_exp[4] = { (uint32_t)spd_addr, (uint32_t)(spd_addr >> 32), 90u, 93u };
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[0]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_exp);
            p->vk.CmdDispatch(cb, f411_div_up(rw, 64u), f411_div_up(rh, 64u), 1u);
            f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                          VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            p->spd_was_run = 1;
        }
        for (uint32_t i = 0; i < 27u; i++) {
            if (i == 26u) {
                f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                              VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
            }
            int border = (i % 2u) == 1u;
            int main_p = (i == 0u || i == 26u);
            int root = main_p || border || (i != 6u && i != 12u && i != 14u && i != 16u);
            uint32_t push[4] = {0, 0, 0, 0};
            uint32_t cnt = 0;
            if (root) {
                VkDeviceAddress a = caddr + (main_p ? 0u : 1024u);
                push[cnt++] = (uint32_t)a; push[cnt++] = (uint32_t)(a >> 32);
            }
            push[cnt++] = (i == 26u) ? 51u : 0u;
            if (!border) push[cnt++] = (i == 26u) ? 63u : 12u;
            uint32_t gx = 1u, gy = 1u;
            if (i == 0u) { gx = f411_div_up(F411_UW, 16u); gy = f411_div_up(F411_UH, 16u); }
            else if (i == 26u) { gx = f411_div_up(F411_UW, 32u); gy = f411_div_up(F411_UH, 32u); }
            else if (border) {
                uint32_t d = k_bdiv[i / 2u];
                uint32_t w = aw / d, h = ah / d;
                uint32_t px = F411_UW / d + 1u - w; if (px > 5u) px = 5u;
                uint32_t py = F411_UH / d + 1u - h; if (py > 1u) py = 1u;
                gx = f411_div_up((w + 1u + px) * (1u + py) + h * (1u + px), 32u);
                gy = 1u;
            } else {
                uint32_t mdl = i / 2u;
                uint32_t d = (mdl <= 2u || mdl == 12u) ? 2u : ((mdl <= 5u || mdl >= 10u) ? 4u : 8u);
                gx = f411_div_up(aw / d, 64u); gy = ah / d;
            }
            p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[i + 1u]);
            p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, cnt * 4u, push);
            p->vk.CmdDispatch(cb, gx, gy, 1u);
            if (i != 26u) f411_compute_bar2(p, cb);
        }
        wrote_out = 1;
    }

    // Transition game output back to o_old (or blit from img_out when direct_out wasn't eligible)
    if (wrote_out && direct_out) {
        f411_img_bar2(p, cb, out_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, o_old,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                      VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    } else if (wrote_out) {
        f411_img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
        f411_img_bar2(p, cb, out_img, VK_IMAGE_ASPECT_COLOR_BIT, o_old, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                      VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
        VkImageBlit blit = {
            .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
            .srcOffsets = { {0, 0, 0}, {(int32_t)F411_UW, (int32_t)F411_UH, 1} },
            .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
            .dstOffsets = { {(int32_t)ox, (int32_t)oy, 0}, {(int32_t)(ox + ow), (int32_t)(oy + oh), 1} },
        };
        p->vk.CmdBlitImage(cb, p->img_out.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                           out_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit,
                           (ow == F411_UW && oh == F411_UH) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
        f411_img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                      VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        f411_img_bar2(p, cb, out_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, o_old,
                      VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    }

    // Restore game input layouts
    f411_img_bar2(p, cb, color_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, c_old,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    f411_img_bar2(p, cb, depth_img, dep_asp, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, d_old,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    f411_img_bar2(p, cb, motion_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, m_old,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);

    wl_gpu_timer_end(&p->timer, &p->vk, cb, tslot);
    p->last_preset = preset;
    p->dispatches++;
    if (out_gpu_us) *out_gpu_us = p->timer.last_us;
    // Engine and timing of this frame's output: the NPU only when the postpass reads an NPU job's output. Warmup frames
    // (no result yet or after a reset) and a busy NPU (no room for a job) leave it to the GPU, even with a job queued.
    if (out_used_npu) *out_used_npu = npu_out;
    if (out_htp_us) *out_htp_us = npu_out ? p->last_htp_us : 0u;
    if (out_dispatches) *out_dispatches = p->dispatches;
    // A failed NPU job shows in the reason of the frames after it: its output was an earlier result, or the GPU's.
    const uint32_t nfail = __atomic_load_n(&p->npu_jobs_failed, __ATOMIC_RELAXED);
    if (nfail != p->npu_fail_seen) {
        p->npu_fail_seen = nfail;
        p->npu_fail_frames = F411_NPU_FAIL_SHOW;
    } else if (p->npu_fail_frames) {
        p->npu_fail_frames--;
    }
    if (out_reason) {
        if (npu_out && p->npu_fail_frames) *out_reason = use_sync ? "ok_fsr411_full_npu_sync_job_failed" : "ok_fsr411_full_npu_async_job_failed";
        else if (npu_out) *out_reason = use_sync ? "ok_fsr411_full_npu_sync" : "ok_fsr411_full_npu_async";
        else if ((npu_job || active_npu || npu_q_full) && p->npu_fail_frames) *out_reason = "ok_fsr411_full_gpu_npu_job_failed";
        else if (npu_job) *out_reason = "ok_fsr411_full_gpu_npu_warmup";
        else if (active_npu || npu_q_full) *out_reason = "ok_fsr411_full_gpu_npu_busy";
        else if (color_no_copy) *out_reason = "ok_fsr411_full_gpu_color_no_transfer";
        else if (use_npu && __atomic_load_n(&p->npu_init_state, __ATOMIC_ACQUIRE) < 0) *out_reason = "ok_fsr411_full_gpu_npu_failed";
        else *out_reason = (preset == 0) ? "ok_fsr411_full_gpu_qual" : "ok_fsr411_full_gpu_perf";
    }
    return 2;
}

void wl_fsr411_full_gpu_destroy(WlFsr411FullGpu *p) {
    if (!p) return;
    p->npu_stop = 1;
    wl_fsr411_full_gpu_release_sync_events(p);
    pthread_mutex_lock(&p->npu_mu);
    pthread_cond_broadcast(&p->npu_cv);
    pthread_cond_broadcast(&p->npu_done_cv);
    pthread_mutex_unlock(&p->npu_mu);
    if (p->npu_thr_started) { pthread_join(p->npu_thr, NULL); p->npu_thr_started = 0; }
    if (p->npu_init_thr_started) { pthread_join(p->npu_init_thr, NULL); p->npu_init_thr_started = 0; }

    wl_gpu_timer_destroy(&p->timer, &p->vk);
    for (int i = 0; i < p->vcache_n; i++) {
        if (p->vcache[i].view) p->vk.DestroyImageView(p->vk.device, p->vcache[i].view, NULL);
    }
    for (int pr = 0; pr < 2; pr++) {
        for (uint32_t i = 0; i < F411_PASS_COUNT; i++) {
            if (p->presets[pr].pipes[i]) p->vk.DestroyPipeline(p->vk.device, p->presets[pr].pipes[i], NULL);
        }
        f411_free_buf(p, &p->presets[pr].init_buf);
    }
    for (int s = 0; s < 2; s++) {
        f411_free_img(p, &p->npu_color_copy[s]);
        if (p->ev_e1[s] && p->vk.DestroyEvent) p->vk.DestroyEvent(p->vk.device, p->ev_e1[s], NULL);
        if (p->ev_e2[s] && p->vk.DestroyEvent) p->vk.DestroyEvent(p->vk.device, p->ev_e2[s], NULL);
        if (p->ev_done[s] && p->vk.DestroyEvent) p->vk.DestroyEvent(p->vk.device, p->ev_done[s], NULL);
    }
    f411_free_buf(p, &p->npu_retire_buf);
    if (p->npu_ahb_staging && p->npu_ahb_mapped && p->npu_ahb_mem) p->vk.UnmapMemory(p->vk.device, p->npu_ahb_mem);
    if (p->npu_ahb_buf) p->vk.DestroyBuffer(p->vk.device, p->npu_ahb_buf, NULL);
    if (p->npu_ahb_mem) p->vk.FreeMemory(p->vk.device, p->npu_ahb_mem, NULL);
    if (p->npu_qnn) { wl_fsr4_qnn_free(p->npu_qnn); p->npu_qnn = NULL; }

    f411_free_img(p, &p->img_hist);
    f411_free_img(p, &p->img_reproj);
    f411_free_img(p, &p->img_recurrent);
    f411_free_img(p, &p->img_out);
    f411_free_img(p, &p->img_exp_out);
    f411_free_img(p, &p->img_exp_at);
    f411_free_img(p, &p->img_exp_mip);
    f411_free_buf(p, &p->scratch_buf);
    for (uint32_t s = 0; s < F411_DESC_SLOTS_MAX; s++) {
        f411_free_buf(p, &p->const_buf[s]);
        for (int i = 0; i < 3; i++) f411_free_buf(p, &p->desc_buf[s][i]);
    }
    if (p->pipe_lay) p->vk.DestroyPipelineLayout(p->vk.device, p->pipe_lay, NULL);
    for (int i = 0; i < 4; i++) if (p->dsl[i]) p->vk.DestroyDescriptorSetLayout(p->vk.device, p->dsl[i], NULL);
    if (p->sampler) p->vk.DestroySampler(p->vk.device, p->sampler, NULL);
    pthread_cond_destroy(&p->npu_done_cv);
    pthread_cond_destroy(&p->npu_cv);
    pthread_mutex_destroy(&p->npu_mu);
    free(p);
}
