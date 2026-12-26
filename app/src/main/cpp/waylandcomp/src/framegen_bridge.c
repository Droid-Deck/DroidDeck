#define _POSIX_C_SOURCE 200809L
#include "framegen_engine.h"
#include "framegen_bridge.h"
#include "framegen_hold.h"
#include "effects_chain.h"
#include "vk_loader.h"
#include "vk_present.h"
#include "sc_layer.h"
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <android/log.h>
#include <sys/system_properties.h>

void droiddeck_log(const char *tag, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
uint64_t droiddeck_game_frames(void);
uint32_t droiddeck_output_refresh_mhz(void);
#define FGLOG(...) droiddeck_log("framegen", __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, "DroidDeckWayland", __VA_ARGS__)

static _Atomic int   g_kind = VKP_FG_ENGINE_LSFG;
static _Atomic int   g_armed;
static _Atomic int   g_held, g_hold_restart;
static struct fg_hold g_hold;
/* Render thread. The engine last saw a frame from before a hold, so the next one only refills its history. */
static int g_history_stale, g_run_refilled;
static _Atomic int   g_mult = 2;
static _Atomic int   g_target;
static _Atomic int   g_model = 3;
static _Atomic int   g_lsfg_model = 3;
static _Atomic int   g_preset = 3;
static _Atomic int   g_cfg_dirty = 1;
static _Atomic int   g_lsfg_npu;
static _Atomic int   g_lsfg_npu_hud_hold;
/* Tier 2 (all of LSFG on the NPU) is on unless debug.droiddeck.lsfg.tier2 is 0 when frame generation
 * is turned on. Off, the Tier 2 check answers no before it builds or asks anything, and a change of the multiplier
 * (g_cfg_dirty) is left to Tier 1. */
static _Atomic int   g_t2_on, g_t2_said;
static _Atomic int   g_t2_rot;
static char *g_npu_dsp_dir, *g_npu_params_dir;
static char *g_npu_fg_dir, *g_npu_fg_path, *g_npu_fg_arch;
static int g_npu_fg_system;
static _Atomic int g_npu_fg_failed;
static unsigned g_lsfg_game, g_applied_lsfg_game;
static float g_flow = 0.8f, g_refresh_hz;
static _Atomic int   g_flow_gen;
static char *g_cache_path;
static _Atomic int   g_cache_gen;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static VkDevice g_dev;
static VkInstance g_inst;
static PFN_vkGetInstanceProcAddr g_gipa;
static VkPhysicalDevice g_pd;
static VkQueue g_queue;
static uint32_t g_qfam;
static _Atomic int g_dev_ready, g_dev_lost;
static int g_features_enabled;
static _Atomic int g_caps_lsfg_ok, g_caps_ddfg_ok, g_caps_zero_ok, g_caps_npu_ok;
static VkPhysicalDeviceMemoryProperties g_memprops;
static struct {
    PFN_vkCreateImage CreateImage;
    PFN_vkDestroyImage DestroyImage;
    PFN_vkCreateImageView CreateImageView;
    PFN_vkDestroyImageView DestroyImageView;
    PFN_vkGetImageMemoryRequirements GetImageMemoryRequirements;
    PFN_vkAllocateMemory AllocateMemory;
    PFN_vkFreeMemory FreeMemory;
    PFN_vkBindImageMemory BindImageMemory;
    PFN_vkCmdPipelineBarrier CmdPipelineBarrier;
} vk;


static int g_engine_kind = -1;
static int g_engine_cache_gen = -1;
static _Atomic int g_engine_flow_gen = -1;
static int g_engine_ok;
static _Atomic int g_failed_kind = -1;
static _Atomic int g_failed_cache_gen = -1;
static _Atomic int g_failed_flow_gen = -1;

struct ring_image { VkImage img; VkDeviceMemory mem; VkImageView view; int fresh; };
static struct ring_image g_ring[VKP_FG_MAX_GENERATIONS];
static uint32_t g_ring_n, g_ring_w, g_ring_h;
static VkFormat g_ring_fmt;

static uint64_t g_source_frames;
static uint32_t g_planned;
static uint32_t g_run_serial;
static int g_t2_active;
static VkImage g_direct_lent_img;
static int g_was_armed, g_generating_logged;
static uint32_t g_built_w, g_built_h;
static VkFormat g_built_fmt;
static int g_built_flow_gen = -1;
static VkFormat g_refused_fmt[4];
static int g_refused_n;
static int format_refused(VkFormat f) {
    for (int i = 0; i < g_refused_n; i++) if (g_refused_fmt[i] == f) return 1;
    return 0;
}


static _Atomic unsigned g_stat_generated;
static uint64_t g_total_generated;

#define FG_PROVEN_FRAMES 120
#define FG_HANG_STRIKES 2
static _Atomic int g_hang_strikes;
static int g_submitted_since_ready;
static uint64_t g_generated_at_ready;

// A driver that hangs on the engine's shaders loses the device on its first generated frame after every
// recovery, so the compositor would recover and hang again for as long as frame generation stays armed.
static int framegen_loss_strike(int submitted, uint64_t completed_since_ready) {
    if (!submitted || completed_since_ready >= FG_PROVEN_FRAMES) {
        atomic_store(&g_hang_strikes, 0);
        return 0;
    }
    if (atomic_fetch_add(&g_hang_strikes, 1) + 1 < FG_HANG_STRIKES) return 0;
    atomic_store(&g_hang_strikes, 0);
    return 1;
}
static float g_presented_rate, g_source_rate;
static uint32_t g_present_accum, g_source_accum;
static int64_t g_window_start_ns;

static int64_t now_ns(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

/* The pair the last run made, for the display probe and the pacer: when its real frame reached the
 * compositor, the game moment each generated frame shows, and the refresh the pacer timed each for. */
static _Atomic int g_pacer_on;
static int g_layer_path;
static int g_out_gens;
static int64_t g_out_planned[VKP_FG_MAX_GENERATIONS + 1];
static int64_t g_completion_issue;
static int g_paced_route = 1;
static int g_run_pending;

void vkp_framegen_set_pacer(int on) {
    if (atomic_exchange(&g_pacer_on, on ? 1 : 0) != (on ? 1 : 0)) {
        fge_pacer_reset();
        FGLOG("ZeroFG pacer %s", on ? "on: frame generation times its frames itself" : "off: the display layer times them");
    }
}

static int pacer_wanted(void) { return atomic_load(&g_pacer_on); }

int vkp_framegen_pacer_needs_pass(void) {
    return g_engine_kind == VKP_FG_ENGINE_ZEROFG && pacer_wanted();
}

void vkp_framegen_pacer_abort(void) {
    g_completion_issue = 0;
    fge_pacer_reset();
}

void vkp_framegen_output_planned(int k, int gens, int64_t *planned) {
    *planned = (k < 0 || k >= gens || k >= g_out_gens)
        ? g_out_planned[g_out_gens] : g_out_planned[k];
}

void vkp_framegen_completed(void) {
    if (!g_completion_issue) return;
    fge_pacer_completed(g_completion_issue, now_ns());
    g_completion_issue = 0;
}

static uint32_t take_history_refill(uint32_t n_gen) {
    g_run_refilled = g_history_stale;
    g_history_stale = 0;
    return g_run_refilled ? 0 : n_gen;
}

/* The frame that was to refill the history never reached the GPU. */
static void restore_history_refill(void) {
    if (g_run_refilled) g_history_stale = 1;
    g_run_refilled = 0;
}

void vkp_framegen_timing_submitted(void) { fge_timing_submitted(); }
void vkp_framegen_timing_completed(void) { g_run_pending = g_run_refilled = 0; fge_timing_completed(); }
void vkp_framegen_timing_aborted(void) { restore_history_refill(); g_run_pending = 0; fge_timing_aborted(); }

void vkp_framegen_real_shown(int64_t planned_ns, int64_t shown_ns) { fge_pacer_shown(planned_ns, shown_ns); }


void vkp_framegen_set_engine(int kind) {
    if (kind != VKP_FG_ENGINE_LSFG && kind != VKP_FG_ENGINE_DDFG && kind != VKP_FG_ENGINE_ZEROFG &&
        kind != VKP_FG_ENGINE_NPU) kind = VKP_FG_ENGINE_LSFG;
    atomic_store(&g_kind, kind);
    atomic_store(&g_failed_kind, -1);
    atomic_store(&g_cfg_dirty, 1);
    atomic_store(&g_hang_strikes, 0);
    atomic_store(&g_npu_fg_failed, 0);
}

void vkp_framegen_set_armed(int armed, int multiplier, int target_fps) {
    if (target_fps < 0) target_fps = 0;
    if (target_fps) multiplier = VKP_FG_MAX_GENERATIONS + 1;
    if (multiplier < 2) multiplier = 2;
    if (multiplier > VKP_FG_MAX_GENERATIONS + 1) multiplier = VKP_FG_MAX_GENERATIONS + 1;
    if (atomic_exchange(&g_mult, multiplier) != multiplier) atomic_store(&g_cfg_dirty, 1);
    if (atomic_exchange(&g_target, target_fps) != target_fps) atomic_store(&g_cfg_dirty, 1);
    if (armed && !atomic_load(&g_armed)) {
        atomic_store(&g_hold_restart, 1);
        char v[PROP_VALUE_MAX] = "";
        atomic_store(&g_t2_on, !(__system_property_get("debug.droiddeck.lsfg.tier2", v) > 0 && strcmp(v, "0") == 0));
        atomic_store(&g_t2_said, 0);
    }
    atomic_store(&g_armed, armed ? 1 : 0);
    LOGD("framegen: set_armed(%d, x%d, target %d fps)", armed, multiplier, target_fps);
}

void vkp_framegen_set_lsfg_cache_path(const char *path) {
    pthread_mutex_lock(&g_lock);
    int changed = (path == NULL) != (g_cache_path == NULL) ||
                  (path && g_cache_path && strcmp(path, g_cache_path) != 0);
    if (changed) {
        free(g_cache_path);
        g_cache_path = path ? strdup(path) : NULL;
        atomic_fetch_add(&g_cache_gen, 1);
    }
    pthread_mutex_unlock(&g_lock);
}

void vkp_framegen_set_layer_timing(int layer) {
    g_layer_path = layer;
    fge_set_layer_timing(layer);
}

void vkp_framegen_set_paced_route(int composed) {
    composed = composed != 0;
    if (composed == g_paced_route) return;
    g_paced_route = composed;
    if (atomic_load(&g_pacer_on)) {
        fge_pacer_reset();
        FGLOG("ZeroPacer %s", composed ? "times the layer's frames again (composed route)"
                                       : "waits: the direct route presents the real frame on its own timing");
    }
}

static int replace_text(char **slot, const char *text) {
    if ((text == NULL) == (*slot == NULL) && (!text || strcmp(text, *slot) == 0)) return 0;
    free(*slot);
    *slot = text ? strdup(text) : NULL;
    return 1;
}

void vkp_framegen_set_npu_fg(const char *data_dir, const char *graph_path, const char *arch, int system_runtime) {
    int failed = atomic_load(&g_npu_fg_failed);
    pthread_mutex_lock(&g_lock);
    int changed = replace_text(&g_npu_fg_dir, data_dir);
    changed |= replace_text(&g_npu_fg_path, graph_path);
    changed |= replace_text(&g_npu_fg_arch, arch);
    system_runtime = system_runtime ? 1 : 0;
    if (g_npu_fg_system != system_runtime) { g_npu_fg_system = system_runtime; changed = 1; }
    pthread_mutex_unlock(&g_lock);
    if (changed || failed) {
        atomic_store(&g_npu_fg_failed, 0);
        atomic_fetch_add(&g_cache_gen, 1);
        atomic_store(&g_cfg_dirty, 1);
    }
}

void vkp_framegen_set_lsfg_npu(int on, const char *dsp_dir, const char *params_dir) {
    pthread_mutex_lock(&g_lock);
    int changed = replace_text(&g_npu_dsp_dir, dsp_dir);
    changed |= replace_text(&g_npu_params_dir, params_dir);
    pthread_mutex_unlock(&g_lock);
    on = on ? 1 : 0;
    if (atomic_exchange(&g_lsfg_npu, on) != on || changed) atomic_store(&g_cfg_dirty, 1);
}

void vkp_framegen_set_lsfg_npu_hud_hold(int on) {
    on = on ? 1 : 0;
    if (atomic_exchange(&g_lsfg_npu_hud_hold, on) != on) atomic_store(&g_cfg_dirty, 1);
}

void vkp_framegen_set_lsfg_game(unsigned generation) {
    pthread_mutex_lock(&g_lock);
    g_lsfg_game = generation;
    atomic_store(&g_cfg_dirty, 1);
    pthread_mutex_unlock(&g_lock);
}

/* Render thread only. A retry before sync_engine_config still belongs to the previous game. */
unsigned vkp_framegen_applied_lsfg_game(void) { return g_applied_lsfg_game; }

int vkp_framegen_lsfg_npu(void) {
    /* LSFG 4 has no NPU path; the engine keeps the request for 3.1. */
    return atomic_load(&g_lsfg_npu) && atomic_load(&g_kind) == VKP_FG_ENGINE_LSFG && atomic_load(&g_lsfg_model) != 4;
}

void vkp_framegen_set_tuning(float flow_scale, float refresh_hz) {
    if (flow_scale < 0.25f) flow_scale = 0.25f;
    if (flow_scale > 1.0f) flow_scale = 1.0f;
    pthread_mutex_lock(&g_lock);
    int flow_changed = flow_scale != g_flow;
    g_flow = flow_scale;
    g_refresh_hz = refresh_hz > 1.0f ? refresh_hz : 0.0f;
    atomic_store(&g_cfg_dirty, 1);
    if (flow_changed) atomic_fetch_add(&g_flow_gen, 1);
    pthread_mutex_unlock(&g_lock);
}

void vkp_framegen_set_ddfg_tuning(int model, int perf_preset) {
    atomic_store(&g_model, model == 3 ? 3 : 4);
    atomic_store(&g_preset, perf_preset < 0 ? 0 : perf_preset > 3 ? 3 : perf_preset);
    atomic_store(&g_cfg_dirty, 1);
}

void vkp_framegen_set_lsfg_model(int model) {
    /* The model picks the chain: a change rebuilds it on every path, as a flow change does. */
    if (atomic_exchange(&g_lsfg_model, model == 4 ? 4 : 3) != (model == 4 ? 4 : 3))
        atomic_fetch_add(&g_flow_gen, 1);
    atomic_store(&g_cfg_dirty, 1);
}

static int start_failed_for(int kind) {
    return atomic_load(&g_failed_kind) == kind
        && atomic_load(&g_failed_cache_gen) == atomic_load(&g_cache_gen)
        && atomic_load(&g_failed_flow_gen) == atomic_load(&g_flow_gen);
}

static void mark_failed(int kind, int cache_gen, int flow_gen) {
    atomic_store(&g_failed_cache_gen, cache_gen);
    atomic_store(&g_failed_flow_gen, flow_gen);
    atomic_store(&g_failed_kind, kind);
}

int vkp_framegen_problem(void) {
    if (!atomic_load(&g_dev_ready)) return -1;
    int kind = atomic_load(&g_kind);
    int caps_ok = kind == VKP_FG_ENGINE_NPU ? atomic_load(&g_caps_npu_ok) :
                  kind == VKP_FG_ENGINE_ZEROFG ? atomic_load(&g_caps_zero_ok) :
                  kind == VKP_FG_ENGINE_DDFG ? atomic_load(&g_caps_ddfg_ok) :
                  atomic_load(&g_caps_lsfg_ok);
    if (!caps_ok) return 1;
    if (start_failed_for(kind)) return 2;
    if (kind == VKP_FG_ENGINE_NPU) return atomic_load(&g_npu_fg_failed) ? 2 : 0;
    if (g_engine_ok && g_engine_kind == kind
        && atomic_load(&g_engine_flow_gen) == atomic_load(&g_flow_gen)
        && fge_unavailable()) return 2;
    return 0;
}
const char *vkp_framegen_caps_reason(void) { return fge_caps_reason(atomic_load(&g_kind)); }

void vkp_framegen_stats(float out[6]) {
    float accepted = 0.0f, src = 0.0f, thermal = -1.0f;
    if (g_engine_ok) fge_telemetry(&accepted, &src, &thermal);
    out[0] = (float)g_planned;
    out[1] = (float)g_planned;
    out[2] = g_source_rate;
    out[3] = g_presented_rate;
    out[4] = thermal;
    out[5] = -1.0f;
}

unsigned vkp_framegen_stats_take(void) { return atomic_exchange(&g_stat_generated, 0u); }


const void *vkp_framegen_device_features(VkInstance inst, PFN_vkGetInstanceProcAddr gipa,
                                         VkPhysicalDevice pd) {
    g_pd = pd; g_inst = inst; g_gipa = gipa;
    return fge_probe(gipa, inst, pd, VK_FORMAT_R8G8B8A8_UNORM);
}

void vkp_framegen_device_ready(VkDevice dev, VkQueue queue, uint32_t qfam, int features_enabled) {
    g_dev = dev; g_queue = queue; g_qfam = qfam; g_features_enabled = features_enabled;
#define R(n) vk.n = (PFN_vk##n)g_vk.GetDeviceProcAddr(dev, "vk" #n)
    R(CreateImage); R(DestroyImage); R(CreateImageView); R(DestroyImageView);
    R(GetImageMemoryRequirements); R(AllocateMemory); R(FreeMemory); R(BindImageMemory);
    R(CmdPipelineBarrier);
#undef R
    g_vk.GetPhysicalDeviceMemoryProperties(g_pd, &g_memprops);
    fge_device_ready(g_gipa, g_inst, g_pd, dev, queue, qfam, features_enabled);
    atomic_store(&g_caps_lsfg_ok, fge_caps_ok(VKP_FG_ENGINE_LSFG));
    atomic_store(&g_caps_ddfg_ok, fge_caps_ok(VKP_FG_ENGINE_DDFG));
    atomic_store(&g_caps_zero_ok, fge_caps_ok(VKP_FG_ENGINE_ZEROFG));
    atomic_store(&g_caps_npu_ok, fge_caps_ok(VKP_FG_ENGINE_NPU));
    atomic_store(&g_dev_lost, 0);
    atomic_store(&g_npu_fg_failed, 0);
    g_submitted_since_ready = 0;
    g_run_pending = 0;
    g_generated_at_ready = g_total_generated;
    atomic_store(&g_dev_ready,
        vk.CreateImage && vk.CreateImageView && vk.CmdPipelineBarrier);
    FGLOG("engines ready on compositor device: LSFG %s, DD-FG %s, ZeroFG %s, NPU %s",
          fge_caps_ok(VKP_FG_ENGINE_LSFG) ? "available" : "unavailable",
          fge_caps_ok(VKP_FG_ENGINE_DDFG) ? "available" : "unavailable",
          fge_caps_ok(VKP_FG_ENGINE_ZEROFG) ? "available" : "unavailable",
          fge_caps_ok(VKP_FG_ENGINE_NPU) ? "available" : "unavailable");
}

// The compositor reports one loss twice: when it happens and again while releasing the lost device.
static int framegen_count_loss(void) {
    if (atomic_exchange(&g_dev_lost, 1)) return 0;
    int failed = framegen_loss_strike(g_submitted_since_ready, g_total_generated - g_generated_at_ready);
    g_submitted_since_ready = 0;
    return failed;
}

void vkp_framegen_split_failed(void) {
    int kind = atomic_load(&g_kind);
    if (kind != VKP_FG_ENGINE_NPU) return;
    int cache_gen = g_engine_ok ? g_engine_cache_gen : atomic_load(&g_cache_gen);
    int flow_gen = atomic_load(&g_engine_flow_gen);
    if (flow_gen < 0) flow_gen = atomic_load(&g_flow_gen);
    atomic_store(&g_npu_fg_failed, 1);
    mark_failed(kind, cache_gen, flow_gen);
    g_run_pending = 0;
    FGLOG("NPU frame generation split submit failed; showing game frames until it is set again");
}

void vkp_framegen_device_lost(void) {
    if (framegen_count_loss()) {
        int kind = atomic_load(&g_kind);
        int cache_gen = g_engine_ok ? g_engine_cache_gen : atomic_load(&g_cache_gen);
        int flow_gen = atomic_load(&g_engine_flow_gen);
        if (flow_gen < 0) flow_gen = atomic_load(&g_flow_gen);
        mark_failed(kind, cache_gen, flow_gen);
        FGLOG("%s lost the GPU %d times in a row before its frames completed; frame generation stays off "
              "until it is set again", fge_engine_name(kind), FG_HANG_STRIKES);
    }
    atomic_store(&g_dev_ready, 0);
    fge_device_lost();
    if (g_dev) {
        for (uint32_t i = 0; i < g_ring_n; i++) {
            if (g_ring[i].view && vk.DestroyImageView) vk.DestroyImageView(g_dev, g_ring[i].view, NULL);
            if (g_ring[i].img && vk.DestroyImage) vk.DestroyImage(g_dev, g_ring[i].img, NULL);
            if (g_ring[i].mem && vk.FreeMemory) vk.FreeMemory(g_dev, g_ring[i].mem, NULL);
        }
    }
    memset(g_ring, 0, sizeof(g_ring));
    g_ring_n = g_ring_w = g_ring_h = 0;
    g_ring_fmt = VK_FORMAT_UNDEFINED;
    g_engine_ok = 0;
    g_engine_kind = -1;
    g_engine_cache_gen = -1;
    atomic_store(&g_engine_flow_gen, -1);
    g_built_w = g_built_h = 0;
    g_built_fmt = VK_FORMAT_UNDEFINED;
    g_built_flow_gen = -1;
    g_planned = 0;
    g_run_pending = 0;
    g_t2_active = 0;
    g_direct_lent_img = VK_NULL_HANDLE;
    atomic_store(&g_npu_fg_failed, 0);
    memset(&vk, 0, sizeof(vk));
    g_dev = VK_NULL_HANDLE;
    g_queue = VK_NULL_HANDLE;
    g_qfam = 0;
}


static int destroy_ring(void) {
    if (vkp_completion_unknown()) return 0;
    if (!g_ring_n) return 1;
    if (!vkp_framegen_wait_idle()) return 0;
    for (uint32_t i = 0; i < g_ring_n; i++) {
        if (g_ring[i].view) vk.DestroyImageView(g_dev, g_ring[i].view, NULL);
        if (g_ring[i].img) {
            vkp_effects_forget_image(g_ring[i].img);
            vk.DestroyImage(g_dev, g_ring[i].img, NULL);
        }
        if (g_ring[i].mem) vk.FreeMemory(g_dev, g_ring[i].mem, NULL);
        memset(&g_ring[i], 0, sizeof(g_ring[i]));
    }
    g_ring_n = 0;
    if (g_engine_ok) fge_forget_targets();
    return 1;
}

static int memory_type(uint32_t bits, VkMemoryPropertyFlags want) {
    for (uint32_t i = 0; i < g_memprops.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (g_memprops.memoryTypes[i].propertyFlags & want) == want) return (int)i;
    return -1;
}

static int ensure_ring(uint32_t w, uint32_t h, VkFormat fmt, uint32_t n) {
    if (n > VKP_FG_MAX_GENERATIONS) n = VKP_FG_MAX_GENERATIONS;
    if (g_ring_n == n && g_ring_w == w && g_ring_h == h && g_ring_fmt == fmt) return 1;
    if (!destroy_ring()) return 0;
    for (uint32_t i = 0; i < n; i++) {
        struct ring_image *r = &g_ring[i];
        VkImageCreateInfo ici = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = fmt,
            .extent = {w, h, 1}, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
            .tiling = VK_IMAGE_TILING_OPTIMAL,
            .usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                     VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
        if (vk.CreateImage(g_dev, &ici, NULL, &r->img) != VK_SUCCESS) { destroy_ring(); return 0; }
        g_ring_n = i + 1;   // include the current image if a later allocation fails
        VkMemoryRequirements req;
        vk.GetImageMemoryRequirements(g_dev, r->img, &req);
        int idx = memory_type(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                    .allocationSize = req.size, .memoryTypeIndex = (uint32_t)idx};
        if (idx < 0 || vk.AllocateMemory(g_dev, &mai, NULL, &r->mem) != VK_SUCCESS) { destroy_ring(); return 0; }
        if (vk.BindImageMemory(g_dev, r->img, r->mem, 0) != VK_SUCCESS) { destroy_ring(); return 0; }
        VkImageViewCreateInfo vci = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = r->img,
            .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        if (vk.CreateImageView(g_dev, &vci, NULL, &r->view) != VK_SUCCESS) { destroy_ring(); return 0; }
        r->fresh = 1;
    }
    g_ring_w = w; g_ring_h = h; g_ring_fmt = fmt;
    LOGD("framegen: generation ring %ux%u x%u", w, h, n);
    return 2;
}


static int engine_usable(void) {
    int kind = atomic_load(&g_kind);
    int ready = atomic_load(&g_dev_ready);
    int lost = atomic_load(&g_dev_lost);
    int caps_ok = kind == VKP_FG_ENGINE_NPU ? atomic_load(&g_caps_npu_ok) :
                  kind == VKP_FG_ENGINE_ZEROFG ? atomic_load(&g_caps_zero_ok) :
                  kind == VKP_FG_ENGINE_DDFG ? atomic_load(&g_caps_ddfg_ok) :
                  atomic_load(&g_caps_lsfg_ok);
    return ready && !lost && caps_ok && !start_failed_for(kind);
}

int vkp_framegen_format_ok(VkFormat fmt) {
    if (!g_dev_ready || g_dev_lost || format_refused(fmt)) return 0;
    int kind = atomic_load(&g_kind);
    if (kind == VKP_FG_ENGINE_ZEROFG) return fge_format_ok(VKP_FG_ENGINE_ZEROFG, fmt);
    if (fmt == VK_FORMAT_R8G8B8A8_UNORM) return 1;
    return fge_format_ok(kind, fmt);
}

static void refuse_format(VkFormat fmt, int kind, int w, int h, const char *what) {
    if (g_refused_n < (int)(sizeof(g_refused_fmt) / sizeof(g_refused_fmt[0]))) g_refused_fmt[g_refused_n++] = fmt;
    FGLOG("%s could not %s in format %d (the HDR picture's FP16) at %dx%d: it restarts, and HDR frames go through "
          "it in 8 bits from the next frame", fge_engine_name(kind), what, (int)fmt, w, h);
    if (!destroy_ring()) return;
    fge_stop();
    g_engine_ok = 0; g_engine_kind = -1; g_engine_cache_gen = -1;
    atomic_store(&g_engine_flow_gen, -1);
    g_built_flow_gen = -1;
}

int vkp_framegen_armed(void) {
    return atomic_load(&g_armed) && engine_usable();
}

int vkp_framegen_active(void) {
    return vkp_framegen_armed() && !atomic_load(&g_held);
}

/* Armed, not active: the swapchain stays as it is while generation is held. */
int vkp_framegen_extra_images(void) {
    if (!vkp_framegen_armed()) return 0;
    int m = atomic_load(&g_mult);
    return m - 1 > VKP_FG_MAX_GENERATIONS ? VKP_FG_MAX_GENERATIONS : m - 1;
}

static int ensure_engine(int kind) {
    const int cur_cache_gen = atomic_load(&g_cache_gen);
    if (g_engine_ok && g_engine_kind == kind &&
        ((kind != VKP_FG_ENGINE_LSFG && kind != VKP_FG_ENGINE_NPU) || g_engine_cache_gen == cur_cache_gen))
        return 1;
    if (start_failed_for(kind)) return 0;
    if (g_engine_ok) {
        if (!destroy_ring()) return 0;
        fge_stop(); g_engine_ok = 0; g_engine_kind = -1; g_t2_active = 0;
    }
    char *path = NULL, *npu_dir = NULL, *npu_graph = NULL, *npu_arch = NULL;
    int cache_gen, flow_gen, npu_system = 0;
    pthread_mutex_lock(&g_lock);
    cache_gen = atomic_load(&g_cache_gen);
    flow_gen = atomic_load(&g_flow_gen);
    if (g_cache_path) path = strdup(g_cache_path);
    if (g_npu_fg_dir) npu_dir = strdup(g_npu_fg_dir);
    if (g_npu_fg_path) npu_graph = strdup(g_npu_fg_path);
    if (g_npu_fg_arch) npu_arch = strdup(g_npu_fg_arch);
    npu_system = g_npu_fg_system;
    pthread_mutex_unlock(&g_lock);
    if (kind == VKP_FG_ENGINE_LSFG && !path) {
        FGLOG("LSFG Native can't start: no shader cache from Lossless.dll");
        mark_failed(kind, cache_gen, flow_gen);
        return 0;
    }
    if (kind == VKP_FG_ENGINE_NPU) fge_configure_npu_fg(npu_dir, npu_graph, npu_arch, npu_system);
    int r = fge_start(kind, kind == VKP_FG_ENGINE_NPU ? NULL : path);
    free(path);
    free(npu_dir); free(npu_graph); free(npu_arch);
    if (r != 0) {
        if (kind == VKP_FG_ENGINE_NPU) atomic_store(&g_npu_fg_failed, 1);
        FGLOG("%s failed to start on the compositor's driver; frame generation stays off",
              fge_engine_name(kind));
        mark_failed(kind, cache_gen, flow_gen);
        return 0;
    }
    if (kind == VKP_FG_ENGINE_NPU) atomic_store(&g_npu_fg_failed, 0);
    g_engine_ok = 1; g_engine_kind = kind; g_engine_cache_gen = cache_gen;
    atomic_store(&g_engine_flow_gen, flow_gen);
    atomic_store(&g_cfg_dirty, 1);
    g_built_w = g_built_h = 0;
    g_built_flow_gen = -1;
    g_run_pending = 0;
    FGLOG("%s engine ready (%s)", fge_engine_name(kind), fge_build_info());
    return 1;
}

static const char *describe_mode(char *buf, size_t n, int mult, int target) {
    if (target) snprintf(buf, n, "adaptive to %d fps (up to %d interpolated frames per game frame)", target, mult - 1);
    else snprintf(buf, n, "x%d (%d interpolated frame%s per game frame)", mult, mult - 1, mult == 2 ? "" : "s");
    return buf;
}

static int g_logged_mult, g_logged_target;
static void log_arm_transition(int armed, int kind, int mult) {
    const int target = atomic_load(&g_target);
    char mode[96];
    if (armed == g_was_armed) {
        if (armed && (mult != g_logged_mult || target != g_logged_target)) {
            g_logged_mult = mult; g_logged_target = target;
            FGLOG("%s now %s", fge_engine_name(kind), describe_mode(mode, sizeof(mode), mult, target));
        }
        return;
    }
    g_was_armed = armed;
    if (armed) {
        g_logged_mult = mult; g_logged_target = target;
        float flow, hz;
        pthread_mutex_lock(&g_lock); flow = g_flow; hz = g_refresh_hz; pthread_mutex_unlock(&g_lock);
        FGLOG("%s %s armed (flow scale %.2f, panel %.0f Hz): real frames are presented one slot late "
              "with the interpolated frames ahead of them", fge_engine_name(kind),
              describe_mode(mode, sizeof(mode), mult, target), (double)flow, (double)hz);
    } else {
        FGLOG("frame generation off (%llu frames generated this session)", (unsigned long long)g_total_generated);
        g_generating_logged = 0;
    }
}

static void log_generating(int w, int h, VkFormat fmt) {
    char mode[96];
    if (g_generating_logged) return;
    g_generating_logged = 1;
    FGLOG("generating: %s %s at %dx%d%s", fge_engine_name(atomic_load(&g_kind)),
          describe_mode(mode, sizeof(mode), atomic_load(&g_mult), atomic_load(&g_target)), w, h,
          fmt == VK_FORMAT_R16G16B16A16_SFLOAT ? ", FP16: the HDR picture" : "");
}

static int sync_engine_config(int mult) {
    float flow, hz;
    int flow_gen;
    unsigned game;
    char *dsp_dir, *params_dir;
    pthread_mutex_lock(&g_lock);
    game = g_lsfg_game;
    flow = g_flow; hz = g_refresh_hz; flow_gen = atomic_load(&g_flow_gen);
    dsp_dir = g_npu_dsp_dir ? strdup(g_npu_dsp_dir) : NULL;
    params_dir = g_npu_params_dir ? strdup(g_npu_params_dir) : NULL;
    pthread_mutex_unlock(&g_lock);
    const int model = atomic_load(&g_kind) == VKP_FG_ENGINE_LSFG ? atomic_load(&g_lsfg_model)
                                                                 : atomic_load(&g_model);
    const int configured = fge_configure((uint32_t)mult, (uint32_t)atomic_load(&g_target), flow, hz,
                                         model, atomic_load(&g_preset));
    if (configured) atomic_store(&g_engine_flow_gen, flow_gen);
    fge_configure_lsfg_npu(atomic_load(&g_lsfg_npu), dsp_dir, params_dir);
    fge_lsfg_npu_set_hud_hold(atomic_load(&g_lsfg_npu) && atomic_load(&g_lsfg_npu_hud_hold));
    if (g_engine_kind == VKP_FG_ENGINE_LSFG && game != g_applied_lsfg_game) {
        if (configured && mult == atomic_load(&g_mult) && g_engine_cache_gen == atomic_load(&g_cache_gen))
            g_applied_lsfg_game = game;
        else
            atomic_store(&g_cfg_dirty, 1);
    }
    free(dsp_dir);
    free(params_dir);
    return configured;
}

int vkp_framegen_run(VkCommandBuffer cmd, VkImage scene, VkImageView scene_view, int w, int h,
                     VkFormat fmt, VkImage gens[VKP_FG_MAX_GENERATIONS]) {
    if (g_run_pending) {
        restore_history_refill();
        fge_timing_aborted();
        g_run_pending = 0;
    }
    ++g_run_serial;
    int kind = atomic_load(&g_kind);
    int armed = atomic_load(&g_armed);
    int mult = atomic_load(&g_mult);
    g_planned = 0;
    const int64_t issue = now_ns();
    g_out_gens = 0;
    memset(g_out_planned, 0, sizeof(g_out_planned));
    g_completion_issue = 0;
    const int lent = (g_direct_lent_img != VK_NULL_HANDLE && scene == g_direct_lent_img);
    g_direct_lent_img = VK_NULL_HANDLE;
    if (!armed || !engine_usable() || w <= 0 || h <= 0) { log_arm_transition(0, kind, mult); return 0; }
    if (lent) {
        if (!g_engine_ok || kind != g_engine_kind || g_engine_cache_gen != atomic_load(&g_cache_gen))
            return 0;
    } else if (!ensure_engine(kind)) {
        log_arm_transition(0, kind, mult);
        return 0;
    }
    log_arm_transition(1, kind, mult);
    if (kind == VKP_FG_ENGINE_NPU && fge_unavailable()) atomic_store(&g_npu_fg_failed, 1);

    if (!lent && atomic_exchange(&g_cfg_dirty, 0)) sync_engine_config(mult);
    const int size_changed = g_built_w != (uint32_t)w || g_built_h != (uint32_t)h || g_built_fmt != fmt;
    const int flow_changed = g_built_flow_gen != atomic_load(&g_engine_flow_gen);
    if ((!lent || size_changed || flow_changed) && !fge_prepare((uint32_t)w, (uint32_t)h, fmt)) {
        if (vkp_completion_unknown()) return 0;
        if (kind == VKP_FG_ENGINE_NPU && fge_unavailable()) atomic_store(&g_npu_fg_failed, 1);
        if (fmt != VK_FORMAT_R8G8B8A8_UNORM && fge_unavailable()) {
            refuse_format(fmt, kind, w, h, "build its chain");
            return 0;
        }
        if (fge_unavailable()) {
            FGLOG("%s could not build its chain at %dx%d; frame generation stays off", fge_engine_name(kind), w, h);
            mark_failed(kind, g_engine_cache_gen, atomic_load(&g_engine_flow_gen));
        }
        return 0;
    }
    if (size_changed) {
        g_built_w = (uint32_t)w; g_built_h = (uint32_t)h; g_built_fmt = fmt;
        g_generating_logged = 0;
    }
    if (!lent || size_changed || flow_changed) g_built_flow_gen = atomic_load(&g_engine_flow_gen);
    uint32_t want = (lent && g_ring_n > 0) ? g_ring_n : (uint32_t)(mult - 1);
    const int ring = ensure_ring((uint32_t)w, (uint32_t)h, fmt, want);
    if (!ring) {
        if (vkp_completion_unknown()) return 0;
        if (fmt != VK_FORMAT_R8G8B8A8_UNORM) { refuse_format(fmt, kind, w, h, "make its generation ring"); return 0; }
        FGLOG("no memory for the generation ring (%dx%d x%u); frame generation stays off", w, h, want);
        mark_failed(kind, g_engine_cache_gen, atomic_load(&g_engine_flow_gen));
        return 0;
    }
    if (size_changed || ring == 2) {
        FGLOG("frame generation catches up at %dx%d; this frame is shown as it is", w, h);
        return 0;
    }

    ++g_source_frames;
    const uint64_t game_frames = droiddeck_game_frames();
    const uint64_t planning_sequence = game_frames ? game_frames : g_source_frames;
    uint32_t n_gen = fge_plan(g_ring_n, planning_sequence, g_presented_rate);
    if (n_gen > g_ring_n) n_gen = g_ring_n;
    n_gen = take_history_refill(n_gen);
    if (kind == VKP_FG_ENGINE_ZEROFG && n_gen > 0 && !scene_view) {
        scene_view = vkp_effects_framegen_image_view(scene, w, h, fmt);
        if (!scene_view) {
            if (vkp_completion_unknown()) return 0;
            static int view_warning;
            if (!view_warning++) FGLOG("ZeroFG could not create a view for the source image; showing real frames only");
            n_gen = 0;
        }
    }
    fge_set_phases(NULL, 0);
    if (kind == VKP_FG_ENGINE_ZEROFG && pacer_wanted() && g_layer_path && g_paced_route) {
        int64_t vsync = 0, period = 0;
        sc_layer_timeline(&vsync, &period);
        int64_t planned[VKP_FG_MAX_GENERATIONS + 1];
        float phases[VKP_FG_MAX_GENERATIONS + 1];
        const uint32_t count = period > 0
            ? fge_pacer_plan((uint32_t)mult, period, vsync, issue, n_gen, planned, phases) : 0;
        if (count >= 1 && count - 1 <= n_gen) {
            n_gen = count - 1;
            for (uint32_t i = 0; i < count; i++) g_out_planned[i] = planned[i];
            fge_set_phases(phases, n_gen);
            static int64_t window_ns;
            static unsigned pairs, held_pairs, skipped_frames;
            uint32_t skipped = 0;
            int held = 0;
            fge_pacer_last(&skipped, &held);
            pairs++;
            held_pairs += held ? 1u : 0u;
            skipped_frames += skipped;
            if (!window_ns) window_ns = issue;
            if (issue - window_ns >= 10000000000LL) {
                FGLOG("ZeroPacer last 10 s: %u pairs, %u held one refresh for an early game frame, %u generated frames "
                      "skipped", pairs, held_pairs, skipped_frames);
                window_ns = issue;
                pairs = held_pairs = skipped_frames = 0;
            }
        }
    }
    g_planned = n_gen;
    /* On the compute DSP path the frames shown now were asked for a game frame ago: their number is the
     * engine's to say. */
    const int npu = fge_lsfg_npu_active();
    const uint32_t n_ring = npu ? g_ring_n : n_gen;

    VkImageMemoryBarrier bars[1 + VKP_FG_MAX_GENERATIONS];
    uint32_t nb = 0;
    bars[nb++] = (VkImageMemoryBarrier){
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_GENERAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = scene, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
    for (uint32_t g = 0; g < n_ring; g++) {
        struct ring_image *r = &g_ring[g];
        bars[nb++] = (VkImageMemoryBarrier){
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
            .srcAccessMask = r->fresh ? 0 : VK_ACCESS_TRANSFER_READ_BIT,
            .dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT,
            .oldLayout = r->fresh ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_GENERAL,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = r->img, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        r->fresh = 0;
    }
    vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                          VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                          0, 0, NULL, 0, NULL, nb, bars);

    if (n_gen) g_submitted_since_ready = 1;
    uint32_t shown = n_gen;
    if (npu) {
        VkImage imgs[VKP_FG_MAX_GENERATIONS];
        VkImageView views[VKP_FG_MAX_GENERATIONS];
        for (uint32_t g = 0; g < g_ring_n; g++) { imgs[g] = g_ring[g].img; views[g] = g_ring[g].view; }
        n_gen = fge_lsfg_npu_frame(cmd, scene, n_gen, imgs, views, g_ring_n, g_run_serial);
        if (n_gen > g_ring_n) n_gen = g_ring_n;
        g_planned = shown = n_gen;
        for (uint32_t g = 0; g < n_gen; g++) gens[g] = g_ring[g].img;
    } else {
        if (fge_process(cmd, scene, scene_view, (uint32_t)w, (uint32_t)h, fmt, planning_sequence, n_gen) != 0) {
            const int split = vkp_take_split_failure();
            if (split != 2) return -1;
            fge_timing_aborted();
            n_gen = 0;
            shown = 0;
            g_planned = 0;
        }
        g_run_pending = 1;
        for (uint32_t g = 0; g < n_gen; g++) {
            if (!fge_generate(cmd, g, n_gen, g_ring[g].img, g_ring[g].view, (uint32_t)w, (uint32_t)h)
                && shown == n_gen)
                shown = g;
            gens[g] = g_ring[g].img;
        }
    }
    if (n_gen) {
        nb = 0;
        const VkAccessFlags generated_access = kind == VKP_FG_ENGINE_ZEROFG
            ? VK_ACCESS_MEMORY_WRITE_BIT : VK_ACCESS_SHADER_WRITE_BIT;
        const VkPipelineStageFlags generated_stage = kind == VKP_FG_ENGINE_ZEROFG
            ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
        for (uint32_t g = 0; g < n_gen; g++)
            bars[nb++] = (VkImageMemoryBarrier){
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                .srcAccessMask = generated_access, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
                .oldLayout = VK_IMAGE_LAYOUT_GENERAL, .newLayout = VK_IMAGE_LAYOUT_GENERAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = g_ring[g].img, .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        vk.CmdPipelineBarrier(cmd, generated_stage, VK_PIPELINE_STAGE_TRANSFER_BIT,
                              0, 0, NULL, 0, NULL, nb, bars);
        log_generating(w, h, fmt);
    }
    if (shown < n_gen) {
        static int unwritten_warning;
        if (!unwritten_warning++)
            FGLOG("the engine could not write generated frame %u of %u; the frames from it on are not shown",
                  shown + 1, n_gen);
        g_out_planned[shown] = g_out_planned[n_gen];
        n_gen = shown;
        g_planned = n_gen;
    }
    g_out_gens = (int)n_gen;
    if (n_gen > 0) g_completion_issue = issue;
    return (int)n_gen;
}

int vkp_framegen_queues(void) {
    return vkp_framegen_active() && g_engine_ok && (g_ring_n > 0 || g_t2_active) && fge_lsfg_npu_queues();
}

int vkp_framegen_queue_ready(int make_room) {
    return g_engine_ok && g_ring_n > 0 && fge_lsfg_npu_queue_ready(make_room);
}

VkImage vkp_framegen_queued_image(int w, int h, VkFormat fmt) {
    if (!g_engine_ok || g_engine_kind != VKP_FG_ENGINE_LSFG ||
        g_engine_cache_gen != atomic_load(&g_cache_gen) ||
        !vkp_framegen_active() || !vkp_framegen_lsfg_npu() ||
        w <= 0 || h <= 0 || atomic_load(&g_cfg_dirty) ||
        g_built_w != (uint32_t)w || g_built_h != (uint32_t)h || g_built_fmt != fmt ||
        g_built_flow_gen != atomic_load(&g_engine_flow_gen))
        return VK_NULL_HANDLE;
    /* A lent frame keeps the generation ring at its size, and the Tier 2 check may already have taken the
     * multiplier change (g_cfg_dirty) above: lend nothing until a drawn frame has grown the ring to the multiplier. */
    if (g_ring_n < (uint32_t)vkp_framegen_extra_images()) return VK_NULL_HANDLE;
    VkImage img = fge_lsfg_npu_queued_image((uint32_t)w, (uint32_t)h, fmt);
    if (img != VK_NULL_HANDLE) g_direct_lent_img = img;
    return img;
}

int vkp_framegen_queue_peek(int make_room, int *w, int *h, int *ngen) {
    if (!g_engine_ok || g_ring_n == 0) return 0;
    uint32_t pw = 0, ph = 0, pn = 0;
    if (!fge_lsfg_npu_queue_peek(make_room, &pw, &ph, &pn)) return 0;
    if (w) *w = (int)pw;
    if (h) *h = (int)ph;
    if (ngen) *ngen = (int)pn;
    return 1;
}

int vkp_framegen_queue_out(VkCommandBuffer cmd, VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) {
    VkImageView views[VKP_FG_MAX_GENERATIONS];
    uint32_t rw = 0, rh = 0;
    for (uint32_t g = 0; g < g_ring_n; g++) { gens[g] = g_ring[g].img; views[g] = g_ring[g].view; }
    g_planned = fge_lsfg_npu_queue_out(cmd, gens, views, g_ring_n, real, &rw, &rh);
    *w = (int)rw; *h = (int)rh;
    if (g_planned) log_generating(*w, *h, g_ring_fmt);
    return (int)g_planned;
}

int vkp_framegen_queue_out_direct(VkCommandBuffer cmd, const VkImage *dst_images,
                                  const VkImageView *dst_views, int dst_count,
                                  VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) {
    VkImageView views[VKP_FG_MAX_GENERATIONS];
    uint32_t rw = 0, rh = 0;
    if (dst_count < 0) dst_count = 0;
    if (dst_count > VKP_FG_MAX_GENERATIONS) dst_count = VKP_FG_MAX_GENERATIONS;
    uint32_t cap = g_ring_n;
    if ((uint32_t)dst_count > cap) cap = (uint32_t)dst_count;
    for (uint32_t g = 0; g < cap; g++) {
        if ((int)g < dst_count && dst_images && dst_views &&
            dst_images[g] != VK_NULL_HANDLE && dst_views[g] != VK_NULL_HANDLE) {
            gens[g] = dst_images[g];
            views[g] = dst_views[g];
        } else if (g < g_ring_n) {
            gens[g] = g_ring[g].img;
            views[g] = g_ring[g].view;
        } else {
            cap = g;
            break;
        }
    }
    g_planned = fge_lsfg_npu_queue_out(cmd, gens, views, cap, real, &rw, &rh);
    *w = (int)rw; *h = (int)rh;
    if (g_planned) log_generating(*w, *h, g_ring_fmt != VK_FORMAT_UNDEFINED ? g_ring_fmt : VK_FORMAT_R8G8B8A8_UNORM);
    return (int)g_planned;
}

void vkp_framegen_set_t2_callbacks(const fge_t2_callbacks *cb) {
    fge_lsfg_npu_set_t2_callbacks(cb);
}

void vkp_framegen_t2_set_rot(int rot) {
    const int r = (rot == 1 || rot == 3) ? rot : 0;
    atomic_store(&g_t2_rot, r);
    if (atomic_load(&g_t2_on) && g_engine_ok) fge_lsfg_npu_t2_set_rot(r);
}

int vkp_framegen_t2_supported(int w, int h) {
    g_direct_lent_img = VK_NULL_HANDLE;
    if (!vkp_queue_supported()) return 0;
    const int kind = atomic_load(&g_kind);
    const int armed = atomic_load(&g_armed);
    if (!armed || !engine_usable() || kind != VKP_FG_ENGINE_LSFG ||
        !vkp_framegen_lsfg_npu() || w <= 0 || h <= 0)
        return 0;
    /* Before anything that builds or asks: off, Tier 1 alone runs, as if this were never called. */
    if (!atomic_load(&g_t2_on)) {
        if (!atomic_exchange(&g_t2_said, 1))
            FGLOG("LSFG Native: Tier 2 off (debug.droiddeck.lsfg.tier2=0; anything else turns it on from the next time "
                  "frame generation is turned on)");
        return 0;
    }
    if (!atomic_exchange(&g_t2_said, 1)) FGLOG("LSFG Native: Tier 2 on (debug.droiddeck.lsfg.tier2=0 turns it off)");
    if (!ensure_engine(kind)) return 0;
    if (atomic_exchange(&g_cfg_dirty, 0) && !sync_engine_config(atomic_load(&g_mult)))
        atomic_store(&g_cfg_dirty, 1);
    if (g_built_w != (uint32_t)w || g_built_h != (uint32_t)h || g_built_fmt != VK_FORMAT_R8G8B8A8_UNORM ||
        g_built_flow_gen != atomic_load(&g_engine_flow_gen)) {
        if (!fge_prepare((uint32_t)w, (uint32_t)h, VK_FORMAT_R8G8B8A8_UNORM)) {
            if (vkp_completion_unknown()) return 0;
            if (fge_unavailable()) {
                FGLOG("%s could not build its chain at %dx%d; frame generation stays off", fge_engine_name(kind), w, h);
                mark_failed(kind, g_engine_cache_gen, atomic_load(&g_engine_flow_gen));
            }
            return 0;
        }
        g_built_w = (uint32_t)w;
        g_built_h = (uint32_t)h;
        g_built_fmt = VK_FORMAT_R8G8B8A8_UNORM;
        g_built_flow_gen = atomic_load(&g_engine_flow_gen);
        g_generating_logged = 0;
    }
    fge_lsfg_npu_t2_set_rot(atomic_load(&g_t2_rot));
    return fge_lsfg_npu_t2_supported((uint32_t)w, (uint32_t)h);
}

int vkp_framegen_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, int w, int h) {
    if (!in || !g_engine_ok || w <= 0 || h <= 0) return 0;
    const int kind = atomic_load(&g_kind);
    const int mult = atomic_load(&g_mult);
    log_arm_transition(1, kind, mult);
    ++g_source_frames;
    const uint64_t game_frames = droiddeck_game_frames();
    const uint64_t planning_sequence = game_frames ? game_frames : g_source_frames;
    uint32_t cap = (uint32_t)(mult - 1);
    if (cap > VKP_FG_MAX_GENERATIONS) cap = VKP_FG_MAX_GENERATIONS;
    uint32_t n_gen = fge_plan(cap, planning_sequence, g_presented_rate);
    if (n_gen > cap) n_gen = cap;
    n_gen = take_history_refill(n_gen);
    g_planned = n_gen;
    if (n_gen) g_submitted_since_ready = 1;
    const int ok = fge_lsfg_npu_t2_submit(in, gpu_fence, (uint32_t)w, (uint32_t)h, n_gen, ++g_run_serial);
    if (ok) {
        g_t2_active = 1;
        if (n_gen) log_generating(w, h, VK_FORMAT_R8G8B8A8_UNORM);
    } else {
        restore_history_refill();
    }
    return ok;
}

int vkp_framegen_t2_take(int make_room, fge_t2_done *out) {
    if (!g_engine_ok || !out) return 0;
    return fge_lsfg_npu_t2_take(make_room, out);
}

void vkp_framegen_t2_forget_fd(int fd) {
    if (fd < 0) return;
    fge_lsfg_npu_t2_forget_fd(fd);
}

void vkp_framegen_forget_views(void) {
    if (g_engine_ok && g_engine_kind == VKP_FG_ENGINE_LSFG) fge_forget_targets();
}

void vkp_framegen_queue_drop(void) {
    g_t2_active = 0;
    g_direct_lent_img = VK_NULL_HANDLE;
    if (g_engine_ok) fge_lsfg_npu_queue_drop();
}

int vkp_framegen_answer_fd(void) { return fge_lsfg_npu_answer_fd(); }

/* On the compute DSP path vkp_framegen_run queues the frame or leaves the previous one in the scene image. The picture to
 * show as the real frame is never the game's own buffer. */
int vkp_framegen_late_real(void) { return g_engine_ok && fge_lsfg_npu_active(); }

void vkp_framegen_idle(void) {
    /* A probe is over before releasing and reopening the engine would pay off. */
    if (g_engine_ok && !fg_hold_probing(&g_hold, now_ns())) fge_idle();
}

/* Holding before the chain is built would move that build, seconds long, to the middle of the game. */
static int engine_built(void) {
    const int kind = atomic_load(&g_kind);
    return g_engine_ok && g_engine_kind == kind && g_built_w && g_built_flow_gen == atomic_load(&g_flow_gen) &&
           (kind != VKP_FG_ENGINE_LSFG || g_engine_cache_gen == atomic_load(&g_cache_gen));
}

void vkp_framegen_pace(void) {
    const int fixed = vkp_framegen_armed() && !atomic_load(&g_target) && engine_built();
    int held = 0;
    enum fg_hold_event event = FG_HOLD_UNCHANGED;
    if (atomic_exchange(&g_hold_restart, 0) || !fixed) fg_hold_reset(&g_hold);
    if (fixed)
        held = fg_hold_update(&g_hold, now_ns(), droiddeck_game_frames(), droiddeck_output_refresh_mhz(),
                              (uint32_t)atomic_load(&g_mult), &event);
    if (event == FG_HOLD_PROBE_FAILED)
        FGLOG("frame generation stays on: the game delivered %.1f fps in a probe; next probe in %d s or later",
              g_hold.rate_mhz / 1000.0, (int)((g_hold.probe_due_ns - now_ns()) / 1000000000LL));
    else if (event != FG_HOLD_UNCHANGED)
        FGLOG("frame generation %s: the game delivers %.1f fps on a %.1f Hz panel",
              event == FG_HOLD_HELD ? "held" : "resumes", g_hold.rate_mhz / 1000.0, g_hold.refresh_mhz / 1000.0);
    const int resumed = atomic_exchange(&g_held, held) && !held;
    if (resumed) g_history_stale = 1;
    /* A failed probe is too short to disturb the rates and the pacer. */
    if (resumed && event != FG_HOLD_PROBE_FAILED) {
        g_window_start_ns = 0;
        g_presented_rate = g_source_rate = 0.0f;
        fge_pacer_reset();
    }
}

void vkp_framegen_presented(int generated) {
    fge_frame_done();
    vkp_framegen_queue_shown(generated);
}

void vkp_framegen_queue_shown(int generated) {
    if (generated < 0) generated = 0;
    int64_t now = now_ns();
    if (!g_window_start_ns) { g_window_start_ns = now; g_present_accum = 0; g_source_accum = 0; }
    g_present_accum += (uint32_t)generated + 1u;
    g_source_accum += 1u;
    if (generated) {
        atomic_fetch_add(&g_stat_generated, (unsigned)generated);
        g_total_generated += (uint64_t)generated;
    }
    float elapsed = (float)(now - g_window_start_ns) / 1e9f;
    if (elapsed < 0.5f) return;
    float rate = (float)g_present_accum / elapsed, src = (float)g_source_accum / elapsed;
    g_presented_rate = g_presented_rate > 0.0f ? g_presented_rate + (rate - g_presented_rate) * 0.25f : rate;
    g_source_rate = g_source_rate > 0.0f ? g_source_rate + (src - g_source_rate) * 0.25f : src;
    g_window_start_ns = now;
    g_present_accum = 0;
    g_source_accum = 0;
}
