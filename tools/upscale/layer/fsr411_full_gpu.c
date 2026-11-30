// Winlator Ludashi AMD FSR 4.1.1 Full INT8 GPU DP4a Pipeline (28 passes)
// Ported cleanly from fsr4vk/native/fsr411-recorder.hpp + quality-context.hpp.
#define _GNU_SOURCE
#include "fsr411_full_gpu.h"
#include "fsr_gpu_timer.h"

#include "dd_upscale_compat.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define F411_TAG "DroidDeckUpscaleFSR411"
#define F411_LOGI(...) dd_upscale_log(DD_LOG_INFO, F411_TAG, __VA_ARGS__)
#define F411_LOGW(...) dd_upscale_log(DD_LOG_WARN, F411_TAG, __VA_ARGS__)
#define F411_LOGE(...) dd_upscale_log(DD_LOG_ERROR, F411_TAG, __VA_ARGS__)

enum {
    F411_UW            = 1920u,
    F411_UH            = 1080u,
    F411_DESC_COUNT    = 128u,
    F411_SCRATCH_BYTES = 20880256u,
    F411_CONST_BYTES   = 2048u,
    F411_PASS_COUNT    = 28u,
    F411_VIEW_CACHE    = 64u,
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
} F411ViewEnt;

struct WlFsr411FullGpu {
    WlVkDispatch vk;
    VkPhysicalDeviceMemoryProperties memp;
    VkPhysicalDeviceDescriptorBufferPropertiesEXT db_props;
    char dir[512];
    char fail_reason[64];
    int ready;
    int imgs_inited;
    int need_reset;
    int last_preset;
    int last_preset_slot[2];

    VkSampler sampler;
    VkDescriptorSetLayout dsl[4];
    VkPipelineLayout pipe_lay;
    VkDeviceSize dsl_sizes[3], dsl_offs[3], mut_stride;

    F411Buf desc_buf[2][3];
    F411Buf const_buf[2];
    F411Buf scratch_buf;

    F411Img img_hist, img_reproj, img_recurrent, img_out;
    F411Img img_exp_out, img_exp_at, img_exp_mip;

    F411Preset presets[2]; // 0 = quality, 1 = performance
    F411ViewEnt vcache[F411_VIEW_CACHE];
    int vcache_n;

    uint64_t frame_idx;
    uint64_t dispatches;
    float prev_pre_exp;
    float prev_jx, prev_jy;
    int have_prev_j;
    WlGpuTimer timer;
};

static uint32_t f411_round_up(uint32_t v, uint32_t m) { return (v + m - 1u) / m * m; }
static uint32_t f411_div_up(uint32_t v, uint32_t d) { return (v + d - 1u) / d; }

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

static int f411_make_img(WlFsr411FullGpu *p, uint32_t w, uint32_t h, VkFormat fmt, VkImageUsageFlags usage, F411Img *out) {
    memset(out, 0, sizeof *out);
    VkImageCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = fmt, .extent = {w, h, 1},
        .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = usage,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if (p->vk.CreateImage(p->vk.device, &ci, NULL, &out->img) != VK_SUCCESS) return 0;
    VkMemoryRequirements mr;
    p->vk.GetImageMemoryRequirements(p->vk.device, out->img, &mr);
    uint32_t mt = f411_pick_mem(&p->memp, mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (mt == UINT32_MAX) return 0;
    VkMemoryAllocateInfo ai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, mr.size, mt };
    if (p->vk.AllocateMemory(p->vk.device, &ai, NULL, &out->mem) != VK_SUCCESS ||
        p->vk.BindImageMemory(p->vk.device, out->img, out->mem, 0) != VK_SUCCESS) return 0;
    VkImageViewCreateInfo vi = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = out->img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    if (p->vk.CreateImageView(p->vk.device, &vi, NULL, &out->view) != VK_SUCCESS) return 0;
    return 1;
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

static void f411_write_buf_desc(WlFsr411FullGpu *p, int slot, uint32_t idx, const F411Buf *b) {
    VkDescriptorAddressInfoEXT ai = { VK_STRUCTURE_TYPE_DESCRIPTOR_ADDRESS_INFO_EXT, NULL, b->addr, b->size, VK_FORMAT_UNDEFINED };
    VkDescriptorGetInfoEXT gi = { VK_STRUCTURE_TYPE_DESCRIPTOR_GET_INFO_EXT, NULL, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, { .pStorageBuffer = &ai } };
    size_t bsz = p->db_props.storageBufferDescriptorSize;
    uint8_t *dst = (uint8_t *)p->desc_buf[slot][2].mapped + p->dsl_offs[2] + (VkDeviceSize)idx * p->mut_stride;
    p->vk.GetDescriptorEXT(p->vk.device, &gi, bsz, dst);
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
    F411_LOGI("AMD FSR 4.1.1 Full INT8 GPU (%s, 28 passes) READY!", pname);
    return 1;
}

WlFsr411FullGpu *wl_fsr411_full_gpu_create(const WlVkDispatch *vk, const char *fsr4_dir) {
    if (!vk || !vk->device || !fsr4_dir) return NULL;
    WlFsr411FullGpu *p = (WlFsr411FullGpu *)calloc(1, sizeof *p);
    if (!p) return NULL;
    p->vk = *vk;
    snprintf(p->dir, sizeof p->dir, "%s", fsr4_dir);
    p->last_preset = -1;
    p->last_preset_slot[0] = p->last_preset_slot[1] = -1;
    wl_gpu_timer_init(&p->timer, vk);

    if (!vk->has_desc_buf || !vk->has_mut_desc || !vk->has_bda || !vk->has_f16 || !vk->has_i8 ||
        !vk->has_int_dot || !vk->has_compute_derivs || !vk->has_sync2 ||
        !vk->GetDescriptorSetLayoutSizeEXT || !vk->GetDescriptorEXT ||
        !vk->CmdBindDescriptorBuffersEXT || !vk->CmdSetDescriptorBufferOffsetsEXT ||
        !vk->CmdBindDescriptorBufferEmbeddedSamplersEXT || !vk->CmdPipelineBarrier2) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "missing_vk_db_%d_i8_%d_dot_%d_deriv_%d",
                 vk->has_desc_buf, vk->has_i8, vk->has_int_dot, vk->has_compute_derivs);
        F411_LOGW("FSR 4.1.1 Full GPU unavailable on this driver (%s) — will fall back to FSR 4.1.2 Lite / FSR 3.1",
                  p->fail_reason);
        return p;
    }

    // On Turnip (Mesa's Adreno driver) this descriptor-buffer path runs but writes a black frame (Elite,
    // Adreno 830, Nov 2026); FSR 4.1.2 Lite (classic descriptors) works there. Lite stands in until this path
    // gets classic descriptors too. DROIDDECK_UPSCALE_FULL_ON_TURNIP=1 runs it anyway, for testing.
    {
        VkPhysicalDeviceDriverProperties drv = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
        VkPhysicalDeviceProperties2 dp2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &drv };
        vk->GetPhysicalDeviceProperties2(vk->phys_dev, &dp2);
        const char *force = dd_upscale_env("FULL_ON_TURNIP");
        if (drv.driverID == VK_DRIVER_ID_MESA_TURNIP && !(force && force[0] == '1')) {
            snprintf(p->fail_reason, sizeof p->fail_reason, "full_black_on_turnip_lite_used");
            F411_LOGW("FSR 4.1.1 Full GPU off on Turnip (black output) - FSR 4.1.2 Lite stands in");
            return p;
        }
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

    // Exact fsr4vk/quality-context.hpp descriptor set layouts:
    //   Set 0: binding 0 = SAMPLER[128] (variable descriptor count)
    //   Set 1: binding 0 = STORAGE_BUFFER[4], binding 1 = MUTABLE[128] (images!)
    //   Set 2: binding 0 = MUTABLE[128] (buffers!)
    //   Set 3: binding 0 = embedded immutable SAMPLER[1]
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
    VkPushConstantRange pcr = { VK_SHADER_STAGE_COMPUTE_BIT, 0, 24 };
    VkPipelineLayoutCreateInfo plci = {
        VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, NULL, 0, 4, p->dsl, 1, &pcr
    };
    if (vk->CreatePipelineLayout(vk->device, &plci, NULL, &p->pipe_lay) != VK_SUCCESS) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_pl_fail"); return p;
    }

    static const uint32_t k_desc_bindings[3] = { 0u, 1u, 0u };
    VkDeviceSize align = p->db_props.descriptorBufferOffsetAlignment ? p->db_props.descriptorBufferOffsetAlignment : 64u;
    for (int i = 0; i < 3; i++) {
        vk->GetDescriptorSetLayoutSizeEXT(vk->device, p->dsl[i], &p->dsl_sizes[i]);
        vk->GetDescriptorSetLayoutBindingOffsetEXT(vk->device, p->dsl[i], k_desc_bindings[i], &p->dsl_offs[i]);
        p->dsl_sizes[i] = (p->dsl_sizes[i] + align - 1u) / align * align;
    }

    for (int s = 0; s < 2; s++) {
        for (int i = 0; i < 3; i++) {
            VkBufferUsageFlags u = (i == 0) ? VK_BUFFER_USAGE_SAMPLER_DESCRIPTOR_BUFFER_BIT_EXT
                                            : VK_BUFFER_USAGE_RESOURCE_DESCRIPTOR_BUFFER_BIT_EXT;
            if (!f411_make_buf(p, p->dsl_sizes[i], u,
                               VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                               1, 1, &p->desc_buf[s][i])) {
                snprintf(p->fail_reason, sizeof p->fail_reason, "411_dbuf_fail"); return p;
            }
            memset(p->desc_buf[s][i].mapped, 0, (size_t)p->dsl_sizes[i]);
        }
        if (!f411_make_buf(p, F411_CONST_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                           VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                           1, 1, &p->const_buf[s])) {
            snprintf(p->fail_reason, sizeof p->fail_reason, "411_cbuf_fail"); return p;
        }
    }
    if (!f411_make_buf(p, F411_SCRATCH_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                       VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, 1, 0, &p->scratch_buf)) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_scratch_fail"); return p;
    }

    VkImageUsageFlags iu = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    if (!f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R16G16B16A16_SFLOAT, iu, &p->img_hist) ||
        !f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R16G16B16A16_SFLOAT, iu, &p->img_reproj) ||
        !f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R8G8B8A8_UNORM, iu, &p->img_recurrent) ||
        !f411_make_img(p, F411_UW, F411_UH, VK_FORMAT_R16G16B16A16_SFLOAT, iu | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, &p->img_out) ||
        !f411_make_img(p, 2u, 1u, VK_FORMAT_R32_SFLOAT, iu, &p->img_exp_out) ||
        !f411_make_img(p, 1u, 1u, VK_FORMAT_R32_UINT, iu, &p->img_exp_at) ||
        !f411_make_img(p, f411_div_up(F411_UW, 16u), f411_div_up(F411_UH, 16u), VK_FORMAT_R32_SFLOAT, iu, &p->img_exp_mip)) {
        snprintf(p->fail_reason, sizeof p->fail_reason, "411_img_fail"); return p;
    }

    // Exact fsr4vk/quality-context.hpp Set 2 buffer bindings:
    //   index 11 = scratch (pre + model_1..12), index 30 = initializer (per preset), index 62 = scratch (post u11)
    for (int s = 0; s < 2; s++) {
        f411_write_buf_desc(p, s, 11u, &p->scratch_buf);
        f411_write_buf_desc(p, s, 62u, &p->scratch_buf);
    }

    p->ready = 1;
    p->need_reset = 1;
    return p;
}

void wl_fsr411_full_gpu_reset(WlFsr411FullGpu *p) {
    if (!p) return;
    p->need_reset = 1;
    p->have_prev_j = 0;
}

int wl_fsr411_full_gpu_is_ready(const WlFsr411FullGpu *p) { return p && p->ready; }
const char *wl_fsr411_full_gpu_fail_reason(const WlFsr411FullGpu *p) {
    return (p && p->fail_reason[0]) ? p->fail_reason : "ok";
}

static VkImageView f411_get_view(WlFsr411FullGpu *p, VkImage img, VkFormat fmt, VkImageAspectFlags asp) {
    for (int i = 0; i < p->vcache_n; i++) {
        if (p->vcache[i].img == img && p->vcache[i].fmt == fmt && p->vcache[i].aspect == asp)
            return p->vcache[i].view;
    }
    VkImageViewCreateInfo ci = {
        VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, NULL, 0, img, VK_IMAGE_VIEW_TYPE_2D, fmt,
        {0,0,0,0}, { asp, 0, 1, 0, 1 }
    };
    VkImageView v = VK_NULL_HANDLE;
    if (p->vk.CreateImageView(p->vk.device, &ci, NULL, &v) != VK_SUCCESS) return VK_NULL_HANDLE;
    if (p->vcache_n < F411_VIEW_CACHE) p->vcache[p->vcache_n++] = (F411ViewEnt){ img, fmt, asp, v };
    return v;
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

static void f411_compute_bar2(WlFsr411FullGpu *p, VkCommandBuffer cb) {
    VkMemoryBarrier2 mb = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2,
        .srcStageMask = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
        .srcAccessMask = VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
        .dstStageMask = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
        .dstAccessMask = VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT,
    };
    VkDependencyInfo dep = { VK_STRUCTURE_TYPE_DEPENDENCY_INFO, NULL, 0, 1, &mb, 0, NULL, 0, NULL };
    p->vk.CmdPipelineBarrier2(cb, &dep);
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

int wl_fsr411_full_gpu_dispatch(WlFsr411FullGpu *p, VkCommandBuffer cb,
                                const WlFsr4FrameDesc *frame,
                                VkImage color_img, VkFormat color_fmt,
                                VkImage depth_img, VkFormat depth_fmt,
                                VkImage motion_img, VkFormat motion_fmt,
                                VkImage out_img, uint32_t ow, uint32_t oh,
                                float sharpness,
                                uint32_t *out_gpu_us,
                                uint64_t *out_dispatches,
                                const char **out_reason) {
    if (!p || !p->ready || !frame || !color_img || !depth_img || !motion_img || !out_img) {
        if (out_reason) *out_reason = (p && p->fail_reason[0]) ? p->fail_reason : "411_full_unavailable";
        return 0;
    }
    uint32_t rw = frame->render_w, rh = frame->render_h;
    if (rw < 320u || rh < 180u || rw > F411_UW || rh > F411_UH) {
        if (out_reason) *out_reason = "411_full_res_unsupported";
        return 0;
    }

    int preset = (ow * 10u >= rw * 18u) ? 1 : 0; // >=1.8x -> performance, else quality
    if (!f411_load_preset(p, preset)) {
        // Try alternate preset if one is missing
        if (!f411_load_preset(p, preset ^ 1)) {
            if (out_reason) *out_reason = p->fail_reason;
            return 0;
        }
        preset ^= 1;
    }
    F411Preset *pr = &p->presets[preset];

    VkImageView vcol = frame->color.vk_view ? (VkImageView)(uintptr_t)frame->color.vk_view
                                            : f411_get_view(p, color_img, color_fmt, VK_IMAGE_ASPECT_COLOR_BIT);
    VkImageView vdep = frame->depth.vk_view ? (VkImageView)(uintptr_t)frame->depth.vk_view
                                            : f411_get_view(p, depth_img, depth_fmt, VK_IMAGE_ASPECT_DEPTH_BIT);
    VkImageView vmv  = frame->motion.vk_view ? (VkImageView)(uintptr_t)frame->motion.vk_view
                                             : f411_get_view(p, motion_img, motion_fmt, VK_IMAGE_ASPECT_COLOR_BIT);
    if (!vcol || !vdep || !vmv) {
        if (out_reason) *out_reason = "411_view_fail";
        return 0;
    }

    uint32_t tslot = wl_gpu_timer_begin(&p->timer, &p->vk, cb);
    int slot = (int)(p->frame_idx & 1u);
    if (p->last_preset_slot[slot] != preset) {
        f411_write_buf_desc(p, slot, 30u, &pr->init_buf);
        p->last_preset_slot[slot] = preset;
    }

    int first_imgs = !p->imgs_inited;
    int do_reset = first_imgs || p->need_reset || ((frame->flags & WLFSR4_FLAG_RESET) != 0) ||
                   (p->last_preset >= 0 && p->last_preset != preset);
    p->need_reset = 0;

    int disp_res_mv = (frame->flags & WLFSR4_FLAG_DISPLAY_RES_MV) != 0;
    float mv_w = (float)(disp_res_mv ? ow : rw);
    float mv_h = (float)(disp_res_mv ? oh : rh);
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

    uint8_t *cm = (uint8_t *)p->const_buf[slot].mapped;
    memset(cm, 0, F411_CONST_BYTES);
    memcpy(cm, &k, sizeof k);
    memcpy(cm + 512, &spd, sizeof spd);
    memcpy(cm + 1024, tensors, sizeof tensors);

    f411_write_img_desc(p, slot, 12u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_hist.view);
    f411_write_img_desc(p, slot, 13u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vmv);
    f411_write_img_desc(p, slot, 14u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vdep);
    f411_write_img_desc(p, slot, 15u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);
    f411_write_img_desc(p, slot, 16u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_recurrent.view);
    f411_write_img_desc(p, slot, 29u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_exp_out.view);
    f411_write_img_desc(p, slot, 3u,  VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_reproj.view);
    f411_write_img_desc(p, slot, 66u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);
    f411_write_img_desc(p, slot, 72u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_reproj.view);
    f411_write_img_desc(p, slot, 80u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, p->img_exp_out.view);
    f411_write_img_desc(p, slot, 52u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_hist.view);
    f411_write_img_desc(p, slot, 53u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_out.view);
    f411_write_img_desc(p, slot, 57u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_recurrent.view);
    f411_write_img_desc(p, slot, 90u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_at.view);
    f411_write_img_desc(p, slot, 91u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_mip.view);
    f411_write_img_desc(p, slot, 92u, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, p->img_exp_out.view);
    f411_write_img_desc(p, slot, 93u, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, vcol);

    if (first_imgs) {
        VkClearColorValue z; memset(&z, 0, sizeof z);
        VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
        VkImage all[7] = { p->img_hist.img, p->img_reproj.img, p->img_recurrent.img, p->img_out.img,
                           p->img_exp_out.img, p->img_exp_at.img, p->img_exp_mip.img };
        for (int i = 0; i < 7; i++) {
            f411_img_bar2(p, cb, all[i], VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                          VK_PIPELINE_STAGE_2_NONE, 0, VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
            p->vk.CmdClearColorImage(cb, all[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &z, 1, &rng);
        }
        f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        for (int i = 0; i < 5; i++) {
            VkImage gims[5] = { p->img_reproj.img, p->img_exp_out.img, p->img_exp_at.img, p->img_exp_mip.img, p->img_out.img };
            f411_img_bar2(p, cb, gims[i], VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                          VK_PIPELINE_STAGE_2_CLEAR_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                          VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        }
        p->imgs_inited = 1;
    } else {
        f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
        f411_img_bar2(p, cb, p->img_hist.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_recurrent.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
        f411_img_bar2(p, cb, p->img_reproj.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                      VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    }

    // Per-frame zero-clear of scratch buffer + host->compute descriptor/const visibility (quality-context.hpp:906-919)
    {
        VkMemoryBarrier2 sb = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2,
            .srcStageMask = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
            .srcAccessMask = VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
            .dstStageMask = VK_PIPELINE_STAGE_2_CLEAR_BIT,
            .dstAccessMask = VK_ACCESS_2_TRANSFER_WRITE_BIT,
        };
        VkDependencyInfo dep = { VK_STRUCTURE_TYPE_DEPENDENCY_INFO, NULL, 0, 1, &sb, 0, NULL, 0, NULL };
        p->vk.CmdPipelineBarrier2(cb, &dep);
        p->vk.CmdFillBuffer(cb, p->scratch_buf.buf, 0, VK_WHOLE_SIZE, 0u);
        sb.srcStageMask = VK_PIPELINE_STAGE_2_CLEAR_BIT | VK_PIPELINE_STAGE_2_HOST_BIT;
        sb.srcAccessMask = VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT;
        sb.dstStageMask = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT;
        sb.dstAccessMask = VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT | VK_ACCESS_2_DESCRIPTOR_BUFFER_READ_BIT_EXT;
        p->vk.CmdPipelineBarrier2(cb, &dep);
    }

    VkImageLayout c_old = frame->color.vk_layout  ? (VkImageLayout)frame->color.vk_layout  : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout d_old = frame->depth.vk_layout  ? (VkImageLayout)frame->depth.vk_layout  : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    VkImageLayout m_old = frame->motion.vk_layout ? (VkImageLayout)frame->motion.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout o_old = frame->output.vk_layout ? (VkImageLayout)frame->output.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageAspectFlags dep_asp = f411_dep_asp(depth_fmt);

    f411_img_bar2(p, cb, color_img, VK_IMAGE_ASPECT_COLOR_BIT, c_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    f411_img_bar2(p, cb, depth_img, dep_asp, d_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
    f411_img_bar2(p, cb, motion_img, VK_IMAGE_ASPECT_COLOR_BIT, m_old, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

    // Bind 3 descriptor buffers + embedded sampler set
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
    uint32_t idxs[3] = { 0, 1, 2 };
    VkDeviceSize offs[3] = { 0, 0, 0 };
    p->vk.CmdSetDescriptorBufferOffsetsEXT(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipe_lay, 0, 3, idxs, offs);
    p->vk.CmdBindDescriptorBufferEmbeddedSamplersEXT(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p->pipe_lay, 3);

    // Pass 0: SPD auto-exposure
    VkDeviceAddress spd_addr = p->const_buf[slot].addr + 512u;
    uint32_t push_exp[4] = { (uint32_t)spd_addr, (uint32_t)(spd_addr >> 32), 90u, 93u };
    p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[0]);
    p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, 16, push_exp);
    p->vk.CmdDispatch(cb, f411_div_up(rw, 64u), f411_div_up(rh, 64u), 1u);
    f411_img_bar2(p, cb, p->img_exp_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);

    // Passes 1..27 (pre, border_0, model_1..12, border_12, post) — exact fsr411-recorder.hpp schedule
    VkDeviceAddress caddr = p->const_buf[slot].addr;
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
            push[cnt++] = (uint32_t)a;
            push[cnt++] = (uint32_t)(a >> 32);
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
            gx = f411_div_up(aw / d, 64u);
            gy = ah / d;
        }
        p->vk.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pr->pipes[i + 1u]);
        p->vk.CmdPushConstants(cb, p->pipe_lay, VK_SHADER_STAGE_COMPUTE_BIT, 0, cnt * 4u, push);
        p->vk.CmdDispatch(cb, gx, gy, 1u);
        if (i != 26u) f411_compute_bar2(p, cb);
    }

    // Blit internal 1920x1080 RGBA16F -> game's output image
    f411_img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
    f411_img_bar2(p, cb, out_img, VK_IMAGE_ASPECT_COLOR_BIT, o_old, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                  VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT);
    VkImageBlit blit = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { {0, 0, 0}, {(int32_t)F411_UW, (int32_t)F411_UH, 1} },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { {0, 0, 0}, {(int32_t)ow, (int32_t)oh, 1} },
    };
    p->vk.CmdBlitImage(cb, p->img_out.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                       out_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit,
                       (ow == F411_UW && oh == F411_UH) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
    f411_img_bar2(p, cb, p->img_out.img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                  VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
    f411_img_bar2(p, cb, out_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, o_old,
                  VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);

    // Restore game input layouts
    f411_img_bar2(p, cb, color_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, c_old,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    f411_img_bar2(p, cb, depth_img, dep_asp, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, d_old,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
    f411_img_bar2(p, cb, motion_img, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, m_old,
                  VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);

    wl_gpu_timer_end(&p->timer, &p->vk, cb, tslot);
    p->last_preset = preset;
    p->frame_idx++;
    p->dispatches++;
    if (out_gpu_us) *out_gpu_us = p->timer.last_us;
    if (out_dispatches) *out_dispatches = p->dispatches;
    if (out_reason) *out_reason = (preset == 0) ? "ok_fsr411_full_gpu_qual" : "ok_fsr411_full_gpu_perf";
    return 2;
}

void wl_fsr411_full_gpu_destroy(WlFsr411FullGpu *p) {
    if (!p) return;
    wl_gpu_timer_destroy(&p->timer, &p->vk);
    for (int i = 0; i < p->vcache_n; i++) {
        if (p->vcache[i].view) p->vk.DestroyImageView(p->vk.device, p->vcache[i].view, NULL);
    }
    for (int k = 0; k < 2; k++) {
        for (uint32_t i = 0; i < F411_PASS_COUNT; i++) {
            if (p->presets[k].pipes[i]) p->vk.DestroyPipeline(p->vk.device, p->presets[k].pipes[i], NULL);
        }
        f411_free_buf(p, &p->presets[k].init_buf);
    }
    f411_free_img(p, &p->img_hist);
    f411_free_img(p, &p->img_reproj);
    f411_free_img(p, &p->img_recurrent);
    f411_free_img(p, &p->img_out);
    f411_free_img(p, &p->img_exp_out);
    f411_free_img(p, &p->img_exp_at);
    f411_free_img(p, &p->img_exp_mip);
    f411_free_buf(p, &p->scratch_buf);
    for (int s = 0; s < 2; s++) {
        f411_free_buf(p, &p->const_buf[s]);
        for (int i = 0; i < 3; i++) f411_free_buf(p, &p->desc_buf[s][i]);
    }
    if (p->pipe_lay) p->vk.DestroyPipelineLayout(p->vk.device, p->pipe_lay, NULL);
    for (int i = 0; i < 4; i++) {
        if (p->dsl[i]) p->vk.DestroyDescriptorSetLayout(p->vk.device, p->dsl[i], NULL);
    }
    if (p->sampler) p->vk.DestroySampler(p->vk.device, p->sampler, NULL);
    free(p);
}
