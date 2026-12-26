#ifndef VK_PRESENT_H
#define VK_PRESENT_H
#include <stdint.h>
#include <stddef.h>
#include <android/native_window.h>
#include <android/hardware_buffer.h>
#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <vulkan/vulkan.h>

void vk_present_set_driver(const char *driver_path, const char *library_name,
                           const char *native_lib_dir);
void vk_present_set_driver_fallback(int allow);

void vk_present_set_window(ANativeWindow *window);
int vkp_apply_window_request(void);

int vkp_quest_layer_presentation(void);

enum vkp_scale_mode { VKP_MODE_OFF = 0, VKP_MODE_FIT = 1, VKP_MODE_STRETCH = 2, VKP_MODE_FILL = 3,
                      VKP_MODE_INTEGER = 4 };
enum vkp_align { VKP_ALIGN_CENTER = 0, VKP_ALIGN_TOP = 1, VKP_ALIGN_BOTTOM = 2,
                  VKP_ALIGN_PICTURE_TOP = 3, VKP_ALIGN_PICTURE_BOTTOM = 4,
                  VKP_ALIGN_PICTURE_LEFT = 5, VKP_ALIGN_PICTURE_RIGHT = 6 };
void vk_present_set_scale_mode(int mode, int alignment);
void vk_present_set_zoom(float zoom);
int vkp_zoom_pan_cursor(double ox, double oy);
int vkp_game_picture_rect(float rect[4]);
int vkp_output_to_scene(double ox, double oy, double *sx, double *sy);
int vkp_scene_to_output(double sx, double sy, double *ox, double *oy);
void vkp_output_size(int *w, int *h);

struct vkp_image;

int vkp_android_buffer_supported(void);
struct vkp_image *vkp_image_from_android_buffer(AHardwareBuffer *buffer);

#define VKP_MOD_LINEAR          0x0000000000000000ULL
#define VKP_MOD_QCOM_COMPRESSED 0x0500000000000001ULL
#define VKP_MOD_INVALID         0x00ffffffffffffffULL
const char *vkp_modifier_name(uint64_t modifier);
int vkp_dmabuf_modifiers(uint32_t drm_format, uint64_t *out, int max);

struct vkp_image *vkp_image_from_dmabuf(int fd, uint32_t drm_format, uint64_t modifier,
                                        int w, int h, uint32_t stride, uint32_t offset);
struct vkp_image *vkp_image_import_dmabuf(int fd, uint32_t drm_format, uint64_t modifier,
                                          int w, int h, uint32_t stride, uint32_t offset,
                                          int as_blit_dst);
int vkp_image_is_dmabuf(const struct vkp_image *img);
struct AHardwareBuffer;
int vkp_can_import_ahb(void);
struct vkp_image *vkp_image_import_ahb(struct AHardwareBuffer *ahb, char *info, size_t info_n);

struct vkp_image *vkp_image_create_shm(int w, int h);
struct AHardwareBuffer;
struct vkp_image *vkp_image_from_ahb(struct AHardwareBuffer *ahb);
void vkp_wait_idle(void);
void vkp_image_upload_shm(struct vkp_image *img, const void *data, int stride);

int vkp_image_width(const struct vkp_image *img);
int vkp_image_height(const struct vkp_image *img);
int vkp_image_mapped(const struct vkp_image *img);
VkImageView vkp_image_storage_view(struct vkp_image *img);
void vkp_image_forget_storage_view(struct vkp_image *img);
VkImage vkp_image_vk_handle(const struct vkp_image *img);
void vkp_image_destroy(struct vkp_image *img);

struct vkp_draw {
    struct vkp_image *img;
    float sx, sy, sw, sh;
    int dx, dy, dw, dh;
    int blend;
};

const char *vkp_gpu_name(void);

int vkp_ready(void);
int vkp_has_window(void);
int vkp_wait_window_request(int timeout_ms);
int vkp_device_lost(void);
/* Compositor thread only. Submitted reads may still be pending: retain imported
 * buffer references and withhold DMA-BUF releases until the app process exits.
 * This terminal state is distinct from genuine device loss. */
int vkp_completion_unknown(void);
/* Sends what cmd has recorded, waits for the GPU to finish it, and goes on recording into the same cmd, whose dynamic
 * state is gone. 0 = done; otherwise the frame cannot be finished. */
int vkp_submit_recorded(VkCommandBuffer cmd);
int vkp_can_split_frame(void);
/* The driver can take AHardwareBuffer memory. */
int vkp_ahb_memory(void);
int vkp_device_unusable(void);
/* Only release or replace frame generation resources after confirmed completion. */
int vkp_framegen_wait_idle(void);

int vkp_render(int scene_w, int scene_h, const struct vkp_draw *draws, int n);
/* Safe to copy via the child because no work was submitted or a rejected present completed. */
#define VKP_FIFO_DECLINED 1
int vkp_try_fifo_copy(int scene_w, int scene_h, const struct vkp_draw *draws, int n);
int vkp_child_backdrop(int scene_w, int scene_h);
void vkp_retry_backdrop(int64_t now);
int vkp_backdrop_pending(void);
int vkp_fifo_backdrop_size(int *width, int *height);
int vkp_fifo_available(void);
int vkp_render_plain(int scene_w, int scene_h);
int vkp_base_black(int scene_w, int scene_h);
/* Frees the screen swapchain while display layers alone show the scene; the next frame that needs it builds it again. */
int vkp_release_idle_swapchain(void);
/* Any thread. The display's rotation changed. */
void vkp_display_rotated(void);

struct vkp_perf {
    unsigned acquires, presents, waits;
    int64_t acquire_ns, acquire_max_ns;
    int64_t present_ns, present_max_ns;
    int64_t wait_ns, wait_max_ns;
    unsigned base_presents;
    unsigned base_kept;
    unsigned gpu_release_waits;
};
void vkp_perf_take(struct vkp_perf *out);
int vkp_can_wait_sync_fd(void);

struct droiddeck_color;
struct vkp_hdr_frame {
    const unsigned char *is_hdr;
    float peak_nits;
    int tonemap;
    const struct droiddeck_color *color;
    const struct droiddeck_color *convert;
};
int vkp_render_hdr(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                   const struct vkp_hdr_frame *hf, int *how);
int vkp_pass_begin_hdr(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                       const struct vkp_hdr_frame *hf, int *rw, int *rh);

struct vkp_blit {
    struct vkp_image *src, *dst;
    int wait_fd;  /* the destination's last use */
    int src_fd;   /* the source's last write */
};
int vkp_blit_images(const struct vkp_blit *blits, int n);
int vkp_image_readback(struct vkp_image *src, uint32_t *out, int max_px);
int vkp_update_map(int scene_w, int scene_h);
int vkp_map_draw(const struct vkp_draw *d, int out[8]);
int vkp_map_rect(int img_w, int img_h, const int dst[4], int out[8]);
int vkp_surface_rotation_degrees(void);

ANativeWindow *vkp_window(void);
void vkp_signal_first_frame(void);

int vkp_pass_begin(int scene_w, int scene_h, const struct vkp_draw *draws, int n, int *rw, int *rh);
int vkp_pass_copy_to(struct vkp_image *dst, int wait_fd);
int vkp_pass_begin_generate(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                            const struct vkp_hdr_frame *hf, int *rw, int *rh);
int vkp_pass_copy_generated(struct vkp_image *const *dsts, int n, struct vkp_image *real, int wait_fd);
void vkp_pass_abort(void);

/* vkp_pass_begin_generate returns VKP_PASS_QUEUED for a frame that was sent to the GPU on its own: nothing of it is shown
 * yet. vkp_pass_begin_queued opens the pass that shows the oldest such frame, if it can be shown (-1 otherwise), and returns
 * the number of generated images. vkp_pass_copy_generated does not wait for that pass: take_finished gives the sync fd that
 * is signalled when its pictures are finished (-1: they are), and the caller closes it. */
#define VKP_PASS_QUEUED 100
int vkp_pass_queued_upscaling(int w, int h);
int vkp_pass_begin_queued(int make_room, int *rw, int *rh);
int vkp_pass_begin_queued_direct(int make_room, struct vkp_image *const *dsts, int dst_count,
                                 int *rw, int *rh);
int vkp_pass_t2_size(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                     int *out_w, int *out_h);
int vkp_pass_begin_generate_t2(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                               struct vkp_image *linear_dst, int *rw, int *rh, VkFence *out_fence);
int vkp_pass_take_finished(void);

/* Frames sent to the GPU without a wait (framegen_bridge.h). settle waits for all of them before something they may use is
 * destroyed, and does nothing when there are none. mark is the last client picture one of them may still be reading (0:
 * none), and passed says that the GPU is through with it. */
void vkp_queue_settle(void);
uint64_t vkp_queue_mark(void);
int vkp_queue_passed(uint64_t mark);

void droiddeck_log(const char *tag, const char *fmt, ...) __attribute__((format(printf, 2, 3)));

#endif
