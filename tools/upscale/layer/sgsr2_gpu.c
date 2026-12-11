// Winlator Ludashi Native Vulkan Qualcomm Snapdragon Game Super Resolution 2 (SGSR 2)
// Official 3-pass Adreno-optimized compute pipeline (quic/snapdragon-gsr):
//   Pass 1: sgsr2_convert  - 3x3 depth dilation, MV decode, max-RGB tonemap + R32UI 11-11-10 YCoCg pack
//   Pass 2: sgsr2_activate - Bilinear depthclip + packed FP16 luma history instability tracking
//   Pass 3: sgsr2_upscale  - 9-tap FastLanczos R32UI textureGather + adaptive variance clamping + blend
//   Pass 4 (optional, only if sharpness >= 0.01): fsr3_rcas.spv sharpening
// Passes 1-3 are built from shaders/sgsr2_*.comp (sgsr2_spv.h); the downloaded sgsr2_*.spv are the fallback.
#define _GNU_SOURCE
#include "sgsr2_gpu.h"
#include "fsr_gpu_timer.h"

#include "dd_upscale_compat.h"
#include "shaders/sgsr2_spv.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define S2_TAG "DroidDeckUpscaleSGSR2"
#define S2_LOGI(...) dd_upscale_log(DD_LOG_INFO, S2_TAG, __VA_ARGS__)
#define S2_LOGW(...) dd_upscale_log(DD_LOG_WARN, S2_TAG, __VA_ARGS__)
#define S2_LOGE(...) dd_upscale_log(DD_LOG_ERROR, S2_TAG, __VA_ARGS__)

typedef struct {
    uint32_t renderSize[2];
    uint32_t displaySize[2];
    float    renderSizeRcp[2];
    float    displaySizeRcp[2];
    float    jitterOffset[2];
    float    mvScale[2];
    float    jitterCancel[2];
    float    preExposure;
    float    cameraFovAngleHor;
    uint32_t flags;
    uint32_t col_base;
    uint32_t dep_base;
    uint32_t mv_base;
    uint32_t react_base;
    float    sharpness;
    float    pad0[2];
} S2Ubo; /* 96 bytes, exact std140 match */

typedef struct {
    float jitter_x, jitter_y;
    float mv_scale_x, mv_scale_y;
    float jitter_cancel_x, jitter_cancel_y;
    float expo;
    float sharp;
    uint32_t rw, rh;
    uint32_t ow, oh;
    uint32_t flags;
    uint32_t col_base;
    uint32_t dep_base;
    uint32_t mv_base;
    uint32_t react_base;
    uint32_t pad0;
} S2RcasPC;

typedef struct {
    VkBuffer buf;
    VkDeviceMemory mem;
    void *mapped;
} S2Buf;

typedef struct {
    VkImage img;
    VkDeviceMemory mem;
    VkImageView view;
    VkFormat fmt;
    uint32_t w, h;
    int inited;
} S2Img;

/* Views of game images. A view is destroyed only once every recording up to the newest one that bound it is done, and
 * never by the evaluation that took it; while no cached view is free, the cache grows past S2_VIEW_CACHE up to
 * S2_VIEW_MAX. */
#define S2_VIEW_CACHE 64
#define S2_VIEW_MAX 256
typedef struct {
    VkImage img;             /* VK_NULL_HANDLE: the image is gone, the view waits for its recordings */
    VkFormat fmt;
    VkImageAspectFlags aspect;
    VkImageView view;
    uint64_t last_eval;      /* g->evals when last returned */
    WlRetireToken tok;       /* newest recording that bound it */
} S2ViewEnt;
/* The passes are recorded into the game's command buffers, so each recording binds its own descriptor sets and uniform
 * slot, and a slot is written again only once that recording is done. Slots come S2_DS_RING (an even count) per pool,
 * up to S2_DS_MAX; index parity selects the history image pair. */
#define S2_DS_RING 8
#define S2_DS_MAX 64
#define S2_UBO_STRIDE 256u   /* the largest minUniformBufferOffsetAlignment Vulkan allows */
/* Replaced targets, kept until no recording that can still run used a slot written for one of their generations. With
 * S2_OLD_MAX groups waiting, the targets are not replaced and the frame falls back. */
#define S2_OLD_MAX 16
typedef struct {
    S2Img img[5];
    uint32_t gen_lo, gen_hi; /* targets_gen values of the slots that may reference them */
} S2OldTargets;

struct WlSgsr2Gpu {
    WlVkDispatch vk;
    char dir[512];
    int ready;

    VkSampler sampler_linear;
    VkSampler sampler_nearest;

    VkDescriptorSetLayout dsl_conv, dsl_act, dsl_up, dsl_rcas;
    VkPipelineLayout pl_conv, pl_act, pl_up, pl_rcas;
    VkPipeline pipe_conv, pipe_act, pipe_up, pipe_rcas;

    VkDescriptorPool dpool[S2_DS_MAX / S2_DS_RING];
    S2Buf ubo[S2_DS_MAX / S2_DS_RING];   /* per pool: S2_DS_RING uniform slots, S2_UBO_STRIDE apart */
    int ds_n;
    uint32_t ds_cursor[2];   /* per parity: pair index to try first */
    VkDescriptorSet ds_conv[S2_DS_MAX], ds_act[S2_DS_MAX], ds_up[S2_DS_MAX], ds_rcas[S2_DS_MAX];
    WlRetireToken ds_tok[S2_DS_MAX];   /* recording that bound the slot last */
    uint32_t ds_gen[S2_DS_MAX];        /* targets_gen the slot's target bindings were written for */

    S2Img ycocg;
    S2Img mda;
    S2Img mdca;
    S2Img luma_hist[2];
    S2Img hist[2];
    S2Img scene_out;
    S2Img rcas_out;
    S2Img dummy_img;
    uint32_t targets_gen;    /* bumped whenever the targets are replaced */
    uint32_t lr_gen, hr_gen; /* first targets_gen of the render-size / output-size targets */
    S2OldTargets old[S2_OLD_MAX];
    int nold;

    uint32_t frame_idx;
    uint64_t dispatches;
    uint64_t evals;
    int need_reset;
    float prev_jitter_x, prev_jitter_y;
    int have_prev_jitter;

    S2ViewEnt vcache[S2_VIEW_MAX];
    int vcache_n;
    int vcache_full;         /* a view was refused this evaluation: every cached one is still in use */
    WlGpuTimer timer;
};

static int s2_is_depth_fmt(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_D16_UNORM:
        case VK_FORMAT_X8_D24_UNORM_PACK32:
        case VK_FORMAT_D32_SFLOAT:
        case VK_FORMAT_D16_UNORM_S8_UINT:
        case VK_FORMAT_D24_UNORM_S8_UINT:
        case VK_FORMAT_D32_SFLOAT_S8_UINT:
            return 1;
        default:
            return 0;
    }
}

static VkImageAspectFlags s2_depth_bar_aspect(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_D16_UNORM_S8_UINT:
        case VK_FORMAT_D24_UNORM_S8_UINT:
        case VK_FORMAT_D32_SFLOAT_S8_UINT:
            return VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        case VK_FORMAT_D16_UNORM:
        case VK_FORMAT_X8_D24_UNORM_PACK32:
        case VK_FORMAT_D32_SFLOAT:
            return VK_IMAGE_ASPECT_DEPTH_BIT;
        default:
            return VK_IMAGE_ASPECT_COLOR_BIT;
    }
}

static uint32_t s2_find_mem(const WlVkDispatch *vk, uint32_t bits, VkMemoryPropertyFlags want) {
    VkPhysicalDeviceMemoryProperties mp;
    vk->GetPhysicalDeviceMemoryProperties(vk->phys_dev, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return i;
    }
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
        if (bits & (1u << i)) return i;
    }
    return UINT32_MAX;
}

static int s2_create_buf(const WlVkDispatch *vk, S2Buf *b, VkDeviceSize sz) {
    memset(b, 0, sizeof *b);
    VkBufferCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = sz, .usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if (vk->CreateBuffer(vk->device, &ci, NULL, &b->buf) != VK_SUCCESS) return 0;
    VkMemoryRequirements mr;
    vk->GetBufferMemoryRequirements(vk->device, b->buf, &mr);
    uint32_t mt = s2_find_mem(vk, mr.memoryTypeBits,
                              VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (mt == UINT32_MAX) return 0;
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, mr.size, mt };
    if (vk->AllocateMemory(vk->device, &ai, NULL, &b->mem) != VK_SUCCESS ||
        vk->BindBufferMemory(vk->device, b->buf, b->mem, 0) != VK_SUCCESS ||
        vk->MapMemory(vk->device, b->mem, 0, sz, 0, &b->mapped) != VK_SUCCESS) {
        return 0;
    }
    return 1;
}

static void s2_destroy_buf(const WlVkDispatch *vk, S2Buf *b) {
    if (b->mapped && b->mem) vk->UnmapMemory(vk->device, b->mem);
    if (b->buf) vk->DestroyBuffer(vk->device, b->buf, NULL);
    if (b->mem) vk->FreeMemory(vk->device, b->mem, NULL);
    memset(b, 0, sizeof *b);
}

static int s2_create_img(const WlVkDispatch *vk, S2Img *im, uint32_t w, uint32_t h,
                         VkFormat fmt, VkImageUsageFlags usage) {
    memset(im, 0, sizeof *im);
    im->w = w; im->h = h; im->fmt = fmt;
    VkImageCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = fmt, .extent = {w, h, 1},
        .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = usage,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if (vk->CreateImage(vk->device, &ci, NULL, &im->img) != VK_SUCCESS) { im->img = VK_NULL_HANDLE; return 0; }
    VkMemoryRequirements mr;
    vk->GetImageMemoryRequirements(vk->device, im->img, &mr);
    uint32_t mt = s2_find_mem(vk, mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mt == UINT32_MAX) return 0;
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, mr.size, mt };
    if (vk->AllocateMemory(vk->device, &ai, NULL, &im->mem) != VK_SUCCESS) { im->mem = VK_NULL_HANDLE; return 0; }
    if (vk->BindImageMemory(vk->device, im->img, im->mem, 0) != VK_SUCCESS) return 0;
    VkImageViewCreateInfo vci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = im->img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    if (vk->CreateImageView(vk->device, &vci, NULL, &im->view) != VK_SUCCESS) { im->view = VK_NULL_HANDLE; return 0; }
    return 1;
}

static void s2_destroy_img(const WlVkDispatch *vk, S2Img *im) {
    if (im->view) vk->DestroyImageView(vk->device, im->view, NULL);
    if (im->img) vk->DestroyImage(vk->device, im->img, NULL);
    if (im->mem) vk->FreeMemory(vk->device, im->mem, NULL);
    memset(im, 0, sizeof *im);
}

static VkShaderModule s2_module(const WlVkDispatch *vk, const uint32_t *code, size_t size) {
    VkShaderModuleCreateInfo ci = { VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0, size, code };
    VkShaderModule sm = VK_NULL_HANDLE;
    if (vk->CreateShaderModule(vk->device, &ci, NULL, &sm) != VK_SUCCESS) return VK_NULL_HANDLE;
    return sm;
}

static VkShaderModule s2_load_spv(const WlVkDispatch *vk, const char *dir, const char *name) {
    char path[640];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    FILE *f = fopen(path, "rb");
    if (!f) return VK_NULL_HANDLE;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    if (sz <= 0 || (sz & 3) != 0) { fclose(f); return VK_NULL_HANDLE; }
    rewind(f);
    void *buf = malloc((size_t)sz);
    if (!buf || fread(buf, 1, (size_t)sz, f) != (size_t)sz) { fclose(f); free(buf); return VK_NULL_HANDLE; }
    fclose(f);
    VkShaderModule sm = s2_module(vk, (const uint32_t *)buf, (size_t)sz);
    free(buf);
    return sm;
}

static int s2_create_layout(const WlVkDispatch *vk, const VkDescriptorSetLayoutBinding *binds, uint32_t nbinds,
                            uint32_t pc_bytes, VkDescriptorSetLayout *out_dsl, VkPipelineLayout *out_pl) {
    VkDescriptorSetLayoutCreateInfo dci = { VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, NULL, 0, nbinds, binds };
    if (vk->CreateDescriptorSetLayout(vk->device, &dci, NULL, out_dsl) != VK_SUCCESS) {
        *out_dsl = VK_NULL_HANDLE; return 0;
    }
    VkPushConstantRange pcr = { VK_SHADER_STAGE_COMPUTE_BIT, 0, pc_bytes };
    VkPipelineLayoutCreateInfo pci = {
        VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, NULL, 0, 1, out_dsl,
        pc_bytes ? 1u : 0u, pc_bytes ? &pcr : NULL
    };
    if (vk->CreatePipelineLayout(vk->device, &pci, NULL, out_pl) != VK_SUCCESS) {
        *out_pl = VK_NULL_HANDLE; return 0;
    }
    return 1;
}

/* Consumes sm. */
static int s2_create_compute(const WlVkDispatch *vk, VkShaderModule sm, VkPipelineLayout pl, VkPipeline *out_pipe) {
    if (!sm) return 0;
    VkComputePipelineCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .stage = { VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, NULL, 0, VK_SHADER_STAGE_COMPUTE_BIT, sm, "main", NULL },
        .layout = pl,
    };
    VkResult r = vk->CreateComputePipelines(vk->device, VK_NULL_HANDLE, 1, &cpci, NULL, out_pipe);
    vk->DestroyShaderModule(vk->device, sm, NULL);
    if (r != VK_SUCCESS) { *out_pipe = VK_NULL_HANDLE; return 0; }
    return 1;
}

static int s2_create_pipe(const WlVkDispatch *vk, const char *dir, const char *spv_name,
                          const VkDescriptorSetLayoutBinding *binds, uint32_t nbinds,
                          uint32_t pc_bytes,
                          VkDescriptorSetLayout *out_dsl, VkPipelineLayout *out_pl, VkPipeline *out_pipe) {
    VkShaderModule sm = s2_load_spv(vk, dir, spv_name);
    if (!sm) return 0;
    if (!s2_create_layout(vk, binds, nbinds, pc_bytes, out_dsl, out_pl)) {
        vk->DestroyShaderModule(vk->device, sm, NULL); return 0;
    }
    return s2_create_compute(vk, sm, *out_pl, out_pipe);
}

typedef struct {
    const char *file;
    const uint32_t *code;
    size_t size;
} S2Pass;

static const S2Pass s2_passes[3] = {
    { "sgsr2_convert.spv",  sgsr2_convert_spv,  sizeof sgsr2_convert_spv },
    { "sgsr2_activate.spv", sgsr2_activate_spv, sizeof sgsr2_activate_spv },
    { "sgsr2_upscale.spv",  sgsr2_upscale_spv,  sizeof sgsr2_upscale_spv },
};

/* The built-in passes (sgsr2_spv.h) and the downloaded ones pack color and mark unusable motion differently, so all
 * three always come from the same set. */
static int s2_create_passes(WlSgsr2Gpu *g, int builtin) {
    const VkPipelineLayout pls[3] = { g->pl_conv, g->pl_act, g->pl_up };
    VkPipeline *pipes[3] = { &g->pipe_conv, &g->pipe_act, &g->pipe_up };
    for (int i = 0; i < 3; i++) {
        VkShaderModule sm = builtin ? s2_module(&g->vk, s2_passes[i].code, s2_passes[i].size)
                                    : s2_load_spv(&g->vk, g->dir, s2_passes[i].file);
        if (!s2_create_compute(&g->vk, sm, pls[i], pipes[i])) {
            for (int j = 0; j < i; j++) {
                g->vk.DestroyPipeline(g->vk.device, *pipes[j], NULL);
                *pipes[j] = VK_NULL_HANDLE;
            }
            return 0;
        }
    }
    return 1;
}

static void s2_img_bar_asp(const WlVkDispatch *vk, VkCommandBuffer cb, VkImage img,
                           VkImageAspectFlags aspect, VkImageLayout oldL, VkImageLayout newL,
                           VkPipelineStageFlags srcS, VkPipelineStageFlags dstS,
                           VkAccessFlags srcA, VkAccessFlags dstA) {
    VkImageMemoryBarrier bar = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = srcA, .dstAccessMask = dstA,
        .oldLayout = oldL, .newLayout = newL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img, .subresourceRange = { aspect, 0, 1, 0, 1 },
    };
    vk->CmdPipelineBarrier(cb, srcS, dstS, 0, 0, NULL, 0, NULL, 1, &bar);
}

static void s2_img_bar(const WlVkDispatch *vk, VkCommandBuffer cb, VkImage img,
                       VkImageLayout oldL, VkImageLayout newL,
                       VkPipelineStageFlags srcS, VkPipelineStageFlags dstS,
                       VkAccessFlags srcA, VkAccessFlags dstA) {
    s2_img_bar_asp(vk, cb, img, VK_IMAGE_ASPECT_COLOR_BIT, oldL, newL, srcS, dstS, srcA, dstA);
}

static WlRetireToken s2_tok_max(WlRetireToken a, WlRetireToken b) {
    return a > b ? a : b;
}

// NULL when the image cannot get a view, or (g->vcache_full) when every cached view is still in use.
static VkImageView s2_get_view(WlSgsr2Gpu *g, VkImage img, VkFormat fmt, VkImageAspectFlags aspect, WlRetireToken tok) {
    if (img == VK_NULL_HANDLE) return VK_NULL_HANDLE;
    for (int i = 0; i < g->vcache_n; i++) {
        S2ViewEnt *e = &g->vcache[i];
        if (e->img == img && e->fmt == fmt && e->aspect == aspect) {
            e->last_eval = g->evals;
            e->tok = s2_tok_max(e->tok, tok);
            return e->view;
        }
    }
    int at = g->vcache_n;
    if (g->vcache_n >= S2_VIEW_CACHE) {
        at = -1;
        for (int i = 0; i < g->vcache_n; i++) {
            const S2ViewEnt *e = &g->vcache[i];
            if (e->last_eval == g->evals) continue;
            if ((at < 0 || e->last_eval < g->vcache[at].last_eval) && wl_retire_done_through(g->vk.retire, e->tok))
                at = i;
        }
        if (at < 0) {
            if (g->vcache_n >= S2_VIEW_MAX) {
                g->vcache_full = 1;
                return VK_NULL_HANDLE;
            }
            at = g->vcache_n;
        }
    }
    VkImageViewCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = { aspect, 0, 1, 0, 1 },
    };
    VkImageView v = VK_NULL_HANDLE;
    if (g->vk.CreateImageView(g->vk.device, &ci, NULL, &v) != VK_SUCCESS) return VK_NULL_HANDLE;
    if (at < g->vcache_n) g->vk.DestroyImageView(g->vk.device, g->vcache[at].view, NULL);
    else g->vcache_n++;
    g->vcache[at] = (S2ViewEnt){ img, fmt, aspect, v, g->evals, tok };
    return v;
}

// The image is going away: its views leave the lookup now, so a new image with the same handle gets its own, and are
// destroyed once the recordings that bound them are done.
void wl_sgsr2_gpu_forget_image(WlSgsr2Gpu *g, VkImage img) {
    if (!g || img == VK_NULL_HANDLE) return;
    for (int i = 0; i < g->vcache_n;) {
        S2ViewEnt *e = &g->vcache[i];
        if (e->img != img) {
            i++;
        } else if (wl_retire_defer_destroy(g->vk.retire, e->tok, WL_RETIRE_IMAGE_VIEW, (uint64_t)(uintptr_t)e->view)) {
            g->vcache[i] = g->vcache[--g->vcache_n];
        } else {
            // The tracker is out of memory: the entry stays, matching no image, until the cache evicts it.
            e->img = VK_NULL_HANDLE;
            i++;
        }
    }
}

#define S2_LR_GROUP(g) { &(g)->ycocg, &(g)->mda, &(g)->mdca, &(g)->luma_hist[0], &(g)->luma_hist[1] }
#define S2_HR_GROUP(g) { &(g)->hist[0], &(g)->hist[1], &(g)->scene_out, &(g)->rcas_out }

static void s2_destroy_group(WlSgsr2Gpu *g, S2Img *const *imgs, int n) {
    for (int k = 0; k < n; k++) s2_destroy_img(&g->vk, imgs[k]);
}

// Moves a target group out of use. Its images were used only by recordings that bound a slot written for generations
// gen_lo..now.
static void s2_retire_group(WlSgsr2Gpu *g, S2Img *const *imgs, int n, uint32_t gen_lo) {
    int any = 0;
    for (int k = 0; k < n; k++) any |= imgs[k]->img != VK_NULL_HANDLE;
    if (!any) return;
    S2OldTargets *o = &g->old[g->nold++];
    memset(o, 0, sizeof *o);
    for (int k = 0; k < n; k++) {
        o->img[k] = *imgs[k];
        memset(imgs[k], 0, sizeof *imgs[k]);
    }
    o->gen_lo = gen_lo;
    o->gen_hi = g->targets_gen;
}

// Destroys the replaced groups no recording that can still run references.
static void s2_free_old(WlSgsr2Gpu *g) {
    for (int i = 0; i < g->nold;) {
        S2OldTargets *o = &g->old[i];
        int busy = 0;
        for (int s = 0; s < g->ds_n && !busy; s++)
            busy = g->ds_gen[s] >= o->gen_lo && g->ds_gen[s] <= o->gen_hi && !wl_retire_done(g->vk.retire, g->ds_tok[s]);
        if (busy) { i++; continue; }
        for (int k = 0; k < 5; k++) s2_destroy_img(&g->vk, &o->img[k]);
        g->old[i] = g->old[--g->nold];
    }
}

// NULL = ready, else the reason the frame falls back. Replaced targets wait in g->old for the recordings that use them.
// A new group that fails part way was never bound, so it is destroyed whole: ycocg / scene_out stay empty and the next
// frame tries again.
static const char *s2_ensure_targets(WlSgsr2Gpu *g, uint32_t rw, uint32_t rh, uint32_t ow, uint32_t oh) {
    int lr_ch = (!g->ycocg.img || g->ycocg.w != rw || g->ycocg.h != rh);
    int hr_ch = (!g->scene_out.img || g->scene_out.w != ow || g->scene_out.h != oh);
    if (!lr_ch && !hr_ch) return NULL;
    if (g->nold + lr_ch + hr_ch > S2_OLD_MAX) return "sgsr2_targets_busy";

    const VkImageUsageFlags rw_use = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    const VkImageUsageFlags out_use = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;

    // New targets join generation targets_gen + 1; slots point at them once they are picked again.
    if (lr_ch) {
        S2Img *const lr[5] = S2_LR_GROUP(g);
        s2_retire_group(g, lr, 5, g->lr_gen);
        g->lr_gen = g->targets_gen + 1u;
        if (!s2_create_img(&g->vk, &g->ycocg,        rw, rh, VK_FORMAT_R32_UINT,            rw_use) ||
            !s2_create_img(&g->vk, &g->mda,          rw, rh, VK_FORMAT_R16G16B16A16_SFLOAT, rw_use) ||
            !s2_create_img(&g->vk, &g->mdca,         rw, rh, VK_FORMAT_R16G16B16A16_SFLOAT, rw_use) ||
            !s2_create_img(&g->vk, &g->luma_hist[0], rw, rh, VK_FORMAT_R32_UINT,            rw_use) ||
            !s2_create_img(&g->vk, &g->luma_hist[1], rw, rh, VK_FORMAT_R32_UINT,            rw_use)) {
            s2_destroy_group(g, lr, 5);
            return "sgsr2_alloc_failed";
        }
        g->need_reset = 1;
    }
    if (hr_ch) {
        S2Img *const hr[4] = S2_HR_GROUP(g);
        s2_retire_group(g, hr, 4, g->hr_gen);
        g->hr_gen = g->targets_gen + 1u;
        if (!s2_create_img(&g->vk, &g->hist[0],   ow, oh, VK_FORMAT_R16G16B16A16_SFLOAT, rw_use) ||
            !s2_create_img(&g->vk, &g->hist[1],   ow, oh, VK_FORMAT_R16G16B16A16_SFLOAT, rw_use) ||
            !s2_create_img(&g->vk, &g->scene_out, ow, oh, VK_FORMAT_R16G16B16A16_SFLOAT, out_use) ||
            !s2_create_img(&g->vk, &g->rcas_out,  ow, oh, VK_FORMAT_R16G16B16A16_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
            s2_destroy_group(g, hr, 4);
            return "sgsr2_alloc_failed";
        }
        g->need_reset = 1;
    }
    g->targets_gen++;

    S2_LOGI("Qualcomm SGSR 2 (3-pass CS) targets ready (render=%ux%u -> output=%ux%u)", rw, rh, ow, oh);
    return NULL;
}

// Points slot s at the internal targets and its uniform slot; slot parity picks the history ping-pong pair.
static void s2_write_targets(WlSgsr2Gpu *g, int s) {
    int par = s & 1;
    int prev = par ^ 1;
    VkDescriptorBufferInfo bi = { g->ubo[s / S2_DS_RING].buf, (VkDeviceSize)(s % S2_DS_RING) * S2_UBO_STRIDE, sizeof(S2Ubo) };

    VkDescriptorImageInfo yc_st  = { VK_NULL_HANDLE, g->ycocg.view, VK_IMAGE_LAYOUT_GENERAL };
    VkDescriptorImageInfo mda_st = { VK_NULL_HANDLE, g->mda.view,   VK_IMAGE_LAYOUT_GENERAL };
    VkWriteDescriptorSet w_conv[3] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[s], 0, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, NULL, &bi, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[s], 6, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &yc_st, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[s], 7, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &mda_st, NULL, NULL },
    };
    g->vk.UpdateDescriptorSets(g->vk.device, 3, w_conv, 0, NULL);

    VkDescriptorImageInfo plh_ro  = { g->sampler_nearest, g->luma_hist[prev].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo mda_ro  = { g->sampler_nearest, g->mda.view,             VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo yc_ro   = { g->sampler_nearest, g->ycocg.view,           VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo mdca_st = { VK_NULL_HANDLE,     g->mdca.view,            VK_IMAGE_LAYOUT_GENERAL };
    VkDescriptorImageInfo lh_st   = { VK_NULL_HANDLE,     g->luma_hist[par].view,  VK_IMAGE_LAYOUT_GENERAL };
    VkWriteDescriptorSet w_act[6] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_act[s], 0, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, NULL, &bi, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_act[s], 1, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &plh_ro, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_act[s], 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &mda_ro, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_act[s], 3, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &yc_ro, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_act[s], 4, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &mdca_st, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_act[s], 5, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &lh_st, NULL, NULL },
    };
    g->vk.UpdateDescriptorSets(g->vk.device, 6, w_act, 0, NULL);

    VkDescriptorImageInfo ph_ro   = { g->sampler_linear,  g->hist[prev].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo mdca_ro = { g->sampler_linear,  g->mdca.view,       VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo h_st    = { VK_NULL_HANDLE,     g->hist[par].view,  VK_IMAGE_LAYOUT_GENERAL };
    VkDescriptorImageInfo sc_st   = { VK_NULL_HANDLE,     g->scene_out.view,  VK_IMAGE_LAYOUT_GENERAL };
    VkWriteDescriptorSet w_up[6] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[s], 0, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, NULL, &bi, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[s], 1, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &ph_ro, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[s], 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &mdca_ro, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[s], 3, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &yc_ro, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[s], 4, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &h_st, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[s], 5, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &sc_st, NULL, NULL },
    };
    g->vk.UpdateDescriptorSets(g->vk.device, 6, w_up, 0, NULL);

    if (g->pipe_rcas) {
        VkDescriptorImageInfo sc_ro = { g->sampler_nearest, g->scene_out.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
        VkDescriptorImageInfo rc_st = { VK_NULL_HANDLE,     g->rcas_out.view,  VK_IMAGE_LAYOUT_GENERAL };
        VkWriteDescriptorSet w_rc[2] = {
            { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_rcas[s], 0, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &sc_ro, NULL, NULL },
            { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_rcas[s], 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &rc_st, NULL, NULL },
        };
        g->vk.UpdateDescriptorSets(g->vk.device, 2, w_rc, 0, NULL);
    }
    g->ds_gen[s] = g->targets_gen;
}

// One more pool of S2_DS_RING slots: a set per pass and a uniform slot each.
static int s2_alloc_slots(WlSgsr2Gpu *g) {
    if (g->ds_n + S2_DS_RING > S2_DS_MAX) return 0;
    const WlVkDispatch *vk = &g->vk;
    int with_rcas = g->dsl_rcas != VK_NULL_HANDLE;
    VkDescriptorPoolSize psizes[3] = {
        { VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 3 * S2_DS_RING },
        { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 14 * S2_DS_RING },
        { VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 7 * S2_DS_RING },
    };
    VkDescriptorPoolCreateInfo dpci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets = 4 * S2_DS_RING, .poolSizeCount = 3, .pPoolSizes = psizes,
    };
    VkDescriptorPool pool = VK_NULL_HANDLE;
    if (vk->CreateDescriptorPool(vk->device, &dpci, NULL, &pool) != VK_SUCCESS) return 0;

    VkDescriptorSetLayout layouts[4 * S2_DS_RING];
    for (int i = 0; i < S2_DS_RING; i++) {
        layouts[i] = g->dsl_conv;
        layouts[S2_DS_RING + i] = g->dsl_act;
        layouts[2 * S2_DS_RING + i] = g->dsl_up;
        layouts[3 * S2_DS_RING + i] = g->dsl_rcas;
    }
    VkDescriptorSet sets[4 * S2_DS_RING];
    VkDescriptorSetAllocateInfo dsai = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = pool, .descriptorSetCount = (with_rcas ? 4u : 3u) * S2_DS_RING, .pSetLayouts = layouts,
    };
    S2Buf *ub = &g->ubo[g->ds_n / S2_DS_RING];
    if (vk->AllocateDescriptorSets(vk->device, &dsai, sets) != VK_SUCCESS ||
        !s2_create_buf(vk, ub, (VkDeviceSize)S2_DS_RING * S2_UBO_STRIDE)) {
        s2_destroy_buf(vk, ub);
        vk->DestroyDescriptorPool(vk->device, pool, NULL);
        return 0;
    }
    g->dpool[g->ds_n / S2_DS_RING] = pool;
    for (int i = 0; i < S2_DS_RING; i++) {
        int s = g->ds_n + i;
        g->ds_conv[s] = sets[i];
        g->ds_act[s]  = sets[S2_DS_RING + i];
        g->ds_up[s]   = sets[2 * S2_DS_RING + i];
        g->ds_rcas[s] = with_rcas ? sets[3 * S2_DS_RING + i] : VK_NULL_HANDLE;
        g->ds_tok[s] = 0;
        g->ds_gen[s] = 0;
    }
    g->ds_n += S2_DS_RING;
    return 1;
}

// A slot of parity par whose last recording is done (more are made when all are in use), or -1.
static int s2_pick_slot(WlSgsr2Gpu *g, int par) {
    uint32_t pairs = (uint32_t)g->ds_n / 2u;
    for (uint32_t k = 0; k < pairs; k++) {
        uint32_t h = (g->ds_cursor[par] + k) % pairs;
        if (wl_retire_done(g->vk.retire, g->ds_tok[2u * h + (uint32_t)par])) {
            g->ds_cursor[par] = (h + 1u) % pairs;
            return (int)(2u * h) + par;
        }
    }
    if (!s2_alloc_slots(g)) return -1;
    uint32_t h = pairs;
    g->ds_cursor[par] = (h + 1u) % ((uint32_t)g->ds_n / 2u);
    return (int)(2u * h) + par;
}

WlSgsr2Gpu *wl_sgsr2_gpu_create(const WlVkDispatch *vk, const char *fsr4_dir) {
    if (!vk || !fsr4_dir || !*fsr4_dir) return NULL;
    if (!vk->CreateDescriptorPool || !vk->AllocateDescriptorSets ||
        !vk->UpdateDescriptorSets || !vk->CmdBindDescriptorSets) return NULL;
    // The Activate pass (built-in and downloaded alike) uses offset gathers, which need shaderImageGatherExtended.
    if (vk->gather_ext_off) {
        S2_LOGW("SGSR 2 unavailable: the game did not enable shaderImageGatherExtended");
        return NULL;
    }

    WlSgsr2Gpu *g = (WlSgsr2Gpu *)calloc(1, sizeof *g);
    if (!g) return NULL;
    g->vk = *vk;
    snprintf(g->dir, sizeof g->dir, "%s", fsr4_dir);
    g->need_reset = 1;

    VkSamplerCreateInfo sci_lin = {
        .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
        .magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR,
        .mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST,
        .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
    };
    VkSamplerCreateInfo sci_near = sci_lin;
    sci_near.magFilter = VK_FILTER_NEAREST;
    sci_near.minFilter = VK_FILTER_NEAREST;
    if (vk->CreateSampler(vk->device, &sci_lin, NULL, &g->sampler_linear) != VK_SUCCESS ||
        vk->CreateSampler(vk->device, &sci_near, NULL, &g->sampler_nearest) != VK_SUCCESS) goto fail;

    VkDescriptorSetLayoutBinding b_conv[8] = {
        {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,         1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {3, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {4, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {5, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {6, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {7, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
    };
    VkDescriptorSetLayoutBinding b_act[6] = {
        {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,         1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {3, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {4, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {5, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
    };
    VkDescriptorSetLayoutBinding b_up[7] = {
        {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,         1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {3, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {4, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {5, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {6, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
    };
    VkDescriptorSetLayoutBinding b_rcas[3] = {
        {0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
    };

    if (!s2_create_layout(vk, b_conv, 8, 0, &g->dsl_conv, &g->pl_conv) ||
        !s2_create_layout(vk, b_act,  6, 0, &g->dsl_act,  &g->pl_act) ||
        !s2_create_layout(vk, b_up,   7, 0, &g->dsl_up,   &g->pl_up)) {
        S2_LOGE("Failed to create Qualcomm SGSR 2 pipeline layouts");
        goto fail;
    }
    // DROIDDECK_UPSCALE_SGSR2_SHADERS=downloaded runs upstream's files only (for comparing the two on a device).
    const char *which = dd_upscale_env("SGSR2_SHADERS");
    int want_builtin = !(which && !strcmp(which, "downloaded"));
    int builtin = want_builtin && s2_create_passes(g, 1);
    if (!builtin) {
        if (want_builtin) S2_LOGW("SGSR 2 built-in shaders failed to build, trying the downloaded %s/sgsr2_*.spv", fsr4_dir);
        if (!s2_create_passes(g, 0)) {
            S2_LOGE("Failed to create Qualcomm SGSR 2 compute pipelines (dir=%s)", fsr4_dir);
            goto fail;
        }
    }
    S2_LOGI("SGSR 2 passes from the %s", builtin ? "built-in shaders (shaders/sgsr2_spv.h)" : "downloaded sgsr2_*.spv");
    // Optional RCAS sharpening pass (reuses fsr3_rcas.spv when user sharpness > 0%)
    s2_create_pipe(vk, fsr4_dir, "fsr3_rcas.spv", b_rcas, 3, sizeof(S2RcasPC), &g->dsl_rcas, &g->pl_rcas, &g->pipe_rcas);

    if (!s2_alloc_slots(g) ||
        !s2_create_img(vk, &g->dummy_img, 1, 1, VK_FORMAT_R16G16_SFLOAT,
                       VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        goto fail;
    }

    wl_gpu_timer_init(&g->timer, vk);
    g->ready = 1;
    S2_LOGI("Native Vulkan Qualcomm Snapdragon GSR 2 (3-pass CS) READY!");
    return g;

fail:
    wl_sgsr2_gpu_destroy(g);
    return NULL;
}

void wl_sgsr2_gpu_reset(WlSgsr2Gpu *g) {
    if (!g) return;
    g->need_reset = 1;
    g->have_prev_jitter = 0;
}

int wl_sgsr2_gpu_is_ready(const WlSgsr2Gpu *g) {
    return g && g->ready;
}

int wl_sgsr2_gpu_dispatch(WlSgsr2Gpu *g, VkCommandBuffer cb,
                          const WlFsr4FrameDesc *frame,
                          VkImage color_img, VkFormat color_fmt, uint32_t cw, uint32_t ch,
                          VkImage depth_img, VkFormat depth_fmt,
                          VkImage motion_img, VkFormat motion_fmt,
                          VkImage out_img, uint32_t ow, uint32_t oh,
                          float sharpness,
                          uint32_t *out_gpu_us,
                          uint64_t *out_dispatches,
                          const char **out_reason) {
    if (!g || !g->ready || !cb || !frame) return 0;

    uint32_t rw = frame->render_w ? frame->render_w : cw;
    uint32_t rh = frame->render_h ? frame->render_h : ch;
    if (cw && rw > cw) rw = cw;
    if (ch && rh > ch) rh = ch;
    if (!rw || !rh || !ow || !oh) return 0;

    // The final blit writes ow x oh at the output origin. The D3D11 NGX bridge passes the backing width as the output
    // size even with a non-zero origin, so only the copy is clipped to the image: the targets keep the output size.
    // Same rules as FSR 3.1 (fsr3_gpu.c), which the pipeline falls back to.
    uint32_t copy_w = ow, copy_h = oh;
    uint32_t bw = 0, bh = 0;
    VkImageUsageFlags out_usage = 0u;
    int out_known = wl_fsr4_lookup_image_info(g->vk.device, out_img, NULL, &bw, &bh, &out_usage);
    if (out_known && !(out_usage & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        if (out_reason) *out_reason = "sgsr2_output_no_transfer";
        return WL_FSR4_DISPATCH_UNSUPPORTED;
    }
    if (!out_known && frame->api_source == WLFSR4_API_NGX_DX11) {
        // Not in the layer's table (it tracks a limited number): the D3D11 NGX bridge sends the image's own extent.
        bw = frame->output.width;
        bh = frame->output.height;
    }
    if (bw && bh) {
        uint32_t ox = frame->output.subrect_x, oy = frame->output.subrect_y;
        if (ox >= bw || oy >= bh) {
            if (out_reason) *out_reason = "sgsr2_output_rect";
            return WL_FSR4_DISPATCH_UNSUPPORTED;
        }
        if (copy_w > bw - ox) copy_w = bw - ox;
        if (copy_h > bh - oy) copy_h = bh - oy;
    } else if (frame->output.subrect_x || frame->output.subrect_y) {
        // The extent is unknown, so a copy at a non-zero origin could reach past the edge.
        if (out_reason) *out_reason = "sgsr2_output_rect_unknown";
        return 0;
    }

    wl_retire_poll(g->vk.retire);
    s2_free_old(g);
    const char *t_why = s2_ensure_targets(g, rw, rh, ow, oh);
    if (t_why) {
        if (out_reason) *out_reason = t_why;
        return 0;
    }

    WlRetireToken tok = wl_retire_mark(g->vk.retire, cb);
    g->evals++;
    g->vcache_full = 0;

    VkImageView color_v = s2_get_view(g, color_img, color_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok);
    if (!color_v) {
        if (out_reason) *out_reason = g->vcache_full ? "sgsr2_views_busy" : "sgsr2_view_failed";
        return 0;
    }
    VkImageView mv_v = (motion_img != VK_NULL_HANDLE && motion_fmt != VK_FORMAT_UNDEFINED)
        ? s2_get_view(g, motion_img, motion_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok)
        : g->dummy_img.view;
    if (!mv_v) mv_v = g->dummy_img.view;

    int has_depth = 0;
    VkImageView dep_v = g->dummy_img.view;
    VkImageAspectFlags dep_bar_asp = VK_IMAGE_ASPECT_COLOR_BIT;
    if (depth_img != VK_NULL_HANDLE && depth_fmt != VK_FORMAT_UNDEFINED) {
        VkImageAspectFlags v_asp = s2_is_depth_fmt(depth_fmt) ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
        VkImageView dv = s2_get_view(g, depth_img, depth_fmt, v_asp, tok);
        if (dv) { dep_v = dv; dep_bar_asp = s2_depth_bar_aspect(depth_fmt); has_depth = 1; }
    }

    int has_reactive = 0;
    VkImage react_img = (VkImage)(uintptr_t)frame->reactive.vk_image;
    VkFormat react_fmt = (VkFormat)frame->reactive.vk_format;
    VkImageView react_v = g->dummy_img.view;
    if (react_img != VK_NULL_HANDLE) {
        if (react_fmt == VK_FORMAT_UNDEFINED) wl_fsr4_lookup_image_info(g->vk.device, react_img, &react_fmt, NULL, NULL, NULL);
        VkImageView rv = frame->reactive.vk_view ? (VkImageView)(uintptr_t)frame->reactive.vk_view
                         : (react_fmt != VK_FORMAT_UNDEFINED ? s2_get_view(g, react_img, react_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok) : VK_NULL_HANDLE);
        if (rv) { react_v = rv; has_reactive = 1; }
    }

    int has_expo_tex = 0;
    VkImage expo_img = (VkImage)(uintptr_t)frame->exposure.vk_image;
    VkFormat expo_fmt = (VkFormat)frame->exposure.vk_format;
    VkImageView expo_v = g->dummy_img.view;
    if (expo_img != VK_NULL_HANDLE) {
        if (expo_fmt == VK_FORMAT_UNDEFINED) wl_fsr4_lookup_image_info(g->vk.device, expo_img, &expo_fmt, NULL, NULL, NULL);
        VkImageView ev = frame->exposure.vk_view ? (VkImageView)(uintptr_t)frame->exposure.vk_view
                         : (expo_fmt != VK_FORMAT_UNDEFINED ? s2_get_view(g, expo_img, expo_fmt, VK_IMAGE_ASPECT_COLOR_BIT, tok) : VK_NULL_HANDLE);
        if (ev) { expo_v = ev; has_expo_tex = 1; }
    }
    // An input left on the dummy only because the cache is full would give a wrong frame: leave this one to FSR 3.1.
    if (g->vcache_full) {
        if (out_reason) *out_reason = "sgsr2_views_busy";
        return 0;
    }
    int slot = s2_pick_slot(g, (int)(g->frame_idx & 1u));
    if (slot < 0) {
        if (out_reason) *out_reason = "sgsr2_slots_busy";
        return 0;
    }
    if (g->ds_gen[slot] != g->targets_gen) s2_write_targets(g, slot);
    g->ds_tok[slot] = tok;

    const WlVkDispatch *vk = &g->vk;
    VkClearColorValue zclr; memset(&zclr, 0, sizeof zclr);
    VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };

    if (!g->dummy_img.inited) {
        s2_img_bar(vk, cb, g->dummy_img.img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                   VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
        vk->CmdClearColorImage(cb, g->dummy_img.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zclr, 1, &rng);
        s2_img_bar(vk, cb, g->dummy_img.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        g->dummy_img.inited = 1;
    }

    int cur = (int)(g->frame_idx & 1u);
    int prev = cur ^ 1;
    int do_reset = g->need_reset || !g->hist[prev].inited || !g->luma_hist[prev].inited || ((frame->flags & WLFSR4_FLAG_RESET) != 0);
    g->need_reset = 0;

    if (!g->luma_hist[prev].inited) {
        s2_img_bar(vk, cb, g->luma_hist[prev].img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                   VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
        vk->CmdClearColorImage(cb, g->luma_hist[prev].img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zclr, 1, &rng);
        s2_img_bar(vk, cb, g->luma_hist[prev].img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        g->luma_hist[prev].inited = 1;
    }
    if (!g->hist[prev].inited || do_reset) {
        // A reset also clears used history, so its stored weights cannot feed this frame's kernel (the same state as
        // the first frame). Used history was last written by the upscale pass, so wait for that write first.
        int used = g->hist[prev].inited;
        s2_img_bar(vk, cb, g->hist[prev].img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                   used ? VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                   used ? VK_ACCESS_SHADER_WRITE_BIT : 0, VK_ACCESS_TRANSFER_WRITE_BIT);
        vk->CmdClearColorImage(cb, g->hist[prev].img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zclr, 1, &rng);
        s2_img_bar(vk, cb, g->hist[prev].img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        g->hist[prev].inited = 1;
    }

    // Update per-frame input descriptors
    VkDescriptorImageInfo c_ii  = { g->sampler_nearest, color_v, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo d_ii  = { g->sampler_nearest, dep_v,   VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo mv_ii = { g->sampler_nearest, mv_v,    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo re_ii = { g->sampler_nearest, react_v, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkDescriptorImageInfo ex_ii = { g->sampler_nearest, expo_v,  VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkWriteDescriptorSet ws[7] = {
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[slot], 1, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &c_ii,  NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[slot], 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &d_ii,  NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[slot], 3, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &mv_ii, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[slot], 4, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &re_ii, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_conv[slot], 5, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &ex_ii, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_up[slot],   6, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &ex_ii, NULL, NULL },
        { VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, g->ds_rcas[slot], 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &ex_ii, NULL, NULL },
    };
    vk->UpdateDescriptorSets(vk->device, g->pipe_rcas ? 7u : 6u, ws, 0, NULL);

    // Transition game inputs -> SHADER_READ_ONLY_OPTIMAL
    VkImageLayout c_old  = frame->color.vk_layout    ? (VkImageLayout)frame->color.vk_layout    : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout m_old  = frame->motion.vk_layout   ? (VkImageLayout)frame->motion.vk_layout   : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout d_old  = frame->depth.vk_layout    ? (VkImageLayout)frame->depth.vk_layout    : VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL;
    VkImageLayout re_old = frame->reactive.vk_layout ? (VkImageLayout)frame->reactive.vk_layout : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkImageLayout ex_old = frame->exposure.vk_layout ? (VkImageLayout)frame->exposure.vk_layout : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    if (c_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, color_img, c_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                   VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    }
    if (motion_img != VK_NULL_HANDLE && m_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, motion_img, m_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                   VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    }
    if (has_depth && d_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar_asp(vk, cb, depth_img, dep_bar_asp, d_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                       VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                       VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    }
    if (has_reactive && re_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, react_img, re_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                   VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    }
    if (has_expo_tex && ex_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, expo_img, ex_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                   VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    }

    int disp_res_mv = (frame->flags & WLFSR4_FLAG_DISPLAY_RES_MV) != 0;
    float mv_w = (float)(disp_res_mv ? ow : rw);
    float mv_h = (float)(disp_res_mv ? oh : rh);
    float mvsx = (frame->mv_scale_x != 0.f ? frame->mv_scale_x : 1.f) / mv_w;
    float mvsy = (frame->mv_scale_y != 0.f ? frame->mv_scale_y : 1.f) / mv_h;

    float jcx = 0.f, jcy = 0.f;
    if ((frame->flags & WLFSR4_FLAG_MV_JITTERED) && g->have_prev_jitter && !do_reset) {
        jcx = (g->prev_jitter_x - frame->jitter_x) / (float)rw;
        jcy = (g->prev_jitter_y - frame->jitter_y) / (float)rh;
    }
    g->prev_jitter_x = frame->jitter_x;
    g->prev_jitter_y = frame->jitter_y;
    g->have_prev_jitter = 1;

    float expo = (isfinite(frame->pre_exposure) && frame->pre_exposure > 1e-4f) ? frame->pre_exposure : 1.f;
    float sharp = sharpness;
    if (!isfinite(sharp) || sharp < 0.0f) sharp = 0.0f;
    if (sharp > 1.0f) sharp = 1.0f;
    float vfov = (isfinite(frame->camera_fov_y) && frame->camera_fov_y > 0.05f && frame->camera_fov_y < 3.0f)
                 ? frame->camera_fov_y : (60.0f * 3.14159265f / 180.0f);
    float hfov_tan = tanf(vfov * 0.5f) * ((float)rw / (float)rh);

    uint32_t uflags = 0u;
    if (has_depth) uflags |= 1u;
    if (frame->flags & WLFSR4_FLAG_DEPTH_INVERTED) uflags |= 2u;
    if (disp_res_mv) uflags |= 4u;
    if (do_reset) uflags |= 8u;
    if (has_reactive) uflags |= 16u;
    if (has_expo_tex) uflags |= 32u;

    uint32_t col_base   = (uint32_t)frame->color.subrect_x    | ((uint32_t)frame->color.subrect_y    << 16);
    uint32_t dep_base   = (uint32_t)frame->depth.subrect_x    | ((uint32_t)frame->depth.subrect_y    << 16);
    uint32_t mv_base    = (uint32_t)frame->motion.subrect_x   | ((uint32_t)frame->motion.subrect_y   << 16);
    uint32_t react_base = (uint32_t)frame->reactive.subrect_x | ((uint32_t)frame->reactive.subrect_y << 16);

    S2Ubo ubo_data = {
        .renderSize = { rw, rh },
        .displaySize = { ow, oh },
        .renderSizeRcp = { 1.0f / (float)rw, 1.0f / (float)rh },
        .displaySizeRcp = { 1.0f / (float)ow, 1.0f / (float)oh },
        .jitterOffset = { frame->jitter_x, frame->jitter_y },
        .mvScale = { mvsx, mvsy },
        .jitterCancel = { jcx, jcy },
        .preExposure = expo,
        .cameraFovAngleHor = hfov_tan,
        .flags = uflags,
        .col_base = col_base,
        .dep_base = dep_base,
        .mv_base = mv_base,
        .react_base = react_base,
        .sharpness = sharp,
        .pad0 = { 0.f, 0.f },
    };
    memcpy((char *)g->ubo[slot / S2_DS_RING].mapped + (size_t)(slot % S2_DS_RING) * S2_UBO_STRIDE, &ubo_data, sizeof ubo_data);

    uint32_t tslot = wl_gpu_timer_begin(&g->timer, vk, cb);

    // ---- Pass 1: SGSR 2 Convert (rw x rh) ----
    s2_img_bar(vk, cb, g->ycocg.img, g->ycocg.inited ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    s2_img_bar(vk, cb, g->mda.img, g->mda.inited ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    vk->CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pipe_conv);
    vk->CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pl_conv, 0, 1, &g->ds_conv[slot], 0, NULL);
    vk->CmdDispatch(cb, (rw + 7u) / 8u, (rh + 7u) / 8u, 1u);
    g->ycocg.inited = 1;
    g->mda.inited = 1;

    // ---- Pass 2: SGSR 2 Activate (rw x rh) ----
    s2_img_bar(vk, cb, g->ycocg.img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    s2_img_bar(vk, cb, g->mda.img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    s2_img_bar(vk, cb, g->mdca.img, g->mdca.inited ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    s2_img_bar(vk, cb, g->luma_hist[cur].img, g->luma_hist[cur].inited ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    vk->CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pipe_act);
    vk->CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pl_act, 0, 1, &g->ds_act[slot], 0, NULL);
    vk->CmdDispatch(cb, (rw + 7u) / 8u, (rh + 7u) / 8u, 1u);
    g->mdca.inited = 1;
    g->luma_hist[cur].inited = 1;

    // ---- Pass 3: SGSR 2 Upscale (ow x oh) ----
    s2_img_bar(vk, cb, g->mdca.img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    s2_img_bar(vk, cb, g->luma_hist[cur].img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
    s2_img_bar(vk, cb, g->hist[cur].img, g->hist[cur].inited ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    s2_img_bar(vk, cb, g->scene_out.img,
               g->scene_out.inited ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
               VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT,
               VK_ACCESS_SHADER_WRITE_BIT);
    vk->CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pipe_up);
    vk->CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pl_up, 0, 1, &g->ds_up[slot], 0, NULL);
    vk->CmdDispatch(cb, (ow + 7u) / 8u, (oh + 7u) / 8u, 1u);
    g->hist[cur].inited = 1;
    g->scene_out.inited = 1;

    // Transition hist[cur] ready for next frame's PrevHistoryOutput
    s2_img_bar(vk, cb, g->hist[cur].img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
               VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

    // ---- Optional Pass 4: RCAS Sharpening (skipped completely if sharpness < 0.01 for max Adreno speed!) ----
    VkImage final_src = g->scene_out.img;
    if (g->pipe_rcas && sharp >= 0.01f) {
        s2_img_bar(vk, cb, g->scene_out.img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                   VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        s2_img_bar(vk, cb, g->rcas_out.img,
                   g->rcas_out.inited ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
                   VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                   VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
        S2RcasPC rpc = {
            frame->jitter_x, frame->jitter_y, mvsx, mvsy, jcx, jcy,
            expo, sharp, rw, rh, ow, oh, uflags, col_base, dep_base, mv_base, react_base, 0u,
        };
        vk->CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pipe_rcas);
        vk->CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, g->pl_rcas, 0, 1, &g->ds_rcas[slot], 0, NULL);
        vk->CmdPushConstants(cb, g->pl_rcas, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof rpc, &rpc);
        vk->CmdDispatch(cb, (ow + 7u) / 8u, (oh + 7u) / 8u, 1u);
        g->rcas_out.inited = 1;
        // Put scene_out back into TRANSFER_SRC_OPTIMAL sentinel state for next frame's barrier consistency
        s2_img_bar(vk, cb, g->scene_out.img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                   VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        final_src = g->rcas_out.img;
    }

    // 1:1 exact pixel blit/format-convert -> game's output image (respecting output subrect!)
    VkImageLayout o_old = frame->output.vk_layout ? (VkImageLayout)frame->output.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    s2_img_bar(vk, cb, final_src, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
               VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
    s2_img_bar(vk, cb, out_img, o_old, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
               VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
               VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);

    int32_t ox = (int32_t)frame->output.subrect_x;
    int32_t oy = (int32_t)frame->output.subrect_y;
    VkImageBlit blit = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { {0, 0, 0}, {(int32_t)copy_w, (int32_t)copy_h, 1} },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { {ox, oy, 0}, {ox + (int32_t)copy_w, oy + (int32_t)copy_h, 1} },
    };
    vk->CmdBlitImage(cb, final_src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                     out_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, VK_FILTER_NEAREST);

    s2_img_bar(vk, cb, out_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, o_old,
               VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
               VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);

    // Restore game input layouts
    if (c_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, color_img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, c_old,
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                   VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }
    if (motion_img != VK_NULL_HANDLE && m_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, motion_img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, m_old,
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                   VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }
    if (has_depth && d_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar_asp(vk, cb, depth_img, dep_bar_asp, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, d_old,
                       VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                       VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }
    if (has_reactive && re_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, react_img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, re_old,
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                   VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }
    if (has_expo_tex && ex_old != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        s2_img_bar(vk, cb, expo_img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, ex_old,
                   VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                   VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }

    wl_gpu_timer_end(&g->timer, vk, cb, tslot);
    g->frame_idx++;
    g->dispatches++;
    if (out_gpu_us) *out_gpu_us = g->timer.last_us;
    if (out_dispatches) *out_dispatches = g->dispatches;
    if (out_reason) *out_reason = (g->pipe_rcas && sharp >= 0.01f) ? "ok_sgsr2_rcas" : "ok_sgsr2_3pass";
    return 2;
}

void wl_sgsr2_gpu_destroy(WlSgsr2Gpu *g) {
    if (!g) return;
    const WlVkDispatch *vk = &g->vk;
    wl_gpu_timer_destroy(&g->timer, vk);
    for (int i = 0; i < g->vcache_n; i++) {
        if (g->vcache[i].view) vk->DestroyImageView(vk->device, g->vcache[i].view, NULL);
    }
    s2_destroy_img(vk, &g->ycocg);
    s2_destroy_img(vk, &g->mda);
    s2_destroy_img(vk, &g->mdca);
    s2_destroy_img(vk, &g->luma_hist[0]);
    s2_destroy_img(vk, &g->luma_hist[1]);
    s2_destroy_img(vk, &g->hist[0]);
    s2_destroy_img(vk, &g->hist[1]);
    s2_destroy_img(vk, &g->scene_out);
    s2_destroy_img(vk, &g->rcas_out);
    s2_destroy_img(vk, &g->dummy_img);
    for (int i = 0; i < g->nold; i++)
        for (int k = 0; k < 5; k++) s2_destroy_img(vk, &g->old[i].img[k]);
    for (int i = 0; i < g->ds_n / S2_DS_RING; i++) {
        s2_destroy_buf(vk, &g->ubo[i]);
        vk->DestroyDescriptorPool(vk->device, g->dpool[i], NULL);
    }
    if (g->pipe_conv) vk->DestroyPipeline(vk->device, g->pipe_conv, NULL);
    if (g->pipe_act) vk->DestroyPipeline(vk->device, g->pipe_act, NULL);
    if (g->pipe_up) vk->DestroyPipeline(vk->device, g->pipe_up, NULL);
    if (g->pipe_rcas) vk->DestroyPipeline(vk->device, g->pipe_rcas, NULL);
    if (g->pl_conv) vk->DestroyPipelineLayout(vk->device, g->pl_conv, NULL);
    if (g->pl_act) vk->DestroyPipelineLayout(vk->device, g->pl_act, NULL);
    if (g->pl_up) vk->DestroyPipelineLayout(vk->device, g->pl_up, NULL);
    if (g->pl_rcas) vk->DestroyPipelineLayout(vk->device, g->pl_rcas, NULL);
    if (g->dsl_conv) vk->DestroyDescriptorSetLayout(vk->device, g->dsl_conv, NULL);
    if (g->dsl_act) vk->DestroyDescriptorSetLayout(vk->device, g->dsl_act, NULL);
    if (g->dsl_up) vk->DestroyDescriptorSetLayout(vk->device, g->dsl_up, NULL);
    if (g->dsl_rcas) vk->DestroyDescriptorSetLayout(vk->device, g->dsl_rcas, NULL);
    if (g->sampler_linear) vk->DestroySampler(vk->device, g->sampler_linear, NULL);
    if (g->sampler_nearest) vk->DestroySampler(vk->device, g->sampler_nearest, NULL);
    free(g);
}
