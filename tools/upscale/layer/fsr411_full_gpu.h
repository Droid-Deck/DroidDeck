// Winlator Ludashi AMD FSR 4.1.1 Full INT8 GPU DP4a Pipeline (28 passes)
//
// Uses genuine AMD FSR 4.1.1 portable INT8 SPIR-V modules (pass-00..pass-27) and
// initializers.bin (131,072 B) from fsr4vk (quality & performance presets), running
// directly on Adreno 840 via VK_EXT_descriptor_buffer + VK_KHR_buffer_device_address +
// VK_KHR_shader_integer_dot_product + VK_KHR_compute_shader_derivatives.
//
// If the active Vulkan driver does not expose all required features, creation cleanly
// reports unavailable so fsr4_pipeline.c falls back to FSR 4.1.2 Lite GPU / FSR 3.1 GPU.
#pragma once

#include <vulkan/vulkan.h>
#include "fsr4_pipeline.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct WlFsr411FullGpu WlFsr411FullGpu;

WlFsr411FullGpu *wl_fsr411_full_gpu_create(const WlVkDispatch *vk, const char *fsr4_dir);
void             wl_fsr411_full_gpu_destroy(WlFsr411FullGpu *ctx);
void             wl_fsr411_full_gpu_reset(WlFsr411FullGpu *ctx);
int              wl_fsr411_full_gpu_is_ready(const WlFsr411FullGpu *ctx);
const char      *wl_fsr411_full_gpu_fail_reason(const WlFsr411FullGpu *ctx);

int wl_fsr411_full_gpu_dispatch(WlFsr411FullGpu *ctx, VkCommandBuffer cb,
                                const WlFsr4FrameDesc *frame,
                                VkImage color_img, VkFormat color_fmt,
                                VkImage depth_img, VkFormat depth_fmt,
                                VkImage motion_img, VkFormat motion_fmt,
                                VkImage out_img, uint32_t ow, uint32_t oh,
                                float sharpness,
                                uint32_t *out_gpu_us,
                                uint64_t *out_dispatches,
                                const char **out_reason);

#ifdef __cplusplus
}
#endif
