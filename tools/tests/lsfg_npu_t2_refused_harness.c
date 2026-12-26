/* framegen_bridge.c as it is, with the engine and the presenter replaced by counters: what a Tier 2 check that
 * refuses a size does on each frame, and what it leaves for the Tier 1 frame that follows it. */
#include <assert.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include "framegen_bridge.c"

#define RGBA8 VK_FORMAT_R8G8B8A8_UNORM
#define FRAMES 600

/* ---- the engine ---- */
static struct counts {
    int engine;             /* every call into the engine */
    int start, configure, prepare, rebuilt, frame, queued_image, t2_rot, t2_asked, t2_submit, t2_other, forget;
    int lines;              /* droiddeck_log */
    int images;             /* generation ring images made */
    int generated;          /* frames Tier 1 generated */
} n;
static uint32_t eng_mult, eng_w, eng_h, eng_frame_capacity, eng_frame_planned;
static int eng_npu, eng_rot = -1, eng_started;
static uint32_t admit_w = 1280, admit_h = 720;
static char said_text[4096];      /* the log lines of the frame in hand */
static const char *prop;
static int images_alive;
static unsigned switch_during_configure;
static int refuse_configure;

const void *fge_probe(PFN_vkGetInstanceProcAddr g, VkInstance i, VkPhysicalDevice p, VkFormat f) {
    (void)g; (void)i; (void)p; (void)f; n.engine++; return NULL;
}
void fge_device_lost(void) { n.engine++; eng_started = 0; }
void fge_device_ready(PFN_vkGetInstanceProcAddr g, VkInstance i, VkPhysicalDevice p, VkDevice d, VkQueue q, uint32_t f,
                      int e) {
    (void)g; (void)i; (void)p; (void)d; (void)q; (void)f; (void)e; n.engine++;
}
int fge_caps_ok(int kind) { (void)kind; return 1; }
const char *fge_caps_reason(int kind) { (void)kind; return ""; }
int fge_format_ok(int kind, VkFormat fmt) { (void)kind; (void)fmt; n.engine++; return 1; }
int fge_engine_available(int kind) { (void)kind; n.engine++; return 1; }
int fge_start(int kind, const char *cache_path) {
    assert(kind == VKP_FG_ENGINE_LSFG && cache_path);
    n.engine++; n.start++; eng_started = 1; eng_w = eng_h = 0; eng_rot = -1;
    return 0;
}
void fge_stop(void) { n.engine++; eng_started = 0; }
int fge_unavailable(void) { n.engine++; return 0; }
int fge_configure(uint32_t multiplier, uint32_t target_fps, float flow_scale, float refresh_hz, int model, int preset) {
    (void)target_fps; (void)flow_scale; (void)refresh_hz; (void)model; (void)preset;
    n.engine++; n.configure++; eng_mult = multiplier;
    if (switch_during_configure) {
        vkp_framegen_set_lsfg_game(switch_during_configure);
        switch_during_configure = 0;
    }
    return !refuse_configure;
}
int fge_prepare(uint32_t w, uint32_t h, VkFormat fmt) {
    assert(eng_started && fmt == RGBA8);
    n.engine++; n.prepare++;
    if (eng_w != w || eng_h != h) { n.rebuilt++; eng_w = w; eng_h = h; }
    return 1;
}
uint32_t fge_plan(uint32_t capacity, uint64_t source_frames, float presented_rate) {
    (void)source_frames; (void)presented_rate; n.engine++;
    return capacity < eng_mult - 1 ? capacity : eng_mult - 1;
}
int fge_process(VkCommandBuffer c, VkImage s, VkImageView v, uint32_t w, uint32_t h, VkFormat f, uint64_t q, uint32_t g) {
    (void)c; (void)s; (void)v; (void)w; (void)h; (void)f; (void)q; (void)g; assert(!"the NPU path does not draw here");
    return 0;
}
int fge_generate(VkCommandBuffer c, uint32_t g, uint32_t k, VkImage i, VkImageView v, uint32_t w, uint32_t h) {
    (void)c; (void)g; (void)k; (void)i; (void)v; (void)w; (void)h; assert(!"the NPU path does not draw here");
    return 0;
}
void fge_forget_targets(void) { n.engine++; n.forget++; }
void fge_timing_submitted(void) { n.engine++; }
void fge_timing_completed(void) { n.engine++; }
void fge_timing_aborted(void) { n.engine++; }
void fge_set_layer_timing(int layer) { (void)layer; n.engine++; }
void fge_set_phases(const float *phases, uint32_t count) { (void)phases; (void)count; n.engine++; }
float fge_phase(uint32_t index, uint32_t count) { (void)index; (void)count; n.engine++; return 0.5f; }
uint32_t fge_pacer_plan(uint32_t m, int64_t p, int64_t v, int64_t i, uint32_t g, int64_t *at, float *ph) {
    (void)m; (void)p; (void)v; (void)i; (void)g; (void)at; (void)ph; n.engine++; return 0;
}
void fge_pacer_completed(int64_t issue_ns, int64_t done_ns) { (void)issue_ns; (void)done_ns; n.engine++; }
void fge_pacer_last(uint32_t *skipped, int *held) { *skipped = 0; *held = 0; }
void fge_pacer_shown(int64_t planned_ns, int64_t shown_ns) { (void)planned_ns; (void)shown_ns; n.engine++; }
void fge_pacer_reset(void) { n.engine++; }
void fge_telemetry(float *a, float *s, float *t) { (void)a; (void)s; (void)t; n.engine++; }
void fge_configure_npu_fg(const char *data_dir, const char *graph_path, const char *arch, int system_runtime) {
    (void)data_dir; (void)graph_path; (void)arch; (void)system_runtime; n.engine++;
}
void fge_configure_lsfg_npu(int on, const char *dsp_dir, const char *params_dir) {
    assert(!on || (dsp_dir && params_dir));
    n.engine++; eng_npu = on;
}
int fge_lsfg_npu_active(void) { n.engine++; return eng_started && eng_npu; }
uint32_t fge_lsfg_npu_frame(VkCommandBuffer cmd, VkImage source, uint32_t planned, const VkImage *images,
                            const VkImageView *views, uint32_t capacity, uint32_t serial) {
    (void)cmd; (void)serial;
    assert(source && capacity <= VKP_FG_MAX_GENERATIONS && planned <= capacity);
    for (uint32_t g = 0; g < capacity; g++) assert(images[g] && views[g]);
    n.engine++; n.frame++; eng_frame_capacity = capacity; eng_frame_planned = planned;
    return planned;
}
int fge_lsfg_npu_queues(void) { n.engine++; return 1; }
static struct VkImage_T *const LENT = (struct VkImage_T *)(uintptr_t)0x7e57;
VkImage fge_lsfg_npu_queued_image(uint32_t w, uint32_t h, VkFormat fmt) {
    assert(w == eng_w && h == eng_h && fmt == RGBA8);
    n.engine++; n.queued_image++;
    return (VkImage)LENT;
}
int fge_lsfg_npu_queue_ready(int make_room) { (void)make_room; n.engine++; return 0; }
int fge_lsfg_npu_queue_peek(int make_room, uint32_t *w, uint32_t *h, uint32_t *ngen) {
    (void)make_room; (void)w; (void)h; (void)ngen; n.engine++; return 0;
}
uint32_t fge_lsfg_npu_queue_out(VkCommandBuffer c, const VkImage *i, const VkImageView *v, uint32_t cap, VkImage *real,
                                uint32_t *w, uint32_t *h) {
    (void)c; (void)i; (void)v; (void)cap; (void)real; (void)w; (void)h; n.engine++; return 0;
}
void fge_lsfg_npu_queue_drop(void) { n.engine++; n.t2_other++; }
int fge_lsfg_npu_answer_fd(void) { n.engine++; return -1; }
void fge_lsfg_npu_set_t2_callbacks(const fge_t2_callbacks *cb) { (void)cb; n.engine++; n.t2_other++; }
void fge_lsfg_npu_set_hud_hold(int on) { (void)on; n.engine++; }
void fge_lsfg_npu_t2_set_rot(int rot) { n.engine++; n.t2_rot++; eng_rot = rot; }
/* The engine's own check asks for a chain of this size, and for the rotation to have been said first. */
int fge_lsfg_npu_t2_supported(uint32_t w, uint32_t h) {
    assert(eng_started && eng_npu && w == eng_w && h == eng_h && eng_rot >= 0);
    n.engine++; n.t2_asked++;
    return (uint64_t)w * h <= (uint64_t)admit_w * admit_h;
}
int fge_lsfg_npu_t2_submit(const fge_t2_buf *in, VkFence fence, uint32_t w, uint32_t h, uint32_t planned, uint32_t serial) {
    (void)in; (void)fence; (void)planned; (void)serial;
    assert(w == eng_w && h == eng_h);
    n.engine++; n.t2_submit++;
    return 1;
}
int fge_lsfg_npu_t2_take(int make_room, fge_t2_done *out) { (void)make_room; (void)out; n.engine++; n.t2_other++; return 0; }
void fge_lsfg_npu_t2_forget_fd(int fd) { (void)fd; n.engine++; n.t2_other++; }
void fge_frame_done(void) { n.engine++; }
void fge_idle(void) { n.engine++; }
const char *fge_engine_name(int kind) { (void)kind; return "LSFG Native"; }
const char *fge_build_info(void) { return "harness"; }

/* ---- the presenter, the log, the GPU ---- */
int vkp_queue_supported(void) { return 1; }
int vkp_completion_unknown(void) { return 0; }
int vkp_framegen_wait_idle(void) { return 1; }
void vkp_effects_forget_image(VkImage img) { (void)img; }
int vkp_take_split_failure(void) { return 0; }
VkImageView vkp_effects_framegen_image_view(VkImage img, int w, int h, VkFormat fmt) {
    (void)img; (void)w; (void)h; (void)fmt; return VK_NULL_HANDLE;
}
void sc_layer_timeline(int64_t *present_ns, int64_t *period_ns) { *present_ns = 0; *period_ns = 0; }
uint64_t droiddeck_game_frames(void) { return 0; }
uint32_t droiddeck_output_refresh_mhz(void) { return 60000; }
void droiddeck_log(const char *tag, const char *fmt, ...) {
    va_list ap;
    const size_t at = strlen(said_text);
    (void)tag;
    va_start(ap, fmt);
    vsnprintf(said_text + at, sizeof(said_text) - at - 1, fmt, ap);
    va_end(ap);
    if (getenv("T2_REFUSED_LOG")) fprintf(stderr, "log: %s\n", said_text + at);
    strcat(said_text, "\n");
    n.lines++;
}
static int said(const char *what) { return strstr(said_text, what) != NULL; }
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }
int __system_property_get(const char *name, char *value) {
    assert(!strcmp(name, "debug.droiddeck.lsfg.tier2"));
    strcpy(value, prop ? prop : "");
    return (int)strlen(value);
}

/* ---- the size the presenter names for the Tier 2 check ----
 * vkp_pass_t2_size and upscale_after_generation as vk_present.c has them (the test copies both from the source into
 * t2_size_source.c), on a 1920x1080 screen that fits the scene into it. The screen effects are those effects_chain.c
 * reports for an upscaling filter alone (scaling mode 4, no sharpening, no other effect). */
static int g_dev_state = 1;
static struct { float kx, ky; } g_map;
int vkp_update_map(int scene_w, int scene_h) {
    const float kx = 1920.0f / (float)scene_w, ky = 1080.0f / (float)scene_h;
    g_map.kx = g_map.ky = kx < ky ? kx : ky;
    return 0;
}
int vkp_effects_active(void) { return 1; }
int vkp_effects_upscaling(void) { return 1; }
int vkp_effects_sharpening(void) { return 1; }
int vkp_effects_postprocessing(void) { return 0; }
int vkp_effects_light_upscaler(void) { return 0; }
/* Upscale order Auto: the rule for LSFG on the NPU decides, as before the setting existed. */
int vkp_effects_framegen_order(void) { return 0; }
int vkp_effects_prepare_generated(int in_w, int in_h, int out_w, int out_h) {
    (void)in_w; (void)in_h; (void)out_w; (void)out_h; return 1;
}
/* No source draw: the game's picture fills the scene, so the input is the scene's own size. */
static int effects_source_draw(int scene_w, int scene_h, const struct vkp_draw *draws, int count, struct vkp_draw *out) {
    (void)scene_w; (void)scene_h; (void)draws; (void)count; (void)out; return 0;
}
#include "t2_size_source.c"

struct vk_api g_vk;
static VkResult create_image(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *img) {
    (void)d; (void)ci; (void)a;
    n.images++; images_alive++;
    *img = (VkImage)(uintptr_t)(0x1000 + n.images);
    return VK_SUCCESS;
}
static void destroy_image(VkDevice d, VkImage img, const VkAllocationCallbacks *a) { (void)d; (void)img; (void)a; images_alive--; }
static VkResult create_view(VkDevice d, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *a, VkImageView *v) {
    (void)d; (void)a;
    *v = (VkImageView)(uintptr_t)((uintptr_t)ci->image + 0x100000);
    return VK_SUCCESS;
}
static void destroy_view(VkDevice d, VkImageView v, const VkAllocationCallbacks *a) { (void)d; (void)v; (void)a; }
static void image_requirements(VkDevice d, VkImage img, VkMemoryRequirements *req) {
    (void)d; (void)img;
    *req = (VkMemoryRequirements){.size = 4096, .alignment = 4096, .memoryTypeBits = 1};
}
static VkResult allocate(VkDevice d, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *mem) {
    (void)d; (void)ai; (void)a;
    *mem = (VkDeviceMemory)(uintptr_t)0x2000;
    return VK_SUCCESS;
}
static void free_memory(VkDevice d, VkDeviceMemory mem, const VkAllocationCallbacks *a) { (void)d; (void)mem; (void)a; }
static VkResult bind(VkDevice d, VkImage img, VkDeviceMemory mem, VkDeviceSize at) {
    (void)d; (void)img; (void)mem; (void)at;
    return VK_SUCCESS;
}
static void barrier(VkCommandBuffer cmd, VkPipelineStageFlags src, VkPipelineStageFlags dst, VkDependencyFlags flags,
                    uint32_t nm, const VkMemoryBarrier *m, uint32_t nbuf, const VkBufferMemoryBarrier *b, uint32_t ni,
                    const VkImageMemoryBarrier *i) {
    (void)cmd; (void)src; (void)dst; (void)flags; (void)nm; (void)m; (void)nbuf; (void)b; (void)ni; (void)i;
}
static PFN_vkVoidFunction device_proc(VkDevice dev, const char *name) {
    (void)dev;
    if (!strcmp(name, "vkCreateImage")) return (PFN_vkVoidFunction)create_image;
    if (!strcmp(name, "vkDestroyImage")) return (PFN_vkVoidFunction)destroy_image;
    if (!strcmp(name, "vkCreateImageView")) return (PFN_vkVoidFunction)create_view;
    if (!strcmp(name, "vkDestroyImageView")) return (PFN_vkVoidFunction)destroy_view;
    if (!strcmp(name, "vkGetImageMemoryRequirements")) return (PFN_vkVoidFunction)image_requirements;
    if (!strcmp(name, "vkAllocateMemory")) return (PFN_vkVoidFunction)allocate;
    if (!strcmp(name, "vkFreeMemory")) return (PFN_vkVoidFunction)free_memory;
    if (!strcmp(name, "vkBindImageMemory")) return (PFN_vkVoidFunction)bind;
    if (!strcmp(name, "vkCmdPipelineBarrier")) return (PFN_vkVoidFunction)barrier;
    return NULL;
}
static void memory_properties(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *props) {
    (void)pd;
    memset(props, 0, sizeof(*props));
    props->memoryTypeCount = 1;
    props->memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
}

/* ---- one composed frame, in the order sc_layer.c and vk_present.c ask ---- */
static struct VkImage_T *const SCENE = (struct VkImage_T *)(uintptr_t)0x5ce7e;
static struct VkCommandBuffer_T *const CMD = (struct VkCommandBuffer_T *)(uintptr_t)0xc0de;

struct frame {
    int tier2;              /* the check admitted the size and the frame went to Tier 2 */
    int lent;               /* Tier 1 drew into the engine's own image */
    int gens;               /* generated frames Tier 1 handed back */
    struct counts check;    /* what vkp_framegen_t2_set_rot and vkp_framegen_t2_supported did */
    struct counts tier1;    /* what the Tier 1 frame after them did */
};

static struct counts since(struct counts before) {
    struct counts d = n;
    int *a = (int *)&d;
    const int *b = (const int *)&before;
    for (size_t i = 0; i < sizeof(d) / sizeof(int); i++) a[i] -= b[i];
    return d;
}

static void add(struct counts *sum, struct counts more) {
    int *a = (int *)sum;
    const int *b = (const int *)&more;
    for (size_t i = 0; i < sizeof(*sum) / sizeof(int); i++) a[i] += b[i];
}

/* t2_w x t2_h is the size the presenter names for Tier 2 (vkp_pass_t2_size), w x h the picture Tier 1 is handed. */
static struct frame frame_sized(int t2_w, int t2_h, int w, int h) {
    struct frame f = {0};
    VkImage gens[VKP_FG_MAX_GENERATIONS] = {0};
    struct counts at = n;
    said_text[0] = 0;
    vkp_framegen_t2_set_rot(0);
    f.tier2 = vkp_framegen_t2_supported(t2_w, t2_h);
    f.check = since(at);
    assert(g_direct_lent_img == VK_NULL_HANDLE);
    if (f.tier2) {
        const fge_t2_buf in = {.fd = 3, .stride = (uint32_t)w * 4, .size = (uint32_t)w * 4 * (uint32_t)h, .slot_id = 0};
        assert(vkp_framegen_t2_submit(&in, VK_NULL_HANDLE, w, h));
        return f;
    }
    at = n;
    VkImage scene = vkp_framegen_queued_image(w, h, RGBA8);
    f.lent = scene != VK_NULL_HANDLE;
    f.gens = vkp_framegen_run(CMD, f.lent ? scene : (VkImage)SCENE, VK_NULL_HANDLE, w, h, RGBA8, gens);
    n.generated += f.gens;
    f.tier1 = since(at);
    for (int g = 0; g < f.gens; g++) assert(gens[g] == g_ring[g].img);
    return f;
}

static struct frame frame(int w, int h) { return frame_sized(w, h, w, h); }

/* debug.droiddeck.lsfg.tier2 is read when frame generation is turned on: "0" turns Tier 2 off, anything else (not set
 * included) tries it. */
static void start(int multiplier, const char *property) {
    g_vk.GetDeviceProcAddr = device_proc;
    g_vk.GetPhysicalDeviceMemoryProperties = memory_properties;
    vkp_framegen_device_ready((VkDevice)(uintptr_t)0xd0, (VkQueue)(uintptr_t)0xd1, 0, 1);
    vkp_framegen_set_engine(VKP_FG_ENGINE_LSFG);
    vkp_framegen_set_lsfg_cache_path("/cache");
    vkp_framegen_set_lsfg_npu(1, "/dsp", "/params");
    vkp_framegen_set_tuning(0.8f, 120.0f);
    prop = property;
    vkp_framegen_set_armed(1, multiplier, 0);
}

/* Frame generation turned off and on again with the property as given. */
static void rearm(int multiplier, const char *property) {
    vkp_framegen_set_armed(0, multiplier, 0);
    prop = property;
    vkp_framegen_set_armed(1, multiplier, 0);
}

static void print_counts(const char *what, struct counts c, int frames) {
    printf("%s: %d frames, engine calls %d (rotation %d, check %d, prepare %d, configure %d, start %d), chains rebuilt %d, "
           "ring images made %d, log lines %d, frames generated %d\n", what, frames, c.engine, c.t2_rot, c.t2_asked,
           c.prepare, c.configure, c.start, c.rebuilt, c.images, c.lines, c.generated);
}

/* What Tier 1 does on a frame of its own once it runs, the same whether a refused check came before it or none did. */
static void assert_tier1_frame(struct frame f, int multiplier, int lent) {
    assert(!f.tier2 && f.lent == lent && f.gens == multiplier - 1);
    assert(f.tier1.frame == 1 && eng_frame_planned == (uint32_t)(multiplier - 1));
    assert(f.tier1.prepare == (lent ? 0 : 1) && f.tier1.rebuilt == 0 && f.tier1.configure == 0 && f.tier1.start == 0);
    assert(f.tier1.images == 0 && f.tier1.lines == 0);
    assert(f.tier1.t2_rot == 0 && f.tier1.t2_asked == 0 && f.tier1.t2_submit == 0 && f.tier1.t2_other == 0);
}

/* A size the check refuses, frame after frame, with Tier 1 running behind it. */
static int refused(void) {
    start(3, NULL);

    /* The first frame: the check starts the engine, configures it and builds the chain, and is refused. Tier 1 then
     * makes its ring and shows that frame as it is, as it does on its first frame without Tier 2. */
    struct frame f = frame(1920, 1080);
    assert(!f.tier2 && !f.lent && f.gens == 0);
    assert(f.check.start == 1 && f.check.configure == 1 && f.check.prepare == 1 && f.check.rebuilt == 1);
    assert(f.check.t2_asked == 1 && f.check.lines == 2 && said("engine ready"));
    assert(said("Tier 2 on (debug.droiddeck.lsfg.tier2=0 turns it off)"));
    assert(eng_mult == 3 && f.tier1.images == 2 && f.tier1.rebuilt == 0 && f.tier1.configure == 0);
    assert(g_ring_n == 2 && g_ring_w == 1920 && g_ring_h == 1080);
    assert(f.tier1.lines == 2 && said("armed") && said("catches up at 1920x1080"));
    f = frame(1920, 1080);
    assert(f.gens == 2 && f.lent && f.check.lines == 0 && f.tier1.lines == 1 && said("generating: LSFG Native x3"));

    /* Every frame after it. */
    struct counts check = {0}, tier1 = {0};
    for (int i = 0; i < FRAMES; i++) {
        f = frame(1920, 1080);
        assert_tier1_frame(f, 3, 1);
        assert(eng_frame_capacity == 2);
        assert(f.check.prepare == 0 && f.check.rebuilt == 0 && f.check.configure == 0 && f.check.start == 0);
        assert(f.check.images == 0 && f.check.lines == 0 && f.check.forget == 0);
        assert(f.check.t2_submit == 0 && f.check.t2_other == 0 && f.check.frame == 0 && f.check.queued_image == 0);
        assert(f.check.engine == f.check.t2_rot + f.check.t2_asked);
        add(&check, f.check);
        add(&tier1, f.tier1);
    }
    print_counts("refused check", check, FRAMES);
    print_counts("tier 1 behind a refused check", tier1, FRAMES);
    assert(!g_t2_active && g_ring_n == 2 && images_alive == 2 && n.t2_submit == 0 && n.t2_other == 0);

    /* A larger multiplier: the check takes the change and hands it to the engine once. Tier 1 is lent nothing until a
     * frame it drew itself has grown the ring, shows that one frame as it is, and then generates three. */
    vkp_framegen_set_armed(1, 4, 0);
    f = frame(1920, 1080);
    assert(!f.tier2 && !f.lent && f.gens == 0);
    assert(f.check.configure == 1 && eng_mult == 4 && f.tier1.configure == 0 && f.tier1.queued_image == 0);
    assert(f.tier1.images == 3 && g_ring_n == 3 && images_alive == 3 && f.tier1.rebuilt == 0);
    assert(f.check.lines == 0 && f.tier1.lines == 2 && said("now x4") && said("catches up at 1920x1080"));
    for (int i = 0; i < 4; i++) {
        f = frame(1920, 1080);
        assert_tier1_frame(f, 4, 1);
        assert(eng_frame_capacity == 3 && f.check.configure == 0);
    }

    /* A smaller one: taken by the check the same way. Tier 1 alone would draw the next frame itself and make its ring
     * again at one image (the case with Tier 2 off); behind the check its frames stay lent, the ring stays at three and
     * the engine plans one. */
    vkp_framegen_set_armed(1, 2, 0);
    f = frame(1920, 1080);
    assert(f.check.configure == 1 && eng_mult == 2 && f.tier1.configure == 0 && f.tier1.lines == 1 && said("now x2"));
    assert(f.lent && f.gens == 1 && f.tier1.images == 0 && f.tier1.prepare == 0);
    f = frame(1920, 1080);
    assert_tier1_frame(f, 2, 1);
    assert(eng_frame_capacity == 3 && g_ring_n == 3 && images_alive == 3);

    /* A size the engine admits is admitted on its first frame: one chain, no ring, nothing asked of Tier 1. */
    f = frame(1280, 720);
    assert(f.tier2 && f.check.prepare == 1 && f.check.rebuilt == 1 && f.check.t2_asked == 1 && f.check.images == 0);
    assert(g_t2_active && n.t2_submit == 1);
    for (int i = 0; i < 4; i++) {
        f = frame(1280, 720);
        assert(f.tier2 && f.check.prepare == 0 && f.check.rebuilt == 0 && f.check.t2_asked == 1 && f.check.lines == 0);
    }

    /* Back at the refused size (sc_layer.c drops what Tier 2 had on its way first): asked at once, refused at once,
     * and Tier 1 generates on that same frame into the ring it kept. */
    vkp_framegen_queue_drop();
    f = frame(1920, 1080);
    assert(!f.tier2 && f.check.prepare == 1 && f.check.rebuilt == 1 && f.check.t2_asked == 1 && !g_t2_active);
    assert(f.lent && f.gens == 1 && f.tier1.images == 0 && f.tier1.prepare == 0 && g_ring_n == 3);
    f = frame(1920, 1080);
    assert_tier1_frame(f, 2, 1);
    f = frame(1280, 720);
    assert(f.tier2 && f.check.t2_asked == 1);
    return 0;
}

/* Tier 2 off, and the property that turns it off, read only when frame generation is turned on. */
static int off(void) {
    start(3, "0");

    /* Off: the check asks the engine nothing and says so once; Tier 1 starts the engine and does all of it. */
    struct frame f = frame(1280, 720);
    assert(!f.tier2 && f.check.engine == 0 && f.check.lines == 1);
    assert(said("Tier 2 off (debug.droiddeck.lsfg.tier2=0; anything else turns it on from the next time"));
    assert(f.tier1.start == 1 && f.tier1.prepare == 1 && f.tier1.images == 2 && f.gens == 0);
    f = frame(1280, 720);
    assert(f.gens == 2 && f.lent && f.check.engine == 0 && f.check.lines == 0);
    struct counts check = {0}, tier1 = {0};
    for (int i = 0; i < FRAMES; i++) {
        f = frame(1280, 720);
        assert_tier1_frame(f, 3, 1);
        add(&check, f.check);
        add(&tier1, f.tier1);
    }
    print_counts("check with tier 2 off", check, FRAMES);
    print_counts("tier 1 with tier 2 off", tier1, FRAMES);
    assert(check.engine == 0 && check.lines == 0);

    /* A change of the multiplier with Tier 2 off is Tier 1's to take, on a frame it draws itself. */
    vkp_framegen_set_armed(1, 4, 0);
    f = frame(1280, 720);
    assert(f.check.engine == 0 && f.tier1.configure == 1 && eng_mult == 4 && !f.lent && g_ring_n == 3);
    vkp_framegen_set_armed(1, 2, 0);
    f = frame(1280, 720);
    assert(f.check.engine == 0 && f.tier1.configure == 1 && eng_mult == 2 && !f.lent && g_ring_n == 1 && images_alive == 1);

    /* The property cleared while frame generation runs changes nothing until it is turned on again. */
    prop = NULL;
    for (int i = 0; i < 4; i++) {
        f = frame(1280, 720);
        assert(!f.tier2 && f.check.engine == 0 && f.check.lines == 0);
    }

    /* Turned on again with the property not set: admitted on the next frame, said once. */
    rearm(2, NULL);
    f = frame(1280, 720);
    assert(f.tier2 && f.check.lines == 1 && said("Tier 2 on (debug.droiddeck.lsfg.tier2=0 turns it off)"));
    f = frame(1280, 720);
    assert(f.tier2 && f.check.lines == 0);

    /* Set to 0 while it runs: still on. Turned on again with it at 0: off. Empty or any other value: on. */
    prop = "0";
    f = frame(1280, 720);
    assert(f.tier2 && f.check.lines == 0);
    vkp_framegen_queue_drop();
    rearm(2, "0");
    f = frame(1280, 720);
    assert(!f.tier2 && f.check.engine == 0 && f.check.lines == 1 && said("Tier 2 off (debug.droiddeck.lsfg.tier2=0;"));
    vkp_framegen_queue_drop();
    rearm(2, "");
    f = frame(1280, 720);
    assert(f.tier2 && f.check.lines == 1);
    vkp_framegen_queue_drop();
    rearm(2, "1");
    f = frame(1280, 720);
    assert(f.tier2 && f.check.lines == 1);
    return 0;
}

/* The bridge builds one chain, at the size of whoever asked last. Handed one size for the Tier 2 check and another for
 * Tier 1's picture, a refused check and Tier 1 rebuild it in turn on every frame, and no frame is generated: the
 * presenter has to name the same size for both. Without the check (Tier 2 off) Tier 1 is alone and generates. */
static int two_sizes(void) {
    start(2, NULL);
    admit_w = admit_h = 0;
    struct frame f = frame_sized(1920, 1080, 2560, 1440);
    struct counts check = {0}, tier1 = {0};
    for (int i = 0; i < FRAMES; i++) {
        f = frame_sized(1920, 1080, 2560, 1440);
        assert(!f.tier2 && !f.lent && f.gens == 0 && said("catches up at 2560x1440"));
        assert(f.check.rebuilt == 1 && f.tier1.rebuilt == 1 && f.tier1.lines == 1 && f.tier1.frame == 0);
        add(&check, f.check);
        add(&tier1, f.tier1);
    }
    print_counts("refused check at another size", check, FRAMES);
    print_counts("tier 1 behind it", tier1, FRAMES);

    rearm(2, "0");
    f = frame_sized(1920, 1080, 2560, 1440);
    assert(f.check.engine == 0 && f.gens == 1 && f.tier1.rebuilt == 0);
    check = (struct counts){0}; tier1 = (struct counts){0};
    for (int i = 0; i < FRAMES; i++) {
        f = frame_sized(1920, 1080, 2560, 1440);
        assert_tier1_frame(f, 2, 1);
        add(&check, f.check);
        add(&tier1, f.tier1);
    }
    print_counts("check at another size with tier 2 off", check, FRAMES);
    print_counts("tier 1 with tier 2 off", tier1, FRAMES);
    return 0;
}

/* The size the presenter names, for a picture larger than the area it is shown in (a custom resolution of 2560x1440 on
 * the 1920x1080 screen) with an upscaling filter alone. The effects run builds no chain for a picture it would not
 * enlarge and hands it back at 2560x1440 (test_effects_source_resolution.py holds that against effects_run), so Tier 1
 * generates at that size. At a size the engine refuses, the check has to be asked at the same size, so that it and
 * Tier 1 keep the one chain: nothing rebuilt, no line a frame, and Tier 1 generates as it does with Tier 2 off. */
static int presenter_size(void) {
    const struct vkp_draw draw = {.sw = 2560, .sh = 1440, .dw = 2560, .dh = 1440};
    int t2_w = 0, t2_h = 0;
    assert(vkp_pass_t2_size(2560, 1440, &draw, 1, &t2_w, &t2_h));
    printf("tier 2 asked at: %dx%d\n", t2_w, t2_h);
    fflush(stdout);
    start(2, NULL);
    admit_w = admit_h = 0;
    struct frame f = frame_sized(t2_w, t2_h, 2560, 1440);
    f = frame_sized(t2_w, t2_h, 2560, 1440);
    struct counts check = {0}, tier1 = {0};
    for (int i = 0; i < FRAMES; i++) {
        f = frame_sized(t2_w, t2_h, 2560, 1440);
        add(&check, f.check);
        add(&tier1, f.tier1);
    }
    print_counts("check at the presenter's size", check, FRAMES);
    print_counts("tier 1 behind the check at the presenter's size", tier1, FRAMES);
    fflush(stdout);
    assert(check.rebuilt == 0 && tier1.rebuilt == 0 && tier1.lines == 0 && tier1.generated == FRAMES);
    return 0;
}

static int game_switch(void) {
    start(3, "0");
    vkp_framegen_set_lsfg_game(1);
    frame(1920, 1080);
    assert(vkp_framegen_applied_lsfg_game() == 1);

    vkp_framegen_set_lsfg_game(2);
    assert(vkp_framegen_applied_lsfg_game() == 1);
    switch_during_configure = 3;
    frame(1920, 1080);
    assert(vkp_framegen_applied_lsfg_game() == 2);
    refuse_configure = 1;
    frame(1920, 1080);
    assert(vkp_framegen_applied_lsfg_game() == 2);
    refuse_configure = 0;
    frame(1920, 1080);
    assert(vkp_framegen_applied_lsfg_game() == 3);

    rearm(2, "1");
    vkp_framegen_set_lsfg_game(4);
    vkp_framegen_set_lsfg_game(5);
    assert(atomic_exchange(&g_cfg_dirty, 0));
    assert(sync_engine_config(3));
    assert(vkp_framegen_applied_lsfg_game() == 3);
    struct frame f = frame(1280, 720);
    assert(f.tier2 && vkp_framegen_applied_lsfg_game() == 5);
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "game-switch")) return game_switch();
    if (argc == 2 && !strcmp(argv[1], "refused")) return refused();
    if (argc == 2 && !strcmp(argv[1], "off")) return off();
    if (argc == 2 && !strcmp(argv[1], "two-sizes")) return two_sizes();
    if (argc == 2 && !strcmp(argv[1], "presenter-size")) return presenter_size();
    return 2;
}
