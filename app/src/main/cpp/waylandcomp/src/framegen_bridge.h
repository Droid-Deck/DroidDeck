#ifndef FRAMEGEN_BRIDGE_H
#define FRAMEGEN_BRIDGE_H
#include <stdint.h>
#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <vulkan/vulkan.h>

enum { VKP_FG_ENGINE_LSFG = 0, VKP_FG_ENGINE_DDFG = 1, VKP_FG_ENGINE_ZEROFG = 2 };
#define VKP_FG_MAX_GENERATIONS 3

void vkp_framegen_set_engine(int kind);
void vkp_framegen_set_armed(int armed, int multiplier, int target_fps);
void vkp_framegen_set_lsfg_cache_path(const char *path);
void vkp_framegen_set_lsfg_npu(int on, const char *dsp_dir, const char *params_dir);
/* 1 with LSFG's motion estimation on the NPU. Spatial upscaling then runs before generation. */
int vkp_framegen_lsfg_npu(void);
void vkp_framegen_set_tuning(float flow_scale, float refresh_hz);
void vkp_framegen_set_ddfg_tuning(int model, int perf_preset);
int vkp_framegen_problem(void);
const char *vkp_framegen_caps_reason(void);
void vkp_framegen_stats(float out[6]);
unsigned vkp_framegen_stats_take(void);

const void *vkp_framegen_device_features(VkInstance inst, PFN_vkGetInstanceProcAddr gipa,
                                         VkPhysicalDevice pd);
void vkp_framegen_device_ready(VkDevice dev, VkQueue queue, uint32_t qfam, int features_enabled);
void vkp_framegen_device_lost(void);

int vkp_framegen_active(void);
int vkp_framegen_extra_images(void);
/* 1 when the next run's frames are shown through the scene layer's timed group, 0 through the swapchain's FIFO. */
void vkp_framegen_set_layer_timing(int layer);
/* ZeroFG's pacer (include/zerofg/inline_pacer.h) times the layer's frames instead of the layer's own spacing. */
void vkp_framegen_set_pacer(int on);
/* 1 when the layer pass presents the real frame itself after its generated frames (the composed route): only
 * then can the pacer time the whole group. The direct route keeps the layer's own timing. */
void vkp_framegen_set_paced_route(int composed);
/* Reset pacing history when a planned real-frame pair is aborted before presentation. */
void vkp_framegen_pacer_abort(void);
/* Refresh planned for output k of the last run (k == gens: its real frame; 0: use layer timing). */
void vkp_framegen_output_planned(int k, int gens, int64_t *planned);
/* The last run's GPU work finished (the compositor's fence signalled). */
void vkp_framegen_completed(void);
/* A real frame the pacer timed for planned_ns was shown at shown_ns. */
void vkp_framegen_real_shown(int64_t planned_ns, int64_t shown_ns);
int vkp_framegen_run(VkCommandBuffer cmd, VkImage scene, VkImageView scene_view, int w, int h,
                     VkFormat fmt, VkImage gens[VKP_FG_MAX_GENERATIONS]);
void vkp_framegen_presented(int generated);
int vkp_framegen_late_real(void);
void vkp_framegen_idle(void);
int vkp_framegen_format_ok(VkFormat fmt);

/* Frames queued on the GPU. ready: the oldest one on its way can be shown; with make_room a full queue counts as well, and
 * queue_out then waits for the engine. queue_out records what is shown for it: the images generated before it, then its own
 * picture. answer_fd is readable when the engine has answered (-1: there is no engine that does). */
int vkp_framegen_queues(void);
int vkp_framegen_queue_ready(int make_room);
int vkp_framegen_queue_out(VkCommandBuffer cmd, VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h);
void vkp_framegen_queue_shown(int generated);
void vkp_framegen_queue_drop(void);
int vkp_framegen_answer_fd(void);

/* vk_present.c, for an engine while vkp_framegen_run records a frame. A frame for the display layer can leave on its own:
 * all that is recorded of it goes to the GPU, nothing of it is shown yet and nothing waits for it. The fence returned is
 * signalled when the GPU is through with it (VK_NULL_HANDLE: the GPU did not take it). It belongs to the presenter and
 * serves another frame after VKP_QUEUE_FRAMES more, so fewer than that may be on their way. */
#define VKP_QUEUE_FRAMES 6
int vkp_queue_supported(void);
int vkp_pass_can_queue(void);
VkFence vkp_pass_queue(void);

#endif
