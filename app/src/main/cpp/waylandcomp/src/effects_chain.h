#ifndef EFFECTS_CHAIN_H
#define EFFECTS_CHAIN_H
#define VK_USE_PLATFORM_ANDROID_KHR
#include <vulkan/vulkan.h>

void vkp_effects_bind_device(VkDevice dev, VkPhysicalDevice pd,
                             const VkPhysicalDeviceMemoryProperties *memprops);

int vkp_effects_sync(void);

int vkp_effects_active(void);

int vkp_effects_upscaling(void);
int vkp_effects_sharpening(void);
int vkp_effects_postprocessing(void);
/* Linear scaling and no effect. With the ZeroFG pacer on, frame generation still goes through the compositor pass
 * (a plain copy at the game's size, the display scales the layer), so the pacer times every frame. */
int vkp_effects_linear_pass(void);

VkFilter vkp_effects_blit_filter(void);

VkImage vkp_effects_run(VkCommandBuffer cmd, VkImage scene, int scene_w, int scene_h,
                        int out_w, int out_h, int *res_w, int *res_h);
/* Spatial upscaler placement relative to frame generation. */
#define VKP_FX_FG_ORDER_AUTO   0
#define VKP_FX_FG_ORDER_BEFORE 1
#define VKP_FX_FG_ORDER_AFTER  2

/* 1 with a filter cheap enough to run on every picture shown (Snapdragon GSR). */
int vkp_effects_light_upscaler(void);
int vkp_effects_framegen_order(void);
int vkp_effects_prepare_generated(int in_w, int in_h, int out_w, int out_h);
void vkp_effects_release_generated_sources(void);
VkImage vkp_effects_run_before_generated(VkCommandBuffer cmd, VkImage scene, int w, int h,
                                         int *res_w, int *res_h);
/* The slot of a queued frame's own picture. */
#define VKP_FX_QUEUED_SLOT (VKP_FG_MAX_GENERATIONS + 1)
VkImage vkp_effects_run_generated(VkCommandBuffer cmd, VkImage scene, int scene_w, int scene_h,
                                  int out_w, int out_h, int slot, int *res_w, int *res_h);

/* At the start of a frame, before anything of it is recorded. */
void vkp_effects_begin_frame(void);

void vkp_effects_destroy(void);

void vkp_effects_forget_image(VkImage img);
VkImageView vkp_effects_framegen_image_view(VkImage img, int w, int h, VkFormat fmt);

void vkp_effects_set_formats(VkFormat scene_fmt, VkFormat target_fmt, int scene_is_pq);

void vkp_effects_set_scaling(int mode);
void vkp_effects_set_upscale_sharpness(int pct);
void vkp_effects_set_framegen_order(int order);
void vkp_effects_set_cas(int enabled, int pct);
void vkp_effects_set_hdr(int enabled);
void vkp_effects_set_deband(int enabled, int pct);
void vkp_effects_set_screen(float brightness, float contrast, float gamma, float saturation,
                            int aa_mode, int toon, int crt, int crt_curvature, int ntsc);
void vkp_effects_set_look(const char *name);

#endif
