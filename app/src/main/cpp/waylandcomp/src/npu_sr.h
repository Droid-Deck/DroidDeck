#ifndef NPU_SR_H
#define NPU_SR_H
#define VK_USE_PLATFORM_ANDROID_KHR
#include <vulkan/vulkan.h>

/* The NPU upscaler (scaling mode 9): QuickSRNet doubles an 8-bit RGBA picture on the Hexagon NPU, in memory the GPU
 * shares. Compositor thread only, but for npu_sr_set_dir, npu_sr_picked and npu_sr_in_use. */

/* The folder with the QNN files (adsp/) and the prepared graphs, as fsr4_qnn.h takes it. NULL or empty: no NPU here. */
void npu_sr_set_dir(const char *dir);
/* The filter was chosen in place of another one: an NPU that was too slow before gets another chance. */
void npu_sr_picked(void);

struct npu_sr_frame {
    VkBuffer buf;
    VkDeviceSize in, in_bytes, out, out_bytes; /* tightly packed rows */
};

/* 1 when a w x h picture can be doubled now. Otherwise 0, and its graph is prepared on another thread once the size
 * has settled, unless the NPU cannot run it. */
int npu_sr_ready(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp, int w, int h, struct npu_sr_frame *frame);
/* Runs the graph on the input the GPU has finished writing. 0: it failed, or has not answered in time. */
int npu_sr_execute(void);
/* Frees the Vulkan side. The graph itself goes a while after its last use, or after npu_sr_unused. */
void npu_sr_release(VkDevice dev);
/* Another filter is chosen: the graph goes as soon as the NPU is done with it, and what it held of the NPU is free. */
void npu_sr_unused(void);
/* The filter has a graph or is preparing one, so another NPU user has to leave it half of the VTCM. */
int npu_sr_in_use(void);
/* 0 while frame generation has, or is still closing, an engine without a limit on its VTCM (lsfg_npu_host.cpp). */
int lsfg_npu_leaves_room(void);

#endif
