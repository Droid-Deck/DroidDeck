// Winlator NeuralScale Multi-Backend Upscaler Dispatcher
//
// 6-mode architecture (a legacy Automatic request maps to Full NPU or FSR 3.1 statically):
//   1. FSR 3.1 (GPU)                 — AMD FidelityFX FSR 3.1 temporal upscaling (safe universal fallback)
//   2. Snapdragon GSR 2 (Adreno GPU) — Qualcomm 3-pass packed YCoCg temporal upscaling (fastest)
//   3. FSR 4.1.2 Lite (Hexagon NPU)  — Zero-copy AHB native S8 Hexagon HTP NPU (Sync or Async)
//   4. FSR 4.1.2 Lite (Adreno GPU)   — Pure Vulkan DP4a compute with Tier 1 direct-out & SPD skip
//   5. FSR 4.1.1 Full (Hexagon NPU)  — Genuine 12-block FSR 4.1.1 Full zero-copy S8 HTP NPU (Sync or Async)
//   6. FSR 4.1.1 Full (Adreno GPU)   — Genuine 28-pass DP4a compute with Tier 1 direct-out & SPD skip
#define _GNU_SOURCE
#include "fsr4_pipeline.h"
#include "fsr411_full_gpu.h"
#include "fsr412_lite.h"
#include "fsr3_gpu.h"
#include "sgsr2_gpu.h"

#include "dd_upscale_compat.h"
#include "fsr4_qnn.h"
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define F4_TAG "DroidDeckUpscalePipe"
#define F4_LOGI(...) dd_upscale_log(DD_LOG_INFO, F4_TAG, __VA_ARGS__)
#define F4_LOGW(...) dd_upscale_log(DD_LOG_WARN, F4_TAG, __VA_ARGS__)
#define F4_LOGE(...) dd_upscale_log(DD_LOG_ERROR, F4_TAG, __VA_ARGS__)

// FSR 4.1.1 Full (NPU & GPU) enabled now that descriptor index 11u (prepass/U-Net scratch)
// is properly bound alongside 62u (postpass), eliminating the zero-input ghosting bug.
#define WL_ENABLE_DEPRECATED_FSR411_FULL 1

struct WlFsr4Pipeline {
    WlVkDispatch vk;

    WlFsr411FullGpu *fsr411_full;
    int fsr411_full_tried;
    WlFsr412Lite *fsr412_lite;
    int fsr412_lite_tried;
    WlFsr3Gpu *fsr3_gpu;
    int fsr3_gpu_tried;
    WlSgsr2Gpu *sgsr2_gpu;
    int sgsr2_gpu_tried;
    int last_engine;
    int history_stale;       /* frames went out unscaled (Off): the next upscaled frame starts a new history */
    int turnip;              /* -1 = not asked yet */
    int full_dx12_logged;
    /* Game threads can record dispatches into different command buffers at the same time. */
    pthread_mutex_t mu;

    /* Stand-in depth for callers that send none (XeSS makes depth optional): D32, cleared to "far". */
    VkImage blank_depth; VkDeviceMemory blank_depth_mem; uint32_t blank_depth_w, blank_depth_h; int blank_depth_far_zero;
    WlRetireToken blank_depth_tok;   /* newest recording that used it */
    /* Until a recording that clears it has run, every recording that uses it clears it again: a recording can be
     * thrown away unsubmitted, or run before the one that cleared it first. */
    int blank_depth_ready;
    uint32_t blank_depth_gen, blank_depth_watch_gen;
    WlRetireToken blank_depth_clear_tok;   /* newest recording that recorded the clear */
    WlRetireWatch blank_depth_watch;       /* one recording that recorded the clear, for image blank_depth_watch_gen */
};

// "" when no data dir is set: every backend then fails to load its files and frames take the blit fallback.
static const char *resolve_fsr4_dir(void) {
    const char *dir = dd_upscale_dir();
    return dir ? dir : "";
}

static const char *resolve_power_mode(void) {
    const char *pwr = dd_upscale_env("POWER");
    return pwr ? pwr : "balanced";
}

static void blank_depth_free(WlFsr4Pipeline *p) {
    if (p->blank_depth) p->vk.DestroyImage(p->vk.device, p->blank_depth, NULL);
    if (p->blank_depth_mem) p->vk.FreeMemory(p->vk.device, p->blank_depth_mem, NULL);
    p->blank_depth = VK_NULL_HANDLE; p->blank_depth_mem = VK_NULL_HANDLE;
    p->blank_depth_w = p->blank_depth_h = 0;
}

/* The work is recorded into the game's command buffers, which may not have run (or been submitted) yet: a replaced
 * image goes once every recording that used it is done. The engines drop their views of it first. 0 = the release
 * could not be queued (out of memory): the image stays. */
static int blank_depth_retire(WlFsr4Pipeline *p) {
    wl_fsr3_gpu_forget_image(p->fsr3_gpu, p->blank_depth);
    if (p->fsr412_lite) wl_fsr412_lite_forget_image(p->fsr412_lite, p->blank_depth);
    if (p->fsr411_full) wl_fsr411_full_gpu_forget_image(p->fsr411_full, p->blank_depth);
    wl_sgsr2_gpu_forget_image(p->sgsr2_gpu, p->blank_depth);
    if (!wl_retire_defer_destroy2(p->vk.retire, p->blank_depth_tok,
                                  WL_RETIRE_IMAGE, (uint64_t)(uintptr_t)p->blank_depth,
                                  WL_RETIRE_MEMORY, (uint64_t)(uintptr_t)p->blank_depth_mem))
        return 0;
    p->blank_depth = VK_NULL_HANDLE; p->blank_depth_mem = VK_NULL_HANDLE;
    p->blank_depth_w = p->blank_depth_h = 0;
    p->blank_depth_tok = 0;
    return 1;
}

/* Clears to the far plane (0 with inverted depth, 1 otherwise) and leaves it in SHADER_READ_ONLY_OPTIMAL, after any
 * earlier recording's reads or clear of it on the queue. */
static void blank_depth_clear(WlFsr4Pipeline *p, VkCommandBuffer cb) {
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1};
    VkImageMemoryBarrier to_dst = {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = p->blank_depth, .subresourceRange = range};
    p->vk.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &to_dst);
    VkClearDepthStencilValue far = {p->blank_depth_far_zero ? 0.0f : 1.0f, 0};
    p->vk.CmdClearDepthStencilImage(cb, p->blank_depth, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &far, 1, &range);
    VkImageMemoryBarrier to_read = to_dst;
    to_read.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT; to_read.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    to_read.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL; to_read.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    p->vk.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, NULL, 0, NULL, 1, &to_read);
}

static VkImage blank_depth_use(WlFsr4Pipeline *p, VkCommandBuffer cb) {
    WlRetire *r = p->vk.retire;
    WlRetireToken tok = wl_retire_mark(r, cb);
    if (tok > p->blank_depth_tok) p->blank_depth_tok = tok;
    if (!p->blank_depth_ready) {
        WlRetireWatch *w = &p->blank_depth_watch;
        int watching = w->tok && !wl_retire_done(r, w->tok);
        if (!watching && w->tok && w->ran && p->blank_depth_watch_gen == p->blank_depth_gen) {
            p->blank_depth_ready = 1;
        } else if (!tok || tok == WL_RETIRE_UNTRACKED || tok != p->blank_depth_clear_tok) {
            blank_depth_clear(p, cb);
            p->blank_depth_clear_tok = tok;
            if (!watching) {
                wl_retire_watch(r, tok, w);
                p->blank_depth_watch_gen = p->blank_depth_gen;
            }
        }
    }
    return p->blank_depth;
}

/* A render-sized D32 depth image cleared to the far plane (0 with inverted depth, 1 otherwise), left in
 * SHADER_READ_ONLY_OPTIMAL like a game's depth input. Only for callers that pass no depth at all: FSR 4
 * then reconstructs from colour and motion alone instead of being skipped. */
static VkImage blank_depth_get(WlFsr4Pipeline *p, VkCommandBuffer cb, uint32_t w, uint32_t h, int inverted) {
    if (p->blank_depth && p->blank_depth_w == w && p->blank_depth_h == h && p->blank_depth_far_zero == inverted)
        return blank_depth_use(p, cb);
    if (p->blank_depth && !blank_depth_retire(p)) return VK_NULL_HANDLE;
    if (!p->vk.CmdClearDepthStencilImage || !p->vk.GetPhysicalDeviceMemoryProperties) return VK_NULL_HANDLE;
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
    VkPhysicalDeviceMemoryProperties mp;
    p->vk.GetPhysicalDeviceMemoryProperties(p->vk.phys_dev, &mp);
    uint32_t mt = UINT32_MAX;
    for (uint32_t i = 0; i < mp.memoryTypeCount && mt == UINT32_MAX; i++)
        if ((mr.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) mt = i;
    for (uint32_t i = 0; i < mp.memoryTypeCount && mt == UINT32_MAX; i++)
        if (mr.memoryTypeBits & (1u << i)) mt = i;
    VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = mr.size, .memoryTypeIndex = mt};
    if (mt == UINT32_MAX || p->vk.AllocateMemory(p->vk.device, &ai, NULL, &p->blank_depth_mem) != VK_SUCCESS ||
        p->vk.BindImageMemory(p->vk.device, p->blank_depth, p->blank_depth_mem, 0) != VK_SUCCESS) {
        blank_depth_free(p);
        return VK_NULL_HANDLE;
    }
    p->blank_depth_w = w; p->blank_depth_h = h; p->blank_depth_far_zero = inverted;
    p->blank_depth_gen++;
    p->blank_depth_ready = 0;
    p->blank_depth_clear_tok = 0;
    F4_LOGI("the game sends no depth; a %ux%u stand-in (far = %d) is used", w, h, inverted ? 0 : 1);
    return blank_depth_use(p, cb);
}

VkResult wl_vk_import_dmabuf(const WlVkDispatch *vk, int fd, VkDeviceSize size, VkBuffer buf, const void *alloc_next,
                             VkDeviceMemory *out) {
    if (!vk || fd < 0 || buf == VK_NULL_HANDLE || !out || !vk->has_ext_dmabuf || !vk->GetMemoryFdPropertiesKHR ||
        !vk->GetPhysicalDeviceMemoryProperties)
        return VK_ERROR_FEATURE_NOT_PRESENT;
    VkMemoryFdPropertiesKHR fp = { .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR };
    VkResult r = vk->GetMemoryFdPropertiesKHR(vk->device, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &fp);
    if (r != VK_SUCCESS) return r;
    VkMemoryRequirements mr;
    vk->GetBufferMemoryRequirements(vk->device, buf, &mr);
    const uint32_t bits = fp.memoryTypeBits & mr.memoryTypeBits;
    if (!bits || mr.size > size) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    VkPhysicalDeviceMemoryProperties mp;
    vk->GetPhysicalDeviceMemoryProperties(vk->phys_dev, &mp);
    uint32_t mt = UINT32_MAX;
    for (uint32_t i = 0; i < mp.memoryTypeCount && mt == UINT32_MAX; i++)
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) mt = i;
    for (uint32_t i = 0; i < mp.memoryTypeCount && mt == UINT32_MAX; i++)
        if (bits & (1u << i)) mt = i;
    if (mt == UINT32_MAX) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    // A successful import owns the fd it was given: hand it a copy, the engine keeps its own.
    const int dfd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (dfd < 0) return VK_ERROR_OUT_OF_HOST_MEMORY;
    VkImportMemoryFdInfoKHR imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
        .pNext = alloc_next,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
        .fd = dfd,
    };
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &imp, .allocationSize = size, .memoryTypeIndex = mt,
    };
    VkDeviceMemory memory = VK_NULL_HANDLE;
    r = vk->AllocateMemory(vk->device, &mai, NULL, &memory);
    if (r != VK_SUCCESS) {
        close(dfd);
        return r;
    }
    *out = memory;
    return VK_SUCCESS;
}

/*
 * HUD string for a frame an NPU engine left to the GPU, from that frame's reason: the NPU still starting (graph
 * load, first job), busy, a failed job, a game image the NPU cannot be given, or no NPU at all (its start failed).
 * The glibc build reaches the NPU only through DroidDeck's NPU helper; without one it says the NPU needs Bionic.
 * Replaces the single "(NPU warmup)", which also showed when the NPU never ran.
 */
static const char *npu_gpu_tag(int full, const char *reason) {
#ifdef DD_UPSCALE_NO_ANDROID
    if (!wl_fsr4_qnn_remote_configured())
        return full ? "FSR4.1-Full-GPU (NPU needs Bionic)" : "FSR4.1-Lite-GPU (NPU needs Bionic)";
#endif
    if (reason && strstr(reason, "npu_failed"))
        return full ? "FSR4.1-Full-GPU (no NPU)" : "FSR4.1-Lite-GPU (no NPU)";
    if (reason && strstr(reason, "job_failed"))
        return full ? "FSR4.1-Full-GPU (NPU error)" : "FSR4.1-Lite-GPU (NPU error)";
    if (reason && strstr(reason, "npu_busy"))
        return full ? "FSR4.1-Full-GPU (NPU busy)" : "FSR4.1-Lite-GPU (NPU busy)";
    // The game's color image cannot be copied (no TRANSFER_SRC, e.g. some native XeSS games): the NPU never gets
    // this game's frames, so it is not "starting".
    if (reason && strstr(reason, "color_no_transfer"))
        return full ? "FSR4.1-Full-GPU (NPU not usable)" : "FSR4.1-Lite-GPU (NPU not usable)";
    return full ? "FSR4.1-Full-GPU (NPU starting)" : "FSR4.1-Lite-GPU (NPU starting)";
}

static const char *backend_display_name(int b) {
    switch (b) {
        case WL_FSR_BACKEND_FSR3_GPU:        return "FSR3.1-GPU";
        case WL_FSR_BACKEND_SGSR2_GPU:       return "SGSR2-Adreno";
        case WL_FSR_BACKEND_FSR4_1_LITE_NPU: return "FSR4.1-Lite-NPU";
        case WL_FSR_BACKEND_FSR4_1_LITE_GPU: return "FSR4.1-Lite-GPU";
        case WL_FSR_BACKEND_FSR4_1_FULL_NPU: return "FSR4.1-Full-NPU";
        case WL_FSR_BACKEND_FSR4_1_FULL_GPU: return "FSR4.1-Full-GPU";
        case WL_FSR_BACKEND_AUTO:            return "Auto";
        default:                             return "FSR4.1-Lite-GPU";
    }
}

// 0 = not recorded, *why says why: a native Vulkan caller (XeSS) need not create its input with TRANSFER_SRC or its
// output with TRANSFER_DST, and a blit on such an image is invalid; or a rectangle starts outside its image. Images the
// layer does not track are assumed to allow the copy. The rectangles start at the frame's subrect origins and are
// bounded like the bridge's own copy (wl_seam_fallback_blit): one that runs past its image is cut, and the other side
// by the same share so the scale stays. A size of 0 is unknown.
static int record_blit_fallback(WlFsr4Pipeline *p, VkCommandBuffer cb, const WlFsr4FrameDesc *f,
                                VkImage src, VkImageLayout src_lay, uint32_t rw, uint32_t rh,
                                VkImage dst, VkImageLayout dst_lay, uint32_t ow, uint32_t oh, const char **why) {
    VkImageUsageFlags src_usage = 0u, dst_usage = 0u;
    uint32_t sw = f->color.width, sh = f->color.height, dw = f->output.width, dh = f->output.height;
    if (wl_fsr4_lookup_image_info(p->vk.device, src, NULL, &sw, &sh, &src_usage) &&
        !(src_usage & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
        *why = "no_transfer_src";
        return 0;
    }
    if (wl_fsr4_lookup_image_info(p->vk.device, dst, NULL, &dw, &dh, &dst_usage) &&
        !(dst_usage & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        *why = "no_transfer_dst";
        return 0;
    }
    uint32_t sx = f->color.subrect_x, sy = f->color.subrect_y, dx = f->output.subrect_x, dy = f->output.subrect_y;
    if ((sw && sx >= sw) || (sh && sy >= sh) || (dw && dx >= dw) || (dh && dy >= dh)) {
        *why = "rect_outside_image";
        return 0;
    }
    if (sw && rw > sw - sx) { uint32_t cut = sw - sx; ow = (uint32_t)((uint64_t)ow * cut / rw); rw = cut; }
    if (sh && rh > sh - sy) { uint32_t cut = sh - sy; oh = (uint32_t)((uint64_t)oh * cut / rh); rh = cut; }
    if (dw && ow > dw - dx) { uint32_t cut = dw - dx; rw = (uint32_t)((uint64_t)rw * cut / ow); ow = cut; }
    if (dh && oh > dh - dy) { uint32_t cut = dh - dy; rh = (uint32_t)((uint64_t)rh * cut / oh); oh = cut; }
    if (!rw || !rh || !ow || !oh) {
        *why = "rect_outside_image";
        return 0;
    }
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
        .srcOffsets = {{(int32_t)sx, (int32_t)sy, 0}, {(int32_t)(sx + rw), (int32_t)(sy + rh), 1}},
        .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .dstOffsets = {{(int32_t)dx, (int32_t)dy, 0}, {(int32_t)(dx + ow), (int32_t)(dy + oh), 1}},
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
    return 1;
}

WlFsr4Pipeline *wl_fsr4_pipe_create(const WlVkDispatch *vk) {
    WlFsr4Pipeline *p = (WlFsr4Pipeline *)calloc(1, sizeof *p);
    if (!p) return NULL;
    p->vk = *vk;
    p->last_engine = -1;
    p->turnip = -1;
    pthread_mutex_init(&p->mu, NULL);
    return p;
}

void wl_fsr4_pipe_release_sync_events(WlFsr4Pipeline *p) {
    if (!p) return;
    if (p->fsr411_full) wl_fsr411_full_gpu_release_sync_events(p->fsr411_full);
    if (p->fsr412_lite) wl_fsr412_lite_release_sync_events(p->fsr412_lite);
}

void wl_fsr4_pipe_destroy(WlFsr4Pipeline *p) {
    if (!p) return;
    wl_fsr4_pipe_release_sync_events(p);
    if (p->vk.DeviceWaitIdle) p->vk.DeviceWaitIdle(p->vk.device);
    if (p->fsr411_full) { wl_fsr411_full_gpu_destroy(p->fsr411_full); p->fsr411_full = NULL; }
    if (p->fsr412_lite) { wl_fsr412_lite_destroy(p->fsr412_lite); p->fsr412_lite = NULL; }
    if (p->fsr3_gpu) { wl_fsr3_gpu_destroy(p->fsr3_gpu); p->fsr3_gpu = NULL; }
    if (p->sgsr2_gpu) { wl_sgsr2_gpu_destroy(p->sgsr2_gpu); p->sgsr2_gpu = NULL; }
    blank_depth_free(p);
    pthread_mutex_destroy(&p->mu);
    free(p);
}

// Kept for the layer's present hook; nothing reads present timing since the Automatic controller was removed.
void wl_fsr4_pipe_record_present(WlFsr4Pipeline *p, int64_t dt_ns) {
    (void)p;
    (void)dt_ns;
}

void wl_fsr4_pipe_forget_image(WlFsr4Pipeline *p, VkImage img) {
    if (!p || img == VK_NULL_HANDLE) return;
    pthread_mutex_lock(&p->mu);
    wl_fsr3_gpu_forget_image(p->fsr3_gpu, img);
    if (p->fsr412_lite) wl_fsr412_lite_forget_image(p->fsr412_lite, img);
    if (p->fsr411_full) wl_fsr411_full_gpu_forget_image(p->fsr411_full, img);
    wl_sgsr2_gpu_forget_image(p->sgsr2_gpu, img);
    pthread_mutex_unlock(&p->mu);
}

uint64_t wl_fsr4_pipe_caps(const WlFsr4Pipeline *p) {
    uint64_t c = 1u; // bit 0: layer alive
    if (p && (wl_fsr411_full_gpu_is_npu_ready(p->fsr411_full) ||
              wl_fsr412_lite_is_npu_ready(p->fsr412_lite)))
        c |= 1u << 1;  // bit 1: HTP NPU ready
    if (p && (wl_fsr411_full_gpu_is_ready(p->fsr411_full) ||
              wl_fsr412_lite_is_gpu_ready(p->fsr412_lite) ||
              wl_fsr3_gpu_is_ready(p->fsr3_gpu) ||
              wl_sgsr2_gpu_is_ready(p->sgsr2_gpu)))
        c |= 1u << 2;  // bit 2: GPU shaders ready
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
            case WL_FSR_BACKEND_SGSR2_GPU:
                ahb = "gpu_only";
                npu = wl_sgsr2_gpu_is_ready(p->sgsr2_gpu) ? "sgsr2_gpu" : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_FULL_GPU:
                ahb = "gpu_only";
                npu = wl_fsr411_full_gpu_is_ready(p->fsr411_full) ? "fsr411_full_gpu" : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_FULL_NPU:
                ahb = (p->vk.has_ext_ahb || p->vk.has_ext_dmabuf) ? "zc" : "staging";
                npu = p->fsr411_full ? wl_fsr411_full_gpu_npu_state(p->fsr411_full) : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_LITE_GPU:
                ahb = "gpu_only";
                npu = wl_fsr412_lite_is_gpu_ready(p->fsr412_lite) ? "fsr412_lite_gpu" : "standby";
                break;
            case WL_FSR_BACKEND_FSR4_1_LITE_NPU:
            default:
                ahb = (p->vk.has_ext_ahb || p->vk.has_ext_dmabuf) ? "zc" : "staging";
                npu = p->fsr412_lite ? wl_fsr412_lite_npu_state(p->fsr412_lite) : "standby";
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
                             VkImage dst_img, VkImageLayout dst_lay, uint32_t ow, uint32_t oh, int dst_no_xfer,
                             float sharpness,
                             int is_fallback, const char *fallback_tag, const char *fallback_reason,
                             WlFsrDispatchResult *res) {
    // FSR 3.1 and the blit both end in a copy into the output.
    if (dst_no_xfer) {
        res->rc = WL_FSR4_DISPATCH_UNSUPPORTED;
        res->npu_used = 0;
        res->backend_tag = "Blit (no transfer usage)";
        res->reason = "output_no_transfer_usage";
        return WL_FSR4_DISPATCH_UNSUPPORTED;
    }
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
        if (f3_rc == WL_FSR4_DISPATCH_UNSUPPORTED) {
            res->rc = WL_FSR4_DISPATCH_UNSUPPORTED;
            res->npu_used = 0;
            res->backend_tag = "Blit (no transfer usage)";
            return WL_FSR4_DISPATCH_UNSUPPORTED;
        }
    } else {
        res->reason = "missing_fsr3_shaders";
    }
    const char *why = NULL;
    if (!record_blit_fallback(p, cb, frame, src_img, src_lay, rw, rh, dst_img, dst_lay, ow, oh, &why)) {
        res->rc = WL_FSR4_DISPATCH_UNSUPPORTED;
        res->npu_used = 0;
        res->backend_tag = strcmp(why, "rect_outside_image") ? "Blit (no transfer usage)" : "Blit (rect outside image)";
        if (!strcmp(why, "rect_outside_image")) res->reason = "fallback_rect_outside_image";
        return WL_FSR4_DISPATCH_UNSUPPORTED;
    }
    res->rc = 1;
    res->npu_used = 0;
    res->fallback_used = 1;
    res->backend_tag = "Blit (fallback)";
    return 1;
}

static int run_fsr411_full(WlFsr4Pipeline *p, VkCommandBuffer cb,
                           const WlFsr4FrameDesc *frame,
                           VkImage src_img, VkFormat src_fmt,
                           VkImage dep_img, VkFormat dep_fmt,
                           VkImage mv_img, VkFormat mv_fmt,
                           VkImage exp_img, VkFormat exp_fmt,
                           VkImage dst_img, VkFormat dst_fmt, VkImageUsageFlags dst_usage,
                           uint32_t ow, uint32_t oh,
                           int use_npu, int npu_sync, float sharpness,
                           WlFsrDispatchResult *res) {
    if (!p->fsr411_full_tried) {
        p->fsr411_full_tried = 1;
        p->fsr411_full = wl_fsr411_full_gpu_create(&p->vk, resolve_fsr4_dir(), resolve_power_mode());
    }
    if (!p->fsr411_full) {
        res->reason = "missing_fsr411_full";
        return 0;
    }
    int used_npu = 0;
    uint32_t gpu_us = 0u, htp_us = 0u;
    uint64_t dispatches = 0u;
    const char *reason = NULL;
    int rc = wl_fsr411_full_gpu_dispatch(p->fsr411_full, cb, frame,
                                         src_img, src_fmt,
                                         dep_img, dep_fmt,
                                         mv_img, mv_fmt,
                                         exp_img, exp_fmt,
                                         dst_img, dst_fmt, dst_usage, ow, oh,
                                         use_npu, npu_sync, sharpness,
                                         &used_npu, &gpu_us, &htp_us, &dispatches, &reason);
    if (rc == 2) {
        res->rc = 2;
        res->npu_used = used_npu;
        res->fallback_used = (use_npu && !used_npu);
        res->gpu_us = gpu_us;
        res->htp_us = htp_us;
        res->dispatches = dispatches;
        if (used_npu) {
            res->backend_tag = "FSR4.1-Full-NPU";
        } else if (use_npu) {
            res->backend_tag = npu_gpu_tag(1, reason);
        } else {
            res->backend_tag = "FSR4.1-Full-GPU";
        }
        res->reason = reason ? reason : (used_npu ? "ok_fsr411_full_npu" : "ok_fsr411_full_gpu");
        return 2;
    }
    res->reason = reason ? reason : "fsr411_full_unavailable";
    return 0;
}

// FSR 4.1.1 Full writes a black frame on Turnip when the game itself uses VK_EXT_descriptor_buffer in the command
// buffers the upscaler records into (vkd3d-proton: XeSS DX12 sample black in 9/9 shots, picture back once vkd3d stops
// using the extension; Red Magic 12 Pro A850, Dec 2026). The layer hides the extension from games, so this only
// triggers when a game enables it anyway: FSR 4.1.2 Lite stands in. DROIDDECK_UPSCALE_FULL_ON_TURNIP=1 runs Full anyway.
static int full_black_here(WlFsr4Pipeline *p, const WlFsr4FrameDesc *frame) {
    (void)frame;
    if (!p->vk.app_desc_buf) return 0;
    if (p->turnip < 0) {
        VkPhysicalDeviceDriverProperties drv = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
        VkPhysicalDeviceProperties2 dp2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &drv };
        p->turnip = 0;
        if (p->vk.GetPhysicalDeviceProperties2) {
            p->vk.GetPhysicalDeviceProperties2(p->vk.phys_dev, &dp2);
            p->turnip = drv.driverID == VK_DRIVER_ID_MESA_TURNIP;
        }
    }
    if (!p->turnip) return 0;
    const char *force = dd_upscale_env("FULL_ON_TURNIP");
    if (force && force[0] == '1') return 0;
    if (!p->full_dx12_logged) {
        p->full_dx12_logged = 1;
        F4_LOGW("FSR 4.1.1 Full off: the game uses descriptor buffers on Turnip (black frame) - FSR 4.1.2 Lite stands in");
    }
    return 1;
}

static int run_fsr412_lite(WlFsr4Pipeline *p, VkCommandBuffer cb,
                           const WlFsr4FrameDesc *frame,
                           VkImage src_img, VkFormat src_fmt, uint32_t cw, uint32_t ch,
                           VkImage dep_img, VkFormat dep_fmt,
                           VkImage mv_img, VkFormat mv_fmt,
                           VkImage exp_img, VkFormat exp_fmt,
                           VkImage dst_img, VkFormat dst_fmt, VkImageUsageFlags dst_usage,
                           uint32_t ow, uint32_t oh,
                           int use_npu, int npu_sync, float sharpness,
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
                                     exp_img, exp_fmt,
                                     dst_img, dst_fmt, dst_usage, ow, oh,
                                     use_npu, npu_sync, sharpness,
                                     &used_npu, &gpu_us, &htp_us, &dispatches, &reason);
    if (rc == 2) {
        res->rc = 2;
        res->npu_used = used_npu;
        res->fallback_used = (use_npu && !used_npu);
        res->gpu_us = gpu_us;
        res->htp_us = htp_us;
        res->dispatches = dispatches;
        if (used_npu) {
            res->backend_tag = "FSR4.1-Lite-NPU";
        } else if (use_npu) {
            res->backend_tag = npu_gpu_tag(0, reason);
        } else {
            res->backend_tag = "FSR4.1-Lite-GPU";
        }
        res->reason = reason ? reason : (used_npu ? "ok_fsr412_lite_npu" : "ok_fsr412_lite_gpu");
        return 2;
    }
    res->reason = reason ? reason : "fsr412_lite_unavailable";
    return 0;
}

static int pipe_dispatch_locked(WlFsr4Pipeline *p, VkCommandBuffer cb,
                                const WlFsr4FrameDesc *frame,
                                const WlFsrDispatchConfig *cfg,
                                WlFsrDispatchResult *out_res) {
    WlFsrDispatchResult local_res;
    memset(&local_res, 0, sizeof local_res);
    local_res.backend_tag = "Off";
    WlFsrDispatchResult *res = out_res ? out_res : &local_res;
    memset(res, 0, sizeof *res);

    if (!p || !frame || !cb) return 0;

    VkImage src_img = (VkImage)(uintptr_t)frame->color.vk_image;
    VkImage dep_img = (VkImage)(uintptr_t)frame->depth.vk_image;
    VkImage mv_img  = (VkImage)(uintptr_t)frame->motion.vk_image;
    VkImage exp_img = (VkImage)(uintptr_t)frame->exposure.vk_image;
    VkImage dst_img = (VkImage)(uintptr_t)frame->output.vk_image;
    if (!src_img || !dst_img) return 0;

    uint32_t rw = frame->render_w, rh = frame->render_h;
    uint32_t ow = frame->output_w, oh = frame->output_h;
    VkFormat src_fmt = (VkFormat)frame->color.vk_format;
    VkFormat dep_fmt = (VkFormat)frame->depth.vk_format;
    VkFormat mv_fmt  = (VkFormat)frame->motion.vk_format;
    VkFormat exp_fmt = (VkFormat)frame->exposure.vk_format;
    VkFormat dst_fmt = (VkFormat)frame->output.vk_format;
    VkImageUsageFlags dst_usage = 0u;
    int dst_no_xfer = 0;     /* tracked output without TRANSFER_DST: no copy into it may be recorded */
    if (!rw || !rh || src_fmt == VK_FORMAT_UNDEFINED) {
        uint32_t w = 0, h = 0; VkFormat f = VK_FORMAT_UNDEFINED;
        if (wl_fsr4_lookup_image_info(p->vk.device, src_img, &f, &w, &h, NULL)) {
            if (!rw) rw = w;
            if (!rh) rh = h;
            if (src_fmt == VK_FORMAT_UNDEFINED) src_fmt = f;
        }
    }
    {
        uint32_t w = 0, h = 0; VkFormat f = VK_FORMAT_UNDEFINED; VkImageUsageFlags u = 0u;
        if (wl_fsr4_lookup_image_info(p->vk.device, dst_img, &f, &w, &h, &u)) {
            if (!ow) ow = w;
            if (!oh) oh = h;
            if (dst_fmt == VK_FORMAT_UNDEFINED) dst_fmt = f;
            dst_usage = u;
            dst_no_xfer = !(u & VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        }
    }
    if (dep_img && dep_fmt == VK_FORMAT_UNDEFINED) {
        wl_fsr4_lookup_image_info(p->vk.device, dep_img, &dep_fmt, NULL, NULL, NULL);
    }
    if (mv_img && mv_fmt == VK_FORMAT_UNDEFINED) {
        wl_fsr4_lookup_image_info(p->vk.device, mv_img, &mv_fmt, NULL, NULL, NULL);
    }
    if (exp_img && exp_fmt == VK_FORMAT_UNDEFINED) {
        wl_fsr4_lookup_image_info(p->vk.device, exp_img, &exp_fmt, NULL, NULL, NULL);
    }
    if (!rw || !rh || !ow || !oh) return 0;

    VkImageLayout src_lay = frame->color.vk_layout ? (VkImageLayout)frame->color.vk_layout : VK_IMAGE_LAYOUT_GENERAL;
    VkImageLayout dst_lay = frame->output.vk_layout ? (VkImageLayout)frame->output.vk_layout : VK_IMAGE_LAYOUT_GENERAL;

    int force_bypass      = cfg ? cfg->force_bypass : 0;
    int requested_backend = cfg ? cfg->backend : WL_FSR_BACKEND_AUTO;
    int npu_sync          = cfg ? cfg->npu_sync : 0;
    int has_supported_npu = cfg ? cfg->has_supported_npu : 0;
    float sharpness       = (cfg && cfg->sharpness >= 0.0f) ? cfg->sharpness
                          : ((frame->flags & WLFSR4_FLAG_SHARPEN) ? frame->sharpness : 0.55f);
    if (sharpness < 0.0f) sharpness = 0.0f;
    if (sharpness > 1.0f) sharpness = 1.0f;

    // Live OFF switch from Winlator's in-game left sidebar
    if (force_bypass) {
        p->history_stale = 1;
        if (dst_no_xfer) {
            res->rc = WL_FSR4_DISPATCH_UNSUPPORTED;
            res->backend_tag = "Off";
            res->reason = "bypass_no_transfer_usage";
            return WL_FSR4_DISPATCH_UNSUPPORTED;
        }
        const char *why = NULL;
        if (!record_blit_fallback(p, cb, frame, src_img, src_lay, rw, rh, dst_img, dst_lay, ow, oh, &why)) {
            res->rc = WL_FSR4_DISPATCH_UNSUPPORTED;
            res->backend_tag = "Off";
            res->reason = strcmp(why, "rect_outside_image") ? "bypass_no_transfer_src" : "bypass_rect_outside_image";
            return WL_FSR4_DISPATCH_UNSUPPORTED;
        }
        res->rc = 1;
        res->backend_tag = "Off";
        res->reason = "bypass_off";
        return 1;
    }

    // A legacy WL_FSR_BACKEND_AUTO maps to the device's static backend (Full NPU Async or FSR 3.1).
    int backend = (requested_backend == WL_FSR_BACKEND_AUTO)
                  ? (has_supported_npu ? WL_FSR_BACKEND_FSR4_1_FULL_NPU : WL_FSR_BACKEND_FSR3_GPU)
                  : requested_backend;
    {
#if !WL_ENABLE_DEPRECATED_FSR411_FULL
        if (backend == WL_FSR_BACKEND_FSR4_1_FULL_NPU) {
            backend = WL_FSR_BACKEND_FSR4_1_LITE_NPU;
        } else if (backend == WL_FSR_BACKEND_FSR4_1_FULL_GPU) {
            backend = WL_FSR_BACKEND_FSR4_1_LITE_GPU;
        }
#endif
        if (backend != WL_FSR_BACKEND_FSR3_GPU &&
            backend != WL_FSR_BACKEND_SGSR2_GPU &&
            backend != WL_FSR_BACKEND_FSR4_1_LITE_NPU &&
            backend != WL_FSR_BACKEND_FSR4_1_LITE_GPU &&
            backend != WL_FSR_BACKEND_FSR4_1_FULL_NPU &&
            backend != WL_FSR_BACKEND_FSR4_1_FULL_GPU) {
            // Normalize any legacy backend ID cleanly
            backend = (backend == WL_FSR_BACKEND_FSR4_0_NPU)
                      ? WL_FSR_BACKEND_FSR4_1_LITE_NPU
                      : WL_FSR_BACKEND_FSR3_GPU;
        }
    }

    // Handle live backend switching with clean history reset (no ghost frames on mode change)
    int switched = p->last_engine >= 0 && p->last_engine != backend;
    if (switched)
        F4_LOGI("Live backend switch: %s -> %s",
                backend_display_name(p->last_engine), backend_display_name(backend));
    if (switched || p->history_stale) {
        wl_fsr3_gpu_reset(p->fsr3_gpu);
        wl_sgsr2_gpu_reset(p->sgsr2_gpu);
        wl_fsr412_lite_reset(p->fsr412_lite);
        wl_fsr411_full_gpu_reset(p->fsr411_full);
        p->history_stale = 0;
    }
    p->last_engine = backend;

    // FSR 3.1 and SGSR 2 end in a copy into the output, and so does every fallback after them: decide before anything
    // is recorded. FSR 4.1 can write the output as a storage image, so it still gets its chance.
    if (dst_no_xfer && (backend == WL_FSR_BACKEND_FSR3_GPU || backend == WL_FSR_BACKEND_SGSR2_GPU)) {
        res->rc = WL_FSR4_DISPATCH_UNSUPPORTED;
        res->backend_tag = backend_display_name(backend);
        res->reason = "output_no_transfer_usage";
        return WL_FSR4_DISPATCH_UNSUPPORTED;
    }

    WlFsr4FrameDesc standin_frame;
    if (!dep_img) {
        dep_img = blank_depth_get(p, cb, rw, rh, (frame->flags & WLFSR4_FLAG_DEPTH_INVERTED) != 0);
        if (dep_img) {
            dep_fmt = VK_FORMAT_D32_SFLOAT;
            // The engines take the depth layout (and view, subrect) from the frame.
            standin_frame = *frame;
            standin_frame.depth = (WlFsr4ImageRef){ .vk_image = (uint64_t)(uintptr_t)dep_img, .vk_format = (uint32_t)dep_fmt,
                .vk_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, .width = rw, .height = rh };
            frame = &standin_frame;
        }
    }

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

    int rc = 0;
    if (backend == WL_FSR_BACKEND_FSR3_GPU) {
        rc = run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                               dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh, dst_no_xfer,
                               sharpness, 0, "FSR3.1-GPU", NULL, res);
    } else if (backend == WL_FSR_BACKEND_SGSR2_GPU) {
        if (!p->sgsr2_gpu_tried) {
            p->sgsr2_gpu_tried = 1;
            p->sgsr2_gpu = wl_sgsr2_gpu_create(&p->vk, resolve_fsr4_dir());
        }
        if (p->sgsr2_gpu && src_fmt != VK_FORMAT_UNDEFINED) {
            uint32_t gpu_us = 0u;
            uint64_t disps = 0u;
            const char *s2_reason = NULL;
            if (wl_sgsr2_gpu_dispatch(p->sgsr2_gpu, cb, frame,
                                      src_img, src_fmt, cw, ch,
                                      dep_img, dep_fmt, mv_img, mv_fmt,
                                      dst_img, ow, oh, sharpness,
                                      &gpu_us, &disps, &s2_reason) == 2) {
                res->rc = 2;
                res->npu_used = 0;
                res->fallback_used = 0;
                res->gpu_us = gpu_us;
                res->htp_us = 0u;
                res->dispatches = disps;
                res->backend_tag = "SGSR2-Adreno";
                res->reason = s2_reason ? s2_reason : "ok_sgsr2";
                rc = 2;
            }
        }
        if (rc != 2) {
            rc = run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh, dst_no_xfer,
                                   sharpness, 1, "FSR3.1-GPU (SGSR2 fallback)", "sgsr2_unavailable", res);
        }
    } else if (backend == WL_FSR_BACKEND_FSR4_1_FULL_NPU) {
        if (!full_black_here(p, frame) && run_fsr411_full(p, cb, frame, src_img, src_fmt,
                            dep_img, dep_fmt, mv_img, mv_fmt, exp_img, exp_fmt,
                            dst_img, dst_fmt, dst_usage, ow, oh,
                            1 /* NPU */, npu_sync, sharpness, res) == 2) {
            rc = 2;
        } else if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, exp_img, exp_fmt,
                                   dst_img, dst_fmt, dst_usage, ow, oh,
                                   1 /* NPU */, npu_sync, sharpness, res) == 2) {
            res->fallback_used = 1;
            rc = 2;
        } else {
            rc = run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh, dst_no_xfer,
                                   sharpness, 1, "FSR3.1-GPU (fallback)", res->reason, res);
        }
    } else if (backend == WL_FSR_BACKEND_FSR4_1_FULL_GPU) {
        if (!full_black_here(p, frame) && run_fsr411_full(p, cb, frame, src_img, src_fmt,
                            dep_img, dep_fmt, mv_img, mv_fmt, exp_img, exp_fmt,
                            dst_img, dst_fmt, dst_usage, ow, oh,
                            0 /* GPU */, 0, sharpness, res) == 2) {
            rc = 2;
        } else if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, exp_img, exp_fmt,
                                   dst_img, dst_fmt, dst_usage, ow, oh,
                                   0 /* GPU */, 0, sharpness, res) == 2) {
            res->fallback_used = 1;
            rc = 2;
        } else {
            rc = run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh, dst_no_xfer,
                                   sharpness, 1, "FSR3.1-GPU (fallback)", res->reason, res);
        }
    } else if (backend == WL_FSR_BACKEND_FSR4_1_LITE_NPU) {
        if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                            dep_img, dep_fmt, mv_img, mv_fmt, exp_img, exp_fmt,
                            dst_img, dst_fmt, dst_usage, ow, oh,
                            1 /* NPU */, npu_sync, sharpness, res) == 2) {
            rc = 2;
        } else {
            rc = run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh, dst_no_xfer,
                                   sharpness, 1, "FSR3.1-GPU (fallback)", res->reason, res);
        }
    } else {
        // WL_FSR_BACKEND_FSR4_1_LITE_GPU
        if (run_fsr412_lite(p, cb, frame, src_img, src_fmt, cw, ch,
                            dep_img, dep_fmt, mv_img, mv_fmt, exp_img, exp_fmt,
                            dst_img, dst_fmt, dst_usage, ow, oh,
                            0 /* GPU */, 0, sharpness, res) == 2) {
            rc = 2;
        } else {
            rc = run_fsr3_gpu_safe(p, cb, frame, src_img, src_fmt, src_lay, rw, rh, cw, ch,
                                   dep_img, dep_fmt, mv_img, mv_fmt, dst_img, dst_lay, ow, oh, dst_no_xfer,
                                   sharpness, 1, "FSR3.1-GPU (fallback)", res->reason, res);
        }
    }

    return rc;
}

int wl_fsr4_pipe_dispatch(WlFsr4Pipeline *p, VkCommandBuffer cb,
                          const WlFsr4FrameDesc *frame,
                          const WlFsrDispatchConfig *cfg,
                          WlFsrDispatchResult *out_res) {
    if (!p) return pipe_dispatch_locked(p, cb, frame, cfg, out_res);
    pthread_mutex_lock(&p->mu);
    int rc = pipe_dispatch_locked(p, cb, frame, cfg, out_res);
    pthread_mutex_unlock(&p->mu);
    return rc;
}
