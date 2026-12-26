#ifndef FRAMEGEN_ENGINE_H
#define FRAMEGEN_ENGINE_H
#include <stdint.h>
#ifndef VK_USE_PLATFORM_ANDROID_KHR
#define VK_USE_PLATFORM_ANDROID_KHR
#endif
#include <vulkan/vulkan.h>

#ifdef __cplusplus
extern "C" {
#endif

const void *fge_probe(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkFormat ring_fmt);
void fge_device_lost(void);
void fge_device_ready(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkDevice dev, VkQueue queue, uint32_t qfam, int features_enabled);
int fge_caps_ok(int kind);
const char *fge_caps_reason(int kind);
int fge_format_ok(int kind, VkFormat fmt);
int fge_engine_available(int kind);

int fge_start(int kind, const char *cache_path);
void fge_stop(void);
int fge_unavailable(void);
int fge_configure(uint32_t multiplier, uint32_t target_fps, float flow_scale, float refresh_hz,
                   int model, int perf_preset);
int fge_prepare(uint32_t w, uint32_t h, VkFormat fmt);
uint32_t fge_plan(uint32_t capacity, uint64_t source_frames, float presented_rate);
int fge_process(VkCommandBuffer cmd, VkImage source, VkImageView source_view,
                uint32_t w, uint32_t h, VkFormat fmt, uint64_t sequence, uint32_t gens);
/* Nonzero when it wrote the target image. */
int fge_generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
                 uint32_t w, uint32_t h);
void fge_forget_targets(void);
void fge_timing_submitted(void);
void fge_timing_completed(void);
void fge_timing_aborted(void);
void fge_set_layer_timing(int layer);
/* The phases the pacer chose for the next pair's generated frames (engines that can take any phase). */
void fge_set_phases(const float *phases, uint32_t count);
/* The phase generated frame [index] of [count] shows. */
float fge_phase(uint32_t index, uint32_t count);

uint32_t fge_pacer_plan(uint32_t multiplier, int64_t period_ns, int64_t vsync_ns, int64_t issue_ns, uint32_t max_generated,
                        int64_t *present_ns, float *phases);
void fge_pacer_completed(int64_t issue_ns, int64_t done_ns);
void fge_pacer_shown(int64_t planned_ns, int64_t shown_ns);
void fge_pacer_reset(void);
/* The last fge_pacer_plan's generated frames skipped and whether it held B one vsync for an early game frame. */
void fge_pacer_last(uint32_t *skipped, int *held);
void fge_telemetry(float *accepted, float *source_rate, float *thermal);
void fge_configure_lsfg_npu(int on, const char *dsp_dir, const char *params_dir);
void fge_configure_npu_fg(const char *data_dir, const char *graph_path, const char *arch, int system_runtime);
int fge_lsfg_npu_active(void);
uint32_t fge_lsfg_npu_frame(VkCommandBuffer cmd, VkImage source, uint32_t planned, const VkImage *images,
                            const VkImageView *views, uint32_t capacity, uint32_t serial);
int fge_lsfg_npu_queues(void);
VkImage fge_lsfg_npu_queued_image(uint32_t w, uint32_t h, VkFormat fmt);
int fge_lsfg_npu_queue_ready(int make_room);
int fge_lsfg_npu_queue_peek(int make_room, uint32_t *w, uint32_t *h, uint32_t *ngen);
uint32_t fge_lsfg_npu_queue_out(VkCommandBuffer cmd, const VkImage *images, const VkImageView *views, uint32_t capacity,
                                VkImage *real, uint32_t *w, uint32_t *h);
void fge_lsfg_npu_queue_drop(void);
int fge_lsfg_npu_answer_fd(void);

#ifndef FGE_T2_TYPES_DEFINED
#define FGE_T2_TYPES_DEFINED
typedef struct fge_t2_buf {
    int fd;               /* DMA-BUF fd of linear RGBA8 AHardwareBuffer (borrowed; engine dups on register) */
    uint32_t stride;      /* row stride in bytes */
    uint32_t size;        /* total buffer bytes (>= stride * h) */
    int32_t slot_id;      /* caller-owned pool/ring index */
    void *handle;         /* caller-owned opaque handle (e.g. AHardwareBuffer *) */
} fge_t2_buf;

typedef struct fge_t2_callbacks {
    void *ctx;
    /* Called on NPU worker thread: acquire up to `want` free linear RGBA8 display AHB slots of size w x h
     * (waiting on SF release_fd). Returns count acquired (0..want) and populates out[0..count-1]. */
    int (*acquire_out)(void *ctx, uint32_t w, uint32_t h, int want, fge_t2_buf *out);
    /* Called on NPU worker thread if a frame fails after acquire_out so display slots are returned idle. */
    void (*abort_out)(void *ctx, const fge_t2_buf *out, int n);
} fge_t2_callbacks;

typedef struct fge_t2_done {
    uint32_t w, h;
    int ngen;                         /* 0..VKP_FG_MAX_GENERATIONS generated linear AHBs finished by DSP */
    int out_rot;                      /* 0=landscape, 1=90 CW portrait (h x w), 3=270 CW portrait (h x w) */
    int real_ready;                   /* 1 when the real input GPU fence completed; 0 if input wait failed */
    fge_t2_buf gen[3];                /* finished generated display AHBs (cache-flushed by DSP) */
    fge_t2_buf real;                  /* the real linear input AHB (finished by GPU detile blit) */
    fge_t2_buf real_rot;              /* pre-rotated real display AHB (slot_id >= 0 when out_rot != 0) */
} fge_t2_done;
#endif

void fge_lsfg_npu_set_t2_callbacks(const fge_t2_callbacks *cb);
void fge_lsfg_npu_set_hud_hold(int on);
void fge_lsfg_npu_t2_set_rot(int rot);
int  fge_lsfg_npu_t2_supported(uint32_t w, uint32_t h);
int  fge_lsfg_npu_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, uint32_t w, uint32_t h,
                            uint32_t planned, uint32_t serial);
int  fge_lsfg_npu_t2_take(int make_room, fge_t2_done *out);
void fge_lsfg_npu_t2_forget_fd(int fd);

void fge_frame_done(void);
void fge_idle(void);
const char *fge_engine_name(int kind);
const char *fge_build_info(void);

#ifdef __cplusplus
}
#endif
#endif
