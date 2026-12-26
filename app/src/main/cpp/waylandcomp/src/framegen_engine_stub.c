#include "framegen_engine.h"

const void *fge_probe(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkFormat ring_fmt) {
    (void)gipa; (void)inst; (void)pd; (void)ring_fmt;
    return NULL;
}
void fge_device_ready(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkDevice dev, VkQueue queue, uint32_t qfam, int features_enabled) {
    (void)gipa; (void)inst; (void)pd; (void)dev; (void)queue; (void)qfam; (void)features_enabled;
}
void fge_device_lost(void) {}
void fge_timing_submitted(void) {}
void fge_timing_completed(void) {}
void fge_timing_aborted(void) {}
void zfg_discard_history_update(void) {}
void zfg_commit_history_update(void) {}
int fge_caps_ok(int kind) { (void)kind; return 0; }
const char *fge_caps_reason(int kind) { (void)kind; return "frame-generation engines not built into this compositor"; }
int fge_format_ok(int kind, VkFormat fmt) { (void)kind; (void)fmt; return 0; }
int fge_engine_available(int kind) { (void)kind; return 0; }
int fge_start(int kind, const char *cache_path) { (void)kind; (void)cache_path; return -1; }
void fge_stop(void) {}
int fge_unavailable(void) { return 1; }
int fge_configure(uint32_t multiplier, uint32_t target_fps, float flow_scale, float refresh_hz, int model,
                  int perf_preset) {
    (void)multiplier; (void)target_fps; (void)flow_scale; (void)refresh_hz; (void)model; (void)perf_preset;
    return 0;
}
int fge_prepare(uint32_t w, uint32_t h, VkFormat fmt) { (void)w; (void)h; (void)fmt; return 0; }
uint32_t fge_plan(uint32_t capacity, uint64_t source_frames, float presented_rate) {
    (void)capacity; (void)source_frames; (void)presented_rate; return 0;
}
int fge_process(VkCommandBuffer cmd, VkImage source, VkImageView source_view, uint32_t w, uint32_t h,
                VkFormat fmt, uint64_t sequence, uint32_t gens) {
    (void)cmd; (void)source; (void)source_view; (void)w; (void)h; (void)fmt; (void)sequence; (void)gens;
    return 0;
}
int fge_generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
                 uint32_t w, uint32_t h) {
    (void)cmd; (void)g; (void)count; (void)img; (void)view; (void)w; (void)h;
    return 0;
}
void fge_forget_targets(void) {}
void fge_set_layer_timing(int layer) { (void)layer; }
void fge_set_phases(const float *phases, uint32_t count) { (void)phases; (void)count; }
float fge_phase(uint32_t index, uint32_t count) { return (float)(index + 1) / (float)(count + 1); }
uint32_t fge_pacer_plan(uint32_t multiplier, int64_t period_ns, int64_t vsync_ns, int64_t issue_ns, uint32_t max_generated,
                        int64_t *present_ns, float *phases) {
    (void)multiplier; (void)period_ns; (void)vsync_ns; (void)issue_ns; (void)max_generated; (void)present_ns; (void)phases;
    return 0;
}
void fge_pacer_completed(int64_t issue_ns, int64_t done_ns) { (void)issue_ns; (void)done_ns; }
void fge_pacer_shown(int64_t planned_ns, int64_t shown_ns) { (void)planned_ns; (void)shown_ns; }
void fge_pacer_reset(void) {}
void fge_configure_lsfg_npu(int on, const char *dsp_dir, const char *params_dir) {
    (void)on; (void)dsp_dir; (void)params_dir;
}
void fge_configure_npu_fg(const char *data_dir, const char *graph_path, const char *arch, int system_runtime) {
    (void)data_dir; (void)graph_path; (void)arch; (void)system_runtime;
}
int fge_lsfg_npu_active(void) { return 0; }
uint32_t fge_lsfg_npu_frame(VkCommandBuffer cmd, VkImage source, uint32_t planned, const VkImage *images,
                            const VkImageView *views, uint32_t capacity, uint32_t serial) {
    (void)cmd; (void)source; (void)planned; (void)images; (void)views; (void)capacity; (void)serial;
    return 0;
}
int fge_lsfg_npu_queues(void) { return 0; }
VkImage fge_lsfg_npu_queued_image(uint32_t w, uint32_t h, VkFormat fmt) {
    (void)w; (void)h; (void)fmt; return VK_NULL_HANDLE;
}
int fge_lsfg_npu_queue_ready(int make_room) { (void)make_room; return 0; }
int fge_lsfg_npu_queue_peek(int make_room, uint32_t *w, uint32_t *h, uint32_t *ngen) {
    (void)make_room; (void)w; (void)h; (void)ngen; return 0;
}
uint32_t fge_lsfg_npu_queue_out(VkCommandBuffer cmd, const VkImage *images, const VkImageView *views, uint32_t capacity,
                                VkImage *real, uint32_t *w, uint32_t *h) {
    (void)cmd; (void)images; (void)views; (void)capacity; (void)real; (void)w; (void)h;
    return 0;
}
void fge_lsfg_npu_queue_drop(void) {}
int fge_lsfg_npu_answer_fd(void) { return -1; }
void fge_lsfg_npu_set_t2_callbacks(const fge_t2_callbacks *cb) { (void)cb; }
void fge_lsfg_npu_set_hud_hold(int on) { (void)on; }
void fge_lsfg_npu_t2_set_rot(int rot) { (void)rot; }
int fge_lsfg_npu_t2_supported(uint32_t w, uint32_t h) { (void)w; (void)h; return 0; }
int fge_lsfg_npu_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, uint32_t w, uint32_t h,
                           uint32_t planned, uint32_t serial) {
    (void)in; (void)gpu_fence; (void)w; (void)h; (void)planned; (void)serial; return 0;
}
int fge_lsfg_npu_t2_take(int make_room, fge_t2_done *out) { (void)make_room; (void)out; return 0; }
void fge_lsfg_npu_t2_forget_fd(int fd) { (void)fd; }
void fge_frame_done(void) {}
void fge_idle(void) {}
void fge_pacer_last(uint32_t *skipped, int *held) { *skipped = 0; *held = 0; }
void fge_telemetry(float *accepted, float *source_rate, float *thermal) {
    *accepted = 0.0f; *source_rate = 0.0f; *thermal = -1.0f;
}
const char *fge_engine_name(int kind) { return kind == 2 ? "ZeroFG" : kind == 1 ? "DD-FG Native" : "LSFG Native"; }
const char *fge_build_info(void) { return "stub"; }
