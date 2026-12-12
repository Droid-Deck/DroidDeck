#ifndef FRAMEGEN_ZEROFG_H
#define FRAMEGEN_ZEROFG_H
#include <stdint.h>
#include <vulkan/vulkan.h>
#ifdef __cplusplus
extern "C" {
#endif
void zfg_device_ready(PFN_vkGetInstanceProcAddr gipa, VkInstance instance,
                      VkPhysicalDevice physical_device, VkDevice device,
                      uint32_t api_version, int synchronization2_enabled,
                      int extended_storage_formats_enabled);
void zfg_device_lost(void);
int zfg_caps_ok(void);
const char *zfg_caps_reason(void);
int zfg_start(void);
void zfg_stop(void);
int zfg_unavailable(void);
/* The backend the live engine runs on: "Auto", "Compat" after a fallback, or "none". */
const char *zfg_backend_name(void);
int zfg_format_ok(VkFormat format);
int zfg_prepare(uint32_t width, uint32_t height, VkFormat format);
void zfg_configure(uint32_t multiplier, float refresh_hz);
void zfg_set_layer_timing(int layer);
void zfg_set_phases(const float *phases, uint32_t count);
float zfg_phase(uint32_t index, uint32_t count);
uint32_t zfg_plan(uint32_t capacity, uint64_t sequence);
void zfg_telemetry(float *generated, float *source_rate);
void zfg_process(VkCommandBuffer command_buffer, VkImage source, VkImageView source_view,
                 uint32_t width, uint32_t height, VkFormat format,
                 uint64_t sequence, uint32_t generations);
void zfg_generate(VkCommandBuffer command_buffer, uint32_t index, uint32_t count,
                  VkImage output, VkImageView output_view,
                  uint32_t width, uint32_t height);
void zfg_forget_targets(void);
void zfg_commit_history_update(void);
void zfg_discard_history_update(void);
#ifdef __cplusplus
}
#endif
#endif
