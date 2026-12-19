#define _GNU_SOURCE
#include "sc_layer.h"
#include "ahb_swapchain.h"
#include "droiddeck_color.h"
#include "vk_present.h"
#include "framegen_bridge.h"
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <android/rect.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <linux/sync_file.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define FOURCC(a, b, c, d) \
    ((uint32_t)(a) | ((uint32_t)(b) << 8) | ((uint32_t)(c) << 16) | ((uint32_t)(d) << 24))
#define DRM_ABGR8888 FOURCC('A', 'B', '2', '4')
#define DRM_ABGR2101010 FOURCC('A', 'B', '3', '0')
#define AHB_RGBA8 AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM
#define AHB_RGB10A2 AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM
#define MOD_LINEAR 0ULL
#define MOD_QCOM_COMPRESSED 0x0500000000000001ULL

struct droiddeck_native_handle { int version; int numFds; int numInts; int data[]; };


typedef struct ASurfaceControl ASurfaceControl;
typedef struct ASurfaceTransaction ASurfaceTransaction;
typedef struct ASurfaceTransactionStats ASurfaceTransactionStats;
typedef void (*sc_complete_fn)(void *context, ASurfaceTransactionStats *stats);

struct droiddeck_color_xy { float x, y; };
struct droiddeck_hdr_smpte2086 {
    struct droiddeck_color_xy displayPrimaryRed, displayPrimaryGreen, displayPrimaryBlue, whitePoint;
    float maxLuminance, minLuminance;
};
struct droiddeck_hdr_cta861_3 { float maxContentLightLevel, maxFrameAverageLightLevel; };

static struct {
    ASurfaceControl *(*createFromWindow)(ANativeWindow *, const char *);
    void (*release)(ASurfaceControl *);
    ASurfaceTransaction *(*txCreate)(void);
    void (*txDelete)(ASurfaceTransaction *);
    void (*txApply)(ASurfaceTransaction *);
    void (*setBuffer)(ASurfaceTransaction *, ASurfaceControl *, AHardwareBuffer *, int);
    void (*setZOrder)(ASurfaceTransaction *, ASurfaceControl *, int32_t);
    void (*setVisibility)(ASurfaceTransaction *, ASurfaceControl *, int8_t);
    void (*setGeometry)(ASurfaceTransaction *, ASurfaceControl *, const ARect *, const ARect *, int32_t);
    void (*setBufferTransparency)(ASurfaceTransaction *, ASurfaceControl *, int8_t);
    void (*reparent)(ASurfaceTransaction *, ASurfaceControl *, ASurfaceControl *);
    void (*setOnComplete)(ASurfaceTransaction *, void *, sc_complete_fn);
    int (*prevReleaseFence)(ASurfaceTransactionStats *, ASurfaceControl *);
    int (*presentFence)(ASurfaceTransactionStats *);
    int64_t (*latchTime)(ASurfaceTransactionStats *);
    void (*setFrameRate)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t);
    void (*setFrameRateStrategy)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t, int8_t);
    void (*setBufferDataSpace)(ASurfaceTransaction *, ASurfaceControl *, int32_t);
    void (*setHdrMetadata_smpte2086)(ASurfaceTransaction *, ASurfaceControl *, const struct droiddeck_hdr_smpte2086 *);
    void (*setHdrMetadata_cta861_3)(ASurfaceTransaction *, ASurfaceControl *, const struct droiddeck_hdr_cta861_3 *);
    const void *(*getNativeHandle)(const AHardwareBuffer *);
    void (*setDesiredHdrHeadroom)(ASurfaceTransaction *, ASurfaceControl *, float);
    void (*setEnableBackPressure)(ASurfaceTransaction *, ASurfaceControl *, bool);
    void (*setDesiredPresentTime)(ASurfaceTransaction *, int64_t);
    int state;
} api;

#define ASC_VISIBILITY_HIDE 0
#define ASC_VISIBILITY_SHOW 1
#define ASC_TRANSPARENCY_TRANSLUCENT 1
#define ASC_TRANSPARENCY_OPAQUE 2

static int load_api(void) {
    if (api.state) return api.state == 1 ? 0 : -1;
    api.state = -1;
    void *nw = dlopen("libnativewindow.so", RTLD_NOW | RTLD_NOLOAD);
    if (!nw) nw = dlopen("libnativewindow.so", RTLD_NOW);
    api.getNativeHandle = nw ? dlsym(nw, "AHardwareBuffer_getNativeHandle") : NULL;
    if (!api.getNativeHandle) {
        droiddeck_log("layer", "unavailable: libnativewindow.so has no AHardwareBuffer_getNativeHandle");
        return -1;
    }
    void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_NOLOAD);
    if (!lib) lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) { droiddeck_log("layer", "unavailable: dlopen(libandroid.so): %s", dlerror()); return -1; }
#define SYM(field, name) api.field = dlsym(lib, name)
    SYM(createFromWindow, "ASurfaceControl_createFromWindow");
    SYM(release, "ASurfaceControl_release");
    SYM(txCreate, "ASurfaceTransaction_create");
    SYM(txDelete, "ASurfaceTransaction_delete");
    SYM(txApply, "ASurfaceTransaction_apply");
    SYM(setBuffer, "ASurfaceTransaction_setBuffer");
    SYM(setZOrder, "ASurfaceTransaction_setZOrder");
    SYM(setVisibility, "ASurfaceTransaction_setVisibility");
    SYM(setGeometry, "ASurfaceTransaction_setGeometry");
    SYM(setBufferTransparency, "ASurfaceTransaction_setBufferTransparency");
    SYM(reparent, "ASurfaceTransaction_reparent");
    SYM(setOnComplete, "ASurfaceTransaction_setOnComplete");
    SYM(prevReleaseFence, "ASurfaceTransactionStats_getPreviousReleaseFenceFd");
    SYM(presentFence, "ASurfaceTransactionStats_getPresentFenceFd");
    SYM(latchTime, "ASurfaceTransactionStats_getLatchTime");
    SYM(setFrameRate, "ASurfaceTransaction_setFrameRate");
    SYM(setFrameRateStrategy, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
    SYM(setBufferDataSpace, "ASurfaceTransaction_setBufferDataSpace");
    SYM(setHdrMetadata_smpte2086, "ASurfaceTransaction_setHdrMetadata_smpte2086");
    SYM(setHdrMetadata_cta861_3, "ASurfaceTransaction_setHdrMetadata_cta861_3");
    SYM(setDesiredHdrHeadroom, "ASurfaceTransaction_setDesiredHdrHeadroom");
    SYM(setEnableBackPressure, "ASurfaceTransaction_setEnableBackPressure");
    SYM(setDesiredPresentTime, "ASurfaceTransaction_setDesiredPresentTime");
#undef SYM
    if (!api.createFromWindow || !api.release || !api.txCreate || !api.txDelete || !api.txApply ||
        !api.setBuffer || !api.setZOrder || !api.setVisibility || !api.setGeometry ||
        !api.setBufferTransparency || !api.reparent || !api.setOnComplete || !api.prevReleaseFence) {
        droiddeck_log("layer", "unavailable: libandroid.so lacks part of the ASurfaceControl API (Android 10+)");
        return -1;
    }
    api.state = 1;
    return 0;
}









#define ASC_FRAME_RATE_COMPAT_DEFAULT 0
#define ASC_CHANGE_FRAME_RATE_ALWAYS  1

static _Atomic float g_fps_want;

void sc_layer_set_frame_rate(float fps) {
    atomic_store(&g_fps_want, fps > 0.0f ? fps : 0.0f);
}


/* Queued frames have more pictures out at once. */
#define POOL_MAX 16
#define POOL_GAME 8

struct slot {
    AHardwareBuffer *ahb;
    struct vkp_image *img;
    int w, h;
    uint32_t fmt;
    int release_fd;
    int busy;
    uint64_t generation;
    int64_t used_ns;
    int linear;
    int dmabuf_fd;
    uint32_t stride;
    uint32_t size;
};

#define T2_IN_RING 8
struct t2_in_slot {
    AHardwareBuffer *ahb;
    struct vkp_image *img;
    int fd;
    uint32_t stride, size;
    int w, h;
    int release_fd;
    int npu_refs;
    int sf_busy;
    uint64_t gpu_mark;
    uint64_t generation;
};

struct layer {
    const char *name;
    int32_t z;
    int pool_n;
    struct slot slots[POOL_MAX];
    ASurfaceControl *sc;
    ANativeWindow *win;
    int shown;
    int cur_slot;
    int cur_t2_in_slot;
    void *cur_token;
    ARect geo_src, geo_dst;
    int geo_transform;
    int geo_valid;
    int alloc_tier;
    unsigned import_failed_fmts;
    uint64_t pool_modifier;
    int first_logged;
    int64_t drop_logged_ns;
    unsigned drops_unlogged;

    int logged_w, logged_h, logged_tier;
    uint32_t logged_fmt;
    uint64_t logged_mod;
    int votes_rate;
    float fps_applied;
    int recreate_pending;
    int pending_callbacks;

    int32_t ds_applied;

    uint32_t md_applied;
    float hr_applied;
};

static struct layer g_layers[SC_LAYER_COUNT];
static int g_game_clipped;
static int g_game_queued;

void sc_layer_begin_scene(void) { g_game_clipped = g_game_queued = 0; }
int sc_layer_scene_queued(void) { return g_game_queued; }
int sc_layer_needs_backdrop(void) { return g_layers[SC_LAYER_GAME].shown || g_game_clipped; }

static void hide_clipped_game(void) {
    sc_layer_hide();
    g_game_clipped = 1;
}
static struct t2_in_slot g_t2_in[T2_IN_RING];
static int g_t2_taken_prev = -1;
static int g_t2_callbacks_set;
#define T2_RETIRE_MAX (POOL_MAX * 2)
static struct { AHardwareBuffer *ahb; int fd; } g_t2_retire[T2_RETIRE_MAX];
static int g_t2_retire_n;
static void apply_frame_rate(ASurfaceTransaction *tx, struct layer *l);
static void coverage_text(const struct layer *l, char *out, size_t n);
static int overlay_slot(struct layer *l, struct vkp_image *src, int *idx, int *wait_fd);
static int overlay_shown(struct layer *l, int idx, const int geo[8], int translucent);
static void queue_drop(struct layer *l);
static void t2_flush_retired(void);
static void t2_in_release(struct layer *l, int force_all);
static int g_layers_ready;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_pending_cb;
/* Only the compositor compares surface pointers. Android callbacks use the
 * generation so late completions cannot debit the next window's originals. */
static const void *g_original_owner;
static uint64_t g_original_generation, g_original_revision;
static int g_pending_originals;

static void select_original_locked(const void *owner) {
    if (!owner || owner == g_original_owner) return;
    g_original_owner = owner;
    g_original_generation++;
    g_pending_originals = 0;
}

static unsigned g_stat_layer_frames;
static pthread_mutex_t g_timeline_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t g_timeline_present_ns, g_timeline_deadline_ns, g_timeline_period_ns;
static int g_timeline_late;
static int64_t g_cadence_seen_ns, g_cadence_gap_ns, g_cadence_target_ns;
static int g_group_frames = 1, g_group_index;
static int g_showing_queued;
static int g_group_cut;        /* the group being shown left a generated image out */
static int64_t g_cut_next_ns;  /* after such a group: the refresh the next one starts on (0: none) */
static unsigned g_stat_aimed_next, g_stat_aimed_later, g_stat_aimed_even;
static int g_two_logged;
static AHardwareBuffer *g_blank;
static ASurfaceControl *g_base_sc;
static ASurfaceTransaction *g_base_hide;
static int g_base_w, g_base_h, g_base_shown;

static void layers_init(void) {
    if (g_layers_ready) return;
    g_layers_ready = 1;
    g_layers[SC_LAYER_GAME] = (struct layer){.name = "droiddeck_wayland_game", .z = 1, .pool_n = POOL_GAME,
                                             .cur_slot = -1, .cur_t2_in_slot = -1, .votes_rate = 1, .fps_applied = -1.0f,
                                             .hr_applied = -1.0f, .ds_applied = -1};
    g_layers[SC_LAYER_OVERLAY] = (struct layer){.name = "droiddeck_wayland_overlay", .z = 2, .pool_n = 3,
                                                .cur_slot = -1, .cur_t2_in_slot = -1, .votes_rate = 0, .fps_applied = -1.0f,
                                                .hr_applied = -1.0f, .ds_applied = -1};
    for (int i = 0; i < SC_LAYER_COUNT; i++)
        for (int j = 0; j < POOL_MAX; j++) {
            g_layers[i].slots[j].release_fd = -1;
            g_layers[i].slots[j].dmabuf_fd = -1;
        }
    for (int i = 0; i < T2_IN_RING; i++) {
        g_t2_in[i].fd = -1;
        g_t2_in[i].release_fd = -1;
    }
    g_t2_taken_prev = -1;
}

static struct layer *layer_of(int id) {
    layers_init();
    return (id >= 0 && id < SC_LAYER_COUNT) ? &g_layers[id] : NULL;
}

struct complete_ctx {
    struct sc_layer_feedback feedback;
    uint64_t original_generation;
    ASurfaceControl *sc;
    int layer;
    int prev_slot;
    uint64_t prev_generation;
    int prev_t2_in_slot;
    uint64_t prev_t2_in_generation;
    void *prev_token;
    int retire;
};

static int64_t now_ns(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

void sc_layer_frame_timeline(int64_t present_ns, int64_t deadline_ns, int64_t period_ns) {
    pthread_mutex_lock(&g_timeline_lock);
    g_timeline_present_ns = present_ns;
    g_timeline_deadline_ns = deadline_ns;
    g_timeline_period_ns = period_ns;
    pthread_mutex_unlock(&g_timeline_lock);
}

static int64_t cadence_target(int64_t now, int64_t earliest, int64_t period) {
    const int64_t gap = now - g_cadence_seen_ns;
    g_cadence_seen_ns = now;
    if (gap <= 0 || gap > 8 * period) {
        g_cadence_gap_ns = 0;
        g_cadence_target_ns = earliest;
        return earliest;
    }
    g_cadence_gap_ns = g_cadence_gap_ns ? (g_cadence_gap_ns * 15 + gap) / 16 : gap;
    const int64_t steps = (g_cadence_gap_ns + period / 2) / period;
    const int64_t even = g_cadence_target_ns + steps * period;
    int64_t target = earliest;
    if (steps >= 1 && llabs(g_cadence_gap_ns - steps * period) < period / 8 &&
        even > earliest + period / 2 && even < earliest + steps * period + period / 2) {
        target = even;
        g_stat_aimed_even++;
    }
    g_cadence_target_ns = target;
    return target;
}

static int64_t g_planned_next_ns;

void sc_layer_set_planned(int64_t present_ns) {
    pthread_mutex_lock(&g_lock);
    g_planned_next_ns = present_ns;
    pthread_mutex_unlock(&g_lock);
}

void sc_layer_timeline(int64_t *present_ns, int64_t *period_ns) {
    pthread_mutex_lock(&g_timeline_lock);
    *present_ns = g_timeline_present_ns;
    *period_ns = g_timeline_period_ns;
    pthread_mutex_unlock(&g_timeline_lock);
}

void sc_layer_cadence_info(int64_t *gap_ns, int *group_frames) {
    if (gap_ns) *gap_ns = g_cadence_gap_ns;
    if (group_frames) *group_frames = g_group_frames;
}

static int64_t separate_present_target(int64_t target, int64_t period, int64_t gap, int ordinary) {
    static int64_t previous, previous_period;
    /* SurfaceFlinger can latch only one buffer per refresh. Use at most one spare
     * refresh, without feeding the delay back into the cadence estimate. */
    if (ordinary && previous && period == previous_period) {
        if (gap > period + period / 8 && llabs(target - previous) < period / 2)
            target += period;
        else if (target < previous && previous - target <= period)
            target = previous;
    }
    previous = ordinary ? target : 0;
    previous_period = period;
    return target;
}

static void apply_present_time(ASurfaceTransaction *tx, int game) {
    pthread_mutex_lock(&g_lock);
    const int64_t planned = game ? g_planned_next_ns : 0;
    if (game) {
        g_planned_next_ns = 0;
    }
    pthread_mutex_unlock(&g_lock);
    if (!api.setDesiredPresentTime) return;
    pthread_mutex_lock(&g_timeline_lock);
    const int64_t present = g_timeline_present_ns, deadline = g_timeline_deadline_ns, period = g_timeline_period_ns;
    pthread_mutex_unlock(&g_timeline_lock);
    const int64_t now = now_ns();
    if (period <= 0 || now - deadline > 4 * period) return;
    int64_t ahead = now > deadline ? (now - deadline + period - 1) / period : -((deadline - now) / period);
    const int64_t slack = deadline + ahead * period - now;
    g_timeline_late = slack < (g_timeline_late ? period * 5 / 8 : period / 8);
    if (g_timeline_late) { ahead++; g_stat_aimed_later++; } else g_stat_aimed_next++;
    int64_t target = present + ahead * period;
    if (game && g_group_index > 0) {
        int64_t steps = (g_group_index * g_cadence_gap_ns / g_group_frames + period / 2) / period;
        if (steps < g_group_index || g_group_cut) steps = g_group_index;
        if (target < g_cadence_target_ns + steps * period) target = g_cadence_target_ns + steps * period;
    } else if (game) {
        const int64_t earliest = target;
        target = cadence_target(now, target, period);
        if (g_cut_next_ns) {
            /* The group before this one left an image out and showed the rest back to back: this one starts one refresh
             * before its even step, whether that step or the picture before it would have set its start. Each such
             * group makes the queue one picture shorter. A start this picture can no longer make is not asked for.
             * The value is used here once, at the first game picture after that group, and only for a picture shown
             * from the queue: a group that ends early, or frame generation going off, leaves nothing behind. */
            if (g_showing_queued && g_cut_next_ns > earliest - period / 2) g_cadence_target_ns = target = g_cut_next_ns;
            g_cut_next_ns = 0;
        }
    }
    if (game && g_showing_queued) {
        /* Of two pictures due in one refresh the display shows the newer alone. */
        static int64_t last_ns;
        if (target < last_ns + period - period / 4 && last_ns - target < 8 * period) {
            target = last_ns + period;
            if (g_group_index == 0) g_cadence_target_ns = target;
        }
        last_ns = target;
    }
    if (game)
        target = separate_present_target(target, period, g_cadence_gap_ns,
                                         !planned && !g_showing_queued && g_group_frames == 1);
    if (game && g_group_frames > 1 && ++g_group_index >= g_group_frames) { g_group_index = 0; g_group_frames = 1; }
    if (game && g_group_cut && g_group_index == 0) {
        /* A group that left an image out: the next one is to start one refresh before its even step from this group's
         * first picture. Where that refresh is this group's last picture or before it (more pictures than refreshes),
         * the rule above puts the next group behind the last picture, as it did before. */
        g_cut_next_ns = g_cadence_target_ns + ((g_cadence_gap_ns + period / 2) / period - 1) * period;
    }
    if (planned > 0) {
        target = planned;
    }
    api.setDesiredPresentTime(tx, target - period / 2);
}

static void on_complete(void *context, ASurfaceTransactionStats *stats) {
    struct complete_ctx *ctx = context;
    pthread_mutex_lock(&g_lock);
    if (ctx->layer >= 0 && ctx->layer < SC_LAYER_COUNT && ctx->prev_slot >= 0 && ctx->prev_slot < POOL_MAX) {
        struct slot *s = &g_layers[ctx->layer].slots[ctx->prev_slot];
        if (s->generation == ctx->prev_generation) {
            int fd = (stats && ctx->sc) ? api.prevReleaseFence(stats, ctx->sc) : -1;
            if (s->release_fd >= 0) close(s->release_fd);
            s->release_fd = fd;
            s->busy = 0;
        }
    }
    if (ctx->prev_t2_in_slot >= 0 && ctx->prev_t2_in_slot < T2_IN_RING) {
        struct t2_in_slot *ts = &g_t2_in[ctx->prev_t2_in_slot];
        if (ts->generation == ctx->prev_t2_in_generation) {
            int fd = (stats && ctx->sc) ? api.prevReleaseFence(stats, ctx->sc) : -1;
            if (ts->release_fd >= 0) close(ts->release_fd);
            ts->release_fd = fd;
            ts->sf_busy = 0;
        }
    }
    if (ctx->original_generation && ctx->original_generation == g_original_generation)
        g_pending_originals--;
    if (g_pending_cb > 0) g_pending_cb--;
    if (ctx->layer >= 0 && ctx->layer < SC_LAYER_COUNT && g_layers[ctx->layer].pending_callbacks > 0)
        g_layers[ctx->layer].pending_callbacks--;
    pthread_mutex_unlock(&g_lock);
    if (ctx->prev_token) {
        int fd = (stats && ctx->sc) ? api.prevReleaseFence(stats, ctx->sc) : -1;
        ahb_swapchain_layer_released(ctx->prev_token, fd);
    }
    if (ctx->feedback.complete) {
        const int latched = stats && (!api.latchTime || api.latchTime(stats) > 0);
        /* A latched OnComplete also supplies an estimate when Android cannot duplicate the fence. */
        const int fence = latched && api.presentFence ? api.presentFence(stats) : -1;
        const int64_t completed_ns = latched ? now_ns() : 0;
        ctx->feedback.complete(ctx->feedback.data, ctx->feedback.serial, completed_ns, fence);
    }
    if (ctx->retire && ctx->sc) api.release(ctx->sc);
    free(ctx);
}

static int add_complete_on(ASurfaceTransaction *tx, struct layer *l, ASurfaceControl *sc,
                           int prev_slot, void *prev_token, int retire, const struct sc_layer_feedback *feedback) {
    struct complete_ctx *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) return -1;
    if (feedback) ctx->feedback = *feedback;
    ctx->sc = sc; ctx->layer = (int)(l - g_layers); ctx->prev_slot = prev_slot;
    ctx->prev_t2_in_slot = -1;
    pthread_mutex_lock(&g_lock);
    if (prev_slot >= 0 && prev_slot < POOL_MAX)
        ctx->prev_generation = l->slots[prev_slot].generation;
    if (l->cur_t2_in_slot >= 0 && l->cur_t2_in_slot < T2_IN_RING) {
        ctx->prev_t2_in_slot = l->cur_t2_in_slot;
        ctx->prev_t2_in_generation = g_t2_in[l->cur_t2_in_slot].generation;
    }
    ctx->prev_token = prev_token; ctx->retire = retire;
    if (feedback && feedback->owner) {
        select_original_locked(feedback->owner);
        g_original_revision = feedback->revision;
        ctx->original_generation = g_original_generation;
        g_pending_originals++;
    }
    g_pending_cb++;
    l->pending_callbacks++;
    pthread_mutex_unlock(&g_lock);
    api.setOnComplete(tx, ctx, on_complete);
    return 0;
}

static int add_complete(ASurfaceTransaction *tx, struct layer *l, int prev_slot, void *prev_token, int retire) {
    return add_complete_on(tx, l, l->sc, prev_slot, prev_token, retire, NULL);
}

static AHardwareBuffer *blank_buffer(void) {
    if (g_blank) return g_blank;
    AHardwareBuffer_Desc d = {
        .width = 16, .height = 16, .layers = 1, .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                 AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY};
    if (AHardwareBuffer_allocate(&d, &g_blank) != 0 || !g_blank) { g_blank = NULL; return NULL; }
    void *p = NULL;
    int locked = AHardwareBuffer_lock(g_blank, AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY, -1, NULL, &p);
    if (locked != 0 || !p) {
        if (locked == 0) AHardwareBuffer_unlock(g_blank, NULL);
        AHardwareBuffer_release(g_blank); g_blank = NULL;
        return NULL;
    }
    AHardwareBuffer_Desc got; AHardwareBuffer_describe(g_blank, &got);
    memset(p, 0, (size_t)got.stride * 4 * got.height);
    if (AHardwareBuffer_unlock(g_blank, NULL) != 0) {
        AHardwareBuffer_release(g_blank); g_blank = NULL;
        return NULL;
    }
    return g_blank;
}

struct cover { int width, height; };

static ASurfaceTransaction *g_clip_cover, *g_next_base_hide, *g_layer_hide[SC_LAYER_COUNT];

static int prepare_cover(void) {
    if (!vkp_window() || !blank_buffer()) return -1;
    if (!g_base_sc) g_base_sc = api.createFromWindow(vkp_window(), "droiddeck_wayland_black");
    if (!g_base_sc) return -1;
    if (!g_base_hide) g_base_hide = api.txCreate();
    return g_base_hide ? 0 : -1;
}

int sc_layer_prepare_fifo(void) {
    /* A direct buffer may have no Vulkan fallback when ownership returns to the child. */
    if (load_api() != 0 || prepare_cover() != 0) return 0;
    if (!g_clip_cover) g_clip_cover = api.txCreate();
    if (!g_clip_cover) return 0;
    if (g_base_shown && !g_next_base_hide) {
        g_next_base_hide = api.txCreate();
        if (!g_next_base_hide) return 0;
    }
    for (int i = 0; i < SC_LAYER_COUNT; i++) {
        if (!g_layers[i].shown || g_layer_hide[i]) continue;
        g_layer_hide[i] = api.txCreate();
        if (!g_layer_hide[i]) return 0;
    }
    return 1;
}

static ASurfaceTransaction *take_hide(int i) {
    ASurfaceTransaction *tx = g_layer_hide[i];
    g_layer_hide[i] = NULL;
    return tx ? tx : api.txCreate();
}

static int stage_cover(ASurfaceTransaction *tx, int width, int height, struct cover *cover) {
    if (width <= 0 || height <= 0 || prepare_cover() != 0) return -1;
    ARect src = {0, 0, 16, 16}, dst = {0, 0, width, height};
    api.setBuffer(tx, g_base_sc, g_blank, -1);
    api.setBufferTransparency(tx, g_base_sc, ASC_TRANSPARENCY_OPAQUE);
    api.setZOrder(tx, g_base_sc, 0);
    api.setGeometry(tx, g_base_sc, &src, &dst, 0);
    api.setVisibility(tx, g_base_sc, ASC_VISIBILITY_SHOW);
    *cover = (struct cover){width, height};
    return 0;
}

static void apply_covered(ASurfaceTransaction *tx, struct cover cover) {
    api.txApply(tx);
    api.txDelete(tx);
    if (cover.width) {
        g_base_w = cover.width;
        g_base_h = cover.height;
        g_base_shown = 1;
    }
}

static ASurfaceTransaction *child_transaction(struct layer *l, struct cover *cover) {
    ASurfaceTransaction *tx = api.txCreate();
    int w, h;
    if (tx && l == &g_layers[SC_LAYER_GAME] && vkp_fifo_backdrop_size(&w, &h) &&
        (!g_base_shown || w != g_base_w || h != g_base_h) && stage_cover(tx, w, h, cover) != 0) {
        api.txDelete(tx);
        return NULL;
    }
    return tx;
}

int sc_layer_base_black(int width, int height) {
    if (load_api() != 0 || !vkp_window()) return -1;
    if (g_base_sc && g_base_shown && width == g_base_w && height == g_base_h) return 0;
    ASurfaceTransaction *tx = g_clip_cover ? g_clip_cover : api.txCreate();
    g_clip_cover = NULL;
    if (!tx) return -1;
    struct cover cover = {0};
    if (stage_cover(tx, width, height, &cover) != 0) {
        api.txDelete(tx);
        return -1;
    }
    apply_covered(tx, cover);
    return 0;
}

static void base_hide(int retire) {
    if (retire) {
        if (g_clip_cover) api.txDelete(g_clip_cover);
        g_clip_cover = NULL;
        if (g_next_base_hide) api.txDelete(g_next_base_hide);
        g_next_base_hide = NULL;
        for (int i = 0; i < SC_LAYER_COUNT; i++) {
            if (g_layer_hide[i]) api.txDelete(g_layer_hide[i]);
            g_layer_hide[i] = NULL;
        }
    }
    if (!g_base_sc || (!retire && !g_base_shown)) return;
    ASurfaceTransaction *tx = g_base_hide ? g_base_hide : api.txCreate();
    g_base_hide = g_next_base_hide;
    g_next_base_hide = NULL;
    if (tx) {
        api.setVisibility(tx, g_base_sc, ASC_VISIBILITY_HIDE);
        if (retire) api.reparent(tx, g_base_sc, NULL);
        api.txApply(tx); api.txDelete(tx);
        g_base_shown = 0;
    }
    if (retire) {
        api.release(g_base_sc); g_base_sc = NULL;
        g_base_w = g_base_h = g_base_shown = 0;
    }
}

void sc_layer_hide_base(void) { base_hide(0); }

static void replace_with_blank(ASurfaceTransaction *tx, struct layer *l) {
    AHardwareBuffer *b = blank_buffer();
    if (b) api.setBuffer(tx, l->sc, b, -1);
}

static void retire_ops(ASurfaceTransaction *tx, ASurfaceControl *sc) {
    AHardwareBuffer *b = blank_buffer();
    if (b) api.setBuffer(tx, sc, b, -1);
    api.setVisibility(tx, sc, ASC_VISIBILITY_HIDE);
    api.reparent(tx, sc, NULL);
}

static void retire_sc(struct layer *l) {
    if (!l->sc) return;
    ASurfaceTransaction *tx = api.txCreate();
    if (tx) {
        retire_ops(tx, l->sc);
        if (add_complete(tx, l, l->cur_slot, l->cur_token, 1) != 0) {
            api.txDelete(tx);
            droiddeck_log("layer", "%s: retirement deferred because its release callback could not be allocated", l->name);
            return;
        }
        api.txApply(tx);
        api.txDelete(tx);
    } else {
        droiddeck_log("layer", "%s: retirement deferred because a transaction could not be allocated", l->name);
        return;
    }
    droiddeck_log("layer", "%s: SurfaceControl retired (window %p)", l->name, (void *)l->win);
    pthread_mutex_lock(&g_lock);
    l->cur_slot = -1; l->cur_t2_in_slot = -1;
    pthread_mutex_unlock(&g_lock);
    l->sc = NULL; l->win = NULL;
    l->shown = 0; l->cur_token = NULL; l->geo_valid = 0; l->geo_transform = 0;
    l->fps_applied = -1.0f;
    l->recreate_pending = 0;
    l->ds_applied = -1; l->md_applied = 0; l->hr_applied = -1.0f;
}

/* Slots of discarded queued frames (the game layer's) that could not have a copy of the frame's fence: parked with the fence
 * itself, they stay taken until it signals. Each entry holds taken slots of its own, so there are never more than the pool. */
static struct parked { int fd, n, idx[VKP_FG_MAX_GENERATIONS + 1]; } g_parked[POOL_MAX];
static int g_parked_n;

static void drain_and_free_pools(void) {
    int64_t deadline = now_ns() + 300000000LL;
    for (;;) {
        pthread_mutex_lock(&g_lock);
        int pending = g_pending_cb;
        pthread_mutex_unlock(&g_lock);
        if (!pending || now_ns() > deadline) break;
        usleep(2000);
    }
    for (int i = 0; i < SC_LAYER_COUNT; i++) {
        struct layer *l = &g_layers[i];
        pthread_mutex_lock(&g_lock);
        const int pending = l->pending_callbacks;
        if (pending || l->sc) {
            pthread_mutex_unlock(&g_lock);
            droiddeck_log("layer", "pool drain deferred for %s (%s)", l->name,
                          pending ? "SurfaceControl callbacks are pending" : "SurfaceControl retirement is deferred");
            continue;
        }
        if (i == SC_LAYER_GAME) {
            for (int k = 0; k < g_parked_n; k++) {
                struct pollfd p = {.fd = g_parked[k].fd, .events = POLLIN};
                poll(&p, 1, 100);
                close(g_parked[k].fd);
            }
            g_parked_n = 0;
        }
        for (int j = 0; j < POOL_MAX; j++) {
            struct slot *s = &l->slots[j];
            if (s->release_fd >= 0) { struct pollfd p = {.fd = s->release_fd, .events = POLLIN}; poll(&p, 1, 100); close(s->release_fd); }
            if (s->linear && s->dmabuf_fd >= 0) vkp_framegen_t2_forget_fd(s->dmabuf_fd);
            if (s->img) { vkp_image_forget_storage_view(s->img); vkp_image_destroy(s->img); }
            if (s->ahb) AHardwareBuffer_release(s->ahb);
            memset(s, 0, sizeof(*s));
            s->release_fd = -1;
            s->dmabuf_fd = -1;
        }
        l->first_logged = 0;
        l->logged_w = l->logged_h = 0;
        pthread_mutex_unlock(&g_lock);
        if (i == SC_LAYER_GAME) t2_in_release(l, 1);
    }
    t2_flush_retired();
}

static int sniff_modifier(const struct droiddeck_native_handle *h, uint64_t *mod) {
    const uint32_t gmsm = ('g' << 24) | ('m' << 16) | ('s' << 8) | 'm';
    if (!h || h->numFds < 1 || h->numInts < 2) return 0;
    if ((uint32_t)h->data[h->numFds] != gmsm) return 0;
    *mod = (h->data[h->numFds + 1] & 0x08000000) ? MOD_QCOM_COMPRESSED : MOD_LINEAR;
    return 1;
}

#define SC_MOD_GRALLOC (~0ULL - 1)

static const char *pool_kind(uint64_t mod) {
    return mod == MOD_QCOM_COMPRESSED ? "UBWC" : mod == SC_MOD_GRALLOC ? "gralloc-laid-out" : "linear";
}

static void describe_handle(const struct droiddeck_native_handle *h, char *out, size_t n) {
    size_t o = 0;
    out[0] = 0;
    if (!h) { snprintf(out, n, "no handle"); return; }
    for (int i = 0; i < h->numFds && i < 4 && o < n; i++) {
        off_t sz = lseek(h->data[i], 0, SEEK_END);
        if (sz >= 0) lseek(h->data[i], 0, SEEK_SET);
        o += (size_t)snprintf(out + o, n - o, "%sfd%d %lld bytes", i ? ", " : "", i, (long long)sz);
    }
    if (o < n) o += (size_t)snprintf(out + o, n - o, "; ints");
    for (int i = 0; i < h->numInts && i < 8 && o < n; i++)
        o += (size_t)snprintf(out + o, n - o, " %#x", (unsigned)h->data[h->numFds + i]);
}

static int handle_fd(const struct droiddeck_native_handle *h, off_t need, int *which) {
    for (int i = 0; h && i < h->numFds; i++) {
        off_t sz = lseek(h->data[i], 0, SEEK_END);
        if (sz >= 0) lseek(h->data[i], 0, SEEK_SET);
        if (sz >= need) { if (which) *which = i; return h->data[i]; }
    }
    return -1;
}

int sc_layer_ahb_fd(AHardwareBuffer *ahb, uint64_t need) {
    return load_api() == 0 ? handle_fd(api.getNativeHandle(ahb), (off_t)need, NULL) : -1;
}

static uint32_t dmabuf_size(int fd, uint32_t min_size) {
    const off_t sz = lseek(fd, 0, SEEK_END);
    if (sz >= 0) lseek(fd, 0, SEEK_SET);
    return (sz > (off_t)min_size && sz <= (off_t)INT_MAX) ? (uint32_t)sz : min_size;
}

static int g_alloc_failed;

enum { TIER_UBWC, TIER_PLAIN, TIER_LINEAR };

static const char *tier_name(int tier) {
    return tier == TIER_UBWC ? "asked for UBWC" : tier == TIER_PLAIN ? "no UBWC request" : "linear by request (CPU bit)";
}

static int alloc_slot(struct layer *l, struct slot *s, int w, int h, uint32_t fmt) {
    g_alloc_failed = 0;
    const unsigned fmt_bit = fmt == AHB_RGB10A2 ? 2u : 1u;
    while (l->alloc_tier <= TIER_LINEAR && !(l->import_failed_fmts & fmt_bit)) {
        const int tier = l->alloc_tier;
        AHardwareBuffer_Desc d = {
            .width = (uint32_t)w, .height = (uint32_t)h, .layers = 1,
            .format = fmt,
            .usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                     (tier == TIER_UBWC ? SC_LAYER_AHB_USAGE_VENDOR_UBWC : 0) |
                     (tier == TIER_LINEAR ? AHARDWAREBUFFER_USAGE_CPU_READ_RARELY : 0)};
        AHardwareBuffer *ahb = NULL;
        if (AHardwareBuffer_allocate(&d, &ahb) != 0 || !ahb) {
            if (tier < TIER_LINEAR) {
                droiddeck_log("layer", "%s: gralloc refused a %dx%d pool buffer (%s): trying %s", l->name, w, h,
                           tier_name(tier), tier_name(tier + 1));
                l->alloc_tier = tier + 1;
                continue;
            }
            droiddeck_log("error", "layer: %s: AHardwareBuffer_allocate %dx%d (format %#x) failed", l->name, w, h, fmt);
            g_alloc_failed = 1;
            return -1;
        }
        AHardwareBuffer_Desc got; AHardwareBuffer_describe(ahb, &got);
        const struct droiddeck_native_handle *nh = api.getNativeHandle(ahb);
        uint64_t mod = MOD_LINEAR;
        struct vkp_image *img = NULL;
        const char *path;
        char info[160] = "";
        if (sniff_modifier(nh, &mod)) {
            img = vkp_image_import_dmabuf(nh->data[0], fmt == AHB_RGB10A2 ? DRM_ABGR2101010 : DRM_ABGR8888, mod, w, h,
                                          got.stride * 4, 0, 1);
            path = "dma-buf (QTI handle)";
            if (!img && mod == MOD_LINEAR && vkp_can_import_ahb()) {
                img = vkp_image_import_ahb(ahb, info, sizeof(info));
                if (img) { mod = SC_MOD_GRALLOC; path = "AHardwareBuffer"; }
            }
        } else {
            if (tier == TIER_UBWC) {
                char hd[256];
                describe_handle(nh, hd, sizeof(hd));
                droiddeck_log("layer", "%s: gralloc handle is not a QTI one (%d fds, %d ints: %s): no UBWC request; "
                           "pool buffers are imported %s", l->name, nh ? nh->numFds : -1, nh ? nh->numInts : -1, hd,
                           vkp_can_import_ahb() ? "as AHardwareBuffers (the driver takes gralloc's own layout)"
                                                : "as linear dma-bufs (this driver has no AHardwareBuffer import)");
                AHardwareBuffer_release(ahb);
                l->alloc_tier = vkp_can_import_ahb() ? TIER_PLAIN : TIER_LINEAR;
                continue;
            }
            mod = SC_MOD_GRALLOC;
            path = "AHardwareBuffer";
            img = vkp_image_import_ahb(ahb, info, sizeof(info));
            if (!img && tier == TIER_LINEAR) {
                int which = -1;
                int fd = handle_fd(nh, (off_t)got.stride * 4 * h, &which);
                if (fd < 0 && nh && nh->numFds > 0) { fd = nh->data[0]; which = 0; }
                mod = MOD_LINEAR;
                path = "linear dma-buf";
                img = fd >= 0 ? vkp_image_import_dmabuf(fd, fmt == AHB_RGB10A2 ? DRM_ABGR2101010 : DRM_ABGR8888, mod,
                                                        w, h, got.stride * 4, 0, 1) : NULL;
                snprintf(info, sizeof(info), "handle fd %d of %d", which, nh ? nh->numFds : 0);
                if (vkp_can_import_ahb())
                    droiddeck_log("layer", "%s: AHardwareBuffer import failed: the linear dma-buf in the handle's fd %d "
                               "(of %d) -> %s", l->name, which, nh ? nh->numFds : 0, img ? "imported" : "failed too");
            }
        }
        if (!img) {
            char hd[256];
            describe_handle(nh, hd, sizeof(hd));
            droiddeck_log("layer", "%s: import of a %s %dx%d pool buffer (stride %u px, %s, usage %#llx) into the "
                       "compositor's Turnip failed via %s; gralloc handle %d fds / %d ints: %s", l->name,
                       pool_kind(mod), w, h, got.stride, tier_name(tier), (unsigned long long)got.usage, path,
                       nh ? nh->numFds : -1, nh ? nh->numInts : -1, hd);
            AHardwareBuffer_release(ahb);
            if (tier < TIER_LINEAR) { l->alloc_tier = tier + 1; continue; }
            l->import_failed_fmts |= fmt_bit;
            g_alloc_failed = 1;
            return -1;
        }
        s->ahb = ahb; s->img = img; s->w = w; s->h = h; s->fmt = fmt; s->release_fd = -1; s->busy = 0;
        l->pool_modifier = mod;
        if (l->logged_w != w || l->logged_h != h || l->logged_fmt != fmt || l->logged_mod != mod ||
            l->logged_tier != tier) {
            l->logged_w = w; l->logged_h = h; l->logged_fmt = fmt; l->logged_mod = mod; l->logged_tier = tier;
            droiddeck_log("layer", "%s: pool buffers %dx%d%s: %s (%s), stride %u px, up to %d buffers (gralloc handle %d fds / "
                       "%d ints), imported as %s%s%s%s", l->name, w, h, fmt == AHB_RGB10A2 ? " 10-bit RGBA1010102" : "",
                       mod == MOD_QCOM_COMPRESSED ? "UBWC (QCOM_COMPRESSED)" : pool_kind(mod), tier_name(tier),
                       got.stride, l->pool_n, nh ? nh->numFds : -1, nh ? nh->numInts : -1, path,
                       info[0] ? " (" : "", info, info[0] ? ")" : "");
        }
        return 0;
    }
    g_alloc_failed = 1;
    return -1;
}

static int fence_wait(int fd, int timeout_ms) {
    struct pollfd p = {.fd = fd, .events = POLLIN};
    const int64_t deadline = timeout_ms > 0 ? now_ns() + timeout_ms * 1000000LL : 0;
    for (;;) {
        const int r = poll(&p, 1, timeout_ms);
        if (r >= 0 || errno != EINTR) return r;
        if (timeout_ms > 0) {
            const int64_t left = deadline - now_ns();
            timeout_ms = left > 0 ? (int)((left + 999999) / 1000000) : 0;
        }
    }
}

static int fence_signalled(int fd) {
    return fence_wait(fd, 0) > 0;
}

static void slot_keep_fence(struct slot *s, int fd) {
    pthread_mutex_lock(&g_lock);
    if (s->release_fd < 0) s->release_fd = fd; else close(fd);
    pthread_mutex_unlock(&g_lock);
}

/* Frees the parked slots whose fence has signalled. */
static void parked_release(void) {
    for (int k = 0; k < g_parked_n;) {
        struct parked *p = &g_parked[k];
        if (!fence_signalled(p->fd)) { k++; continue; }
        pthread_mutex_lock(&g_lock);
        for (int i = 0; i < p->n; i++) g_layers[SC_LAYER_GAME].slots[p->idx[i]].busy = 0;
        pthread_mutex_unlock(&g_lock);
        close(p->fd);
        *p = g_parked[--g_parked_n];
    }
}

static int take_free_slot(struct layer *l, int w, int h, uint32_t fmt, int *wait_fd) {
    int idx = -1, pending = -1, fd = -1;
    *wait_fd = -1;
    if (g_parked_n) parked_release();
    g_alloc_failed = 0;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < l->pool_n; i++) {
        if (i == l->cur_slot || l->slots[i].busy) continue;
        const int rf = l->slots[i].release_fd;
        if (rf < 0 || fence_signalled(rf)) { idx = i; break; }
        if (pending < 0) pending = i;
    }
    if (idx < 0) idx = pending;
    if (idx >= 0) {
        fd = l->slots[idx].release_fd; l->slots[idx].release_fd = -1;
        l->slots[idx].generation++;
    }
    pthread_mutex_unlock(&g_lock);
    if (idx < 0) return -1;
    if (fd >= 0 && fence_signalled(fd)) { close(fd); fd = -1; }
    struct slot *s = &l->slots[idx];
    if (s->ahb && (s->w != w || s->h != h || s->fmt != fmt || !s->img)) {
        if (fd >= 0) { close(fd); fd = -1; }
        if (s->linear && s->dmabuf_fd >= 0) vkp_framegen_t2_forget_fd(s->dmabuf_fd);
        if (s->img) { vkp_image_forget_storage_view(s->img); vkp_image_destroy(s->img); }
        AHardwareBuffer_release(s->ahb);
        const uint64_t generation = s->generation;
        memset(s, 0, sizeof(*s)); s->release_fd = -1; s->dmabuf_fd = -1; s->generation = generation;
    }
    if (fd >= 0 && !vkp_can_wait_sync_fd()) {
        if (fence_wait(fd, 100) <= 0) { slot_keep_fence(s, fd); return -1; }
        close(fd);
        fd = -1;
    }
    if (!s->ahb && alloc_slot(l, s, w, h, fmt) != 0) {
        if (fd >= 0) close(fd);
        return -1;
    }
    *wait_fd = fd;
    return idx;
}


int sc_layer_available(void) { return load_api() == 0; }

int sc_layer_queues(void) { return load_api() == 0 && api.setEnableBackPressure != NULL; }

void sc_layer_probe_dmabuf_fd(int fd) {
    static int done;
    if (done || fd < 0) return;
    done = 1;
    struct { uint32_t flags; int32_t fd; } exp = {.flags = 1u  , .fd = -1};

    if (ioctl(fd, _IOWR('b', 2, exp), &exp) == 0) {
        droiddeck_log("layer", "kernel exports sync_file fences from the game's dma-buf: zero-copy acquire fences can come from the buffer itself");
        if (exp.fd >= 0) close(exp.fd);
    } else {
        droiddeck_log("layer", "DMA_BUF_IOCTL_EXPORT_SYNC_FILE on the game's dma-buf failed (%s): acquire fences must be exported by the game's driver (sync_fd) instead",
                   strerror(errno));
    }
}

static int ensure_sc(struct layer *l) {
    if (load_api() != 0) return -1;
    ANativeWindow *win = vkp_window();
    if (!win) return -1;
    if (l->sc && l->win != win) {
        retire_sc(l);
        if (l->sc) {
            droiddeck_log("layer", "%s: keeping the old SurfaceControl until retirement completes", l->name);
            return -1;
        }
    }
    if (!l->sc) {
        l->sc = api.createFromWindow(win, l->name);
        if (!l->sc) { droiddeck_log("error", "layer: ASurfaceControl_createFromWindow(%s) failed", l->name); return -1; }
        l->win = win;
        l->ds_applied = -1; l->md_applied = 0; l->hr_applied = -1.0f;
        ASurfaceTransaction *tx = api.txCreate();
        if (tx) {
            api.setZOrder(tx, l->sc, l->z);
            api.setVisibility(tx, l->sc, ASC_VISIBILITY_HIDE);
            apply_frame_rate(tx, l);
            api.txApply(tx); api.txDelete(tx);
        }
        droiddeck_log("layer", "SurfaceControl \"%s\" created as a child of the screen surface (z=%d)", l->name, (int)l->z);
    }
    return 0;
}

static int layer_geometry(int w, int h, int scene_w, int scene_h, const struct vkp_draw *draw, int r[8]) {
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    if (draw) return vkp_map_draw(draw, r) ? 1 : 0;
    return vkp_map_rect(w, h, (const int[4]){0, 0, scene_w, scene_h}, r) ? 1 : 0;
}

static ARect g_game_src, g_game_dst;
static int g_game_geo_known;

static void note_game_geometry(const int r[8]) {
    g_game_src = (ARect){r[0], r[1], r[2], r[3]};
    g_game_dst = (ARect){r[4], r[5], r[6], r[7]};
    g_game_geo_known = 1;
}

static void apply_geometry_xform(ASurfaceTransaction *tx, struct layer *l, const int r[8], int transform) {
    ARect srcR = {r[0], r[1], r[2], r[3]}, dstR = {r[4], r[5], r[6], r[7]};
    if (l == &g_layers[SC_LAYER_GAME]) {
        if (transform == 4 || transform == 7) {
            /* Keep logical (post-transform) source dimensions so overlay_affordable
             * does not mistake a 90/270-degree buffer transform for scaling. */
            const int logical[8] = {r[1], r[0], r[3], r[2], r[4], r[5], r[6], r[7]};
            note_game_geometry(logical);
        } else {
            note_game_geometry(r);
        }
    }
    if (!l->geo_valid || l->geo_transform != transform ||
        memcmp(&srcR, &l->geo_src, sizeof(srcR)) || memcmp(&dstR, &l->geo_dst, sizeof(dstR))) {
        api.setGeometry(tx, l->sc, &srcR, &dstR, transform);
        l->geo_src = srcR; l->geo_dst = dstR; l->geo_transform = transform; l->geo_valid = 1;
        char cov[96] = "";
        if (l->ds_applied > 0) coverage_text(l, cov, sizeof(cov));
        droiddeck_log("layer", "%s geometry: buffer %d,%d-%d,%d -> screen %d,%d-%d,%d%s%s%s%s", l->name,
                   r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7],
                   transform == 7 ? " (rot270)" : transform == 4 ? " (rot90)" : "",
                   cov[0] ? " (HDR layer " : "", cov, cov[0] ? ")" : "");
    }
}

static void apply_geometry(ASurfaceTransaction *tx, struct layer *l, const int r[8]) {
    apply_geometry_xform(tx, l, r, 0);
}

static void apply_frame_rate(ASurfaceTransaction *tx, struct layer *l) {
    float want = l->votes_rate ? atomic_load(&g_fps_want) : 0.0f;
    if (want == l->fps_applied) return;
    if (!api.setFrameRateStrategy && !api.setFrameRate) return;
    if (api.setFrameRateStrategy) {
        api.setFrameRateStrategy(tx, l->sc, want, ASC_FRAME_RATE_COMPAT_DEFAULT, ASC_CHANGE_FRAME_RATE_ALWAYS);
    } else {
        api.setFrameRate(tx, l->sc, want, ASC_FRAME_RATE_COMPAT_DEFAULT);
    }
    int first = l->fps_applied < 0.0f;
    l->fps_applied = want;
    if (want > 0.0f) droiddeck_log("layer", "display frame-rate vote on %s: %.2f Hz", l->name, want);
    else if (!first) droiddeck_log("layer", "display frame-rate vote on %s cleared (panel runs free)", l->name);
}

static void coverage_text(const struct layer *l, char *out, size_t n) {
    int ow = 0, oh = 0;
    vkp_output_size(&ow, &oh);
    if (!l->geo_valid || ow <= 0 || oh <= 0) { if (n) out[0] = 0; return; }
    int w = l->geo_dst.right - l->geo_dst.left, h = l->geo_dst.bottom - l->geo_dst.top;
    if (w < 0) w = 0;
    if (h < 0) h = 0;
    const double pct = 100.0 * ((double)w * h) / ((double)ow * oh);
    snprintf(out, n, "covers %.0f%% of the screen (%dx%d of %dx%d)", pct > 100.0 ? 100.0 : pct, w, h, ow, oh);
}

static void apply_headroom(ASurfaceTransaction *tx, struct layer *l, const struct droiddeck_color *c) {
    static int said_missing;
    if (!api.setDesiredHdrHeadroom) {
        if (c && c->dataspace && !said_missing) {
            said_missing = 1;
            droiddeck_color_note_headroom_request(-1.0f);
            droiddeck_log("color", "HDR headroom request not available on %s (Android < 15 has no "
                       "ASurfaceTransaction_setDesiredHdrHeadroom): the layer relies on Android's default", l->name);
        }
        return;
    }
    const float want = (c && c->dataspace) ? droiddeck_color_desired_headroom(c, NULL, 0) : 0.0f;
    if (l->hr_applied < 0.0f && want == 0.0f && !(c && c->dataspace)) return;
    if (l->hr_applied >= 0.0f && fabsf(want - l->hr_applied) < 0.005f) return;
    char why[200] = "";
    if (c && c->dataspace) droiddeck_color_desired_headroom(c, why, sizeof(why));
    api.setDesiredHdrHeadroom(tx, l->sc, want);
    const int first = l->hr_applied < 0.0f;
    l->hr_applied = want;
    droiddeck_color_note_headroom_request(want);
    if (want > 0.0f)
        droiddeck_log("color", "requested HDR headroom %.1fx on %s (%s)", want, l->name, why);
    else if (c && c->dataspace)
        droiddeck_log("color", "no HDR headroom requested on %s: %s", l->name, why);
    else if (!first)
        droiddeck_log("color", "HDR headroom request on %s cleared (no preference): the frame on the layer is not HDR", l->name);
}

static void apply_colour(ASurfaceTransaction *tx, struct layer *l, const struct droiddeck_color *c) {
    int32_t want = c ? c->dataspace : DROIDDECK_ADATASPACE_UNKNOWN;
    uint32_t md = (c && c->dataspace) ? c->identity : 0;
    if (!api.setBufferDataSpace) return;
    if (l->ds_applied < 0 && want == DROIDDECK_ADATASPACE_UNKNOWN) return;
    apply_headroom(tx, l, want ? c : NULL);
    if (want == l->ds_applied && md == l->md_applied) return;
    api.setBufferDataSpace(tx, l->sc, want);
    struct droiddeck_hdr_smpte2086 st;
    struct droiddeck_hdr_cta861_3 cta;
    int st_on = c && c->dataspace && c->has_st2086, cta_on = c && c->dataspace && c->has_cta861;
    if (st_on) {
        st = (struct droiddeck_hdr_smpte2086){
            .displayPrimaryRed = {c->red[0], c->red[1]}, .displayPrimaryGreen = {c->green[0], c->green[1]},
            .displayPrimaryBlue = {c->blue[0], c->blue[1]}, .whitePoint = {c->white[0], c->white[1]},
            .maxLuminance = c->max_lum, .minLuminance = c->min_lum};
    }
    if (cta_on) cta = (struct droiddeck_hdr_cta861_3){.maxContentLightLevel = c->max_cll, .maxFrameAverageLightLevel = c->max_fall};
    if (api.setHdrMetadata_smpte2086) api.setHdrMetadata_smpte2086(tx, l->sc, st_on ? &st : NULL);
    if (api.setHdrMetadata_cta861_3) api.setHdrMetadata_cta861_3(tx, l->sc, cta_on ? &cta : NULL);
    if (want) {
        char cov[96];
        coverage_text(l, cov, sizeof(cov));
        droiddeck_log("color", "%s: dataspace %s (%#x) set on the display layer for image description #%u%s%s; SMPTE 2086 "
                   "%s, CTA-861.3 %s [%s]", l->name, want == DROIDDECK_ADATASPACE_BT2020_PQ ? "BT2020_PQ" : "HDR",
                   (unsigned)want, c->identity, cov[0] ? ", " : "", cov,
                   st_on ? (api.setHdrMetadata_smpte2086 ? "sent" : "not supported by this Android") : "none given",
                   cta_on ? (api.setHdrMetadata_cta861_3 ? "sent" : "not supported by this Android") : "none given",
                   c->text);
    }
    else
        droiddeck_log("color", "%s: dataspace back to UNKNOWN (sRGB), HDR metadata cleared - the frame on the layer is "
                   "not an HDR frame", l->name);
    l->ds_applied = want;
    l->md_applied = md;
}

int sc_layer_can_tag_hdr(void) { return load_api() == 0 && api.setBufferDataSpace != NULL; }

void sc_layer_hdr_symbols(char *out, size_t size) {
    if (load_api() != 0) { snprintf(out, size, "no display layers"); return; }
    snprintf(out, size, "setBufferDataSpace %s, setHdrMetadata_smpte2086 %s, setHdrMetadata_cta861_3 %s, "
             "setDesiredHdrHeadroom %s", api.setBufferDataSpace ? "yes" : "NO",
             api.setHdrMetadata_smpte2086 ? "yes" : "no", api.setHdrMetadata_cta861_3 ? "yes" : "no",
             api.setDesiredHdrHeadroom ? "yes (asked for per HDR frame: content peak / SDR white)" : "no (Android < 15)");
}

static void log_layer_count(void) {
    if (g_two_logged) return;
    g_two_logged = 1;
    droiddeck_log("layer", "%d display layers in use: \"%s\" (z=%d) and \"%s\" (z=%d) above it, both children of the "
               "screen surface; the app's own views (drawer, HUD, pointer) stay above both. %d is the cap - more "
               "would push SurfaceFlinger into GPU client composition",
               SC_LAYER_COUNT, g_layers[SC_LAYER_GAME].name, (int)g_layers[SC_LAYER_GAME].z,
               g_layers[SC_LAYER_OVERLAY].name, (int)g_layers[SC_LAYER_OVERLAY].z, SC_LAYER_COUNT);
}

static ASurfaceControl *swap_sc_begin(struct layer *l) {
    if (!l->recreate_pending) return NULL;
    l->recreate_pending = 0;
    if (!l->sc) return NULL;
    ANativeWindow *win = vkp_window();
    if (!win || win != l->win) return NULL;
    ASurfaceControl *fresh = api.createFromWindow(win, l->name);
    if (!fresh) {
        l->recreate_pending = 1;
        droiddeck_log("error", "layer: %s: composition recovery could not create a new SurfaceControl", l->name);
        return NULL;
    }
    ASurfaceControl *old = l->sc;
    l->sc = fresh;
    l->shown = 0;
    l->geo_valid = 0;
    l->geo_transform = 0;
    l->fps_applied = -1.0f;
    l->ds_applied = -1; l->md_applied = 0; l->hr_applied = -1.0f;
    droiddeck_log("layer", "composition recovery: %s got a fresh SurfaceControl now that nothing is above "
               "the game (measured on this panel: hardware composition does NOT return from this alone)", l->name);
    return old;
}

static void rollback_swap_sc(struct layer *l, ASurfaceControl *old, int was_shown,
                            int32_t ds_applied, uint32_t md_applied, float hr_applied) {
    if (!old) return;
    ASurfaceControl *fresh = l->sc;
    l->sc = old;
    l->shown = was_shown;
    l->recreate_pending = 1;
    l->geo_valid = 0;
    l->geo_transform = 0;
    l->fps_applied = -1.0f;
    l->ds_applied = ds_applied; l->md_applied = md_applied; l->hr_applied = hr_applied;
    if (fresh) api.release(fresh);
}

static int present_slot_xform(struct layer *l, int idx, const int r[8], const struct droiddeck_color *color,
                              int translucent, int transform, const struct sc_layer_feedback *feedback) {
    struct slot *s = &l->slots[idx];
    struct cover cover = {0};
    ASurfaceTransaction *tx = child_transaction(l, &cover);
    if (!tx) {
        return -1;
    }
    const int was_shown = l->shown;
    const int32_t ds_applied = l->ds_applied;
    const uint32_t md_applied = l->md_applied;
    const float hr_applied = l->hr_applied;
    ASurfaceControl *old = swap_sc_begin(l);
    if (old) api.setZOrder(tx, l->sc, l->z);
    api.setBuffer(tx, l->sc, s->ahb, -1);
    if (api.setEnableBackPressure) api.setEnableBackPressure(tx, l->sc, true);
    api.setBufferTransparency(tx, l->sc,
                              translucent ? ASC_TRANSPARENCY_TRANSLUCENT : ASC_TRANSPARENCY_OPAQUE);
    if (!l->shown) api.setVisibility(tx, l->sc, ASC_VISIBILITY_SHOW);
    if (old) retire_ops(tx, old);
    if (add_complete_on(tx, l, old ? old : l->sc, l->cur_slot, l->cur_token, old ? 1 : 0, feedback) != 0) {
        api.txDelete(tx);
        rollback_swap_sc(l, old, was_shown, ds_applied, md_applied, hr_applied);
        droiddeck_log("layer", "%s: frame transition skipped because its release callback could not be allocated", l->name);
        return -1;
    }
    apply_geometry_xform(tx, l, r, transform);
    apply_frame_rate(tx, l);
    apply_colour(tx, l, color);
    pthread_mutex_lock(&g_lock);
    s->busy = 1;
    s->used_ns = now_ns();
    l->cur_slot = idx;
    l->cur_t2_in_slot = -1;
    pthread_mutex_unlock(&g_lock);
    apply_present_time(tx, l == &g_layers[SC_LAYER_GAME]);
    apply_covered(tx, cover);
    l->cur_token = NULL;
    if (!l->shown) { l->shown = 1; droiddeck_log("layer", "%s: layer shown", l->name); }
    g_stat_layer_frames++;
    return 0;
}

static int present_slot(struct layer *l, int idx, const int r[8], const struct droiddeck_color *color,
                        int translucent) {
    return present_slot_xform(l, idx, r, color, translucent, 0, NULL);
}

static int present_t2_in_slot(struct layer *l, int t2_idx, const int r[8]) {
    if (t2_idx < 0 || t2_idx >= T2_IN_RING) return -1;
    struct t2_in_slot *ts = &g_t2_in[t2_idx];
    if (!ts->ahb) return -1;
    struct cover cover = {0};
    ASurfaceTransaction *tx = child_transaction(l, &cover);
    if (!tx) return -1;
    const int was_shown = l->shown;
    const int32_t ds_applied = l->ds_applied;
    const uint32_t md_applied = l->md_applied;
    const float hr_applied = l->hr_applied;
    ASurfaceControl *old = swap_sc_begin(l);
    if (old) api.setZOrder(tx, l->sc, l->z);
    api.setBuffer(tx, l->sc, ts->ahb, -1);
    if (api.setEnableBackPressure) api.setEnableBackPressure(tx, l->sc, true);
    api.setBufferTransparency(tx, l->sc, ASC_TRANSPARENCY_OPAQUE);
    if (!l->shown) api.setVisibility(tx, l->sc, ASC_VISIBILITY_SHOW);
    if (old) retire_ops(tx, old);
    if (add_complete_on(tx, l, old ? old : l->sc, l->cur_slot, l->cur_token, old ? 1 : 0, NULL) != 0) {
        api.txDelete(tx);
        rollback_swap_sc(l, old, was_shown, ds_applied, md_applied, hr_applied);
        droiddeck_log("layer", "%s: frame transition skipped because its release callback could not be allocated", l->name);
        return -1;
    }
    apply_geometry(tx, l, r);
    apply_frame_rate(tx, l);
    apply_colour(tx, l, NULL);
    pthread_mutex_lock(&g_lock);
    ts->sf_busy = 1;
    l->cur_slot = -1;
    l->cur_t2_in_slot = t2_idx;
    pthread_mutex_unlock(&g_lock);
    apply_present_time(tx, l == &g_layers[SC_LAYER_GAME]);
    apply_covered(tx, cover);
    l->cur_token = NULL;
    if (!l->shown) { l->shown = 1; droiddeck_log("layer", "%s: layer shown", l->name); }
    g_stat_layer_frames++;
    return 0;
}

static unsigned g_pool_drops;
static void log_drop(struct layer *l) {
    g_pool_drops++;
    l->drops_unlogged++;
    int64_t t = now_ns();
    if (!l->drop_logged_ns || t - l->drop_logged_ns > 30000000000LL) {
        droiddeck_log("layer", "%s: no free layer buffer (display still holds all %d): %u frame%s dropped%s", l->name,
                   l->pool_n, l->drops_unlogged, l->drops_unlogged == 1 ? "" : "s",
                   l->drop_logged_ns ? " since the last such line" : "");
        l->drop_logged_ns = t;
        l->drops_unlogged = 0;
    }
}

unsigned sc_layer_drops_take(void) {
    unsigned n = g_pool_drops;
    g_pool_drops = 0;
    return n;
}

int sc_layer_present_ahb(AHardwareBuffer *ahb, int w, int h, int acquire_fd, void *token, int scene_w, int scene_h,
                         const struct vkp_draw *draw,
                         const struct droiddeck_color *color, uint32_t ahb_format) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    int r[8];
    queue_drop(l);
    if (!ahb || !token || ensure_sc(l) != 0) goto unavailable;
    int g = layer_geometry(w, h, scene_w, scene_h, draw, r);
    if (g < 0) goto unavailable;
    if (g == 0) { if (acquire_fd >= 0) close(acquire_fd); hide_clipped_game(); return 1; }
    if (token == l->cur_token && l->shown && !l->recreate_pending) {
        if (acquire_fd >= 0) close(acquire_fd);
        struct cover cover = {0};
        ASurfaceTransaction *tx = child_transaction(l, &cover);
        if (tx) {
            apply_geometry(tx, l, r); apply_frame_rate(tx, l); apply_colour(tx, l, color);
            apply_covered(tx, cover);
        }
        vkp_signal_first_frame();
        return 0;
    }
    struct cover cover = {0};
    ASurfaceTransaction *tx = child_transaction(l, &cover);
    if (!tx) goto unavailable;
    const int was_shown = l->shown;
    const int32_t ds_applied = l->ds_applied;
    const uint32_t md_applied = l->md_applied;
    const float hr_applied = l->hr_applied;
    ASurfaceControl *old = swap_sc_begin(l);
    if (old) api.setZOrder(tx, l->sc, l->z);
    api.setBuffer(tx, l->sc, ahb, acquire_fd);
    if (api.setEnableBackPressure) api.setEnableBackPressure(tx, l->sc, true);
    api.setBufferTransparency(tx, l->sc, ASC_TRANSPARENCY_OPAQUE);
    if (!l->shown) api.setVisibility(tx, l->sc, ASC_VISIBILITY_SHOW);
    if (old) retire_ops(tx, old);
    if (add_complete_on(tx, l, old ? old : l->sc, l->cur_slot,
                        l->cur_token == token ? NULL : l->cur_token, old ? 1 : 0, NULL) != 0) {
        api.txDelete(tx);
        rollback_swap_sc(l, old, was_shown, ds_applied, md_applied, hr_applied);
        droiddeck_log("layer", "zero-copy: frame transition skipped because its release callback could not be allocated");
        return -1;
    }
    apply_geometry(tx, l, r);
    apply_frame_rate(tx, l);
    apply_colour(tx, l, color);
    apply_present_time(tx, 1);
    apply_covered(tx, cover);
    pthread_mutex_lock(&g_lock);
    l->cur_slot = -1;
    l->cur_t2_in_slot = -1;
    pthread_mutex_unlock(&g_lock);
    l->cur_token = token;
    if (!l->shown) { l->shown = 1; droiddeck_log("layer", "%s: layer shown", l->name); }
    if (!l->first_logged) l->first_logged = 1;
    vkp_signal_first_frame();
    if (color && color->dataspace) droiddeck_color_frame_shown(color, DROIDDECK_HDR_ZERO_COPY, ahb_format);
    return 0;
unavailable:
    if (acquire_fd >= 0) close(acquire_fd);
    return -1;
}

int sc_layer_present(struct vkp_image *src, int scene_w, int scene_h, const struct vkp_draw *draw,
                     const struct droiddeck_color *color, const struct vkp_draw *over, int *over_shown) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    *over_shown = 0;
    queue_drop(l);
    if (!src || ensure_sc(l) != 0) return -1;
    int sw = vkp_image_width(src), sh = vkp_image_height(src);
    int r[8];
    int g = layer_geometry(sw, sh, scene_w, scene_h, draw, r);
    if (g < 0) return -1;
    int og[8];
    if (over && !vkp_map_draw(over, og)) over = NULL;
    if (g == 0) {
        hide_clipped_game();
        if (over) *over_shown = sc_layer_present_overlay(over->img, og, over->blend);
        return 0;
    }

    struct vkp_blit blits[2] = {{.src = src, .wait_fd = -1}, {.src = over ? over->img : NULL, .wait_fd = -1}};
    int idx = take_free_slot(l, sw, sh, AHB_RGBA8, &blits[0].wait_fd);
    if (idx < 0) {
        log_drop(l);
        if (g_alloc_failed) return -1;
        if (over) *over_shown = sc_layer_present_overlay(over->img, og, over->blend);
        return 0;
    }
    blits[0].dst = l->slots[idx].img;
    struct layer *ol = layer_of(SC_LAYER_OVERLAY);
    int over_idx = -1;
    if (over) {
        note_game_geometry(r);
        const int taken = overlay_slot(ol, over->img, &over_idx, &blits[1].wait_fd);
        *over_shown = taken == 0 ? SC_OVERLAY_DROPPED : taken;
        if (taken > 0) blits[1].dst = ol->slots[over_idx].img;
    }
    if (vkp_blit_images(blits, over_idx >= 0 ? 2 : 1) != 0) return -1;
    if (present_slot(l, idx, r, color, 0) != 0) return -1;
    if (color && color->dataspace) droiddeck_color_frame_shown(color, DROIDDECK_HDR_LAYER_COPY, AHB_RGBA8);
    if (!l->first_logged) {
        l->first_logged = 1;
        droiddeck_log("layer", "presenting %dx%d game frames on their own SurfaceControl layer (%s pool, %d buffers); "
                   "HUD and pointer stay Android views above it", sw, sh,
                   pool_kind(l->pool_modifier), l->pool_n);
    }
    vkp_signal_first_frame();
    if (over_idx >= 0 && overlay_shown(ol, over_idx, og, over->blend) != 0) *over_shown = -1;
    return 0;
}

int sc_layer_present_pass(const struct vkp_draw *draws, int n, int scene_w, int scene_h) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    int rw = 0, rh = 0, r[8];
    queue_drop(l);
    if (!draws || n <= 0 || ensure_sc(l) != 0) return -1;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    if (vkp_pass_begin(scene_w, scene_h, draws, n, &rw, &rh) != 0) return -1;
    if (!vkp_map_rect(rw, rh, (const int[4]){0, 0, scene_w, scene_h}, r)) { vkp_pass_abort(); hide_clipped_game(); return 0; }
    int wait_fd;
    int idx = take_free_slot(l, rw, rh, AHB_RGBA8, &wait_fd);
    if (idx < 0) { vkp_pass_abort(); log_drop(l); return g_alloc_failed ? -1 : 0; }
    if (vkp_pass_copy_to(l->slots[idx].img, wait_fd) != 0) return -1;
    if (present_slot(l, idx, r, NULL, 0) != 0) return -1;
    if (!l->first_logged) {
        l->first_logged = 1;
        droiddeck_log("layer", "presenting %dx%d frames on their own SurfaceControl layer (%s pool, %d buffers); "
                   "HUD and pointer stay Android views above it", rw, rh,
                   pool_kind(l->pool_modifier), l->pool_n);
    }
    vkp_signal_first_frame();
    return 0;
}

static void slots_idle(struct layer *l, const int *idx, int from, int to) {
    pthread_mutex_lock(&g_lock);
    for (int i = from; i < to; i++) l->slots[idx[i]].busy = 0;
    pthread_mutex_unlock(&g_lock);
}

static uint32_t g_hdr_pool_fmt = AHB_RGB10A2;

static int take_hdr_slot(struct layer *l, int w, int h, int *wait_fd) {
    int idx = take_free_slot(l, w, h, g_hdr_pool_fmt, wait_fd);
    if (idx < 0 && g_alloc_failed && g_hdr_pool_fmt == AHB_RGB10A2) {
        g_hdr_pool_fmt = AHB_RGBA8;
        droiddeck_log("color", "%s: this device will not make a 10-bit layer buffer (RGBA1010102): the HDR picture goes "
                   "on 8-bit buffers instead (still tagged BT2020_PQ; less precision)", l->name);
        idx = take_free_slot(l, w, h, g_hdr_pool_fmt, wait_fd);
    }
    return idx;
}

static void plan_output(int k, int m) {
    int64_t planned = 0;
    if (!g_showing_queued) vkp_framegen_output_planned(k, m, &planned);
    sc_layer_set_planned(planned);
}

static void discard_waiting_original(void);

static int show_generated(struct layer *l, const int *idx, int m, int real, const int r[8],
                          const struct droiddeck_color *color, const struct sc_layer_feedback *feedback) {
    g_group_index = 0;
    g_group_frames = m + 1;
    for (int k = 0; k < m; k++) {
        plan_output(k, m);
        if (present_slot(l, idx[k], r, color, 0) == 0) {
            /* An applied intermediate cannot be rolled back if a later transaction fails. */
            if (!k) discard_waiting_original();
            continue;
        }
        vkp_framegen_pacer_abort();
        slots_idle(l, idx, k, m);
        if (real) slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        g_group_index = 0;
        g_group_frames = 1;
        return -1;
    }
    if (g_showing_queued) vkp_framegen_queue_shown(m);
    else vkp_framegen_presented(m);
    if (real) {
        plan_output(m, m);
        if (present_slot_xform(l, idx[VKP_FG_MAX_GENERATIONS], r, color, 0, 0, feedback) != 0) {
            vkp_framegen_pacer_abort();
            slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
            g_group_index = 0;
            g_group_frames = 1;
            return -1;
        }
        if (!m) discard_waiting_original();
        l->first_logged = 1;
        vkp_signal_first_frame();
    }
    return 0;
}

/* The pictures of queued frames, the oldest first. They go to the display when the GPU has finished them and not before:
 * one layer with an unfinished buffer can hold up the whole screen. */
static struct queued {
    int idx[VKP_FG_MAX_GENERATIONS + 1], m, r[8], fd, coloured;
    struct droiddeck_color color;
    struct sc_layer_feedback feedback;
    uint64_t output_serial;
} g_queued[VKP_QUEUE_FRAMES];
static int g_queued_n, g_retry_gpu;
/* One GPU-complete original can wait for Android independently of younger GPU work. */
static struct queued g_waiting_original;
static uint64_t g_queue_serial;
static int g_queue_w, g_queue_h;
/* Presents the display has not reported back yet. Above this a game frame leaves one generated image out, and a game faster
 * than the panel leaves a frame out. */
#define QUEUE_RESERVE 5

static void queued_discard(struct layer *l, const struct queued *q) {
    if (q->feedback.discard) q->feedback.discard(q->feedback.data);
    /* The GPU may still be writing them: the slots carry its fence on. A slot that cannot have a copy of it is parked with
     * the fence itself until it signals. */
    struct parked p = {.fd = q->fd};
    for (int i = 0; i <= q->m; i++) {
        const int at = i < q->m ? i : VKP_FG_MAX_GENERATIONS, fd = dup(q->fd);
        if (fd < 0) { p.idx[p.n++] = q->idx[at]; continue; }
        slot_keep_fence(&l->slots[q->idx[at]], fd);
        slots_idle(l, q->idx, at, at + 1);
    }
    if (p.n && g_parked_n < POOL_MAX) g_parked[g_parked_n++] = p;
    else close(q->fd);
}

static struct queued queued_pop(void) {
    const struct queued q = g_queued[0];
    memmove(&g_queued[0], &g_queued[1], sizeof(g_queued[0]) * (size_t)(VKP_QUEUE_FRAMES - 1));
    g_queued_n--;
    g_retry_gpu = 0;
    g_queue_serial++;
    return q;
}

static void cancel_picture(struct sc_layer_feedback *f) {
    if (f->discard) f->discard(f->data);
    /* Leave the watched fence in place. The pump still owns the display buffers. */
    *f = (struct sc_layer_feedback){.cancelled = 1};
}

static void discard_waiting_original(void) {
    struct queued *q = &g_waiting_original;
    if (!q->feedback.owner) return;
    slots_idle(layer_of(SC_LAYER_GAME), q->idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
    cancel_picture(&q->feedback);
}

void sc_layer_surface_gone(const void *owner) {
    if (!owner) return;
    if (g_waiting_original.feedback.owner == owner) discard_waiting_original();
    if (g_original_owner == owner) g_original_owner = NULL;
    for (int i = 0; i < g_queued_n; i++) {
        struct sc_layer_feedback *f = &g_queued[i].feedback;
        if (f->owner == owner) cancel_picture(f);
    }
}

void sc_layer_select_surface(const void *owner) {
    if (g_waiting_original.feedback.owner != owner) discard_waiting_original();
    if (g_original_owner != owner) g_original_owner = NULL;
    for (int i = 0; i < g_queued_n; i++) {
        struct sc_layer_feedback *f = &g_queued[i].feedback;
        if (f->owner && f->owner != owner) cancel_picture(f);
    }
}

/* A sync file is readable on failure too. Only a successful GPU pass can go to the display. */
static VkResult queued_gpu_status(const struct queued *q, int wait_ms) {
    const int64_t deadline = wait_ms > 0 ? now_ns() + wait_ms * 1000000LL : 0;
    if (wait_ms >= 0 && fence_wait(q->fd, wait_ms) <= 0) return VK_TIMEOUT;
    struct sync_file_info info = {0};
    int r;
    do { r = ioctl(q->fd, SYNC_IOC_FILE_INFO, &info); } while (r < 0 && errno == EINTR);
    if (r == 0 && info.status) return info.status > 0 ? VK_SUCCESS : VK_ERROR_UNKNOWN;
    const int64_t left = deadline ? deadline - now_ns() : 0;
    return vkp_output_status(q->output_serial, left > 0 ? (uint64_t)left : 0);
}

static void present_ready(struct layer *l, struct queued q) {
    pthread_mutex_lock(&g_lock);
    select_original_locked(q.feedback.owner);
    const int redundant = q.feedback.redraw && q.feedback.revision == g_original_revision;
    const int waiting = l->pending_callbacks;
    const int originals = q.feedback.owner ? g_pending_originals : waiting;
    pthread_mutex_unlock(&g_lock);
    int cut = 0;
    if (q.m > 0 && waiting > QUEUE_RESERVE) {
        q.m--;
        slots_idle(l, q.idx, q.m, q.m + 1);
        cut = 1;
    } else if (!q.m && originals > QUEUE_RESERVE + 2 && q.feedback.owner && !redundant &&
               !(q.feedback.redraw && !q.feedback.complete &&
                 g_waiting_original.feedback.owner == q.feedback.owner &&
                 g_waiting_original.feedback.revision == q.feedback.revision)) {
        discard_waiting_original();
        g_waiting_original = q;
        return;
    } else if (q.m == 0 && (originals > QUEUE_RESERVE + 2 ||
                            (originals && redundant && !q.feedback.complete))) {
        slots_idle(l, q.idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        if (q.feedback.discard) q.feedback.discard(q.feedback.data);
        return;
    }
    g_showing_queued = 1;
    g_group_cut = cut;
    const int submitted = show_generated(l, q.idx, q.m, 1, q.r, q.coloured ? &q.color : NULL, &q.feedback) == 0;
    g_group_cut = 0;
    g_showing_queued = 0;
    if (!submitted && q.feedback.discard) q.feedback.discard(q.feedback.data);
}

/* The pump has already polled the sync file. Its semaphore may precede the Vulkan fence.
 * In that gap keep the head and use the retry timer instead of watching a readable fd. */
enum { QUEUE_PUMP = -1 };
static int queued_next(struct layer *l, int wait_ms) {
    const struct queued *head = &g_queued[0];
    const VkResult status = head->feedback.cancelled || !vkp_framegen_active()
        ? VK_ERROR_UNKNOWN : queued_gpu_status(head, wait_ms);
    if (wait_ms == QUEUE_PUMP && status == VK_TIMEOUT) {
        g_retry_gpu = 1;
        return 0;
    }
    struct queued q = queued_pop();
    if (status != VK_SUCCESS) queued_discard(l, &q);
    else {
        close(q.fd);
        q.fd = -1;
        present_ready(l, q);
    }
    return 1;
}

static void pool_shrink(struct layer *l) {
    if (g_parked_n) parked_release();
    if (l->pool_n <= POOL_GAME || vkp_framegen_queues()) return;
    for (int i = POOL_GAME; i < l->pool_n; i++) {
        struct slot *s = &l->slots[i];
        if (!s->ahb) continue;
        pthread_mutex_lock(&g_lock);
        const int idle = i != l->cur_slot && !s->busy && (s->release_fd < 0 || fence_signalled(s->release_fd));
        const int fd = idle ? s->release_fd : -1;
        const int dmabuf_fd = (idle && s->linear) ? s->dmabuf_fd : -1;
        const uint64_t generation = s->generation + 1;
        pthread_mutex_unlock(&g_lock);
        if (!idle) return;
        if (fd >= 0) close(fd);
        if (dmabuf_fd >= 0) vkp_framegen_t2_forget_fd(dmabuf_fd);
        if (s->img) { vkp_image_forget_storage_view(s->img); vkp_image_destroy(s->img); }
        AHardwareBuffer_release(s->ahb);
        pthread_mutex_lock(&g_lock);
        memset(s, 0, sizeof(*s));
        s->release_fd = -1;
        s->dmabuf_fd = -1;
        s->generation = generation;
        pthread_mutex_unlock(&g_lock);
    }
    pthread_mutex_lock(&g_lock);
    l->pool_n = POOL_GAME;
    pthread_mutex_unlock(&g_lock);
}

static void t2_flush_retired(void) {
    for (;;) {
        AHardwareBuffer *ahb = NULL;
        int fd = -1;
        pthread_mutex_lock(&g_lock);
        if (g_t2_retire_n > 0) {
            g_t2_retire_n--;
            ahb = g_t2_retire[g_t2_retire_n].ahb;
            fd = g_t2_retire[g_t2_retire_n].fd;
        }
        pthread_mutex_unlock(&g_lock);
        if (!ahb) break;
        if (fd >= 0) vkp_framegen_t2_forget_fd(fd);
        AHardwareBuffer_release(ahb);
    }
}

static int g_t2_live;
static int g_t2_rot_cur = -1;

static void t2_in_clear_npu_refs(void) {
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < T2_IN_RING; i++) g_t2_in[i].npu_refs = 0;
    g_t2_taken_prev = -1;
    pthread_mutex_unlock(&g_lock);
    g_t2_live = 0;
}

static void t2_in_release(struct layer *l, int force_all) {
    t2_in_clear_npu_refs();
    if (force_all) g_t2_rot_cur = -1;
    for (int i = 0; i < T2_IN_RING; i++) {
        AHardwareBuffer *ahb = NULL;
        struct vkp_image *img = NULL;
        int fd = -1, rfd = -1;
        pthread_mutex_lock(&g_lock);
        struct t2_in_slot *s = &g_t2_in[i];
        const int can_free = s->ahb && (force_all ||
            (i != l->cur_t2_in_slot && !s->sf_busy && (s->release_fd < 0 || fence_signalled(s->release_fd))));
        if (can_free) {
            ahb = s->ahb; img = s->img; fd = s->fd; rfd = s->release_fd;
            const uint64_t gen = s->generation + 1;
            memset(s, 0, sizeof(*s));
            s->fd = -1; s->release_fd = -1; s->generation = gen;
        }
        pthread_mutex_unlock(&g_lock);
        if (!ahb) continue;
        if (rfd >= 0) {
            if (force_all) fence_wait(rfd, 100);
            close(rfd);
        }
        if (fd >= 0) vkp_framegen_t2_forget_fd(fd);
        if (img) { vkp_image_forget_storage_view(img); vkp_image_destroy(img); }
        AHardwareBuffer_release(ahb);
    }
}

static void t2_prepare_pool(struct layer *l, int w, int h) {
    pthread_mutex_lock(&g_lock);
    l->pool_n = POOL_MAX;
    pthread_mutex_unlock(&g_lock);
    for (int i = 0; i < POOL_MAX; i++) {
        AHardwareBuffer *ahb = NULL;
        struct vkp_image *img = NULL;
        int dmabuf_fd = -1, rfd = -1;
        pthread_mutex_lock(&g_lock);
        struct slot *s = &l->slots[i];
        const int stale = s->img != NULL || (s->ahb && (!s->linear || s->w != w || s->h != h || s->fmt != AHB_RGBA8));
        if (stale && i != l->cur_slot && !s->busy && (s->release_fd < 0 || fence_signalled(s->release_fd))) {
            ahb = s->ahb; img = s->img; rfd = s->release_fd;
            dmabuf_fd = s->linear ? s->dmabuf_fd : -1;
            const uint64_t gen = s->generation + 1;
            memset(s, 0, sizeof(*s));
            s->release_fd = -1; s->dmabuf_fd = -1; s->generation = gen;
        }
        pthread_mutex_unlock(&g_lock);
        if (!ahb && !img) continue;
        if (rfd >= 0) close(rfd);
        if (dmabuf_fd >= 0) vkp_framegen_t2_forget_fd(dmabuf_fd);
        if (img) { vkp_image_forget_storage_view(img); vkp_image_destroy(img); }
        if (ahb) AHardwareBuffer_release(ahb);
    }
}

static int t2_in_take_slot(struct layer *l, int w, int h) {
    int idx = -1, pending = -1, rfd = -1;
    pthread_mutex_lock(&g_lock);
    /* Pass 1: already-allocated matching size */
    for (int i = 0; i < T2_IN_RING; i++) {
        struct t2_in_slot *s = &g_t2_in[i];
        if (i == l->cur_t2_in_slot || s->sf_busy || s->npu_refs > 0 || !vkp_queue_passed(s->gpu_mark)) continue;
        if (s->ahb && s->w == w && s->h == h) {
            if (s->release_fd < 0 || fence_signalled(s->release_fd)) { idx = i; break; }
            if (pending < 0) pending = i;
        }
    }
    /* Pass 2: empty slot */
    if (idx < 0) {
        for (int i = 0; i < T2_IN_RING; i++) {
            struct t2_in_slot *s = &g_t2_in[i];
            if (i == l->cur_t2_in_slot || s->sf_busy || s->npu_refs > 0 || s->ahb) continue;
            idx = i;
            break;
        }
    }
    /* Pass 3: idle slot of another size */
    if (idx < 0) {
        for (int i = 0; i < T2_IN_RING; i++) {
            struct t2_in_slot *s = &g_t2_in[i];
            if (i == l->cur_t2_in_slot || s->sf_busy || s->npu_refs > 0 || !vkp_queue_passed(s->gpu_mark)) continue;
            if (s->release_fd < 0 || fence_signalled(s->release_fd)) { idx = i; break; }
            if (pending < 0) pending = i;
        }
    }
    if (idx < 0) idx = pending;
    if (idx >= 0) {
        struct t2_in_slot *s = &g_t2_in[idx];
        rfd = s->release_fd; s->release_fd = -1;
        s->npu_refs = 1;
        s->generation++;
    }
    pthread_mutex_unlock(&g_lock);
    if (idx < 0) return -1;
    struct t2_in_slot *s = &g_t2_in[idx];
    if (rfd >= 0) {
        if (!fence_signalled(rfd) && fence_wait(rfd, 100) <= 0) {
            pthread_mutex_lock(&g_lock);
            if (s->release_fd < 0) s->release_fd = rfd; else close(rfd);
            s->npu_refs = 0;
            pthread_mutex_unlock(&g_lock);
            return -1;
        }
        close(rfd);
    }
    if (s->ahb && (s->w != w || s->h != h)) {
        if (s->fd >= 0) vkp_framegen_t2_forget_fd(s->fd);
        if (s->img) { vkp_image_forget_storage_view(s->img); vkp_image_destroy(s->img); }
        AHardwareBuffer_release(s->ahb);
        s->ahb = NULL; s->img = NULL; s->fd = -1;
        s->stride = 0; s->size = 0; s->w = 0; s->h = 0; s->gpu_mark = 0;
    }
    if (!s->ahb) {
        AHardwareBuffer_Desc d = {
            .width = (uint32_t)w, .height = (uint32_t)h, .layers = 1, .format = AHB_RGBA8,
            .usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                     AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                     AHARDWAREBUFFER_USAGE_CPU_READ_RARELY |
                     AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY};
        AHardwareBuffer *ahb = NULL;
        if (AHardwareBuffer_allocate(&d, &ahb) != 0 || !ahb) {
            pthread_mutex_lock(&g_lock);
            s->npu_refs = 0;
            pthread_mutex_unlock(&g_lock);
            return -1;
        }
        AHardwareBuffer_Desc got;
        AHardwareBuffer_describe(ahb, &got);
        const struct droiddeck_native_handle *nh = api.getNativeHandle ? api.getNativeHandle(ahb) : NULL;
        uint64_t mod = MOD_LINEAR;
        const uint32_t stride_bytes = got.stride * 4;
        const uint32_t buf_size = stride_bytes * (uint32_t)h;
        int fd = (sniff_modifier(nh, &mod) && mod != MOD_LINEAR) ? -1 : sc_layer_ahb_fd(ahb, buf_size);
        struct vkp_image *img = fd >= 0
            ? vkp_image_import_dmabuf(fd, DRM_ABGR8888, MOD_LINEAR, w, h, stride_bytes, 0, 1) : NULL;
        if (!img) {
            AHardwareBuffer_release(ahb);
            pthread_mutex_lock(&g_lock);
            s->npu_refs = 0;
            pthread_mutex_unlock(&g_lock);
            return -1;
        }
        s->ahb = ahb; s->img = img; s->fd = fd;
        s->stride = stride_bytes; s->size = dmabuf_size(fd, buf_size);
        s->w = w; s->h = h;
    }
    return idx;
}

/* Called on NPU worker thread: acquire up to `want` free linear RGBA8 display AHB slots of size w x h. */
static int t2_acquire_out(void *ctx, uint32_t w, uint32_t h, int want, fge_t2_buf *out) {
    struct layer *l = (struct layer *)ctx;
    if (!l || !out || want <= 0 || w == 0 || h == 0) return 0;
    if (want > VKP_FG_MAX_GENERATIONS + 1) want = VKP_FG_MAX_GENERATIONS + 1;
    int got_n = 0;
    for (int k = 0; k < want; k++) {
        int idx = -1, pending = -1, rfd = -1, need_alloc = 0;
        pthread_mutex_lock(&g_lock);
        const int pool_n = l->pool_n;
        for (int i = 0; i < pool_n; i++) {
            struct slot *s = &l->slots[i];
            if (i == l->cur_slot || s->busy || s->img) continue;
            if (s->ahb && s->linear && s->w == (int)w && s->h == (int)h && s->fmt == AHB_RGBA8) {
                if (s->release_fd < 0 || fence_signalled(s->release_fd)) { idx = i; break; }
                if (pending < 0) pending = i;
            }
        }
        if (idx < 0) {
            for (int i = 0; i < pool_n; i++) {
                struct slot *s = &l->slots[i];
                if (i == l->cur_slot || s->busy || s->img || s->ahb) continue;
                if (s->release_fd < 0 || fence_signalled(s->release_fd)) { idx = i; break; }
                if (pending < 0) pending = i;
            }
        }
        if (idx < 0) {
            for (int i = 0; i < pool_n; i++) {
                struct slot *s = &l->slots[i];
                if (i == l->cur_slot || s->busy || s->img) continue;
                if (s->release_fd < 0 || fence_signalled(s->release_fd)) { idx = i; break; }
                if (pending < 0) pending = i;
            }
        }
        if (idx < 0) idx = pending;
        if (idx >= 0) {
            struct slot *s = &l->slots[idx];
            s->busy = 1;
            s->generation++;
            rfd = s->release_fd;
            s->release_fd = -1;
            need_alloc = !s->ahb || !s->linear || s->w != (int)w || s->h != (int)h || s->fmt != AHB_RGBA8;
        }
        pthread_mutex_unlock(&g_lock);
        if (idx < 0) break;

        if (rfd >= 0) {
            if (!fence_signalled(rfd) && fence_wait(rfd, 100) <= 0) {
                pthread_mutex_lock(&g_lock);
                struct slot *s = &l->slots[idx];
                if (s->release_fd < 0) s->release_fd = rfd; else close(rfd);
                s->busy = 0;
                pthread_mutex_unlock(&g_lock);
                break;
            }
            close(rfd);
        }

        if (need_alloc) {
            AHardwareBuffer *old_ahb = NULL;
            int old_fd = -1;
            pthread_mutex_lock(&g_lock);
            struct slot *s = &l->slots[idx];
            /* A buffer the NPU may have mapped is freed by the compositor's thread, which forgets its fd first
             * (t2_flush_retired). With no room to hand it over, keep it: freed here, its mapping would stay under a
             * number the next buffer can get. */
            if (s->ahb && s->linear && s->dmabuf_fd >= 0 && g_t2_retire_n >= T2_RETIRE_MAX) {
                s->busy = 0;
                pthread_mutex_unlock(&g_lock);
                break;
            }
            old_ahb = s->ahb;
            old_fd = s->linear ? s->dmabuf_fd : -1;
            s->ahb = NULL; s->linear = 0; s->dmabuf_fd = -1;
            s->stride = 0; s->size = 0; s->w = 0; s->h = 0; s->fmt = 0;
            if (old_ahb && g_t2_retire_n < T2_RETIRE_MAX) {
                g_t2_retire[g_t2_retire_n].ahb = old_ahb;
                g_t2_retire[g_t2_retire_n].fd = old_fd;
                g_t2_retire_n++;
                old_ahb = NULL;
            }
            pthread_mutex_unlock(&g_lock);
            if (old_ahb) AHardwareBuffer_release(old_ahb);

            AHardwareBuffer_Desc d = {
                .width = w, .height = h, .layers = 1, .format = AHB_RGBA8,
                .usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                         AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                         AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                         AHARDWAREBUFFER_USAGE_CPU_READ_RARELY |
                         AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY};
            AHardwareBuffer *ahb = NULL;
            if (AHardwareBuffer_allocate(&d, &ahb) != 0 || !ahb) {
                pthread_mutex_lock(&g_lock);
                l->slots[idx].busy = 0;
                pthread_mutex_unlock(&g_lock);
                break;
            }
            AHardwareBuffer_Desc got;
            AHardwareBuffer_describe(ahb, &got);
            const struct droiddeck_native_handle *nh = api.getNativeHandle ? api.getNativeHandle(ahb) : NULL;
            uint64_t mod = MOD_LINEAR;
            const uint32_t stride_bytes = got.stride * 4;
            const uint32_t buf_size = stride_bytes * h;
            int fd = (sniff_modifier(nh, &mod) && mod != MOD_LINEAR) ? -1 : sc_layer_ahb_fd(ahb, buf_size);
            if (fd < 0) {
                AHardwareBuffer_release(ahb);
                pthread_mutex_lock(&g_lock);
                l->slots[idx].busy = 0;
                pthread_mutex_unlock(&g_lock);
                break;
            }
            pthread_mutex_lock(&g_lock);
            s->ahb = ahb;
            s->w = (int)w; s->h = (int)h;
            s->fmt = AHB_RGBA8;
            s->linear = 1;
            s->dmabuf_fd = fd;
            s->stride = stride_bytes;
            s->size = dmabuf_size(fd, buf_size);
            pthread_mutex_unlock(&g_lock);
        }

        pthread_mutex_lock(&g_lock);
        struct slot *s = &l->slots[idx];
        out[got_n++] = (fge_t2_buf){
            .fd = s->dmabuf_fd,
            .stride = s->stride,
            .size = s->size,
            .slot_id = idx,
            .handle = s->ahb,
        };
        pthread_mutex_unlock(&g_lock);
    }
    return got_n;
}

static void t2_abort_out(void *ctx, const fge_t2_buf *out, int n) {
    struct layer *l = (struct layer *)ctx;
    if (!l || !out || n <= 0) return;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < n; i++) {
        const int idx = out[i].slot_id;
        if (idx >= 0 && idx < POOL_MAX) l->slots[idx].busy = 0;
    }
    pthread_mutex_unlock(&g_lock);
}

static void t2_ensure_callbacks(struct layer *l) {
    if (g_t2_callbacks_set) return;
    const fge_t2_callbacks cb = {
        .ctx = l,
        .acquire_out = t2_acquire_out,
        .abort_out = t2_abort_out,
    };
    vkp_framegen_set_t2_callbacks(&cb);
    g_t2_callbacks_set = 1;
}

static void rotate_t2_crop(int out_rot, int t2_w, int t2_h, const int r[8], int rr[8]) {
    if (out_rot == 1) {
        /* 90 CW portrait buffer (t2_h x t2_w): px = t2_h - 1 - y, py = x */
        rr[0] = t2_h - r[3];
        rr[1] = r[0];
        rr[2] = t2_h - r[1];
        rr[3] = r[2];
    } else if (out_rot == 3) {
        /* 270 CW portrait buffer (t2_h x t2_w): px = y, py = t2_w - 1 - x */
        rr[0] = r[1];
        rr[1] = t2_w - r[2];
        rr[2] = r[3];
        rr[3] = t2_w - r[0];
    } else {
        rr[0] = r[0]; rr[1] = r[1]; rr[2] = r[2]; rr[3] = r[3];
    }
    rr[4] = r[4]; rr[5] = r[5]; rr[6] = r[6]; rr[7] = r[7];
}

static int show_generated_t2(struct layer *l, const int *gen_idx, int m, int real_idx,
                             int real_rot_idx, int out_rot, const int r[8], int t2_w, int t2_h) {
    const int use_rot = (out_rot == 1 || out_rot == 3) && real_rot_idx >= 0 && real_rot_idx < POOL_MAX;
    /* ANATIVEWINDOW_TRANSFORM_ROTATE_270 (7) cancels 90 CW pre-rotation on a 90 deg display;
     * ANATIVEWINDOW_TRANSFORM_ROTATE_90 (4) cancels 270 CW pre-rotation on a 270 deg display,
     * giving HWC a 0 deg net layer transform so SDM bypasses its inline rotator (IWE). */
    const int xform = use_rot ? (out_rot == 1 ? 7 : 4) : 0;
    int rr[8];
    if (use_rot) rotate_t2_crop(out_rot, t2_w, t2_h, r, rr);
    else memcpy(rr, r, sizeof(rr));
    g_group_index = 0;
    g_group_frames = m + 1;
    for (int k = 0; k < m; k++) {
        plan_output(k, m);
        if (gen_idx[k] >= 0 && gen_idx[k] < POOL_MAX &&
            present_slot_xform(l, gen_idx[k], rr, NULL, 0, xform, NULL) == 0)
            continue;
        vkp_framegen_pacer_abort();
        for (int j = k; j < m; j++)
            if (gen_idx[j] >= 0 && gen_idx[j] < POOL_MAX) slots_idle(l, gen_idx, j, j + 1);
        if (use_rot) slots_idle(l, &real_rot_idx, 0, 1);
        g_group_index = 0;
        g_group_frames = 1;
        return -1;
    }
    vkp_framegen_queue_shown(m);
    if (use_rot) {
        plan_output(m, m);
        if (present_slot_xform(l, real_rot_idx, rr, NULL, 0, xform, NULL) != 0) {
            vkp_framegen_pacer_abort();
            slots_idle(l, &real_rot_idx, 0, 1);
            g_group_index = 0;
            g_group_frames = 1;
            return -1;
        }
        l->first_logged = 1;
        vkp_signal_first_frame();
    } else if (real_idx >= 0 && real_idx < T2_IN_RING) {
        plan_output(m, m);
        if (present_t2_in_slot(l, real_idx, r) != 0) {
            vkp_framegen_pacer_abort();
            g_group_index = 0;
            g_group_frames = 1;
            return -1;
        }
        l->first_logged = 1;
        vkp_signal_first_frame();
    }
    return 0;
}

/* Neither the fence nor the retry timer could be watched. Share the normal
 * 100 ms wait across the whole queue, checking ready pictures even at timeout. */
void sc_layer_wait_pictures(void) {
    const int64_t deadline = now_ns() + 100000000LL;
    while (g_queued_n) {
        const int64_t left = deadline - now_ns();
        queued_next(layer_of(SC_LAYER_GAME), left > 0 ? (int)((left + 999999) / 1000000) : 0);
    }
}

/* The game is shown another way now: nothing that is still on its way may follow. */
static void queue_drop(struct layer *l) {
    discard_waiting_original();
    g_original_owner = NULL;
    g_queue_w = 0;
    vkp_framegen_queue_drop();
    while (g_queued_n) {
        const struct queued q = queued_pop();
        queued_discard(l, &q);
    }
    t2_in_release(l, 0);
    t2_flush_retired();
    pool_shrink(l);
}

int sc_layer_queue_fd(void) { return g_queued_n && !g_retry_gpu ? g_queued[0].fd : -1; }
int sc_layer_queue_needs_retry(void) { return g_retry_gpu || g_waiting_original.feedback.owner != NULL; }
uint64_t sc_layer_queue_serial(void) { return g_queue_serial; }

/* A crop, destination or output mapping change needs a new display transaction even on the same buffer.
 * Compare the revision with the last submitted original, since an earlier queued draw may have failed. */
static uint64_t draw_revision(const struct vkp_draw *d, const int mapped[8], int redraw) {
    static struct vkp_draw last;
    static int last_map[8];
    static uint64_t revision;
    if (!redraw || memcmp(last_map, mapped, sizeof(last_map)) ||
        d->sx != last.sx || d->sy != last.sy || d->sw != last.sw || d->sh != last.sh ||
        d->dx != last.dx || d->dy != last.dy || d->dw != last.dw || d->dh != last.dh || d->blend != last.blend)
        revision++;
    memcpy(last_map, mapped, sizeof(last_map));
    last = *d;
    return revision;
}

static int place_generated(struct layer *l, int n, int rw, int rh, const struct vkp_hdr_frame *hf,
                           int scene_w, int scene_h, int composed, const struct droiddeck_color *color,
                           const struct vkp_draw *draw, struct sc_layer_submission *submission) {
    int r[8], idx[VKP_FG_MAX_GENERATIONS + 1], m = 0, first_fd = -1, have_fd = 0;
    struct vkp_image *dst[VKP_FG_MAX_GENERATIONS], *real = NULL;
    const int deep = hf && !hf->tonemap;
    const int mapped = vkp_map_rect(rw, rh, (const int[4]){0, 0, scene_w, scene_h}, r);
    if (!mapped) n = 0;
    if (composed) {
        if (!mapped) {
            const int result = vkp_pass_abort();
            if (submission) submission->dropped = result == 0;
            hide_clipped_game();
            return result;
        }
        if (submission && submission->feedback.owner)
            submission->feedback.revision = draw_revision(draw, r, submission->feedback.redraw);
        idx[VKP_FG_MAX_GENERATIONS] = deep ? take_hdr_slot(l, rw, rh, &first_fd)
                                           : take_free_slot(l, rw, rh, AHB_RGBA8, &first_fd);
        if (idx[VKP_FG_MAX_GENERATIONS] < 0) {
            const int result = vkp_pass_abort();
            vkp_framegen_pacer_abort();
            log_drop(l);
            if (submission) submission->dropped = !g_alloc_failed && result == 0;
            return g_alloc_failed ? -1 : result;
        }
        pthread_mutex_lock(&g_lock);
        l->slots[idx[VKP_FG_MAX_GENERATIONS]].busy = 1;
        pthread_mutex_unlock(&g_lock);
        real = l->slots[idx[VKP_FG_MAX_GENERATIONS]].img;
        have_fd = 1;
    }
    for (; m < n; m++) {
        int fd;
        idx[m] = take_free_slot(l, rw, rh, deep ? g_hdr_pool_fmt : AHB_RGBA8, &fd);
        if (idx[m] < 0) { log_drop(l); break; }
        if (have_fd && fd >= 0) {
            if (fence_wait(fd, 100) <= 0) { slot_keep_fence(&l->slots[idx[m]], fd); log_drop(l); break; }
            close(fd);
        }
        pthread_mutex_lock(&g_lock);
        l->slots[idx[m]].busy = 1;
        pthread_mutex_unlock(&g_lock);
        dst[m] = l->slots[idx[m]].img;
        if (!have_fd) { first_fd = fd; have_fd = 1; }
    }
    const struct sc_layer_feedback *completion = submission && submission->feedback.owner &&
        (submission->wait_for_gpu || vkp_pass_gpu_queued()) ? &submission->feedback : NULL;
    if (vkp_pass_copy_generated(dst, m, real, first_fd) != 0) {
        vkp_framegen_pacer_abort();
        slots_idle(l, idx, 0, m);
        if (real) slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        return -1;
    }
    const int finished = vkp_pass_take_finished();
    if (finished >= 0) {
        while (g_queued_n >= (vkp_framegen_lsfg_npu() ? VKP_QUEUE_FRAMES : VKP_GPU_QUEUE_FRAMES)) queued_next(l, 100);
        struct queued *q = &g_queued[g_queued_n++];
        memcpy(q->idx, idx, sizeof(idx));
        memcpy(q->r, r, sizeof(r));
        q->m = m;
        q->fd = finished;
        q->feedback = (struct sc_layer_feedback){0};
        q->output_serial = vkp_output_serial();
        if (submission) submission->queued = &q->feedback;
        q->coloured = color != NULL;
        if (color) q->color = *color;
        return m;
    }
    /* This pass was waited for, and so is everything sent before it. */
    while (g_queued_n) queued_next(l, 100);
    /* A failed fence export can turn a queued pass into a synchronous GPU wait. Android still owns presentation. */
    if (show_generated(l, idx, m, real != NULL, r, color, completion) != 0) return -1;
    if (completion && completion->complete) submission->submitted = 1;
    if (hf && hf->color && hf->color->dataspace)
        droiddeck_color_frame_shown(hf->color, deep ? DROIDDECK_HDR_COMPOSED : DROIDDECK_HDR_TONEMAPPED,
                                    deep ? g_hdr_pool_fmt : AHB_RGBA8);
    return m;
}

/* Acquire display slots upfront and run LsfgGenerate directly into them when all have storage views.
 * Returns 1 if handled directly, 0 to fall back to the blit path, -1 if queued pass begin failed. */
static int place_queued_direct(struct layer *l, int make_room, int pw, int ph, int pngen) {
    int r[8], idx[VKP_FG_MAX_GENERATIONS + 1], m = 0, first_fd = -1, first_fd_slot = -1;
    struct vkp_image *dst[VKP_FG_MAX_GENERATIONS], *real = NULL;
    if (!vkp_map_rect(pw, ph, (const int[4]){0, 0, g_queue_w, g_queue_h}, r)) return 0;

    int rfd = -1;
    idx[VKP_FG_MAX_GENERATIONS] = take_free_slot(l, pw, ph, AHB_RGBA8, &rfd);
    if (idx[VKP_FG_MAX_GENERATIONS] < 0) return 0;
    pthread_mutex_lock(&g_lock);
    l->slots[idx[VKP_FG_MAX_GENERATIONS]].busy = 1;
    pthread_mutex_unlock(&g_lock);
    real = l->slots[idx[VKP_FG_MAX_GENERATIONS]].img;
    if (rfd >= 0) { first_fd = rfd; first_fd_slot = idx[VKP_FG_MAX_GENERATIONS]; }

    int direct_ok = real != NULL;
    for (; direct_ok && m < pngen; m++) {
        int fd = -1;
        idx[m] = take_free_slot(l, pw, ph, AHB_RGBA8, &fd);
        if (idx[m] < 0) { direct_ok = 0; break; }
        /* Wait on every generated slot's release fence upfront so DispatchGenerateQueued
         * (recorded during vkp_pass_begin_queued_direct) never writes a slot SF still reads
         * even if pass_finish later falls into pass_fail(). */
        if (fd >= 0) {
            if (fence_wait(fd, 100) <= 0) {
                slot_keep_fence(&l->slots[idx[m]], fd);
                direct_ok = 0;
                break;
            }
            close(fd);
        }
        pthread_mutex_lock(&g_lock);
        l->slots[idx[m]].busy = 1;
        pthread_mutex_unlock(&g_lock);
        dst[m] = l->slots[idx[m]].img;
        if (!dst[m] || vkp_image_storage_view(dst[m]) == VK_NULL_HANDLE ||
            vkp_image_width(dst[m]) != pw || vkp_image_height(dst[m]) != ph) {
            m++;
            direct_ok = 0;
            break;
        }
    }
    if (!direct_ok || m < pngen) {
        if (first_fd >= 0) slot_keep_fence(&l->slots[first_fd_slot], first_fd);
        slots_idle(l, idx, 0, m);
        slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        return 0;
    }

    int rw = 0, rh = 0;
    const int n = vkp_pass_begin_queued_direct(make_room, dst, m, &rw, &rh);
    if (n < 0) {
        if (first_fd >= 0) slot_keep_fence(&l->slots[first_fd_slot], first_fd);
        slots_idle(l, idx, 0, m);
        slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        return -1;
    }
    const int use_m = n < m ? n : m;
    if (use_m < m) slots_idle(l, idx, use_m, m);
    if (vkp_pass_copy_generated(dst, use_m, real, first_fd) != 0) {
        vkp_framegen_pacer_abort();
        slots_idle(l, idx, 0, use_m);
        slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        return 1;
    }
    const int finished = vkp_pass_take_finished();
    if (finished >= 0) {
        if (g_queued_n == VKP_QUEUE_FRAMES) queued_next(l, 100);
        struct queued *q = &g_queued[g_queued_n++];
        memcpy(q->idx, idx, sizeof(idx));
        memcpy(q->r, r, sizeof(r));
        q->m = use_m;
        q->fd = finished;
        q->feedback = (struct sc_layer_feedback){0};
        q->output_serial = vkp_output_serial();
        q->coloured = 0;
        return 1;
    }
    while (g_queued_n) queued_next(l, 100);
    show_generated(l, idx, use_m, 1, r, NULL, NULL);
    return 1;
}

void sc_layer_queue_pump(int make_room) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    int rw = 0, rh = 0, n;
    t2_flush_retired();
    while (g_queued_n && fence_signalled(g_queued[0].fd)) {
        if (!queued_next(l, QUEUE_PUMP)) break;
    }
    if (g_waiting_original.feedback.owner) {
        if (!vkp_framegen_active() || vkp_framegen_lsfg_npu()) discard_waiting_original();
        else {
            pthread_mutex_lock(&g_lock);
            const int room = g_pending_originals <= QUEUE_RESERVE + 2;
            pthread_mutex_unlock(&g_lock);
            if (room) {
                const struct queued q = g_waiting_original;
                g_waiting_original.feedback.owner = NULL;
                present_ready(l, q);
            }
        }
    }

    fge_t2_done t2;
    while (vkp_framegen_t2_take(make_room, &t2)) {
        const int ready = g_queue_w && ensure_sc(l) == 0 && vkp_update_map(g_queue_w, g_queue_h) == 0;
        int r[8];
        const int mapped = ready && vkp_map_rect((int)t2.w, (int)t2.h,
                                                 (const int[4]){0, 0, g_queue_w, g_queue_h}, r);
        int m = t2.ngen;
        if (m < 0) m = 0;
        if (m > VKP_FG_MAX_GENERATIONS) m = VKP_FG_MAX_GENERATIONS;
        int gen_idx[VKP_FG_MAX_GENERATIONS];
        for (int k = 0; k < m; k++) gen_idx[k] = t2.gen[k].slot_id;
        const int real_idx = t2.real.slot_id;
        const int real_rot_idx = (t2.out_rot == 1 || t2.out_rot == 3) ? t2.real_rot.slot_id : -1;

        pthread_mutex_lock(&g_lock);
        if (real_idx >= 0 && real_idx < T2_IN_RING && g_t2_in[real_idx].npu_refs > 0)
            g_t2_in[real_idx].npu_refs--;
        if (g_t2_taken_prev >= 0 && g_t2_taken_prev < T2_IN_RING && g_t2_in[g_t2_taken_prev].npu_refs > 0)
            g_t2_in[g_t2_taken_prev].npu_refs--;
        g_t2_taken_prev = (real_idx >= 0 && real_idx < T2_IN_RING) ? real_idx : -1;
        const int waiting = l->pending_callbacks;
        pthread_mutex_unlock(&g_lock);

        if (!mapped || !t2.real_ready) {
            for (int k = 0; k < m; k++)
                if (gen_idx[k] >= 0 && gen_idx[k] < POOL_MAX) slots_idle(l, gen_idx, k, k + 1);
            if (real_rot_idx >= 0 && real_rot_idx < POOL_MAX) slots_idle(l, &real_rot_idx, 0, 1);
            continue;
        }
        int cut = 0;
        if (m > 0 && waiting > QUEUE_RESERVE) {
            m--;
            if (gen_idx[m] >= 0 && gen_idx[m] < POOL_MAX) slots_idle(l, gen_idx, m, m + 1);
            cut = 1;
        } else if (m == 0 && waiting > QUEUE_RESERVE + 2) {
            if (real_rot_idx >= 0 && real_rot_idx < POOL_MAX) slots_idle(l, &real_rot_idx, 0, 1);
            continue;
        }
        while (g_queued_n) queued_next(l, 100);
        g_showing_queued = 1;
        g_group_cut = cut;
        show_generated_t2(l, gen_idx, m, real_idx, real_rot_idx, t2.out_rot, r, (int)t2.w, (int)t2.h);
        g_group_cut = 0;
        g_showing_queued = 0;
    }

    while (vkp_framegen_queue_ready(make_room)) {
        /* Before the pass begins: the map may make the swapchain again. */
        const int ready = g_queue_w && ensure_sc(l) == 0 && vkp_update_map(g_queue_w, g_queue_h) == 0;
        int pw = 0, ph = 0, pngen = 0;
        if (ready && vkp_framegen_queue_peek(make_room, &pw, &ph, &pngen) &&
            pngen > 0 && pngen <= VKP_FG_MAX_GENERATIONS &&
            !vkp_pass_queued_upscaling(pw, ph)) {
            const int dr = place_queued_direct(l, make_room, pw, ph, pngen);
            if (dr < 0) break;
            if (dr > 0) continue;
        }
        if ((n = vkp_pass_begin_queued(make_room, &rw, &rh)) < 0) break;
        if (!ready) vkp_pass_abort();
        else place_generated(l, n, rw, rh, NULL, g_queue_w, g_queue_h, 1, NULL, NULL, NULL);
    }
}

int sc_layer_present_generated(const struct vkp_draw *draws, int n_draws, const struct vkp_hdr_frame *hf,
                               int scene_w, int scene_h, int composed, const struct droiddeck_color *color,
                               struct sc_layer_submission *submission) {
    struct sc_layer_submission untracked = {0};
    if (!submission) submission = &untracked;
    submission->queued = NULL;
    submission->submitted = 0;
    submission->dropped = 0;
    if (submission->use_compositor) return -1;
    struct layer *l = layer_of(SC_LAYER_GAME);
    int rw = 0, rh = 0;
    sc_layer_queue_pump(1);
    g_group_index = 0;
    g_group_frames = 1;
    if (!draws || n_draws <= 0 || ensure_sc(l) != 0) return -1;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    if (hf) composed = 1;
    vkp_framegen_set_paced_route(composed);
    if (hf && hf->tonemap) color = NULL;

    int t2_w = 0, t2_h = 0;
    if (!hf && composed && vkp_framegen_lsfg_npu() &&
        vkp_pass_t2_size(scene_w, scene_h, draws, n_draws, &t2_w, &t2_h)) {
        t2_ensure_callbacks(l);
        const int deg = vkp_surface_rotation_degrees();
        const int t2_rot = (deg == 90) ? 1 : (deg == 270) ? 3 : 0;
        vkp_framegen_t2_set_rot(t2_rot);
        if (vkp_framegen_t2_supported(t2_w, t2_h)) {
            if (g_t2_rot_cur != t2_rot) {
                if (g_t2_live) {
                    vkp_framegen_queue_drop();
                    t2_in_clear_npu_refs();
                }
                g_t2_rot_cur = t2_rot;
                droiddeck_log("framegen", "LSFG Native: Tier 2 display pre-rotation: %s (panel %d deg)",
                              t2_rot == 1 ? "90 CW -> bufferTransform ROT_270 (HWC 0 deg, bypasses IWE)"
                            : t2_rot == 3 ? "270 CW -> bufferTransform ROT_90 (HWC 0 deg, bypasses IWE)"
                            : "off (landscape)",
                              deg);
            }
            t2_prepare_pool(l, t2_rot ? t2_h : t2_w, t2_rot ? t2_w : t2_h);
            const int in_idx = t2_in_take_slot(l, t2_w, t2_h);
            if (in_idx >= 0) {
                struct t2_in_slot *in = &g_t2_in[in_idx];
                VkFence fence = VK_NULL_HANDLE;
                if (vkp_pass_begin_generate_t2(scene_w, scene_h, draws, n_draws,
                                               in->img, &rw, &rh, &fence) == 0) {
                    const uint64_t mark = vkp_queue_mark();
                    pthread_mutex_lock(&g_lock);
                    in->gpu_mark = mark;
                    in->npu_refs = 2;
                    pthread_mutex_unlock(&g_lock);
                    const fge_t2_buf in_buf = {
                        .fd = in->fd,
                        .stride = in->stride,
                        .size = in->size,
                        .slot_id = in_idx,
                        .handle = in->ahb,
                    };
                    if (vkp_framegen_t2_submit(&in_buf, fence, rw, rh) == 1) {
                        pthread_mutex_lock(&g_lock);
                        l->pool_n = POOL_MAX;
                        pthread_mutex_unlock(&g_lock);
                        g_t2_live = 1;
                        g_queue_w = scene_w;
                        g_queue_h = scene_h;
                        g_game_queued = 1;
                        sc_layer_queue_pump(0);
                        return 0;
                    }
                }
                pthread_mutex_lock(&g_lock);
                in->npu_refs = 0;
                pthread_mutex_unlock(&g_lock);
            }
        }
    }
    if (g_t2_live) {
        vkp_framegen_queue_drop();
        t2_in_clear_npu_refs();
    }

    const int allow_gpu_queue = composed && !submission->wait_for_gpu;
    int n = vkp_pass_begin_generate(scene_w, scene_h, draws, n_draws, hf, allow_gpu_queue, &rw, &rh);
    if (n < 0) return -1;
    if (n == VKP_PASS_QUEUED) {
        pthread_mutex_lock(&g_lock);
        l->pool_n = POOL_MAX;
        pthread_mutex_unlock(&g_lock);
        g_queue_w = scene_w;
        g_queue_h = scene_h;
        g_game_queued = 1;
        sc_layer_queue_pump(0);
        return 0;
    }
    vkp_framegen_queue_drop();
    t2_in_clear_npu_refs();
    /* Only a pass that goes to the queue needs the larger pool. One that is waited for (an HDR picture, or a frame of another
     * engine) leaves the pool as it is. */
    if (vkp_pass_gpu_queued()) {
        pthread_mutex_lock(&g_lock);
        l->pool_n = POOL_MAX;
        pthread_mutex_unlock(&g_lock);
    } else {
        pool_shrink(l);
    }
    const int result = place_generated(l, n, rw, rh, hf, scene_w, scene_h, composed, color, draws, submission);
    if (submission->queued) g_game_queued = 1;
    return result;
}

int sc_layer_present_hdr_scene(const struct vkp_draw *draws, int n, const struct vkp_hdr_frame *hf,
                               int scene_w, int scene_h, const struct droiddeck_color *color) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    int rw = 0, rh = 0, r[8];
    queue_drop(l);
    if (!draws || n <= 0 || !hf || ensure_sc(l) != 0) return -1;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    if (vkp_pass_begin_hdr(scene_w, scene_h, draws, n, hf, &rw, &rh) != 0) return -1;
    if (!vkp_map_rect(rw, rh, (const int[4]){0, 0, scene_w, scene_h}, r)) { vkp_pass_abort(); hide_clipped_game(); return 0; }
    const int tm = hf->tonemap;
    int wait_fd;
    int idx = tm ? take_free_slot(l, rw, rh, AHB_RGBA8, &wait_fd) : take_hdr_slot(l, rw, rh, &wait_fd);
    if (idx < 0) { vkp_pass_abort(); log_drop(l); return g_alloc_failed ? -1 : 0; }
    if (vkp_pass_copy_to(l->slots[idx].img, wait_fd) != 0) return -1;
    if (present_slot(l, idx, r, tm ? NULL : color, 0) != 0) return -1;
    if (color && color->dataspace)
        droiddeck_color_frame_shown(color, tm ? DROIDDECK_HDR_TONEMAPPED : DROIDDECK_HDR_COMPOSED, tm ? AHB_RGBA8 : g_hdr_pool_fmt);
    static int said = -1;
    if (said != tm) {
        said = tm;
        if (tm)
            droiddeck_log("color", "tone-mapped picture on the game's display layer: %dx%d, %s 8-bit buffers, untagged "
                       "(sRGB) - HDR output is switched off", rw, rh,
                       pool_kind(l->pool_modifier));
        else {
            char cov[96];
            coverage_text(l, cov, sizeof(cov));
            droiddeck_log("color", "HDR picture on its own display layer: %dx%d, %s %s buffers, tagged %s%s%s", rw, rh,
                       pool_kind(l->pool_modifier),
                       g_hdr_pool_fmt == AHB_RGB10A2 ? "10-bit" : "8-bit",
                       color && color->dataspace == DROIDDECK_ADATASPACE_BT2020_PQ ? "BT2020_PQ" : "HDR",
                       cov[0] ? ", " : "", cov);
        }
    }
    if (!l->first_logged) l->first_logged = 1;
    vkp_signal_first_frame();
    return 0;
}

static int overlay_affordable(int *deg, int sw[2], int dw[2]) {
    *deg = vkp_surface_rotation_degrees();
    sw[0] = sw[1] = dw[0] = dw[1] = 0;
    if (!g_game_geo_known) return 1;
    if (*deg <= 0) return 1;
    sw[0] = g_game_src.right - g_game_src.left; sw[1] = g_game_src.bottom - g_game_src.top;
    dw[0] = g_game_dst.right - g_game_dst.left; dw[1] = g_game_dst.bottom - g_game_dst.top;
    if (sw[0] <= 0 || sw[1] <= 0) return 1;
    return !(dw[0] != sw[0] || dw[1] != sw[1]);
}

static int g_overlay_declined = -1;

int sc_layer_overlay_affordable(void) {
    layers_init();
    int deg, sr[2], ds[2];
    int ok = overlay_affordable(&deg, sr, ds);
    int want = ok ? 0 : 1;
    if (want != g_overlay_declined) {
        int first = g_overlay_declined < 0;
        g_overlay_declined = want;
        if (want)
            droiddeck_log("layer", "overlay layer declined: this display rotates every layer %d° and the game "
                       "layer is scaled %dx%d -> %dx%d, and on that combination a second layer drops the "
                       "whole frame to GPU composition for the rest of the session (measured). A nested "
                       "compositor is asked to compose its own overlays into the game picture; any other "
                       "window above the game goes on the copy path instead.",
                       deg, sr[0], sr[1], ds[0], ds[1]);
        else if (!first)
            droiddeck_log("layer", "overlay layer allowed again: the game layer is no longer both rotated and "
                       "scaled, so a second display layer costs nothing here");
    }
    return ok;
}

static int overlay_slot(struct layer *l, struct vkp_image *src, int *idx, int *wait_fd) {
    *wait_fd = -1;
    if (!src) return -1;
    if (!sc_layer_overlay_affordable()) return -1;
    if (ensure_sc(l) != 0) return -1;
    int sw = vkp_image_width(src), sh = vkp_image_height(src);
    if (sw <= 0 || sh <= 0) return -1;
    *idx = take_free_slot(l, sw, sh, AHB_RGBA8, wait_fd);
    if (*idx < 0) { log_drop(l); return g_alloc_failed ? -1 : 0; }
    return 1;
}

static int overlay_shown(struct layer *l, int idx, const int geo[8], int translucent) {
    if (present_slot(l, idx, geo, NULL, translucent) != 0) return -1;
    if (!l->first_logged) {
        l->first_logged = 1;
        log_layer_count();
    }
    return 0;
}

int sc_layer_present_overlay(struct vkp_image *src, const int geo[8], int translucent) {
    struct layer *l = layer_of(SC_LAYER_OVERLAY);
    if (!geo) return -1;
    int idx;
    struct vkp_blit blit = {.src = src, .wait_fd = -1};
    const int taken = overlay_slot(l, src, &idx, &blit.wait_fd);
    if (taken <= 0) return taken == 0 ? SC_OVERLAY_DROPPED : SC_OVERLAY_FAILED;
    blit.dst = l->slots[idx].img;
    if (vkp_blit_images(&blit, 1) != 0) return -1;
    return overlay_shown(l, idx, geo, translucent) == 0 ? SC_OVERLAY_SHOWN : SC_OVERLAY_FAILED;
}

#define POOL_IDLE_FREE_NS 10000000000LL

static void free_idle_pools(void) {
    static int64_t checked_ns;
    const int64_t now = now_ns();
    if (now - checked_ns < 1000000000LL) return;
    checked_ns = now;
    for (int i = 0; i < SC_LAYER_COUNT; i++) {
        struct layer *l = &g_layers[i];
        struct { AHardwareBuffer *ahb; struct vkp_image *img; int release_fd, dmabuf_fd; } gone[POOL_MAX];
        int freed = 0, left = 0;
        uint64_t bytes = 0;
        pthread_mutex_lock(&g_lock);
        for (int j = 0; j < POOL_MAX; j++) {
            struct slot *s = &l->slots[j];
            if (!s->ahb) continue;
            if (j == l->cur_slot || s->busy || now - s->used_ns < POOL_IDLE_FREE_NS ||
                (s->release_fd >= 0 && !fence_signalled(s->release_fd))) { left++; continue; }
            gone[freed].ahb = s->ahb;
            gone[freed].img = s->img;
            gone[freed].release_fd = s->release_fd;
            gone[freed].dmabuf_fd = s->linear ? s->dmabuf_fd : -1;
            bytes += (uint64_t)s->w * (uint64_t)s->h * 4;
            const uint64_t generation = s->generation + 1;
            memset(s, 0, sizeof(*s));
            s->release_fd = -1;
            s->dmabuf_fd = -1;
            s->generation = generation;
            freed++;
        }
        pthread_mutex_unlock(&g_lock);
        for (int k = 0; k < freed; k++) {
            if (gone[k].release_fd >= 0) close(gone[k].release_fd);
            if (gone[k].dmabuf_fd >= 0) vkp_framegen_t2_forget_fd(gone[k].dmabuf_fd);
            if (gone[k].img) { vkp_image_forget_storage_view(gone[k].img); vkp_image_destroy(gone[k].img); }
            AHardwareBuffer_release(gone[k].ahb);
        }
        if (freed)
            droiddeck_log("layer", "%s: %d pool buffer%s unused for %lld s freed (about %llu MiB), %d kept", l->name,
                          freed, freed == 1 ? "" : "s", POOL_IDLE_FREE_NS / 1000000000LL,
                          (unsigned long long)(bytes >> 20), left);
    }
}

static int hide_layer(struct layer *l) {
    if (!l->sc || !l->shown || api.state != 1) return 0;
    ASurfaceTransaction *tx = take_hide((int)(l - g_layers));
    if (!tx) return -1;
    api.setVisibility(tx, l->sc, ASC_VISIBILITY_HIDE);
    if (add_complete(tx, l, l->cur_slot, l->cur_token, 0) != 0) {
        /*
         * Keep the current buffer attached when its release callback cannot
         * be allocated. The hide can still apply without releasing the slot.
         */
        api.txApply(tx);
        api.txDelete(tx);
        l->shown = 0;
        droiddeck_log("layer", "%s: hidden; buffer release deferred because its callback could not be allocated", l->name);
        return 0;
    }
    replace_with_blank(tx, l);
    api.txApply(tx); api.txDelete(tx);
    pthread_mutex_lock(&g_lock);
    l->cur_slot = -1;
    l->cur_t2_in_slot = -1;
    pthread_mutex_unlock(&g_lock);
    l->shown = 0; l->cur_token = NULL;
    return 0;
}

void sc_layer_hide(void) {
    layers_init();
    queue_drop(&g_layers[SC_LAYER_GAME]);
    int said = g_layers[SC_LAYER_GAME].shown || g_layers[SC_LAYER_OVERLAY].sc;
    if (g_layers[SC_LAYER_OVERLAY].sc) sc_layer_hide_overlay();
    if (g_layers[SC_LAYER_GAME].shown) hide_layer(&g_layers[SC_LAYER_GAME]);
    if (said && !g_layers[SC_LAYER_GAME].shown && !g_layers[SC_LAYER_OVERLAY].shown)
        droiddeck_log("layer", "layers hidden (scene is not a single fullscreen window)");
    free_idle_pools();
}

void sc_layer_hide_overlay(void) {
    layers_init();
    struct layer *l = &g_layers[SC_LAYER_OVERLAY];
    free_idle_pools();
    if (!l->sc) return;
    if (l->shown && hide_layer(l) != 0) return;
    retire_sc(l);
    if (!l->sc) {
        droiddeck_log("layer", "%s: gone (nothing is above the game any more)", l->name);
        if (g_layers[SC_LAYER_GAME].sc) g_layers[SC_LAYER_GAME].recreate_pending = 1;
    }
}

void sc_layer_window_gone(void) {
    queue_drop(layer_of(SC_LAYER_GAME));
    vkp_framegen_set_t2_callbacks(NULL);
    g_t2_callbacks_set = 0;
    base_hide(1);
    if (api.state != 1) return;
    layers_init();
    for (int i = SC_LAYER_COUNT - 1; i >= 0; i--) retire_sc(&g_layers[i]);
    drain_and_free_pools();
}

void sc_layer_aim_take(unsigned *next, unsigned *later, unsigned *even) {
    *next = g_stat_aimed_next;
    *later = g_stat_aimed_later;
    *even = g_stat_aimed_even;
    g_stat_aimed_next = g_stat_aimed_later = g_stat_aimed_even = 0;
}

unsigned sc_layer_frames_take(void) {
    unsigned n = g_stat_layer_frames;
    g_stat_layer_frames = 0;
    return n;
}
