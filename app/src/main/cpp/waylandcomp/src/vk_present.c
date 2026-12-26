#define _POSIX_C_SOURCE 200809L
#include "vk_present.h"
#include "vsync_idle.h"
#include "vk_loader.h"
#include "vk_external_image_sync.h"
#include "vk_linear_dmabuf.h"
#include "sc_layer.h"
#include "effects_chain.h"
#include "cardboard.h"
#include "framegen_bridge.h"
#include "framegen_zerofg.h"
#include "hdr_compose.h"
#include "blend_pass.h"
#include "gpu_busy.h"
#include "droiddeck_color.h"
#include "quest_device.h"
#include <stdio.h>
#include <stdlib.h>
#include <math.h>
#include <string.h>
#include <sys/system_properties.h>
#include <unistd.h>
#include <errno.h>
#include <stdatomic.h>
#include <poll.h>
#include <linux/sync_file.h>
#include <sys/ioctl.h>
#include <time.h>
#include <pthread.h>
#include <stdarg.h>
#include <android/log.h>
#include <android/hardware_buffer.h>

#define TAG "DroidDeckWayland"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) droiddeck_log("error", __VA_ARGS__)
#define MOD_INVALID VKP_MOD_INVALID

enum vkp_image_source {
    VKP_IMAGE_SOURCE_NONE = 0,
    VKP_IMAGE_SOURCE_DMABUF,
    VKP_IMAGE_SOURCE_AHB_WLEGL,
    VKP_IMAGE_SOURCE_AHB_SOURCE,
    VKP_IMAGE_SOURCE_AHB_TARGET,
    VKP_IMAGE_SOURCE_SHM
};

struct vkp_image {
    VkImage image;
    VkDeviceMemory mem;
    int w, h;
    int dmabuf;
    int blit_dst;
    int storage_ok;
    void *map;
    VkDeviceSize offset, row_pitch;
    int in_general;
    struct vkp_image *next_moved;    /* in g_moved */
    VkFormat fmt;
    int sampled;
    AHardwareBuffer *android_buffer;
    int staged;
    VkBuffer linear_buf;
    VkDeviceMemory linear_mem;
    VkBufferImageCopy linear_copy;
    enum vkp_image_source source_type;
    int source_fd;
    uint32_t source_drm_format, source_stride, source_offset;
    uint64_t source_modifier;
    uint8_t *recovery_pixels;
    struct vkp_image *next;
};

static struct vkp_image *g_client_images;
static struct vkp_image *g_rb;
static int g_recovery_attempted;

#define VKP_STORAGE_VIEWS_MAX 32
static struct {
    struct vkp_image *owner;
    VkImage image;
    VkImageView view;
} g_storage_views[VKP_STORAGE_VIEWS_MAX];

static void forget_storage_view(struct vkp_image *img);
static void clear_storage_views(void);

static void image_register(struct vkp_image *img) {
    if (!img) return;
    img->next = g_client_images;
    g_client_images = img;
}

static void image_unregister(struct vkp_image *img) {
    if (img) forget_storage_view(img);
    struct vkp_image **p = &g_client_images;
    while (*p && *p != img) p = &(*p)->next;
    if (*p) *p = img->next;
    if (img) img->next = NULL;
}

static void image_track_dmabuf(struct vkp_image *img, int fd, uint32_t drm_format,
                               uint64_t modifier, uint32_t stride, uint32_t offset) {
    img->source_fd = dup(fd);
    img->source_type = img->source_fd >= 0 ? VKP_IMAGE_SOURCE_DMABUF : VKP_IMAGE_SOURCE_NONE;
    img->source_drm_format = drm_format;
    img->source_modifier = modifier;
    img->source_stride = stride;
    img->source_offset = offset;
    image_register(img);
    if (img->source_type == VKP_IMAGE_SOURCE_NONE)
        droiddeck_log("gpu", "device recovery unavailable for one DMA-BUF: source FD could not be retained");
}

static void image_track_ahb(struct vkp_image *img, AHardwareBuffer *buffer,
                            enum vkp_image_source source_type) {
    AHardwareBuffer_acquire(buffer);
    img->android_buffer = buffer;
    img->source_type = source_type;
    image_register(img);
}

static void destroy_image_objects(struct vkp_image *img);

static ANativeWindow *g_window;
static int g_ahb_import;
static int g_drm_modifiers;
static char *g_driver_path, *g_library_name, *g_native_lib_dir;
static int g_allow_driver_fallback;
static int g_dev_state;
static int dev_init(void);
static void device_lost(const char *where);
static const char *vk_result_name(VkResult r);

/* Why the compositor cannot present ("" while it can). Logged as a DD_PRESENT_FAULT line, read
 * back over JNI, and shown on the session-ended screen instead of a silent black one. */
static char g_fault[256];
static char g_swap_reason[160];
static pthread_mutex_t g_fault_lock = PTHREAD_MUTEX_INITIALIZER;
static void set_fault(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void set_fault(const char *fmt, ...) {
    char msg[sizeof(g_fault)];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    pthread_mutex_lock(&g_fault_lock);
    int same = !strcmp(msg, g_fault);
    if (!same) snprintf(g_fault, sizeof(g_fault), "%s", msg);
    pthread_mutex_unlock(&g_fault_lock);
    if (!same) droiddeck_log("present", "DD_PRESENT_FAULT: %s", msg);
}
static void clear_fault(void) {
    pthread_mutex_lock(&g_fault_lock);
    int had = g_fault[0] != 0;
    g_fault[0] = 0;
    pthread_mutex_unlock(&g_fault_lock);
    if (had) droiddeck_log("present", "presentation recovered: fault cleared");
}
const char *vkp_fault(void) {
    static __thread char copy[sizeof(g_fault)];
    pthread_mutex_lock(&g_fault_lock);
    snprintf(copy, sizeof(copy), "%s", g_fault);
    pthread_mutex_unlock(&g_fault_lock);
    if (!copy[0] && g_dev_state == -3)
        snprintf(copy, sizeof(copy), "the GPU did not confirm the compositor's work finished; presenting stopped");
    return copy;
}

/* The driver that answered for the display, as the driver itself reports it. */
static char g_display_driver[320];
const char *vkp_display_driver(void) { return g_display_driver; }
static VkInstance g_inst;
static VkPhysicalDevice g_pd;
static VkDevice g_dev;
static VkQueue g_queue;
static PFN_vkGetAndroidHardwareBufferPropertiesANDROID g_ahb_properties;
static uint32_t g_qfam;
static VkCommandPool g_pool;
#define MAX_PRESENTS (1 + VKP_FG_MAX_GENERATIONS)
static VkCommandBuffer g_cmds[MAX_PRESENTS];
static VkSemaphore g_acqs[MAX_PRESENTS];
static VkSemaphore *g_rnds;
static uint32_t g_rnd_count;
static VkFence g_fence, g_split_fence;
static int g_swap_extra;
#define SCENE_FMT VK_FORMAT_R8G8B8A8_UNORM
static VkPhysicalDeviceMemoryProperties g_memprops;

static VkSurfaceKHR g_surface;
static VkSwapchainKHR g_swapchain;
static VkSurfaceTransformFlagBitsKHR g_surface_transform;
static int g_surface_transform_known;
static VkImage *g_images;
static uint32_t g_nimg;
static VkExtent2D g_extent;

static int g_first_frame_done;

static int g_base_black;
static int g_fifo_backdrop;
static int g_fifo_fault;
static int g_swap_released, g_released_w, g_released_h;
static atomic_int g_display_rotated;
static int64_t g_backdrop_retry_ns, g_backdrop_wait_ns;
static int g_backdrop_wait_w, g_backdrop_wait_h;

int vkp_quest_layer_presentation(void) {
    static int enabled = -1;
    if (enabled < 0) {
        char model[PROP_VALUE_MAX] = {0}, device[PROP_VALUE_MAX] = {0}, maker[PROP_VALUE_MAX] = {0};
        __system_property_get("ro.product.model", model);
        __system_property_get("ro.product.device", device);
        __system_property_get("ro.product.manufacturer", maker);
        enabled = quest_device_matches(model, device, maker);
        if (enabled) droiddeck_log("gpu", "Quest presentation: display layers for Steam and desktop, CPU-initialized black backdrop; independent of HDR");
    }
    return enabled;
}
static VkExtent2D g_caps_extent;
static int64_t g_surface_checked_ns;

#define BLACK_DIM 16
static VkImage g_black_img;
static VkDeviceMemory g_black_mem;
static int g_black_state;

static PFN_vkImportSemaphoreFdKHR g_import_sem_fd;
static VkSemaphore g_wait_sem;

/* Frames sent to the GPU without a wait (framegen_bridge.h). What one of them uses changes places with the presenter's own
 * when it is sent, so that g_cmds[0] and g_wait_sem are always ones the GPU is through with. */
#define FLIGHTS VKP_QUEUE_FRAMES
static PFN_vkGetSemaphoreFdKHR g_export_sem_fd;
static struct {
    VkCommandBuffer in, out;
    VkFence in_done, out_done;
    VkSemaphore wait, finished;
} g_flight[FLIGHTS];
static int g_flights_state;
static int g_unsettled;
static uint64_t g_flights_in, g_flights_out;
/* Queued frames of the size w x h are upscaled to ow x oh when they are shown. */
static struct queued_upscale { int w, h, ow, oh; } g_queued_upscale;

#define VKP_VENDOR_QUALCOMM 0x5143
static uint32_t g_vendor_id;

static struct vkp_perf g_perf;
static int64_t perf_now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}
static void perf_add(int64_t *sum, int64_t *max, unsigned *count, int64_t d) {
    if (d < 0) d = 0;
    *sum += d;
    if (d > *max) *max = d;
    (*count)++;
}
static void quarantine_pending_work(VkResult result, const char *where) {
    if (g_dev_state != 1) return;
    g_dev_state = -3;
    g_base_black = 0;
    LOGE("GPU completion unconfirmed (%d in %s): presenting stopped; pending resources retained; "
         "restart DroidDeck", (int)result, where);
}

static VkResult timed_wait(VkFence fence, uint64_t timeout) {
    if (g_dev_state != 1)
        return g_dev_state == -2 ? VK_ERROR_DEVICE_LOST : VK_ERROR_UNKNOWN;
    int64_t t0 = perf_now();
    VkResult r = g_vk.WaitForFences(g_dev, 1, &fence, VK_TRUE, timeout);
    if (r == VK_TIMEOUT) {
        droiddeck_log("gpu", "GPU fence delayed: retaining frame resources until completion");
        /* A scheduling delay does not invalidate the device. Keep this submission's
         * resources and call stack alive, as the main render path already does. */
        do {
            r = g_vk.WaitForFences(g_dev, 1, &fence, VK_TRUE, UINT64_MAX);
        } while (r == VK_TIMEOUT);
        if (r == VK_SUCCESS)
            droiddeck_log("gpu", "GPU fence completed: continuing presentation");
    }
    perf_add(&g_perf.wait_ns, &g_perf.wait_max_ns, &g_perf.waits, perf_now() - t0);
    if (r != VK_SUCCESS && r != VK_ERROR_DEVICE_LOST)
        quarantine_pending_work(r, "fence wait");
    return r;
}

static struct { VkImage img; VkDeviceMemory mem; int w, h; } g_scene;

struct vkp_img_slot { VkImage img; VkDeviceMemory mem; int w, h; VkFormat fmt; };
static struct vkp_img_slot g_mixed, g_hdrscene, g_fgscene;
#define HDR_FMT VK_FORMAT_A2B10G10R10_UNORM_PACK32
#define FG_HDR_FMT VK_FORMAT_R16G16B16A16_SFLOAT





static int g_colorspace_ext;
static int g_swap_hdr_want;
static int g_swap_is_hdr;
static int g_swap_hdr_unavailable;
static VkFormat g_swap_fmt;


static PFN_vkSetHdrMetadataEXT g_set_hdr_metadata;
static uint32_t g_swap_md_identity;
static int g_surface_formats_said;
static const char *vk_result_name(VkResult r);

static pthread_mutex_t g_req_lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_req_window;
static int g_req_pending;
static int g_req_detached;
static uint64_t g_req_generation, g_req_applied;
static pthread_cond_t g_req_condition = PTHREAD_COND_INITIALIZER;


static volatile int g_mode = VKP_MODE_STRETCH, g_align = VKP_ALIGN_CENTER;
static volatile float g_zoom = 1.0f;

static struct {
    int scene_w, scene_h, out_w, out_h, mode, align;
    float kx, ky, off_x, off_y;
    float base_kx, base_ky, base_off_x, base_off_y, zoom;
    int rx, ry, rw, rh;
    int valid;
} g_map;
static pthread_mutex_t g_map_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_game_picture_lock = PTHREAD_MUTEX_INITIALIZER;
static float g_game_picture_rect[4];
static int g_game_picture_placed;

static int64_t g_swap_retry_at_ns;
static int g_swap_fail_logged;

extern void droiddeck_on_first_frame(void);

static char g_gpu_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE];
const char *vkp_gpu_name(void) { return g_gpu_name; }

static VkFormat drm_to_vk(uint32_t drm) {
    switch (drm) {
    case 0x34324241:
    case 0x34324258:
        return VK_FORMAT_R8G8B8A8_UNORM;
    case 0x30334241:
    case 0x30334258:
        return VK_FORMAT_A2B10G10R10_UNORM_PACK32;
    case 0x30335241:
    case 0x30335258:
        return VK_FORMAT_A2R10G10B10_UNORM_PACK32;
    case 0x48344241:
    case 0x48344258:
        return VK_FORMAT_R16G16B16A16_SFLOAT;
    default:
        return VK_FORMAT_B8G8R8A8_UNORM;
    }
}

void vk_present_set_driver(const char *driver_path, const char *library_name,
                           const char *native_lib_dir) {
    free(g_driver_path); free(g_library_name); free(g_native_lib_dir);
    g_driver_path = driver_path ? strdup(driver_path) : NULL;
    g_library_name = library_name ? strdup(library_name) : NULL;
    g_native_lib_dir = native_lib_dir ? strdup(native_lib_dir) : NULL;
}

void vk_present_set_driver_fallback(int allow) { g_allow_driver_fallback = allow; }

static void reset_sync(void) {
    VkSemaphoreCreateInfo semci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (int k = 0; k < MAX_PRESENTS; k++) {
        if (g_acqs[k]) g_vk.DestroySemaphore(g_dev, g_acqs[k], NULL);
        g_acqs[k] = VK_NULL_HANDLE;
        if (g_vk.CreateSemaphore(g_dev, &semci, NULL, &g_acqs[k]) != VK_SUCCESS) {
            g_acqs[k] = VK_NULL_HANDLE;
            droiddeck_log("error", "present: failed to recreate acquire semaphore %d", k);
        }
    }
}

static void destroy_present_semaphores(void) {
    if (g_dev && g_vk.DestroySemaphore && g_rnds) {
        for (uint32_t i = 0; i < g_rnd_count; i++)
            if (g_rnds[i]) g_vk.DestroySemaphore(g_dev, g_rnds[i], NULL);
    }
    free(g_rnds);
    g_rnds = NULL;
    g_rnd_count = 0;
}

static int create_present_semaphores(void) {
    if (!g_nimg) return -1;
    VkSemaphore *sems = calloc(g_nimg, sizeof(*sems));
    if (!sems) return -1;
    VkSemaphoreCreateInfo semci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (uint32_t i = 0; i < g_nimg; i++) {
        VkResult r = g_vk.CreateSemaphore(g_dev, &semci, NULL, &sems[i]);
        if (r != VK_SUCCESS) {
            droiddeck_log("error", "present: failed to create image semaphore %u (%s)",
                          i, vk_result_name(r));
            for (uint32_t j = 0; j < i; j++)
                if (sems[j]) g_vk.DestroySemaphore(g_dev, sems[j], NULL);
            free(sems);
            return -1;
        }
    }
    destroy_present_semaphores();
    g_rnds = sems;
    g_rnd_count = g_nimg;
    return 0;
}

static void destroy_swapchain(void) {
    g_base_black = 0;
    g_swap_released = 0;
    if (g_dev_state != 1) return;
    VkResult idle = g_vk.DeviceWaitIdle(g_dev);
    if (idle != VK_SUCCESS) {
        if (idle == VK_ERROR_DEVICE_LOST) device_lost("swapchain idle");
        else quarantine_pending_work(idle, "swapchain idle");
        return;
    }
    for (uint32_t i = 0; i < g_nimg; i++) blendp_forget_image(g_images[i]);
    if (g_swapchain) g_vk.DestroySwapchainKHR(g_dev, g_swapchain, NULL);
    g_swapchain = VK_NULL_HANDLE;
    destroy_present_semaphores();
    g_fifo_fault = 0;
    reset_sync();
    g_swap_md_identity = 0;
    if (g_surface) g_vk.DestroySurfaceKHR(g_inst, g_surface, NULL);
    g_surface = VK_NULL_HANDLE;
    free(g_images);
    g_images = NULL;
    g_nimg = 0;
}

void vk_present_set_window(ANativeWindow *window) {
    ANativeWindow *superseded = NULL;
    pthread_mutex_lock(&g_req_lock);
    if (g_req_pending && g_req_window && g_req_window != window) superseded = g_req_window;
    g_req_window = window;
    g_req_pending = 1;
    g_req_generation++;
    if (!window) g_req_detached = 1;
    pthread_mutex_unlock(&g_req_lock);
    if (superseded) ANativeWindow_release(superseded);
    droiddeck_vsync_wake();
}

static void window_request_applied(uint64_t generation) {
    pthread_mutex_lock(&g_req_lock);
    g_req_applied = generation;
    pthread_cond_broadcast(&g_req_condition);
    pthread_mutex_unlock(&g_req_lock);
}

int vkp_wait_window_request(int timeout_ms) {
    if (timeout_ms <= 0 || timeout_ms > 10000) return 0;
    struct timespec deadline;
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_sec += timeout_ms / 1000;
    deadline.tv_nsec += (timeout_ms % 1000) * 1000000L;
    if (deadline.tv_nsec >= 1000000000L) { deadline.tv_sec++; deadline.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&g_req_lock);
    const uint64_t generation = g_req_generation;
    int error = 0;
    while (g_req_applied < generation && error == 0)
        error = pthread_cond_timedwait(&g_req_condition, &g_req_lock, &deadline);
    int applied = g_req_applied >= generation;
    pthread_mutex_unlock(&g_req_lock);
    return applied;
}

int vkp_apply_window_request(void) {
    ANativeWindow *w;
    pthread_mutex_lock(&g_req_lock);
    if (!g_req_pending) { pthread_mutex_unlock(&g_req_lock); return 0; }
    w = g_req_window;
    const int detached = g_req_detached;
    const uint64_t generation = g_req_generation;
    g_req_window = NULL;
    g_req_pending = 0;
    g_req_detached = 0;
    pthread_mutex_unlock(&g_req_lock);
    if (w == g_window) {
        if (w) ANativeWindow_release(w);
        if (!w || !detached) { window_request_applied(generation); return 0; }
        sc_layer_window_gone();
        g_fifo_backdrop = 0;
        destroy_swapchain();
        window_request_applied(generation);
        droiddeck_log("gpu", "screen surface rebound: rebuilding the swapchain at its new size");
        return 1;
    }
    sc_layer_window_gone();
    destroy_swapchain();
    g_swap_hdr_unavailable = 0;
    if (g_window) ANativeWindow_release(g_window);
    g_window = w;
    g_fifo_backdrop = 0;
    g_swap_retry_at_ns = 0;
    g_swap_fail_logged = 0;
    window_request_applied(generation);
    droiddeck_log("gpu", w ? "screen surface attached" : "screen surface gone: presenting paused");
    return 1;
}

int vkp_has_window(void) {
    int r;
    pthread_mutex_lock(&g_req_lock);
    r = g_req_pending ? g_req_window != NULL : g_window != NULL;
    pthread_mutex_unlock(&g_req_lock);
    return r;
}

int vkp_device_lost(void) { return g_dev_state == -2; }
int vkp_completion_unknown(void) { return g_dev_state == -3; }
int vkp_device_unusable(void) {
    int state = __atomic_load_n(&g_dev_state, __ATOMIC_RELAXED);
    return state == -1 || state == -3 || (state == -2 && __atomic_load_n(&g_recovery_attempted, __ATOMIC_RELAXED));
}

void vk_present_set_scale_mode(int mode, int alignment) {
    if (mode < VKP_MODE_OFF || mode > VKP_MODE_INTEGER) mode = VKP_MODE_FIT;
    if (alignment < VKP_ALIGN_CENTER || alignment > VKP_ALIGN_PICTURE_RIGHT) alignment = VKP_ALIGN_CENTER;
    pthread_mutex_lock(&g_map_lock);
    g_mode = mode;
    g_align = alignment;
    pthread_mutex_unlock(&g_map_lock);
}

void vk_present_set_zoom(float zoom) {
    if (!(zoom >= 1.0f)) zoom = 1.0f;
    if (zoom > 3.0f) zoom = 3.0f;
    zoom = 1.0f + roundf((zoom - 1.0f) * 4.0f) * 0.25f;
    pthread_mutex_lock(&g_map_lock);
    if (g_zoom != zoom) {
        g_zoom = zoom;
    }
    pthread_mutex_unlock(&g_map_lock);
}

static const char *mode_name(int m) {
    switch (m) {
    case VKP_MODE_OFF: return "off (letterbox)";
    case VKP_MODE_FIT: return "fit";
    case VKP_MODE_STRETCH: return "stretch";
    case VKP_MODE_FILL: return "fill";
    case VKP_MODE_INTEGER: return "integer";
    default: return "?";
    }
}
static const char *align_name(int a) {
    switch (a) {
    case VKP_ALIGN_TOP: return "top";
    case VKP_ALIGN_BOTTOM: return "bottom";
    case VKP_ALIGN_PICTURE_TOP: return "picture top";
    case VKP_ALIGN_PICTURE_BOTTOM: return "picture bottom";
    case VKP_ALIGN_PICTURE_LEFT: return "picture left";
    case VKP_ALIGN_PICTURE_RIGHT: return "picture right";
    default: return "center";
    }
}

static void update_map(int scene_w, int scene_h) {
    pthread_mutex_lock(&g_map_lock);
    int mode = g_mode, align = g_align;
    float zoom = g_zoom;
    int W = (int)g_extent.width, H = (int)g_extent.height;
    if (g_map.valid && g_map.scene_w == scene_w && g_map.scene_h == scene_h && g_map.out_w == W &&
        g_map.out_h == H && g_map.mode == mode && g_map.align == align && g_map.zoom == zoom) {
        pthread_mutex_unlock(&g_map_lock);
        return;
    }
    g_map.valid = 0;
    g_map.scene_w = scene_w; g_map.scene_h = scene_h; g_map.out_w = W; g_map.out_h = H;
    g_map.mode = mode; g_map.align = align; g_map.zoom = zoom;

    int half = H / 2;
    switch (align) {
    case VKP_ALIGN_TOP:    g_map.rx = 0; g_map.ry = 0;    g_map.rw = W; g_map.rh = half; break;
    case VKP_ALIGN_BOTTOM: g_map.rx = 0; g_map.ry = half; g_map.rw = W; g_map.rh = H - half; break;
    default:               g_map.rx = 0; g_map.ry = 0;    g_map.rw = W; g_map.rh = H; break;
    }
    float sx = (float)g_map.rw / scene_w, sy = (float)g_map.rh / scene_h;
    if (mode == VKP_MODE_STRETCH) {
        g_map.kx = sx; g_map.ky = sy;
        g_map.off_x = (float)g_map.rx; g_map.off_y = (float)g_map.ry;
    } else {
        float aspect;
        if (mode == VKP_MODE_FILL) aspect = sx > sy ? sx : sy;
        else if (mode == VKP_MODE_INTEGER) {
            float m = sx < sy ? sx : sy;
            float nearest = roundf(m);
            if (nearest >= 1.0f && nearest > m &&
                nearest - m < 0.15f) {
                aspect = nearest;
            } else {
                aspect = m >= 1.0f ? (float)(int)m : m;
            }
        } else aspect = sx < sy ? sx : sy;
        g_map.kx = g_map.ky = aspect;
        g_map.off_x = (float)(g_map.rx + (int)((g_map.rw - scene_w * aspect) * 0.5f));
        g_map.off_y = (float)(g_map.ry + (int)((g_map.rh - scene_h * aspect) * 0.5f));
    }
    if (align == VKP_ALIGN_PICTURE_TOP) g_map.off_y = 0;
    else if (align == VKP_ALIGN_PICTURE_BOTTOM) g_map.off_y = H - scene_h * g_map.ky;
    else if (align == VKP_ALIGN_PICTURE_LEFT) g_map.off_x = 0;
    else if (align == VKP_ALIGN_PICTURE_RIGHT) g_map.off_x = W - scene_w * g_map.kx;

    g_map.base_kx = g_map.kx;
    g_map.base_ky = g_map.ky;
    g_map.base_off_x = g_map.off_x;
    g_map.base_off_y = g_map.off_y;

    if (!(g_map.base_kx > 0.0f) || !(g_map.base_ky > 0.0f) ||
        !isfinite(g_map.base_kx) || !isfinite(g_map.base_ky) ||
        !isfinite(g_map.base_off_x) || !isfinite(g_map.base_off_y)) {
        pthread_mutex_lock(&g_game_picture_lock);
        g_game_picture_placed = 0;
        pthread_mutex_unlock(&g_game_picture_lock);
        pthread_mutex_unlock(&g_map_lock);
        return;
    }

    if (zoom > 1.0f) {
        float cx = (float)g_map.rx + (float)g_map.rw * 0.5f;
        float cy = (float)g_map.ry + (float)g_map.rh * 0.5f;
        float image_w, image_h;

        g_map.kx = g_map.base_kx * zoom;
        g_map.ky = g_map.base_ky * zoom;
        image_w = scene_w * g_map.kx;
        image_h = scene_h * g_map.ky;

        g_map.off_x = cx + (g_map.base_off_x - cx) * zoom;
        g_map.off_y = cy + (g_map.base_off_y - cy) * zoom;

        if (image_w >= g_map.rw) {
            float min_x = (float)g_map.rx + g_map.rw - image_w;
            if (g_map.off_x < min_x) g_map.off_x = min_x;
            if (g_map.off_x > g_map.rx) g_map.off_x = (float)g_map.rx;
        } else if (align == VKP_ALIGN_PICTURE_LEFT) {
            g_map.off_x = 0;
        } else if (align == VKP_ALIGN_PICTURE_RIGHT) {
            g_map.off_x = W - image_w;
        } else {
            g_map.off_x = (float)g_map.rx + (g_map.rw - image_w) * 0.5f;
        }

        if (image_h >= g_map.rh) {
            float min_y = (float)g_map.ry + g_map.rh - image_h;
            if (g_map.off_y < min_y) g_map.off_y = min_y;
            if (g_map.off_y > g_map.ry) g_map.off_y = (float)g_map.ry;
        } else if (align == VKP_ALIGN_PICTURE_TOP) {
            g_map.off_y = 0;
        } else if (align == VKP_ALIGN_PICTURE_BOTTOM) {
            g_map.off_y = H - image_h;
        } else {
            g_map.off_y = (float)g_map.ry + (g_map.rh - image_h) * 0.5f;
        }
    }

    if (zoom > 1.0f &&
        (!(g_map.kx > 0.0f) || !(g_map.ky > 0.0f) ||
         !isfinite(g_map.kx) || !isfinite(g_map.ky) ||
         !isfinite(g_map.off_x) || !isfinite(g_map.off_y))) {
        if (g_map.base_kx > 0.0f && g_map.base_ky > 0.0f &&
            isfinite(g_map.base_kx) && isfinite(g_map.base_ky) &&
            isfinite(g_map.base_off_x) && isfinite(g_map.base_off_y)) {
            g_map.kx = g_map.base_kx;
            g_map.ky = g_map.base_ky;
            g_map.off_x = g_map.base_off_x;
            g_map.off_y = g_map.base_off_y;
        } else {
            pthread_mutex_lock(&g_game_picture_lock);
            g_game_picture_placed = 0;
            pthread_mutex_unlock(&g_game_picture_lock);
            pthread_mutex_unlock(&g_map_lock);
            return;
        }
    }

    if (!(g_map.kx > 0.0f) || !(g_map.ky > 0.0f) ||
        !isfinite(g_map.kx) || !isfinite(g_map.ky) ||
        !isfinite(g_map.off_x) || !isfinite(g_map.off_y)) {
        pthread_mutex_lock(&g_game_picture_lock);
        g_game_picture_placed = 0;
        pthread_mutex_unlock(&g_game_picture_lock);
        pthread_mutex_unlock(&g_map_lock);
        return;
    }

    g_map.valid = 1;
    pthread_mutex_lock(&g_game_picture_lock);
    g_game_picture_placed = mode == VKP_MODE_INTEGER || align == VKP_ALIGN_PICTURE_TOP || align == VKP_ALIGN_PICTURE_BOTTOM || align == VKP_ALIGN_PICTURE_LEFT || align == VKP_ALIGN_PICTURE_RIGHT;
    g_game_picture_rect[0] = g_map.off_x;
    g_game_picture_rect[1] = g_map.off_y;
    g_game_picture_rect[2] = g_map.off_x + scene_w * g_map.kx;
    g_game_picture_rect[3] = g_map.off_y + scene_h * g_map.ky;
    pthread_mutex_unlock(&g_game_picture_lock);
    droiddeck_log("screen", "%s, %s: %dx%d scene shown %dx%d at %d,%d on the %dx%d output",
               mode_name(mode), align_name(align), scene_w, scene_h,
               (int)(scene_w * g_map.kx + 0.5f), (int)(scene_h * g_map.ky + 0.5f),
               (int)g_map.off_x, (int)g_map.off_y, W, H);
    pthread_mutex_unlock(&g_map_lock);
}

int vkp_game_picture_rect(float rect[4]) {
    pthread_mutex_lock(&g_game_picture_lock);
    int active = g_game_picture_placed;
    if (active) memcpy(rect, g_game_picture_rect, sizeof(g_game_picture_rect));
    pthread_mutex_unlock(&g_game_picture_lock);
    return active;
}

int vkp_output_to_scene(double ox, double oy, double *sx, double *sy) {
    pthread_mutex_lock(&g_map_lock);
    if (!g_map.valid || g_map.kx <= 0 || g_map.ky <= 0) {
        pthread_mutex_unlock(&g_map_lock);
        return 0;
    }
    *sx = (ox - g_map.off_x) / g_map.kx;
    *sy = (oy - g_map.off_y) / g_map.ky;
    pthread_mutex_unlock(&g_map_lock);
    return 1;
}

int vkp_scene_to_output(double sx, double sy, double *ox, double *oy) {
    pthread_mutex_lock(&g_map_lock);
    if (!g_map.valid || g_map.kx <= 0 || g_map.ky <= 0) {
        pthread_mutex_unlock(&g_map_lock);
        return 0;
    }
    *ox = sx * g_map.kx + g_map.off_x;
    *oy = sy * g_map.ky + g_map.off_y;
    pthread_mutex_unlock(&g_map_lock);
    return 1;
}

void vkp_output_size(int *w, int *h) {
    *w = (int)g_extent.width;
    *h = (int)g_extent.height;
}

int vkp_zoom_pan_cursor(double ox, double oy) {
    double cursor_x, cursor_y;
    float next_x, next_y;
    float image_w, image_h;
    int changed;

    pthread_mutex_lock(&g_map_lock);
    if (!g_map.valid || g_map.zoom != g_zoom || g_map.mode != g_mode ||
        g_map.align != g_align || g_zoom <= 1.0f || g_zoom > 3.0f ||
        g_map.scene_w <= 0 || g_map.scene_h <= 0 ||
        g_map.rw <= 0 || g_map.rh <= 0 ||
        g_map.base_kx <= 0.0f || g_map.base_ky <= 0.0f ||
        g_map.kx <= 0.0f || g_map.ky <= 0.0f ||
        !isfinite(g_map.base_kx) || !isfinite(g_map.base_ky) ||
        !isfinite(g_map.kx) || !isfinite(g_map.ky) ||
        !isfinite(g_map.off_x) || !isfinite(g_map.off_y)) {
        pthread_mutex_unlock(&g_map_lock);
        return 0;
    }

    if (!isfinite(ox) || !isfinite(oy)) {
        pthread_mutex_unlock(&g_map_lock);
        return 0;
    }

    cursor_x = (ox - g_map.off_x) / g_map.kx;
    cursor_y = (oy - g_map.off_y) / g_map.ky;

    if (cursor_x < 0.0) cursor_x = 0.0;
    if (cursor_y < 0.0) cursor_y = 0.0;
    if (cursor_x > g_map.scene_w - 1) cursor_x = g_map.scene_w - 1;
    if (cursor_y > g_map.scene_h - 1) cursor_y = g_map.scene_h - 1;

    next_x = g_map.off_x;
    next_y = g_map.off_y;
    image_w = g_map.scene_w * g_map.kx;
    image_h = g_map.scene_h * g_map.ky;

    if (image_w > g_map.rw) {
        float left = ((float)g_map.rx - g_map.off_x) / g_map.kx;
        float right = ((float)(g_map.rx + g_map.rw) - g_map.off_x) / g_map.kx;
        float margin = (right - left) * 0.2f;

        if (cursor_x < left + margin)
            next_x += (float)(left + margin - cursor_x) * g_map.kx * 0.5f;
        else if (cursor_x > right - margin)
            next_x -= (float)(cursor_x - (right - margin)) * g_map.kx * 0.5f;

        float min_x = (float)g_map.rx + g_map.rw - image_w;
        if (next_x < min_x) next_x = min_x;
        if (next_x > g_map.rx) next_x = (float)g_map.rx;
    }

    if (image_h > g_map.rh) {
        float top = ((float)g_map.ry - g_map.off_y) / g_map.ky;
        float bottom = ((float)(g_map.ry + g_map.rh) - g_map.off_y) / g_map.ky;
        float margin = (bottom - top) * 0.2f;

        if (cursor_y < top + margin)
            next_y += (float)(top + margin - cursor_y) * g_map.ky * 0.5f;
        else if (cursor_y > bottom - margin)
            next_y -= (float)(cursor_y - (bottom - margin)) * g_map.ky * 0.5f;

        float min_y = (float)g_map.ry + g_map.rh - image_h;
        if (next_y < min_y) next_y = min_y;
        if (next_y > g_map.ry) next_y = (float)g_map.ry;
    }

    if (!isfinite(next_x) || !isfinite(next_y)) {
        pthread_mutex_unlock(&g_map_lock);
        return 0;
    }

    changed = fabsf(next_x - g_map.off_x) >= 0.5f ||
              fabsf(next_y - g_map.off_y) >= 0.5f;
    if (!changed) {
        pthread_mutex_unlock(&g_map_lock);
        return 0;
    }

    g_map.off_x = next_x;
    g_map.off_y = next_y;

    pthread_mutex_lock(&g_game_picture_lock);
    g_game_picture_rect[0] = g_map.off_x;
    g_game_picture_rect[1] = g_map.off_y;
    g_game_picture_rect[2] = g_map.off_x + g_map.scene_w * g_map.kx;
    g_game_picture_rect[3] = g_map.off_y + g_map.scene_h * g_map.ky;
    pthread_mutex_unlock(&g_game_picture_lock);
    pthread_mutex_unlock(&g_map_lock);
    return 1;
}

static void init_black_image(void);

static int has_ext(VkExtensionProperties *e, uint32_t n, const char *name) {
    for (uint32_t i = 0; i < n; i++)
        if (!strcmp(e[i].extensionName, name)) return 1;
    return 0;
}

static VkResult create_device(const VkDeviceCreateInfo *dci, VkDeviceQueueCreateInfo *qci, int *high_priority) {
    VkDeviceQueueGlobalPriorityCreateInfoEXT gp = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_EXT,
        .globalPriority = VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT};
    qci->pNext = *high_priority ? &gp : NULL;
    VkResult dr = g_vk.CreateDevice(g_pd, dci, NULL, &g_dev);
    if (dr == VK_ERROR_NOT_PERMITTED_EXT && *high_priority) {
        qci->pNext = NULL;
        const VkResult plain = g_vk.CreateDevice(g_pd, dci, NULL, &g_dev);
        if (plain == VK_SUCCESS) {
            droiddeck_log("gpu", "the driver refused a high-priority compositor queue (%s); using the default priority",
                          vk_result_name(dr));
            *high_priority = 0;
        }
        dr = plain;
    }
    qci->pNext = NULL;
    return dr;
}

static int is_proprietary(VkDriverId id) {
    return id == VK_DRIVER_ID_ARM_PROPRIETARY || id == VK_DRIVER_ID_QUALCOMM_PROPRIETARY ||
           id == VK_DRIVER_ID_IMAGINATION_PROPRIETARY || id == VK_DRIVER_ID_SAMSUNG_PROPRIETARY ||
           id == VK_DRIVER_ID_BROADCOM_PROPRIETARY;
}

/* What really loaded: adrenotools falls back to the vendor driver when the requested one fails
 * to load (hook_impl.cpp), so the name asked for is not proof of the driver in use. */
static void log_display_driver(void) {
    PFN_vkGetPhysicalDeviceProperties2 props2 = g_vk.GetPhysicalDeviceProperties2;
    VkPhysicalDeviceDriverProperties drv = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES};
    VkPhysicalDeviceProperties2 p2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &drv};
    if (!props2) {
        snprintf(g_display_driver, sizeof(g_display_driver), "%.200s (driver properties not available)", g_gpu_name);
        droiddeck_log("gpu", "display driver: %s", g_display_driver);
        return;
    }
    props2(g_pd, &p2);
    int fell_back = g_library_name && is_proprietary(drv.driverID);
    snprintf(g_display_driver, sizeof(g_display_driver), "%.80s: %.64s %.96s (driver id %d, Vulkan %u.%u.%u)%s", p2.properties.deviceName,
             drv.driverName, drv.driverInfo, (int)drv.driverID, VK_API_VERSION_MAJOR(p2.properties.apiVersion),
             VK_API_VERSION_MINOR(p2.properties.apiVersion), VK_API_VERSION_PATCH(p2.properties.apiVersion),
             fell_back ? " - FELL BACK to the phone's own driver" : "");
    droiddeck_log("gpu", "display driver loaded: %s", g_display_driver);
    if (fell_back)
        droiddeck_log("gpu", "display driver: %s was requested but the phone's own driver answered; the requested "
                   "driver did not load (a missing library beside it, or a rejected ABI - see the adrenotools lines)",
                   g_library_name);
}

static int dev_init_once(void) {
    if (g_dev_state != 0) return g_dev_state == 1 ? 0 : -1;

    if (vk_loader_open(g_driver_path, g_library_name, g_native_lib_dir) != 0) {
        LOGE("present: vk_loader_open failed"); g_dev_state = -1;
        set_fault("no Vulkan driver could be loaded for the display (%s)", g_library_name ? g_library_name : "libvulkan.so");
        return -1;
    }

    const char *inst_exts[3] = {VK_KHR_SURFACE_EXTENSION_NAME,
                                VK_KHR_ANDROID_SURFACE_EXTENSION_NAME, NULL};
    uint32_t n_inst_exts = 2;
    if (droiddeck_color_requested() && g_vk.EnumerateInstanceExtensionProperties) {
        uint32_t ne = 0;
        g_vk.EnumerateInstanceExtensionProperties(NULL, &ne, NULL);
        VkExtensionProperties *ie = ne ? calloc(ne, sizeof(*ie)) : NULL;
        if (ie && g_vk.EnumerateInstanceExtensionProperties(NULL, &ne, ie) == VK_SUCCESS) {
            for (uint32_t i = 0; i < ne; i++)
                if (!strcmp(ie[i].extensionName, VK_EXT_SWAPCHAIN_COLOR_SPACE_EXTENSION_NAME)) {
                    inst_exts[n_inst_exts++] = VK_EXT_SWAPCHAIN_COLOR_SPACE_EXTENSION_NAME;
                    g_colorspace_ext = 1;
                    break;
                }
        }
        free(ie);
        droiddeck_log("color", "compositor instance %s VK_EXT_swapchain_colorspace (an HDR10 swapchain for frame "
                   "generation %s)", g_colorspace_ext ? "enables" : "has no",
                   g_colorspace_ext ? "is possible where the screen surface offers one" : "is not possible: tone-mapped instead");
    }
    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                             .pApplicationName = "droiddeck-wayland-present",
                             .apiVersion = VK_API_VERSION_1_3};
    VkInstanceCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                                .pApplicationInfo = &app,
                                .enabledExtensionCount = n_inst_exts,
                                .ppEnabledExtensionNames = inst_exts};
    if (g_vk.CreateInstance(&ici, NULL, &g_inst) != VK_SUCCESS) {
        LOGE("present: vkCreateInstance failed"); g_dev_state = -1;
        set_fault("vkCreateInstance failed on the display driver (%s)", g_library_name ? g_library_name : "the phone's own");
        return -1;
    }
    vk_loader_load_instance(g_inst);

    uint32_t npd = 0;
    g_vk.EnumeratePhysicalDevices(g_inst, &npd, NULL);
    if (!npd) {
        if (g_allow_driver_fallback && g_driver_path && g_library_name) {
            LOGE("present: display driver exposed no physical devices; retrying the system Vulkan driver");
            g_vk.DestroyInstance(g_inst, NULL);
            g_inst = VK_NULL_HANDLE;
            vk_loader_close();
            free(g_driver_path); g_driver_path = NULL;
            free(g_library_name); g_library_name = NULL;
            g_allow_driver_fallback = 0;
            g_colorspace_ext = 0;
            g_dev_state = 0;
            return dev_init();
        }
        LOGE("present: no physical devices"); g_dev_state = -1;
        set_fault("the display driver exposed no GPU to the app");
        return -1;
    }
    VkPhysicalDevice pds[8]; if (npd > 8) npd = 8;
    g_vk.EnumeratePhysicalDevices(g_inst, &npd, pds);
    g_pd = VK_NULL_HANDLE;
    for (uint32_t i = 0; i < npd && g_pd == VK_NULL_HANDLE; i++) {
        uint32_t nq = 0;
        g_vk.GetPhysicalDeviceQueueFamilyProperties(pds[i], &nq, NULL);
        VkQueueFamilyProperties qs[16]; if (nq > 16) nq = 16;
        g_vk.GetPhysicalDeviceQueueFamilyProperties(pds[i], &nq, qs);
        for (uint32_t q = 0; q < nq; q++)
            if (qs[q].queueFlags & VK_QUEUE_GRAPHICS_BIT) { g_pd = pds[i]; g_qfam = q; break; }
    }
    if (g_pd == VK_NULL_HANDLE) {
        LOGE("present: no graphics queue"); g_dev_state = -1;
        set_fault("the display GPU offers no graphics queue");
        return -1;
    }
    {
        VkPhysicalDeviceProperties props;
        g_vk.GetPhysicalDeviceProperties(g_pd, &props);
        g_vendor_id = props.vendorID;
        snprintf(g_gpu_name, sizeof(g_gpu_name), "%s", props.deviceName);
        droiddeck_log("gpu", "compositor renders on %s with %s", props.deviceName,
                   g_library_name ? g_library_name : "the system Vulkan driver");
        if (g_driver_path) droiddeck_log("gpu", "driver folder %s", g_driver_path);
    }
    g_vk.GetPhysicalDeviceMemoryProperties(g_pd, &g_memprops);

    static const char *const import_exts[4] = {"VK_KHR_external_memory_fd", "VK_EXT_external_memory_dma_buf",
                                               "VK_EXT_image_drm_format_modifier", "VK_KHR_image_format_list"};
    const char *dev_exts[10] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    uint32_t n_dev_exts = 1;
    uint32_t ne = 0;
    g_vk.EnumerateDeviceExtensionProperties(g_pd, NULL, &ne, NULL);
    VkExtensionProperties *exts = calloc(ne ? ne : 1, sizeof(*exts));
    g_vk.EnumerateDeviceExtensionProperties(g_pd, NULL, &ne, exts);
    if (!g_library_name || !strstr(g_library_name, "freedreno")) {
        char names[440];
        size_t len = 0;
        names[0] = 0;
        droiddeck_log("gpu", "device extensions: %u", ne);
        for (uint32_t i = 0; i < ne; i++) {
            if (len + strlen(exts[i].extensionName) + 2 > sizeof(names)) {
                droiddeck_log("gpu", "  %s", names);
                len = 0;
                names[0] = 0;
            }
            len += (size_t)snprintf(names + len, sizeof(names) - len, "%s%s", len ? " " : "", exts[i].extensionName);
        }
        if (len) droiddeck_log("gpu", "  %s", names);
    }
    for (unsigned i = 0; i < 4; i++) {
        if (has_ext(exts, ne, import_exts[i])) dev_exts[n_dev_exts++] = import_exts[i];
        else LOGE("present: driver MISSING %s (dmabuf import will fail)", import_exts[i]);
    }
    g_drm_modifiers = has_ext(exts, ne, "VK_EXT_image_drm_format_modifier");
    int want_hdr_md = 0;
    if (droiddeck_color_requested()) {
        want_hdr_md = has_ext(exts, ne, VK_EXT_HDR_METADATA_EXTENSION_NAME);
        if (want_hdr_md) dev_exts[n_dev_exts++] = VK_EXT_HDR_METADATA_EXTENSION_NAME;
    }
    const int want_sem_fd = has_ext(exts, ne, VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME);
    if (want_sem_fd) dev_exts[n_dev_exts++] = VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME;
    g_ahb_import = has_ext(exts, ne, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) &&
                   has_ext(exts, ne, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);
    /* The present path's own AHB import (#561) stays on the phone's own driver. */
    const int want_ahb = !g_library_name && g_ahb_import;
    if (g_ahb_import) {
        dev_exts[n_dev_exts++] = VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME;
        dev_exts[n_dev_exts++] = VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME;
    }
    const char *priority_ext = has_ext(exts, ne, "VK_KHR_global_priority") ? "VK_KHR_global_priority"
                             : has_ext(exts, ne, VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME) ? VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME
                             : NULL;
    if (priority_ext) dev_exts[n_dev_exts++] = priority_ext;
    int high_priority = priority_ext != NULL;
    free(exts);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
                                   .queueFamilyIndex = g_qfam, .queueCount = 1, .pQueuePriorities = &prio};
    const void *fg_features = vkp_framegen_device_features(g_inst, vk_loader_gipa(), g_pd);
    VkDeviceCreateInfo dci = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .pNext = fg_features,
                              .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
                              .enabledExtensionCount = n_dev_exts, .ppEnabledExtensionNames = dev_exts};
    VkResult dr = create_device(&dci, &qci, &high_priority);
    if (dr != VK_SUCCESS && fg_features) {
        droiddeck_log("framegen", "the driver refused the LSFG feature set (%s); device created without it",
                   vk_result_name(dr));
        dci.pNext = NULL;
        fg_features = NULL;
        dr = create_device(&dci, &qci, &high_priority);
    }
    if (dr != VK_SUCCESS) {
        LOGE("present: vkCreateDevice failed"); g_dev_state = -1;
        set_fault("vkCreateDevice failed on %s (%s)", g_gpu_name[0] ? g_gpu_name : "the display GPU", vk_result_name(dr));
        return -1;
    }
    vk_loader_load_device(g_dev);
    if (high_priority) droiddeck_log("gpu", "compositor queue runs at high GPU priority");
    log_display_driver();
    g_vk.GetDeviceQueue(g_dev, g_qfam, 0, &g_queue);
    vkp_gpu_busy_device(g_pd, g_dev, g_qfam);
    if (want_ahb)
        g_ahb_properties = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)
            g_vk.GetDeviceProcAddr(g_dev, "vkGetAndroidHardwareBufferPropertiesANDROID");
    if (want_sem_fd) {
        g_import_sem_fd = (PFN_vkImportSemaphoreFdKHR)g_vk.GetDeviceProcAddr(g_dev, "vkImportSemaphoreFdKHR");
        VkSemaphoreCreateInfo wsci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        if (!g_import_sem_fd || g_vk.CreateSemaphore(g_dev, &wsci, NULL, &g_wait_sem) != VK_SUCCESS) {
            g_import_sem_fd = NULL;
            g_wait_sem = VK_NULL_HANDLE;
        }
    }
    droiddeck_log("perf", "layer buffers: the display's release fences are waited for %s",
               g_import_sem_fd ? "on the GPU (VK_KHR_external_semaphore_fd)"
                               : "on the CPU (this driver has no VK_KHR_external_semaphore_fd)");
    if (want_hdr_md)
        g_set_hdr_metadata = (PFN_vkSetHdrMetadataEXT)g_vk.GetDeviceProcAddr(g_dev, "vkSetHdrMetadataEXT");
    if (droiddeck_color_requested())
        droiddeck_log("color", "compositor device %s VK_EXT_hdr_metadata (the HDR10 swapchain for frame generation %s)",
                   g_set_hdr_metadata ? "enables" : "has no",
                   g_set_hdr_metadata ? "carries the game's mastering metadata" : "goes without the game's metadata");

    VkCommandPoolCreateInfo pci = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
                                   .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
                                   .queueFamilyIndex = g_qfam};
    g_vk.CreateCommandPool(g_dev, &pci, NULL, &g_pool);
    VkCommandBufferAllocateInfo cai = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                                       .commandPool = g_pool,
                                       .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = MAX_PRESENTS};
    g_vk.AllocateCommandBuffers(g_dev, &cai, g_cmds);
    VkFenceCreateInfo fci = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    g_vk.CreateFence(g_dev, &fci, NULL, &g_fence);
    if (g_vk.CreateFence(g_dev, &fci, NULL, &g_split_fence) != VK_SUCCESS) g_split_fence = VK_NULL_HANDLE;

    vkp_effects_bind_device(g_dev, g_pd, &g_memprops);
    vkp_cardboard_bind_device(g_dev, &g_memprops);
    hdrc_bind_device(g_dev, &g_memprops);
    blendp_bind_device(g_dev);
    g_dev_state = 1;
    reset_sync();
    init_black_image();
    if (g_dev_state != 1) return -1;
    vkp_framegen_device_ready(g_dev, g_queue, g_qfam, fg_features != NULL);
    return 0;
}

static void suspend_client_images(void) {
    clear_storage_views();
    for (struct vkp_image *img = g_client_images; img; img = img->next) {
        if (img->source_type == VKP_IMAGE_SOURCE_SHM && !img->recovery_pixels)
            img->source_type = VKP_IMAGE_SOURCE_NONE;
        if (img->map && g_vk.UnmapMemory && g_dev && g_dev_state != -2 && g_dev_state != -3)
            g_vk.UnmapMemory(g_dev, img->mem);
        img->map = NULL;
        destroy_image_objects(img);
    }
}

static int restore_client_image(struct vkp_image *img) {
    if (!img || img->source_type == VKP_IMAGE_SOURCE_NONE) return -1;
    struct vkp_image *replacement = NULL;
    switch (img->source_type) {
    case VKP_IMAGE_SOURCE_DMABUF:
        if (img->source_fd >= 0)
            replacement = vkp_image_import_dmabuf(img->source_fd, img->source_drm_format, img->source_modifier,
                                                   img->w, img->h, img->source_stride, img->source_offset,
                                                   img->blit_dst);
        break;
    case VKP_IMAGE_SOURCE_AHB_WLEGL:
        replacement = vkp_image_from_android_buffer(img->android_buffer);
        break;
    case VKP_IMAGE_SOURCE_AHB_SOURCE:
        replacement = vkp_image_from_ahb(img->android_buffer);
        break;
    case VKP_IMAGE_SOURCE_AHB_TARGET:
        replacement = vkp_image_import_ahb(img->android_buffer, NULL, 0);
        break;
    case VKP_IMAGE_SOURCE_SHM:
        replacement = vkp_image_create_shm(img->w, img->h);
        break;
    default:
        break;
    }
    if (!replacement) return -1;

    struct vkp_image *next = img->next;
    const enum vkp_image_source old_type = img->source_type;
    const int old_fd = img->source_fd;
    AHardwareBuffer *old_ahb = img->android_buffer;
    uint8_t *pixels = img->recovery_pixels;
    image_unregister(replacement);
    *img = *replacement;
    img->next = next;
    free(replacement);
    if (old_type == VKP_IMAGE_SOURCE_DMABUF && old_fd >= 0) close(old_fd);
    if (old_ahb) AHardwareBuffer_release(old_ahb);
    if (old_type == VKP_IMAGE_SOURCE_SHM && pixels && img->map) {
        const size_t row_bytes = (size_t)img->w * 4;
        for (int y = 0; y < img->h; y++)
            memcpy((uint8_t *)img->map + img->offset + (size_t)y * img->row_pitch,
                   pixels + (size_t)y * row_bytes, row_bytes);
        img->recovery_pixels = pixels;
        pixels = NULL;
    }
    free(pixels);
    return 0;
}

static int restore_client_images(void) {
    int failed = 0;
    for (struct vkp_image *img = g_client_images; img; ) {
        struct vkp_image *next = img->next;
        if (restore_client_image(img) != 0) {
            failed++;
            droiddeck_log("error", "GPU recovery: could not re-import a retained %dx%d client buffer",
                          img->w, img->h);
        }
        img = next;
    }
    return failed ? -1 : 0;
}

static void release_lost_device(void) {
    vkp_pass_abort();
    blendp_destroy();
    vkp_effects_destroy();
    hdrc_destroy();
    vkp_cardboard_destroy();
    vkp_framegen_device_lost();
    vkp_gpu_busy_device_lost();
    suspend_client_images();

    if (g_rb) {
        vkp_image_destroy(g_rb);
        g_rb = NULL;
    }
    clear_storage_views();
    if (g_scene.img) g_vk.DestroyImage(g_dev, g_scene.img, NULL);
    if (g_scene.mem) g_vk.FreeMemory(g_dev, g_scene.mem, NULL);
    memset(&g_scene, 0, sizeof(g_scene));
    struct vkp_img_slot *slots[] = {&g_mixed, &g_hdrscene, &g_fgscene};
    for (size_t i = 0; i < sizeof(slots) / sizeof(slots[0]); i++) {
        if (slots[i]->img) g_vk.DestroyImage(g_dev, slots[i]->img, NULL);
        if (slots[i]->mem) g_vk.FreeMemory(g_dev, slots[i]->mem, NULL);
        memset(slots[i], 0, sizeof(*slots[i]));
    }
    if (g_black_img) g_vk.DestroyImage(g_dev, g_black_img, NULL);
    if (g_black_mem) g_vk.FreeMemory(g_dev, g_black_mem, NULL);
    g_black_img = VK_NULL_HANDLE;
    g_black_mem = VK_NULL_HANDLE;
    g_black_state = 0;

    for (int i = 0; i < MAX_PRESENTS; i++) {
        if (g_acqs[i]) g_vk.DestroySemaphore(g_dev, g_acqs[i], NULL);
        g_acqs[i] = VK_NULL_HANDLE;
    }
    destroy_present_semaphores();
    if (g_wait_sem) g_vk.DestroySemaphore(g_dev, g_wait_sem, NULL);
    g_wait_sem = VK_NULL_HANDLE;
    for (int i = 0; i < FLIGHTS; i++) {
        if (g_flight[i].in_done) g_vk.DestroyFence(g_dev, g_flight[i].in_done, NULL);
        if (g_flight[i].out_done) g_vk.DestroyFence(g_dev, g_flight[i].out_done, NULL);
        if (g_flight[i].wait) g_vk.DestroySemaphore(g_dev, g_flight[i].wait, NULL);
        if (g_flight[i].finished) g_vk.DestroySemaphore(g_dev, g_flight[i].finished, NULL);
    }
    memset(g_flight, 0, sizeof(g_flight));
    g_flights_state = g_unsettled = 0;
    if (g_fence) g_vk.DestroyFence(g_dev, g_fence, NULL);
    if (g_split_fence) g_vk.DestroyFence(g_dev, g_split_fence, NULL);
    g_fence = g_split_fence = VK_NULL_HANDLE;
    if (g_pool) g_vk.DestroyCommandPool(g_dev, g_pool, NULL);
    g_pool = VK_NULL_HANDLE;
    memset(g_cmds, 0, sizeof(g_cmds));

    if (g_swapchain) g_vk.DestroySwapchainKHR(g_dev, g_swapchain, NULL);
    g_swapchain = VK_NULL_HANDLE;
    free(g_images);
    g_images = NULL;
    g_nimg = 0;
    if (g_surface) g_vk.DestroySurfaceKHR(g_inst, g_surface, NULL);
    g_surface = VK_NULL_HANDLE;
    if (g_dev) g_vk.DestroyDevice(g_dev, NULL);
    g_dev = VK_NULL_HANDLE;
    if (g_inst) g_vk.DestroyInstance(g_inst, NULL);
    g_inst = VK_NULL_HANDLE;
    vk_loader_close();

    g_pd = VK_NULL_HANDLE;
    g_queue = VK_NULL_HANDLE;
    g_qfam = 0;
    memset(&g_memprops, 0, sizeof(g_memprops));
    memset(&g_map, 0, sizeof(g_map));
    memset(&g_extent, 0, sizeof(g_extent));
    memset(&g_caps_extent, 0, sizeof(g_caps_extent));
    g_surface_transform_known = 0;
    g_surface_checked_ns = 0;
    g_ahb_import = 0;
    g_drm_modifiers = 0;
    g_colorspace_ext = 0;
    g_import_sem_fd = NULL;
    g_ahb_properties = NULL;
    g_set_hdr_metadata = NULL;
    g_swap_extra = 0;
    g_swap_is_hdr = 0;
    g_swap_fmt = VK_FORMAT_UNDEFINED;
    g_swap_md_identity = 0;
    g_swap_retry_at_ns = 0;
    g_swap_fail_logged = 0;
    g_base_black = 0;
    g_swap_released = 0;
    g_fifo_backdrop = 0;
    g_fifo_fault = 0;
    g_queued_upscale = (struct queued_upscale){0};
    g_dev_state = 0;
}

static int dev_init(void) {
    if (g_dev_state != -2) return dev_init_once();
    if (g_recovery_attempted) return -1;
    g_recovery_attempted = 1;
    droiddeck_log("gpu", "VK_ERROR_DEVICE_LOST: attempting one in-process compositor recovery");
    release_lost_device();
    if (dev_init_once() != 0) {
        if (g_dev_state == -3) {
            droiddeck_log("error", "GPU recovery initialization left completion unknown; retaining resources");
            return -1;
        }
        release_lost_device();
        g_dev_state = -2;
        droiddeck_log("error", "GPU recovery failed while recreating the Vulkan device; restart the session");
        set_fault("the display GPU was lost and in-process recovery failed");
        return -1;
    }
    if (restore_client_images() != 0) {
        release_lost_device();
        g_dev_state = -2;
        droiddeck_log("error", "GPU recovery could not restore every client buffer; restart the session");
        set_fault("the display GPU was lost and some client buffers could not be restored");
        return -1;
    }
    g_recovery_attempted = 0;
    droiddeck_log("gpu", "Vulkan device and retained client buffers recovered");
    return 0;
}

int vkp_ready(void) { return dev_init(); }

static int swap_init_locked(void);

static int swap_init(void) {
    struct timespec ts;
    int64_t now;
    if (!g_window || g_dev_state != 1) return -1;
    g_swap_released = 0;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    now = (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
    if (now < g_swap_retry_at_ns) return -1;
    g_swap_reason[0] = 0;
    if (swap_init_locked() == 0) {
        g_swap_retry_at_ns = 0;
        g_swap_fail_logged = 0;
        clear_fault();
        return 0;
    }
    destroy_swapchain();
    g_swap_retry_at_ns = now + 500000000LL;
    if (!g_swap_fail_logged) {
        g_swap_fail_logged = 1;
        LOGE("present: no swapchain on the screen surface; retrying every 0.5 s");
        set_fault("no swapchain on the session screen (%s)", g_swap_reason[0] ? g_swap_reason : "unknown reason");
    }
    return -1;
}

#define SWLOGE(...) do { snprintf(g_swap_reason, sizeof(g_swap_reason), __VA_ARGS__); if (!g_swap_fail_logged) LOGE(__VA_ARGS__); } while (0)

static void vk_format_short(VkFormat f, char *out, size_t n) {
    const char *s = NULL;
    switch (f) {
    case VK_FORMAT_R8G8B8A8_UNORM: s = "RGBA8"; break;
    case VK_FORMAT_R8G8B8A8_SRGB: s = "RGBA8_SRGB"; break;
    case VK_FORMAT_B8G8R8A8_UNORM: s = "BGRA8"; break;
    case VK_FORMAT_B8G8R8A8_SRGB: s = "BGRA8_SRGB"; break;
    case VK_FORMAT_R5G6B5_UNORM_PACK16: s = "RGB565"; break;
    case VK_FORMAT_A2B10G10R10_UNORM_PACK32: s = "A2B10G10R10"; break;
    case VK_FORMAT_A2R10G10B10_UNORM_PACK32: s = "A2R10G10B10"; break;
    case VK_FORMAT_R16G16B16A16_SFLOAT: s = "RGBA16F"; break;
    default: break;
    }
    if (s) snprintf(out, n, "%s", s); else snprintf(out, n, "format%d", (int)f);
}
static int vk_format_bits(VkFormat f) {
    switch (f) {
    case VK_FORMAT_A2B10G10R10_UNORM_PACK32: case VK_FORMAT_A2R10G10B10_UNORM_PACK32: return 10;
    case VK_FORMAT_R16G16B16A16_SFLOAT: return 16;
    default: return 8;
    }
}
static const char *vk_colorspace_short(VkColorSpaceKHR c) {
    switch ((int)c) {
    case VK_COLOR_SPACE_SRGB_NONLINEAR_KHR: return "sRGB";
    case VK_COLOR_SPACE_DISPLAY_P3_NONLINEAR_EXT: return "P3";
    case VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT: return "extended-sRGB-linear";
    case VK_COLOR_SPACE_DISPLAY_P3_LINEAR_EXT: return "P3-linear";
    case VK_COLOR_SPACE_DCI_P3_NONLINEAR_EXT: return "DCI-P3";
    case VK_COLOR_SPACE_BT709_LINEAR_EXT: return "BT709-linear";
    case VK_COLOR_SPACE_BT709_NONLINEAR_EXT: return "BT709";
    case VK_COLOR_SPACE_BT2020_LINEAR_EXT: return "BT2020-linear";
    case VK_COLOR_SPACE_HDR10_ST2084_EXT: return "HDR10";
    case VK_COLOR_SPACE_DOLBYVISION_EXT: return "DolbyVision";
    case VK_COLOR_SPACE_HDR10_HLG_EXT: return "HLG";
    case VK_COLOR_SPACE_ADOBERGB_LINEAR_EXT: return "AdobeRGB-linear";
    case VK_COLOR_SPACE_ADOBERGB_NONLINEAR_EXT: return "AdobeRGB";
    case VK_COLOR_SPACE_PASS_THROUGH_EXT: return "pass-through";
    case VK_COLOR_SPACE_EXTENDED_SRGB_NONLINEAR_EXT: return "extended-sRGB";
    default: return NULL;
    }
}
static int hdr_capable_space(VkColorSpaceKHR cs) {
    int c = (int)cs;
    return c == VK_COLOR_SPACE_HDR10_ST2084_EXT || c == VK_COLOR_SPACE_HDR10_HLG_EXT ||
           c == VK_COLOR_SPACE_EXTENDED_SRGB_LINEAR_EXT || c == VK_COLOR_SPACE_EXTENDED_SRGB_NONLINEAR_EXT;
}
static void log_surface_formats(const VkSurfaceFormatKHR *f, uint32_t n) {
    char per[200] = "", hdr[256] = "";
    size_t pp = 0, hp = 0;
    unsigned hdr_n = 0, hdr_cut = 0;
    for (uint32_t i = 0; i < n; i++) {
        int first = 1;
        for (uint32_t j = 0; j < i; j++) if (f[j].format == f[i].format) { first = 0; break; }
        if (first && pp < sizeof(per) - 32) {
            unsigned cnt = 0;
            for (uint32_t j = i; j < n; j++) if (f[j].format == f[i].format) cnt++;
            char nm[24];
            vk_format_short(f[i].format, nm, sizeof(nm));
            pp += (size_t)snprintf(per + pp, sizeof(per) - pp, "%s%s x%u", pp ? ", " : "", nm, cnt);
        }
    }
    for (int pass = 0; pass < 2; pass++)
        for (uint32_t i = 0; i < n; i++) {
            if (!hdr_capable_space(f[i].colorSpace) || (vk_format_bits(f[i].format) > 8) != (pass == 0)) continue;
            hdr_n++;
            char nm[24];
            vk_format_short(f[i].format, nm, sizeof(nm));
            if (hp < sizeof(hdr) - 48)
                hp += (size_t)snprintf(hdr + hp, sizeof(hdr) - hp, "%s%s/%s", hp ? ", " : "", nm,
                                       vk_colorspace_short(f[i].colorSpace));
            else hdr_cut++;
        }
    droiddeck_log("color", "screen surface lists %u format/colour-space pairs (%s); HDR-capable: %s%s", n, per,
               hdr_n ? hdr : "none", hdr_cut ? " (+more)" : "");
}

static int swap_init_locked(void) {

    VkAndroidSurfaceCreateInfoKHR aci = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR, .window = g_window};
    if (g_vk.CreateAndroidSurfaceKHR(g_inst, &aci, NULL, &g_surface) != VK_SUCCESS) {
        SWLOGE("present: create android surface failed"); return -1;
    }
    VkBool32 sup = VK_FALSE;
    g_vk.GetPhysicalDeviceSurfaceSupportKHR(g_pd, g_qfam, g_surface, &sup);
    if (!sup) { SWLOGE("present: queue can't present to the window"); return -1; }

    VkSurfaceCapabilitiesKHR caps;
    atomic_store(&g_display_rotated, 0);
    g_released_w = ANativeWindow_getWidth(g_window);
    g_released_h = ANativeWindow_getHeight(g_window);
    g_vk.GetPhysicalDeviceSurfaceCapabilitiesKHR(g_pd, g_surface, &caps);
    g_surface_transform = caps.currentTransform;
    g_surface_transform_known = 1;
    g_caps_extent = caps.currentExtent;
    g_surface_checked_ns = perf_now();
    uint32_t nfmt = 0;
    g_vk.GetPhysicalDeviceSurfaceFormatsKHR(g_pd, g_surface, &nfmt, NULL);
    VkSurfaceFormatKHR *fmts = nfmt ? calloc(nfmt, sizeof(*fmts)) : NULL;
    if (!fmts) { SWLOGE("present: the surface lists no formats"); return -1; }
    if (g_vk.GetPhysicalDeviceSurfaceFormatsKHR(g_pd, g_surface, &nfmt, fmts) < 0 || !nfmt) {
        free(fmts); SWLOGE("present: vkGetPhysicalDeviceSurfaceFormatsKHR failed"); return -1;
    }
    VkSurfaceFormatKHR chosen = fmts[0];
    const VkSurfaceFormatKHR sdr_choice = fmts[0];
    if (droiddeck_color_requested() && (!g_surface_formats_said || g_swap_hdr_want)) {
        g_surface_formats_said = 1;
        log_surface_formats(fmts, nfmt);
    }
    g_swap_is_hdr = 0;
    if (g_swap_hdr_want) {
        static const VkFormat pref[] = {VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_A2R10G10B10_UNORM_PACK32,
                                        VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R8G8B8A8_UNORM,
                                        VK_FORMAT_B8G8R8A8_UNORM};
        int pick = -1;
        for (unsigned k = 0; k < sizeof(pref) / sizeof(pref[0]) && pick < 0; k++)
            for (uint32_t i = 0; i < nfmt; i++)
                if (fmts[i].colorSpace == VK_COLOR_SPACE_HDR10_ST2084_EXT && fmts[i].format == pref[k]) {
                    pick = (int)i; break;
                }
        if (pick >= 0) {
            chosen = fmts[pick];
            g_swap_is_hdr = 1;
            char fname[24];
            vk_format_short(chosen.format, fname, sizeof(fname));
            droiddeck_log("color", "screen swapchain built as HDR10 (format %d %s, HDR10_ST2084): frame-generated HDR "
                       "frames reach the display as PQ BT.2020%s", (int)chosen.format, fname,
                       vk_format_bits(chosen.format) <= 8 ? " - an 8-bit swapchain: banding possible in smooth gradients"
                                                          : "");
        } else {
            g_swap_hdr_unavailable = 1;
            droiddeck_log("color", "the screen surface lists no HDR10 swapchain format among its %u format/colour-space "
                       "pairs (see the line above): frames with frame generation are tone-mapped to SDR instead",
                       nfmt);
        }
    }
    free(fmts);
    g_swap_fmt = chosen.format;

    g_extent = caps.currentExtent;
    if (g_extent.width == 0xFFFFFFFF) {
        g_extent.width = ANativeWindow_getWidth(g_window);
        g_extent.height = ANativeWindow_getHeight(g_window);
    }
    g_swap_extra = vkp_framegen_extra_images();
    uint32_t want = caps.minImageCount + 1 + (uint32_t)g_swap_extra;
    if (caps.maxImageCount && want > caps.maxImageCount) want = caps.maxImageCount;

    VkSurfaceTransformFlagBitsKHR pretrans =
        (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform;

    VkSwapchainCreateInfoKHR sci = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR, .surface = g_surface,
        .minImageCount = want, .imageFormat = chosen.format, .imageColorSpace = chosen.colorSpace,
        .imageExtent = g_extent, .imageArrayLayers = 1,
        .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .imageSharingMode = VK_SHARING_MODE_EXCLUSIVE, .preTransform = pretrans,
        .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE};
    VkResult cr = g_vk.CreateSwapchainKHR(g_dev, &sci, NULL, &g_swapchain);
    if (cr != VK_SUCCESS && g_swap_is_hdr) {
        droiddeck_log("color", "the driver refused the HDR10 swapchain (%s): frames with frame generation are "
                   "tone-mapped to SDR instead", vk_result_name(cr));
        g_swap_is_hdr = 0;
        g_swap_hdr_unavailable = 1;
        g_swapchain = VK_NULL_HANDLE;
        sci.imageFormat = sdr_choice.format;
        sci.imageColorSpace = sdr_choice.colorSpace;
        g_swap_fmt = sdr_choice.format;
        cr = g_vk.CreateSwapchainKHR(g_dev, &sci, NULL, &g_swapchain);
    }
    if (cr != VK_SUCCESS) {
        g_swapchain = VK_NULL_HANDLE;
        SWLOGE("present: vkCreateSwapchainKHR failed (%d)", (int)cr);
        return -1;
    }
    cr = g_vk.GetSwapchainImagesKHR(g_dev, g_swapchain, &g_nimg, NULL);
    if (cr != VK_SUCCESS || !g_nimg) {
        SWLOGE("present: vkGetSwapchainImagesKHR count failed (%s)", vk_result_name(cr));
        g_nimg = 0;
        return -1;
    }
    g_images = calloc(g_nimg, sizeof(VkImage));
    if (!g_images) {
        SWLOGE("present: failed to allocate swapchain image list");
        g_nimg = 0;
        return -1;
    }
    cr = g_vk.GetSwapchainImagesKHR(g_dev, g_swapchain, &g_nimg, g_images);
    if (cr != VK_SUCCESS) {
        SWLOGE("present: vkGetSwapchainImagesKHR failed (%s)", vk_result_name(cr));
        free(g_images);
        g_images = NULL;
        g_nimg = 0;
        return -1;
    }
    if (create_present_semaphores() != 0) {
        SWLOGE("present: failed to initialize per-image present semaphores");
        return -1;
    }

    droiddeck_log("gpu", "screen output %ux%u, %u buffers, vsync%s", g_extent.width, g_extent.height, g_nimg,
               g_swap_extra ? " (frame generation: several presents per frame)" : "");
    droiddeck_log("gpu", "present synchronization: %u render-finished semaphores, one per swapchain image",
                  g_rnd_count);
    return 0;
}

static int memory_type(uint32_t bits, VkMemoryPropertyFlags want) {
    for (uint32_t i = 0; i < g_memprops.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (g_memprops.memoryTypes[i].propertyFlags & want) == want)
            return (int)i;
    return -1;
}

static void init_black_image(void) {
    g_black_state = -1;
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = {BLACK_DIM, BLACK_DIM, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    if (g_vk.CreateImage(g_dev, &ici, NULL, &g_black_img) != VK_SUCCESS) { g_black_img = VK_NULL_HANDLE; return; }
    VkMemoryRequirements req;
    g_vk.GetImageMemoryRequirements(g_dev, g_black_img, &req);
    int idx = memory_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (idx < 0) idx = memory_type(req.memoryTypeBits, 0);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = req.size,
                                .memoryTypeIndex = (uint32_t)(idx < 0 ? 0 : idx)};
    if (idx < 0 || g_vk.AllocateMemory(g_dev, &mai, NULL, &g_black_mem) != VK_SUCCESS) {
        g_vk.DestroyImage(g_dev, g_black_img, NULL);
        g_black_img = VK_NULL_HANDLE; g_black_mem = VK_NULL_HANDLE;
        return;
    }
    g_vk.BindImageMemory(g_dev, g_black_img, g_black_mem, 0);

    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkImageMemoryBarrier to_dst = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_black_img, .subresourceRange = range,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 1, &to_dst);
    VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
    g_vk.CmdClearColorImage(cmd, g_black_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
    VkImageMemoryBarrier to_src = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_black_img, .subresourceRange = range,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 1, &to_src);
    g_vk.EndCommandBuffer(cmd);
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr == VK_SUCCESS) {
        VkResult fr = timed_wait(g_fence, 1000000000ULL);
        if (fr == VK_SUCCESS) g_black_state = 1;
        else if (fr == VK_ERROR_DEVICE_LOST) device_lost("black image");
    } else if (qr == VK_ERROR_DEVICE_LOST) {
        device_lost("black image submit");
    }
    if (g_black_state != 1)
        droiddeck_log("gpu", "letterbox black image unavailable: the whole output is cleared every copy-path frame");
}

static int record_bars_clear(VkCommandBuffer cmd, VkImage img, const VkImageBlit *covered) {
    if (!covered) return 0;
    const int W = (int)g_extent.width, H = (int)g_extent.height;
    int x0 = covered->dstOffsets[0].x, x1 = covered->dstOffsets[1].x;
    int y0 = covered->dstOffsets[0].y, y1 = covered->dstOffsets[1].y;
    if (x0 > x1) { int t = x0; x0 = x1; x1 = t; }
    if (y0 > y1) { int t = y0; y0 = y1; y1 = t; }
    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    if (x1 > W) x1 = W;
    if (y1 > H) y1 = H;
    if (x1 <= x0 || y1 <= y0) return 0;
    int rects[4][4], n = 0;
    if (y0 > 0) { rects[n][0] = 0;  rects[n][1] = 0;  rects[n][2] = W;  rects[n][3] = y0; n++; }
    if (y1 < H) { rects[n][0] = 0;  rects[n][1] = y1; rects[n][2] = W;  rects[n][3] = H;  n++; }
    if (x0 > 0) { rects[n][0] = 0;  rects[n][1] = y0; rects[n][2] = x0; rects[n][3] = y1; n++; }
    if (x1 < W) { rects[n][0] = x1; rects[n][1] = y0; rects[n][2] = W;  rects[n][3] = y1; n++; }
    if (!n) return 1;
    if (g_black_state != 1) return 0;
    VkImageBlit blits[4];
    for (int i = 0; i < n; i++)
        blits[i] = (VkImageBlit){.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                                 .srcOffsets = {{0, 0, 0}, {BLACK_DIM, BLACK_DIM, 1}},
                                 .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                                 .dstOffsets = {{rects[i][0], rects[i][1], 0}, {rects[i][2], rects[i][3], 1}}};
    g_vk.CmdBlitImage(cmd, g_black_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, img,
                      VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, (uint32_t)n, blits, VK_FILTER_NEAREST);
    return 1;
}

const char *vkp_modifier_name(uint64_t modifier) {
    static char other[40];
    if (modifier == VKP_MOD_LINEAR) return "linear";
    if (modifier == VKP_MOD_QCOM_COMPRESSED) return "qcom_compressed";
    if (modifier == VKP_MOD_INVALID) return "implicit";
    snprintf(other, sizeof(other), "modifier %#llx", (unsigned long long)modifier);
    return other;
}

static int modifier_importable(VkFormat fmt, uint64_t modifier, VkImageUsageFlags usage) {
    if (!g_vk.GetPhysicalDeviceImageFormatProperties2) return 1;
    VkPhysicalDeviceExternalImageFormatInfo ext = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT};
    VkPhysicalDeviceImageDrmFormatModifierInfoEXT mod = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT, .pNext = &ext,
        .drmFormatModifier = modifier, .sharingMode = VK_SHARING_MODE_EXCLUSIVE};
    VkPhysicalDeviceImageFormatInfo2 info = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, .pNext = &mod,
        .format = fmt, .type = VK_IMAGE_TYPE_2D, .tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT,
        .usage = usage};
    VkExternalImageFormatProperties extp = {.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES};
    VkImageFormatProperties2 props = {.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2, .pNext = &extp};
    if (g_vk.GetPhysicalDeviceImageFormatProperties2(g_pd, &info, &props) != VK_SUCCESS) return 0;
    return (extp.externalMemoryProperties.externalMemoryFeatures &
            VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) != 0;
}

int vkp_dmabuf_modifiers(uint32_t drm_format, uint64_t *out, int max) {
    if (max <= 0 || dev_init() != 0 || !g_vk.GetPhysicalDeviceFormatProperties2) return 0;
    VkFormat fmt = drm_to_vk(drm_format);
    VkDrmFormatModifierPropertiesListEXT list = {
        .sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT};
    VkFormatProperties2 fp = {.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &list};
    g_vk.GetPhysicalDeviceFormatProperties2(g_pd, fmt, &fp);
    if (!list.drmFormatModifierCount) return 0;
    VkDrmFormatModifierPropertiesEXT *props = calloc(list.drmFormatModifierCount, sizeof(*props));
    if (!props) return 0;
    list.pDrmFormatModifierProperties = props;
    g_vk.GetPhysicalDeviceFormatProperties2(g_pd, fmt, &fp);

    int n = 0;
    for (uint32_t i = 0; i < list.drmFormatModifierCount; i++) {
        uint64_t m = props[i].drmFormatModifier;
        const char *why = NULL;
        if (m != VKP_MOD_LINEAR && m != VKP_MOD_QCOM_COMPRESSED) why = "unknown layout";
        else if (props[i].drmFormatModifierPlaneCount != 1) why = "not single-plane";
        else if (!(props[i].drmFormatModifierTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT)) why = "no blit source";
        else if (!modifier_importable(fmt, m, VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) why = "not importable as a dma-buf";
        if (why) {
            LOGI("dmabuf: %c%c%c%c %s reported by the driver but not advertised: %s",
                 drm_format & 0xff, (drm_format >> 8) & 0xff, (drm_format >> 16) & 0xff,
                 (drm_format >> 24) & 0xff, vkp_modifier_name(m), why);
            continue;
        }
        if (n < max) out[n++] = m;
    }
    free(props);
    return n;
}

struct vkp_image *vkp_image_from_dmabuf(int fd, uint32_t drm_format, uint64_t modifier, int w, int h,
                                        uint32_t stride, uint32_t offset) {
    return vkp_image_import_dmabuf(fd, drm_format, modifier, w, h, stride, offset, 0);
}

static int foreign_image(const struct vkp_image *img) {
    return vkp_linear_dmabuf_foreign_image(img->dmabuf, img->staged);
}

/* Return client sources to FOREIGN after their final read. The consuming paths
 * wait for our fence before Wayland can release an ordinary dma-buf or an
 * android_wlegl AHardwareBuffer. Producer-fence synchronization is separate from
 * these image-layout and ownership transfers. */
static void release_external_client_image(VkCommandBuffer cmd, struct vkp_image *img) {
    struct vkp_external_client_barrier_pair pair;
    if (!img || !vkp_external_client_barrier_pair(
                    img->image, g_qfam, foreign_image(img), img->blit_dst, &pair))
        return;
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, NULL, 0, NULL, 1, &pair.release);
}

static void release_external_client_draws(VkCommandBuffer cmd, const struct vkp_draw *draws, int count) {
    for (int i = 0; i < count; i++) {
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == draws[i].img) { seen = 1; break; }
        if (!seen) release_external_client_image(cmd, draws[i].img);
    }
}

static void acquire_external_client_draws(VkCommandBuffer cmd, const struct vkp_draw *draws, int count) {
    for (int i = 0; i < count; i++) {
        struct vkp_external_client_barrier_pair pair;
        const struct vkp_image *img = draws[i].img;
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == img) { seen = 1; break; }
        if (seen || !img || !vkp_external_client_barrier_pair(img->image, g_qfam, foreign_image(img), img->blit_dst, &pair))
            continue;
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 0, NULL, 0, NULL, 1, &pair.acquire);
    }
}

static void stage_linear_dmabuf(VkCommandBuffer cmd, const struct vkp_image *img) {
    if (!img || !img->linear_buf) return;
    const VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkBufferMemoryBarrier acquire = vkp_linear_dmabuf_ownership(img->linear_buf, g_qfam, VK_ACCESS_TRANSFER_READ_BIT, 1);
    VkImageMemoryBarrier write = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img->image, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                            0, NULL, 1, &acquire, 1, &write);
    g_vk.CmdCopyBufferToImage(cmd, img->linear_buf, img->image, VK_IMAGE_LAYOUT_GENERAL, 1, &img->linear_copy);
    VkBufferMemoryBarrier release = vkp_linear_dmabuf_ownership(img->linear_buf, g_qfam, VK_ACCESS_TRANSFER_READ_BIT, 0);
    VkImageMemoryBarrier read = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img->image, .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                            0, NULL, 1, &release, 1, &read);
}

static void stage_linear_dmabufs(VkCommandBuffer cmd, const struct vkp_draw *draws, int count) {
    for (int i = 0; i < count; i++) {
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == draws[i].img) { seen = 1; break; }
        if (!seen) stage_linear_dmabuf(cmd, draws[i].img);
    }
}

int vkp_image_is_dmabuf(const struct vkp_image *img) {
    return img && vkp_is_external_client_image(img->dmabuf, img->blit_dst);
}

int vkp_android_buffer_supported(void) {
    return dev_init() == 0 && g_ahb_properties != NULL;
}

struct vkp_image *vkp_image_from_android_buffer(AHardwareBuffer *buffer) {
    if (!buffer || !vkp_android_buffer_supported()) return NULL;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(buffer, &desc);
    if (!desc.width || !desc.height || desc.layers != 1 ||
        (desc.usage & (AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT | AHARDWAREBUFFER_USAGE_GPU_MIPMAP_COMPLETE)) ||
        !(desc.usage & AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE)) return NULL;
    VkAndroidHardwareBufferFormatPropertiesANDROID format = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
    VkAndroidHardwareBufferPropertiesANDROID props = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, .pNext = &format};
    VkResult result = g_ahb_properties(g_dev, buffer, &props);
    if (result != VK_SUCCESS ||
        (format.format != VK_FORMAT_R8G8B8A8_UNORM && format.format != VK_FORMAT_R8G8B8A8_SRGB &&
         format.format != VK_FORMAT_B8G8R8A8_UNORM && format.format != VK_FORMAT_B8G8R8A8_SRGB) ||
        !props.memoryTypeBits ||
        !(format.formatFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT)) {
        LOGE("android_wlegl: unsupported Android buffer import (%s, format %d)",
             vk_result_name(result), format.format);
        return NULL;
    }
    struct vkp_image *img = calloc(1, sizeof(*img));
    if (!img) return NULL;
    img->w = (int)desc.width; img->h = (int)desc.height;
    img->fmt = format.format; img->dmabuf = 1;
    const VkFormatFeatureFlags sampled = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                                         VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
    img->sampled = (format.formatFeatures & sampled) == sampled;
    VkExternalMemoryImageCreateInfo external = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID};
    VkImageCreateInfo create = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &external,
        .imageType = VK_IMAGE_TYPE_2D, .format = img->fmt,
        .extent = {desc.width, desc.height, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | (img->sampled ? VK_IMAGE_USAGE_SAMPLED_BIT : 0),
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    result = g_vk.CreateImage(g_dev, &create, NULL, &img->image);
    if (result != VK_SUCCESS) goto fail;
    /* AHB image requirements are not queryable before binding. The AHB query supplies them. */
    uint32_t memory_type = 0;
    while (!(props.memoryTypeBits & (1u << memory_type))) memory_type++;
    VkImportAndroidHardwareBufferInfoANDROID import = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .buffer = buffer};
    VkMemoryDedicatedAllocateInfo dedicated = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
        .pNext = &import, .image = img->image};
    VkMemoryAllocateInfo allocate = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &dedicated,
        .allocationSize = props.allocationSize, .memoryTypeIndex = memory_type};
    result = g_vk.AllocateMemory(g_dev, &allocate, NULL, &img->mem);
    if (result != VK_SUCCESS) goto fail;
    result = g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);
    if (result != VK_SUCCESS) goto fail;
    AHardwareBuffer_acquire(buffer);
    img->android_buffer = buffer;
    img->source_type = VKP_IMAGE_SOURCE_AHB_WLEGL;
    image_register(img);
    return img;
fail:
    LOGE("android_wlegl: Vulkan buffer import failed: %s", vk_result_name(result));
    vkp_image_destroy(img);
    return NULL;
}

static int optimal_sampled(VkFormat fmt) {
    if (!g_vk.GetPhysicalDeviceFormatProperties2) return 0;
    VkFormatProperties2 fp = {.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2};
    g_vk.GetPhysicalDeviceFormatProperties2(g_pd, fmt, &fp);
    const VkFormatFeatureFlags need = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                                      VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
    return (fp.formatProperties.optimalTilingFeatures & need) == need;
}

static void destroy_image_objects(struct vkp_image *img) {
    if (img->map && g_dev && g_vk.UnmapMemory && img->mem && g_dev_state != -2 && g_dev_state != -3)
        g_vk.UnmapMemory(g_dev, img->mem);
    img->map = NULL;
    if (img->image) g_vk.DestroyImage(g_dev, img->image, NULL);
    if (img->mem) g_vk.FreeMemory(g_dev, img->mem, NULL);
    if (img->linear_buf) g_vk.DestroyBuffer(g_dev, img->linear_buf, NULL);
    if (img->linear_mem) g_vk.FreeMemory(g_dev, img->linear_mem, NULL);
    img->image = VK_NULL_HANDLE; img->mem = VK_NULL_HANDLE;
    img->linear_buf = VK_NULL_HANDLE; img->linear_mem = VK_NULL_HANDLE;
    img->staged = 0; img->in_general = 0;
}

static void close_refused_import_fd(int dupfd, int fd) {
    if (vkp_fds_name_same_file(dupfd, fd)) close(dupfd);
    else droiddeck_log("error", "dmabuf: the driver closed the descriptor of an import it refused");
}

static int import_linear_dmabuf(struct vkp_image *img, int fd, const VkBufferImageCopy *copy, VkDeviceSize need) {
    int dupfd = dup(fd);
    if (dupfd < 0) return -1;
    VkDeviceSize size = need;
    off_t end = lseek(dupfd, 0, SEEK_END);
    if (end > 0 && (VkDeviceSize)end >= need) size = (VkDeviceSize)end;
    lseek(dupfd, 0, SEEK_SET);
    if (end > 0 && (VkDeviceSize)end < need) {
        LOGE("dmabuf: the linear %dx%d buffer holds %lld bytes, its row pitch needs %llu", img->w, img->h,
             (long long)end, (unsigned long long)need);
        close(dupfd);
        return -1;
    }
    VkExternalMemoryBufferCreateInfo ext = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT};
    VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .pNext = &ext, .size = size,
                              .usage = img->blit_dst ? VK_BUFFER_USAGE_TRANSFER_DST_BIT : VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                              .sharingMode = VK_SHARING_MODE_EXCLUSIVE};
    VkResult r = g_vk.CreateBuffer(g_dev, &bci, NULL, &img->linear_buf);
    if (r != VK_SUCCESS) goto fail;
    uint32_t allowed = 0xffffffff;
    if (g_vk.GetMemoryFdPropertiesKHR) {
        VkMemoryFdPropertiesKHR fp = {.sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR};
        if (g_vk.GetMemoryFdPropertiesKHR(g_dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
                                          dupfd, &fp) == VK_SUCCESS)
            allowed = fp.memoryTypeBits;
    }
    VkMemoryRequirements breq;
    g_vk.GetBufferMemoryRequirements(g_dev, img->linear_buf, &breq);
    int bidx = memory_type(breq.memoryTypeBits & allowed, 0);
    r = VK_ERROR_FORMAT_NOT_SUPPORTED;
    if (bidx < 0) goto fail;
    VkImportMemoryFdInfoKHR imp = {.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
                                   .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, .fd = dupfd};
    VkMemoryDedicatedAllocateInfo ded = {.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                                         .pNext = &imp, .buffer = img->linear_buf};
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &ded,
                                .allocationSize = breq.size, .memoryTypeIndex = (uint32_t)bidx};
    r = g_vk.AllocateMemory(g_dev, &mai, NULL, &img->linear_mem);
    if (r != VK_SUCCESS) goto fail;
    dupfd = -1;
    r = g_vk.BindBufferMemory(g_dev, img->linear_buf, img->linear_mem, 0);
    if (r != VK_SUCCESS) goto fail;

    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = img->fmt,
        .extent = {(uint32_t)img->w, (uint32_t)img->h, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
                 (img->sampled ? VK_IMAGE_USAGE_SAMPLED_BIT : 0),
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    r = g_vk.CreateImage(g_dev, &ici, NULL, &img->image);
    if (r != VK_SUCCESS) goto fail;
    VkMemoryRequirements ireq;
    g_vk.GetImageMemoryRequirements(g_dev, img->image, &ireq);
    int iidx = memory_type(ireq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (iidx < 0) iidx = memory_type(ireq.memoryTypeBits, 0);
    r = VK_ERROR_FORMAT_NOT_SUPPORTED;
    if (iidx < 0) goto fail;
    VkMemoryAllocateInfo iai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                .allocationSize = ireq.size, .memoryTypeIndex = (uint32_t)iidx};
    r = g_vk.AllocateMemory(g_dev, &iai, NULL, &img->mem);
    if (r != VK_SUCCESS) goto fail;
    r = g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);
    if (r != VK_SUCCESS) goto fail;
    img->linear_copy = *copy;
    img->staged = 1;
    img->in_general = 1;
    return 0;
fail:
    LOGE("dmabuf: %s the linear %dx%d buffer at its row pitch failed (%s)",
         img->blit_dst ? "writing" : "reading", img->w, img->h, vk_result_name(r));
    if (dupfd >= 0) close_refused_import_fd(dupfd, fd);
    destroy_image_objects(img);
    return -1;
}

static int dmabuf_storage_supported(VkFormat fmt, uint64_t modifier) {
    if (!g_drm_modifiers || !g_vk.GetPhysicalDeviceFormatProperties2) return 0;
    VkDrmFormatModifierPropertiesListEXT list = {
        .sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT};
    VkFormatProperties2 fp = {.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &list};
    g_vk.GetPhysicalDeviceFormatProperties2(g_pd, fmt, &fp);
    if (!list.drmFormatModifierCount) return 0;
    VkDrmFormatModifierPropertiesEXT *props = calloc(list.drmFormatModifierCount, sizeof(*props));
    if (!props) return 0;
    list.pDrmFormatModifierProperties = props;
    g_vk.GetPhysicalDeviceFormatProperties2(g_pd, fmt, &fp);
    int ok = 0;
    for (uint32_t i = 0; i < list.drmFormatModifierCount; i++) {
        if (props[i].drmFormatModifier == modifier) {
            ok = (props[i].drmFormatModifierTilingFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
            break;
        }
    }
    free(props);
    if (!ok) return 0;
    return modifier_importable(fmt, modifier, VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_STORAGE_BIT);
}

struct vkp_image *vkp_image_import_dmabuf(int fd, uint32_t drm_format, uint64_t modifier, int w, int h,
                                          uint32_t stride, uint32_t offset, int as_blit_dst) {
    if (modifier == MOD_INVALID || w <= 0 || h <= 0) return NULL;
    if (dev_init() != 0) return NULL;
    if (as_blit_dst && !vkp_dmabuf_layout_describable(g_drm_modifiers, modifier)) {
        LOGE("layer: the driver has no VK_EXT_image_drm_format_modifier to lay out the %s %dx%d dma-buf",
             vkp_modifier_name(modifier), w, h);
        return NULL;
    }

    const VkFormat format = drm_to_vk(drm_format);
    const int padded_target = as_blit_dst &&
                              vkp_padded_linear_target_needs_layout(g_drm_modifiers, modifier, format, w, stride, offset);
    if (padded_target && !g_vk.CmdCopyImageToBuffer) return NULL;

    struct vkp_image *img = calloc(1, sizeof(*img));
    if (!img) return NULL;
    img->w = w; img->h = h; img->dmabuf = 1; img->blit_dst = as_blit_dst ? 1 : 0;
    img->fmt = format;
    const int through_buffer = padded_target || vkp_linear_dmabuf_through_buffer(g_drm_modifiers, modifier, as_blit_dst);
    const VkImageUsageFlags sampled_usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    const int modifier_sampled = !as_blit_dst && g_drm_modifiers && g_vk.GetPhysicalDeviceImageFormatProperties2 &&
                                 modifier_importable(img->fmt, modifier, sampled_usage);
    img->sampled = !as_blit_dst && (through_buffer ? optimal_sampled(img->fmt) : modifier_sampled);
    /* Each new format/modifier/size a client hands over, once, for the graphics report: a colour
     * or swizzle mismatch on a non-Adreno driver shows up as the pair it arrived as. */
    {
        static struct { uint32_t fmt; uint64_t mod; int w, h; } seen[32];
        static int nseen;
        int known = 0;
        for (int i = 0; i < nseen; i++)
            if (seen[i].fmt == drm_format && seen[i].mod == modifier && seen[i].w == w && seen[i].h == h) known = 1;
        if (!known && nseen < 32) {
            seen[nseen].fmt = drm_format; seen[nseen].mod = modifier; seen[nseen].w = w; seen[nseen].h = h; nseen++;
            droiddeck_log("gpu", "dmabuf import: %c%c%c%c %s %dx%d stride %u offset %u -> vk format %d, %s%s%s",
                          drm_format & 0xff, (drm_format >> 8) & 0xff, (drm_format >> 16) & 0xff, (drm_format >> 24) & 0xff,
                          vkp_modifier_name(modifier), w, h, stride, offset, (int)img->fmt,
                          img->sampled ? "sampled" : "copied", as_blit_dst ? ", blit target" : "",
                          through_buffer ? ", trying a copy at its row pitch (no VK_EXT_image_drm_format_modifier)" : "");
        }
    }

    /* Venus reports a row pitch of 0 for gamescope's 1x1 root buffer, and a zero pitch fails
     * vkCreateImage, which left the whole window unshown (David Cimo). One packed, 64-byte aligned
     * row is what a linear buffer that small holds. */
    if (stride == 0 && modifier == 0) stride = ((uint32_t)w * 4 + 63) & ~63u;
    if (through_buffer) {
        VkBufferImageCopy linear_copy;
        const VkDeviceSize linear_size = vkp_linear_dmabuf_copy(img->fmt, w, h, stride, offset, &linear_copy);
        if (linear_size && import_linear_dmabuf(img, fd, &linear_copy, linear_size) == 0) {
            if (padded_target) droiddeck_log("gpu", "linear layer target %dx%d writes at pitch %u via DMA-BUF",
                                            w, h, stride);
            image_track_dmabuf(img, fd, drm_format, modifier, stride, offset);
            return img;
        }
        if (padded_target) { free(img); return NULL; }
        img->sampled = modifier_sampled;
    }
    VkSubresourceLayout plane = {.offset = offset, .rowPitch = stride};
    VkImageDrmFormatModifierExplicitCreateInfoEXT modInfo = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT,
        .drmFormatModifier = modifier, .drmFormatModifierPlaneCount = 1, .pPlaneLayouts = &plane};
    VkExternalMemoryImageCreateInfo extImg = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, .pNext = &modInfo,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT};
    const int want_storage = as_blit_dst && dmabuf_storage_supported(img->fmt, modifier);
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &extImg,
        .imageType = VK_IMAGE_TYPE_2D, .format = img->fmt, .extent = {(uint32_t)w, (uint32_t)h, 1},
        .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT,
        .usage = as_blit_dst ? (VK_IMAGE_USAGE_TRANSFER_DST_BIT | (want_storage ? VK_IMAGE_USAGE_STORAGE_BIT : 0))
                 : img->sampled ? sampled_usage : VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    VkResult cr = g_vk.CreateImage(g_dev, &ici, NULL, &img->image);
    if (cr != VK_SUCCESS && want_storage) {
        ici.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        cr = g_vk.CreateImage(g_dev, &ici, NULL, &img->image);
    } else if (cr == VK_SUCCESS && want_storage) {
        img->storage_ok = 1;
    }
    if (cr != VK_SUCCESS) {
        LOGE("%s: vkCreateImage(%s, %dx%d, pitch %u, offset %u) -> %s%s", as_blit_dst ? "layer" : "dmabuf",
             vkp_modifier_name(modifier), w, h, stride, offset, vk_result_name(cr),
             (!as_blit_dst && modifier == VKP_MOD_QCOM_COMPRESSED)
                 ? ": the game's UBWC layout was refused; DROIDDECK_WAYLAND_UBWC=0 forces linear buffers" : "");
        free(img); return NULL;
    }

    int dupfd = dup(fd);
    if (dupfd < 0) { g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return NULL; }
    uint32_t allowed = 0xffffffff;
    if (g_vk.GetMemoryFdPropertiesKHR) {
        VkMemoryFdPropertiesKHR fp = {.sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR};
        if (g_vk.GetMemoryFdPropertiesKHR(g_dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
                                          dupfd, &fp) == VK_SUCCESS)
            allowed = fp.memoryTypeBits;
    }
    VkMemoryRequirements req;
    g_vk.GetImageMemoryRequirements(g_dev, img->image, &req);
    uint32_t bits = req.memoryTypeBits & allowed;
    int idx = -1;
    for (int i = 0; i < 32; i++) if (bits & (1u << i)) { idx = i; break; }
    if (idx < 0) {
        LOGE("%s: no memory type can import the %s dma-buf (image types %#x, fd types %#x)",
             as_blit_dst ? "layer" : "dmabuf", vkp_modifier_name(modifier), req.memoryTypeBits, allowed);
        g_vk.DestroyImage(g_dev, img->image, NULL); close(dupfd); free(img); return NULL;
    }

    VkImportMemoryFdInfoKHR imp = {.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
                                   .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
                                   .fd = dupfd};
    VkMemoryDedicatedAllocateInfo ded = {.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                                         .pNext = &imp, .image = img->image};
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &ded,
                                .allocationSize = req.size, .memoryTypeIndex = (uint32_t)idx};
    VkResult mr = g_vk.AllocateMemory(g_dev, &mai, NULL, &img->mem);
    if (mr != VK_SUCCESS) {
        LOGE("%s: importing the %s dma-buf (%dx%d, pitch %u, offset %u, %llu bytes, memory type %d of image types "
             "%#x & fd types %#x) -> %s", as_blit_dst ? "layer" : "dmabuf", vkp_modifier_name(modifier), w, h,
             stride, offset, (unsigned long long)req.size, idx, req.memoryTypeBits, allowed, vk_result_name(mr));
        g_vk.DestroyImage(g_dev, img->image, NULL); close_refused_import_fd(dupfd, fd); free(img); return NULL;
    }
    VkResult br = g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);
    if (br != VK_SUCCESS) {
        LOGE("%s: vkBindImageMemory(%s dma-buf) -> %s", as_blit_dst ? "layer" : "dmabuf",
             vkp_modifier_name(modifier), vk_result_name(br));
        g_vk.FreeMemory(g_dev, img->mem, NULL); g_vk.DestroyImage(g_dev, img->image, NULL);
        free(img); return NULL;
    }
    image_track_dmabuf(img, fd, drm_format, modifier, stride, offset);
    return img;
}

void vkp_wait_idle(void) {
    if (g_dev_state == 1 && g_dev && g_vk.DeviceWaitIdle) g_vk.DeviceWaitIdle(g_dev);
}

struct vkp_image *vkp_image_from_ahb(AHardwareBuffer *ahb) {
    if (!ahb || dev_init() != 0) return NULL;
    if (!g_ahb_import || !g_vk.GetAndroidHardwareBufferPropertiesANDROID) {
        static int said;
        if (!said) { said = 1; LOGE("ahb: the driver cannot import AHardwareBuffers (VK_ANDROID_external_memory_android_hardware_buffer)"); }
        return NULL;
    }
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(ahb, &desc);
    VkAndroidHardwareBufferFormatPropertiesANDROID fp = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
    VkAndroidHardwareBufferPropertiesANDROID props = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, .pNext = &fp};
    VkResult pr = g_vk.GetAndroidHardwareBufferPropertiesANDROID(g_dev, ahb, &props);
    if (pr != VK_SUCCESS || fp.format == VK_FORMAT_UNDEFINED) {
        LOGE("ahb: %ux%u format %u: properties %s, Vulkan format %d", desc.width, desc.height, desc.format,
             vk_result_name(pr), (int)fp.format);
        return NULL;
    }
    struct vkp_image *img = calloc(1, sizeof(*img));
    if (!img) return NULL;
    img->w = (int)desc.width; img->h = (int)desc.height; img->dmabuf = 1; img->fmt = fp.format; img->sampled = 1;
    VkExternalMemoryImageCreateInfo ext = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID};
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &ext,
        .imageType = VK_IMAGE_TYPE_2D, .format = fp.format, .extent = {desc.width, desc.height, 1},
        .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    VkResult cr = g_vk.CreateImage(g_dev, &ici, NULL, &img->image);
    if (cr != VK_SUCCESS) { LOGE("ahb: vkCreateImage %ux%u -> %s", desc.width, desc.height, vk_result_name(cr)); free(img); return NULL; }
    int idx = -1;
    for (int i = 0; i < 32; i++) if (props.memoryTypeBits & (1u << i)) { idx = i; break; }
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .buffer = ahb};
    VkMemoryDedicatedAllocateInfo ded = {.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                                         .pNext = &imp, .image = img->image};
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &ded,
                                .allocationSize = props.allocationSize, .memoryTypeIndex = (uint32_t)(idx < 0 ? 0 : idx)};
    VkResult mr = idx < 0 ? VK_ERROR_FEATURE_NOT_PRESENT : g_vk.AllocateMemory(g_dev, &mai, NULL, &img->mem);
    if (mr != VK_SUCCESS || g_vk.BindImageMemory(g_dev, img->image, img->mem, 0) != VK_SUCCESS) {
        LOGE("ahb: importing %ux%u -> %s", desc.width, desc.height, vk_result_name(mr));
        if (img->mem) g_vk.FreeMemory(g_dev, img->mem, NULL);
        g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return NULL;
    }
    image_track_ahb(img, ahb, VKP_IMAGE_SOURCE_AHB_SOURCE);
    return img;
}

int vkp_can_import_ahb(void) {
    return dev_init() == 0 && g_vendor_id != VKP_VENDOR_QUALCOMM && !g_library_name && g_ahb_import &&
           g_vk.GetAndroidHardwareBufferPropertiesANDROID;
}

struct vkp_image *vkp_image_import_ahb(struct AHardwareBuffer *ahb, char *info, size_t info_n) {
    if (info && info_n) info[0] = 0;
    if (!ahb || !vkp_can_import_ahb()) return NULL;
    AHardwareBuffer_Desc d;
    AHardwareBuffer_describe(ahb, &d);
    VkAndroidHardwareBufferFormatPropertiesANDROID fp = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
    VkAndroidHardwareBufferPropertiesANDROID hp = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, .pNext = &fp};
    VkResult pr = g_vk.GetAndroidHardwareBufferPropertiesANDROID(g_dev, ahb, &hp);
    if (pr != VK_SUCCESS) {
        LOGE("layer: vkGetAndroidHardwareBufferPropertiesANDROID(%ux%u, AHB format %#x, usage %#llx) -> %s", d.width,
             d.height, d.format, (unsigned long long)d.usage, vk_result_name(pr));
        return NULL;
    }
    if (fp.format == VK_FORMAT_UNDEFINED) {
        LOGE("layer: the driver reports the %ux%u AHB (format %#x) as external format %#llx only: no blit target",
             d.width, d.height, d.format, (unsigned long long)fp.externalFormat);
        return NULL;
    }
    const VkImageUsageFlags usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    int want_storage = (fp.formatFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
    if (g_vk.GetPhysicalDeviceImageFormatProperties2) {
        VkPhysicalDeviceExternalImageFormatInfo ext = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO,
            .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID};
        VkPhysicalDeviceImageFormatInfo2 qi = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, .pNext = &ext, .format = fp.format,
            .type = VK_IMAGE_TYPE_2D, .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = usage};
        VkExternalImageFormatProperties extp = {.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES};
        VkImageFormatProperties2 ip = {.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2, .pNext = &extp};
        VkResult qr = g_vk.GetPhysicalDeviceImageFormatProperties2(g_pd, &qi, &ip);
        if (qr != VK_SUCCESS ||
            !(extp.externalMemoryProperties.externalMemoryFeatures & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT)) {
            LOGE("layer: VkFormat %d as an imported AHB blit target is not supported (%s, external features %#x)",
                 (int)fp.format, vk_result_name(qr), extp.externalMemoryProperties.externalMemoryFeatures);
            return NULL;
        }
        if (want_storage) {
            qi.usage = usage | VK_IMAGE_USAGE_STORAGE_BIT;
            extp.externalMemoryProperties.externalMemoryFeatures = 0;
            qr = g_vk.GetPhysicalDeviceImageFormatProperties2(g_pd, &qi, &ip);
            want_storage = qr == VK_SUCCESS &&
                           (extp.externalMemoryProperties.externalMemoryFeatures &
                            VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) != 0;
        }
    }

    struct vkp_image *img = calloc(1, sizeof(*img));
    if (!img) return NULL;
    img->w = (int)d.width; img->h = (int)d.height;
    img->dmabuf = 1; img->blit_dst = 1;
    img->fmt = fp.format;
    VkExternalMemoryImageCreateInfo extImg = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID};
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &extImg,
        .imageType = VK_IMAGE_TYPE_2D, .format = fp.format, .extent = {d.width, d.height, 1},
        .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = usage | (want_storage ? VK_IMAGE_USAGE_STORAGE_BIT : 0),
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    VkResult cr = g_vk.CreateImage(g_dev, &ici, NULL, &img->image);
    if (cr != VK_SUCCESS && want_storage) {
        ici.usage = usage;
        cr = g_vk.CreateImage(g_dev, &ici, NULL, &img->image);
    } else if (cr == VK_SUCCESS && want_storage) {
        img->storage_ok = 1;
    }
    if (cr != VK_SUCCESS) {
        LOGE("layer: vkCreateImage(AHB %ux%u, VkFormat %d) -> %s", d.width, d.height, (int)fp.format,
             vk_result_name(cr));
        free(img); return NULL;
    }
    int idx = -1;
    for (int i = 0; i < 32; i++) if (hp.memoryTypeBits & (1u << i)) { idx = i; break; }
    if (idx < 0) {
        LOGE("layer: no memory type can import the %ux%u AHB (memoryTypeBits 0)", d.width, d.height);
        g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return NULL;
    }
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .buffer = ahb};
    VkMemoryDedicatedAllocateInfo ded = {.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
                                         .pNext = &imp, .image = img->image};
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &ded,
                                .allocationSize = hp.allocationSize, .memoryTypeIndex = (uint32_t)idx};
    VkResult mr = g_vk.AllocateMemory(g_dev, &mai, NULL, &img->mem);
    if (mr != VK_SUCCESS) {
        LOGE("layer: importing the %ux%u AHB (VkFormat %d, %llu bytes, memory type %d of memoryTypeBits %#x) -> %s",
             d.width, d.height, (int)fp.format, (unsigned long long)hp.allocationSize, idx, hp.memoryTypeBits,
             vk_result_name(mr));
        g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return NULL;
    }
    VkResult br = g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);
    if (br != VK_SUCCESS) {
        LOGE("layer: vkBindImageMemory(AHB) -> %s", vk_result_name(br));
        g_vk.FreeMemory(g_dev, img->mem, NULL); g_vk.DestroyImage(g_dev, img->image, NULL);
        free(img); return NULL;
    }
    if (info && info_n)
        snprintf(info, info_n, "VkFormat %d, %llu bytes, memory type %d of memoryTypeBits %#x", (int)fp.format,
                 (unsigned long long)hp.allocationSize, idx, hp.memoryTypeBits);
    image_track_ahb(img, ahb, VKP_IMAGE_SOURCE_AHB_TARGET);
    return img;
}

static int shm_sampled(void) {
    static int known;
    if (!known) {
        const VkFormatFeatureFlags need = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
                                          VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
        VkFormatProperties2 fp = {.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2};
        if (g_vk.GetPhysicalDeviceFormatProperties2)
            g_vk.GetPhysicalDeviceFormatProperties2(g_pd, VK_FORMAT_B8G8R8A8_UNORM, &fp);
        known = (fp.formatProperties.linearTilingFeatures & need) == need ? 1 : -1;
    }
    return known == 1;
}

struct vkp_image *vkp_image_create_shm(int w, int h) {
    if (w <= 0 || h <= 0 || dev_init() != 0) return NULL;

    struct vkp_image *img = calloc(1, sizeof(*img));
    if (!img) return NULL;
    img->w = w; img->h = h;
    img->fmt = VK_FORMAT_B8G8R8A8_UNORM;
    img->sampled = shm_sampled();

    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
        .format = img->fmt, .extent = {w, h, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_LINEAR,
        .usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | (img->sampled ? VK_IMAGE_USAGE_SAMPLED_BIT : 0),
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_PREINITIALIZED};
    if (g_vk.CreateImage(g_dev, &ici, NULL, &img->image) != VK_SUCCESS) { free(img); return NULL; }

    VkMemoryRequirements req;
    g_vk.GetImageMemoryRequirements(g_dev, img->image, &req);
    int idx = memory_type(req.memoryTypeBits,
                          VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                .allocationSize = req.size, .memoryTypeIndex = (uint32_t)idx};
    if (idx < 0 || g_vk.AllocateMemory(g_dev, &mai, NULL, &img->mem) != VK_SUCCESS) {
        g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return NULL;
    }
    g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);

    VkImageSubresource subr = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0};
    VkSubresourceLayout lay;
    g_vk.GetImageSubresourceLayout(g_dev, img->image, &subr, &lay);
    img->offset = lay.offset;
    img->row_pitch = lay.rowPitch;
    if (g_vk.MapMemory(g_dev, img->mem, 0, req.size, 0, &img->map) != VK_SUCCESS) {
        vkp_image_destroy(img); return NULL;
    }
    img->source_type = VKP_IMAGE_SOURCE_SHM;
    image_register(img);
    return img;
}

void vkp_image_upload_shm(struct vkp_image *img, const void *data, int stride) {
    if (!img || !data || img->w <= 0 || img->h <= 0 || stride <= 0 ||
        (size_t)img->w > SIZE_MAX / 4)
        return;

    const size_t full_rowbytes = (size_t)img->w * 4;
    size_t rowbytes = full_rowbytes;
    if ((size_t)stride < rowbytes) rowbytes = (size_t)stride;

    if (img->source_type == VKP_IMAGE_SOURCE_SHM && !img->recovery_pixels) {
        if ((size_t)img->h <= SIZE_MAX / full_rowbytes) {
            const size_t bytes = full_rowbytes * (size_t)img->h;
            img->recovery_pixels = calloc(1, bytes);
        }
        if (!img->recovery_pixels) img->source_type = VKP_IMAGE_SOURCE_NONE;
    }
    if (img->source_type == VKP_IMAGE_SOURCE_SHM && img->recovery_pixels) {
        for (int y = 0; y < img->h; y++)
            memcpy(img->recovery_pixels + (size_t)y * full_rowbytes,
                   (const uint8_t *)data + (size_t)y * stride, rowbytes);
    }

    if (g_dev_state != 1 || !img->map) return;
    for (int y = 0; y < img->h; y++)
        memcpy((uint8_t *)img->map + img->offset + (size_t)y * img->row_pitch,
               (const uint8_t *)data + (size_t)y * stride, rowbytes);
}

static void drop_storage_view(int i) {
    if (g_storage_views[i].view && g_dev && g_vk.DestroyImageView) {
        /* The driver may give the next view this handle: a binding the engine kept for it would draw into the freed image. */
        vkp_framegen_forget_views();
        g_vk.DestroyImageView(g_dev, g_storage_views[i].view, NULL);
    }
    g_storage_views[i].owner = NULL;
    g_storage_views[i].image = VK_NULL_HANDLE;
    g_storage_views[i].view = VK_NULL_HANDLE;
}

static void forget_storage_view(struct vkp_image *img) {
    if (!img || g_dev_state == -3) return;
    for (int i = 0; i < VKP_STORAGE_VIEWS_MAX; i++)
        if (g_storage_views[i].owner == img) drop_storage_view(i);
}

static void clear_storage_views(void) {
    for (int i = 0; i < VKP_STORAGE_VIEWS_MAX; i++) drop_storage_view(i);
}

void vkp_image_forget_storage_view(struct vkp_image *img) {
    if (!img) return;
    vkp_queue_settle();
    forget_storage_view(img);
}

VkImageView vkp_image_storage_view(struct vkp_image *img) {
    if (!img || !img->storage_ok || !img->image || img->staged ||
        g_dev_state != 1 || !g_dev || !g_vk.CreateImageView)
        return VK_NULL_HANDLE;
    int empty = -1;
    for (int i = 0; i < VKP_STORAGE_VIEWS_MAX; i++) {
        if (g_storage_views[i].owner == img) {
            if (g_storage_views[i].image == img->image && g_storage_views[i].view)
                return g_storage_views[i].view;
            vkp_queue_settle();
            drop_storage_view(i);
        }
        if (empty < 0 && !g_storage_views[i].owner) empty = i;
    }
    if (empty < 0) return VK_NULL_HANDLE;
    VkImageViewCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = img->image,
        .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = img->fmt != VK_FORMAT_UNDEFINED ? img->fmt : SCENE_FMT,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
    VkImageView view = VK_NULL_HANDLE;
    if (g_vk.CreateImageView(g_dev, &ci, NULL, &view) != VK_SUCCESS || !view)
        return VK_NULL_HANDLE;
    g_storage_views[empty].owner = img;
    g_storage_views[empty].image = img->image;
    g_storage_views[empty].view = view;
    return view;
}

VkImage vkp_image_vk_handle(const struct vkp_image *img) {
    return img ? img->image : VK_NULL_HANDLE;
}

int vkp_image_width(const struct vkp_image *img) { return img ? img->w : 0; }
int vkp_image_height(const struct vkp_image *img) { return img ? img->h : 0; }
int vkp_image_mapped(const struct vkp_image *img) { return img && img->map != NULL; }

/* The shared-memory images the pass being recorded moves to GENERAL. They are there once its submission is accepted. */
static struct vkp_image *g_moved;
static void moved_add(struct vkp_image *img) {
    img->next_moved = g_moved;
    g_moved = img;
}

static void moved_submitted(void) {
    for (; g_moved; g_moved = g_moved->next_moved) g_moved->in_general = 1;
}
static void moved_forget(const struct vkp_image *img) {
    for (struct vkp_image **p = &g_moved; *p; p = &(*p)->next_moved)
        if (*p == img) { *p = img->next_moved; return; }
}

void vkp_image_destroy(struct vkp_image *img) {
    if (!img) return;
    moved_forget(img);
    vkp_queue_settle();
    if (g_dev_state == -3) return;
    if (g_dev) {
        blendp_forget_image(img->image);
        destroy_image_objects(img);
    }
    image_unregister(img);
    if (img->source_type == VKP_IMAGE_SOURCE_DMABUF && img->source_fd >= 0) close(img->source_fd);
    if (img->android_buffer) AHardwareBuffer_release(img->android_buffer);
    free(img->recovery_pixels);
    free(img);
}

static int map_draw(const struct vkp_draw *d, float kx, float ky, float off_x, float off_y,
                    float L, float T, float R, float B, VkImageBlit *blit) {
    float x0 = off_x + d->dx * kx, y0 = off_y + d->dy * ky;
    float x1 = off_x + (d->dx + d->dw) * kx, y1 = off_y + (d->dy + d->dh) * ky;
    float sx0 = d->sx, sy0 = d->sy, sx1 = d->sx + d->sw, sy1 = d->sy + d->sh;
    const float orig_x0 = x0, orig_y0 = y0;
    const float dst_w = x1 - x0, dst_h = y1 - y0;
    const float src_w = sx1 - sx0, src_h = sy1 - sy0;

    if (dst_w <= 0 || dst_h <= 0 || src_w <= 0 || src_h <= 0) return 0;
    if (x0 < L) { sx0 = d->sx + (L - orig_x0) / dst_w * src_w; x0 = L; }
    if (y0 < T) { sy0 = d->sy + (T - orig_y0) / dst_h * src_h; y0 = T; }
    if (x1 > R) { sx1 = d->sx + (R - orig_x0) / dst_w * src_w; x1 = R; }
    if (y1 > B) { sy1 = d->sy + (B - orig_y0) / dst_h * src_h; y1 = B; }

    int ix0 = (int)(x0 + 0.5f), iy0 = (int)(y0 + 0.5f), ix1 = (int)(x1 + 0.5f), iy1 = (int)(y1 + 0.5f);
    int isx0 = (int)sx0, isy0 = (int)sy0, isx1 = (int)(sx1 + 0.5f), isy1 = (int)(sy1 + 0.5f);
    if (isx0 < 0) isx0 = 0;
    if (isy0 < 0) isy0 = 0;
    if (isx1 > d->img->w) isx1 = d->img->w;
    if (isy1 > d->img->h) isy1 = d->img->h;
    if (ix1 <= ix0 || iy1 <= iy0 || isx1 <= isx0 || isy1 <= isy0) return 0;

    *blit = (VkImageBlit){.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                          .srcOffsets = {{isx0, isy0, 0}, {isx1, isy1, 1}},
                          .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                          .dstOffsets = {{ix0, iy0, 0}, {ix1, iy1, 1}}};
    return 1;
}

static int draw_to_blit(const struct vkp_draw *d, VkImageBlit *blit) {
    float R = (float)(g_map.rx + g_map.rw), B = (float)(g_map.ry + g_map.rh);
    if (R > (float)g_extent.width) R = (float)g_extent.width;
    if (B > (float)g_extent.height) B = (float)g_extent.height;
    return map_draw(d, g_map.kx, g_map.ky, g_map.off_x, g_map.off_y, (float)g_map.rx, (float)g_map.ry, R, B, blit);
}

static int draw_to_scene_blit(const struct vkp_draw *d, int scene_w, int scene_h, VkImageBlit *blit) {
    return map_draw(d, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, (float)scene_w, (float)scene_h, blit);
}

static int find_opaque_cover(const struct vkp_draw *draws, int n, int scene_w, int scene_h,
                             int to_scene, VkImageBlit *blit) {
    for (int i = n - 1; i >= 0; i--) {
        const struct vkp_draw *d = &draws[i];
        if (!d->img || d->blend || d->dx > 0 || d->dy > 0 || d->dx + d->dw < scene_w ||
            d->dy + d->dh < scene_h) continue;
        if (to_scene ? draw_to_scene_blit(d, scene_w, scene_h, blit) : draw_to_blit(d, blit))
            return 1;
    }

    enum { COVER_MAX_DRAWS = 64 };
    if (!to_scene || !draws || n < 2 || n > COVER_MAX_DRAWS || scene_w <= 0 || scene_h <= 0)
        return 0;

    int rects[COVER_MAX_DRAWS][4];
    int y_edges[2 * COVER_MAX_DRAWS + 2];
    int nr = 0, ny = 0;
    y_edges[ny++] = 0;
    y_edges[ny++] = scene_h;

    for (int i = 0; i < n; i++) {
        const struct vkp_draw *d = &draws[i];
        VkImageBlit candidate;
        if (!d->img || d->blend || !draw_to_scene_blit(d, scene_w, scene_h, &candidate))
            continue;

        int x0 = candidate.dstOffsets[0].x, y0 = candidate.dstOffsets[0].y;
        int x1 = candidate.dstOffsets[1].x, y1 = candidate.dstOffsets[1].y;
        if (x0 < 0) x0 = 0;
        if (y0 < 0) y0 = 0;
        if (x1 > scene_w) x1 = scene_w;
        if (y1 > scene_h) y1 = scene_h;
        if (x1 <= x0 || y1 <= y0) continue;

        rects[nr][0] = x0; rects[nr][1] = y0;
        rects[nr][2] = x1; rects[nr][3] = y1;
        nr++;
        y_edges[ny++] = y0;
        y_edges[ny++] = y1;
    }
    if (nr < 2) return 0;

    for (int i = 1; i < ny; i++) {
        int edge = y_edges[i], j = i;
        while (j > 0 && y_edges[j - 1] > edge) {
            y_edges[j] = y_edges[j - 1];
            j--;
        }
        y_edges[j] = edge;
    }

    for (int i = 0; i + 1 < ny; i++) {
        int y0 = y_edges[i], y1 = y_edges[i + 1];
        if (y0 == y1) continue;
        int x = 0;
        while (x < scene_w) {
            int right = x;
            for (int j = 0; j < nr; j++) {
                if (rects[j][1] <= y0 && rects[j][3] >= y1 &&
                    rects[j][0] <= x && rects[j][2] > right)
                    right = rects[j][2];
            }
            if (right == x) return 0;
            x = right;
        }
    }

    *blit = (VkImageBlit){
        .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .dstOffsets = {{0, 0, 0}, {scene_w, scene_h, 1}},
    };
    return 1;
}

/* The transition of a frame's shared-memory images has run on the GPU. */
static void shm_draws_in_general(const struct vkp_draw *draws, int count) {
    for (int i = 0; i < count; i++) {
        struct vkp_image *im = draws[i].img;
        if (im && !im->blit_dst && !foreign_image(im)) im->in_general = 1;
    }
}

int vkp_can_split_frame(void) { return g_split_fence != VK_NULL_HANDLE; }

/* The client images of the frame whose effects are being recorded. */
static const struct vkp_draw *g_effects_draws;
static int g_effects_draw_count;

int vkp_submit_recorded(VkCommandBuffer cmd) {
    const VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd};
    const VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                         .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    /* Each half returns the client images it takes: the other one may never be sent. */
    release_external_client_draws(cmd, g_effects_draws, g_effects_draw_count);
    if (g_vk.EndCommandBuffer(cmd) != VK_SUCCESS || !g_split_fence) return -1;
    g_vk.ResetFences(g_dev, 1, &g_split_fence);
    VkResult r = g_vk.QueueSubmit(g_queue, 1, &si, g_split_fence);
    if (r == VK_SUCCESS) r = timed_wait(g_split_fence, 1000000000ULL);
    if (r != VK_SUCCESS) {
        if (r == VK_ERROR_DEVICE_LOST) device_lost("split frame");
        return -1;
    }
    shm_draws_in_general(g_effects_draws, g_effects_draw_count);
    g_vk.ResetCommandBuffer(cmd, 0);
    if (g_vk.BeginCommandBuffer(cmd, &bi) != VK_SUCCESS) return -1;
    acquire_external_client_draws(cmd, g_effects_draws, g_effects_draw_count);
    return 0;
}

static VkImage run_effects(VkCommandBuffer cmd, const struct vkp_draw *draws, int n, VkImage scene, int w, int h,
                           int out_w, int out_h, int *rw, int *rh) {
    g_effects_draws = draws;
    g_effects_draw_count = n;
    const VkImage result = vkp_effects_run(cmd, scene, w, h, out_w, out_h, rw, rh);
    g_effects_draws = NULL;
    g_effects_draw_count = 0;
    return result;
}

int vkp_ahb_memory(void) { return g_ahb_import && g_vk.GetAndroidHardwareBufferPropertiesANDROID; }

static int scene_fully_replaced(const struct vkp_draw *draws, int n, int w, int h) {
    VkImageBlit blit;
    return find_opaque_cover(draws, n, w, h, 1, &blit) &&
           blit.dstOffsets[0].x == 0 && blit.dstOffsets[0].y == 0 &&
           blit.dstOffsets[1].x == w && blit.dstOffsets[1].y == h;
}

/* The NPU's work grows with the picture: in Auto mode a light filter runs on each image shown, a heavy one once
 * on the game's. The user can explicitly place the spatial upscaler before or after frame generation. */
static int upscale_after_generation(void) {
    const int order = vkp_effects_framegen_order();
    if (order == VKP_FX_FG_ORDER_BEFORE) return 0;
    if (order == VKP_FX_FG_ORDER_AFTER) return 1;
    return !vkp_framegen_lsfg_npu() || vkp_effects_light_upscaler();
}

static int effects_source_draw(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                               struct vkp_draw *out) {
    if (!draws) return 0;
    int opaque_above = 0;
    for (int i = n - 1; i >= 0; i--) {
        const struct vkp_draw *d = &draws[i];
        const struct vkp_image *im = d->img;
        if (!im || d->blend || d->dx != 0 || d->dy != 0 || d->dw != scene_w || d->dh != scene_h) {
            if (im && !d->blend && d->dw * d->dh > opaque_above) opaque_above = d->dw * d->dh;
            continue;
        }
        if (opaque_above > im->w * im->h) return 0;
        if (d->sx != 0 || d->sy != 0 || d->sw <= im->w - 1.0f || d->sw >= im->w + 1.0f ||
            d->sh <= im->h - 1.0f || d->sh >= im->h + 1.0f ||
            im->w <= 0 || im->h <= 0 || im->w > scene_w || im->h > scene_h ||
            (im->w == scene_w && im->h == scene_h) ||
            (i + 1 < n && vkp_effects_postprocessing())) return 0;
        *out = *d;
        out->dw = im->w;
        out->dh = im->h;
        return i + 1;
    }
    return 0;
}

static void effects_source_note(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                                int input_w, int input_h, int output_w, int output_h) {
    static uint64_t previous;
    uint64_t key = 14695981039346656037ULL;
    const int sizes[] = {scene_w, scene_h, n, input_w, input_h, output_w, output_h};
    for (unsigned i = 0; i < sizeof(sizes) / sizeof(sizes[0]); i++)
        key = (key ^ (uint32_t)sizes[i]) * 1099511628211ULL;
    for (int i = 0; i < n; i++) {
        const struct vkp_draw *d = &draws[i];
        const int values[] = {d->img ? d->img->w : 0, d->img ? d->img->h : 0, d->dw, d->dh, d->blend,
                              d->sx != 0 || d->sy != 0 || !d->img || d->sw != d->img->w || d->sh != d->img->h};
        for (unsigned j = 0; j < sizeof(values) / sizeof(values[0]); j++)
            key = (key ^ (uint32_t)values[j]) * 1099511628211ULL;
    }
    if (key == previous) return;
    previous = key;
    droiddeck_log("effects", "input %dx%d -> %dx%d, logical scene %dx%d, %d draws",
                   input_w, input_h, output_w, output_h, scene_w, scene_h, n);
    for (int i = 0; i < n && i < 8; i++) {
        const struct vkp_draw *d = &draws[i];
        droiddeck_log("effects", "draw %d: buffer %dx%d, source %.1f,%.1f %.1fx%.1f -> scene %d,%d %dx%d, blend %d",
                       i, d->img ? d->img->w : 0, d->img ? d->img->h : 0,
                       d->sx, d->sy, d->sw, d->sh, d->dx, d->dy, d->dw, d->dh, d->blend);
    }
}

static void record_draw(VkCommandBuffer cmd, const struct vkp_draw *d, const VkImageBlit *blit, VkImage target,
                        VkFormat target_fmt, int target_w, int target_h, VkFilter filter) {
    const struct vkp_image *im = d->img;
    const int external_client = vkp_is_external_client_image(foreign_image(im), im->blit_dst);
    if (d->blend && im->sampled &&
        blendp_draw(cmd, im->image, im->fmt, im->w, im->h, !external_client,
                    target, target_fmt, target_w, target_h,
                    blit) == 0)
        return;
    g_vk.CmdBlitImage(cmd, im->image,
                      external_client ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL,
                      target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, blit, filter);
}

static void effects_overlay_draws(VkCommandBuffer cmd, VkImage result, int result_w, int result_h,
                                  int scene_w, int scene_h, const struct vkp_draw *draws, int n) {
    if (n <= 0) return;
    VkImageMemoryBarrier b = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = result, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
        .srcAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT |
                         VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                            0, 0, NULL, 0, NULL, 1, &b);
    for (int i = 0; i < n; i++) {
        VkImageBlit blit;
        if (!draws[i].img || !map_draw(&draws[i], (float)result_w / scene_w, (float)result_h / scene_h,
                                       0, 0, 0, 0, (float)result_w, (float)result_h, &blit)) continue;
        record_draw(cmd, &draws[i], &blit, result, SCENE_FMT, result_w, result_h, VK_FILTER_LINEAR);
    }
    b.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    b.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    b.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    b.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 1, &b);
}

static void destroy_scene_image(void) {
    vkp_queue_settle();
    if (vkp_completion_unknown()) return;
    if (g_scene.img) vkp_effects_forget_image(g_scene.img);
    if (g_scene.img) hdrc_forget_image(g_scene.img);
    if (g_scene.img) blendp_forget_image(g_scene.img);
    if (g_scene.img) g_vk.DestroyImage(g_dev, g_scene.img, NULL);
    if (g_scene.mem) g_vk.FreeMemory(g_dev, g_scene.mem, NULL);
    memset(&g_scene, 0, sizeof(g_scene));
}

static int ensure_scene_image(int w, int h) {
    if (g_scene.img && g_scene.w == w && g_scene.h == h) return 0;
    destroy_scene_image();
    if (vkp_completion_unknown()) return -1;
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = {(uint32_t)w, (uint32_t)h, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                 VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    VkResult r = g_vk.CreateImage(g_dev, &ici, NULL, &g_scene.img);
    if (r != VK_SUCCESS) { LOGE("effects: scene image %dx%d: vkCreateImage %s", w, h, vk_result_name(r)); g_scene.img = VK_NULL_HANDLE; return -1; }
    VkMemoryRequirements req;
    g_vk.GetImageMemoryRequirements(g_dev, g_scene.img, &req);
    int idx = memory_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (idx < 0) idx = memory_type(req.memoryTypeBits, 0);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = req.size,
                                .memoryTypeIndex = (uint32_t)(idx < 0 ? 0 : idx)};
    r = g_vk.AllocateMemory(g_dev, &mai, NULL, &g_scene.mem);
    if (r != VK_SUCCESS) { LOGE("effects: scene image %dx%d: vkAllocateMemory %s", w, h, vk_result_name(r)); destroy_scene_image(); return -1; }
    g_vk.BindImageMemory(g_dev, g_scene.img, g_scene.mem, 0);
    g_scene.w = w; g_scene.h = h;
    droiddeck_log("effects", "scene image %dx%d for the effect chain", w, h);
    return 0;
}

static int ensure_img(struct vkp_img_slot *s, int w, int h, VkFormat fmt, VkImageUsageFlags usage, const char *what) {
    if (s->img && s->w == w && s->h == h && s->fmt == fmt) return 0;
    if (s->img) hdrc_forget_image(s->img);
    if (s->img) vkp_effects_forget_image(s->img);
    if (s->img) blendp_forget_image(s->img);
    if (s->img) g_vk.DestroyImage(g_dev, s->img, NULL);
    if (s->mem) g_vk.FreeMemory(g_dev, s->mem, NULL);
    memset(s, 0, sizeof(*s));
    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = fmt,
        .extent = {(uint32_t)w, (uint32_t)h, 1}, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = usage, .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
    VkResult r = g_vk.CreateImage(g_dev, &ici, NULL, &s->img);
    if (r != VK_SUCCESS) { LOGE("color: %s image %dx%d: vkCreateImage %s", what, w, h, vk_result_name(r)); s->img = VK_NULL_HANDLE; return -1; }
    VkMemoryRequirements req;
    g_vk.GetImageMemoryRequirements(g_dev, s->img, &req);
    int idx = memory_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (idx < 0) idx = memory_type(req.memoryTypeBits, 0);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = req.size,
                                .memoryTypeIndex = (uint32_t)(idx < 0 ? 0 : idx)};
    r = g_vk.AllocateMemory(g_dev, &mai, NULL, &s->mem);
    if (r != VK_SUCCESS) {
        LOGE("color: %s image %dx%d: vkAllocateMemory %s", what, w, h, vk_result_name(r));
        g_vk.DestroyImage(g_dev, s->img, NULL);
        memset(s, 0, sizeof(*s));
        return -1;
    }
    g_vk.BindImageMemory(g_dev, s->img, s->mem, 0);
    s->w = w; s->h = h; s->fmt = fmt;
    char fname[24];
    vk_format_short(fmt, fname, sizeof(fname));
    droiddeck_log("color", "%s image %dx%d (%s)", what, w, h, fname);
    return 0;
}

static int compose_hdr(VkCommandBuffer cmd, const struct vkp_draw *draws, int n, const struct vkp_hdr_frame *hf,
                       int scene_w, int scene_h, VkImage out, VkFormat out_fmt, enum hdrc_mode mode) {
    if (!hf || !hf->is_hdr || n <= 0) return -1;
    if (ensure_img(&g_mixed, scene_w, scene_h, HDR_FMT,
                   VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
                       VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
                   "HDR composition (mixed)") != 0)
        return -1;
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkImageMemoryBarrier b = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
                              .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                              .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                              .image = g_mixed.img, .subresourceRange = range,
                              .srcAccessMask = VK_ACCESS_SHADER_READ_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 1, &b);
    if (!scene_fully_replaced(draws, n, scene_w, scene_h)) {
        VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
        g_vk.CmdClearColorImage(cmd, g_mixed.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
    }
    VkMemoryBarrier mb = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                          .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, NULL, 0, NULL);

    struct hdrc_params p = {.mode = mode, .sdr_white_nits = droiddeck_color_sdr_white(),
                            .peak_nits = hf->peak_nits > 0.0f ? hf->peak_nits : 1000.0f};
    if (hf->convert) {
        p.conv_linear = hf->convert->convert == 2;
        p.conv_gain = hf->convert->gain;
        memcpy(p.conv, hf->convert->to2020, sizeof(p.conv));
    }
    int lowest_hdr = -1;
    for (int i = 0; i < n; i++) {
        VkImageBlit blit;
        if (!draws[i].img || !draw_to_scene_blit(&draws[i], scene_w, scene_h, &blit)) continue;
        record_draw(cmd, &draws[i], &blit, g_mixed.img, HDR_FMT, scene_w, scene_h, VK_FILTER_LINEAR);
        if (hf->is_hdr[i] && lowest_hdr < 0) lowest_hdr = i;
    }
    static int truncated_said;
    if (lowest_hdr >= 0) {
        int i;
        for (i = n - 1; i >= lowest_hdr && p.count < HDRC_MAX_RECTS; i--) {
            VkImageBlit blit;
            if (!draws[i].img || !draw_to_scene_blit(&draws[i], scene_w, scene_h, &blit)) continue;
            p.rects[p.count][0] = (float)blit.dstOffsets[0].x; p.rects[p.count][1] = (float)blit.dstOffsets[0].y;
            p.rects[p.count][2] = (float)blit.dstOffsets[1].x; p.rects[p.count][3] = (float)blit.dstOffsets[1].y;
            if (hf->is_hdr[i]) p.hdr_mask |= 1u << p.count;
            if (hf->is_hdr[i] == 2 && hf->convert) p.conv_mask |= 1u << p.count;
            p.count++;
        }
        if (i >= lowest_hdr && !truncated_said) {
            truncated_said = 1;
            droiddeck_log("color", "HDR composition: more than %d windows are stacked over the HDR game - the lowest "
                       "ones are treated as SDR", HDRC_MAX_RECTS);
        }
    }
    return hdrc_encode(cmd, g_mixed.img, out, out_fmt, scene_w, scene_h, &p);
}

static void device_lost(const char *where) {
    if (g_dev_state == -2 || g_dev_state == -3) return;

    if (g_dev_state == 1) {
        VkResult idle = g_vk.DeviceWaitIdle ? g_vk.DeviceWaitIdle(g_dev) : VK_ERROR_UNKNOWN;
        if (idle != VK_SUCCESS && idle != VK_ERROR_DEVICE_LOST) {
            quarantine_pending_work(idle, "device-loss idle");
            return;
        }
    }

    g_dev_state = -2;
    for (struct vkp_image *img = g_client_images; img; img = img->next)
        img->map = NULL;
    g_base_black = 0;
    g_swap_released = 0;
    vkp_framegen_device_lost();
    vkp_gpu_busy_device_lost();
    droiddeck_log("error", "GPU device lost (VK_ERROR_DEVICE_LOST in %s): the compositor will try one in-process recovery",
               where);
    set_fault("the display GPU was lost (VK_ERROR_DEVICE_LOST in %s); recovery pending", where);
    for (uint32_t i = 0; i < g_nimg; i++) blendp_forget_image(g_images[i]);
    if (g_swapchain) g_vk.DestroySwapchainKHR(g_dev, g_swapchain, NULL);
    g_swapchain = VK_NULL_HANDLE;
    if (g_surface) g_vk.DestroySurfaceKHR(g_inst, g_surface, NULL);
    g_surface = VK_NULL_HANDLE;
    free(g_images);
    g_images = NULL;
    g_nimg = 0;
}

static const char *vk_result_name(VkResult r) {
    switch (r) {
    case VK_ERROR_OUT_OF_DATE_KHR: return "OUT_OF_DATE";
    case VK_SUBOPTIMAL_KHR: return "SUBOPTIMAL";
    case VK_ERROR_SURFACE_LOST_KHR: return "SURFACE_LOST";
    case VK_ERROR_DEVICE_LOST: return "DEVICE_LOST";
    case VK_TIMEOUT: return "TIMEOUT";
    case VK_NOT_READY: return "NOT_READY";
    case VK_ERROR_OUT_OF_DEVICE_MEMORY: return "OUT_OF_DEVICE_MEMORY";
    case VK_ERROR_OUT_OF_HOST_MEMORY: return "OUT_OF_HOST_MEMORY";
    case VK_ERROR_FORMAT_NOT_SUPPORTED: return "FORMAT_NOT_SUPPORTED";
    case VK_ERROR_INVALID_EXTERNAL_HANDLE: return "INVALID_EXTERNAL_HANDLE";
    case VK_ERROR_INVALID_DRM_FORMAT_MODIFIER_PLANE_LAYOUT_EXT: return "INVALID_DRM_FORMAT_MODIFIER_PLANE_LAYOUT";
    default: {
        static char other[24];
        snprintf(other, sizeof(other), "error %d", (int)r);
        return other;
    }
    }
}


static void record_screen_blit(VkCommandBuffer cmd, VkImage src, int src_w, int src_h,
                               int scene_w, int scene_h, uint32_t img, VkFilter filter, int cardboard) {
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    int direct = 0;
    if (cardboard) {
        VkImageMemoryBarrier rd = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = src, .subresourceRange = range,
            .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_SHADER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                                0, 0, NULL, 0, NULL, 1, &rd);
        VkImage eyes = vkp_cardboard_run(cmd, src, src_w, src_h, (int)g_extent.width, (int)g_extent.height);
        if (eyes) {
            src = eyes;
            src_w = (int)g_extent.width;
            src_h = (int)g_extent.height;
            direct = 1;
        }
    }
    VkImageMemoryBarrier pre[2] = {
        {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
         .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = g_images[img], .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT},
        {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src, .subresourceRange = range,
         .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT}};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 2, pre);
    struct vkp_image tmp = {.w = src_w, .h = src_h};
    struct vkp_draw d = {&tmp, 0, 0, (float)src_w, (float)src_h, 0, 0, scene_w, scene_h};
    VkImageBlit blit;
    const int have_blit = direct ? 1 : draw_to_blit(&d, &blit);
    if (direct)
        blit = (VkImageBlit){.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                             .srcOffsets = {{0, 0, 0}, {src_w, src_h, 1}},
                             .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                             .dstOffsets = {{0, 0, 0}, {src_w, src_h, 1}}};
    if (!have_blit || !record_bars_clear(cmd, g_images[img], &blit)) {
        VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
        g_vk.CmdClearColorImage(cmd, g_images[img], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
    }
    VkMemoryBarrier mb = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                          .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                          .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 1, &mb, 0, NULL, 0, NULL);
    if (have_blit)
        g_vk.CmdBlitImage(cmd, src, VK_IMAGE_LAYOUT_GENERAL, g_images[img],
                          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, filter);
    VkImageMemoryBarrier b_present = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_images[img],
        .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &b_present);
}

static int acquire_image(int k, int first, uint32_t *img, VkResult *ar_out, int poll_only) {
    for (int attempt = 0; ; attempt++) {
        if (g_dev_state != 1) return -1;
        if (!g_swapchain && (!first || swap_init() != 0)) return -1;
        if (!g_acqs[k]) {
            const VkSemaphoreCreateInfo semci = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            if (g_vk.CreateSemaphore(g_dev, &semci, NULL, &g_acqs[k]) != VK_SUCCESS) {
                g_acqs[k] = VK_NULL_HANDLE;
                return -1;
            }
        }
        const int64_t t_acq = perf_now();
        VkResult ar = g_vk.AcquireNextImageKHR(g_dev, g_swapchain, poll_only ? 0 : 1000000000ULL,
                                              g_acqs[k], VK_NULL_HANDLE, img);
        perf_add(&g_perf.acquire_ns, &g_perf.acquire_max_ns, &g_perf.acquires, perf_now() - t_acq);
        if (ar == VK_SUCCESS || ar == VK_SUBOPTIMAL_KHR) { *ar_out = ar; return 0; }
        if (poll_only && (ar == VK_TIMEOUT || ar == VK_NOT_READY)) return -1;
        if (ar == VK_ERROR_DEVICE_LOST) { device_lost("acquire"); return -1; }
        if (poll_only) {
            droiddeck_log("gpu", "FIFO acquire failed (%s), deferring swapchain recovery", vk_result_name(ar));
            g_fifo_fault = 1;
            g_surface_checked_ns = perf_now();
            return -1;
        }
        if (ar == VK_ERROR_OUT_OF_DATE_KHR || ar == VK_ERROR_SURFACE_LOST_KHR) {
            droiddeck_log("gpu", "screen surface %s on acquire: rebuilding the swapchain", vk_result_name(ar));
            destroy_swapchain();
            if (first && attempt == 0 && g_dev_state == 1) continue;
            return -1;
        }
        droiddeck_log("error", "present: acquire %d failed (%s %d)", k, vk_result_name(ar), (int)ar);
        if (ar == VK_TIMEOUT || ar == VK_NOT_READY) return -1;
        destroy_swapchain();
        return -1;
    }
}

static enum { PLAIN_NONE, PLAIN_BLACK, PLAIN_BACKDROP } g_plain_frame;
static int render_black(int scene_w, int scene_h, int backdrop) {
    g_plain_frame = backdrop ? PLAIN_BACKDROP : PLAIN_BLACK;
    int r = vkp_render(scene_w, scene_h, NULL, 0);
    g_plain_frame = PLAIN_NONE;
    return r;
}

int vkp_render_plain(int scene_w, int scene_h) {
    return render_black(scene_w, scene_h, 0);
}

static void check_surface_changed(int defer) {
    if (!g_swapchain || !g_surface || g_dev_state != 1) return;
    const int64_t now = perf_now();
    if (now - g_surface_checked_ns < 100000000LL) return;
    g_surface_checked_ns = now;
    if (g_fifo_fault && !defer) {
        destroy_swapchain();
        return;
    }
    VkSurfaceCapabilitiesKHR caps;
    if (g_vk.GetPhysicalDeviceSurfaceCapabilitiesKHR(g_pd, g_surface, &caps) != VK_SUCCESS) return;
    if (caps.currentExtent.width == g_caps_extent.width && caps.currentExtent.height == g_caps_extent.height &&
        caps.currentTransform == g_surface_transform)
        return;
    droiddeck_log("gpu", "screen surface changed (%ux%u -> %ux%u, transform %d -> %d): rebuilding the swapchain",
               g_caps_extent.width, g_caps_extent.height, caps.currentExtent.width, caps.currentExtent.height,
               (int)g_surface_transform, (int)caps.currentTransform);
    if (defer) {
        g_fifo_fault = 1;
        g_surface_checked_ns = 0;
    } else destroy_swapchain();
}

static int swapchain_still_released(void) {
    if (!g_swap_released) return 0;
    /* A half turn keeps the window size; only a new swapchain reads the new transform. */
    if (atomic_exchange(&g_display_rotated, 0)) { g_swap_released = 0; return 0; }
    const int64_t now = perf_now();
    if (now - g_surface_checked_ns < 100000000LL) return 1;
    g_surface_checked_ns = now;
    if (ANativeWindow_getWidth(g_window) == g_released_w && ANativeWindow_getHeight(g_window) == g_released_h) return 1;
    g_swap_released = 0;
    return 0;
}

void vkp_display_rotated(void) { atomic_store(&g_display_rotated, 1); }

int vkp_release_idle_swapchain(void) {
    if (g_dev_state != 1 || !g_swapchain || !g_window || g_fifo_fault || vkp_quest_layer_presentation() ||
        vkp_framegen_active() || vkp_cardboard_active()) return 0;
    if (sc_layer_base_black((int)g_extent.width, (int)g_extent.height) != 0) return 0;
    const uint32_t images = g_nimg;
    destroy_swapchain();
    if (g_dev_state != 1) return 0;
    g_fifo_backdrop = 0;
    g_swap_is_hdr = 0;
    g_surface_checked_ns = perf_now();
    g_swap_released = 1;
    droiddeck_log("gpu", "the game's display layer covers the screen: %u idle %ux%u buffers of the screen swapchain given back",
               images, g_extent.width, g_extent.height);
    return 1;
}

static int current_base_black(int scene_w, int scene_h) {
    if (vkp_quest_layer_presentation()) {
        if (vkp_update_map(scene_w, scene_h) != 0) return -1;
        return sc_layer_base_black((int)g_extent.width, (int)g_extent.height);
    }
    check_surface_changed(0);
    if (g_base_black && g_swapchain && g_window && g_dev_state == 1) {
        g_perf.base_kept++;
        return 0;
    }
    if (g_window && g_dev_state == 1 && swapchain_still_released()) {
        g_perf.base_kept++;
        return sc_layer_base_black((int)g_extent.width, (int)g_extent.height);
    }
    int r = render_black(scene_w, scene_h, 1);
    if (r == 0) g_perf.base_presents++;
    return r;
}

int vkp_base_black(int scene_w, int scene_h) {
    vkp_apply_window_request();
    return current_base_black(scene_w, scene_h);
}

void vkp_perf_take(struct vkp_perf *out) {
    *out = g_perf;
    memset(&g_perf, 0, sizeof(g_perf));
}

int vkp_can_wait_sync_fd(void) { return g_import_sem_fd != NULL && g_wait_sem != VK_NULL_HANDLE; }

static int take_wait_fd(int fd) {
    if (fd < 0) return 0;
    if (vkp_can_wait_sync_fd()) {
        VkImportSemaphoreFdInfoKHR ii = {.sType = VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR,
                                         .semaphore = g_wait_sem, .flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT,
                                         .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT, .fd = fd};
        if (g_import_sem_fd(g_dev, &ii) == VK_SUCCESS) {
            g_perf.gpu_release_waits++;
            return 1;
        }
        static int said;
        if (!said) {
            said = 1;
            droiddeck_log("perf", "layer buffers: importing a release fence as a GPU wait failed; waiting for it on the CPU");
        }
    }
    struct pollfd p = {.fd = fd, .events = POLLIN};
    int r;
    do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);
    close(fd);
    return r == 0 ? -1 : 0;
}

static void send_hdr_metadata(const struct droiddeck_color *c) {
    static int said_none, said_nodesc;
    if (!c) return;
    if (!g_set_hdr_metadata) {
        if (!said_none) { said_none = 1; droiddeck_log("color", "HDR10 swapchain without the game's metadata: this device "
                                                    "has no VK_EXT_hdr_metadata (the display uses its defaults)"); }
        return;
    }
    if (!c->has_st2086 && !c->has_cta861) {
        if (said_nodesc != (int)c->identity) {
            said_nodesc = (int)c->identity;
            droiddeck_log("color", "HDR10 swapchain: image description #%u carries no HDR metadata (the game sent none), "
                       "so none is set - the display uses its defaults", c->identity);
        }
        return;
    }
    VkHdrMetadataEXT md = {.sType = VK_STRUCTURE_TYPE_HDR_METADATA_EXT};
    if (c->has_st2086) {
        md.displayPrimaryRed = (VkXYColorEXT){c->red[0], c->red[1]};
        md.displayPrimaryGreen = (VkXYColorEXT){c->green[0], c->green[1]};
        md.displayPrimaryBlue = (VkXYColorEXT){c->blue[0], c->blue[1]};
        md.whitePoint = (VkXYColorEXT){c->white[0], c->white[1]};
        md.maxLuminance = c->max_lum;
        md.minLuminance = c->min_lum;
    }
    if (c->has_cta861) {
        md.maxContentLightLevel = c->max_cll;
        md.maxFrameAverageLightLevel = c->max_fall;
    }
    g_set_hdr_metadata(g_dev, 1, &g_swapchain, &md);
    droiddeck_log("color", "HDR10 swapchain: the game's metadata set via VK_EXT_hdr_metadata (image description #%u: %s)",
               c->identity, c->text);
}

static int render_impl(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                       const struct vkp_hdr_frame *hf, int *how, int fifo_copy) {
    if (how) *how = 0;
    if (g_dev_state == -1 || g_dev_state == -3) return -1;
    /* A child or retry belongs to the window selected at the start of its scene. */
    if (!fifo_copy && g_plain_frame != PLAIN_BACKDROP) vkp_apply_window_request();
    if (fifo_copy) {
        check_surface_changed(1);
        if (!vkp_fifo_available()) return VKP_FIFO_DECLINED;
    } else if (g_fifo_fault) {
        destroy_swapchain();
    } else check_surface_changed(0);
    if (dev_init() != 0 || !g_window || scene_w <= 0 || scene_h <= 0) return -1;

    if (!fifo_copy && g_swapchain && vkp_framegen_extra_images() != g_swap_extra) {
        droiddeck_log("gpu", "frame generation now wants %d present%s per frame: rebuilding the swapchain",
                   1 + vkp_framegen_extra_images(), vkp_framegen_extra_images() ? "s" : "");
        destroy_swapchain();
    }
    /* A black refresh carries no HDR frame; it keeps the swapchain's colour mode rather than flipping it. */
    const int want_hdr = (g_plain_frame && !hf) ? (g_swapchain && g_swap_is_hdr)
                                                : (hf && !hf->tonemap && g_colorspace_ext && !g_swap_hdr_unavailable);
    if (g_swapchain && want_hdr != g_swap_is_hdr) {
        droiddeck_log("color", want_hdr ? "HDR frames with frame generation: rebuilding the screen swapchain as HDR10"
                            : hf     ? "HDR output switched off: rebuilding the screen swapchain as SDR (frames tone-mapped)"
                                     : "no HDR frames through the screen swapchain any more: rebuilding it as SDR");
        destroy_swapchain();
    }
    if (g_dev_state != 1) return -1;
    g_swap_hdr_want = want_hdr;

    uint32_t img = 0;
    VkResult ar;
    if (acquire_image(0, 1, &img, &ar, fifo_copy) != 0)
        return fifo_copy && g_dev_state == 1 ? VKP_FIFO_DECLINED : -1;
    update_map(scene_w, scene_h);
    if (g_swap_is_hdr && hf && hf->color && hf->color->identity != g_swap_md_identity) {
        g_swap_md_identity = hf->color->identity;
        send_hdr_metadata(hf->color);
    }

    const int fx = !g_plain_frame && vkp_effects_active();
    const int fg = !fifo_copy && !g_plain_frame && vkp_framegen_active();
    int cb = !fifo_copy && !g_plain_frame && vkp_cardboard_active();
    if (cb && hf) {
        static int said;
        if (!said) { said = 1; droiddeck_log("cardboard", "HDR frames are shown flat: the cardboard pass is 8-bit only"); }
        cb = 0;
    }
    vkp_cardboard_begin_frame();
    int input_w = scene_w, input_h = scene_h;
    int pass_n = n;
    int overlay_start = n;
    struct vkp_draw source_draw;
    const struct vkp_draw *pass_draws = draws;
    const int source_end = fx && !hf && vkp_effects_upscaling()
                               ? effects_source_draw(scene_w, scene_h, draws, n, &source_draw) : 0;
    if (source_end) {
        input_w = source_draw.dw;
        input_h = source_draw.dh;
        pass_draws = &source_draw;
        pass_n = 1;
        overlay_start = source_end;
    }
    const int upscale_w = (int)(scene_w * g_map.kx + 0.5f);
    const int upscale_h = (int)(scene_h * g_map.ky + 0.5f);
    const int post_upscale = fx && fg && !hf && !cb && upscale_after_generation() && vkp_effects_upscaling() &&
                             (upscale_w > input_w || upscale_h > input_h) &&
                             vkp_effects_prepare_generated(input_w, input_h, upscale_w, upscale_h);
    if (post_upscale) {
        static int last_input_w, last_input_h, last_output_w, last_output_h;
        if (input_w != last_input_w || input_h != last_input_h ||
            upscale_w != last_output_w || upscale_h != last_output_h) {
            droiddeck_log("framegen", "post-upscale: interpolate %dx%d, spatial filter each present to %dx%d",
                          input_w, input_h, upscale_w, upscale_h);
            last_input_w = input_w; last_input_h = input_h;
            last_output_w = upscale_w; last_output_h = upscale_h;
        }
    }
    const int deep = hf && n > 0 && fg && g_swap_is_hdr && !hf->tonemap && vkp_framegen_format_ok(FG_HDR_FMT) &&
                     ensure_img(&g_fgscene, scene_w, scene_h, FG_HDR_FMT,
                                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                                VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                                "HDR frame generation (scene)") == 0;
    {
        static int said = -1;
        if (fg && hf && g_swap_is_hdr && deep != said) {
            said = deep;
            char sw[24];
            vk_format_short(g_swap_fmt, sw, sizeof(sw));
            if (deep)
                droiddeck_log("color", "frame generation runs on the HDR picture in FP16 (RGBA16F): more than 8 bits of PQ "
                           "through interpolation, into the HDR10 swapchain (%s)", sw);
            else
                droiddeck_log("color", "frame generation runs on the HDR picture in 8 bits (the engine cannot take FP16 here), "
                           "into the HDR10 swapchain (%s): banding possible in smooth gradients", sw);
        }
    }
    const int pass = deep || ((fx || fg || cb || (hf && n > 0)) && ensure_scene_image(input_w, input_h) == 0);
    /* Preparing the scene image may settle the queued frames, and a wait that fails there leaves the GPU's completion
     * unknown: nothing more is recorded or submitted. A scene image that cannot be allocated on a ready device still
     * falls back to drawing straight to the screen. */
    if (g_dev_state != 1) return -1;
    const int draw_n = pass ? pass_n : n;
    if (pass && fx && !hf && vkp_effects_upscaling())
        effects_source_note(scene_w, scene_h, draws, n, input_w, input_h,
                            (int)(scene_w * g_map.kx + 0.5f), (int)(scene_h * g_map.ky + 0.5f));
    VkImage scene_img = deep ? g_fgscene.img : g_scene.img;
    const VkFormat scene_fmt = deep ? FG_HDR_FMT : SCENE_FMT;
    const VkFilter blit_filter = vkp_effects_blit_filter();

    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    blendp_begin_frame();
    vkp_effects_begin_frame();
    sc_layer_share_npu();
    if (g_dev_state != 1) return -1; /* it may have waited for the GPU */
    stage_linear_dmabufs(cmd, draws, n);
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    VkImageMemoryBarrier *bars = calloc((size_t)n + 1, sizeof(*bars));
    int pending_layouts = 0;
    int nb = 0;
    bars[nb++] = (VkImageMemoryBarrier){
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = pass ? scene_img : g_images[img], .subresourceRange = range,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    for (int i = 0; i < n; i++) {
        struct vkp_image *im = draws[i].img;
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == im) { seen = 1; break; }
        if (seen || !im) continue;
        struct vkp_external_client_barrier_pair pair;
        if (vkp_external_client_barrier_pair(
                im->image, g_qfam, foreign_image(im), im->blit_dst, &pair)) {
            bars[nb++] = pair.acquire;
        } else if (!im->blit_dst && !im->in_general) {
            bars[nb++] = (VkImageMemoryBarrier){
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_PREINITIALIZED,
                .newLayout = VK_IMAGE_LAYOUT_GENERAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = im->image, .subresourceRange = range,
                .srcAccessMask = VK_ACCESS_HOST_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
            pending_layouts = 1;
        }
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT |
                                 (pass ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : 0),
                            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, (uint32_t)nb, bars);
    free(bars);

    VkImage target = pass ? scene_img : g_images[img];
    int drawn = 0;
    int hdr_how = 0;
    const int hdr_compose_requested = hf && pass && n > 0;
    int hdr_unconverted = 0;
    if (hdr_compose_requested &&
        compose_hdr(cmd, draws, n, hf, scene_w, scene_h, scene_img, scene_fmt,
                    g_swap_is_hdr ? HDRC_OUT_PQ : HDRC_OUT_SDR) == 0) {
        hdr_how = g_swap_is_hdr ? 1 : 2;
        drawn = n;
    } else if (hdr_compose_requested) {
        hdr_unconverted = 1;
    }

    if (!hdr_how) {
        VkImageBlit cover_blit;
        const int covered = !(hf && pass) &&
            find_opaque_cover(pass ? pass_draws : draws, draw_n,
                              pass ? input_w : scene_w, pass ? input_h : scene_h, pass, &cover_blit);
        const int cleared = covered && (pass || record_bars_clear(cmd, target, &cover_blit));
        if (!cleared) {
            VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
            g_vk.CmdClearColorImage(cmd, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
        }
        {
            VkMemoryBarrier mb = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                                  .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                                  .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
            g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                    0, 1, &mb, 0, NULL, 0, NULL);
        }
    }
    for (int i = 0; i < draw_n && !hdr_how; i++) {
        VkImageBlit blit;
        const struct vkp_draw *d = pass ? &pass_draws[i] : &draws[i];
        if (!d->img) continue;
        if (pass ? !draw_to_scene_blit(d, input_w, input_h, &blit) : !draw_to_blit(d, &blit)) continue;
        record_draw(cmd, d, &blit, target, pass ? scene_fmt : g_swap_fmt,
                    pass ? input_w : (int)g_extent.width, pass ? input_h : (int)g_extent.height,
                    pass ? VK_FILTER_LINEAR : blit_filter);
        drawn++;
    }

    if (!(pass && fx)) release_external_client_draws(cmd, draws, n);
    int ngen = 0;
    int history_staged = 0;
    int timing_submitted = 0;
    VkImage gens[VKP_FG_MAX_GENERATIONS] = {VK_NULL_HANDLE};
    VkImage result = scene_img;
    int rw = input_w, rh = input_h;
    if (!pass) {
        VkImageMemoryBarrier b_present = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_images[img],
            .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                0, 0, NULL, 0, NULL, 1, &b_present);
    } else {
        VkImageLayout result_layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        if (fx) {
            int mapped_w = (int)(scene_w * g_map.kx + 0.5f), mapped_h = (int)(scene_h * g_map.ky + 0.5f);
            if (fg && !vkp_effects_sharpening()) { mapped_w = scene_w; mapped_h = scene_h; }
            if (post_upscale) { mapped_w = input_w; mapped_h = input_h; }
            vkp_effects_set_formats(scene_fmt, scene_fmt, hdr_how == 1 || hdr_unconverted);
            result = post_upscale
                         ? vkp_effects_run_before_generated(cmd, scene_img, input_w, input_h, &rw, &rh)
                         : run_effects(cmd, draws, n, scene_img, input_w, input_h, mapped_w, mapped_h, &rw, &rh);
            if (!result) {
                /* Only a present or a new swapchain gives the acquired image back. */
                if (fifo_copy) g_fifo_fault = 1;
                else destroy_swapchain();
                return -1;
            }
            effects_overlay_draws(cmd, result, rw, rh, scene_w, scene_h,
                                  draws ? draws + overlay_start : NULL, n - overlay_start);
            release_external_client_draws(cmd, draws, n);
            result_layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        }
        VkImageMemoryBarrier b_general = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = result_layout,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = result, .subresourceRange = range,
            .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                0, 0, NULL, 0, NULL, 1, &b_general);

        if (fg) {
            vkp_framegen_set_layer_timing(0);
            history_staged = 1;
            ngen = vkp_framegen_run(cmd, result, VK_NULL_HANDLE, rw, rh, scene_fmt, gens);
            if (g_dev_state != 1) { zfg_discard_history_update(); return -1; }
            if (ngen < 0) ngen = 0;
            if (ngen > VKP_FG_MAX_GENERATIONS) ngen = VKP_FG_MAX_GENERATIONS;
        }

        VkImage screen = ngen ? gens[0] : result;
        int screen_w = rw, screen_h = rh;
        if (post_upscale)
            screen = vkp_effects_run_generated(cmd, screen, rw, rh, upscale_w, upscale_h,
                                               0, &screen_w, &screen_h);
        if (!screen) {
            if (history_staged) { vkp_framegen_timing_aborted(); zfg_discard_history_update(); }
            return -1;
        }
        record_screen_blit(cmd, screen, screen_w, screen_h, scene_w, scene_h, img, blit_filter, cb);
    }
    g_vk.EndCommandBuffer(cmd);

    const int presents = 1 + ngen;
    int fence_submitted = 0, presented_gen = 0;
    VkResult pr = VK_SUCCESS;
    g_vk.ResetFences(g_dev, 1, &g_fence);
    for (int k = 0; k < presents; k++) {
        if (k > 0) {
            VkResult ark;
            if (acquire_image(k, 0, &img, &ark, 0) != 0) {
                /* Teardown may have retained this frame's pending work, or
                 * acquire may have reported real device loss. Neither permits
                 * a completion-marker submit or another fence wait. */
                if (g_dev_state != 1) {
                    /* A failed acquire for a generated present terminates this
                     * frame's timing interval even if no history update was staged. */
                    vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
                    return -1;
                }
                droiddeck_log("framegen", "present %d/%d: no swapchain image; the frame ends early", k + 1, presents);
                pr = VK_ERROR_OUT_OF_DATE_KHR;
                break;
            }
            if (ark == VK_SUBOPTIMAL_KHR) ar = ark;
            VkCommandBuffer ck = g_cmds[k];
            g_vk.ResetCommandBuffer(ck, 0);
            g_vk.BeginCommandBuffer(ck, &bi);
            VkImage screen = k < ngen ? gens[k] : result;
            int screen_w = rw, screen_h = rh;
            if (post_upscale)
                screen = vkp_effects_run_generated(ck, screen, rw, rh, upscale_w, upscale_h,
                                                   k, &screen_w, &screen_h);
            if (!screen) {
                if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                if (history_staged) zfg_discard_history_update();
                return -1;
            }
            record_screen_blit(ck, screen, screen_w, screen_h, scene_w, scene_h, img, blit_filter, cb);
            g_vk.EndCommandBuffer(ck);
        }
        const int last = (k + 1 == presents);
        VkPipelineStageFlags wait = VK_PIPELINE_STAGE_TRANSFER_BIT;
        /* A present-wait semaphore is reused only after this exact swapchain image
         * has been acquired again; a frame-slot fence cannot prove present completion. */
        if (img >= g_rnd_count || !g_rnds[img]) {
            droiddeck_log("error", "present: image index %u exceeds semaphore count %u",
                          img, g_rnd_count);
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
            if (history_staged) zfg_discard_history_update();
            if (fifo_copy) g_fifo_fault = 1;
            else destroy_swapchain();
            return -1;
        }
        VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .waitSemaphoreCount = 1,
                           .pWaitSemaphores = &g_acqs[k], .pWaitDstStageMask = &wait, .commandBufferCount = 1,
                           .pCommandBuffers = &g_cmds[k], .signalSemaphoreCount = 1, .pSignalSemaphores = &g_rnds[img]};
        VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, last ? g_fence : VK_NULL_HANDLE);
        if (qr != VK_SUCCESS) {
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
            if (history_staged) zfg_discard_history_update();
            if (qr == VK_ERROR_DEVICE_LOST) device_lost("submit");
            else LOGE("present: submit %d/%d failed (%d)", k + 1, presents, (int)qr);
            if (fifo_copy && g_dev_state == 1) {
                g_fifo_fault = 1;
                g_surface_checked_ns = perf_now();
                if (qr == VK_ERROR_OUT_OF_HOST_MEMORY || qr == VK_ERROR_OUT_OF_DEVICE_MEMORY)
                    return VKP_FIFO_DECLINED;
            }
            else if (g_dev_state != -2) destroy_swapchain();
            return -1;
        }
        if (k == 0 && pending_layouts) shm_draws_in_general(draws, n);
        fence_submitted = last;
        if (k == 0 && history_staged) {
            vkp_framegen_timing_submitted();
            timing_submitted = 1;
            zfg_commit_history_update();
            history_staged = 0;
        }
        VkPresentInfoKHR pi = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .waitSemaphoreCount = 1,
                               .pWaitSemaphores = &g_rnds[img], .swapchainCount = 1,
                               .pSwapchains = &g_swapchain, .pImageIndices = &img};
        const int64_t t_pres = perf_now();
        pr = g_vk.QueuePresentKHR(g_queue, &pi);
        perf_add(&g_perf.present_ns, &g_perf.present_max_ns, &g_perf.presents, perf_now() - t_pres);
        if (k < ngen) presented_gen++;
        if (pr == VK_ERROR_DEVICE_LOST) {
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
            if (history_staged) zfg_discard_history_update();
            device_lost("present");
            return -1;
        }
        if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_ERROR_SURFACE_LOST_KHR) break;
    }
    if (!fence_submitted) {
        VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO};
        VkResult marker = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
        if (marker != VK_SUCCESS) {
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
            if (history_staged) zfg_discard_history_update();
            if (marker == VK_ERROR_DEVICE_LOST) device_lost("frame completion submit");
            else quarantine_pending_work(marker, "frame completion submit");
            return -1; /* no fence was submitted; never wait on its unsignalled state */
        }
        if (history_staged) {
            zfg_discard_history_update();
            history_staged = 0;
        }
    }
    VkResult fr = timed_wait(g_fence, UINT64_MAX);
    if (timing_submitted && fr == VK_SUCCESS) {
        vkp_framegen_timing_completed();
        timing_submitted = 0;
    }
    if (fr == VK_ERROR_DEVICE_LOST || pr == VK_ERROR_DEVICE_LOST) {
        if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
        if (history_staged) zfg_discard_history_update();
        device_lost("present");
        return -1;
    }
    if (fr != VK_SUCCESS) {
        if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
        if (history_staged) zfg_discard_history_update();
        return -1;
    }
    vkp_effects_release_generated_sources();
    if (fg) vkp_framegen_presented(presented_gen);
    if (fifo_copy && pr != VK_SUCCESS && pr != VK_SUBOPTIMAL_KHR) {
        droiddeck_log("gpu", "FIFO present failed (%s), deferring swapchain recovery", vk_result_name(pr));
        g_fifo_fault = 1;
        g_surface_checked_ns = perf_now();
        return VKP_FIFO_DECLINED;
    }
    if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_ERROR_SURFACE_LOST_KHR) {
        droiddeck_log("gpu", "screen surface %s on present: rebuilding the swapchain", vk_result_name(pr));
        destroy_swapchain();
        return -1;
    } else if (pr == VK_SUBOPTIMAL_KHR || (pr == VK_SUCCESS && ar == VK_SUBOPTIMAL_KHR)) {
        static int said;
        if (!said) { said = 1; droiddeck_log("gpu", "surface reports SUBOPTIMAL (panel rotation); presenting as is"); }
    } else if (pr != VK_SUCCESS) {
        droiddeck_log("error", "present: vkQueuePresentKHR failed (%s %d)", vk_result_name(pr), (int)pr);
        destroy_swapchain();
        return -1;
    }

    g_base_black = (g_plain_frame && n == 0 && !hf) ? 1 : 0;
    g_fifo_backdrop = fifo_copy;
    g_backdrop_retry_ns = 0;
    sc_layer_hide_base();

    if (drawn && !g_first_frame_done) {
        g_first_frame_done = 1;
        droiddeck_on_first_frame();
    }
    if (how) *how = hdr_how;
    return 0;
}

int vkp_render(int scene_w, int scene_h, const struct vkp_draw *draws, int n) {
    if (vkp_quest_layer_presentation() && !vkp_framegen_active() && !vkp_cardboard_active()) {
        vkp_apply_window_request();
        sc_layer_hide_overlay();
        if (n > 0) {
            if (sc_layer_present_pass(draws, n, scene_w, scene_h) != 0) {
                static int said;
                if (!said) { said = 1; droiddeck_log("error", "Quest scene layer unavailable; retaining the previous frame rather than using the corrupt Android swapchain"); }
                return -1;
            }
        } else {
            sc_layer_hide();
        }
        return vkp_base_black(scene_w, scene_h);
    }
    return render_impl(scene_w, scene_h, draws, n, NULL, NULL, 0);
}

int vkp_try_fifo_copy(int scene_w, int scene_h, const struct vkp_draw *draws, int n) {
    if (vkp_framegen_active() || vkp_quest_layer_presentation() || vkp_cardboard_active()) return VKP_FIFO_DECLINED;
    return render_impl(scene_w, scene_h, draws, n, NULL, NULL, 1);
}

int vkp_fifo_available(void) {
    return g_dev_state == 1 && (g_swapchain || g_swap_released) && !g_swap_is_hdr && !g_fifo_fault;
}

int vkp_fifo_backdrop_size(int *width, int *height) {
    if (!g_fifo_backdrop || g_dev_state != 1 || !g_window) return 0;
    *width = (int)g_extent.width;
    *height = (int)g_extent.height;
    return 1;
}

static int cover_fifo_backdrop(void) {
    /* Keep idle retries out of Vulkan, including swapchain recreation on resize. */
    int r = sc_layer_base_black((int)g_extent.width, (int)g_extent.height);
    g_backdrop_retry_ns = r ? perf_now() + 16000000LL : 0;
    return r;
}

static int backdrop_waits_for_layer(int scene_w, int scene_h) {
    if (g_base_black || !g_swapchain || vkp_quest_layer_presentation() || !sc_layer_game_arriving()) return 0;
    const int64_t now = perf_now();
    if (!g_backdrop_retry_ns) g_backdrop_wait_ns = now;
    if (now - g_backdrop_wait_ns >= 100000000LL) return 0;
    g_backdrop_wait_w = scene_w;
    g_backdrop_wait_h = scene_h;
    g_backdrop_retry_ns = now + 4000000LL;
    return 1;
}

int vkp_child_backdrop(int scene_w, int scene_h) {
    if (!g_fifo_backdrop) {
        if (backdrop_waits_for_layer(scene_w, scene_h)) return 0;
        g_backdrop_retry_ns = 0;
        return current_base_black(scene_w, scene_h);
    }
    if (g_dev_state != 1 || !g_window) return -1;
    /* Preserve queue acceptance. Its first child transaction carries the cover. */
    if (!sc_layer_needs_backdrop()) return sc_layer_scene_queued() ? 0 : -1;
    return cover_fifo_backdrop();
}

int vkp_backdrop_pending(void) { return g_backdrop_retry_ns != 0; }

void vkp_retry_backdrop(int64_t now) {
    if (!g_backdrop_retry_ns || now < g_backdrop_retry_ns) return;
    if (!g_fifo_backdrop && g_dev_state == 1 && g_window && (sc_layer_needs_backdrop() || sc_layer_game_arriving())) {
        vkp_child_backdrop(g_backdrop_wait_w, g_backdrop_wait_h);
        return;
    }
    g_backdrop_retry_ns = 0;
    if (g_fifo_backdrop && g_dev_state == 1 && g_window && sc_layer_needs_backdrop()) cover_fifo_backdrop();
}

int vkp_render_hdr(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                   const struct vkp_hdr_frame *hf, int *how) {
    return render_impl(scene_w, scene_h, draws, n, hf, how, 0);
}


int vkp_surface_rotation_degrees(void) {
    if (!g_surface_transform_known) return -1;
    switch (g_surface_transform) {
        case VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR:  return 90;
        case VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR: return 180;
        case VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR: return 270;
        default: return 0;
    }
}

ANativeWindow *vkp_window(void) { return g_window; }

void vkp_reset_first_frame(void) {
    g_first_frame_done = 0;
}

void vkp_signal_first_frame(void) {
    if (g_first_frame_done) return;
    g_first_frame_done = 1;
    clear_fault();
    droiddeck_on_first_frame();
}

int vkp_update_map(int scene_w, int scene_h) {
    if (dev_init() != 0 || !g_window || scene_w <= 0 || scene_h <= 0) return -1;
    if (vkp_quest_layer_presentation()) {
        int w = ANativeWindow_getWidth(g_window), h = ANativeWindow_getHeight(g_window);
        if (w <= 0 || h <= 0) return -1;
        g_extent = (VkExtent2D){(uint32_t)w, (uint32_t)h};
        update_map(scene_w, scene_h);
        return g_map.valid ? 0 : -1;
    }
    check_surface_changed(0);
    if (g_dev_state != 1) return -1;
    if (!g_swapchain && !swapchain_still_released() && swap_init() != 0) return -1;
    update_map(scene_w, scene_h);
    return g_map.valid ? 0 : -1;
}

int vkp_map_rect(int img_w, int img_h, const int dst[4], int out[8]) {
    struct vkp_image tmp = {.w = img_w, .h = img_h};
    struct vkp_draw d = {&tmp, 0, 0, (float)img_w, (float)img_h, dst[0], dst[1], dst[2], dst[3]};
    return vkp_map_draw(&d, out);
}

int vkp_map_draw(const struct vkp_draw *d, int out[8]) {
    VkImageBlit blit;
    if (!d || !d->img || !g_map.valid || !draw_to_blit(d, &blit)) return 0;
    out[0] = blit.srcOffsets[0].x; out[1] = blit.srcOffsets[0].y;
    out[2] = blit.srcOffsets[1].x; out[3] = blit.srcOffsets[1].y;
    out[4] = blit.dstOffsets[0].x; out[5] = blit.dstOffsets[0].y;
    out[6] = blit.dstOffsets[1].x; out[7] = blit.dstOffsets[1].y;
    return 1;
}

static void blit_to_layer(VkCommandBuffer cmd, VkImage src, VkImageLayout src_layout, struct vkp_image *dst,
                          const VkImageBlit *blit, VkFilter filter) {
    const VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    const VkImageMemoryBarrier acquire = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = dst->staged ? VK_QUEUE_FAMILY_IGNORED : VK_QUEUE_FAMILY_FOREIGN_EXT,
        .dstQueueFamilyIndex = dst->staged ? VK_QUEUE_FAMILY_IGNORED : g_qfam,
        .image = dst->image, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 1, &acquire);
    g_vk.CmdBlitImage(cmd, src, src_layout, dst->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, blit, filter);
    if (dst->staged) {
        const VkImageMemoryBarrier read = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = dst->image, .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 0, NULL, 0, NULL, 1, &read);
        const VkBufferMemoryBarrier write = vkp_linear_dmabuf_ownership(dst->linear_buf, g_qfam, VK_ACCESS_TRANSFER_WRITE_BIT, 1);
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 0, NULL, 1, &write, 0, NULL);
        VkBufferImageCopy copy = dst->linear_copy;
        copy.imageExtent.width = (uint32_t)blit->dstOffsets[1].x;
        copy.imageExtent.height = (uint32_t)blit->dstOffsets[1].y;
        g_vk.CmdCopyImageToBuffer(cmd, dst->image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst->linear_buf, 1, &copy);
        const VkBufferMemoryBarrier release = vkp_linear_dmabuf_ownership(dst->linear_buf, g_qfam, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                0, 0, NULL, 1, &release, 0, NULL);
        return;
    }
    const VkImageMemoryBarrier release = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = g_qfam,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT, .image = dst->image, .subresourceRange = range,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &release);
}

static int merge_wait_fds(int a, int b) {
    if (a < 0) return b;
    if (b < 0) return a;
    struct sync_merge_data m = {.name = "droiddeck-layer-copy", .fd2 = b};
    if (ioctl(a, SYNC_IOC_MERGE, &m) == 0) {
        close(a);
        close(b);
        return m.fence;
    }
    struct pollfd p = {.fd = b, .events = POLLIN};
    int r;
    do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);
    close(b);
    if (r != 0) return a;
    p.fd = a;
    do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);
    close(a);
    return -2;
}

/* A fence that cannot be merged is waited for here: a game's frame is finished soon, and the display's fence stays. */
static int add_source_fd(int wait_fd, int src_fd) {
    if (src_fd < 0 || wait_fd == -1) return src_fd < 0 ? wait_fd : src_fd;
    struct sync_merge_data m = {.name = "droiddeck-layer-copy", .fd2 = src_fd};
    struct pollfd p = {.fd = src_fd, .events = POLLIN};
    int r = wait_fd == -2;
    if (!r && ioctl(wait_fd, SYNC_IOC_MERGE, &m) == 0) {
        close(wait_fd);
        wait_fd = m.fence;
    } else if (!r) {
        do { r = poll(&p, 1, 1000); } while (r < 0 && errno == EINTR);
        if (r <= 0) { close(wait_fd); wait_fd = -2; }
    }
    close(src_fd);
    return wait_fd;
}

int vkp_blit_images(const struct vkp_blit *blits, int n) {
    int wait_fd = -1;
    for (int i = 0; i < n; i++) {
        if (wait_fd == -2) { if (blits[i].wait_fd >= 0) close(blits[i].wait_fd); continue; }
        wait_fd = merge_wait_fds(wait_fd, blits[i].wait_fd);
    }
    for (int i = 0; i < n; i++) wait_fd = add_source_fd(wait_fd, blits[i].src_fd);
    int valid = n > 0 && wait_fd != -2;
    for (int i = 0; valid && i < n; i++) {
        const struct vkp_image *src = blits[i].src, *dst = blits[i].dst;
        if (!src || src->blit_dst || !dst || !dst->blit_dst) valid = 0;
    }
    if (!valid || dev_init() != 0) {
        if (wait_fd >= 0) close(wait_fd);
        return -1;
    }
    const int gpu_wait = take_wait_fd(wait_fd);
    if (gpu_wait < 0) return -1;
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    VkCommandBuffer g_cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(g_cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(g_cmd, &bi);
    for (int i = 0; i < n; i++) {
        struct vkp_image *src = blits[i].src, *dst = blits[i].dst;
        stage_linear_dmabuf(g_cmd, src);
        struct vkp_external_client_barrier_pair src_pair;
        const int src_external = vkp_external_client_barrier_pair(
            src->image, g_qfam, foreign_image(src), src->blit_dst, &src_pair);
        VkImageMemoryBarrier acq = src_external ? src_pair.acquire : (VkImageMemoryBarrier){
             .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
             .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
             .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
             .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
             .image = src->image, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
        if (!src_external) {
            int in_general = src->in_general;
            for (int j = 0; j < i; j++) if (blits[j].src == src) in_general = 1;
            acq.oldLayout = in_general ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_PREINITIALIZED;
            acq.newLayout = VK_IMAGE_LAYOUT_GENERAL;
            acq.srcAccessMask = VK_ACCESS_HOST_WRITE_BIT;
        }
        g_vk.CmdPipelineBarrier(g_cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &acq);
        int bw = src->w < dst->w ? src->w : dst->w, bh = src->h < dst->h ? src->h : dst->h;
        VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .srcOffsets = {{0, 0, 0}, {bw, bh, 1}},
                            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .dstOffsets = {{0, 0, 0}, {bw, bh, 1}}};
        blit_to_layer(g_cmd, src->image, src_external ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL,
                      dst, &blit, VK_FILTER_NEAREST);
        release_external_client_image(g_cmd, src);
    }
    g_vk.EndCommandBuffer(g_cmd);

    VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &g_cmd,
                       .waitSemaphoreCount = gpu_wait ? 1u : 0u, .pWaitSemaphores = gpu_wait ? &g_wait_sem : NULL,
                       .pWaitDstStageMask = gpu_wait ? &wait_stage : NULL};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr != VK_SUCCESS) {
        if (qr == VK_ERROR_DEVICE_LOST) device_lost("layer blit");
        else LOGE("layer: blit submit failed (%d)", (int)qr);
        return -1;
    }
    for (int i = 0; i < n; i++)
        if (!foreign_image(blits[i].src)) blits[i].src->in_general = 1;
    VkResult fr = timed_wait(g_fence, 1000000000ULL);
    if (fr == VK_ERROR_DEVICE_LOST) { device_lost("layer blit"); return -1; }
    if (fr != VK_SUCCESS) { LOGE("layer: blit fence wait -> %s", vk_result_name(fr)); return -1; }
    return 0;
}






int vkp_image_readback(struct vkp_image *src, uint32_t *out, int max_px) {
    if (!src || src->blit_dst || !out || src->w <= 0 || src->h <= 0 || src->w * src->h > max_px ||
        dev_init() != 0)
        return -1;
    if (g_rb && (g_rb->w != src->w || g_rb->h != src->h)) { vkp_image_destroy(g_rb); g_rb = NULL; }
    if (!g_rb) {
        struct vkp_image *img = calloc(1, sizeof(*img));
        if (!img) return -1;
        img->w = src->w; img->h = src->h;
        VkImageCreateInfo ici = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
            .format = VK_FORMAT_B8G8R8A8_UNORM, .extent = {src->w, src->h, 1}, .mipLevels = 1,
            .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_LINEAR,
            .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT, .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
        if (g_vk.CreateImage(g_dev, &ici, NULL, &img->image) != VK_SUCCESS) { free(img); return -1; }
        VkMemoryRequirements req;
        g_vk.GetImageMemoryRequirements(g_dev, img->image, &req);
        int idx = memory_type(req.memoryTypeBits,
                              VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                    .allocationSize = req.size, .memoryTypeIndex = (uint32_t)idx};
        if (idx < 0 || g_vk.AllocateMemory(g_dev, &mai, NULL, &img->mem) != VK_SUCCESS) {
            g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return -1;
        }
        g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);
        VkImageSubresource subr = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0};
        VkSubresourceLayout lay;
        g_vk.GetImageSubresourceLayout(g_dev, img->image, &subr, &lay);
        img->offset = lay.offset;
        img->row_pitch = lay.rowPitch;
        if (g_vk.MapMemory(g_dev, img->mem, 0, req.size, 0, &img->map) != VK_SUCCESS) {
            vkp_image_destroy(img); return -1;
        }
        g_rb = img;
    }
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    stage_linear_dmabuf(cmd, src);
    struct vkp_external_client_barrier_pair src_pair;
    const int src_external = vkp_external_client_barrier_pair(
        src->image, g_qfam, foreign_image(src), src->blit_dst, &src_pair);
    VkImageMemoryBarrier acq[2] = {
        src_external ? src_pair.acquire : (VkImageMemoryBarrier){
         .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
         .oldLayout = src->in_general ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED,
         .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src->image, .subresourceRange = range,
         .srcAccessMask = vkp_linear_dmabuf_readback_access(src->in_general),
         .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT},
        {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_rb->image, .subresourceRange = range,
         .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT}};
    g_vk.CmdPipelineBarrier(cmd, vkp_linear_dmabuf_readback_stage(src->in_general),
                            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 2, acq);
    VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                        .srcOffsets = {{0, 0, 0}, {src->w, src->h, 1}},
                        .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                        .dstOffsets = {{0, 0, 0}, {src->w, src->h, 1}}};
    g_vk.CmdBlitImage(cmd, src->image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      g_rb->image, VK_IMAGE_LAYOUT_GENERAL, 1, &blit, VK_FILTER_NEAREST);
    VkImageMemoryBarrier done[2] = {
        {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_rb->image, .subresourceRange = range,
         .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT}};
    uint32_t done_count = 1;
    if (!src_external) {
        done[done_count++] = (VkImageMemoryBarrier){
         .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src->image, .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, done_count, done);
    release_external_client_image(cmd, src);
    g_vk.EndCommandBuffer(cmd);
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr != VK_SUCCESS) {
        if (qr == VK_ERROR_DEVICE_LOST) device_lost("cursor readback");
        return -1;
    }
    VkResult fr = timed_wait(g_fence, 1000000000ULL);
    if (fr == VK_ERROR_DEVICE_LOST) { device_lost("cursor readback"); return -1; }
    if (fr != VK_SUCCESS) return -1;
    for (int y = 0; y < src->h; y++)
        memcpy(out + (size_t)y * src->w, (const uint8_t *)g_rb->map + g_rb->offset + (size_t)y * g_rb->row_pitch,
               (size_t)src->w * 4);
    return 0;
}


static struct {
    int active;
    VkImage result;
    int rw, rh;
    /* The layer buffers' size: rw x rh, or the spatial filter's output when it runs on each frame after generation. */
    int ow, oh;
    int post_upscale;
    int ngen;
    VkImage gens[VKP_FG_MAX_GENERATIONS];
    int direct_gens;
    VkImage direct_dst[VKP_FG_MAX_GENERATIONS];
    int queueable, queued;
    int from_queue, finished_fd;
} g_pass = {.finished_fd = -1};

int vkp_pass_queued_upscaling(int w, int h) {
    return w > 0 && h > 0 && w == g_queued_upscale.w && h == g_queued_upscale.h &&
           (g_queued_upscale.ow > w || g_queued_upscale.oh > h);
}

static int pass_begin_impl(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                           const struct vkp_hdr_frame *hf, int generate, int *rw, int *rh);

int vkp_pass_begin(int scene_w, int scene_h, const struct vkp_draw *draws, int n, int *rw, int *rh) {
    return pass_begin_impl(scene_w, scene_h, draws, n, NULL, 0, rw, rh);
}

int vkp_pass_begin_generate(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                            const struct vkp_hdr_frame *hf, int *rw, int *rh) {
    g_pass.queueable = !hf;
    g_pass.queued = 0;
    const int begun = pass_begin_impl(scene_w, scene_h, draws, n, hf, 1, rw, rh);
    g_pass.queueable = 0;
    if (begun != 0) return -1;
    if (g_pass.queued) { g_pass.active = 0; return VKP_PASS_QUEUED; }
    return g_pass.ngen;
}

int vkp_pass_begin_hdr(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                       const struct vkp_hdr_frame *hf, int *rw, int *rh) {
    if (!hf) return -1;
    return pass_begin_impl(scene_w, scene_h, draws, n, hf, 0, rw, rh);
}

void vkp_queue_settle(void) {
    if (!g_unsettled) return;
    g_unsettled = 0;
    if (g_dev_state != 1) return;
    /* A lost device is reported by the next submission: an engine may be among the callers, and recovery destroys it. */
    const VkResult idle = g_vk.DeviceWaitIdle(g_dev);
    if (idle != VK_SUCCESS && idle != VK_ERROR_DEVICE_LOST) quarantine_pending_work(idle, "queued frames");
}

int vkp_framegen_wait_idle(void) {
    if (g_dev_state != 1) return 0;
    const VkResult idle = g_vk.DeviceWaitIdle(g_dev);
    if (idle == VK_SUCCESS) {
        g_unsettled = 0;
        return 1;
    }
    // Leave real device-loss recovery to the submit path; it owns teardown.
    if (idle != VK_ERROR_DEVICE_LOST) quarantine_pending_work(idle, "frame generation resize");
    return 0;
}

static void refuse_queue(void) {
    g_flights_state = -1;
    vkp_queue_settle();
    droiddeck_log("framegen", "frames are no longer queued on the GPU: it refused one");
}

int vkp_queue_supported(void) {
    if (g_flights_state || g_dev_state != 1) return g_flights_state > 0;
    g_flights_state = -1;
    if (!vkp_can_wait_sync_fd()) return 0;
    g_export_sem_fd = (PFN_vkGetSemaphoreFdKHR)g_vk.GetDeviceProcAddr(g_dev, "vkGetSemaphoreFdKHR");
    if (!g_export_sem_fd) return 0;
    const VkCommandBufferAllocateInfo ai = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = g_pool,
                                            .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 2};
    const VkFenceCreateInfo fi = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, .flags = VK_FENCE_CREATE_SIGNALED_BIT};
    const VkExportSemaphoreCreateInfo ei = {.sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO,
                                            .handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT};
    const VkSemaphoreCreateInfo wait = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO},
                                finished = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &ei};
    for (int i = 0; i < FLIGHTS; i++) {
        VkCommandBuffer cmds[2];
        if (g_vk.AllocateCommandBuffers(g_dev, &ai, cmds) != VK_SUCCESS) return 0;
        g_flight[i].in = cmds[0];
        g_flight[i].out = cmds[1];
        VkFence *in = &g_flight[i].in_done, *out = &g_flight[i].out_done;
        VkSemaphore *w = &g_flight[i].wait, *f = &g_flight[i].finished;
        if (g_vk.CreateFence(g_dev, &fi, NULL, in) != VK_SUCCESS) { *in = VK_NULL_HANDLE; return 0; }
        if (g_vk.CreateFence(g_dev, &fi, NULL, out) != VK_SUCCESS) { *out = VK_NULL_HANDLE; return 0; }
        if (g_vk.CreateSemaphore(g_dev, &wait, NULL, w) != VK_SUCCESS) { *w = VK_NULL_HANDLE; return 0; }
        if (g_vk.CreateSemaphore(g_dev, &finished, NULL, f) != VK_SUCCESS) { *f = VK_NULL_HANDLE; return 0; }
    }
    g_flights_state = 1;
    return 1;
}

int vkp_pass_can_queue(void) { return g_pass.queueable && vkp_queue_supported(); }

/* Orders everything sent later after what is recorded here: none of it has been waited for, and its images are reused. */
static void barrier_all(VkCommandBuffer cmd) {
    const VkMemoryBarrier all = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
                                 .dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            0, 1, &all, 0, NULL, 0, NULL);
}

VkFence vkp_pass_queue(void) {
    const int k = (int)(g_flights_in % FLIGHTS);
    VkCommandBuffer cmd = g_cmds[0];
    const VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd};
    g_pass.queued = 1;
    barrier_all(cmd);
    if (g_vk.EndCommandBuffer(cmd) != VK_SUCCESS || timed_wait(g_flight[k].in_done, 1000000000ULL) != VK_SUCCESS ||
        g_vk.ResetFences(g_dev, 1, &g_flight[k].in_done) != VK_SUCCESS ||
        g_vk.QueueSubmit(g_queue, 1, &si, g_flight[k].in_done) != VK_SUCCESS) {
        refuse_queue();
        return VK_NULL_HANDLE;
    }
    moved_submitted();
    g_cmds[0] = g_flight[k].in;
    g_flight[k].in = cmd;
    g_flights_in++;
    g_unsettled = 1;
    return g_flight[k].in_done;
}

int vkp_queue_passed(uint64_t mark) {
    if (!mark || !g_unsettled || g_dev_state != 1 || g_flights_in - mark >= FLIGHTS) return 1;
    const VkResult r = g_vk.WaitForFences(g_dev, 1, &g_flight[(mark - 1) % FLIGHTS].in_done, VK_TRUE, 0);
    return r == VK_SUCCESS || r == VK_ERROR_DEVICE_LOST;   /* any other error is no answer */
}

uint64_t vkp_queue_mark(void) { return vkp_queue_passed(g_flights_in) ? 0 : g_flights_in; }

int vkp_pass_begin_queued(int make_room, int *rw, int *rh) {
    if (g_flights_state != 1 || g_dev_state != 1 || !vkp_framegen_queue_ready(make_room)) return -1;
    if (g_pass.active) {
        vkp_pass_abort();
        if (g_dev_state != 1 || !vkp_framegen_queue_ready(make_room)) return -1;
    }
    VkCommandBuffer cmd = g_cmds[0];
    const VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                         .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.ResetCommandBuffer(cmd, 0);
    g_vk.BeginCommandBuffer(cmd, &bi);
    g_moved = NULL;
    g_pass.direct_gens = 0;
    g_pass.ngen = vkp_framegen_queue_out(cmd, g_pass.gens, &g_pass.result, &g_pass.rw, &g_pass.rh);
    barrier_all(cmd);
    g_pass.active = g_pass.from_queue = 1;
    g_pass.ow = g_pass.rw;
    g_pass.oh = g_pass.rh;
    g_pass.post_upscale = g_pass.rw == g_queued_upscale.w && g_pass.rh == g_queued_upscale.h &&
                          vkp_effects_prepare_generated(g_pass.rw, g_pass.rh,
                                                        g_queued_upscale.ow, g_queued_upscale.oh);
    if (g_pass.post_upscale) {
        g_pass.ow = g_queued_upscale.ow;
        g_pass.oh = g_queued_upscale.oh;
    }
    *rw = g_pass.ow;
    *rh = g_pass.oh;
    return g_pass.ngen;
}

int vkp_pass_begin_queued_direct(int make_room, struct vkp_image *const *dsts, int dst_count,
                                 int *rw, int *rh) {
    if (g_flights_state != 1 || g_dev_state != 1 || !dsts ||
        dst_count <= 0 || dst_count > VKP_FG_MAX_GENERATIONS ||
        !vkp_framegen_queue_ready(make_room))
        return -1;
    VkImage dst_imgs[VKP_FG_MAX_GENERATIONS];
    VkImageView dst_views[VKP_FG_MAX_GENERATIONS];
    for (int i = 0; i < dst_count; i++) {
        if (!dsts[i] || !dsts[i]->blit_dst || dsts[i]->staged || !dsts[i]->image) return -1;
        dst_views[i] = vkp_image_storage_view(dsts[i]);
        if (dst_views[i] == VK_NULL_HANDLE) return -1;
        dst_imgs[i] = dsts[i]->image;
    }
    if (g_pass.active) {
        vkp_pass_abort();
        if (g_dev_state != 1 || !vkp_framegen_queue_ready(make_room)) return -1;
    }
    VkCommandBuffer cmd = g_cmds[0];
    const VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                         .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.ResetCommandBuffer(cmd, 0);
    g_vk.BeginCommandBuffer(cmd, &bi);
    g_moved = NULL;
    const VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkImageMemoryBarrier acq[VKP_FG_MAX_GENERATIONS];
    for (int i = 0; i < dst_count; i++) {
        acq[i] = (VkImageMemoryBarrier){
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT,
            .dstQueueFamilyIndex = g_qfam,
            .image = dst_imgs[i],
            .subresourceRange = range,
            .dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT};
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            0, 0, NULL, 0, NULL, (uint32_t)dst_count, acq);
    g_pass.ngen = vkp_framegen_queue_out_direct(cmd, dst_imgs, dst_views, dst_count,
                                                g_pass.gens, &g_pass.result, &g_pass.rw, &g_pass.rh);
    barrier_all(cmd);
    VkImageMemoryBarrier rel[VKP_FG_MAX_GENERATIONS];
    g_pass.direct_gens = 0;
    for (int i = 0; i < dst_count; i++) {
        const int hit = i < g_pass.ngen && g_pass.gens[i] == dst_imgs[i];
        g_pass.direct_dst[i] = hit ? dst_imgs[i] : VK_NULL_HANDLE;
        if (hit) g_pass.direct_gens = i + 1;
        rel[i] = (VkImageMemoryBarrier){
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = g_qfam,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT,
            .image = dst_imgs[i],
            .subresourceRange = range,
            .srcAccessMask = hit ? VK_ACCESS_SHADER_WRITE_BIT : 0};
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, (uint32_t)dst_count, rel);
    g_pass.active = g_pass.from_queue = 1;
    g_pass.post_upscale = 0;
    g_pass.ow = g_pass.rw;
    g_pass.oh = g_pass.rh;
    *rw = g_pass.ow;
    *rh = g_pass.oh;
    return g_pass.ngen;
}

int vkp_pass_t2_size(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                     int *out_w, int *out_h) {
    if (g_dev_state != 1 || scene_w <= 0 || scene_h <= 0 || !draws || n <= 0)
        return 0;
    if (vkp_update_map(scene_w, scene_h) != 0) return 0;
    int input_w = scene_w, input_h = scene_h;
    struct vkp_draw source_draw;
    if (vkp_effects_upscaling() && effects_source_draw(scene_w, scene_h, draws, n, &source_draw)) {
        input_w = source_draw.dw;
        input_h = source_draw.dh;
    }
    int mapped_w = (int)(scene_w * g_map.kx + 0.5f), mapped_h = (int)(scene_h * g_map.ky + 0.5f);
    const int fx = vkp_effects_active();
    const int post_upscale = fx && upscale_after_generation() && vkp_effects_upscaling() &&
                             (mapped_w > input_w || mapped_h > input_h) &&
                             vkp_effects_prepare_generated(input_w, input_h, mapped_w, mapped_h);
    if (post_upscale) return 0;
    int ow = input_w, oh = input_h;
    if (fx) {
        if (!vkp_effects_sharpening()) { ow = scene_w; oh = scene_h; }
        /* An upscaling filter alone runs no chain on a picture it would not enlarge: that picture stays at its input size. */
        else if (vkp_effects_postprocessing() || mapped_w > input_w || mapped_h > input_h) {
            ow = mapped_w > 0 ? mapped_w : input_w; oh = mapped_h > 0 ? mapped_h : input_h;
        }
        if (ow > 4096) ow = 4096;
        if (oh > 4096) oh = 4096;
    }
    if (out_w) *out_w = ow;
    if (out_h) *out_h = oh;
    return ow > 0 && oh > 0;
}

int vkp_pass_begin_generate_t2(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                               struct vkp_image *linear_dst, int *rw, int *rh, VkFence *out_fence) {
    if (out_fence) *out_fence = VK_NULL_HANDLE;
    if (!linear_dst || !linear_dst->blit_dst || !linear_dst->image ||
        linear_dst->w <= 0 || linear_dst->h <= 0 || !out_fence)
        return -1;
    if (g_dev_state != 1 || !vkp_queue_supported() || !draws || n <= 0) return -1;
    if (g_pass.active) vkp_pass_abort();
    if (g_dev_state != 1 || vkp_update_map(scene_w, scene_h) != 0) return -1;

    int input_w = scene_w, input_h = scene_h;
    int pass_n = n, overlay_start = n;
    struct vkp_draw source_draw;
    const struct vkp_draw *pass_draws = draws;
    const int fx = vkp_effects_active();
    const int source_end = fx && vkp_effects_upscaling()
                               ? effects_source_draw(scene_w, scene_h, draws, n, &source_draw) : 0;
    if (source_end) {
        input_w = source_draw.dw;
        input_h = source_draw.dh;
        pass_draws = &source_draw;
        pass_n = 1;
        overlay_start = source_end;
    }
    int mapped_w = (int)(scene_w * g_map.kx + 0.5f), mapped_h = (int)(scene_h * g_map.ky + 0.5f);
    const int post_upscale = fx && upscale_after_generation() && vkp_effects_upscaling() &&
                             (mapped_w > input_w || mapped_h > input_h) &&
                             vkp_effects_prepare_generated(input_w, input_h, mapped_w, mapped_h);
    if (post_upscale) return -1;

    int has_blend = 0;
    for (int i = 0; i < n; i++) if (draws[i].blend) { has_blend = 1; break; }
    const int direct_detile = !fx && !has_blend && !linear_dst->staged &&
                              linear_dst->w == input_w && linear_dst->h == input_h;
    if (!direct_detile && ensure_scene_image(input_w, input_h) != 0) return -1;
    if (g_dev_state != 1) return -1;

    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    const VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                         .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    blendp_begin_frame();
    vkp_effects_begin_frame();
    sc_layer_share_npu();
    if (g_dev_state != 1) return -1; /* it may have waited for the GPU */
    stage_linear_dmabufs(cmd, draws, n);
    const VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    VkImageMemoryBarrier *bars = calloc((size_t)n + 1, sizeof(*bars));
    if (!bars) { g_vk.EndCommandBuffer(cmd); return -1; }
    int nb = 0;
    g_moved = NULL;
    VkImage compose_dst = direct_detile ? linear_dst->image : g_scene.img;
    bars[nb++] = (VkImageMemoryBarrier){
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = direct_detile ? VK_QUEUE_FAMILY_EXTERNAL : VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = direct_detile ? g_qfam : VK_QUEUE_FAMILY_IGNORED,
        .image = compose_dst,
        .subresourceRange = range,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    for (int i = 0; i < n; i++) {
        struct vkp_image *im = draws[i].img;
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == im) { seen = 1; break; }
        if (seen || !im) continue;
        struct vkp_external_client_barrier_pair pair;
        if (vkp_external_client_barrier_pair(
                im->image, g_qfam, foreign_image(im), im->blit_dst, &pair)) {
            bars[nb++] = pair.acquire;
        } else if (!im->blit_dst && !im->in_general) {
            bars[nb++] = (VkImageMemoryBarrier){
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                .oldLayout = VK_IMAGE_LAYOUT_PREINITIALIZED,
                .newLayout = VK_IMAGE_LAYOUT_GENERAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = im->image,
                .subresourceRange = range,
                .srcAccessMask = VK_ACCESS_HOST_WRITE_BIT,
                .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
            moved_add(im);
        }
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT |
                                 VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, (uint32_t)nb, bars);
    free(bars);

    VkImageBlit cover_blit;
    if (!find_opaque_cover(pass_draws, pass_n, input_w, input_h, 1, &cover_blit)) {
        VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
        g_vk.CmdClearColorImage(cmd, compose_dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
        VkMemoryBarrier mb = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                              .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                              .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 1, &mb, 0, NULL, 0, NULL);
    }
    for (int i = 0; i < pass_n; i++) {
        VkImageBlit blit;
        if (!pass_draws[i].img || !draw_to_scene_blit(&pass_draws[i], input_w, input_h, &blit)) continue;
        record_draw(cmd, &pass_draws[i], &blit, compose_dst, SCENE_FMT, input_w, input_h, VK_FILTER_LINEAR);
    }

    if (direct_detile) {
        release_external_client_draws(cmd, draws, n);
        const VkImageMemoryBarrier flush = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = g_qfam,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL,
            .image = linear_dst->image,
            .subresourceRange = range,
            .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = 0};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                0, 0, NULL, 0, NULL, 1, &flush);
    } else {
        if (fx) vkp_effects_set_formats(VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM, 0);
        if (!vkp_effects_sharpening()) { mapped_w = scene_w; mapped_h = scene_h; }
        int out_w = input_w, out_h = input_h;
        VkImage result = run_effects(cmd, draws, n, g_scene.img, input_w, input_h, mapped_w, mapped_h, &out_w, &out_h);
        if (!result || g_dev_state != 1) return -1; /* a failed split has already ended cmd */
        effects_overlay_draws(cmd, result, out_w, out_h, scene_w, scene_h,
                              draws ? draws + overlay_start : NULL, n - overlay_start);
        release_external_client_draws(cmd, draws, n);
        VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .srcOffsets = {{0, 0, 0}, {out_w, out_h, 1}},
                            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .dstOffsets = {{0, 0, 0}, {linear_dst->w, linear_dst->h, 1}}};
        blit_to_layer(cmd, result, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, linear_dst, &blit,
                      (out_w == linear_dst->w && out_h == linear_dst->h) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
    }

    VkFence fence = vkp_pass_queue();
    g_pass.queued = 0;
    g_pass.active = 0;
    g_pass.direct_gens = 0;
    if (fence == VK_NULL_HANDLE) return -1;
    g_queued_upscale = (struct queued_upscale){0};
    if (rw) *rw = linear_dst->w;
    if (rh) *rh = linear_dst->h;
    *out_fence = fence;
    return 0;
}

int vkp_pass_take_finished(void) {
    const int fd = g_pass.finished_fd;
    g_pass.finished_fd = -1;
    return fd;
}

static int send_queued_pass(VkCommandBuffer cmd, int gpu_wait) {
    if (g_dev_state != 1) return -1;
    const int k = (int)(g_flights_out % FLIGHTS);
    const VkPipelineStageFlags stage = g_pass.direct_gens
        ? (VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
        : VK_PIPELINE_STAGE_TRANSFER_BIT;
    const VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd,
                             .waitSemaphoreCount = gpu_wait ? 1u : 0u, .pWaitSemaphores = gpu_wait ? &g_wait_sem : NULL,
                             .pWaitDstStageMask = gpu_wait ? &stage : NULL,
                             .signalSemaphoreCount = 1, .pSignalSemaphores = &g_flight[k].finished};
    barrier_all(cmd);
    VkResult r = g_vk.EndCommandBuffer(cmd);
    if (r == VK_SUCCESS) r = timed_wait(g_flight[k].out_done, 1000000000ULL);
    if (r == VK_SUCCESS) r = g_vk.ResetFences(g_dev, 1, &g_flight[k].out_done);
    if (r == VK_SUCCESS) r = g_vk.QueueSubmit(g_queue, 1, &si, g_flight[k].out_done);
    if (r != VK_SUCCESS) {
        refuse_queue();
        if (r == VK_ERROR_DEVICE_LOST) device_lost("queued layer pass");
        else LOGE("layer: queued pass submit failed (%d)", (int)r);
        return -1;
    }
    g_cmds[0] = g_flight[k].out;
    g_flight[k].out = cmd;
    const VkSemaphore waited = g_wait_sem;
    g_wait_sem = g_flight[k].wait;
    g_flight[k].wait = waited;
    g_flights_out++;
    g_unsettled = 1;
    const VkSemaphoreGetFdInfoKHR gi = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR,
                                        .semaphore = g_flight[k].finished,
                                        .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT};
    if (g_export_sem_fd(g_dev, &gi, &g_pass.finished_fd) != VK_SUCCESS) {
        g_pass.finished_fd = -1;
        refuse_queue();   /* waits for the pass */
        if (vkp_completion_unknown()) return -1;
    }
    return 0;
}

static int pass_begin_impl(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                           const struct vkp_hdr_frame *hf, int generate, int *rw, int *rh) {
    if (g_pass.active) vkp_pass_abort();
    g_pass.ngen = 0;
    g_pass.direct_gens = 0;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    int input_w = scene_w, input_h = scene_h;
    int pass_n = n, overlay_start = n;
    struct vkp_draw source_draw;
    const struct vkp_draw *pass_draws = draws;
    const int source_end = !hf && vkp_effects_upscaling()
                               ? effects_source_draw(scene_w, scene_h, draws, n, &source_draw) : 0;
    if (source_end) {
        input_w = source_draw.dw;
        input_h = source_draw.dh;
        effects_source_note(scene_w, scene_h, draws, n, input_w, input_h,
                            (int)(scene_w * g_map.kx + 0.5f), (int)(scene_h * g_map.ky + 0.5f));
        pass_draws = &source_draw;
        pass_n = 1;
        overlay_start = source_end;
    } else if (!hf && vkp_effects_upscaling()) {
        effects_source_note(scene_w, scene_h, draws, n, input_w, input_h,
                            (int)(scene_w * g_map.kx + 0.5f), (int)(scene_h * g_map.ky + 0.5f));
    }
    const int deep = hf && generate && !hf->tonemap && vkp_framegen_format_ok(FG_HDR_FMT) &&
                     ensure_img(&g_fgscene, scene_w, scene_h, FG_HDR_FMT,
                                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                                VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                                "HDR frame generation (scene)") == 0;
    const int narrow = hf && generate && !deep;
    int can_direct_qimg = generate && g_pass.queueable && !hf && !vkp_effects_active();
    for (int i = 0; can_direct_qimg && i < n; i++)
        if (draws && draws[i].blend) can_direct_qimg = 0;
    VkImage direct_qimg = can_direct_qimg ? vkp_framegen_queued_image(input_w, input_h, SCENE_FMT) : VK_NULL_HANDLE;
    if (hf && !deep && !narrow) {
        if (ensure_img(&g_hdrscene, scene_w, scene_h, HDR_FMT,
                       VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                       VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                       "HDR composition (picture)") != 0)
            return -1;
    } else if (!deep && !direct_qimg && ensure_scene_image(input_w, input_h) != 0) return -1;
    const VkFormat scene_fmt = deep ? FG_HDR_FMT : narrow || !hf ? SCENE_FMT : HDR_FMT;
    if (hf && generate) {
        static int said = -1;
        if (said != deep + 2 * hf->tonemap) {
            said = deep + 2 * hf->tonemap;
            droiddeck_log("color", hf->tonemap
                ? "frame generation runs on the tone-mapped picture in 8 bits, onto the game's display layer"
                : deep ? "frame generation runs on the HDR picture in FP16 (RGBA16F), onto the game's display layer"
                       : "frame generation runs on the HDR picture in 8 bits (the engine cannot take FP16 here), onto "
                         "the game's display layer: banding possible in smooth gradients");
        }
    }

    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    blendp_begin_frame();
    vkp_effects_begin_frame();
    sc_layer_share_npu();
    if (g_dev_state != 1) return -1; /* it may have waited for the GPU */
    stage_linear_dmabufs(cmd, draws, n);
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    VkImageMemoryBarrier *bars = calloc((size_t)n + 1, sizeof(*bars));
    if (!bars) { g_vk.EndCommandBuffer(cmd); return -1; }
    int nb = 0;
    g_moved = NULL;
    VkImage scene_img = deep ? g_fgscene.img : direct_qimg ? direct_qimg : (narrow || !hf ? g_scene.img : g_hdrscene.img);
    bars[nb++] = (VkImageMemoryBarrier){
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = scene_img, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    for (int i = 0; i < n; i++) {
        struct vkp_image *im = draws[i].img;
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == im) { seen = 1; break; }
        if (seen || !im) continue;
        struct vkp_external_client_barrier_pair pair;
        if (vkp_external_client_barrier_pair(
                im->image, g_qfam, foreign_image(im), im->blit_dst, &pair)) {
            bars[nb++] = pair.acquire;
        } else if (!im->blit_dst && !im->in_general) {
            bars[nb++] = (VkImageMemoryBarrier){
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_PREINITIALIZED,
                .newLayout = VK_IMAGE_LAYOUT_GENERAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = im->image, .subresourceRange = range,
                .srcAccessMask = VK_ACCESS_HOST_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
            moved_add(im);
        }
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT |
                                 VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, (uint32_t)nb, bars);
    free(bars);

    if (hf) {
        if (compose_hdr(cmd, draws, n, hf, scene_w, scene_h, scene_img, scene_fmt,
                        hf->tonemap ? HDRC_OUT_SDR : HDRC_OUT_PQ) != 0) {
            g_vk.EndCommandBuffer(cmd);
            return -1;
        }
        if (vkp_effects_active()) vkp_effects_set_formats(scene_fmt, scene_fmt, !hf->tonemap);
    } else {
        VkImageBlit cover_blit;
        if (!find_opaque_cover(pass_draws, pass_n, input_w, input_h, 1, &cover_blit)) {
            VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
            g_vk.CmdClearColorImage(cmd, scene_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
            VkMemoryBarrier mb = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                                  .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                                  .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
            g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                    0, 1, &mb, 0, NULL, 0, NULL);
        }
        for (int i = 0; i < pass_n; i++) {
            VkImageBlit blit;
            if (!pass_draws[i].img || !draw_to_scene_blit(&pass_draws[i], input_w, input_h, &blit)) continue;
            record_draw(cmd, &pass_draws[i], &blit, scene_img, SCENE_FMT, input_w, input_h,
                        VK_FILTER_LINEAR);
        }
        if (!direct_qimg && vkp_effects_active())
            vkp_effects_set_formats(VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM, 0);
    }

    int mapped_w = (int)(scene_w * g_map.kx + 0.5f), mapped_h = (int)(scene_h * g_map.ky + 0.5f);
    g_pass.post_upscale = generate && !hf && !direct_qimg && upscale_after_generation() && vkp_effects_active() && vkp_effects_upscaling() &&
                          (mapped_w > input_w || mapped_h > input_h) &&
                          vkp_effects_prepare_generated(input_w, input_h, mapped_w, mapped_h);
    if (g_pass.post_upscale) {
        static int last_input_w, last_input_h, last_output_w, last_output_h;
        if (input_w != last_input_w || input_h != last_input_h || mapped_w != last_output_w || mapped_h != last_output_h) {
            droiddeck_log("framegen", "post-upscale on the display layer: interpolate %dx%d, spatial filter each "
                          "frame to %dx%d", input_w, input_h, mapped_w, mapped_h);
            last_input_w = input_w; last_input_h = input_h;
            last_output_w = mapped_w; last_output_h = mapped_h;
        }
    }
    if (generate && !vkp_effects_sharpening()) { mapped_w = scene_w; mapped_h = scene_h; }
    g_pass.rw = input_w; g_pass.rh = input_h;
    VkImageLayout result_layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    if (direct_qimg) {
        g_pass.result = direct_qimg;
        g_pass.ow = g_pass.rw;
        g_pass.oh = g_pass.rh;
        result_layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    } else if (g_pass.post_upscale) {
        g_pass.ow = (int)(scene_w * g_map.kx + 0.5f);
        g_pass.oh = (int)(scene_h * g_map.ky + 0.5f);
        g_pass.result = vkp_effects_run_before_generated(cmd, scene_img, input_w, input_h, &g_pass.rw, &g_pass.rh);
    } else {
        g_pass.result = run_effects(cmd, draws, n, scene_img, input_w, input_h, mapped_w, mapped_h,
                                    &g_pass.rw, &g_pass.rh);
        g_pass.ow = g_pass.rw;
        g_pass.oh = g_pass.rh;
    }
    if (!g_pass.result) return -1;
    if (g_pass.post_upscale)
        g_queued_upscale = (struct queued_upscale){g_pass.rw, g_pass.rh, g_pass.ow, g_pass.oh};
    else if (generate && g_pass.rw == g_queued_upscale.w && g_pass.rh == g_queued_upscale.h)
        g_queued_upscale = (struct queued_upscale){0};
    effects_overlay_draws(cmd, g_pass.result, g_pass.rw, g_pass.rh, scene_w, scene_h,
                          draws ? draws + overlay_start : NULL, n - overlay_start);
    release_external_client_draws(cmd, draws, n);
    if (generate) {
        VkImageMemoryBarrier b = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = result_layout,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = g_pass.result, .subresourceRange = range,
            .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                0, 0, NULL, 0, NULL, 1, &b);
        vkp_framegen_set_layer_timing(1);
        int ngen = vkp_framegen_run(cmd, g_pass.result, VK_NULL_HANDLE, g_pass.rw, g_pass.rh, scene_fmt, g_pass.gens);
        if (g_dev_state != 1) { zfg_discard_history_update(); return -1; }
        if (ngen < 0) ngen = 0;
        g_pass.ngen = ngen > VKP_FG_MAX_GENERATIONS ? VKP_FG_MAX_GENERATIONS : ngen;
    }
    g_pass.active = 1;
    if (rw) *rw = g_pass.ow;
    if (rh) *rh = g_pass.oh;
    return 0;
}

/* A queued pass that is not shown is still sent: the next frame's generated images need the picture it copies. */
static int pass_fail(VkCommandBuffer cmd, int from_queue) {
    zfg_discard_history_update();
    const int direct_gens = g_pass.direct_gens;
    g_pass.direct_gens = 0;
    if (!from_queue) {
        g_vk.EndCommandBuffer(cmd);
        return -1;
    }
    send_queued_pass(cmd, 0);
    if (direct_gens > 0) vkp_queue_settle();
    const int fd = vkp_pass_take_finished();
    if (fd >= 0) close(fd);
    return -1;
}

static int pass_finish(const VkImage *srcs, VkImageLayout src_layout, struct vkp_image *const *dsts, int n,
                       int wait_fd) {
    if (!g_pass.active) { vkp_framegen_timing_aborted(); zfg_discard_history_update(); if (wait_fd >= 0) close(wait_fd); return -1; }
    g_pass.active = 0;
    const int from_queue = g_pass.from_queue;
    g_pass.from_queue = 0;
    const int direct_gens = g_pass.direct_gens;
    if (g_dev_state != 1) { g_pass.direct_gens = 0; vkp_framegen_timing_aborted(); zfg_discard_history_update(); if (wait_fd >= 0) close(wait_fd); return -1; }
    VkCommandBuffer cmd = g_cmds[0];
    for (int i = 0; i < n; i++) {
        if (dsts[i] && dsts[i]->blit_dst) continue;
        if (wait_fd >= 0) close(wait_fd);
        vkp_framegen_timing_aborted();
        return pass_fail(cmd, from_queue);
    }
    const int gpu_wait = take_wait_fd(wait_fd);
    if (gpu_wait < 0) { vkp_framegen_timing_aborted(); return pass_fail(cmd, from_queue); }
    const int post_upscale = g_pass.post_upscale && src_layout == VK_IMAGE_LAYOUT_GENERAL;
    for (int i = 0; i < n; i++) {
        struct vkp_image *dst = dsts[i];
        VkImage src = srcs[i];
        if (i < direct_gens && i < VKP_FG_MAX_GENERATIONS &&
            dst->image == g_pass.direct_dst[i] && src == dst->image)
            continue;
        int sw = g_pass.rw, sh = g_pass.rh;
        if (post_upscale)
            src = vkp_effects_run_generated(cmd, src, g_pass.rw, g_pass.rh, g_pass.ow, g_pass.oh,
                                            from_queue && src == g_pass.result ? VKP_FX_QUEUED_SLOT : i, &sw, &sh);
        if (!src) { g_pass.direct_gens = 0; vkp_framegen_timing_aborted(); zfg_discard_history_update(); return -1; }
        VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .srcOffsets = {{0, 0, 0}, {sw, sh, 1}},
                            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .dstOffsets = {{0, 0, 0}, {dst->w, dst->h, 1}}};
        blit_to_layer(cmd, src, src_layout, dst, &blit,
                      (sw == dst->w && sh == dst->h) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
    }
    if (from_queue) {
        const int r = send_queued_pass(cmd, gpu_wait);
        g_pass.direct_gens = 0;
        return r;
    }
    g_pass.direct_gens = 0;
    g_vk.EndCommandBuffer(cmd);

    VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd,
                       .waitSemaphoreCount = gpu_wait ? 1u : 0u, .pWaitSemaphores = gpu_wait ? &g_wait_sem : NULL,
                       .pWaitDstStageMask = gpu_wait ? &wait_stage : NULL};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr != VK_SUCCESS) {
        vkp_framegen_timing_aborted();
        zfg_discard_history_update();
        if (qr == VK_ERROR_DEVICE_LOST) device_lost("layer pass");
        else LOGE("layer: effects pass submit failed (%d)", (int)qr);
        return -1;
    }
    moved_submitted();
    vkp_framegen_timing_submitted();
    zfg_commit_history_update();
    VkResult fr = timed_wait(g_fence, 1000000000ULL);
    if (fr == VK_ERROR_DEVICE_LOST) { vkp_framegen_timing_aborted(); device_lost("layer pass"); return -1; }
    if (fr != VK_SUCCESS) { vkp_framegen_timing_aborted(); LOGE("layer: effects pass fence wait -> %s", vk_result_name(fr)); return -1; }
    vkp_framegen_timing_completed();
    if (post_upscale) vkp_effects_release_generated_sources();
    vkp_framegen_completed();
    return 0;
}

int vkp_pass_copy_to(struct vkp_image *dst, int wait_fd) {
    return pass_finish(&g_pass.result, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, &dst, 1, wait_fd);
}

int vkp_pass_copy_generated(struct vkp_image *const *dsts, int n, struct vkp_image *real, int wait_fd) {
    VkImage srcs[VKP_FG_MAX_GENERATIONS + 1];
    struct vkp_image *all[VKP_FG_MAX_GENERATIONS + 1];
    if (n > g_pass.ngen) n = g_pass.ngen;
    for (int i = 0; i < n; i++) { srcs[i] = g_pass.gens[i]; all[i] = dsts[i]; }
    if (real) { srcs[n] = g_pass.result; all[n] = real; }
    return pass_finish(srcs, VK_IMAGE_LAYOUT_GENERAL, all, n + (real ? 1 : 0), wait_fd);
}

void vkp_pass_abort(void) {
    vkp_framegen_timing_aborted();
    zfg_discard_history_update();
    if (!g_pass.active) return;
    const int from_queue = g_pass.from_queue;
    g_pass.active = g_pass.from_queue = g_pass.direct_gens = 0;
    if (g_dev_state != 1) return;
    pass_fail(g_cmds[0], from_queue);
}
