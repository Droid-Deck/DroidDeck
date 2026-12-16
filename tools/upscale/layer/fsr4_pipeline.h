// Vulkan FSR 4.1.1 INT8 + Qualcomm Hexagon HTP v81 NPU pipeline for libVkLayer_winlator_fsr4_npu.so
#pragma once

#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>
#include "fsr4_seam_proto.h"
#include "fsr4_retire.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct WlVkDispatch {
    VkInstance       instance;
    VkPhysicalDevice phys_dev;
    VkDevice         device;
    uint32_t         graphics_qf;
    // When the GPU is done with work recorded into a game command buffer; usage rules in fsr4_retire.h. Never NULL
    // in engines: the layer creates no pipeline without it.
    WlRetire        *retire;

    // Detected optional extension/feature availability
    int has_desc_buf;
    int app_desc_buf;       // the game itself enabled VK_EXT_descriptor_buffer
    int has_mut_desc;
    int has_ext_ahb;
    int has_ext_dmabuf;     // VK_EXT_external_memory_dma_buf + VK_KHR_external_memory_fd (NPU helper buffer import)
    int has_bda;
    int has_f16;
    int has_i8;
    int has_int_dot;
    int has_sync2;
    int has_qf_foreign;
    int has_compute_derivs;
    int has_8bit_storage;
    int has_16bit_storage;
    int gather_ext_off;     // the game left shaderImageGatherExtended off (SGSR 2 Activate needs it)
    int has_timestamps;
    float timestamp_period;
    uint32_t subgroup_req_stages;
    uint32_t subgroup_min;
    uint32_t subgroup_max;

    // Instance-level dispatch
    PFN_vkGetPhysicalDeviceProperties          GetPhysicalDeviceProperties;
    PFN_vkGetPhysicalDeviceProperties2         GetPhysicalDeviceProperties2;
    PFN_vkGetPhysicalDeviceMemoryProperties    GetPhysicalDeviceMemoryProperties;
    PFN_vkGetPhysicalDeviceFormatProperties    GetPhysicalDeviceFormatProperties;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties GetPhysicalDeviceQueueFamilyProperties;

    // Device-level dispatch
    PFN_vkGetDeviceProcAddr                    GetDeviceProcAddr;
    PFN_vkCreateBuffer                         CreateBuffer;
    PFN_vkDestroyBuffer                        DestroyBuffer;
    PFN_vkGetBufferMemoryRequirements          GetBufferMemoryRequirements;
    PFN_vkBindBufferMemory                     BindBufferMemory;
    PFN_vkGetBufferDeviceAddress               GetBufferDeviceAddress;
    PFN_vkAllocateMemory                       AllocateMemory;
    PFN_vkFreeMemory                           FreeMemory;
    PFN_vkMapMemory                            MapMemory;
    PFN_vkUnmapMemory                          UnmapMemory;
    PFN_vkCreateImage                          CreateImage;
    PFN_vkDestroyImage                         DestroyImage;
    PFN_vkGetImageMemoryRequirements           GetImageMemoryRequirements;
    PFN_vkBindImageMemory                      BindImageMemory;
    PFN_vkCreateImageView                      CreateImageView;
    PFN_vkDestroyImageView                     DestroyImageView;
    PFN_vkCreateSampler                        CreateSampler;
    PFN_vkDestroySampler                       DestroySampler;
    PFN_vkCreateShaderModule                   CreateShaderModule;
    PFN_vkDestroyShaderModule                  DestroyShaderModule;
    PFN_vkCreateDescriptorSetLayout            CreateDescriptorSetLayout;
    PFN_vkDestroyDescriptorSetLayout           DestroyDescriptorSetLayout;
    PFN_vkCreateDescriptorPool                 CreateDescriptorPool;
    PFN_vkDestroyDescriptorPool                DestroyDescriptorPool;
    PFN_vkAllocateDescriptorSets               AllocateDescriptorSets;
    PFN_vkUpdateDescriptorSets                 UpdateDescriptorSets;
    PFN_vkCmdBindDescriptorSets                CmdBindDescriptorSets;
    PFN_vkCreatePipelineLayout                 CreatePipelineLayout;
    PFN_vkDestroyPipelineLayout                DestroyPipelineLayout;
    PFN_vkCreateComputePipelines               CreateComputePipelines;
    PFN_vkDestroyPipeline                      DestroyPipeline;
    PFN_vkCmdBindPipeline                      CmdBindPipeline;
    PFN_vkCmdPushConstants                     CmdPushConstants;
    PFN_vkCmdDispatch                          CmdDispatch;
    PFN_vkCmdPipelineBarrier                   CmdPipelineBarrier;
    PFN_vkCmdPipelineBarrier2                  CmdPipelineBarrier2;
    PFN_vkCmdClearColorImage                   CmdClearColorImage;
    PFN_vkCmdClearDepthStencilImage            CmdClearDepthStencilImage;
    PFN_vkCmdFillBuffer                        CmdFillBuffer;
    PFN_vkCmdCopyBuffer                        CmdCopyBuffer;
    PFN_vkCmdCopyImageToBuffer                 CmdCopyImageToBuffer;
    PFN_vkCmdCopyBufferToImage                 CmdCopyBufferToImage;
    PFN_vkCmdBlitImage                         CmdBlitImage;
    PFN_vkCmdCopyImage                         CmdCopyImage;
    PFN_vkDeviceWaitIdle                       DeviceWaitIdle;

    // Events (for same-frame NPU Sync mode + slot retirement)
    PFN_vkCreateEvent                          CreateEvent;
    PFN_vkDestroyEvent                         DestroyEvent;
    PFN_vkSetEvent                             SetEvent;
    PFN_vkResetEvent                           ResetEvent;
    PFN_vkGetEventStatus                       GetEventStatus;
    PFN_vkCmdSetEvent                          CmdSetEvent;
    PFN_vkCmdResetEvent                        CmdResetEvent;
    PFN_vkCmdWaitEvents                        CmdWaitEvents;

    // Timestamp query pool (for per-frame GPU ms HUD telemetry)
    PFN_vkCreateQueryPool                      CreateQueryPool;
    PFN_vkDestroyQueryPool                     DestroyQueryPool;
    PFN_vkCmdResetQueryPool                    CmdResetQueryPool;
    PFN_vkCmdWriteTimestamp                    CmdWriteTimestamp;
    PFN_vkGetQueryPoolResults                  GetQueryPoolResults;

    // Extension dispatch
    PFN_vkGetDescriptorSetLayoutSizeEXT            GetDescriptorSetLayoutSizeEXT;
    PFN_vkGetDescriptorSetLayoutBindingOffsetEXT   GetDescriptorSetLayoutBindingOffsetEXT;
    PFN_vkGetDescriptorEXT                         GetDescriptorEXT;
    PFN_vkCmdBindDescriptorBuffersEXT              CmdBindDescriptorBuffersEXT;
    PFN_vkCmdSetDescriptorBufferOffsetsEXT         CmdSetDescriptorBufferOffsetsEXT;
    PFN_vkCmdBindDescriptorBufferEmbeddedSamplersEXT CmdBindDescriptorBufferEmbeddedSamplersEXT;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID GetAndroidHardwareBufferPropertiesANDROID;
    PFN_vkGetMemoryFdPropertiesKHR                 GetMemoryFdPropertiesKHR;
} WlVkDispatch;

// Imports a dup of `fd` (the NPU helper's shared dma-buf, wl_fsr4_qnn_dmabuf_fd) as `size` bytes of device memory for
// `buf`, which was created with VkExternalMemoryBufferCreateInfo{DMA_BUF}. `alloc_next` is chained after the import
// (dedicated allocation, allocate flags). VK_SUCCESS with *out set, or an error with *out untouched.
VkResult wl_vk_import_dmabuf(const WlVkDispatch *vk, int fd, VkDeviceSize size, VkBuffer buf, const void *alloc_next,
                             VkDeviceMemory *out);

typedef struct WlFsr4Pipeline WlFsr4Pipeline;

// Legacy aliases kept for source clarity
enum {
    WL_FSR_ENGINE_FSR4_NPU = WL_FSR_BACKEND_FSR4_1_LITE_NPU,
    WL_FSR_ENGINE_FSR3_GPU = WL_FSR_BACKEND_FSR3_GPU,
};

typedef struct WlFsrDispatchConfig {
    int   force_bypass;      /* 1 = live OFF bypass */
    int   backend;           /* WL_FSR_BACKEND_* (including WL_FSR_BACKEND_AUTO) */
    int   npu_sync;          /* 1 = Sync (low-latency same-frame wait), 0 = Async (pipelined 1-frame) */
    float sharpness;         /* 0.0f..1.0f user RCAS sharpness (-1.0f = default 0.55f) */
    int   fps_limit;         /* 0 = uncapped, >0 = active FPS limit */
    int   has_supported_npu; /* 1 = Snapdragon 8 Elite / 8 Elite Gen 5 with bundled HTP v79/v81 pack */
    int   anti_throttle;     /* 1 = proactive anti-throttling enabled (Auto mode + capped FPS ONLY) */
    float thermal_headroom;  /* Android PowerManager.getThermalHeadroom(10); < 0 if unavailable/NaN */
    float batt_temp_c;       /* Battery temperature in C (fallback if thermal_headroom < 0); <= 0 if unknown */
} WlFsrDispatchConfig;

typedef struct WlFsrDispatchResult {
    int         rc;              /* 2 = active upscaler, 1 = fallback blit, 0 = invalid */
    int         npu_used;        /* 1 if Hexagon HTP NPU executed this path */
    int         fallback_used;   /* 1 if automatic fallback to FSR 3.1 / Lite GPU engaged */
    int         preset;          /* 0 = perf, 1 = ultraperf */
    uint32_t    htp_us;          /* Hexagon HTP execution time (us) */
    uint32_t    gpu_us;          /* Vulkan GPU compute execution time (us) */
    uint64_t    dispatches;      /* total upscaler dispatches */
    const char *backend_tag;     /* Exact HUD string: "FSR3.1-GPU", "FSR4.1-Lite-GPU", etc. */
    const char *reason;          /* Diagnostic reason string */
} WlFsrDispatchResult;

WlFsr4Pipeline *wl_fsr4_pipe_create(const WlVkDispatch *vk);
void            wl_fsr4_pipe_destroy(WlFsr4Pipeline *p);
uint64_t        wl_fsr4_pipe_caps(const WlFsr4Pipeline *p);
void            wl_fsr4_pipe_diag(const WlFsr4Pipeline *p, const char **out_ahb, const char **out_npu_state);
void            wl_fsr4_pipe_release_sync_events(WlFsr4Pipeline *p);
void            wl_fsr4_pipe_record_present(WlFsr4Pipeline *p, int64_t dt_ns);
// From vkDestroyImage, before the image is destroyed and without the layer's lock held (dispatch takes it).
void            wl_fsr4_pipe_forget_image(WlFsr4Pipeline *p, VkImage img);

// Execute one upscaling dispatch inside the game's command buffer. Returns 2 = upscaled, 1 = the layer did a plain
// copy, 0 = no work (the bridge does its own copy), WL_FSR4_DISPATCH_UNSUPPORTED = no copy is allowed (input without
// TRANSFER_SRC or output without TRANSFER_DST): no work, and the bridge must not copy either
// (WLFSR4_ACK_UNSUPPORTED_BIT).
#define WL_FSR4_DISPATCH_UNSUPPORTED (-1)
int wl_fsr4_pipe_dispatch(WlFsr4Pipeline *p, VkCommandBuffer cb,
                          const WlFsr4FrameDesc *frame,
                          const WlFsrDispatchConfig *cfg,
                          WlFsrDispatchResult *out_res);

// Helper to resolve tracked image info from the layer's image table
int wl_fsr4_lookup_image_info(VkDevice dev, VkImage img,
                              VkFormat *out_fmt, uint32_t *out_w, uint32_t *out_h,
                              VkImageUsageFlags *out_usage);

#ifdef __cplusplus
}
#endif
