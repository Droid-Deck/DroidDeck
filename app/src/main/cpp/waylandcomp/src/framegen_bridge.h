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
void vkp_framegen_set_lsfg_npu_hud_hold(int on);
void vkp_framegen_set_lsfg_game(unsigned generation);
unsigned vkp_framegen_applied_lsfg_game(void);
/* 1 with LSFG's motion estimation on the NPU. */
int vkp_framegen_lsfg_npu(void);
void vkp_framegen_set_tuning(float flow_scale, float refresh_hz);
void vkp_framegen_set_ddfg_tuning(int model, int perf_preset);
/* 3 = LSFG 3.1, 4 = LSFG 4 (needs a Lossless.dll from Lossless Scaling 3.3 or later). */
void vkp_framegen_set_lsfg_model(int model);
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
/* ZeroFG with its pacer on: the pacer only times frames that go through the compositor pass. */
int vkp_framegen_pacer_needs_pass(void);
/* Reset pacing history when a planned real-frame pair is aborted before presentation. */
void vkp_framegen_pacer_abort(void);
/* Refresh planned for output k of the last run (k == gens: its real frame; 0: use layer timing). */
void vkp_framegen_output_planned(int k, int gens, int64_t *planned);
/* The last run's GPU work finished (the compositor's fence signalled). */
void vkp_framegen_completed(void);
/* Resolve DDFG GPU timestamp samples against compositor command-buffer submission. */
void vkp_framegen_timing_submitted(void);
void vkp_framegen_timing_completed(void);
void vkp_framegen_timing_aborted(void);
/* The frame recorded last was never sent to the GPU: the engine copies a new one before it generates again. */
void vkp_framegen_history_lost(void);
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
/* LSFG on the GPU: the pass vkp_framegen_run recorded last is sent without a wait (vk_present.h); only one recorded with LSFG. */
int vkp_framegen_pass_queues(void);
/* Refreshes per game frame, zero if unknown. FRAMEGEN_REDRAW keeps the existing LSFG history. */
void vkp_framegen_set_room(float refreshes);
int vkp_framegen_queue_ready(int make_room);
int vkp_framegen_queue_out(VkCommandBuffer cmd, VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h);
void vkp_framegen_queue_shown(int generated);
void vkp_framegen_queue_drop(void);
int vkp_framegen_answer_fd(void);

/* Immediate PR #3674 / Tier 1 Direct-Compose & Direct-Generate hooks. */
VkImage vkp_framegen_queued_image(int w, int h, VkFormat fmt);
int vkp_framegen_queue_peek(int make_room, int *w, int *h, int *ngen);
int vkp_framegen_queue_out_direct(VkCommandBuffer cmd, const VkImage *dst_images,
                                  const VkImageView *dst_views, int dst_count,
                                  VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h);

/* Tier 2: Full NPU Mipmaps + Flow + Generate -> Direct Linear AHB Scanout. */
#ifndef FRAMEGEN_ENGINE_H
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
#endif

void vkp_framegen_set_t2_callbacks(const fge_t2_callbacks *cb);
void vkp_framegen_t2_set_rot(int rot);
int  vkp_framegen_t2_supported(int w, int h);
int  vkp_framegen_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, int w, int h);
int  vkp_framegen_t2_take(int make_room, fge_t2_done *out);
void vkp_framegen_t2_forget_fd(int fd);

/* vk_present.c, for an engine while vkp_framegen_run records a frame. A frame for the display layer can leave on its own:
 * all that is recorded of it goes to the GPU, nothing of it is shown yet and nothing waits for it. The fence returned is
 * signalled when the GPU is through with it (VK_NULL_HANDLE: the GPU did not take it). It belongs to the presenter and
 * serves another frame after VKP_QUEUE_FRAMES more, so fewer than that may be on their way. */
#define VKP_QUEUE_FRAMES 6
/* LSFG's own passes on the GPU (vkp_framegen_pass_queues): at most this many on their way, the next one waits for the oldest. */
#define VKP_GPU_QUEUE_FRAMES 4
int vkp_queue_supported(void);
int vkp_pass_can_queue(void);
VkFence vkp_pass_queue(void);

#endif
