/* The presenter (vk_present.c) and the display layer (sc_layer.c), both unmodified, with a GPU and a display that stop the
 * test at every misuse. test_queued_frames.py compiles this file once for each part. */
#define _GNU_SOURCE
#include <stdint.h>

struct vkp_image;
struct vkp_image *test_image(uintptr_t image, int dmabuf);
void test_blittable(struct vkp_image *img, int yes);
void present_setup(void);
void layer_setup(void);
int layer_pool(void);
void layer_blittable(int yes);
struct vkp_draw;
int present_render(int w, int h, const struct vkp_draw *draw);
int present_quarantined(void);

#ifdef PART_PRESENT
#include "vk_present.c"

static VkResult import_fd(VkDevice d, const VkImportSemaphoreFdInfoKHR *i);
VkResult gpu_import_fd(VkSemaphore s, int fd);
static VkResult import_fd(VkDevice d, const VkImportSemaphoreFdInfoKHR *i) { return gpu_import_fd(i->semaphore, i->fd); }

struct vkp_image *test_image(uintptr_t image, int dmabuf) {
    struct vkp_image *img = calloc(1, sizeof(*img));
    *img = (struct vkp_image){.image = (VkImage)image, .w = 64, .h = 64, .dmabuf = dmabuf, .blit_dst = !dmabuf, .source_fd = -1};
    return img;
}

void test_blittable(struct vkp_image *img, int yes) { img->blit_dst = yes; }

void present_setup(void) {
    g_dev_state = 1;
    g_dev = (VkDevice)(uintptr_t)1; g_queue = (VkQueue)(uintptr_t)1; g_window = (ANativeWindow *)(uintptr_t)1;
    g_swapchain = (VkSwapchainKHR)(uintptr_t)2; g_surface = (VkSurfaceKHR)(uintptr_t)3;
    g_extent = g_caps_extent = (VkExtent2D){64, 64};
    g_surface_checked_ns = INT64_MAX;
    g_scene.img = (VkImage)(uintptr_t)5; g_scene.w = g_scene.h = 64;
    g_import_sem_fd = import_fd;
    const VkSemaphoreCreateInfo si = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    const VkFenceCreateInfo fi = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    const VkCommandBufferAllocateInfo ai = {.commandBufferCount = MAX_PRESENTS};
    g_vk.CreateSemaphore(g_dev, &si, NULL, &g_wait_sem);
    g_vk.CreateFence(g_dev, &fi, NULL, &g_fence);
    g_vk.AllocateCommandBuffers(g_dev, &ai, g_cmds);
}

/* A frame through the screen swapchain (render_impl) */
static VkResult acquire(VkDevice d, VkSwapchainKHR s, uint64_t t, VkSemaphore sem, VkFence f, uint32_t *i) { *i = 0; return VK_SUCCESS; }
int present_render(int w, int h, const struct vkp_draw *draw) {
    g_vk.AcquireNextImageKHR = acquire;
    g_swap_extra = vkp_framegen_extra_images();
    return vkp_render(w, h, draw, 1);
}
int present_quarantined(void) { return vkp_completion_unknown(); }

#elif defined(PART_LAYER)
#include <time.h>
int test_clock(clockid_t id, struct timespec *t);
#define clock_gettime test_clock
#include "sc_layer.c"

ASurfaceTransaction *display_begin(void);
void display_buffer(int slot);
void display_complete(void *ctx, void (*fn)(void *, void *));
void display_time(int64_t ns);
void display_apply(void);

#define LAYER_IMAGE 1000
static struct AHardwareBuffer { int slot; } g_ahbs[POOL_MAX];
static ASurfaceControl *create_sc(ANativeWindow *w, const char *n) { return (ASurfaceControl *)(uintptr_t)7; }
static void release_sc(ASurfaceControl *s) {}
static ASurfaceTransaction *tx_create(void) { return (ASurfaceTransaction *)(uintptr_t)8; }
static void tx_delete(ASurfaceTransaction *t) {}
static void tx_apply(ASurfaceTransaction *t) { display_apply(); }
static void set_buffer(ASurfaceTransaction *t, ASurfaceControl *s, AHardwareBuffer *b, int fd) {
    display_buffer(b >= g_ahbs && b < g_ahbs + POOL_MAX ? b->slot : -1);
}
static void set_z(ASurfaceTransaction *t, ASurfaceControl *s, int32_t z) {}
static void set_visible(ASurfaceTransaction *t, ASurfaceControl *s, int8_t v) {}
static void set_geometry(ASurfaceTransaction *t, ASurfaceControl *s, const ARect *a, const ARect *b, int32_t r) {}
static void set_parent(ASurfaceTransaction *t, ASurfaceControl *s, ASurfaceControl *p) {}
static sc_complete_fn on_shown;
static void shown_adapter(void *ctx, void *stats) { on_shown(ctx, stats); }
static void set_complete(ASurfaceTransaction *t, void *ctx, sc_complete_fn fn) { on_shown = fn; display_complete(ctx, shown_adapter); }
static int release_fence(ASurfaceTransactionStats *s, ASurfaceControl *c) { return -1; }
static void set_time(ASurfaceTransaction *t, int64_t ns) { display_time(ns); }

int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *d, AHardwareBuffer **b) { return -1; }
void AHardwareBuffer_describe(const AHardwareBuffer *b, AHardwareBuffer_Desc *d) { *d = (AHardwareBuffer_Desc){0}; }
int AHardwareBuffer_lock(AHardwareBuffer *b, uint64_t u, int32_t f, const ARect *r, void **p) { return -1; }
int AHardwareBuffer_unlock(AHardwareBuffer *b, int32_t *f) { return -1; }
void AHardwareBuffer_acquire(AHardwareBuffer *b) {}
void AHardwareBuffer_release(AHardwareBuffer *b) {}
void ahb_swapchain_layer_released(void *token, int fd) {}

void layer_setup(void) {
    api.state = 1;
    api.createFromWindow = create_sc; api.release = release_sc; api.txCreate = tx_create; api.txDelete = tx_delete;
    api.txApply = tx_apply; api.setBuffer = set_buffer; api.setZOrder = set_z; api.setVisibility = set_visible;
    api.setGeometry = set_geometry; api.setBufferTransparency = set_visible; api.reparent = set_parent;
    api.setOnComplete = set_complete; api.prevReleaseFence = release_fence; api.setDesiredPresentTime = set_time;
    struct layer *l = layer_of(SC_LAYER_GAME);
    for (int i = 0; i < POOL_MAX; i++) {
        g_ahbs[i].slot = i;
        l->slots[i].ahb = &g_ahbs[i];
        l->slots[i].img = test_image(LAYER_IMAGE + (uintptr_t)i, 0);
        l->slots[i].w = l->slots[i].h = 64;
        l->slots[i].fmt = AHB_RGBA8;
    }
}
int layer_pool(void) { return layer_of(SC_LAYER_GAME)->pool_n; }
void layer_blittable(int yes) {
    for (int i = 0; i < POOL_MAX; i++) test_blittable(layer_of(SC_LAYER_GAME)->slots[i].img, yes);
}

#else
#include "vk_loader.h"
#include "vk_present.h"
#include "framegen_bridge.h"
#include "sc_layer.h"
#include "blend_pass.h"
#include "effects_chain.h"
#include "hdr_compose.h"
#include "cardboard.h"
#include "gpu_busy.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <time.h>
#include <unistd.h>

struct vk_api g_vk;

/* ---------- the GPU ---------- */
enum { SCENE = 5, GAME = 6, RING = 500, PICTURE = 600, LAYER = 1000, IMAGES = 1100, HANDLES = 256, SUBMITS = 8192 };
static struct { int recording, pending; } cmds[HANDLES];
static struct { int signalled, pending; } fences[HANDLES];
static struct { int signalled, pending, imported, fd; } sems[HANDLES];
static struct { uintptr_t cmd, fence, sem; } subs[SUBMITS];
static int next_cmd = 1, next_fence = 1, next_sem = 1, submitted, completed;
static int blocked, idles, exports, fail_export, fail_submit, fail_idle, fail_end;
static int frozen;                            /* nothing may be recorded or submitted any more */
static int tags[IMAGES], last_use[IMAGES];    /* what an image holds, and the submission that used it last */
static struct { uintptr_t cmd; uintptr_t image; } uses[64];
static int nuses;
static uintptr_t history_cmd;                 /* the pass that copies a queued frame into the engine's pictures */

static void finish(int n) {
    for (; n > 0 && completed < submitted; n--, completed++) {
        cmds[subs[completed].cmd].pending--;
        if (subs[completed].fence) { fences[subs[completed].fence].pending = 0; fences[subs[completed].fence].signalled = 1; }
        const uintptr_t s = subs[completed].sem;
        if (s) {
            sems[s].pending = 0;
            if (sems[s].fd >= 0) { uint64_t one = 1; assert(write(sems[s].fd, &one, 8) == 8); close(sems[s].fd); sems[s].fd = -1; }
            else sems[s].signalled = 1;
        }
    }
}
static VkResult alloc_cmds(VkDevice d, const VkCommandBufferAllocateInfo *i, VkCommandBuffer *c) {
    for (uint32_t k = 0; k < i->commandBufferCount; k++) c[k] = (VkCommandBuffer)(uintptr_t)next_cmd++;
    return VK_SUCCESS;
}
static VkResult create_fence(VkDevice d, const VkFenceCreateInfo *i, const VkAllocationCallbacks *a, VkFence *f) {
    fences[next_fence].signalled = (i->flags & VK_FENCE_CREATE_SIGNALED_BIT) != 0;
    *f = (VkFence)(uintptr_t)next_fence++;
    return VK_SUCCESS;
}
static VkResult create_sem(VkDevice d, const VkSemaphoreCreateInfo *i, const VkAllocationCallbacks *a, VkSemaphore *s) {
    sems[next_sem].fd = -1;
    *s = (VkSemaphore)(uintptr_t)next_sem++;
    return VK_SUCCESS;
}
VkResult gpu_import_fd(VkSemaphore s, int fd) { close(fd); sems[(uintptr_t)s].imported = 1; return VK_SUCCESS; }
static VkResult export_fd(VkDevice d, const VkSemaphoreGetFdInfoKHR *i, int *fd) {
    const uintptr_t s = (uintptr_t)i->semaphore;
    assert(sems[s].pending || sems[s].signalled);
    if (fail_export) return VK_ERROR_TOO_MANY_OBJECTS;
    exports++;
    *fd = eventfd(sems[s].signalled, EFD_NONBLOCK);
    if (sems[s].pending) sems[s].fd = dup(*fd);
    sems[s].signalled = 0;
    return VK_SUCCESS;
}
static PFN_vkVoidFunction proc(VkDevice d, const char *n) { return strcmp(n, "vkGetSemaphoreFdKHR") ? NULL : (PFN_vkVoidFunction)export_fd; }
static VkResult reset_cmd(VkCommandBuffer c, VkCommandBufferResetFlags f) {
    assert(!cmds[(uintptr_t)c].pending && !frozen);
    nuses = 0;
    return VK_SUCCESS;
}
static VkResult begin_cmd(VkCommandBuffer c, const VkCommandBufferBeginInfo *b) {
    assert(!cmds[(uintptr_t)c].pending && !cmds[(uintptr_t)c].recording && history_cmd != (uintptr_t)c && !frozen);
    cmds[(uintptr_t)c].recording = 1;
    return VK_SUCCESS;
}
static VkResult end_cmd(VkCommandBuffer c) {
    assert(cmds[(uintptr_t)c].recording);
    cmds[(uintptr_t)c].recording = 0;
    if (fail_end) { fail_end = 0; return VK_ERROR_OUT_OF_HOST_MEMORY; }
    return VK_SUCCESS;
}
static void record(VkCommandBuffer c) { assert(cmds[(uintptr_t)c].recording && !cmds[(uintptr_t)c].pending); }
static void barrier(VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags d, VkDependencyFlags f, uint32_t nm,
                    const VkMemoryBarrier *m, uint32_t nb, const VkBufferMemoryBarrier *b, uint32_t ni, const VkImageMemoryBarrier *i) { record(c); }
static void clear(VkCommandBuffer c, VkImage i, VkImageLayout l, const VkClearColorValue *v, uint32_t n, const VkImageSubresourceRange *r) { record(c); }
static void blit(VkCommandBuffer c, VkImage s, VkImageLayout sl, VkImage d, VkImageLayout dl, uint32_t n, const VkImageBlit *b, VkFilter f) {
    record(c);
    if ((uintptr_t)d >= LAYER) tags[(uintptr_t)d] = tags[(uintptr_t)s];
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)s;
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)d;
}
static VkResult submit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f) {
    const uintptr_t c = (uintptr_t)s->pCommandBuffers[0], fence = (uintptr_t)f;
    assert(n == 1 && s->commandBufferCount == 1 && !cmds[c].recording && !cmds[c].pending && submitted < SUBMITS && !frozen);
    if (history_cmd == c) history_cmd = 0;
    if (fail_submit) return VK_ERROR_OUT_OF_HOST_MEMORY;
    if (s->waitSemaphoreCount) { const uintptr_t w = (uintptr_t)s->pWaitSemaphores[0]; assert(sems[w].imported); sems[w].imported = 0; }
    if (fence) { assert(!fences[fence].signalled && !fences[fence].pending); fences[fence].pending = 1; }
    uintptr_t sem = 0;
    if (s->signalSemaphoreCount) {
        sem = (uintptr_t)s->pSignalSemaphores[0];
        assert(!sems[sem].pending && !sems[sem].signalled);
        sems[sem].pending = 1;
    }
    cmds[c].pending++;
    subs[submitted].cmd = c; subs[submitted].fence = fence; subs[submitted].sem = sem;
    submitted++;
    for (int i = 0; i < nuses; i++) if (uses[i].cmd == c) last_use[uses[i].image] = submitted;
    nuses = 0;
    return VK_SUCCESS;
}
static VkResult wait_fences(VkDevice d, uint32_t n, const VkFence *f, VkBool32 all, uint64_t t) {
    const uintptr_t i = (uintptr_t)*f;
    if (fences[i].signalled) return VK_SUCCESS;
    if (!t) return VK_TIMEOUT;
    assert(fences[i].pending);
    blocked++;
    while (!fences[i].signalled) finish(1);
    return VK_SUCCESS;
}
static VkResult reset_fence(VkDevice d, uint32_t n, const VkFence *f) {
    assert(!fences[(uintptr_t)*f].pending);
    fences[(uintptr_t)*f].signalled = 0;
    return VK_SUCCESS;
}
static VkResult idle(VkDevice d) { idles++; if (fail_idle) return VK_ERROR_UNKNOWN; finish(SUBMITS); return VK_SUCCESS; }
static void destroy_image(VkDevice d, VkImage i, const VkAllocationCallbacks *a) { assert(last_use[(uintptr_t)i] <= completed); }
static void free_memory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) {}

/* ---------- the display ---------- */
static int shown[4096], nshown, pending_slot;
enum { PERIOD = 8333333 };
static int64_t now = 1000000000LL, pending_ns, last_ns, close_presents;
int test_clock(clockid_t id, struct timespec *t) {
    *t = (struct timespec){now / 1000000000LL, now % 1000000000LL};
    return 0;
}
static struct { void *ctx; void (*fn)(void *, void *); } completions[64];
static int ncompletions;
void display_buffer(int slot) { pending_slot = slot; }
void display_complete(void *ctx, void (*fn)(void *, void *)) { completions[ncompletions].ctx = ctx; completions[ncompletions++].fn = fn; }
void display_time(int64_t ns) { pending_ns = ns; }
void display_apply(void) {
    if (pending_slot >= 0) {
        assert(last_use[LAYER + pending_slot] <= completed);   /* a finished picture */
        shown[nshown++] = tags[LAYER + pending_slot];
        close_presents += pending_ns - last_ns < PERIOD * 3 / 4;
        last_ns = pending_ns;
    }
    pending_slot = -1;
    pending_ns = 0;
}
static void refresh(void) {
    now += PERIOD;
    sc_layer_frame_timeline(now + 2 * PERIOD, now + PERIOD, PERIOD);
    if (!ncompletions) return;
    void *ctx = completions[0].ctx;
    void (*fn)(void *, void *) = completions[0].fn;
    memmove(completions, completions + 1, sizeof(completions[0]) * (size_t)--ncompletions);
    fn(ctx, NULL);
}

/* ---------- the engine: the order and the limit of lsfg_npu_host.cpp ---------- */
static int engine_on, bare, direct_every, generations = 2, frame_number, outs, forced;
static struct { int number; VkFence inputs; } flights[8];
static int nflights;
int vkp_framegen_run(VkCommandBuffer c, VkImage s, VkImageView v, int w, int h, VkFormat f, VkImage gens[VKP_FG_MAX_GENERATIONS]) {
    const int direct = !engine_on || (direct_every && frame_number % direct_every == 0);
    tags[SCENE] = frame_number * 10 + 9;
    if (direct || nflights >= VKP_QUEUE_FRAMES - 1 || !vkp_pass_can_queue()) return 0;
    const VkFence done = vkp_pass_queue();
    if (!done) return 0;
    flights[nflights].number = frame_number;
    flights[nflights++].inputs = done;
    return 0;
}
int vkp_framegen_queues(void) { return engine_on; }
int vkp_framegen_queue_ready(int make_room) {
    if (!nflights) return 0;
    return bare || fences[(uintptr_t)flights[0].inputs].signalled || (make_room && nflights == VKP_QUEUE_FRAMES - 1);
}
int vkp_framegen_queue_out(VkCommandBuffer c, VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) {
    record(c);
    history_cmd = (uintptr_t)c;
    if (!bare && !fences[(uintptr_t)flights[0].inputs].signalled) { forced++; while (!fences[(uintptr_t)flights[0].inputs].signalled) finish(1); }
    const int n = flights[0].number;
    memmove(flights, flights + 1, sizeof(flights[0]) * (size_t)--nflights);
    for (int g = 0; g < generations; g++) { gens[g] = (VkImage)(uintptr_t)(RING + g); tags[RING + g] = n * 10 + g + 1; }
    *real = (VkImage)(uintptr_t)(PICTURE + n % 6);
    tags[PICTURE + n % 6] = n * 10 + 9;
    *w = *h = 64;
    outs++;
    return generations;
}
void vkp_framegen_queue_drop(void) { nflights = 0; }
void vkp_framegen_queue_shown(int n) {}
void vkp_framegen_presented(int n) {}

/* ---------- what is not the subject ---------- */
int __android_log_print(int p, const char *t, const char *f, ...) { return 0; }
void droiddeck_log(const char *t, const char *f, ...) {}
void droiddeck_on_first_frame(void) {}
int32_t ANativeWindow_getWidth(ANativeWindow *w) { return 64; }
int32_t ANativeWindow_getHeight(ANativeWindow *w) { return 64; }
void ANativeWindow_release(ANativeWindow *w) {}
int vk_loader_open(const char *a, const char *b, const char *c) { return -1; }
void vk_loader_close(void) {}
void vk_loader_load_instance(VkInstance i) {}
void vk_loader_load_device(VkDevice d) {}
PFN_vkGetInstanceProcAddr vk_loader_gipa(void) { return NULL; }
void vkp_cardboard_bind_device(VkDevice d, const VkPhysicalDeviceMemoryProperties *m) {}
void vkp_cardboard_destroy(void) {}
int vkp_cardboard_active(void) { return 0; }
void vkp_cardboard_begin_frame(void) {}
VkImage vkp_cardboard_run(VkCommandBuffer c, VkImage s, int sw, int sh, int ow, int oh) { return s; }
void vkp_effects_bind_device(VkDevice d, VkPhysicalDevice p, const VkPhysicalDeviceMemoryProperties *m) {}
void vkp_effects_destroy(void) {}
int vkp_effects_active(void) { return 0; }
int vkp_effects_upscaling(void) { return 0; }
int vkp_effects_sharpening(void) { return 0; }
int vkp_effects_postprocessing(void) { return 0; }
void vkp_effects_release_generated_sources(void) {}
int vkp_effects_prepare_generated(int in_w, int in_h, int out_w, int out_h) { return 0; }
VkImage vkp_effects_run_before_generated(VkCommandBuffer c, VkImage i, int w, int h, int *rw, int *rh) { return i; }
VkImage vkp_effects_run_generated(VkCommandBuffer c, VkImage i, int w, int h, int ow, int oh, int slot, int *rw, int *rh) { return i; }
VkFilter vkp_effects_blit_filter(void) { return VK_FILTER_NEAREST; }
void vkp_effects_set_formats(VkFormat a, VkFormat b, int pq) {}
VkImage vkp_effects_run(VkCommandBuffer c, VkImage i, int w, int h, int ow, int oh, int *rw, int *rh) { *rw = w; *rh = h; return i; }
void vkp_effects_forget_image(VkImage i) {}
const void *vkp_framegen_device_features(VkInstance i, PFN_vkGetInstanceProcAddr p, VkPhysicalDevice d) { return NULL; }
void vkp_framegen_device_ready(VkDevice d, VkQueue q, uint32_t f, int e) {}
void vkp_framegen_device_lost(void) {}
int vkp_framegen_active(void) { return 1; }
int vkp_framegen_lsfg_npu(void) { return 1; }
void vkp_framegen_set_layer_timing(int layer) {}
void vkp_framegen_set_paced_route(int composed) {}
void vkp_framegen_completed(void) {}
void vkp_framegen_pacer_abort(void) {}
void vkp_framegen_output_planned(int k, int gens, int64_t *planned) { *planned = 0; }
void zfg_discard_history_update(void) {}
void zfg_commit_history_update(void) {}
int vkp_framegen_extra_images(void) { return generations; }
int vkp_framegen_format_ok(VkFormat f) { return 0; }
void vkp_gpu_busy_device(VkPhysicalDevice p, VkDevice d, uint32_t f) {}
void vkp_gpu_busy_device_lost(void) {}
void hdrc_bind_device(VkDevice d, const VkPhysicalDeviceMemoryProperties *m) {}
void hdrc_destroy(void) {}
void hdrc_forget_image(VkImage i) {}
int hdrc_encode(VkCommandBuffer c, VkImage a, VkImage b, VkFormat f, int w, int h, const struct hdrc_params *p) { return -1; }
void blendp_bind_device(VkDevice d) {}
void blendp_destroy(void) {}
void blendp_forget_image(VkImage i) {}
void blendp_begin_frame(void) {}
int blendp_draw(VkCommandBuffer c, VkImage s, VkFormat sf, int sw, int sh, int sg, VkImage d, VkFormat df, int dw, int dh, const VkImageBlit *b) { return -1; }
struct droiddeck_color;
int droiddeck_color_requested(void) { return 0; }
float droiddeck_color_sdr_white(void) { return 203.0f; }
float droiddeck_color_desired_headroom(const struct droiddeck_color *c, char *why, size_t n) { return 0.0f; }
void droiddeck_color_note_headroom_request(float r) {}
void droiddeck_color_frame_shown(const struct droiddeck_color *c, int path, uint32_t f) {}

/* ---------- the cases ---------- */
static struct vkp_draw draw;
static void frame(void) {
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL) >= 0);
}
static void drain(void) {
    for (int i = 0; i < 200; i++) { finish(1); sc_layer_queue_pump(0); refresh(); }
    assert(!nflights && sc_layer_queue_fd() < 0);
}
/* Nothing is shown twice or after something newer. */
static int in_order(void) {
    int reals = 0;
    for (int i = 0; i < nshown; i++) {
        assert(i == 0 || shown[i] > shown[i - 1]);
        reals += shown[i] % 10 == 9;
    }
    return reals;
}

static void order(int gpu_keeps_up) {
    srand(7);
    for (int i = 0; i < 400; i++) {
        frame();
        assert(nflights < VKP_QUEUE_FRAMES);
        for (int e = 0; e < 3; e++) {
            finish(gpu_keeps_up ? 2 : rand() % 2);
            sc_layer_queue_pump(0);
            refresh();
        }
    }
    drain();
    const int reals = in_order();
    assert(outs == 400 && idles == 0);
    if (gpu_keeps_up) assert(reals == 400 && blocked == 0 && forced == 0 && nshown == 400 * 3 && close_presents == 0);
    else assert(reals > 380 && forced > 0);
}

/* The engine has no part in the frames: they leave at once, and only the GPU holds them up. */
static void no_engine(void) {
    bare = 1;
    generations = 0;
    for (int i = 0; i < 200; i++) {
        frame();
        assert(submitted - completed <= 2 * VKP_QUEUE_FRAMES + 2);
        if (i % 3 == 0) finish(1);
        sc_layer_queue_pump(0);
        refresh();
    }
    drain();
    assert(in_order() == 200 && blocked > 0);
}

/* A game whose frames come after two or three refreshes, out of step with the number of images it gets. */
static void uneven(void) {
    for (int i = 0; i < 300; i++) {
        generations = 1 + i % 2;
        frame();
        for (int e = 0; e < 3 - i % 2; e++) { finish(3); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(in_order() == 300 && close_presents == 0 && blocked == 0);
}

/* Some frames cannot be queued: they never overtake a queued one that is still shown. */
static void mixed(void) {
    direct_every = 7;
    srand(3);
    for (int i = 0; i < 300; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(rand() % 2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(in_order() > 150);
}

/* Shown another way from now on: nothing on its way follows, and the extra layer pictures go. */
static void stopped(void) {
    for (int i = 0; i < 40; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    assert(layer_pool() == 16);
    frame(); frame(); frame(); finish(1); sc_layer_queue_pump(0);
    const int before = nshown;
    assert(nflights);
    sc_layer_hide();
    assert(sc_layer_queue_fd() < 0);
    for (int i = 0; i < 40; i++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    assert(nshown == before && !nflights);
    for (int i = 0; i < 10; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    frame(); frame(); frame();
    const int hidden = frame_number, until = nshown;
    sc_layer_hide();   /* and shown again at once */
    for (int i = 0; i < 10; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    for (int i = until; i < nshown; i++) assert(shown[i] / 10 > hidden);
    assert(nshown > until);
    frame(); frame(); frame();   /* given up by the engine, and still on the GPU when the ring comes round */
    nflights = 0;
    for (int i = 0; i < 5; i++) frame();
    drain();
    engine_on = 0;
    sc_layer_hide();
    drain();
    sc_layer_hide();
    assert(layer_pool() == 8 && vkp_queue_mark() == 0);
    in_order();
}

/* With no frame queued there is nothing of it: no objects, no idle wait, the stock pool, one submission and one wait a frame. */
static void off(void) {
    engine_on = 0;
    const int c = next_cmd, f = next_fence, s = next_sem;
    for (int i = 0; i < 50; i++) { frame(); sc_layer_queue_pump(0); refresh(); vkp_queue_settle(); }
    assert(submitted == 50 && blocked == 50 && idles == 0 && exports == 0 && nshown == 50 && in_order() == 50);
    assert(next_cmd == c && next_fence == f && next_sem == s && layer_pool() == 8);
    assert(vkp_queue_mark() == 0 && vkp_queue_passed(0) && sc_layer_queue_fd() < 0);
}

/* A client's picture is marked until the GPU has read it. */
static void marks(void) {
    assert(vkp_queue_supported() && !vkp_pass_can_queue());   /* only while a frame for the display layer is recorded */
    frame();
    const uint64_t first = vkp_queue_mark();
    frame();
    const uint64_t second = vkp_queue_mark();
    assert(first && second > first && !vkp_queue_passed(first) && !vkp_queue_passed(second));
    finish(1);
    assert(vkp_queue_passed(first) && !vkp_queue_passed(second) && vkp_queue_mark() == second);
    finish(1);
    assert(vkp_queue_passed(second) && vkp_queue_mark() == 0);
    frame();
    const uint64_t third = vkp_queue_mark();
    vkp_queue_settle();
    assert(idles == 1 && vkp_queue_passed(third) && vkp_queue_mark() == 0);
    vkp_queue_settle();
    assert(idles == 1);
    frame();
    vkp_image_destroy(draw.img);
    assert(idles == 2);
    drain();
}

/* The GPU refuses a frame, the pass that shows one, or that pass's fence: frames are waited for from then on. */
static void refused(const char *what) {
    for (int i = 0; i < 20; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    if (!strcmp(what, "frame")) fail_submit = 1;
    frame_number++;
    sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL);
    fail_submit = 0;
    frame();
    finish(2);
    if (!strcmp(what, "pass")) fail_submit = 1;
    if (!strcmp(what, "fence")) fail_export = 1;
    sc_layer_queue_pump(0);
    fail_submit = 0;
    for (int i = 0; i < 20; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    assert(!vkp_queue_supported() && vkp_queue_mark() == 0 && sc_layer_queue_fd() < 0);
    for (uint64_t m = 1; m < 30; m++) assert(vkp_queue_passed(m));
    assert(in_order() > 35 && shown[nshown - 1] == frame_number * 10 + 9);
}

/* A queued frame that cannot be drawn to the layer is not shown, but its copy into the engine's pictures still runs. */
static void undrawable(void) {
    for (int i = 0; i < 10; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    frame();
    finish(3);
    layer_blittable(0);
    const int before = outs;
    sc_layer_queue_pump(0);
    assert(outs == before + 1);
    assert(history_cmd == 0);
    layer_blittable(1);
    for (int i = 0; i < 10; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    drain();
    in_order();
}

static void recording_refused(void) {
    for (int i = 0; i < 5; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    frame();
    finish(3);
    assert(vkp_queue_supported());
    fail_end = 1;
    const int before = submitted;
    sc_layer_queue_pump(0);
    assert(!fail_end && submitted == before && !vkp_queue_supported());
}

/* The wait for the queued frames fails while the screen's scene image is resized: completion is unknown, so nothing more
   is recorded or submitted, and the frame is not drawn straight to the screen instead. */
static void scene_quarantine(void) {
    for (int i = 0; i < 5; i++) { frame(); finish(3); sc_layer_queue_pump(0); refresh(); }
    frame();
    fail_idle = frozen = 1;
    const int before = submitted, idles_before = idles;
    assert(present_render(32, 32, &draw) == -1);
    assert(idles == idles_before + 1 && present_quarantined() && submitted == before);
    assert(present_render(32, 32, &draw) == -1 && submitted == before);
}

static void framegen_resize_quarantine(void) {
    frame();
    fail_idle = frozen = 1;
    const int before = submitted, idles_before = idles;
    assert(!vkp_framegen_wait_idle());
    assert(idles == idles_before + 1 && present_quarantined());
    assert(!vkp_framegen_wait_idle() && idles == idles_before + 1);
    assert(present_render(64, 64, &draw) == -1 && submitted == before);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    const char *name = argv[1];
    g_vk = (struct vk_api){.AllocateCommandBuffers = alloc_cmds, .CreateFence = create_fence, .CreateSemaphore = create_sem,
        .GetDeviceProcAddr = proc, .ResetCommandBuffer = reset_cmd, .BeginCommandBuffer = begin_cmd, .EndCommandBuffer = end_cmd,
        .CmdPipelineBarrier = barrier, .CmdClearColorImage = clear, .CmdBlitImage = blit, .QueueSubmit = submit,
        .WaitForFences = wait_fences, .ResetFences = reset_fence, .DeviceWaitIdle = idle, .DestroyImage = destroy_image,
        .FreeMemory = free_memory};
    present_setup();
    layer_setup();
    draw = (struct vkp_draw){test_image(GAME, 1), 0, 0, 64, 64, 0, 0, 64, 64, 0};
    engine_on = 1;
    pending_slot = -1;
    refresh();
    if (!strcmp(name, "order")) order(1);
    else if (!strcmp(name, "slow-gpu")) order(0);
    else if (!strcmp(name, "mixed")) mixed();
    else if (!strcmp(name, "stopped")) stopped();
    else if (!strcmp(name, "off")) off();
    else if (!strcmp(name, "marks")) marks();
    else if (!strcmp(name, "uneven")) uneven();
    else if (!strcmp(name, "no-engine")) no_engine();
    else if (!strncmp(name, "refused-", 8)) refused(name + 8);
    else if (!strcmp(name, "scene-quarantine")) scene_quarantine();
    else if (!strcmp(name, "framegen-resize-quarantine")) framegen_resize_quarantine();
    else if (!strcmp(name, "recording-refused")) recording_refused();
    else if (!strcmp(name, "undrawable")) undrawable();
    else return 2;
    return 0;
}
#endif
