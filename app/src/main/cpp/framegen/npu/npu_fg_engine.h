#pragma once
#include <vulkan/vulkan.h>

struct VkTable;

namespace npufg {

void configure(const char *data_dir, const char *graph_path, const char *arch, bool system_runtime);
bool start(const VkTable *table, VkDevice dev, VkPhysicalDevice pd, VkQueue queue, uint32_t qfam);
void stop();
void deviceLost();
bool capsOk();
const char *capsReason();
bool formatOk(VkFormat fmt);
bool unavailable();
bool configure(uint32_t multiplier, uint32_t target_fps, float refresh_hz);
bool prepare(uint32_t w, uint32_t h, VkFormat fmt);
uint32_t plan(uint32_t capacity);
int process(VkCommandBuffer cmd, VkImage source, VkImageView source_view, uint32_t w, uint32_t h,
            VkFormat fmt, uint64_t sequence, uint32_t gens);
int generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
             uint32_t w, uint32_t h);
void telemetry(float *accepted, float *source_rate, float *thermal);
void timingAborted();

}  // namespace npufg
