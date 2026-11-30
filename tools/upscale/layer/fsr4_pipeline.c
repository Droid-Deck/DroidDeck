// Winlator Ludashi FSR 4.1.1 INT8 + Qualcomm Hexagon HTP v81 NPU Vulkan Pipeline
//
// Combines BananaNative's verified zero-copy AHardwareBuffer + VK_EXT_descriptor_buffer
// FSR 4.1.1 compute graph (pass-00.spv, pass-01-npu.spv, nf4_k1h.bin/nf4up_k1h.bin, pass-28.spv)
// with an asynchronous GPU-retire-gated HTP NPU worker thread so the game's Vulkan command
// buffer never deadlocks or stalls mid-recording.
#define _GNU_SOURCE
#include "fsr4_pipeline.h"
#include "fsr4_builtin.h"
#include "fsr412_lite.h"
#include "fsr411_full_gpu.h"
#include "fsr3_gpu.h"
#include "fsr4_qnn.h"

#include "dd_upscale_compat.h"
#include <float.h>
#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <time.h>
#include <unistd.h>

#define F4_TAG "DroidDeckUpscalePipe"
#define F4_LOGI(...) dd_upscale_log(DD_LOG_INFO, F4_TAG, __VA_ARGS__)
#define F4_LOGW(...) dd_upscale_log(DD_LOG_WARN, F4_TAG, __VA_ARGS__)
#define F4_LOGE(...) dd_upscale_log(DD_LOG_ERROR, F4_TAG, __VA_ARGS__)

enum {
    F4_UW            = 1920u,
    F4_UH            = 1080u,
    F4_DESC_COUNT    = 128u,
    F4_SCRATCH_BYTES = 20880256u,
    F4_CONST_BYTES   = 2048u,
    F4_VIEW_CACHE    = 64u,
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
} f4_consts;

typedef struct {
    uint32_t mips;
    uint32_t groups;
    uint32_t offset[2];
    float inverse_size[2];
    float pre_exposure;
    float pad;
} f4_spd;

_Static_assert(sizeof(f4_consts) == 104, "f4_consts size");
_Static_assert(sizeof(f4_spd) == 32, "f4_spd size");

typedef struct {
    VkBuffer buf;
    VkDeviceMemory mem;
    VkDeviceAddress addr;
    void *mapped;
    VkDeviceSize size;
} f4_buf;

typedef struct {
    VkImage img;
    VkDeviceMemory mem;
    VkImageView view;
} f4_img;

typedef struct {
    int ready, failed;
    VkPipeline p_exp, p_pre, p_k2;
    f4_buf init_buf;
} f4_preset;

typedef struct {
    VkImage img;
    VkFormat fmt;
    VkImageAspectFlags aspect;
    VkImageView view;
} f4_view_ent;

struct WlFsr4Pipeline {
    WlVkDispatch vk;
    VkPhysicalDeviceMemoryProperties memp;

    int state;   // 0 uninitialized, 1 NPU ready, -1 NPU unavailable (blit fallback only)
    int imgs_inited;
    int last_preset;
    int last_preset_slot[2];
    char dir[512];
    char last_fail_reason[64];

    wl_fsr4_qnn *qnn;
    WlFsr4Builtin *builtin;
    int builtin_tried;
    WlFsr412Lite *fsr412_lite;
    int fsr412_lite_tried;
    WlFsr411FullGpu *fsr411_full;
    int fsr411_full_tried;
    WlFsr3Gpu *fsr3_gpu;
    int fsr3_gpu_tried;
    int last_engine;
    f4_buf zc_buf;
    f4_buf retire_buf;   // 16-byte HOST_VISIBLE|COHERENT buffer written by GPU after pass-01

    VkSampler sampler;
    VkDescriptorSetLayout dsl[4];
    VkPipelineLayout pipe_lay;
    VkPhysicalDeviceDescriptorBufferPropertiesEXT db_props;
    VkDeviceSize dsl_sizes[3], dsl_offs[3], mut_stride;

    f4_buf desc_buf[2][3];
    f4_buf const_buf[2];
    f4_buf scratch_buf;

    f4_img img_hist, img_reproj, img_recurrent, img_out;
    /* Stand-in depth for callers that send none (XeSS makes depth optional): D32, cleared to "far". */
    VkImage blank_depth; VkDeviceMemory blank_depth_mem; uint32_t blank_depth_w, blank_depth_h; int blank_depth_far_zero;
    f4_img img_exp_out, img_exp_at, img_exp_mip;

    f4_preset presets[2];

    // Cached views for game images (avoid creating/destroying views every frame)
    f4_view_ent view_cache[F4_VIEW_CACHE];
    uint32_t view_next;

    // Async HTP NPU worker state (GPU-retire gated, zero deadlock)
    pthread_t worker_tid;
    int worker_started;
    pthread_mutex_t work_mu;
    pthread_cond_t work_cv;
    int worker_stop;
    uint32_t pending_seq;
    int pending_slot;
    int pending_preset;
    volatile int npu_ready_slot;         // -1 until first HTP frame completes, else 0 or 1
    volatile int npu_busy_slot;          // -1 when idle, else 0 or 1 currently executing on HTP
    volatile uint64_t npu_dispatches;
    volatile uint32_t last_htp_us;
    volatile int npu_fatal;

    uint64_t frame_idx;
    float prev_pre_exp;
    struct timespec last_ts;
};

static uint32_t round_up(uint32_t v, uint32_t m) { return (v + m - 1u) / m * m; }
static uint32_t div_up(uint32_t v, uint32_t d) { return (v + d - 1u) / d; }

static int env_int(const char *key, int def) {
    const char *v = dd_upscale_env(key);
    return v ? atoi(v) : def;
}

static float env_float(const char *key, float def) {
    const char *v = dd_upscale_env(key);
    return v ? (float)atof(v) : def;
}

static uint32_t pick_mem_type(const VkPhysicalDeviceMemoryProperties *mp, uint32_t bits, VkMemoryPropertyFlags want) {
    for (uint32_t i = 0; i < mp->memoryTypeCount; i++) {
        if ((bits & (1u << i)) && (mp->memoryTypes[i].propertyFlags & want) == want) return i;
    }
    for (uint32_t i = 0; i < mp->memoryTypeCount; i++) {
        if (bits & (1u << i)) return i;
    }
    return UINT32_MAX;
}

static uint8_t *load_file_bytes(const char *path, size_t *out_sz) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long len = ftell(f);
    if (len <= 0 || len > 64L * 1024L * 1024L || fseek(f, 0, SEEK_SET) != 0) { fclose(f); return NULL; }
    uint8_t *buf = (uint8_t *)malloc((size_t)len);
    if (!buf) { fclose(f); return NULL; }
    size_t got = fread(buf, 1, (size_t)len, f);
    fclose(f);
    if (got != (size_t)len) { free(buf); return NULL; }
    *out_sz = (size_t)len;
    return buf;
}

static int buf_make(WlFsr4Pipeline *p, VkDeviceSize sz, VkBufferUsageFlags usage,
                    VkMemoryPropertyFlags props, int bda, int map, f4_buf *out) {
    memset(out, 0, sizeof *out);
    VkBufferCreateInfo bi = {
        VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = sz,
        .usage = usage | (bda ? VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT : 0),
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if (p->vk.CreateBuffer(p->vk.device, &bi, NULL, &out->buf) != VK_SUCCESS) return 0;
    VkMemoryRequirements mr;
    p->vk.GetBufferMemoryRequirements(p->vk.device, out->buf, &mr);
    uint32_t mt = pick_mem_type(&p->memp, mr.memoryTypeBits, props);
    if (mt == UINT32_MAX) { p->vk.DestroyBuffer(p->vk.device, out->buf, NULL); out->buf = VK_NULL_HANDLE; return 0; }
    VkMemoryAllocateFlagsInfo afi = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO, .flags = bda ? VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT : 0};
    VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = bda ? &afi : NULL, .allocationSize = mr.size, .memoryTypeIndex = mt};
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
        VkBufferDeviceAddressInfo bdi = {VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO, .buffer = out->buf};
        out->addr = p->vk.GetBufferDeviceAddress(p->vk.device, &bdi);
    }
    out->size = sz;
    return 1;
}

static void buf_free(WlFsr4Pipeline *p, f4_buf *b) {
    if (!b->buf && !b->mem) return;
    if (b->mapped && b->mem) p->vk.UnmapMemory(p->vk.device, b->mem);
    if (b->buf) p->vk.DestroyBuffer(p->vk.device, b->buf, NULL);
    if (b->mem) p->vk.FreeMemory(p->vk.device, b->mem, NULL);
    memset(b, 0, sizeof *b);
}

static int img_make(WlFsr4Pipeline *p, uint32_t w, uint32_t h, VkFormat fmt, VkImageUsageFlags usage, f4_img *out) {
    memset(out, 0, sizeof *out);
    VkImageCreateInfo ici = {
        VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = fmt, .extent = {w, h, 1}, .mipLevels = 1,
        .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = usage, .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if (p->vk.CreateImage(p->vk.device, &ici, NULL, &out->img) != VK_SUCCESS) return 0;
    VkMemoryRequirements mr;
    p->vk.GetImageMemoryRequirements(p->vk.device, out->img, &mr);
    uint32_t mt = pick_mem_type(&p->memp, mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mt == UINT32_MAX) { p->vk.DestroyImage(p->vk.device, out->img, NULL); out->img = VK_NULL_HANDLE; return 0; }
    VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = mr.size, .memoryTypeIndex = mt};
    if (p->vk.AllocateMemory(p->vk.device, &ai, NULL, &out->mem) != VK_SUCCESS ||
        p->vk.BindImageMemory(p->vk.device, out->img, out->mem, 0) != VK_SUCCESS) {
        if (out->mem) p->vk.FreeMemory(p->vk.device, out->mem, NULL);
        p->vk.DestroyImage(p->vk.device, out->img, NULL);
        memset(out, 0, sizeof *out);
        return 0;
    }
    VkImageViewCreateInfo vi = {
        VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = out->img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    if (p->vk.CreateImageView(p->vk.device, &vi, NULL, &out->view) != VK_SUCCESS) {
        p->vk.FreeMemory(p->vk.device, out->mem, NULL);
        p->vk.DestroyImage(p->vk.device, out->img, NULL);
        memset(out, 0, sizeof *out);
        return 0;
    }
    return 1;
}

static void img_free(WlFsr4Pipeline *p, f4_img *im) {
    if (im->view) p->vk.DestroyImageView(p->vk.device, im->view, NULL);
    if (im->img) p->vk.DestroyImage(p->vk.device, im->img, NULL);
    if (im->mem) p->vk.FreeMemory(p->vk.device, im->mem, NULL);
    memset(im, 0, sizeof *im);
}

static VkPipeline make_compute_pipe(WlFsr4Pipeline *p, const char *path, int pin_w64) {
    size_t sz = 0;
    uint8_t *bytes = load_file_bytes(path, &sz);
    if (!bytes || (sz & 3u)) { free(bytes); F4_LOGE("cannot load SPIR-V %s", path); return VK_NULL_HANDLE; }
    VkShaderModuleCreateInfo smi = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = sz, .pCode = (const uint32_t *)bytes};
    VkShaderModule mod = VK_NULL_HANDLE;
    VkResult r = p->vk.CreateShaderModule(p->vk.device, &smi, NULL, &mod);
    free(bytes);
    if (r != VK_SUCCESS || !mod) { F4_LOGE("vkCreateShaderModule(%s) rc=%d", path, r); return VK_NULL_HANDLE; }

    int use_w64 = pin_w64 && (p->vk.subgroup_req_stages & VK_SHADER_STAGE_COMPUTE_BIT) &&
                  p->vk.subgroup_min <= 64u && p->vk.subgroup_max >= 64u;
    VkPipelineShaderStageRequiredSubgroupSizeCreateInfo w64 = {
        VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO,
        .requiredSubgroupSize = 64u,
    };
    VkComputePipelineCreateInfo ci = {
        VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .flags = VK_PIPELINE_CREATE_DESCRIPTOR_BUFFER_BIT_EXT,
        .stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, use_w64 ? &w64 : NULL, 0, VK_SHADER_STAGE_COMPUTE_BIT, mod, "main", NULL},
        .layout = p->pipe_lay,
    };
    VkPipeline pipe = VK_NULL_HANDLE;
    r = p->vk.CreateComputePipelines(p->vk.device, VK_NULL_HANDLE, 1, &ci, NULL, &pipe);
    p->vk.DestroyShaderModule(p->vk.device, mod, NULL);
    if (r != VK_SUCCESS) { F4_LOGE("vkCreateComputePipelines(%s) rc=%d", path, r); return VK_NULL_HANDLE; }
    return pipe;
}

static void write_buf_desc(WlFsr4Pipeline *p, int slot, uint32_t idx, const f4_buf *b) {
    VkDescriptorAddressInfoEXT ai = {VK_STRUCTURE_TYPE_DESCRIPTOR_ADDRESS_INFO_EXT, .address = b->addr, .range = b->size};
    VkDescriptorGetInfoEXT di = {VK_STRUCTURE_TYPE_DESCRIPTOR_GET_INFO_EXT, .type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .data = {.pStorageBuffer = &ai}};
    VkDeviceSize off = p->dsl_offs[2] + (VkDeviceSize)idx * p->mut_stride;
    p->vk.GetDescriptorEXT(p->vk.device, &di, p->db_props.storageBufferDescriptorSize, (uint8_t *)p->desc_buf[slot][2].mapped + off);
}

static void write_img_desc(WlFsr4Pipeline *p, int slot, uint32_t idx, VkDescriptorType type, VkImageView view) {
    VkDescriptorImageInfo ii = {
        .imageView = view,
        .imageLayout = (type == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE) ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL,
    };
    VkDescriptorGetInfoEXT di = {VK_STRUCTURE_TYPE_DESCRIPTOR_GET_INFO_EXT, .type = type};
    size_t sz = (type == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE) ? p->db_props.sampledImageDescriptorSize : p->db_props.storageImageDescriptorSize;
    if (type == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE) di.data.pSampledImage = &ii;
    else di.data.pStorageImage = &ii;
    VkDeviceSize off = p->dsl_offs[1] + (VkDeviceSize)idx * p->mut_stride;
    p->vk.GetDescriptorEXT(p->vk.device, &di, sz, (uint8_t *)p->desc_buf[slot][1].mapped + off);
}

static void img_bar2(WlFsr4Pipeline *p, VkCommandBuffer cb, VkImage img, VkImageAspectFlags asp,
                     VkImageLayout old_l, VkImageLayout new_l,
                     VkPipelineStageFlags2 src_s, VkAccessFlags2 src_a,
                     VkPipelineStageFlags2 dst_s, VkAccessFlags2 dst_a) {
    VkImageMemoryBarrier2 b = {
        VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2,
        .srcStageMask = src_s, .srcAccessMask = src_a,
        .dstStageMask = dst_s, .dstAccessMask = dst_a,
        .oldLayout = old_l, .newLayout = new_l,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img, .subresourceRange = {asp, 0, 1, 0, 1},
    };
    VkDependencyInfo dep = {VK_STRUCTURE_TYPE_DEPENDENCY_INFO, .imageMemoryBarrierCount = 1, .pImageMemoryBarriers = &b};
    p->vk.CmdPipelineBarrier2(cb, &dep);
}

static void blank_depth_free(WlFsr4Pipeline *p) {
    if (p->blank_depth) p->vk.DestroyImage(p->vk.device, p->blank_depth, NULL);
    if (p->blank_depth_mem) p->vk.FreeMemory(p->vk.device, p->blank_depth_mem, NULL);
    p->blank_depth = VK_NULL_HANDLE; p->blank_depth_mem = VK_NULL_HANDLE;
    p->blank_depth_w = p->blank_depth_h = 0;
}

/* A render-sized D32 depth image cleared to the far plane (0 with inverted depth, 1 otherwise), left in
 * SHADER_READ_ONLY_OPTIMAL like a game's depth input. Only for callers that pass no depth at all: FSR 4
 * then reconstructs from colour and motion alone instead of being skipped. */
static VkImage blank_depth_get(WlFsr4Pipeline *p, VkCommandBuffer cb, uint32_t w, uint32_t h, int inverted) {
    if (p->blank_depth && p->blank_depth_w == w && p->blank_depth_h == h && p->blank_depth_far_zero == inverted)
        return p->blank_depth;
    blank_depth_free(p);
    VkImageCreateInfo ici = {
        VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_D32_SFLOAT, .extent = {w, h, 1}, .mipLevels = 1,
        .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if (p->vk.CreateImage(p->vk.device, &ici, NULL, &p->blank_depth) != VK_SUCCESS) { p->blank_depth = VK_NULL_HANDLE; return VK_NULL_HANDLE; }
    VkMemoryRequirements mr;
    p->vk.GetImageMemoryRequirements(p->vk.device, p->blank_depth, &mr);
    uint32_t mt = pick_mem_type(&p->memp, mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = mr.size, .memoryTypeIndex = mt};
    if (mt == UINT32_MAX || p->vk.AllocateMemory(p->vk.device, &ai, NULL, &p->blank_depth_mem) != VK_SUCCESS ||
        p->vk.BindImageMemory(p->vk.device, p->blank_depth, p->blank_depth_mem, 0) != VK_SUCCESS) {
        blank_depth_free(p);
        return VK_NULL_HANDLE;
    }
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1};
    img_bar2(p, cb, p->blank_depth, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
             VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
    VkClearDepthStencilValue far = {inverted ? 0.0f : 1.0f, 0};
    p->vk.CmdClearDepthStencilImage(cb, p->blank_depth, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &far, 1, &range);
    img_bar2(p, cb, p->blank_depth, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
             VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT);
    p->blank_depth_w = w; p->blank_depth_h = h; p->blank_depth_far_zero = inverted;
    F4_LOGI("the game sends no depth; a %ux%u stand-in (far = %d) is used", w, h, inverted ? 0 : 1);
    return p->blank_depth;
}


static void mem_bar2(WlFsr4Pipeline *p, VkCommandBuffer cb,
                     VkPipelineStageFlags2 src_s, VkAccessFlags2 src_a,
                     VkPipelineStageFlags2 dst_s, VkAccessFlags2 dst_a) {
    VkMemoryBarrier2 b = {VK_STRUCTURE_TYPE_MEMORY_BARRIER_2, .srcStageMask = src_s, .srcAccessMask = src_a, .dstStageMask = dst_s, .dstAccessMask = dst_a};
    VkDependencyInfo dep = {VK_STRUCTURE_TYPE_DEPENDENCY_INFO, .memoryBarrierCount = 1, .pMemoryBarriers = &b};
    p->vk.CmdPipelineBarrier2(cb, &dep);
}

static void buf_foreign_bar2(WlFsr4Pipeline *p, VkCommandBuffer cb, VkBuffer buf, VkDeviceSize sz,
                             uint32_t src_qf, uint32_t dst_qf,
                             VkPipelineStageFlags2 src_s, VkAccessFlags2 src_a,
                             VkPipelineStageFlags2 dst_s, VkAccessFlags2 dst_a) {
    VkBufferMemoryBarrier2 b = {
        VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2,
        .srcStageMask = src_s, .srcAccessMask = src_a,
        .dstStageMask = dst_s, .dstAccessMask = dst_a,
        .srcQueueFamilyIndex = src_qf, .dstQueueFamilyIndex = dst_qf,
        .buffer = buf, .offset = 0, .size = sz,
    };
    VkDependencyInfo dep = {VK_STRUCTURE_TYPE_DEPENDENCY_INFO, .bufferMemoryBarrierCount = 1, .pBufferMemoryBarriers = &b};
    p->vk.CmdPipelineBarrier2(cb, &dep);
}

static VkImageView get_cached_view(WlFsr4Pipeline *p, VkImage img, VkFormat fmt, VkImageAspectFlags aspect) {
    for (uint32_t i = 0; i < F4_VIEW_CACHE; i++) {
        if (p->view_cache[i].img == img && p->view_cache[i].fmt == fmt && p->view_cache[i].aspect == aspect && p->view_cache[i].view)
            return p->view_cache[i].view;
    }
    VkImageViewCreateInfo vi = {
        VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = {aspect, 0, 1, 0, 1},
    };
    VkImageView view = VK_NULL_HANDLE;
    if (p->vk.CreateImageView(p->vk.device, &vi, NULL, &view) != VK_SUCCESS) return VK_NULL_HANDLE;
    uint32_t idx = p->view_next++ % F4_VIEW_CACHE;
    if (p->view_cache[idx].view) p->vk.DestroyImageView(p->vk.device, p->view_cache[idx].view, NULL);
    p->view_cache[idx] = (f4_view_ent){img, fmt, aspect, view};
    return view;
}

static void *npu_worker_main(void *arg) {
    WlFsr4Pipeline *p = (WlFsr4Pipeline *)arg;
    prctl(PR_SET_NAME, "wl-fsr4-htp", 0, 0, 0);
    F4_LOGI("HTP NPU worker thread started");
    for (;;) {
        pthread_mutex_lock(&p->work_mu);
        while (!p->worker_stop && p->pending_seq == 0) {
            pthread_cond_wait(&p->work_cv, &p->work_mu);
        }
        if (p->worker_stop) {
            pthread_mutex_unlock(&p->work_mu);
            break;
        }
        uint32_t target_seq = p->pending_seq;
        int slot = p->pending_slot;
        int preset = p->pending_preset;
        p->pending_seq = 0;
        __atomic_store_n(&p->npu_busy_slot, slot, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&p->work_mu);

        // Wait until the GPU has actually retired pass-01-npu.spv into zc_buf[slot]
        volatile uint32_t *retire_word = (volatile uint32_t *)p->retire_buf.mapped;
        int spins = 0;
        while (!__atomic_load_n(&p->worker_stop, __ATOMIC_ACQUIRE)) {
            uint32_t done = __atomic_load_n(retire_word, __ATOMIC_ACQUIRE);
            if ((int32_t)(done - target_seq) >= 0) break;
            if (++spins < 100) usleep(100);
            else if (spins < 1000) usleep(500);
            else {
                // Safety timeout (~500ms) so a dropped command buffer never wedges the worker
                F4_LOGW("HTP worker retire timeout (want=%u saw=%u)", target_seq, done);
                break;
            }
        }
        if (__atomic_load_n(&p->worker_stop, __ATOMIC_ACQUIRE)) break;

        double htp_ms = 0.0;
        if (!wl_fsr4_qnn_exec(p->qnn, preset, slot, &htp_ms)) {
            __atomic_store_n(&p->npu_fatal, 1, __ATOMIC_RELEASE);
            __atomic_store_n(&p->npu_busy_slot, -1, __ATOMIC_RELEASE);
            F4_LOGE("HTP worker: graphExecute failed; switching to fallback");
            break;
        }

        uint64_t n = __atomic_add_fetch(&p->npu_dispatches, 1u, __ATOMIC_RELAXED);
        __atomic_store_n(&p->last_htp_us, (uint32_t)(htp_ms * 1000.0), __ATOMIC_RELAXED);
        __atomic_store_n(&p->npu_ready_slot, slot, __ATOMIC_RELEASE);
        __atomic_store_n(&p->npu_busy_slot, -1, __ATOMIC_RELEASE);

        if (n == 1u || (n % 240u) == 0u || env_int("LOG", 0) >= 2) {
            F4_LOGI("HTP v81 dispatch #%llu preset=%s slot=%d htp=%.2f ms",
                    (unsigned long long)n, preset == WL_FSR4_PRESET_ULTRAPERF ? "ultraperf" : "perf", slot, htp_ms);
        }
    }
    return NULL;
}

static int ensure_preset(WlFsr4Pipeline *p, int preset) {
    f4_preset *pr = &p->presets[preset];
    if (pr->ready) return 1;
    if (pr->failed) return 0;

    if (!wl_fsr4_qnn_load_preset(p->qnn, preset)) { pr->failed = 1; return 0; }

    const char *sub = (preset == WL_FSR4_PRESET_ULTRAPERF) ? "ultraperf" : "performance";
    char path[600];
    snprintf(path, sizeof path, "%s/1080/%s/initializers.bin", p->dir, sub);
    size_t isz = 0;
    uint8_t *ib = load_file_bytes(path, &isz);
    if (!ib || !buf_make(p, isz, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                         VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                         1, 1, &pr->init_buf)) {
        free(ib);
        F4_LOGE("initializers buffer failed (%s)", path);
        pr->failed = 1;
        return 0;
    }
    memcpy(pr->init_buf.mapped, ib, isz);
    free(ib);

    snprintf(path, sizeof path, "%s/1080/%s/pass-00.spv", p->dir, sub);
    pr->p_exp = make_compute_pipe(p, path, 0);
    snprintf(path, sizeof path, "%s/1080/%s/pass-01-npu.spv", p->dir, sub);
    pr->p_pre = make_compute_pipe(p, path, 1);
    snprintf(path, sizeof path, "%s/1080/%s/pass-28.spv", p->dir, sub);
    pr->p_k2 = make_compute_pipe(p, path, 0);
    if (!pr->p_exp || !pr->p_pre || !pr->p_k2) {
        if (pr->p_exp) p->vk.DestroyPipeline(p->vk.device, pr->p_exp, NULL);
        if (pr->p_pre) p->vk.DestroyPipeline(p->vk.device, pr->p_pre, NULL);
        if (pr->p_k2) p->vk.DestroyPipeline(p->vk.device, pr->p_k2, NULL);
        pr->p_exp = pr->p_pre = pr->p_k2 = VK_NULL_HANDLE;
        buf_free(p, &pr->init_buf);
        pr->failed = 1;
        return 0;
    }

    pr->ready = 1;
    F4_LOGI("Vulkan FSR 4.1.1 preset '%s' compiled (3 compute pipelines, init=%zu B)", sub, isz);
    return 1;
}

static void f4_cleanup_npu(WlFsr4Pipeline *p) {
    if (p->worker_started) {
        pthread_mutex_lock(&p->work_mu);
        p->worker_stop = 1;
        pthread_cond_broadcast(&p->work_cv);
        pthread_mutex_unlock(&p->work_mu);
        pthread_join(p->worker_tid, NULL);
        p->worker_started = 0;
    }
    for (int i = 0; i < 2; i++) {
        if (p->presets[i].p_exp) p->vk.DestroyPipeline(p->vk.device, p->presets[i].p_exp, NULL);
        if (p->presets[i].p_pre) p->vk.DestroyPipeline(p->vk.device, p->presets[i].p_pre, NULL);
        if (p->presets[i].p_k2) p->vk.DestroyPipeline(p->vk.device, p->presets[i].p_k2, NULL);
        buf_free(p, &p->presets[i].init_buf);
        memset(&p->presets[i], 0, sizeof p->presets[i]);
    }
    img_free(p, &p->img_hist);
    img_free(p, &p->img_reproj);
    img_free(p, &p->img_recurrent);
    img_free(p, &p->img_out);
    img_free(p, &p->img_exp_out);
    img_free(p, &p->img_exp_at);
    img_free(p, &p->img_exp_mip);
    for (int s = 0; s < 2; s++) {
        for (int b = 0; b < 3; b++) buf_free(p, &p->desc_buf[s][b]);
        buf_free(p, &p->const_buf[s]);
        p->last_preset_slot[s] = -1;
    }
    buf_free(p, &p->scratch_buf);
    buf_free(p, &p->retire_buf);
    if (p->pipe_lay) { p->vk.DestroyPipelineLayout(p->vk.device, p->pipe_lay, NULL); p->pipe_lay = VK_NULL_HANDLE; }
    for (int i = 0; i < 4; i++) {
        if (p->dsl[i]) { p->vk.DestroyDescriptorSetLayout(p->vk.device, p->dsl[i], NULL); p->dsl[i] = VK_NULL_HANDLE; }
    }
    if (p->sampler) { p->vk.DestroySampler(p->vk.device, p->sampler, NULL); p->sampler = VK_NULL_HANDLE; }
    buf_free(p, &p->zc_buf);
    if (p->qnn) { wl_fsr4_qnn_free(p->qnn); p->qnn = NULL; }
    p->imgs_inited = 0;
    p->last_preset = -1;
}

static VkImageAspectFlags depth_barrier_aspect(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_D16_UNORM_S8_UINT:
        case VK_FORMAT_D24_UNORM_S8_UINT:
        case VK_FORMAT_D32_SFLOAT_S8_UINT:
            return VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        default:
            return VK_IMAGE_ASPECT_DEPTH_BIT;
    }
}

static int f4_ensure_ready(WlFsr4Pipeline *p, int initial_preset) {
    if (p->npu_fatal) { snprintf(p->last_fail_reason, sizeof p->last_fail_reason, "qnn_exec_fail"); return 0; }
    if (p->state > 0) return ensure_preset(p, initial_preset);
    if (p->state < 0) return 0;

    if (!p->vk.has_desc_buf || !p->vk.has_mut_desc || !p->vk.has_ext_ahb || !p->vk.has_bda ||
        !p->vk.has_f16 || !p->vk.has_int_dot || !p->vk.has_sync2 ||
        !p->vk.CmdBindDescriptorBuffersEXT || !p->vk.CmdSetDescriptorBufferOffsetsEXT ||
        !p->vk.CmdBindDescriptorBufferEmbeddedSamplersEXT || !p->vk.GetDescriptorSetLayoutSizeEXT ||
        !p->vk.GetDescriptorSetLayoutBindingOffsetEXT || !p->vk.GetDescriptorEXT ||
        !p->vk.GetAndroidHardwareBufferPropertiesANDROID || !p->vk.CmdPipelineBarrier2) {
        F4_LOGW("Vulkan extensions/features unavailable (db=%d mut=%d ahb=%d bda=%d f16=%d dot=%d sync2=%d); using GPU blit fallback",
                p->vk.has_desc_buf, p->vk.has_mut_desc, p->vk.has_ext_ahb, p->vk.has_bda,
                p->vk.has_f16, p->vk.has_int_dot, p->vk.has_sync2);
        snprintf(p->last_fail_reason, sizeof p->last_fail_reason, "missing_vk_ext");
        p->state = -1;
        return 0;
    }

    const char *dir = dd_upscale_dir();
    if (!dir) {
        F4_LOGW("DROIDDECK_UPSCALE_DIR is not set; using GPU blit fallback");
        snprintf(p->last_fail_reason, sizeof p->last_fail_reason, "missing_assets");
        p->state = -1;
        return 0;
    }
    snprintf(p->dir, sizeof p->dir, "%s", dir);

    const char *pwr = dd_upscale_env("POWER");
    if (!pwr) pwr = "turbo";

    p->qnn = wl_fsr4_qnn_init(p->dir, initial_preset, pwr);
    if (!p->qnn) {
        F4_LOGW("QNN HTP v81 init failed (dir=%s); using GPU blit fallback", p->dir);
        snprintf(p->last_fail_reason, sizeof p->last_fail_reason, "missing_qnn_pack");
        p->state = -1;
        return 0;
    }

    struct AHardwareBuffer *ahb = (struct AHardwareBuffer *)wl_fsr4_qnn_ahb(p->qnn);
    VkAndroidHardwareBufferPropertiesANDROID ap = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID };
    if (!ahb || p->vk.GetAndroidHardwareBufferPropertiesANDROID(p->vk.device, ahb, &ap) != VK_SUCCESS) {
        F4_LOGE("vkGetAndroidHardwareBufferPropertiesANDROID failed");
        f4_cleanup_npu(p); p->state = -1; return 0;
    }

    VkExternalMemoryBufferCreateInfo emb = {
        VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
    };
    VkBufferCreateInfo zbi = {
        VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .pNext = &emb, .size = WL_FSR4_AHB_BYTES,
        .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT |
                 VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if (p->vk.CreateBuffer(p->vk.device, &zbi, NULL, &p->zc_buf.buf) != VK_SUCCESS) {
        F4_LOGE("zero-copy VkBuffer create failed");
        f4_cleanup_npu(p); p->state = -1; return 0;
    }
    VkMemoryRequirements mr;
    p->vk.GetBufferMemoryRequirements(p->vk.device, p->zc_buf.buf, &mr);
    uint32_t bits = ap.memoryTypeBits & mr.memoryTypeBits;
    if (!bits) bits = ap.memoryTypeBits;
    uint32_t mt = pick_mem_type(&p->memp, bits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    VkMemoryDedicatedAllocateInfo dai = {VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .buffer = p->zc_buf.buf};
    VkImportAndroidHardwareBufferInfoANDROID ia = {VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .pNext = &dai, .buffer = ahb};
    VkMemoryAllocateFlagsInfo afi = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO, .pNext = &ia, .flags = VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT};
    VkMemoryAllocateInfo mai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &afi, .allocationSize = ap.allocationSize, .memoryTypeIndex = mt};
    if (mt == UINT32_MAX || p->vk.AllocateMemory(p->vk.device, &mai, NULL, &p->zc_buf.mem) != VK_SUCCESS ||
        p->vk.BindBufferMemory(p->vk.device, p->zc_buf.buf, p->zc_buf.mem, 0) != VK_SUCCESS) {
        F4_LOGE("zero-copy AHB import/bind failed");
        f4_cleanup_npu(p); p->state = -1; return 0;
    }
    VkBufferDeviceAddressInfo bdi = {VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO, .buffer = p->zc_buf.buf};
    p->zc_buf.addr = p->vk.GetBufferDeviceAddress(p->vk.device, &bdi);
    p->zc_buf.size = WL_FSR4_AHB_BYTES;

    if (!buf_make(p, 64u, VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                  VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                  0, 1, &p->retire_buf)) {
        f4_cleanup_npu(p); p->state = -1; return 0;
    }
    memset(p->retire_buf.mapped, 0, 64u);

    VkSamplerCreateInfo si = {
        VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO,
        .magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR, .mipmapMode = VK_SAMPLER_MIPMAP_MODE_LINEAR,
        .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .maxAnisotropy = 16.0f, .compareOp = VK_COMPARE_OP_NEVER, .maxLod = FLT_MAX,
        .borderColor = VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK,
    };
    if (p->vk.CreateSampler(p->vk.device, &si, NULL, &p->sampler) != VK_SUCCESS) {
        f4_cleanup_npu(p); p->state = -1; return 0;
    }

    static const VkDescriptorType mut_types[6] = {
        VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER,
        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER,
    };
    const VkMutableDescriptorTypeListEXT mut_list = {6, mut_types};
    const VkDescriptorBindingFlags var_flag = VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT;

    {
        VkDescriptorSetLayoutBinding b0 = {0, VK_DESCRIPTOR_TYPE_SAMPLER, F4_DESC_COUNT, VK_SHADER_STAGE_COMPUTE_BIT, NULL};
        VkDescriptorSetLayoutBindingFlagsCreateInfo bf = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO, .bindingCount = 1, .pBindingFlags = &var_flag};
        VkDescriptorSetLayoutCreateInfo dci = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .pNext = &bf, .flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT, .bindingCount = 1, .pBindings = &b0};
        if (p->vk.CreateDescriptorSetLayout(p->vk.device, &dci, NULL, &p->dsl[0]) != VK_SUCCESS) { f4_cleanup_npu(p); p->state = -1; return 0; }
    }
    {
        VkDescriptorSetLayoutBinding bs[2] = {
            {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 4, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
            {1, VK_DESCRIPTOR_TYPE_MUTABLE_EXT, F4_DESC_COUNT, VK_SHADER_STAGE_COMPUTE_BIT, NULL},
        };
        VkDescriptorBindingFlags fls[2] = {0, var_flag};
        VkMutableDescriptorTypeListEXT lists[2] = {{0, NULL}, mut_list};
        VkMutableDescriptorTypeCreateInfoEXT mtc = {VK_STRUCTURE_TYPE_MUTABLE_DESCRIPTOR_TYPE_CREATE_INFO_EXT, .mutableDescriptorTypeListCount = 2, .pMutableDescriptorTypeLists = lists};
        VkDescriptorSetLayoutBindingFlagsCreateInfo bf = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO, .pNext = &mtc, .bindingCount = 2, .pBindingFlags = fls};
        VkDescriptorSetLayoutCreateInfo dci = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .pNext = &bf, .flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT, .bindingCount = 2, .pBindings = bs};
        if (p->vk.CreateDescriptorSetLayout(p->vk.device, &dci, NULL, &p->dsl[1]) != VK_SUCCESS) { f4_cleanup_npu(p); p->state = -1; return 0; }
    }
    {
        VkDescriptorSetLayoutBinding b0 = {0, VK_DESCRIPTOR_TYPE_MUTABLE_EXT, F4_DESC_COUNT, VK_SHADER_STAGE_COMPUTE_BIT, NULL};
        VkMutableDescriptorTypeCreateInfoEXT mtc = {VK_STRUCTURE_TYPE_MUTABLE_DESCRIPTOR_TYPE_CREATE_INFO_EXT, .mutableDescriptorTypeListCount = 1, .pMutableDescriptorTypeLists = &mut_list};
        VkDescriptorSetLayoutBindingFlagsCreateInfo bf = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO, .pNext = &mtc, .bindingCount = 1, .pBindingFlags = &var_flag};
        VkDescriptorSetLayoutCreateInfo dci = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .pNext = &bf, .flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT, .bindingCount = 1, .pBindings = &b0};
        if (p->vk.CreateDescriptorSetLayout(p->vk.device, &dci, NULL, &p->dsl[2]) != VK_SUCCESS) { f4_cleanup_npu(p); p->state = -1; return 0; }
    }
    {
        VkDescriptorSetLayoutBinding b0 = {0, VK_DESCRIPTOR_TYPE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, &p->sampler};
        VkDescriptorSetLayoutCreateInfo dci = {
            VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
            .flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_DESCRIPTOR_BUFFER_BIT_EXT | VK_DESCRIPTOR_SET_LAYOUT_CREATE_EMBEDDED_IMMUTABLE_SAMPLERS_BIT_EXT,
            .bindingCount = 1, .pBindings = &b0,
        };
        if (p->vk.CreateDescriptorSetLayout(p->vk.device, &dci, NULL, &p->dsl[3]) != VK_SUCCESS) { f4_cleanup_npu(p); p->state = -1; return 0; }
    }
    {
        VkPushConstantRange pr = {VK_SHADER_STAGE_COMPUTE_BIT, 0, 24};
        VkPipelineLayoutCreateInfo pli = {VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 4, .pSetLayouts = p->dsl, .pushConstantRangeCount = 1, .pPushConstantRanges = &pr};
        if (p->vk.CreatePipelineLayout(p->vk.device, &pli, NULL, &p->pipe_lay) != VK_SUCCESS) { f4_cleanup_npu(p); p->state = -1; return 0; }
    }

    p->db_props = (VkPhysicalDeviceDescriptorBufferPropertiesEXT){ .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_BUFFER_PROPERTIES_EXT };
    VkPhysicalDeviceProperties2 p2 = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &p->db_props};
    p->vk.GetPhysicalDeviceProperties2(p->vk.phys_dev, &p2);
    static const uint32_t db_bind[3] = {0, 1, 0};
    for (int i = 0; i < 3; i++) {
        p->vk.GetDescriptorSetLayoutSizeEXT(p->vk.device, p->dsl[i], &p->dsl_sizes[i]);
        p->vk.GetDescriptorSetLayoutBindingOffsetEXT(p->vk.device, p->dsl[i], db_bind[i], &p->dsl_offs[i]);
    }
    VkDeviceSize m = p->db_props.uniformBufferDescriptorSize;
    if (p->db_props.storageBufferDescriptorSize > m) m = p->db_props.storageBufferDescriptorSize;
    if (p->db_props.sampledImageDescriptorSize > m) m = p->db_props.sampledImageDescriptorSize;
    if (p->db_props.storageImageDescriptorSize > m) m = p->db_props.storageImageDescriptorSize;
    if (p->db_props.uniformTexelBufferDescriptorSize > m) m = p->db_props.uniformTexelBufferDescriptorSize;
    if (p->db_props.storageTexelBufferDescriptorSize > m) m = p->db_props.storageTexelBufferDescriptorSize;
    p->mut_stride = m;

    const VkMemoryPropertyFlags hvc = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    for (int s = 0; s < 2; s++) {
        for (int b = 0; b < 3; b++) {
            VkBufferUsageFlags u = (b == 0) ? VK_BUFFER_USAGE_SAMPLER_DESCRIPTOR_BUFFER_BIT_EXT : VK_BUFFER_USAGE_RESOURCE_DESCRIPTOR_BUFFER_BIT_EXT;
            if (!buf_make(p, p->dsl_sizes[b], u, hvc, 1, 1, &p->desc_buf[s][b])) { f4_cleanup_npu(p); p->state = -1; return 0; }
            memset(p->desc_buf[s][b].mapped, 0, p->dsl_sizes[b]);
        }
        if (!buf_make(p, F4_CONST_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hvc, 1, 1, &p->const_buf[s])) {
            f4_cleanup_npu(p); p->state = -1; return 0;
        }
        p->last_preset_slot[s] = -1;
    }
    if (!buf_make(p, F4_SCRATCH_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                  VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, 1, 0, &p->scratch_buf)) {
        f4_cleanup_npu(p); p->state = -1; return 0;
    }
    for (int s = 0; s < 2; s++) {
        write_buf_desc(p, s, 11u, &p->scratch_buf);
        write_buf_desc(p, s, 62u, &p->scratch_buf);
    }

    const VkImageUsageFlags rw = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    if (!img_make(p, F4_UW, F4_UH, VK_FORMAT_R16G16B16A16_SFLOAT, rw, &p->img_hist) ||
        !img_make(p, F4_UW, F4_UH, VK_FORMAT_R16G16B16A16_SFLOAT, rw, &p->img_reproj) ||
        !img_make(p, F4_UW, F4_UH, VK_FORMAT_R8G8B8A8_UNORM, rw, &p->img_recurrent) ||
        !img_make(p, F4_UW, F4_UH, VK_FORMAT_R16G16B16A16_SFLOAT, rw, &p->img_out) ||
        !img_make(p, 2u, 1u, VK_FORMAT_R32_SFLOAT, rw, &p->img_exp_out) ||
        !img_make(p, 1u, 1u, VK_FORMAT_R32_UINT, rw, &p->img_exp_at) ||
        !img_make(p, div_up(F4_UW, 16u), div_up(F4_UH, 16u), VK_FORMAT_R32_SFLOAT, rw, &p->img_exp_mip)) {
        f4_cleanup_npu(p); p->state = -1; return 0;
    }

    if (!ensure_preset(p, initial_preset)) { f4_cleanup_npu(p); p->state = -1; return 0; }

    p->npu_ready_slot = -1;
    p->npu_busy_slot = -1;
    p->worker_stop = 0;
    if (pthread_create(&p->worker_tid, NULL, npu_worker_main, p) == 0) {
        p->worker_started = 1;
    } else {
        f4_cleanup_npu(p); p->state = -1; return 0;
    }

    p->state = 1;
    F4_LOGI("FSR 4.1.1 HTP v81 NPU pipeline READY (zc=0x%llx, qf_foreign=%d, dir=%s)",
            (unsigned long long)p->zc_buf.addr, p->vk.has_qf_foreign, p->dir);
    return 1;
}

static void bind_descs(WlFsr4Pipeline *p, VkCommandBuffer cb, int slot) {
    VkDescriptorBufferBindingInfoEXT b[3];
    for (int i = 0; i < 3; i++) {
        b[i] = (VkDescriptorBufferBindingInfoEXT){
            VK_STRUCTURE_TYPE_DESCRIPTOR_BUFFER_BINDING_INFO_EXT,
            .address = p->desc_buf[slot][i].addr,
            .usage = (i == 0) ? VK_BUFFER_USAGE_SAMPLER_DESCRIPTOR_BUFFER_BIT_EXT : VK_BUFFER_USAGE_RESOURCE_DESCRIPTOR_BUFFER_BIT_EXT,
        };
    }
    p->vk.CmdBindDescriptorBuffersEXT(cb, 3, b);
    static const uint32_t idx[3] = {0, 1, 2};
    static const VkDeviceSize offs[3] = {0, 0, 0};
    p->vk.CmdSetDescriptorBufferOffsetsEXT(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipe_lay, 0, 3, idx, offs);
    p->vk.CmdBindDescriptorBufferEmbeddedSamplersEXT(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipe_lay, 3);
}

static void record_blit_fallback(WlFsr4Pipeline *p, VkCommandBuffer cb,
                                 VkImage src, VkImageLayout src_lay, uint32_t rw, uint32_t rh,
                                 VkImage dst, VkImageLayout dst_lay, uint32_t ow, uint32_t oh) {
    VkImageMemoryBarrier pre[2] = {
        {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
         .oldLayout = src_lay, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}},
        {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
         .oldLayout = dst_lay, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = dst, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}},
    };
    p->vk.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 2, pre);

    VkImageBlit region = {
        .srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .srcOffsets = {{0, 0, 0}, {(int32_t)rw, (int32_t)rh, 1}},
        .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .dstOffsets = {{0, 0, 0}, {(int32_t)ow, (int32_t)oh, 1}},
    };
    p->vk.CmdBlitImage(cb, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region, VK_FILTER_LINEAR);

    VkImageMemoryBarrier post[2] = {
        {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT, .dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
         .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, .newLayout = src_lay,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}},
        {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
         .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = dst_lay,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = dst, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}},
    };
    p->vk.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 2, post);
}

WlFsr4Pipeline *wl_fsr4_pipe_create(const WlVkDispatch *vk) {
    WlFsr4Pipeline *p = (WlFsr4Pipeline *)calloc(1, sizeof *p);
    if (!p) return NULL;
    p->vk = *vk;
    p->vk.GetPhysicalDeviceMemoryProperties(vk->phys_dev, &p->memp);
    p->last_preset = -1;
    p->last_engine = -1;
    p->last_preset_slot[0] = p->last_preset_slot[1] = -1;
    p->npu_ready_slot = -1;
    p->npu_busy_slot = -1;
    pthread_mutex_init(&p->work_mu, NULL);
    pthread_cond_init(&p->work_cv, NULL);
    return p;
}

// NULL when no data dir is set: every backend create then fails and frames take the blit fallback.
static const char *resolve_fsr4_dir(void) {
    return dd_upscale_dir();
}

static const char *resolve_power_mode(void) {
    const char *pwr = dd_upscale_env("POWER");
    return pwr ? pwr : "turbo";
}

static const char *backend_display_name(int b) {
    switch (b) {
        case WL_FSR_BACKEND_FSR3_GPU:        return "FSR3.1-GPU";
        case WL_FSR_BACKEND_XESS3_GPU:       return "XeSS3-DP4a";
        case WL_FSR_BACKEND_FSR4_0_NPU:      return "FSR4.0-NPU";
        case WL_FSR_BACKEND_FSR4_1_LITE_NPU: return "FSR4.1-Lite-NPU";
        case WL_FSR_BACKEND_FSR4_1_FULL_NPU: return "FSR4.1-Full-NPU";
        case WL_FSR_BACKEND_FSR4_1_LITE_GPU: return "FSR4.1-Lite-GPU";
        case WL_FSR_BACKEND_FSR4_1_FULL_GPU: return "FSR4.1-Full-GPU";
        default:                             return "FSR3.1-GPU";
    }
}

void wl_fsr4_pipe_release_sync_events(WlFsr4Pipeline *p) {
    if (!p) return;
    if (p->builtin) wl_fsr4_builtin_release_sync_events(p->builtin);
    if (p->fsr412_lite) wl_fsr412_lite_release_sync_events(p->fsr412_lite);
}

void wl_fsr4_pipe_destroy(WlFsr4Pipeline *p) {
    if (!p) return;
    wl_fsr4_pipe_release_sync_events(p);
    if (p->vk.DeviceWaitIdle) p->vk.DeviceWaitIdle(p->vk.device);
    if (p->builtin) { wl_fsr4_builtin_destroy(p->builtin); p->builtin = NULL; }
    if (p->fsr412_lite) { wl_fsr412_lite_destroy(p->fsr412_lite); p->fsr412_lite = NULL; }
    if (p->fsr411_full) { wl_fsr411_full_gpu_destroy(p->fsr411_full); p->fsr411_full = NULL; }
    if (p->fsr3_gpu) { wl_fsr3_gpu_destroy(p->fsr3_gpu); p->fsr3_gpu = NULL; }
    f4_cleanup_npu(p);
    blank_depth_free(p);
    for (uint32_t i = 0; i < F4_VIEW_CACHE; i++) {
        if (p->view_cache[i].view) p->vk.DestroyImageView(p->vk.device, p->view_cache[i].view, NULL);
    }
    pthread_cond_destroy(&p->work_cv);
    pthread_mutex_destroy(&p->work_mu);
    free(p);
}

uint64_t wl_fsr4_pipe_caps(const WlFsr4Pipeline *p) {
    uint64_t c = 1u; // bit 0: layer alive
    if (p && (p->state > 0 ||
              wl_fsr4_builtin_is_ready(p->builtin) ||
              wl_fsr412_lite_is_gpu_ready(p->fsr412_lite) ||
              wl_fsr411_full_gpu_is_ready(p->fsr411_full) ||
              wl_fsr3_gpu_is_ready(p->fsr3_gpu)))
        c |= (1u << 1) | (1u << 2);
    return c;
}

void wl_fsr4_pipe_diag(const WlFsr4Pipeline *p, const char **out_ahb, const char **out_npu_state) {
    const char *ahb = "pending";
    const char *npu = "standby";
    if (p) {
        switch (p->last_engine) {
            case WL_FSR_BACKEND_FSR3_GPU:
                ahb = "gpu_only";
                npu = wl_fsr3_gpu_is_ready(p->fsr3_gpu) ? "fsr3_gpu" : "standby";
                break;
            case WL_FSR_BACKEND_XESS3_GPU:
                ahb = "gpu_only";
                npu = "xess3_dp4a";
                break;
            case WL_FSR_BACKEND_FSR4_1_LITE_GPU:
                ahb = "gpu_only";
                npu = wl_fsr412_lite_is_gpu_ready(p->fsr412_lite) ? "fsr412_lite_gpu" : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_FULL_GPU:
                ahb = "gpu_only";
                npu = wl_fsr411_full_gpu_is_ready(p->fsr411_full) ? "fsr411_full_gpu" : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_LITE_NPU:
                ahb = p->vk.has_ext_ahb ? "zc" : "staging";
                npu = p->fsr412_lite ? wl_fsr412_lite_npu_state(p->fsr412_lite) : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_FULL_NPU:
                if (p->state > 0) {
                    ahb = "zc";
                    npu = "ready";
                } else if (p->fsr412_lite) {
                    ahb = p->vk.has_ext_ahb ? "zc" : "staging";
                    npu = wl_fsr412_lite_npu_state(p->fsr412_lite);
                } else {
                    ahb = p->vk.has_ext_ahb ? "zc_avail" : "staging_avail";
                    npu = "standby";
                }
                break;
            default:
                if (p->state > 0) {
                    ahb = "zc";
                    npu = "ready";
                } else if (p->builtin) {
                    int st = wl_fsr4_builtin_state(p->builtin);
                    if (st == 1) {
                        ahb = wl_fsr4_builtin_is_staging(p->builtin) ? "staging" : "zc";
                        npu = "ready";
                    } else if (st == 0) {
                        ahb = p->vk.has_ext_ahb ? "zc_pending" : "staging";
                        npu = "compiling";
                    } else {
                        ahb = p->vk.has_ext_ahb ? "zc_failed" : "staging";
                        npu = "failed";
                    }
                } else {
                    ahb = p->vk.has_ext_ahb ? "zc_avail" : "staging_avail";
                    const char *dir = resolve_fsr4_dir();
                    char cache_p[640], wpk_p[640];
                    if (!dir) {
                        npu = "no_pack";
                    } else {
                        wl_fsr4_qnn_cache_path(dir, "fsr4_v07_i8_cache.bin", cache_p, sizeof cache_p);
                        snprintf(wpk_p, sizeof wpk_p, "%s/fsr4_v07_i8.wpack", dir);
                        if (access(cache_p, R_OK) == 0) npu = "cached";
                        else if (access(wpk_p, R_OK) == 0) npu = "ready_to_compile";
                        else npu = "no_pack";
                    }
                }
                break;
        }
    }
    if (out_ahb) *out_ahb = ahb;
    if (out_npu_state) *out_npu_state = npu;
}

static int run_fsr3_gpu_safe(WlFsr4Pipeline *p, VkCommandBuffer cb,
                             const WlFsr4FrameDesc *frame,
                             VkImage src_img, VkFormat src_fmt, VkImageLayout src_lay,
                             uint32_t rw, uint32_t rh, uint32_t cw, uint32_t ch,
                             VkImage dep_img, VkFormat dep_fmt,
                             VkImage mv_img, VkFormat mv_fmt,
                             VkImage dst_img, VkImageLayout dst_lay, uint32_t ow, uint32_t oh,
                             float sharpness,
                             int is_fallback, const char *fallback_tag, const char *fallback_reason,
                             WlFsrDispatchResult *res) {
    if (!p->fsr3_gpu_tried) {
        p->fsr3_gpu_tried = 1;
        p->fsr3_gpu = wl_fsr3_gpu_create(&p->vk, resolve_fsr4_dir());
    }
    if (p->fsr3_gpu) {
        const char *f3_reason = NULL;
        uint32_t gpu_us = 0u;
        uint64_t dispatches = 0u;
        int f3_rc = wl_fsr3_gpu_dispatch(p->fsr3_gpu, cb, frame,
                                         src_img, src_fmt, cw, ch,
                                         dep_img, dep_fmt,
                                         mv_img, mv_fmt,
                                         dst_img, ow, oh,
                                         sharpness,
                                         &gpu_us, &dispatches, &f3_reason);
        if (f3_rc == 2) {
            res->rc = 2;
            res->npu_used = 0;
            res->fallback_used = is_fallback;
            res->htp_us = 0u;
            res->gpu_us = gpu_us;
            res->dispatches = dispatches;
            res->backend_tag = fallback_tag ? fallback_tag : (is_fallback ? "FSR3.1-GPU (fallback)" : "FSR3.1-GPU");
            res->reason = fallback_reason ? fallback_reason : (f3_reason ? f3_reason : "ok_fsr3_gpu");
            return 2;
        }
        res->reason = f3_reason ? f3_reason : "fsr3_gpu_fallback";
    } else {
        res->reason = "missing_fsr3_shaders";
    }
    record_blit_fallback(p, cb, src_img, src_lay, rw, rh, dst_img, dst_lay, ow, oh);
    res->rc = 1;
    res->npu_used = 0;
    res->fallback_used = 1;
    res->backend_tag = "Blit (fallback)";
    return 1;
}

static int run_fsr412_lite(WlFsr4Pipeline *p, VkCommandBuffer cb,
                           const WlFsr4FrameDesc *frame,
                           VkImage src_img, VkFormat src_fmt, uint32_t cw, uint32_t ch,
                           VkImage dep_img, VkFormat dep_fmt,
                           VkImage mv_img, VkFormat mv_fmt,
                           VkImage dst_img, uint32_t ow, uint32_t oh,
                           int use_npu, int npu_sync, float sharpness,
                           int is_fallback, const char *override_tag,
                           WlFsrDispatchResult *res) {
    if (!p->fsr412_lite_tried) {
        p->fsr412_lite_tried = 1;
        p->fsr412_lite = wl_fsr412_lite_create(&p->vk, resolve_fsr4_dir(), resolve_power_mode());
    }
    if (!p->fsr412_lite) {
        res->reason = "missing_fsr412_lite";
        return 0;
    }
    int used_npu = 0;
    uint32_t gpu_us = 0u, htp_us = 0u;
    uint64_t dispatches = 0u;
    const char *reason = NULL;
    int rc = wl_fsr412_lite_dispatch(p->fsr412_lite, cb, frame,
                                     src_img, src_fmt, cw, ch,
                                     dep_img, dep_fmt,
                                     mv_img, mv_fmt,
                                     dst_img, ow, oh,
                                     use_npu, npu_sync, sharpness,
                                     &used_npu, &gpu_us, &htp_us, &dispatches, &reason);
    if (rc == 2) {
        res->rc = 2;
        res->npu_used = used_npu;
        res->fallback_used = is_fallback || (use_npu && !used_npu);
        res->gpu_us = gpu_us;
        res->htp_us = htp_us;
        res->dispatches = dispatches;
        if (override_tag) {
            res->backend_tag = override_tag;
        } else if (used_npu) {
            res->backend_tag = is_fallback ? "FSR4.1-Lite-NPU (fallback)" : "FSR4.1-Lite-NPU";
        } else if (use_npu) {
            res->backend_tag = "FSR4.1-Lite-GPU (NPU fallback)";
        } else {
            res->backend_tag = is_fallback ? "FSR4.1-Lite-GPU (fallback)" : "FSR4.1-Lite-GPU";
        }
        res->reason = reason ? reason : (used_npu ? "ok_fsr412_lite_npu" : "ok_fsr412_lite_gpu");
        return 2;
    }
    res->reason = reason ? reason : "fsr412_lite_unavailable";
    return 0;
}

static int run_fsr411_full_gpu(WlFsr4Pipeline *p, VkCommandBuffer cb,
                               const WlFsr4FrameDesc *frame,
                               VkImage src_img, VkFormat src_fmt,
                               VkImage dep_img, VkFormat dep_fmt,
                               VkImage mv_img, VkFormat mv_fmt,
                               VkImage dst_img, uint32_t ow, uint32_t oh,
                               float sharpness,
                               WlFsrDispatchResult *res) {
    if (!p->fsr411_full_tried) {
        p->fsr411_full_tried = 1;
        p->fsr411_full = wl_fsr411_full_gpu_create(&p->vk, resolve_fsr4_dir());
    }
    if (!p->fsr411_full) {
        res->reason = "missing_fsr411_full_gpu";
        return 0;
    }
    uint32_t gpu_us = 0u;
    uint64_t dispatches = 0u;
    const char *reason = NULL;
    int rc = wl_fsr411_full_gpu_dispatch(p->fsr411_full, cb, frame,
                                         src_img, src_fmt,
                                         dep_img, dep_fmt,
                                         mv_img, mv_fmt,
                                         dst_img, ow, oh,
                                         sharpness,
                                         &gpu_us, &dispatches, &reason);
    if (rc == 2) {
        res->rc = 2;
        res->npu_used = 0;
        res->fallback_used = 0;
        res->gpu_us = gpu_us;
        res->htp_us = 0u;
        res->dispatches = dispatches;
        res->backend_tag = "FSR4.1-Full-GPU";
        res->reason = reason ? reason : "ok_fsr411_full_gpu";
        return 2;
    }
    res->reason = reason ? reason : "fsr411_full_gpu_unavailable";
    return 0;
}

static int run_fsr4_0_builtin_npu(WlFsr4Pipeline *p, VkCommandBuffer cb,
                                  const WlFsr4FrameDesc *frame,
                                  VkImage src_img, VkFormat src_fmt, uint32_t rw, uint32_t rh,
                                  uint32_t cw, uint32_t ch,
                                  VkImage dep_img, VkFormat dep_fmt,
                                  VkImage mv_img, VkFormat mv_fmt,
                                  VkImage dst_img, uint32_t ow, uint32_t oh,
                                  int npu_sync, float sharpness,
                                  WlFsrDispatchResult *res) {
    if (ow < 640u || oh < 360u || rw < 320u || rh < 180u || src_fmt == VK_FORMAT_UNDEFINED) {
        res->reason = "res_out_of_range";
        return 0;
    }
    if (!p->builtin_tried) {
        p->builtin_tried = 1;
        p->builtin = wl_fsr4_builtin_create(&p->vk, resolve_fsr4_dir(), resolve_power_mode());
    }
    if (!p->builtin) {
        res->reason = "missing_fsr4_builtin";
        return 0;
    }
    uint32_t gpu_us = 0u, htp_us = 0u;
    uint64_t dispatches = 0u;
    const char *bi_reason = NULL;
    int bi_rc = wl_fsr4_builtin_dispatch(p->builtin, cb, frame,
                                         src_img, src_fmt, cw, ch,
                                         dep_img, dep_fmt,
                                         mv_img, mv_fmt,
                                         dst_img, ow, oh,
                                         npu_sync, sharpness,
                                         &gpu_us, &htp_us, &dispatches, &bi_reason);
    if (bi_rc == 2) {
        res->rc = 2;
        res->npu_used = 1;
        res->fallback_used = 0;
        res->gpu_us = gpu_us;
        res->htp_us = htp_us;
        res->dispatches = dispatches;
        res->backend_tag = "FSR4.0-NPU";
        res->reason = bi_reason ? bi_reason : "ok_builtin";
        return 2;
    }
    res->reason = bi_reason ? bi_reason : "compiling_npu_graph";
    return 0;
}

int wl_fsr4_pipe_dispatch(WlFsr4Pipeline *p, VkCommandBuffer cb,
                          const WlFsr4FrameDesc *frame,
                          const WlFsrDispatchConfig *cfg,
                          WlFsrDispatchResult *out_res) {
    WlFsrDispatchResult local_res;
    memset(&local_res, 0, sizeof local_res);
    local_res.preset = WL_FSR4_PRESET_PERF;
    local_res.backend_tag = "Off";
    local_res.reason = "invalid";
    WlFsrDispatchResult *res = out_res ? out_res : &local_res;
    *res = local_res;

    if (!p || !cb || !frame) return 0;

    VkImage src_img = (VkImage)(uintptr_t)frame->color.vk_image;
    VkImage dep_img = (VkImage)(uintptr_t)frame->depth.vk_image;
    VkImage mv_img  = (VkImage)(uintptr_t)frame->motion.vk_image;
    VkImage dst_img = (VkImage)(uintptr_t)frame->output.vk_image;
    if (!src_img || !dst_img || src_img == dst_img) return 0;

    VkFormat src_fmt = (VkFormat)frame->color.vk_format;
    VkFormat dep_fmt = (VkFormat)frame->depth.vk_format;
    VkFormat mv_fmt  = (VkFormat)frame->motion.vk_format;
    VkFormat dst_fmt = (VkFormat)frame->output.vk_format;
    uint32_t rw = frame->render_w, rh = frame->render_h;
    uint32_t ow = frame->output_w, oh = frame->output_h;

    uint32_t tw = 0, th = 0;
    if (src_fmt == VK_FORMAT_UNDEFINED || !rw || !rh) {
        VkFormat f = VK_FORMAT_UNDEFINED;
        if (wl_fsr4_lookup_image_info(p->vk.device, src_img, &f, &tw, &th, NULL)) {
            if (src_fmt == VK_FORMAT_UNDEFINED) src_fmt = f;
            if (!rw) rw = tw;
            if (!rh) rh = th;
        }
    }
    if (dst_fmt == VK_FORMAT_UNDEFINED || !ow || !oh) {
        VkFormat f = VK_FORMAT_UNDEFINED;
        if (wl_fsr4_lookup_image_info(p->vk.device, dst_img, &f, &tw, &th, NULL)) {
            if (dst_fmt == VK_FORMAT_UNDEFINED) dst_fmt = f;
            if (!ow) ow = tw;
            if (!oh) oh = th;
        }
    }
    if (dep_img && dep_fmt == VK_FORMAT_UNDEFINED) {
        wl_fsr4_lookup_image_info(p->vk.device, dep_img, &dep_fmt, NULL, NULL, NULL);
    }
    if (mv_img && mv_fmt == VK_FORMAT_UNDEFINED) {
        wl_fsr4_lookup_image_info(p->vk.device, mv_img, &mv_fmt, NULL, NULL, NULL);
    }
    if (!rw || !rh || !ow || !oh) return 0;

    if (!dep_img) {
        dep_img = blank_depth_get(p, cb, rw, rh, (frame->flags & WLFSR4_FLAG_DEPTH_INVERTED) != 0);
        if (dep_img) dep_fmt = VK_FORMAT_D32_SFLOAT;
    }

    VkImageLayout src_lay = frame->color.vk_layout ? (VkImageLayout)frame->color.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout dep_lay = frame->depth.vk_layout ? (VkImageLayout)frame->depth.vk_layout : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkImageLayout mv_lay  = frame->motion.vk_layout ? (VkImageLayout)frame->motion.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout dst_lay = frame->output.vk_layout ? (VkImageLayout)frame->output.vk_layout : VK_IMAGE_LAYOUT_GENERAL;

    int force_bypass = cfg ? cfg->force_bypass : 0;
    int backend      = cfg ? cfg->backend : WL_FSR_BACKEND_FSR4_0_NPU;
    int npu_sync     = cfg ? cfg->npu_sync : 0;
    float sharpness  = (cfg && cfg->sharpness >= 0.0f) ? cfg->sharpness
                     : ((frame->flags & WLFSR4_FLAG_SHARPEN) ? frame->sharpness : 0.55f);
    if (sharpness < 0.0f) sharpness = 0.0f;
    if (sharpness > 1.0f) sharpness = 1.0f;

    // Live OFF switch from Winlator's in-game left sidebar
    if (force_bypass) {
        record_blit_fallback(p, cb, src_img, src_lay, rw, rh, dst_img, dst_lay, ow, oh);
        res->rc = 1;
        res->backend_tag = "Off";
        res->reason = "bypass_off";
        return 1;
    }

    // Handle live backend switching with clean history reset (no ghost frames on mode change)
    if (p->last_engine >= 0 && p->last_engine != backend) {
        F4_LOGI("Live backend switch: %s -> %s",
                backend_display_name(p->last_engine), backend_display_name(backend));
        wl_fsr3_gpu_reset(p->fsr3_gpu);
        wl_fsr4_builtin_reset(p->builtin);
        wl_fsr412_lite_reset(p->fsr412_lite);
        wl_fsr411_full_gpu_reset(p->fsr411_full);
    }
    p->last_engine = backend;

    // Resolve color backing texture dimensions once for all backends
    uint32_t cw = frame->color.width ? frame->color.width : rw;
    uint32_t ch = frame->color.height ? frame->color.height : rh;
    if (cw < rw || ch < rh) {
        uint32_t img_w = 0, img_h = 0;
        if (wl_fsr4_lookup_image_info(p->vk.device, src_img, NULL, &img_w, &img_h, NULL)) {
            if (img_w >= rw) cw = img_w;
            if (img_h >= rh) ch = img_h;
        }
    }

    // Pick preset (performance 2x or ultraperf 3x)
    int preset = WL_FSR4_PRESET_PERF;
    const char *penv = dd_upscale_env("PRESET");
    if (frame->preset_hint == WLFSR4_PRESET_ULTRAPERF ||
        frame->quality_mode == WLFSR4_QUALITY_ULTRA_PERF ||
        (penv && !strcmp(penv, "ultraperf"))) {
        preset = WL_FSR4_PRESET_ULTRAPERF;
    } else if (frame->preset_hint == WLFSR4_PRESET_PERF || (penv && !strcmp(penv, "performance"))) {
        preset = WL_FSR4_PRESET_PERF;
    } else if (ow * 10u >= rw * 25u) {
        preset = WL_FSR4_PRESET_ULTRAPERF;
    }
    res->preset = preset;

    // -------------------------------------------------------------------------
    // Backend 0: FSR 3.1 (GPU) — also serves as the safe fallback for all modes
    // -------------------------------------------------------------------------
    if (backend == WL_FSR_BACKEND_FSR3_GPU) {
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 0, "FSR3.1-GPU", NULL, res);
    }

    // -------------------------------------------------------------------------
    // Backend 1: XeSS 3.0 DP4a (GPU)
    // Direct XeSS 3.0 runs inside the Windows bridge via official wl_xess_official.dll
    // and only sends a TELEMETRY ping to the layer. If a frame reaches here, either
    // XeSS 3.0 failed to init (WLFSR4_FLAG_XESS_FALLBACK) or the game is using an API
    // path that routes via the layer — fall back safely to FSR 3.1 GPU!
    // -------------------------------------------------------------------------
    if (backend == WL_FSR_BACKEND_XESS3_GPU || (frame->flags & WLFSR4_FLAG_XESS_FALLBACK)) {
        const char *x_reason = (frame->flags & WLFSR4_FLAG_XESS_FALLBACK)
                               ? "xess3_init_fallback_fsr3"
                               : "xess3_layer_fallback_fsr3";
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (XeSS fallback)", x_reason, res);
    }

    // -------------------------------------------------------------------------
    // Backend 5: FSR 4.1.2 Lite INT8 (GPU DP4a) -> safe fallback to FSR 3.1 GPU
    // -------------------------------------------------------------------------
    if (backend == WL_FSR_BACKEND_FSR4_1_LITE_GPU) {
        if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                            dep_img, dep_fmt, mv_img, mv_fmt, dst_img, ow, oh,
                            0 /* GPU */, 0, sharpness, 0, NULL, res) == 2) {
            return 2;
        }
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (fallback)", res->reason, res);
    }

    // -------------------------------------------------------------------------
    // Backend 6: FSR 4.1.1 Full INT8 (GPU DP4a) -> fallback Lite GPU -> FSR 3.1 GPU
    // -------------------------------------------------------------------------
    if (backend == WL_FSR_BACKEND_FSR4_1_FULL_GPU) {
        if (run_fsr411_full_gpu(p, cb, frame, src_img, src_fmt,
                                dep_img, dep_fmt, mv_img, mv_fmt, dst_img, ow, oh,
                                sharpness, res) == 2) {
            return 2;
        }
        const char *full_err = res->reason;
        if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                            dep_img, dep_fmt, mv_img, mv_fmt, dst_img, ow, oh,
                            0 /* GPU */, 0, sharpness, 1, "FSR4.1-Lite-GPU (fallback)", res) == 2) {
            res->reason = full_err;
            return 2;
        }
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (fallback)", full_err, res);
    }

    // -------------------------------------------------------------------------
    // Backend 3: FSR 4.1.2 Lite INT8 (Hexagon HTP NPU) -> Lite GPU -> FSR 3.1 GPU
    // -------------------------------------------------------------------------
    if (backend == WL_FSR_BACKEND_FSR4_1_LITE_NPU) {
        if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                            dep_img, dep_fmt, mv_img, mv_fmt, dst_img, ow, oh,
                            1 /* NPU */, npu_sync, sharpness, 0, NULL, res) == 2) {
            return 2;
        }
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (fallback)", res->reason, res);
    }

    // -------------------------------------------------------------------------
    // Backend 2: FSR 4.0.2 INT8 (Hexagon HTP NPU) -> safe fallback to FSR 3.1 GPU
    // -------------------------------------------------------------------------
    if (backend == WL_FSR_BACKEND_FSR4_0_NPU) {
        if (run_fsr4_0_builtin_npu(p, cb, frame, src_img, src_fmt, rw, rh, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, dst_img, ow, oh,
                                   npu_sync, sharpness, res) == 2) {
            return 2;
        }
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (NPU warmup)", res->reason, res);
    }

    // -------------------------------------------------------------------------
    // Backend 4: FSR 4.1.1 Full INT8 (Hexagon HTP NPU via optional BananaNative v81 pack)
    // If external v81/nf4_k1h.bin is not installed on device, transparently falls back to:
    //   FSR 4.1.2 Lite NPU -> FSR 4.1.2 Lite GPU -> FSR 3.1 GPU
    // -------------------------------------------------------------------------
    int banana_inputs_ok = (ow >= 640u && oh >= 360u && dep_img && mv_img &&
                            rw >= 320u && rh >= 180u && rw <= F4_UW && rh <= F4_UH &&
                            src_fmt != VK_FORMAT_UNDEFINED && dep_fmt != VK_FORMAT_UNDEFINED && mv_fmt != VK_FORMAT_UNDEFINED);
    if (!banana_inputs_ok || !f4_ensure_ready(p, preset)) {
        if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                            dep_img, dep_fmt, mv_img, mv_fmt, dst_img, ow, oh,
                            1 /* NPU */, npu_sync, sharpness, 1, NULL, res) == 2) {
            return 2;
        }
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (fallback)",
                                 !banana_inputs_ok ? "res_out_of_range" : (p->last_fail_reason[0] ? p->last_fail_reason : "missing_full_npu_pack"),
                                 res);
    }

    VkImageView vcol = frame->color.vk_view ? (VkImageView)(uintptr_t)frame->color.vk_view
                                            : get_cached_view(p, src_img, src_fmt, VK_IMAGE_ASPECT_COLOR_BIT);
    VkImageView vdep = frame->depth.vk_view ? (VkImageView)(uintptr_t)frame->depth.vk_view
                                            : get_cached_view(p, dep_img, dep_fmt, VK_IMAGE_ASPECT_DEPTH_BIT);
    VkImageView vmv  = frame->motion.vk_view ? (VkImageView)(uintptr_t)frame->motion.vk_view
                                             : get_cached_view(p, mv_img, mv_fmt, VK_IMAGE_ASPECT_COLOR_BIT);
    if (!vcol || !vdep || !vmv) {
        return run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                 dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh,
                                 sharpness, 1, "FSR3.1-GPU (fallback)", "view_fail", res);
    }
    VkImageAspectFlags dep_bar_asp = depth_barrier_aspect(dep_fmt);

    f4_preset *pr = &p->presets[preset];
    int slot = (int)(p->frame_idx & 1u);
    if (p->last_preset_slot[slot] != preset) {
        write_buf_desc(p, slot, 30u, &pr->init_buf);
        p->last_preset_slot[slot] = preset;
    }

    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    float dt_ms = p->last_ts.tv_sec ? (float)((now.tv_sec - p->last_ts.tv_sec) * 1e3 + (now.tv_nsec - p->last_ts.tv_nsec) / 1e6) : 1000.f / 30.f;
    p->last_ts = now;
    int first_imgs = !p->imgs_inited;
    int reset = first_imgs || (frame->flags & WLFSR4_FLAG_RESET) || (p->last_preset >= 0 && p->last_preset != preset) || dt_ms > 250.f;
    float pe = (isfinite(frame->pre_exposure) && frame->pre_exposure > 0.f) ? frame->pre_exposure : 1.f;
    float jx = frame->jitter_x * env_float("JX", 1.0f);
    float jy = frame->jitter_y * env_float("JY", 1.0f);
    float mx = frame->mv_scale_x * env_float("MX", 1.0f) / (float)rw;
    float my = frame->mv_scale_y * env_float("MY", 1.0f) / (float)rh;

    f4_consts k;
    memset(&k, 0, sizeof k);
    k.inv_size[0] = 1.f / F4_UW; k.inv_size[1] = 1.f / F4_UH;
    k.scale[0] = (float)F4_UW / (float)rw; k.scale[1] = (float)F4_UH / (float)rh;
    k.inv_scale[0] = 1.f / k.scale[0]; k.inv_scale[1] = 1.f / k.scale[1];
    k.jitter[0] = jx; k.jitter[1] = jy;
    k.mv_scale[0] = mx; k.mv_scale[1] = my;
    k.tex_size[0] = (float)F4_UW; k.tex_size[1] = (float)F4_UH;
    k.max_render_size[0] = (float)rw; k.max_render_size[1] = (float)rh;
    k.width = F4_UW; k.height = F4_UH;
    k.reset = reset ? 1u : 0u;
    k.width_lr = rw; k.height_lr = rh;
    k.pre_exposure = pe;
    k.previous_pre_exposure = (first_imgs || reset || p->prev_pre_exp <= 0.f) ? pe : p->prev_pre_exp;
    // pass-28.spv skips inverse Mu-Law de-log if rcas_enabled != 0 (leaving grey log-space output)
    k.rcas_enabled = 0u;
    k.rcas_sharpness = 0.0f;
    p->prev_pre_exp = pe;

    uint32_t mips = 0;
    for (uint32_t sz = rw > rh ? rw : rh; sz > 1u; sz >>= 1u) mips++;
    if (mips > 12u) mips = 12u;
    f4_spd spd = {mips, div_up(rw, 64u) * div_up(rh, 64u), {0, 0}, {1.f / (float)rw, 1.f / (float)rh}, pe, 0.f};

    static const uint32_t k_div[17] = {2, 1, 2, 2, 4, 4, 4, 8, 8, 8, 4, 4, 2, 2, 1, 1, 1};
    uint32_t tensors[17][4];
    memset(tensors, 0, sizeof tensors);
    for (int i = 0; i < 17; i++) {
        tensors[i][0] = round_up(F4_UW, 8u) / k_div[i];
        tensors[i][1] = round_up(F4_UH, 8u) / k_div[i];
    }

    uint8_t *cm = (uint8_t *)p->const_buf[slot].mapped;
    memset(cm, 0, F4_CONST_BYTES);
    memcpy(cm, &k, sizeof k);
    memcpy(cm + 512, &spd, sizeof spd);
    memcpy(cm + 1024, tensors, sizeof tensors);

    write_img_desc(p, slot, 12u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_hist.view);
    write_img_desc(p, slot, 13u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vmv);
    write_img_desc(p, slot, 14u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vdep);
    write_img_desc(p, slot, 15u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);
    write_img_desc(p, slot, 16u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_recurrent.view);
    write_img_desc(p, slot, 29u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_exp_out.view);
    write_img_desc(p, slot, 3u,  VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_reproj.view);

    write_img_desc(p, slot, 66u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);
    write_img_desc(p, slot, 72u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_reproj.view);
    write_img_desc(p, slot, 80u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_exp_out.view);
    write_img_desc(p, slot, 52u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_hist.view);
    write_img_desc(p, slot, 53u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_out.view);
    write_img_desc(p, slot, 57u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_recurrent.view);

    write_img_desc(p, slot, 90u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_at.view);
    write_img_desc(p, slot, 91u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_mip.view);
    write_img_desc(p, slot, 92u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_out.view);
    write_img_desc(p, slot, 93u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);

    if (first_imgs) {
        VkClearColorValue zclr;
        memset(&zclr, 0, sizeof zclr);
        VkImageSubresourceRange rng = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        VkImage all_clr[7] = {p->img_hist.img, p->img_reproj.img, p->img_recurrent.img, p->img_out.img,
                              p->img_exp_out.img, p->img_exp_at.img, p->img_exp_mip.img};
        for (int i = 0; i < 7; i++) {
            img_bar2(p, cb, all_clr[i], VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                     VK_PIPELINE_STAGE_2_NONE, 0, VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
            p->vk.CmdClearColorImage(cb, all_clr[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zclr, 1, &rng);
        }
        img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        img_bar2(p, cb, p->img_exp_at.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        img_bar2(p, cb, p->img_exp_mip.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        p->vk.CmdFillBuffer(cb, p->scratch_buf.buf, 0, VK_WHOLE_SIZE, 0u);
        mem_bar2(p, cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                 VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT);
        p->imgs_inited = 1;
    } else {
        img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                 VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                 VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    }

    img_bar2(p, cb, src_img, VK_IMAGE_ASPECT_COLOR_BIT, src_lay, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
             VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    img_bar2(p, cb, dep_img, dep_bar_asp, dep_lay, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
             VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    img_bar2(p, cb, mv_img, VK_IMAGE_ASPECT_COLOR_BIT, mv_lay, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
             VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

    bind_descs(p, cb, slot);

    // Stage 0: Auto-exposure SPD
    VkDeviceAddress spd_addr = p->const_buf[slot].addr + 512u;
    uint32_t push_exp[4] = {(uint32_t)spd_addr, (uint32_t)(spd_addr >> 32), 90u, 93u};
    p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->p_exp);
    p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_exp);
    p->vk.CmdDispatch(cb, div_up(rw, 64u), div_up(rh, 64u), 1u);
    img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

    // Stage 1: Preprocess / Reprojection -> writes INT8 tensor directly into zero-copy AHB slot
    VkDeviceAddress const_addr = p->const_buf[slot].addr;
    int busy = __atomic_load_n(&p->npu_busy_slot, __ATOMIC_ACQUIRE);
    int feed_slot = (busy == slot) ? (slot ^ 1) : slot;
    VkDeviceAddress in_addr = p->zc_buf.addr + (VkDeviceSize)feed_slot * WL_FSR4_TENSOR_BYTES;
    uint32_t push_pre[6] = {(uint32_t)const_addr, (uint32_t)(const_addr >> 32), 0u, 12u, (uint32_t)in_addr, (uint32_t)(in_addr >> 32)};
    p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->p_pre);
    p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 24, push_pre);
    p->vk.CmdDispatch(cb, div_up(F4_UW, 16u), div_up(F4_UH, 16u), 1u);

    uint32_t seq32 = (uint32_t)(p->frame_idx + 1u);
    mem_bar2(p, cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
             VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
    if (p->vk.has_qf_foreign) {
        buf_foreign_bar2(p, cb, p->zc_buf.buf, WL_FSR4_AHB_BYTES, p->vk.graphics_qf, VK_QUEUE_FAMILY_FOREIGN_EXT,
                         VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_NONE, 0);
    }
    p->vk.CmdFillBuffer(cb, p->retire_buf.buf, 0, 4u, seq32);
    mem_bar2(p, cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
             VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_READ_BIT);

    // Wake HTP NPU worker asynchronously
    pthread_mutex_lock(&p->work_mu);
    p->pending_seq = seq32;
    p->pending_slot = feed_slot;
    p->pending_preset = preset;
    pthread_cond_signal(&p->work_cv);
    pthread_mutex_unlock(&p->work_mu);

    // Stage 2: Postprocess + temporal accumulation from the freshest completed HTP output slot
    int ready_slot = __atomic_load_n(&p->npu_ready_slot, __ATOMIC_ACQUIRE);
    img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

    int used_npu_output = 0;
    if (ready_slot >= 0) {
        if (p->vk.has_qf_foreign) {
            buf_foreign_bar2(p, cb, p->zc_buf.buf, WL_FSR4_AHB_BYTES, VK_QUEUE_FAMILY_FOREIGN_EXT, p->vk.graphics_qf,
                             VK_PIPELINE_STAGE_2_NONE, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT);
        } else {
            mem_bar2(p, cb, VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_WRITE_BIT,
                     VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT);
        }

        bind_descs(p, cb, slot);
        VkDeviceAddress out_addr = p->zc_buf.addr + (VkDeviceSize)(2 + ready_slot) * WL_FSR4_TENSOR_BYTES;
        uint32_t push_k2[6] = {(uint32_t)const_addr, (uint32_t)(const_addr >> 32), 51u, 63u, (uint32_t)out_addr, (uint32_t)(out_addr >> 32)};
        p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->p_k2);
        p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 24, push_k2);
        p->vk.CmdDispatch(cb, div_up(F4_UW, 32u), div_up(F4_UH, 32u), 1u);

        img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                 VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
        img_bar2(p, cb, dst_img, VK_IMAGE_ASPECT_COLOR_BIT, dst_lay, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                 VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);

        VkImageBlit blit = {
            .srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .srcOffsets = {{0, 0, 0}, {(int32_t)F4_UW, (int32_t)F4_UH, 1}},
            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
            .dstOffsets = {{0, 0, 0}, {(int32_t)ow, (int32_t)oh, 1}},
        };
        VkFilter filt = (ow == F4_UW && oh == F4_UH) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
        p->vk.CmdBlitImage(cb, p->img_out.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, filt);

        img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                 VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        img_bar2(p, cb, dst_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, dst_lay,
                 VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
        used_npu_output = 1;
    }

    // Restore game input layouts
    img_bar2(p, cb, src_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, src_lay,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    img_bar2(p, cb, dep_img, dep_bar_asp, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, dep_lay,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    img_bar2(p, cb, mv_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, mv_lay,
             VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);

    if (!used_npu_output) {
        record_blit_fallback(p, cb, src_img, src_lay, rw, rh, dst_img, dst_lay, ow, oh);
    }

    p->last_preset = preset;
    p->frame_idx++;
    res->rc = used_npu_output ? 2 : 1;
    res->npu_used = used_npu_output;
    res->fallback_used = !used_npu_output;
    res->htp_us = __atomic_load_n(&p->last_htp_us, __ATOMIC_RELAXED);
    res->dispatches = __atomic_load_n(&p->npu_dispatches, __ATOMIC_RELAXED);
    res->backend_tag = used_npu_output ? "FSR4.1-Full-NPU" : "FSR4.1-Full-NPU (warmup)";
    res->reason = used_npu_output ? "ok" : "warmup";
    return res->rc;
}
