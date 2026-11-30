#define _GNU_SOURCE
#include "sc_layer.h"
#include "ahb_swapchain.h"
#include "droiddeck_color.h"
#include "present_cadence.h"
#include "vk_present.h"
#include "framegen_bridge.h"
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <android/rect.h>
#include <linux/sync_file.h>
#include <dlfcn.h>
#include <errno.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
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


#define POOL_MAX 8

struct slot {
    AHardwareBuffer *ahb;
    struct vkp_image *img;
    int w, h;
    uint32_t fmt;
    int release_fd;
    int busy;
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
    void *cur_token;
    ARect geo_src, geo_dst;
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
static void apply_frame_rate(ASurfaceTransaction *tx, struct layer *l);
static void coverage_text(const struct layer *l, char *out, size_t n);
static int g_layers_ready;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_pending_cb;
static unsigned g_stat_layer_frames;
static pthread_mutex_t g_timeline_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t g_timeline_present_ns, g_timeline_deadline_ns, g_timeline_period_ns;
static int g_timeline_late;
static int64_t g_cadence_seen_ns, g_cadence_gap_ns, g_cadence_target_ns;
static int g_group_frames = 1, g_group_index;
static unsigned g_stat_aimed_next, g_stat_aimed_later, g_stat_aimed_even;
static int g_two_logged;
static AHardwareBuffer *g_blank;
static ASurfaceControl *g_base_sc;
static int g_base_w, g_base_h, g_base_shown;

static void layers_init(void) {
    if (g_layers_ready) return;
    g_layers_ready = 1;
    g_layers[SC_LAYER_GAME] = (struct layer){.name = "droiddeck_wayland_game", .z = 1, .pool_n = POOL_MAX,
                                             .cur_slot = -1, .votes_rate = 1, .fps_applied = -1.0f, .hr_applied = -1.0f,
                                             .ds_applied = -1};
    g_layers[SC_LAYER_OVERLAY] = (struct layer){.name = "droiddeck_wayland_overlay", .z = 2, .pool_n = 3,
                                                .cur_slot = -1, .votes_rate = 0, .fps_applied = -1.0f,
                                                .hr_applied = -1.0f, .ds_applied = -1};
    for (int i = 0; i < SC_LAYER_COUNT; i++)
        for (int j = 0; j < POOL_MAX; j++) g_layers[i].slots[j].release_fd = -1;
}

static struct layer *layer_of(int id) {
    layers_init();
    return (id >= 0 && id < SC_LAYER_COUNT) ? &g_layers[id] : NULL;
}

struct complete_ctx {
    ASurfaceControl *sc;
    int layer;
    int prev_slot;
    uint64_t prev_generation;
    void *prev_token;
    int retire;
};

static int64_t now_ns(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void pacer_timeline_published(int64_t grid_ns, int64_t lead_ns, int64_t period_ns);

void sc_layer_frame_timeline(int64_t present_ns, int64_t deadline_ns, int64_t period_ns) {
    pthread_mutex_lock(&g_timeline_lock);
    g_timeline_present_ns = present_ns;
    g_timeline_deadline_ns = deadline_ns;
    g_timeline_period_ns = period_ns;
    pthread_mutex_unlock(&g_timeline_lock);
    present_cadence_set_timeline(present_ns, deadline_ns, period_ns, now_ns());
    pacer_timeline_published(present_ns, present_ns - deadline_ns, period_ns);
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

static void apply_present_time(ASurfaceTransaction *tx, int game) {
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
        if (steps < g_group_index) steps = g_group_index;
        if (target < g_cadence_target_ns + steps * period) target = g_cadence_target_ns + steps * period;
    } else if (game) {
        target = cadence_target(now, target, period);
    }
    if (game && g_group_frames > 1 && ++g_group_index >= g_group_frames) { g_group_index = 0; g_group_frames = 1; }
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
    if (g_pending_cb > 0) g_pending_cb--;
    if (ctx->layer >= 0 && ctx->layer < SC_LAYER_COUNT && g_layers[ctx->layer].pending_callbacks > 0)
        g_layers[ctx->layer].pending_callbacks--;
    pthread_mutex_unlock(&g_lock);
    if (ctx->prev_token) {
        int fd = (stats && ctx->sc) ? api.prevReleaseFence(stats, ctx->sc) : -1;
        ahb_swapchain_layer_released(ctx->prev_token, fd);
    }
    if (ctx->retire && ctx->sc) api.release(ctx->sc);
    free(ctx);
}

static int add_complete_on(ASurfaceTransaction *tx, struct layer *l, ASurfaceControl *sc,
                           int prev_slot, void *prev_token, int retire) {
    struct complete_ctx *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) return -1;
    ctx->sc = sc; ctx->layer = (int)(l - g_layers); ctx->prev_slot = prev_slot;
    if (prev_slot >= 0 && prev_slot < POOL_MAX) {
        pthread_mutex_lock(&g_lock);
        ctx->prev_generation = l->slots[prev_slot].generation;
        pthread_mutex_unlock(&g_lock);
    }
    ctx->prev_token = prev_token; ctx->retire = retire;
    pthread_mutex_lock(&g_lock);
    g_pending_cb++;
    l->pending_callbacks++;
    pthread_mutex_unlock(&g_lock);
    api.setOnComplete(tx, ctx, on_complete);
    return 0;
}

static int add_complete(ASurfaceTransaction *tx, struct layer *l, int prev_slot, void *prev_token, int retire) {
    return add_complete_on(tx, l, l->sc, prev_slot, prev_token, retire);
}

static AHardwareBuffer *g_blank2;

static AHardwareBuffer *make_blank(AHardwareBuffer **out) {
    if (*out) return *out;
    AHardwareBuffer *b = NULL;
    AHardwareBuffer_Desc d = {
        .width = 16, .height = 16, .layers = 1, .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                 AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY};
    if (AHardwareBuffer_allocate(&d, &b) != 0 || !b) return NULL;
    void *p = NULL;
    int locked = AHardwareBuffer_lock(b, AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY, -1, NULL, &p);
    if (locked != 0 || !p) {
        if (locked == 0) AHardwareBuffer_unlock(b, NULL);
        AHardwareBuffer_release(b);
        return NULL;
    }
    AHardwareBuffer_Desc got; AHardwareBuffer_describe(b, &got);
    memset(p, 0, (size_t)got.stride * 4 * got.height);
    if (AHardwareBuffer_unlock(b, NULL) != 0) {
        AHardwareBuffer_release(b);
        return NULL;
    }
    *out = b;
    return b;
}

static AHardwareBuffer *blank_buffer(void) { return make_blank(&g_blank); }

#define PACER_QUEUE 8
#define PACER_FILL_NS 100000000LL

struct pacer_item {
    ASurfaceTransaction *tx;
    int64_t slot_ns;
};

static pthread_mutex_t g_pacer_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_pacer_cond;
static pthread_once_t g_pacer_once = PTHREAD_ONCE_INIT;
static int g_pacer_ok;
static atomic_int g_pacer_running;
static struct pacer_item g_pacer_q[PACER_QUEUE];
static int g_pacer_head, g_pacer_n;
static int64_t g_pacer_fill_until_ns;
static int g_filler_flip;
static ASurfaceControl *g_filler_sc;
static ANativeWindow *g_filler_win;
static atomic_uint g_pacer_fillers, g_pacer_overdue, g_pacer_woke_late, g_pacer_skipped;
static int64_t g_pacer_last_slot_ns;
static _Atomic int64_t g_pacer_lead_ns;

static void pacer_apply_head_locked(void) {
    struct pacer_item *it = &g_pacer_q[g_pacer_head];
    api.txApply(it->tx);
    api.txDelete(it->tx);
    it->tx = NULL;
    g_pacer_head = (g_pacer_head + 1) % PACER_QUEUE;
    g_pacer_n--;
}

static void pacer_flush_locked(void) {
    while (g_pacer_n) pacer_apply_head_locked();
}

static void filler_retire_locked(void) {
    if (!g_filler_sc) return;
    ASurfaceTransaction *tx = api.txCreate();
    if (tx) {
        api.reparent(tx, g_filler_sc, NULL);
        api.txApply(tx);
        api.txDelete(tx);
    }
    api.release(g_filler_sc);
    g_filler_sc = NULL;
    g_filler_win = NULL;
}

static void filler_ensure_locked(void) {
    ANativeWindow *win = vkp_window();
    if (g_filler_sc && g_filler_win == win) return;
    filler_retire_locked();
    if (!win || !blank_buffer() || !make_blank(&g_blank2)) return;
    ASurfaceControl *sc = api.createFromWindow(win, "droiddeck_wayland_pacer");
    if (!sc) return;
    ASurfaceTransaction *tx = api.txCreate();
    if (!tx) {
        api.release(sc);
        return;
    }
    const ARect r = {0, 0, 16, 16};
    api.setBuffer(tx, sc, g_blank, -1);
    api.setBufferTransparency(tx, sc, ASC_TRANSPARENCY_TRANSLUCENT);
    api.setZOrder(tx, sc, 0);
    api.setGeometry(tx, sc, &r, &r, 0);
    api.setVisibility(tx, sc, ASC_VISIBILITY_SHOW);
    api.txApply(tx);
    api.txDelete(tx);
    g_filler_sc = sc;
    g_filler_win = win;
    g_filler_flip = 0;
}

/* SurfaceFlinger shows a frame one refresh early when nothing was presented on the refresh before
 * it, and whether it manages that is a race: swapping the buffer of a transparent 16x16 layer under
 * the game keeps every refresh presented while a held frame is pending, so each frame lands on its
 * own refresh. */
static void filler_locked(void) {
    if (!g_filler_sc || !g_blank || !g_blank2) return;
    ASurfaceTransaction *tx = api.txCreate();
    if (!tx) return;
    api.setBuffer(tx, g_filler_sc, g_filler_flip ? g_blank : g_blank2, -1);
    api.txApply(tx);
    api.txDelete(tx);
    g_filler_flip ^= 1;
    atomic_fetch_add(&g_pacer_fillers, 1u);
}

static void *pacer_main(void *arg) {
    (void)arg;
    setpriority(PRIO_PROCESS, 0, -8);
    pthread_mutex_lock(&g_pacer_lock);
    for (;;) {
        const int64_t now = now_ns();
        int64_t grid = 0, lead = 0, period = 0;
        if (!present_cadence_timeline(now, &grid, &lead, &period)) {
            pacer_flush_locked();
            g_pacer_fill_until_ns = 0;
            pthread_cond_wait(&g_pacer_cond, &g_pacer_lock);
            continue;
        }
        atomic_store(&g_pacer_lead_ns, lead);
        const int64_t slot = present_cadence_vsync_at_or_after(now + lead + PRESENT_CADENCE_APPLY_NS, grid, period);
        while (g_pacer_n && present_cadence_slot_order(g_pacer_q[g_pacer_head].slot_ns, slot, period) < 0) {
            pacer_apply_head_locked();
            atomic_fetch_add(&g_pacer_overdue, 1u);
        }
        if (!g_pacer_n && now >= g_pacer_fill_until_ns) {
            pthread_cond_wait(&g_pacer_cond, &g_pacer_lock);
            continue;
        }
        const int64_t at = slot - lead - PRESENT_CADENCE_APPLY_NS;
        const struct timespec ts = {(time_t)(at / 1000000000LL), (long)(at % 1000000000LL)};
        if (pthread_cond_timedwait(&g_pacer_cond, &g_pacer_lock, &ts) != ETIMEDOUT && now_ns() < at) continue;
        int64_t grid_now = 0, lead_now = 0, period_now = 0;
        if (!present_cadence_timeline(now_ns(), &grid_now, &lead_now, &period_now) ||
            !present_cadence_slot_unchanged(slot, lead, period, grid_now, lead_now, period_now))
            continue;
        if (now_ns() > at + PRESENT_CADENCE_APPLY_NS) atomic_fetch_add(&g_pacer_woke_late, 1u);
        if (g_pacer_last_slot_ns && present_cadence_slot_order(g_pacer_last_slot_ns + period, slot, period) < 0 &&
            slot - g_pacer_last_slot_ns < PACER_FILL_NS)
            atomic_fetch_add(&g_pacer_skipped, (unsigned)((slot - g_pacer_last_slot_ns + period / 2) / period - 1));
        g_pacer_last_slot_ns = slot;
        if (g_pacer_n && present_cadence_slot_order(g_pacer_q[g_pacer_head].slot_ns, slot, period) <= 0) {
            while (g_pacer_n && present_cadence_slot_order(g_pacer_q[g_pacer_head].slot_ns, slot, period) <= 0)
                pacer_apply_head_locked();
        } else if (now_ns() < g_pacer_fill_until_ns) {
            filler_locked();
        }
    }
    return NULL;
}

static void pacer_init(void) {
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&g_pacer_cond, &attr);
    pthread_condattr_destroy(&attr);
    pthread_attr_t ta;
    pthread_attr_init(&ta);
    pthread_attr_setdetachstate(&ta, PTHREAD_CREATE_DETACHED);
    pthread_t thread;
    g_pacer_ok = pthread_create(&thread, &ta, pacer_main, NULL) == 0;
    pthread_attr_destroy(&ta);
    atomic_store(&g_pacer_running, g_pacer_ok);
    if (g_pacer_ok) pthread_setname_np(thread, "dd-present");
    else droiddeck_log("layer", "presenter thread could not start: game frames are applied as soon as they are ready");
}

/* The presenter sleeps until the deadline it planned for; a refresh that moved wakes it to plan
 * again. Runs on the screen tick's thread. */
static void pacer_timeline_published(int64_t grid_ns, int64_t lead_ns, int64_t period_ns) {
    static int64_t last_grid, last_lead, last_period;
    if (period_ns <= 0) return;
    const int64_t on_last_grid =
        last_period ? present_cadence_vsync_at_or_after(grid_ns - period_ns / 2, last_grid, period_ns) : 0;
    const int moved = !last_period || llabs(period_ns - last_period) > last_period / 16 ||
                      llabs(lead_ns - last_lead) > PRESENT_CADENCE_APPLY_NS / 2 ||
                      llabs(grid_ns - on_last_grid) > PRESENT_CADENCE_APPLY_NS / 2;
    last_grid = grid_ns;
    last_lead = lead_ns;
    last_period = period_ns;
    if (!moved || !atomic_load(&g_pacer_running)) return;
    pthread_mutex_lock(&g_pacer_lock);
    pthread_cond_signal(&g_pacer_cond);
    pthread_mutex_unlock(&g_pacer_lock);
}

static void pacer_lock(void) {
    pthread_mutex_lock(&g_pacer_lock);
}

/* Takes the transaction. slot_ns 0 applies it now, or with the frame queued last if one is held.
 * Returns 1 when the transaction is held for its own refresh. */
static int pacer_submit(ASurfaceTransaction *tx, int64_t slot_ns) {
    if (slot_ns) pthread_once(&g_pacer_once, pacer_init);
    pacer_lock();
    if (slot_ns) {
        filler_ensure_locked();
        if (!g_filler_sc) {
            static int said;
            if (!said) {
                said = 1;
                droiddeck_log("layer", "presenter: the filler layer could not be created, so game frames are shown as "
                                       "soon as they are ready instead of being held to their refresh");
            }
            slot_ns = 0;
        }
    }
    if (!g_pacer_ok || (!slot_ns && !g_pacer_n)) {
        api.txApply(tx);
        api.txDelete(tx);
        pthread_mutex_unlock(&g_pacer_lock);
        return 0;
    }
    const int held = slot_ns != 0;
    if (!slot_ns) slot_ns = g_pacer_q[(g_pacer_head + g_pacer_n - 1) % PACER_QUEUE].slot_ns;
    if (g_pacer_n == PACER_QUEUE) {
        pacer_apply_head_locked();
        atomic_fetch_add(&g_pacer_overdue, 1u);
    }
    struct pacer_item *it = &g_pacer_q[(g_pacer_head + g_pacer_n) % PACER_QUEUE];
    it->tx = tx;
    it->slot_ns = slot_ns;
    g_pacer_n++;
    if (slot_ns + PACER_FILL_NS > g_pacer_fill_until_ns) g_pacer_fill_until_ns = slot_ns + PACER_FILL_NS;
    pthread_cond_signal(&g_pacer_cond);
    pthread_mutex_unlock(&g_pacer_lock);
    return held;
}

static void apply_now(ASurfaceTransaction *tx) {
    pacer_lock();
    pacer_flush_locked();
    api.txApply(tx);
    pthread_mutex_unlock(&g_pacer_lock);
}

/* Takes the transaction. A change to the game layer applies after any held frames; any other
 * layer's waits behind them. */
static void apply_layer_change(struct layer *l, ASurfaceTransaction *tx) {
    if (l == &g_layers[SC_LAYER_GAME]) {
        apply_now(tx);
        api.txDelete(tx);
    } else {
        pacer_submit(tx, 0);
    }
}

static void pacer_flush(void) {
    pacer_lock();
    pacer_flush_locked();
    pthread_mutex_unlock(&g_pacer_lock);
}

static int base_black_locked(int width, int height);

int sc_layer_base_black(int width, int height) {
    if (width <= 0 || height <= 0 || load_api() != 0 || !vkp_window()) return -1;
    pacer_lock();
    const int r = base_black_locked(width, height);
    pthread_mutex_unlock(&g_pacer_lock);
    return r;
}

static int base_black_locked(int width, int height) {
    if (g_base_sc && g_base_shown && width == g_base_w && height == g_base_h) return 0;
    AHardwareBuffer *black = blank_buffer();
    if (!black) return -1;
    if (!g_base_sc) g_base_sc = api.createFromWindow(vkp_window(), "droiddeck_wayland_black");
    if (!g_base_sc) return -1;
    ASurfaceTransaction *tx = api.txCreate();
    if (!tx) return -1;
    ARect src = {0, 0, 16, 16}, dst = {0, 0, width, height};
    api.setBuffer(tx, g_base_sc, black, -1);
    api.setBufferTransparency(tx, g_base_sc, ASC_TRANSPARENCY_OPAQUE);
    api.setZOrder(tx, g_base_sc, 0);
    api.setGeometry(tx, g_base_sc, &src, &dst, 0);
    api.setVisibility(tx, g_base_sc, ASC_VISIBILITY_SHOW);
    api.txApply(tx); api.txDelete(tx);
    g_base_w = width; g_base_h = height; g_base_shown = 1;
    return 0;
}

static void base_hide(int retire) {
    pacer_lock();
    if (!g_base_sc) {
        pthread_mutex_unlock(&g_pacer_lock);
        return;
    }
    ASurfaceTransaction *tx = api.txCreate();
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
    pthread_mutex_unlock(&g_pacer_lock);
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

/* queued keeps the retirement behind held game frames; otherwise they are applied first. */
static void retire_sc_on(struct layer *l, int queued) {
    if (!l->sc) return;
    ASurfaceTransaction *tx = api.txCreate();
    if (tx) {
        retire_ops(tx, l->sc);
        if (add_complete(tx, l, l->cur_slot, l->cur_token, 1) != 0) {
            api.txDelete(tx);
            droiddeck_log("layer", "%s: retirement deferred because its release callback could not be allocated", l->name);
            return;
        }
        if (queued) {
            pacer_submit(tx, 0);
        } else {
            apply_now(tx);
            api.txDelete(tx);
        }
    } else {
        droiddeck_log("layer", "%s: retirement deferred because a transaction could not be allocated", l->name);
        return;
    }
    droiddeck_log("layer", "%s: SurfaceControl retired (window %p)", l->name, (void *)l->win);
    l->sc = NULL; l->win = NULL;
    l->shown = 0; l->cur_slot = -1; l->cur_token = NULL; l->geo_valid = 0;
    l->fps_applied = -1.0f;
    l->recreate_pending = 0;
    l->ds_applied = -1; l->md_applied = 0; l->hr_applied = -1.0f;
}

static void retire_sc(struct layer *l) { retire_sc_on(l, 0); }

static void drain_and_free_pools(void) {
    pacer_flush();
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
        for (int j = 0; j < POOL_MAX; j++) {
            struct slot *s = &l->slots[j];
            if (s->release_fd >= 0) { struct pollfd p = {.fd = s->release_fd, .events = POLLIN}; poll(&p, 1, 100); close(s->release_fd); }
            if (s->img) vkp_image_destroy(s->img);
            if (s->ahb) AHardwareBuffer_release(s->ahb);
            memset(s, 0, sizeof(*s));
            s->release_fd = -1;
        }
        l->first_logged = 0;
        l->logged_w = l->logged_h = 0;
        pthread_mutex_unlock(&g_lock);
    }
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
    int r;
    do { r = poll(&p, 1, timeout_ms); } while (r < 0 && errno == EINTR);
    return r;
}

static int fence_signalled(int fd) {
    return fence_wait(fd, 0) > 0;
}

static void slot_keep_fence(struct slot *s, int fd) {
    pthread_mutex_lock(&g_lock);
    if (s->release_fd < 0) s->release_fd = fd; else close(fd);
    pthread_mutex_unlock(&g_lock);
}

static int take_free_slot(struct layer *l, int w, int h, uint32_t fmt, int *wait_fd) {
    int idx = -1, pending = -1, fd = -1;
    *wait_fd = -1;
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
    if (s->ahb && (s->w != w || s->h != h || s->fmt != fmt)) {
        if (fd >= 0) { close(fd); fd = -1; }
        vkp_image_destroy(s->img); AHardwareBuffer_release(s->ahb);
        const uint64_t generation = s->generation;
        memset(s, 0, sizeof(*s)); s->release_fd = -1; s->generation = generation;
    }
    if (fd >= 0 && !vkp_can_wait_sync_fd()) {
        if (fence_wait(fd, 100) == 0) { slot_keep_fence(s, fd); return -1; }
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
            apply_layer_change(l, tx);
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

static void apply_geometry(ASurfaceTransaction *tx, struct layer *l, const int r[8]) {
    ARect srcR = {r[0], r[1], r[2], r[3]}, dstR = {r[4], r[5], r[6], r[7]};
    if (l == &g_layers[SC_LAYER_GAME]) { g_game_src = srcR; g_game_dst = dstR; g_game_geo_known = 1; }
    if (!l->geo_valid || memcmp(&srcR, &l->geo_src, sizeof(srcR)) || memcmp(&dstR, &l->geo_dst, sizeof(dstR))) {
        api.setGeometry(tx, l->sc, &srcR, &dstR, 0  );
        l->geo_src = srcR; l->geo_dst = dstR; l->geo_valid = 1;
        char cov[96] = "";
        if (l->ds_applied > 0) coverage_text(l, cov, sizeof(cov));
        droiddeck_log("layer", "%s geometry: buffer %d,%d-%d,%d -> screen %d,%d-%d,%d%s%s%s", l->name,
                   r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7], cov[0] ? " (HDR layer " : "", cov, cov[0] ? ")" : "");
    }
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
    l->fps_applied = -1.0f;
    l->ds_applied = ds_applied; l->md_applied = md_applied; l->hr_applied = hr_applied;
    if (fresh) api.release(fresh);
}

static atomic_int g_cadence_on;
static struct present_cadence g_cadence;
static struct present_cadence_stats g_cadence_stats;
static const void *g_cadence_frame;

static void cadence_forget(void);

void sc_layer_set_present_cadence(int on) {
    atomic_store(&g_cadence_on, on ? 1 : 0);
    if (on) return;
    cadence_forget();
    pacer_lock();
    pacer_flush_locked();
    g_pacer_fill_until_ns = 0;
    pthread_mutex_unlock(&g_pacer_lock);
}

void sc_layer_cadence_take(struct present_cadence_stats *out) {
    *out = g_cadence_stats;
    memset(&g_cadence_stats, 0, sizeof(g_cadence_stats));
    out->fillers = atomic_exchange(&g_pacer_fillers, 0u);
    out->overdue = atomic_exchange(&g_pacer_overdue, 0u);
    out->woke_late = atomic_exchange(&g_pacer_woke_late, 0u);
    out->skipped = atomic_exchange(&g_pacer_skipped, 0u);
    out->lead_ns = atomic_load(&g_pacer_lead_ns);
}

static int64_t fence_signal_ns(int fd) {
    struct sync_file_info info;
    memset(&info, 0, sizeof(info));
    if (ioctl(fd, SYNC_IOC_FILE_INFO, &info) != 0 || info.status != 1 || info.num_fences == 0) return 0;
    struct sync_fence_info *fi = calloc(info.num_fences, sizeof(*fi));
    if (!fi) return 0;
    info.sync_fence_info = (uint64_t)(uintptr_t)fi;
    int64_t t = 0;
    if (ioctl(fd, SYNC_IOC_FILE_INFO, &info) == 0 && info.status == 1)
        for (uint32_t i = 0; i < info.num_fences; i++)
            if ((int64_t)fi[i].timestamp_ns > t) t = (int64_t)fi[i].timestamp_ns;
    free(fi);
    return t;
}

static int g_ready_fd = -1;
static int64_t g_ready_ref_ns;

/* A zero-copy frame is committed before the client's GPU work on it is done, and SurfaceFlinger
 * only takes it once its fence has signalled. The planner learns that wait from the fence's signal
 * time, read when a later frame arrives; while the fence is pending, later frames are not sampled. */
static void zero_copy_ready(int64_t ref_ns, int fd) {
    if (g_ready_fd >= 0) {
        const int64_t done = fence_signal_ns(g_ready_fd);
        if (!done && now_ns() - g_ready_ref_ns < PRESENT_CADENCE_MAX_AHEAD_NS) {
            if (fd >= 0) close(fd);
            return;
        }
        if (done && done - g_ready_ref_ns < PRESENT_CADENCE_MAX_AHEAD_NS)
            present_cadence_note_wait(&g_cadence, done - g_ready_ref_ns);
        close(g_ready_fd);
    }
    g_ready_fd = ref_ns ? fd : -1;
    g_ready_ref_ns = ref_ns;
    if (!ref_ns && fd >= 0) close(fd);
}

static void cadence_forget(void) {
    present_cadence_reset(&g_cadence);
    g_cadence_frame = NULL;
    if (g_ready_fd >= 0) close(g_ready_fd);
    g_ready_fd = -1;
    g_ready_ref_ns = 0;
}

/* planned is set when the planner placed a new frame, so a frame it leaves unpaced ends any hold. */
static int64_t pacing_target(int64_t arrival_ns, const void *frame, int *planned) {
    *planned = 0;
    if (!atomic_load(&g_cadence_on)) {
        cadence_forget();
        return 0;
    }
    if (frame && frame == g_cadence_frame) {
        g_cadence.target_ns = 0;
        return 0;
    }
    g_cadence_frame = frame;
    int64_t grid = 0, lead = 0, period = 0;
    if (!present_cadence_timeline(arrival_ns, &grid, &lead, &period)) grid = lead = period = 0;
    *planned = 1;
    return present_cadence_plan(&g_cadence, arrival_ns, grid, period, lead);
}

static void pacing_submit(ASurfaceTransaction *tx, int64_t arrival_ns, int64_t target, int planned) {
    if (planned && !target) pacer_flush();
    if (!pacer_submit(tx, target)) {
        if (planned) g_cadence_stats.unpaced++;
        return;
    }
    const int64_t latency = target - arrival_ns;
    g_cadence_stats.paced++;
    g_cadence_stats.interval = g_cadence.interval;
    g_cadence_stats.latency_ns += latency;
    if (latency > g_cadence_stats.latency_max_ns) g_cadence_stats.latency_max_ns = latency;
}

static int present_slot(struct layer *l, int idx, const int r[8], const struct droiddeck_color *color,
                        int translucent, int64_t arrival_ns, const void *frame) {
    struct slot *s = &l->slots[idx];
    ASurfaceTransaction *tx = api.txCreate();
    if (!tx) return -1;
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
    if (add_complete_on(tx, l, old ? old : l->sc, l->cur_slot, l->cur_token, old ? 1 : 0) != 0) {
        api.txDelete(tx);
        rollback_swap_sc(l, old, was_shown, ds_applied, md_applied, hr_applied);
        droiddeck_log("layer", "%s: frame transition skipped because its release callback could not be allocated", l->name);
        return -1;
    }
    apply_geometry(tx, l, r);
    apply_frame_rate(tx, l);
    apply_colour(tx, l, color);
    const int paced = arrival_ns > 0 && l == &g_layers[SC_LAYER_GAME];
    int planned = 0;
    const int64_t target = paced ? pacing_target(arrival_ns, frame, &planned) : 0;
    pthread_mutex_lock(&g_lock);
    s->busy = 1;
    pthread_mutex_unlock(&g_lock);
    if (!atomic_load(&g_cadence_on)) apply_present_time(tx, l == &g_layers[SC_LAYER_GAME]);
    if (paced && present_cadence_applied(&g_cadence, now_ns())) g_cadence_stats.late++;
    pacing_submit(tx, arrival_ns, target, planned);
    l->cur_slot = idx;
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
    const int64_t arrival = now_ns();
    int r[8];
    if (!ahb || !token || ensure_sc(l) != 0) goto unavailable;
    int g = layer_geometry(w, h, scene_w, scene_h, draw, r);
    if (g < 0) goto unavailable;
    if (g == 0) { if (acquire_fd >= 0) close(acquire_fd); sc_layer_hide(); return 1; }
    if (token == l->cur_token && l->shown && !l->recreate_pending) {
        if (acquire_fd >= 0) close(acquire_fd);
        ASurfaceTransaction *tx = api.txCreate();
        if (tx) {
            apply_geometry(tx, l, r); apply_frame_rate(tx, l); apply_colour(tx, l, color);
            pacer_submit(tx, 0);
        }
        vkp_signal_first_frame();
        return 0;
    }
    ASurfaceTransaction *tx = api.txCreate();
    if (!tx) goto unavailable;
    const int was_shown = l->shown;
    const int32_t ds_applied = l->ds_applied;
    const uint32_t md_applied = l->md_applied;
    const float hr_applied = l->hr_applied;
    const int ready_fd = atomic_load(&g_cadence_on) && acquire_fd >= 0 ? dup(acquire_fd) : -1;
    ASurfaceControl *old = swap_sc_begin(l);
    if (old) api.setZOrder(tx, l->sc, l->z);
    api.setBuffer(tx, l->sc, ahb, acquire_fd);
    if (api.setEnableBackPressure) api.setEnableBackPressure(tx, l->sc, true);
    api.setBufferTransparency(tx, l->sc, ASC_TRANSPARENCY_OPAQUE);
    if (!l->shown) api.setVisibility(tx, l->sc, ASC_VISIBILITY_SHOW);
    if (old) retire_ops(tx, old);
    if (add_complete_on(tx, l, old ? old : l->sc, l->cur_slot,
                        l->cur_token == token ? NULL : l->cur_token, old ? 1 : 0) != 0) {
        api.txDelete(tx);
        rollback_swap_sc(l, old, was_shown, ds_applied, md_applied, hr_applied);
        if (ready_fd >= 0) close(ready_fd);
        droiddeck_log("layer", "zero-copy: frame transition skipped because its release callback could not be allocated");
        return -1;
    }
    apply_geometry(tx, l, r);
    apply_frame_rate(tx, l);
    apply_colour(tx, l, color);
    int planned = 0;
    const int64_t target = pacing_target(arrival, token, &planned);
    if (!atomic_load(&g_cadence_on)) apply_present_time(tx, 1);
    zero_copy_ready(g_cadence.planned_ref_ns, ready_fd);
    if (present_cadence_applied(&g_cadence, now_ns())) g_cadence_stats.late++;
    pacing_submit(tx, arrival, target, planned);
    l->cur_slot = -1;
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
                     const struct droiddeck_color *color) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    const int64_t arrival = now_ns();
    if (!src || ensure_sc(l) != 0) return -1;
    int sw = vkp_image_width(src), sh = vkp_image_height(src);
    int r[8];
    int g = layer_geometry(sw, sh, scene_w, scene_h, draw, r);
    if (g < 0) return -1;
    if (g == 0) { sc_layer_hide(); return 0; }

    int wait_fd;
    int idx = take_free_slot(l, sw, sh, AHB_RGBA8, &wait_fd);
    if (idx < 0) { log_drop(l); return g_alloc_failed ? -1 : 0; }
    if (vkp_blit_image(src, l->slots[idx].img, wait_fd) != 0) return -1;
    if (present_slot(l, idx, r, color, 0, arrival, src) != 0) return -1;
    if (color && color->dataspace) droiddeck_color_frame_shown(color, DROIDDECK_HDR_LAYER_COPY, AHB_RGBA8);
    if (!l->first_logged) {
        l->first_logged = 1;
        droiddeck_log("layer", "presenting %dx%d game frames on their own SurfaceControl layer (%s pool, %d buffers); "
                   "HUD and pointer stay Android views above it", sw, sh,
                   pool_kind(l->pool_modifier), l->pool_n);
    }
    vkp_signal_first_frame();
    return 0;
}

int sc_layer_present_pass(const struct vkp_draw *draws, int n, int scene_w, int scene_h) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    const int64_t arrival = now_ns();
    int rw = 0, rh = 0, r[8];
    if (!draws || n <= 0 || ensure_sc(l) != 0) return -1;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    if (vkp_pass_begin(scene_w, scene_h, draws, n, &rw, &rh) != 0) return -1;
    if (!vkp_map_rect(rw, rh, (const int[4]){0, 0, scene_w, scene_h}, r)) { vkp_pass_abort(); sc_layer_hide(); return 0; }
    int wait_fd;
    int idx = take_free_slot(l, rw, rh, AHB_RGBA8, &wait_fd);
    if (idx < 0) { vkp_pass_abort(); log_drop(l); return g_alloc_failed ? -1 : 0; }
    if (vkp_pass_copy_to(l->slots[idx].img, wait_fd) != 0) return -1;
    if (present_slot(l, idx, r, NULL, 0, arrival, draws[0].img) != 0) return -1;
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

int sc_layer_present_generated(const struct vkp_draw *draws, int n_draws, const struct vkp_hdr_frame *hf,
                               int scene_w, int scene_h, int composed, const struct droiddeck_color *color) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    int rw = 0, rh = 0, r[8], idx[VKP_FG_MAX_GENERATIONS + 1], m = 0, first_fd = -1, have_fd = 0;
    struct vkp_image *dst[VKP_FG_MAX_GENERATIONS], *real = NULL;
    g_group_index = 0;
    g_group_frames = 1;
    if (!draws || n_draws <= 0 || ensure_sc(l) != 0) return -1;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    const int deep = hf && !hf->tonemap;
    if (hf) composed = 1;
    if (hf && hf->tonemap) color = NULL;
    int n = vkp_pass_begin_generate(scene_w, scene_h, draws, n_draws, hf, &rw, &rh);
    if (n < 0) return -1;
    const int mapped = vkp_map_rect(rw, rh, (const int[4]){0, 0, scene_w, scene_h}, r);
    if (!mapped) n = 0;
    if (composed) {
        if (!mapped) { vkp_pass_abort(); sc_layer_hide(); return 0; }
        idx[VKP_FG_MAX_GENERATIONS] = deep ? take_hdr_slot(l, rw, rh, &first_fd)
                                           : take_free_slot(l, rw, rh, AHB_RGBA8, &first_fd);
        if (idx[VKP_FG_MAX_GENERATIONS] < 0) { vkp_pass_abort(); log_drop(l); return g_alloc_failed ? -1 : 0; }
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
            if (fence_wait(fd, 100) == 0) { slot_keep_fence(&l->slots[idx[m]], fd); log_drop(l); break; }
            close(fd);
        }
        pthread_mutex_lock(&g_lock);
        l->slots[idx[m]].busy = 1;
        pthread_mutex_unlock(&g_lock);
        dst[m] = l->slots[idx[m]].img;
        if (!have_fd) { first_fd = fd; have_fd = 1; }
    }
    if (vkp_pass_copy_generated(dst, m, real, first_fd) != 0) {
        slots_idle(l, idx, 0, m);
        if (real) slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        return -1;
    }
    g_group_frames = m + 1;
    for (int k = 0; k < m; k++) {
        if (present_slot(l, idx[k], r, color, 0, 0, NULL) == 0) continue;
        slots_idle(l, idx, k, m);
        if (real) slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
        g_group_index = 0;
        g_group_frames = 1;
        return -1;
    }
    vkp_framegen_presented(m);
    if (real) {
        if (present_slot(l, idx[VKP_FG_MAX_GENERATIONS], r, color, 0, 0, NULL) != 0) {
            slots_idle(l, idx, VKP_FG_MAX_GENERATIONS, VKP_FG_MAX_GENERATIONS + 1);
            g_group_index = 0;
            g_group_frames = 1;
            return -1;
        }
        l->first_logged = 1;
        vkp_signal_first_frame();
    }
    if (hf && hf->color && hf->color->dataspace)
        droiddeck_color_frame_shown(hf->color, deep ? DROIDDECK_HDR_COMPOSED : DROIDDECK_HDR_TONEMAPPED,
                                    deep ? g_hdr_pool_fmt : AHB_RGBA8);
    return m;
}

int sc_layer_present_hdr_scene(const struct vkp_draw *draws, int n, const struct vkp_hdr_frame *hf,
                               int scene_w, int scene_h, const struct droiddeck_color *color, const void *frame) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    const int64_t arrival = now_ns();
    int rw = 0, rh = 0, r[8];
    if (!draws || n <= 0 || !hf || ensure_sc(l) != 0) return -1;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    if (vkp_pass_begin_hdr(scene_w, scene_h, draws, n, hf, &rw, &rh) != 0) return -1;
    if (!vkp_map_rect(rw, rh, (const int[4]){0, 0, scene_w, scene_h}, r)) { vkp_pass_abort(); sc_layer_hide(); return 0; }
    const int tm = hf->tonemap;
    int wait_fd;
    int idx = tm ? take_free_slot(l, rw, rh, AHB_RGBA8, &wait_fd) : take_hdr_slot(l, rw, rh, &wait_fd);
    if (idx < 0) { vkp_pass_abort(); log_drop(l); return g_alloc_failed ? -1 : 0; }
    if (vkp_pass_copy_to(l->slots[idx].img, wait_fd) != 0) return -1;
    if (present_slot(l, idx, r, tm ? NULL : color, 0, arrival, frame) != 0) return -1;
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

int sc_layer_present_overlay(struct vkp_image *src, const int geo[8], int translucent) {
    struct layer *l = layer_of(SC_LAYER_OVERLAY);
    if (!src || !geo) return -1;
    if (!sc_layer_overlay_affordable()) return -1;
    if (ensure_sc(l) != 0) return -1;
    int sw = vkp_image_width(src), sh = vkp_image_height(src);
    if (sw <= 0 || sh <= 0) return -1;
    int wait_fd;
    int idx = take_free_slot(l, sw, sh, AHB_RGBA8, &wait_fd);
    if (idx < 0) { log_drop(l); return g_alloc_failed ? -1 : 0; }
    if (vkp_blit_image(src, l->slots[idx].img, wait_fd) != 0) return -1;
    if (present_slot(l, idx, geo, NULL, translucent, 0, NULL) != 0) return -1;
    if (!l->first_logged) {
        l->first_logged = 1;
        log_layer_count();
    }
    return 0;
}

static int hide_layer(struct layer *l) {
    if (!l->sc || !l->shown || api.state != 1) return 0;
    ASurfaceTransaction *tx = api.txCreate();
    if (!tx) return -1;
    api.setVisibility(tx, l->sc, ASC_VISIBILITY_HIDE);
    if (add_complete(tx, l, l->cur_slot, l->cur_token, 0) != 0) {
        /*
         * Keep the current buffer attached when its release callback cannot
         * be allocated. The hide can still apply without releasing the slot.
         */
        apply_layer_change(l, tx);
        l->shown = 0;
        droiddeck_log("layer", "%s: hidden; buffer release deferred because its callback could not be allocated", l->name);
        return 0;
    }
    replace_with_blank(tx, l);
    apply_layer_change(l, tx);
    l->shown = 0; l->cur_slot = -1; l->cur_token = NULL;
    return 0;
}

void sc_layer_hide(void) {
    layers_init();
    int said = g_layers[SC_LAYER_GAME].shown || g_layers[SC_LAYER_OVERLAY].sc;
    if (g_layers[SC_LAYER_OVERLAY].sc) sc_layer_hide_overlay();
    if (g_layers[SC_LAYER_GAME].shown) hide_layer(&g_layers[SC_LAYER_GAME]);
    if (said && !g_layers[SC_LAYER_GAME].shown && !g_layers[SC_LAYER_OVERLAY].shown)
        droiddeck_log("layer", "layers hidden (scene is not a single fullscreen window)");
}

void sc_layer_hide_overlay(void) {
    layers_init();
    struct layer *l = &g_layers[SC_LAYER_OVERLAY];
    if (!l->sc) return;
    if (l->shown && hide_layer(l) != 0) return;
    retire_sc_on(l, 1);
    if (!l->sc) {
        droiddeck_log("layer", "%s: gone (nothing is above the game any more)", l->name);
        if (g_layers[SC_LAYER_GAME].sc) g_layers[SC_LAYER_GAME].recreate_pending = 1;
    }
}

void sc_layer_window_gone(void) {
    base_hide(1);
    cadence_forget();
    pacer_lock();
    pacer_flush_locked();
    filler_retire_locked();
    pthread_mutex_unlock(&g_pacer_lock);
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
