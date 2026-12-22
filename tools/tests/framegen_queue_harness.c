/* The presenter (vk_present.c) and the display layer (sc_layer.c), both unmodified, with a GPU and a display that stop the
 * test at every misuse. test_framegen_queue.py compiles this file once for each part. */
#define _GNU_SOURCE
#include <stdint.h>

struct vkp_image;
struct vkp_image *test_image(uintptr_t image, int dmabuf);
void present_setup(void);
void present_recover(void);
void use_fifo_backdrop(void);
int layer_covered(void);
int send_npu_output(void);
void layer_setup(void);
int layer_pool(void);
int layer_busy(void);
void hold_display_slots(void);
int layer_was_clipped(void);
extern int force_clip, mapped_left;
extern int fail_transaction, display_fence, unlatched;

#ifdef PART_PRESENT
#include "vk_present.c"

int send_npu_output(void) {
    const VkCommandBufferBeginInfo begin = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    const VkCommandBuffer cmd = g_cmds[0];
    if (g_pass.gpu_queued || !vkp_queue_supported() ||
        g_vk.ResetCommandBuffer(cmd, 0) != VK_SUCCESS ||
        g_vk.BeginCommandBuffer(cmd, &begin) != VK_SUCCESS || send_queued_pass(cmd, 0) != 0)
        return -1;
    return vkp_pass_take_finished();
}

static VkResult import_fd(VkDevice d, const VkImportSemaphoreFdInfoKHR *i);
VkResult gpu_import_fd(VkSemaphore s, int fd);
static VkResult import_fd(VkDevice d, const VkImportSemaphoreFdInfoKHR *i) { return gpu_import_fd(i->semaphore, i->fd); }

struct vkp_image *test_image(uintptr_t image, int dmabuf) {
    struct vkp_image *img = calloc(1, sizeof(*img));
    *img = (struct vkp_image){.image = (VkImage)image, .w = 64, .h = 64, .dmabuf = dmabuf, .blit_dst = !dmabuf, .source_fd = -1};
    return img;
}

void use_fifo_backdrop(void) { g_fifo_backdrop = 1; }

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
void present_recover(void) {
    g_dev_state = -2;
    release_lost_device();
    present_setup();
}

#elif defined(PART_LAYER)
#include <errno.h>
#include <time.h>
int test_clock(clockid_t id, struct timespec *t);
#define clock_gettime test_clock
int test_dup(int fd);
#define dup test_dup
#include <poll.h>
int test_poll(struct pollfd *fds, nfds_t n, int timeout);
#define poll test_poll
#include <sys/ioctl.h>
#include <linux/sync_file.h>
int gpu_status = 1, gpu_query_error;
static int layer_ioctl(int fd, unsigned long request, void *arg) {
    if (request != SYNC_IOC_FILE_INFO) return ioctl(fd, request, arg);
    if (gpu_query_error) { errno = EIO; return -1; }
    ((struct sync_file_info *)arg)->status = gpu_status;
    return 0;
}
#define ioctl layer_ioctl
#include "vk_present.h"
int force_clip, mapped_left;
static int test_map_rect(int w, int h, const int dst[4], int out[8]) {
    return !force_clip && vkp_map_rect(w, h, dst, out);
}
#define vkp_map_rect test_map_rect
#include "sc_layer.c"
#undef vkp_map_rect
#undef poll
#undef ioctl

ASurfaceTransaction *display_begin(void);
void display_buffer(int slot);
void display_complete(void *ctx, void (*fn)(void *, void *));
void display_time(int64_t ns);
void display_dataspace(int32_t ds);
void display_apply(void);

#define LAYER_IMAGE 1000
static struct AHardwareBuffer { int slot; } g_ahbs[POOL_MAX + 1];
static ASurfaceControl *create_sc(ANativeWindow *w, const char *n) { return (ASurfaceControl *)(uintptr_t)7; }
static void release_sc(ASurfaceControl *s) {}
static ASurfaceTransaction *tx_create(void) {
    if (fail_transaction > 0 && --fail_transaction == 0) return NULL;
    return (ASurfaceTransaction *)(uintptr_t)8;
}
static void tx_delete(ASurfaceTransaction *t) {}
static void tx_apply(ASurfaceTransaction *t) { display_apply(); }
static void set_buffer(ASurfaceTransaction *t, ASurfaceControl *s, AHardwareBuffer *b, int fd) {
    display_buffer(b >= g_ahbs && b < g_ahbs + POOL_MAX ? b->slot : -1);
}
static void set_z(ASurfaceTransaction *t, ASurfaceControl *s, int32_t z) {}
static void set_visible(ASurfaceTransaction *t, ASurfaceControl *s, int8_t v) {}
static void set_geometry(ASurfaceTransaction *t, ASurfaceControl *s, const ARect *a, const ARect *b, int32_t r) {
    mapped_left = a->left;
}
static void set_parent(ASurfaceTransaction *t, ASurfaceControl *s, ASurfaceControl *p) {}
static sc_complete_fn on_shown;
static void shown_adapter(void *ctx, void *stats) { on_shown(ctx, stats); }
static void set_complete(ASurfaceTransaction *t, void *ctx, sc_complete_fn fn) { on_shown = fn; display_complete(ctx, shown_adapter); }
static int release_fence(ASurfaceTransactionStats *s, ASurfaceControl *c) { return -1; }
void test_fence_handoff(void);
static int present_fence(ASurfaceTransactionStats *s) {
    int fd = display_fence < 0 ? -1 : dup(display_fence);
    test_fence_handoff();
    return fd;
}
static int64_t latch_time(ASurfaceTransactionStats *s) { return unlatched ? -1 : 1; }
static void set_time(ASurfaceTransaction *t, int64_t ns) { display_time(ns); }
static void set_dataspace(ASurfaceTransaction *t, ASurfaceControl *s, int32_t ds) { display_dataspace(ds); }

int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *d, AHardwareBuffer **b) { return -1; }
void AHardwareBuffer_describe(const AHardwareBuffer *b, AHardwareBuffer_Desc *d) { *d = (AHardwareBuffer_Desc){0}; }
int AHardwareBuffer_lock(AHardwareBuffer *b, uint64_t u, int32_t f, const ARect *r, void **p) { return -1; }
int AHardwareBuffer_unlock(AHardwareBuffer *b, int32_t *f) { return -1; }
void AHardwareBuffer_acquire(AHardwareBuffer *b) {}
void AHardwareBuffer_release(AHardwareBuffer *b) {}
void ahb_swapchain_layer_released(void *token, int fd) {}

int layer_covered(void) { return g_base_shown; }
void layer_setup(void) {
    g_blank = &g_ahbs[POOL_MAX];
    api.state = 1;
    api.createFromWindow = create_sc; api.release = release_sc; api.txCreate = tx_create; api.txDelete = tx_delete;
    api.txApply = tx_apply; api.setBuffer = set_buffer; api.setZOrder = set_z; api.setVisibility = set_visible;
    api.setGeometry = set_geometry; api.setBufferTransparency = set_visible; api.reparent = set_parent;
    api.setOnComplete = set_complete; api.prevReleaseFence = release_fence; api.setDesiredPresentTime = set_time;
    api.setBufferDataSpace = set_dataspace;
    api.presentFence = present_fence;
    api.latchTime = latch_time;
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
int layer_was_clipped(void) { return g_game_clipped; }
void hold_display_slots(void) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    for (int i = 0; i < POOL_MAX; i++) l->slots[i].busy = 1;
}
int layer_busy(void) {
    const struct layer *l = layer_of(SC_LAYER_GAME);
    int n = 0;
    for (int i = 0; i < POOL_MAX; i++) n += i != l->cur_slot && l->slots[i].busy;
    return n;
}

#else
#include "vk_loader.h"
#include "vk_present.h"
#include "framegen_bridge.h"
#include "sc_layer.h"
#include "droiddeck_color.h"
#include "blend_pass.h"
#include "effects_chain.h"
#include "hdr_compose.h"
#include "cardboard.h"
#include "gpu_busy.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <time.h>
#include <unistd.h>

struct vk_api g_vk;

/* ---------- the GPU ---------- */
enum { SCENE = 5, GAME = 6, EFFECT = 7, RING = 500, LAYER = 1000, IMAGES = 1100, HANDLES = 256, SUBMITS = 8192 };
static struct { int recording, pending, engine_frame; } cmds[HANDLES];
static int engine_done[SUBMITS], check_limit, reuse_export;
static struct { int signalled, pending; } fences[HANDLES];
static struct { int signalled, pending, imported, fd; } sems[HANDLES];
static struct { uintptr_t cmd, fence, sem; } subs[SUBMITS];
static int next_cmd = 1, next_fence = 1, next_sem = 1, submitted, completed;
static int blocked, idles, exports, fail_export, fail_submit, fail_dup;
static int npu_selected, fail_replacement, retired;
int test_dup(int fd) {
    if (fail_dup) { errno = fail_dup; return -1; }
    return dup(fd);
}
static int tags[IMAGES], last_use[IMAGES];    /* what an image holds, and the submission that used it last */
static struct { uintptr_t cmd; uintptr_t image; } uses[64];
static int nuses;

static void finish(int n) {
    for (; n > 0 && completed < submitted; n--, completed++) {
        const uintptr_t c = subs[completed].cmd;
        cmds[c].pending--;
        if (cmds[c].engine_frame) engine_done[cmds[c].engine_frame]++;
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
    if (fail_replacement && i->pNext) return VK_ERROR_OUT_OF_HOST_MEMORY;
    sems[next_sem].fd = -1;
    *s = (VkSemaphore)(uintptr_t)next_sem++;
    return VK_SUCCESS;
}
static void destroy_sem(VkDevice d, VkSemaphore sem, const VkAllocationCallbacks *a) {
    const uintptr_t s = (uintptr_t)sem;
    assert(!sems[s].pending && sems[s].signalled && sems[s].fd < 0);
    assert(idles && completed == submitted);
    retired++;
}
VkResult gpu_import_fd(VkSemaphore s, int fd) { close(fd); sems[(uintptr_t)s].imported = 1; return VK_SUCCESS; }
static VkResult export_fd(VkDevice d, const VkSemaphoreGetFdInfoKHR *i, int *fd) {
    const uintptr_t s = (uintptr_t)i->semaphore;
    assert(sems[s].pending || sems[s].signalled);
    if (fail_export) return VK_ERROR_TOO_MANY_OBJECTS;
    exports++;
    *fd = eventfd(sems[s].signalled, EFD_NONBLOCK);
    if (reuse_export) {
        int high = fcntl(*fd, F_DUPFD_CLOEXEC, 64);
        assert(high >= 64);
        close(*fd);
        *fd = high;
    }
    if (sems[s].pending) sems[s].fd = dup(*fd);
    sems[s].signalled = 0;
    return VK_SUCCESS;
}
static PFN_vkVoidFunction proc(VkDevice d, const char *n) { return strcmp(n, "vkGetSemaphoreFdKHR") ? NULL : (PFN_vkVoidFunction)export_fd; }
static VkResult reset_cmd(VkCommandBuffer c, VkCommandBufferResetFlags f) {
    assert(!cmds[(uintptr_t)c].pending);
    cmds[(uintptr_t)c].engine_frame = 0;
    nuses = 0;
    return VK_SUCCESS;
}
static VkResult begin_cmd(VkCommandBuffer c, const VkCommandBufferBeginInfo *b) {
    assert(!cmds[(uintptr_t)c].pending && !cmds[(uintptr_t)c].recording);
    cmds[(uintptr_t)c].recording = 1;
    return VK_SUCCESS;
}
static VkResult end_cmd(VkCommandBuffer c) { assert(cmds[(uintptr_t)c].recording); cmds[(uintptr_t)c].recording = 0; return VK_SUCCESS; }
static void record(VkCommandBuffer c) { assert(cmds[(uintptr_t)c].recording && !cmds[(uintptr_t)c].pending); }
static void barrier(VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags d, VkDependencyFlags f, uint32_t nm,
                    const VkMemoryBarrier *m, uint32_t nb, const VkBufferMemoryBarrier *b, uint32_t ni, const VkImageMemoryBarrier *i) { record(c); }
static void clear(VkCommandBuffer c, VkImage i, VkImageLayout l, const VkClearColorValue *v, uint32_t n, const VkImageSubresourceRange *r) { record(c); }
static VkImageBlit viewport[IMAGES];
static void blit(VkCommandBuffer c, VkImage s, VkImageLayout sl, VkImage d, VkImageLayout dl, uint32_t n, const VkImageBlit *b, VkFilter f) {
    record(c);
    if ((uintptr_t)s == GAME && (uintptr_t)d == SCENE) {
        assert(n == 1);
        viewport[SCENE] = *b;
    }
    if ((uintptr_t)d >= LAYER) {
        tags[(uintptr_t)d] = tags[(uintptr_t)s];
        viewport[(uintptr_t)d] = viewport[(uintptr_t)s];
    }
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)s;
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)d;
}
static VkResult submit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f) {
    const uintptr_t c = (uintptr_t)s->pCommandBuffers[0], fence = (uintptr_t)f;
    assert(n == 1 && s->commandBufferCount == 1 && !cmds[c].recording && !cmds[c].pending && submitted < SUBMITS);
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
    if (check_limit) assert(submitted - completed <= VKP_GPU_QUEUE_FRAMES);
    for (int i = 0; i < nuses; i++) if (uses[i].cmd == c) last_use[uses[i].image] = submitted;
    nuses = 0;
    return VK_SUCCESS;
}
static VkResult probe_failure;
static VkResult wait_fences(VkDevice d, uint32_t n, const VkFence *f, VkBool32 all, uint64_t t) {
    if (!t && probe_failure) return probe_failure;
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
static VkResult idle_result;
static VkResult idle(VkDevice d) {
    idles++;
    if (idle_result == VK_SUCCESS) finish(SUBMITS);
    return idle_result;
}
static void destroy_swapchain(VkDevice d, VkSwapchainKHR s, const VkAllocationCallbacks *a) {}
static void destroy_surface(VkInstance i, VkSurfaceKHR s, const VkAllocationCallbacks *a) {}
static void destroy_image(VkDevice d, VkImage i, const VkAllocationCallbacks *a) { assert(last_use[(uintptr_t)i] <= completed); }
static void free_memory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) {}
/* The presenter's own images (the HDR pass makes one to compose in). */
static int next_image = 700;
static VkResult create_image(VkDevice d, const VkImageCreateInfo *i, const VkAllocationCallbacks *a, VkImage *img) {
    assert(next_image < LAYER);
    *img = (VkImage)(uintptr_t)next_image++;
    return VK_SUCCESS;
}
static void image_needs(VkDevice d, VkImage i, VkMemoryRequirements *r) { *r = (VkMemoryRequirements){1, 1, 1}; }
static VkResult alloc_memory(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *m) {
    *m = (VkDeviceMemory)(uintptr_t)1;
    return VK_SUCCESS;
}
static VkResult bind_memory(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o) { return VK_SUCCESS; }

/* ---------- the display ---------- */
static int shown[4096], nshown, pending_slot;
static int32_t dataspace, shown_space[4096];
static VkImageBlit shown_view;
static int64_t previous_ns;
void display_dataspace(int32_t ds) { dataspace = ds; }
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
        shown_view = viewport[LAYER + pending_slot];
        shown_space[nshown] = dataspace;
        shown[nshown++] = tags[LAYER + pending_slot];
        close_presents += pending_ns - last_ns < PERIOD * 3 / 4;
        previous_ns = last_ns;
        last_ns = pending_ns;
    }
    pending_slot = -1;
    pending_ns = 0;
}
static void dispatch_feedback(void);
static int defer_dispatch;
static void refresh(void) {
    now += PERIOD;
    sc_layer_frame_timeline(now + 2 * PERIOD, now + PERIOD, PERIOD);
    if (!ncompletions) return;
    void *ctx = completions[0].ctx;
    void (*fn)(void *, void *) = completions[0].fn;
    memmove(completions, completions + 1, sizeof(completions[0]) * (size_t)--ncompletions);
    fn(ctx, (void *)(uintptr_t)1);
    if (!defer_dispatch) dispatch_feedback();
}

/* ---------- the engine ---------- */
static int engine_on, effects_on, waits, zerofg_pass, generations = 2, frame_number, engine_frames;
int vkp_framegen_run(VkCommandBuffer c, VkImage s, VkImageView v, int w, int h, VkFormat f, VkImage gens[VKP_FG_MAX_GENERATIONS]) {
    record(c);
    assert(frame_number >= 0 && frame_number < SUBMITS);
    cmds[(uintptr_t)c].engine_frame = frame_number;
    if (effects_on) assert((uintptr_t)s == EFFECT);
    tags[effects_on ? EFFECT : SCENE] = frame_number * 10 + 9;
    for (int g = 0; g < generations; g++) { gens[g] = (VkImage)(uintptr_t)(RING + g); tags[RING + g] = frame_number * 10 + g + 1; }
    engine_frames++;
    return generations;
}
int vkp_framegen_queues(void) { return engine_on && !waits && vkp_queue_supported(); }
void vkp_framegen_set_paced_route(int composed) {}
int vkp_framegen_pass_queues(void) { return !zerofg_pass && vkp_framegen_queues(); }
void adrenotools_set_context_priority(uint32_t priority) { (void)priority; }
uint32_t adrenotools_context_priority_raised(void) { return 0; }
void vkp_framegen_presented(int n) {}
void vkp_framegen_timing_submitted(void) {}
void vkp_framegen_timing_completed(void) {}
void vkp_framegen_timing_aborted(void) {}
static int history_lost;
void vkp_framegen_history_lost(void) { history_lost++; }
/* The NPU route (main's queue for it) is off here: these frames are LSFG's own on the GPU. */
int vkp_framegen_lsfg_npu(void) { return npu_selected; }
int vkp_framegen_late_real(void) { return 0; }
VkImage vkp_framegen_queued_image(int w, int h, VkFormat fmt) { return VK_NULL_HANDLE; }
void vkp_framegen_queue_drop(void) {}
int vkp_framegen_queue_out(VkCommandBuffer cmd, VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) { return 0; }
int vkp_framegen_queue_out_direct(VkCommandBuffer cmd, const VkImage *dst_images, const VkImageView *dst_views, int dst_count,
                                  VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) { return 0; }
int vkp_framegen_queue_peek(int make_room, int *w, int *h, int *ngen) { return 0; }
int vkp_framegen_queue_ready(int make_room) { return 0; }
void vkp_framegen_queue_shown(int generated) {}
void vkp_framegen_set_t2_callbacks(const fge_t2_callbacks *cb) {}
void vkp_framegen_t2_forget_fd(int fd) {}
int vkp_framegen_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, int w, int h) { return 0; }
int vkp_framegen_t2_supported(int w, int h) { return 0; }
void vkp_framegen_t2_set_rot(int rot) {}
int vkp_framegen_t2_take(int make_room, fge_t2_done *out) { return 0; }
int vkp_effects_light_upscaler(void) { return 0; }
int vkp_effects_framegen_order(void) { return 0; }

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
int vkp_effects_active(void) { return effects_on; }
int vkp_effects_upscaling(void) { return 0; }
int vkp_effects_sharpening(void) { return 0; }
int vkp_effects_postprocessing(void) { return 0; }
void vkp_effects_release_generated_sources(void) {}
int vkp_effects_prepare_generated(int in_w, int in_h, int out_w, int out_h) { return 0; }
VkImage vkp_effects_run_before_generated(VkCommandBuffer c, VkImage i, int w, int h, int *rw, int *rh) { return i; }
VkImage vkp_effects_run_generated(VkCommandBuffer c, VkImage i, int w, int h, int ow, int oh, int slot, int *rw, int *rh) { return i; }
VkFilter vkp_effects_blit_filter(void) { return VK_FILTER_NEAREST; }
void vkp_effects_set_formats(VkFormat a, VkFormat b, int pq) {}
VkImage vkp_effects_run(VkCommandBuffer c, VkImage i, int w, int h, int ow, int oh, int *rw, int *rh) {
    *rw = w; *rh = h;
    return effects_on ? (VkImage)(uintptr_t)EFFECT : i;
}
void vkp_effects_forget_image(VkImage i) {}
const void *vkp_framegen_device_features(VkInstance i, PFN_vkGetInstanceProcAddr p, VkPhysicalDevice d) { return NULL; }
void vkp_framegen_device_ready(VkDevice d, VkQueue q, uint32_t f, int e) {}
void vkp_framegen_device_lost(void) {}
int vkp_framegen_active(void) { return engine_on; }
void vkp_framegen_set_layer_timing(int layer) {}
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
static int hdr_encodes;
int hdrc_encode(VkCommandBuffer c, VkImage a, VkImage b, VkFormat f, int w, int h, const struct hdrc_params *p) {
    if (!hdr_encodes) return -1;
    record(c);
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)a;
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)b;
    return 0;
}
void blendp_bind_device(VkDevice d) {}
void blendp_destroy(void) {}
void blendp_forget_image(VkImage i) {}
void blendp_begin_frame(void) {}
int blendp_draw(VkCommandBuffer c, VkImage s, VkFormat sf, int sw, int sh, int sg, VkImage d, VkFormat df, int dw, int dh, const VkImageBlit *b) { return -1; }
int droiddeck_color_requested(void) { return 0; }
float droiddeck_color_sdr_white(void) { return 203.0f; }
float droiddeck_color_desired_headroom(const struct droiddeck_color *c, char *why, size_t n) { return 0.0f; }
void droiddeck_color_note_headroom_request(float r) {}
void droiddeck_color_frame_shown(const struct droiddeck_color *c, int path, uint32_t f) {}

/* ---------- the cases ---------- */
static struct vkp_draw draw;
static void frame(void) {
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, NULL) >= 0);
}
/* What happens between two game frames: the GPU ends `done` passes, and the panel refreshes three times. */
static void between(int done) {
    finish(done);
    sc_layer_queue_pump(0);
    refresh(); refresh(); refresh();
}
static void drain(void) {
    for (int i = 0; i < 200; i++) { finish(1); sc_layer_queue_pump(0); refresh(); }
    assert(sc_layer_queue_fd() < 0);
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

static void order(void) {
    for (int i = 0; i < 400; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(1); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(in_order() == 400 && nshown == 400 * 3 && blocked == 0 && idles == 0 && close_presents == 0);
}

/* Leave six pictures outstanding at a four-refresh cadence. The next group loses one generated picture. */
static void cut_colour(void) {
    for (int i = 0; i < 2; i++) {
        frame();
        finish(1);
        sc_layer_queue_pump(0);
        now += 4 * PERIOD;
        sc_layer_frame_timeline(now + 2 * PERIOD, now + PERIOD, PERIOD);
    }
    struct droiddeck_color color = {.dataspace = DROIDDECK_ADATASPACE_BT2020_PQ};
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, &color, NULL) == 2);
    color.dataspace = DROIDDECK_ADATASPACE_UNKNOWN;
    assert(nshown == 6 && dataspace == DROIDDECK_ADATASPACE_UNKNOWN);
    finish(1);
    sc_layer_queue_pump(0);
    assert(nshown == 8 && shown[6] == 31 && shown[7] == 39);
    assert(last_ns - previous_ns == PERIOD);
    assert(shown_space[6] == DROIDDECK_ADATASPACE_BT2020_PQ && shown_space[7] == DROIDDECK_ADATASPACE_BT2020_PQ);
    frame();
    drain();
    assert(dataspace == DROIDDECK_ADATASPACE_UNKNOWN);
}

/* The GPU is always two frames behind, as a game that fills it leaves it. */
static void behind(void) {
    for (int i = 0; i < 400; i++) {
        frame();
        refresh();
        if (i >= 2) finish(1);
        sc_layer_queue_pump(0);
        refresh(); refresh();
    }
    drain();
    assert(in_order() == 400 && nshown == 400 * 3 && blocked == 0 && idles == 0 && close_presents == 0);
}

/* The GPU does less than the game asks: the next frame waits for it, and no more than the ring is on its way. */
static void slow(void) {
    check_limit = 1;
    for (int i = 0; i < 200; i++) {
        frame();
        between(i % 3 == 0);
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

/* Some frames are waited for: they never overtake a queued one that is still shown. */
static void mixed(void) {
    frame();
    assert(exports == 1 && !blocked && !completed && !nshown && sc_layer_queue_fd() >= 0);
    waits = 1;
    frame();
    assert(exports == 1 && blocked == 1 && completed == 2 && sc_layer_queue_fd() < 0);
    assert(nshown == 6 && shown[2] == 19 && shown[5] == 29);
    waits = 0;
    frame();
    assert(exports == 2 && blocked == 1 && completed == 2 && nshown == 6 && sc_layer_queue_fd() >= 0);
    between(1);
    assert(in_order() == 3 && shown[nshown - 1] == 39);

    srand(3);
    for (int i = 0; i < 300; i++) {
        waits = i % 7 == 0;
        frame();
        for (int e = 0; e < 3; e++) { finish(rand() % 2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(in_order() > 250 && blocked > 0);
}

/* Shown another way from now on: nothing on its way follows, and the extra layer pictures go. */
static void stopped(void) {
    for (int i = 0; i < 40; i++) { frame(); between(3); }
    assert(layer_pool() == 16);
    frame(); frame(); frame(); finish(1); sc_layer_queue_pump(0);
    const int before = nshown;
    assert(sc_layer_queue_fd() >= 0);
    sc_layer_hide();
    assert(sc_layer_queue_fd() < 0);
    for (int i = 0; i < 40; i++) between(2);
    assert(nshown == before);
    frame(); frame(); frame();
    const int hidden = frame_number, until = nshown;
    sc_layer_hide();   /* and shown again at once */
    for (int i = 0; i < 10; i++) { frame(); between(3); }
    for (int i = until; i < nshown; i++) assert(shown[i] / 10 > hidden);
    assert(nshown > until);
    drain();
    engine_on = 0;
    sc_layer_hide();
    drain();
    sc_layer_hide();
    assert(layer_pool() == 8 && vkp_queue_mark() == 0);
    in_order();
}

/* No display picture is free: the pass is sent all the same, because the engine's next frame needs what it leaves there. */
static void no_room(void) {
    int dropped = 0;
    for (int i = 0; i < 60; i++) {   /* no refresh: the display gives nothing back */
        struct sc_layer_submission submission = {0};
        frame_number++;
        assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, &submission) >= 0);
        assert(submission.dropped == !submission.queued);
        dropped += submission.dropped;
    }
    assert(dropped > 0);
    assert(engine_frames == 60 && submitted == 60);
    drain();
    for (int i = 1; i <= 60; i++) assert(engine_done[i] == 1);
    in_order();
}

/* With no frame queued there is nothing of it: no objects, no idle wait, the stock pool, one submission and one wait a frame. */
static void off(void) {
    engine_on = 0;
    const int c = next_cmd, f = next_fence, s = next_sem;
    for (int i = 0; i < 50; i++) { frame(); between(0); vkp_queue_settle(); }
    assert(submitted == 50 && blocked == 50 && idles == 0 && exports == 0 && nshown == 150 && in_order() == 50);
    assert(next_cmd == c && next_fence == f && next_sem == s && layer_pool() == 8);
    assert(vkp_queue_mark() == 0 && vkp_queue_passed(0) && sc_layer_queue_fd() < 0);
}

/* Frames recorded with another engine are waited for even while LSFG's queue is on, and they don't need its larger pool. */
static void off_queued(void) {
    for (int i = 0; i < 50; i++) { frame(); between(0); vkp_queue_settle(); }
    assert(submitted == 50 && blocked == 50 && exports == 0 && nshown == 150 && in_order() == 50);
    assert(sc_layer_queue_fd() < 0 && layer_pool() == 8);
}

/* A pass the compositor sent the direct way is waited for, even when LSFG's queue came on after it chose that route: a direct
 * pass has no real slot to queue. */
static void direct(void) {
    for (int i = 0; i < 50; i++) {
        frame_number++;
        assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 0, NULL, NULL) >= 0);
        between(0);
        vkp_queue_settle();
    }
    assert(submitted == 50 && blocked == 50 && exports == 0 && vkp_queue_mark() == 0 && sc_layer_queue_fd() < 0);
}

/* A composed HDR picture on the game's layer is waited for even while LSFG's queue is on, and it doesn't need the queue's
 * larger pool. */
static void hdr(void) {
    static const unsigned char is_hdr[1] = {1};
    const struct vkp_hdr_frame hf = {.is_hdr = is_hdr, .peak_nits = 1000.0f, .tonemap = 1};
    hdr_encodes = 1;
    for (int i = 0; i < 50; i++) {
        frame_number++;
        assert(sc_layer_present_generated(&draw, 1, &hf, 64, 64, 1, NULL, NULL) >= 0);
        between(0);
        vkp_queue_settle();
    }
    assert(submitted == 50 && blocked == 50 && exports == 0 && nshown == 150 && in_order() == 50);
    assert(vkp_queue_mark() == 0 && sc_layer_queue_fd() < 0 && layer_pool() == 8);
}

/* Discarded frames whose fence cannot be copied for their pictures: the pictures stay taken while the GPU may still write
 * them, and are free again once it has finished. */
static void no_copy(void) {
    for (int i = 0; i < 40; i++) { frame(); between(3); }
    frame(); frame();
    assert(sc_layer_queue_fd() >= 0);
    fail_dup = 1;
    sc_layer_hide();
    fail_dup = 0;
    for (int i = 0; i < 8; i++) refresh();   /* the display gives back all it holds */
    const int parked = layer_busy();
    assert(sc_layer_queue_fd() < 0 && parked == 2 * (generations + 1));   /* both frames' pictures */
    sc_layer_hide();
    assert(layer_busy() == parked && layer_pool() == 16);
    finish(SUBMITS);
    engine_on = 0;
    sc_layer_hide();
    assert(layer_busy() == 0 && layer_pool() == 8);
}

/* A client's picture is marked until the GPU has read it. */
static void marks(void) {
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

/* The GPU refuses a pass or its fence: frames are waited for from then on. */
static void refused(const char *what) {
    for (int i = 0; i < 20; i++) { frame(); between(3); }
    if (!strcmp(what, "pass")) fail_submit = 1;
    if (!strcmp(what, "fence")) fail_export = 1;
    const int before = nshown;
    frame_number++;
    const int result = sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, NULL);
    if (fail_submit) assert(result < 0 && nshown == before);
    else assert(fail_export && result >= 0 && nshown == before + 3 && shown[nshown - 1] == frame_number * 10 + 9);
    assert(sc_layer_queue_fd() < 0 && !vkp_queue_supported());
    fail_submit = fail_export = 0;
    for (int i = 0; i < 20; i++) { frame(); between(3); }
    assert(!vkp_queue_supported() && vkp_queue_mark() == 0 && sc_layer_queue_fd() < 0);
    for (uint64_t m = 1; m < 30; m++) assert(vkp_queue_passed(m));
    assert(in_order() == (result < 0 ? 40 : 41) && shown[nshown - 1] == frame_number * 10 + 9);
}

/* A bit per Wayland request. A terminal event consumes it, even if its surface lives on. */
struct wl_list { uint64_t requests; };
struct surface_state { struct wl_list feedback; };
struct surface {
    struct wl_list feedback, pending_feedback;
    struct surface_state *waiting;
    struct surface *children, *child_link, *link;
};
static struct surface *g_surfaces;
#define wl_list_for_each(it, list, link) for ((it) = *(list); (it); (it) = (it)->link)
static struct { unsigned undrawn; } g_pace;
static uint64_t presented, discarded, released;
static int64_t when;
static int64_t now_ns(void) { return now; }
static int64_t presented_ns(int64_t t) { return t; }
static void wl_list_init(struct wl_list *list) { list->requests = 0; }
static int wl_list_empty(struct wl_list *list) { return !list->requests; }
static void wl_list_insert_list(struct wl_list *list, struct wl_list *from) { list->requests |= from->requests; }
static void feedback_release_all(struct wl_list *list) {
    assert(!(list->requests & (presented | discarded | released)));
    released |= list->requests;
    wl_list_init(list);
}
static unsigned feedback_discard_all(struct wl_list *list) {
    assert(!(list->requests & (presented | discarded)));
    discarded |= list->requests;
    unsigned n = __builtin_popcountll(list->requests);
    wl_list_init(list);
    return n;
}
#include <stdatomic.h>
static atomic_int g_output_refresh_mhz = 60000;
static atomic_uint g_refresh_generation;
static int g_fps_limit = 30, g_release_unpaced;
static uint32_t feedback_period;
static int full_scene;
static void feedback_present_all(struct wl_list *list, int64_t t, uint32_t refresh_ns) {
    if (wl_list_empty(list)) return;
    assert(full_scene || (nshown && shown[nshown - 1] % 10 == 9));
    assert(!(list->requests & (presented | discarded)));
    presented |= list->requests;
    feedback_period = refresh_ns;
    when = t;
    wl_list_init(list);
}
#include <poll.h>
#include <linux/sync_file.h>
#include <pthread.h>
enum { WL_EVENT_READABLE = 1 };
int display_fence = -1, unlatched;
static int fence_status = 1, fail_feedback_watch, fail_fence_info;
static unsigned fence_points = 1;
static int64_t fence_timestamp;
static int test_ioctl(int fd, unsigned long request, struct sync_file_info *info) {
    assert(request == SYNC_IOC_FILE_INFO && fd >= 0);
    if (fail_fence_info) { errno = EIO; return -1; }
    struct pollfd p = {fd, POLLIN, 0};
    info->status = poll(&p, 1, 0) == 1 ? fence_status : 0;
    if (info->num_fences && info->num_fences < fence_points) { errno = EINVAL; return -1; }
    if (info->num_fences) {
        struct sync_fence_info *points = (struct sync_fence_info *)(uintptr_t)info->sync_fence_info;
        const unsigned latest = fence_points / 2;
        for (unsigned i = 0; i < fence_points; i++)
            points[i].timestamp_ns = fence_timestamp - (i == latest ? 0 : PERIOD);
    }
    info->num_fences = fence_points;
    return 0;
}
#define ioctl test_ioctl
static struct wl_event_source {
    int fd;
    int (*callback)(int, uint32_t, void *);
    void *data;
} watch, events[64], *g_answer_source;
static int fail_watch, watches, removals;
#include <sys/timerfd.h>
static struct wl_event_source retry_timer;
static int fail_timer_watch, fail_timer_arm;
static int retry_display_feedback(int fd, uint32_t mask, void *data);
static int test_timer_settime(int fd, int flags, const struct itimerspec *timer, struct itimerspec *old) {
    if (fail_timer_arm && timer->it_value.tv_nsec) { errno = ENOMEM; return -1; }
    return timerfd_settime(fd, flags, timer, old);
}
#define timerfd_settime test_timer_settime
static int retry_scheduled(void) {
    if (!retry_timer.callback) return 0;
    struct itimerspec timer;
    assert(timerfd_gettime(retry_timer.fd, &timer) == 0);
    return timer.it_interval.tv_nsec != 0;
}
static void retry_tick(void) {
    assert(retry_scheduled());
    struct pollfd p = {retry_timer.fd, POLLIN, 0};
    assert(poll(&p, 1, 1000) == 1);
    retry_timer.callback(retry_timer.fd, WL_EVENT_READABLE, retry_timer.data);
}
static struct wl_display *g_display;
static struct wl_event_loop *wl_display_get_event_loop(struct wl_display *d) { return NULL; }
int vkp_framegen_answer_fd(void) { return -1; }
static int on_engine_answer(int fd, uint32_t mask, void *data) { abort(); }
static int on_pictures_finished(int fd, uint32_t mask, void *data);
static int flushes;
static void wl_display_flush_clients(struct wl_display *d) { flushes++; }
static struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *loop, int fd, uint32_t mask,
                                                     int (*cb)(int, uint32_t, void *), void *data) {
    assert(fd >= 0);
    if (cb == retry_display_feedback) {
        if (fail_timer_watch) return NULL;
        retry_timer = (struct wl_event_source){fd, cb, data};
        return &retry_timer;
    }
    if (cb != on_pictures_finished) {
        if (fail_feedback_watch) return NULL;
        for (int i = 0; i < 64; i++) {
            if (events[i].callback) continue;
            events[i] = (struct wl_event_source){fd, cb, data};
            return &events[i];
        }
        abort();
    }
    watches++;
    if (fail_watch) return NULL;
    watch = (struct wl_event_source){fd, cb, data};
    return &watch;
}
static void wl_event_source_remove(struct wl_event_source *source) {
    if (source == &watch) removals++;
    source->callback = NULL;
}
static void dispatch_feedback(void) {
    for (int i = 0; i < 64; i++) {
        struct wl_event_source *e = &events[i];
        if (!e->callback) continue;
        struct pollfd p = {e->fd, POLLIN, 0};
        if (poll(&p, 1, 0) == 1) e->callback(e->fd, WL_EVENT_READABLE, e->data);
    }
}
static int fail_wake;
static int test_eventfd(unsigned int value, int flags) {
    if (fail_wake) { errno = EMFILE; return -1; }
    return eventfd(value, flags);
}
#define eventfd test_eventfd
#include "queued_feedback.inc"
#undef eventfd
#undef timerfd_settime
#undef ioctl

static void tracked_frame(struct surface *s, uint64_t requests) {
    struct sc_layer_submission submission = {0};
    s->feedback.requests = requests;
    frame_number++;
    struct queued_feedback *reserved = reserve_layer_feedback(s, &submission, 1);
    const int waits_before = blocked;
    const int result = sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, &submission);
    if (submission.use_compositor) {
        assert(result < 0 && !reserved && !submission.dropped && !submission.submitted && !submission.queued);
        assert(s->feedback.requests == requests && !((presented | discarded) & requests));
        full_scene = 1;   /* render_scene's successful swapchain branch */
        feedback_present_all(&s->feedback, now, feedback_refresh_ns());
        full_scene = 0;
        return;
    }
    assert(result >= 0);
    layer_feedback(s, submission, reserved);
    if (submission.dropped) {
        assert(!reserved && !submission.queued && !submission.submitted);
        assert((discarded & requests) == requests && !(presented & requests));
    } else if (submission.wait_for_gpu) {
        assert(!submission.queued && blocked > waits_before);
        assert(requests ? reserved && submission.submitted : !submission.submitted);
        assert(!((presented | discarded) & requests));
    } else assert(submission.queued);
    assert(wl_list_empty(&s->feedback));
}

static void queue_redraw(struct surface *s) {
    generations = 0;
    struct sc_layer_submission submission = {0};
    assert(!reserve_layer_feedback(s, &submission, 1));
    submission.feedback.redraw = 1;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, &submission) == 0);
    assert(submission.queued);
    layer_feedback(s, submission, NULL);
}

static void redraw_zoom(void) {
    struct surface s = {0};
    generations = 0;
    tracked_frame(&s, 1);
    finish(1);
    sc_layer_queue_pump(0);
    assert(nshown == 1 && !mapped_left);
    vk_present_set_zoom(2.0f);
    for (int i = 0; i < 2; i++) {
        queue_redraw(&s);
        finish(1);
        sc_layer_queue_pump(0);
        assert(nshown == 2 && mapped_left == 16);
    }
    vk_present_set_zoom(1.0f);
    queue_redraw(&s);
    finish(1);
    sc_layer_queue_pump(0);
    assert(nshown == 3 && !mapped_left);
    drain();
    assert(presented == 1 && !discarded);
}

static void history_only(int clip, int reject) {
    struct surface s = {.feedback.requests = 1};
    struct sc_layer_submission submission = {0};
    struct queued_feedback *reserved = reserve_layer_feedback(&s, &submission, 1);
    assert(reserved);
    if (clip) force_clip = 1;
    else hold_display_slots();
    fail_submit = reject;
    frame_number++;
    const int result = sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, &submission);
    assert(result == (reject ? -1 : 0) && submission.dropped == !reject);
    assert(!submission.queued && !submission.submitted && layer_was_clipped() == clip);
    assert(engine_frames == 1 && submitted == !reject && !nshown && history_lost == reject);
    if (reject) {
        finish_feedback(reserved);
        assert(s.feedback.requests == 1 && !discarded && !vkp_queue_supported());
    } else {
        layer_feedback(&s, submission, reserved);
        finish(1);
        assert(discarded == 1 && engine_done[1] == 1);
    }
    assert(!g_feedback_pending);
}

static void redraw_geometry(int waited) {
    struct surface s = {0};
    generations = 0;
    fail_timer_arm = !!waited;
    const unsigned request = waited == 2 ? 0 : 1;
    tracked_frame(&s, request);
    if (waited) assert(nshown == 1 && !sc_layer_queue_needs_retry());
    fail_timer_arm = 0;
    finish(1);
    sc_layer_queue_pump(0);
    assert(nshown == 1 && !presented);
    for (int i = 0; i < 5; i++) {
        if (i == 1) { draw.sx = 8; draw.sw = 56; }
        if (i == 3) { draw.dx = 2; draw.dw = 62; }
        queue_redraw(&s);
        finish(1);
        sc_layer_queue_pump(0);
        assert(nshown == 1 + (i >= 1) + (i >= 3) && !presented);
        assert(shown_view.srcOffsets[0].x == (i >= 1 ? 8 : 0) && shown_view.srcOffsets[1].x == 64);
        assert(shown_view.dstOffsets[0].x == (i >= 3 ? 2 : 0) && shown_view.dstOffsets[1].x == 64);
    }
    drain();
    assert(presented == request && !discarded && nshown == 3);
}

static void redraw(void) {
    struct surface s = {0};
    for (int tick = 0; tick < 60; ++tick) {
        if (!(tick % 2)) {
            generations = 1;
            tracked_frame(&s, 1ull << (tick / 2));
        } else {
            queue_redraw(&s);
        }
        finish(1);
        sc_layer_queue_pump(0);
        refresh();
    }
    drain();
    assert(nshown == 60 && in_order() == 30 && presented == (1ull << 30) - 1 && !discarded);
}

static void fifo_handoff(void) {
    struct surface s = {0};
    assert(sc_layer_prepare_fifo());
    use_fifo_backdrop();
    sc_layer_begin_scene();
    tracked_frame(&s, 1);
    assert(sc_layer_scene_queued() && !sc_layer_needs_backdrop());
    assert(vkp_child_backdrop(64, 64) == 0);
    assert(!layer_covered() && !nshown && !presented && !discarded);
    finish(1);
    sc_layer_queue_pump(0);
    assert(layer_covered() && nshown == 3 && shown[2] == 19);
    refresh(); refresh();
    assert(!presented && !discarded);
    refresh();
    assert(presented == 1 && when == now && !discarded);
    sc_layer_begin_scene();
    assert(!sc_layer_scene_queued() && sc_layer_needs_backdrop());
    frame();
    assert(sc_layer_scene_queued());
    drain();
    assert(in_order() == 2 && presented == 1 && !discarded);
}

static void feedback(void) {
    struct surface s = {0};
    tracked_frame(&s, 3);
    tracked_frame(&s, 4);
    sc_layer_queue_pump(0);
    assert(!presented && !discarded && !nshown);
    refresh();
    finish(1);
    sc_layer_queue_pump(0);
    assert(!presented && !discarded && nshown == 3 && shown[2] == 19);
    refresh(); refresh();
    assert(!presented);
    refresh();
    assert(presented == 3 && when == now && !discarded);
    assert(feedback_period == 16666666 && feedback_refresh_ns() == 33333333);
    engine_on = 0;   /* fence callback before the next render */
    finish(1);
    sc_layer_queue_pump(0);
    assert(presented == 3 && discarded == 4 && nshown == 3 && sc_layer_queue_fd() < 0);
}

extern int gpu_status, gpu_query_error;
static void gpu_query_failure(void) {
    struct surface s = {0};
    gpu_query_error = 1;
    tracked_frame(&s, 1);
    tracked_frame(&s, 0);
    between(1);
    assert(presented == 1 && !discarded && nshown == 3 && !idles && !blocked);
    between(1);
    assert(nshown == 6 && !idles && !blocked);
    assert(vkp_output_status(0, 0) == VK_ERROR_UNKNOWN);
    assert(vkp_output_status(vkp_output_serial() + 1, 0) == VK_ERROR_UNKNOWN);
    tracked_frame(&s, 2);
    probe_failure = VK_ERROR_DEVICE_LOST;
    between(1);
    assert(nshown == 6 && discarded == 2 && !idles && !blocked);
    probe_failure = VK_SUCCESS;
}

static void lost_fence(VkDevice d, VkFence f, const VkAllocationCallbacks *a) {}
static void lost_sem(VkDevice d, VkSemaphore s, const VkAllocationCallbacks *a) {}
static void lost_device(VkDevice d, const VkAllocationCallbacks *a) {}
static void gpu_query_recovered(void) {
    frame();
    const uint64_t old = vkp_output_serial();
    assert(vkp_output_status(old, 0) == VK_TIMEOUT);
    finish(1);
    g_vk.DestroyFence = lost_fence;
    g_vk.DestroySemaphore = lost_sem;
    g_vk.DestroyDevice = lost_device;
    present_recover();
    assert(vkp_queue_supported() && vkp_output_status(old, 0) == VK_ERROR_UNKNOWN);
    gpu_query_error = 1;
    sc_layer_queue_pump(0);
    assert(!nshown && sc_layer_queue_fd() < 0);
    frame();
    between(1);
    assert(nshown == 3 && shown[2] == 29);
}

static void gpu_query_pending(int request, int cancel) {
    struct surface s = {0};
    tracked_frame(&s, request);
    watch_queued_frames();
    assert(g_pictures_source && watch.callback);
    finish(1);
    gpu_query_error = 1;
    probe_failure = VK_TIMEOUT;
    watch.callback(watch.fd, WL_EVENT_READABLE, watch.data);
    assert(!g_pictures_source && sc_layer_queue_needs_retry() && retry_scheduled());
    retry_tick();
    assert(!nshown && !presented && !discarded && !blocked && !idles);
    if (cancel) sc_layer_surface_gone(&s);
    probe_failure = VK_SUCCESS;
    retry_tick();
    assert(!sc_layer_queue_needs_retry() && !g_pictures_source && !blocked && !idles);
    assert(nshown == (cancel ? 0 : 3) && !presented);
    drain();
    assert(!retry_scheduled() && presented == (cancel ? 0 : request) && discarded == (cancel ? request : 0));
}

static void gpu_failure(void) {
    struct surface s = {0};
    tracked_frame(&s, 1);
    gpu_status = -EIO;
    between(1);
    assert(!nshown && !presented && discarded == 1 && !layer_busy());
    gpu_status = 1;
    tracked_frame(&s, 2);
    between(1);
    assert(nshown == 3 && shown[2] == 29 && presented == 2 && discarded == 1);
}

static void display_handoff(int first_status) {
    struct surface old = {0}, next = {0};
    const unsigned n = QUEUE_FEEDBACK_SLOTS / 2;
    assert(n < 31);
    const unsigned overflow = 1u << (n + 1);
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    const int first = display_fence;
    tracked_frame(&old, 1);
    between(1);
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    for (unsigned i = 1; i < n; i++) {
        tracked_frame(&old, 1u << i);
        between(1);
    }
    assert(!presented && !discarded);
    const int before = nshown;
    tracked_frame(&old, overflow);
    between(1);
    assert(nshown == before + 3 && !presented && !discarded);
    struct surface *receiver = first_status ? &old : &next;
    sc_layer_select_surface(receiver);
    int delayed = display_fence;
    display_fence = -1;
    if (first_status) {
        fence_timestamp = now - PERIOD;
        fence_status = first_status;
        assert(eventfd_write(first, 1) == 0);   /* signalled before Wayland dispatch */
    }
    tracked_frame(receiver, 1u << n);
    const unsigned dropped = first_status < 0;
    assert(presented == (unsigned)(first_status > 0) && discarded == dropped);
    if (first_status > 0) assert(when == (fence_points > 4 ? now : fence_timestamp));
    fence_status = 1;
    between(1);
    assert(presented == ((1u << n) | (first_status > 0)) && discarded == dropped);
    if (!first_status) {
        fence_timestamp = now - PERIOD;
        assert(eventfd_write(first, 1) == 0);
        dispatch_feedback();
        assert(presented == ((1u << n) | 1) && when == fence_timestamp && !discarded);
    }
    close(first);
    assert(eventfd_write(delayed, 1) == 0);
    dispatch_feedback();
    close(delayed);
    assert(presented == (4u << n) - 2 + (first_status >= 0) && discarded == dropped);
    for (int i = 0; i < 64; i++) assert(!events[i].callback);
}

static void display_full(void) {
    struct surface a = {0}, b = {0}, c = {0};
    const unsigned n = sizeof(g_queued_feedback) / sizeof(g_queued_feedback[0]);
    assert(n < 63);
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    for (unsigned i = 0; i < n; i++) {
        struct surface *s = i < QUEUE_FEEDBACK_SLOTS / 2 ? &a : &b;
        sc_layer_select_surface(s);
        tracked_frame(s, UINT64_C(1) << i);
        between(1);
    }
    assert(!presented && !discarded);
    const int before = nshown;
    const uint64_t overflow = UINT64_C(1) << n;
    sc_layer_select_surface(&c);
    tracked_frame(&c, overflow);
    between(1);
    assert(nshown == before && presented == overflow && !discarded);
    assert(eventfd_write(display_fence, 1) == 0);
    close(display_fence);
    display_fence = -1;
    tracked_frame(&c, overflow << 1);   /* one ready slot is enough before dispatch */
    assert(presented == (1 | overflow) && !discarded);
    between(1);
    assert(presented == ((overflow << 2) - 1) && !discarded);
    for (int i = 0; i < 64; i++) assert(!events[i].callback);
}

static struct surface *closing;
void test_fence_handoff(void) {
    if (!closing) return;
    detach_display_feedback(closing);
    closing = NULL;
    assert(!presented && !discarded);
}

static void display_handoff_destroy(void) {
    struct surface s = {0};
    display_fence = eventfd(1, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 1);
    fence_timestamp = now + PERIOD;
    closing = &s;   /* destroy after Android gets the fence, before the compositor gets it */
    defer_dispatch = 1;
    between(1);
    assert(!closing && !presented && !discarded);
    close(display_fence);
    display_fence = -1;
    tracked_frame(&s, 2);   /* the surface address is already in use again */
    defer_dispatch = 0;
    dispatch_feedback();
    dispatch_feedback();
    assert(presented == 1 && when == fence_timestamp && !discarded);
    between(1);
    assert(presented == 3 && !discarded);
}

static void display_shutdown(void) {
    struct surface s = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 1);
    between(1);   /* Wayland is watching the display fence */
    defer_dispatch = 1;
    tracked_frame(&s, 2);
    between(1);   /* the second completion is still on the wake fd */
    fence_timestamp = now - PERIOD;
    assert(eventfd_write(display_fence, 1) == 0);
    assert(!presented && !discarded);
    close(display_fence);
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 64);
    between(1);   /* no signal on this display fence */
    unlatched = 1;
    tracked_frame(&s, 128);
    between(1);
    unlatched = 0;
    tracked_frame(&s, 256);   /* still in the GPU queue */
    struct surface_state waiting = {.feedback.requests = 4};
    struct surface other = {.feedback.requests = 8, .pending_feedback.requests = 16, .waiting = &waiting};
    g_surfaces = &s;
    s.link = &other;
    s.feedback.requests = 32;
    sc_layer_hide();
    finish_display_feedback();
    const uint64_t dropped = 60 | 128 | 256;
    assert(presented == 3 && when == fence_timestamp && discarded == dropped && released == 64);
    assert(!g_feedback_pending && !retry_scheduled());
    for (int i = 0; i < 64; i++) assert(!events[i].callback);
    dispatch_feedback();
    finish_display_feedback();
    assert(presented == 3 && discarded == dropped && released == 64);
    close(display_fence);
}

static void display_teardown(void) {
    struct surface s = {0}, live = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&live, 1);
    between(1);
    tracked_frame(&s, 2);
    between(1);
    assert(!presented && !discarded);
    fence_timestamp = now - PERIOD;
    assert(eventfd_write(display_fence, 1) == 0);
    detach_display_feedback(&s);   /* before the fence watch runs */
    assert(!presented && !discarded);
    dispatch_feedback();
    assert(presented == 3 && when == fence_timestamp && !discarded);

    defer_dispatch = 1;   /* Android has called back but Wayland has yet to read the wake fd */
    tracked_frame(&s, 4);
    between(1);
    detach_display_feedback(&s);
    dispatch_feedback();
    dispatch_feedback();
    assert(presented == 7 && when == fence_timestamp && !discarded);
    fence_status = -EIO;
    tracked_frame(&s, 8);
    between(1);
    detach_display_feedback(&s);
    dispatch_feedback();
    dispatch_feedback();
    assert(presented == 7 && discarded == 8);
    fence_status = 1;
    assert(eventfd_read(display_fence, &(eventfd_t){0}) == 0);
    tracked_frame(&s, 16);
    between(1);
    detach_display_feedback(&s);
    dispatch_feedback();
    assert(presented == 7 && discarded == 8);
    assert(eventfd_write(display_fence, 1) == 0);
    dispatch_feedback();
    assert(presented == 23 && discarded == 8);
    close(display_fence);
    display_fence = -1;
    tracked_frame(&s, 32);
    between(1);
    const int64_t completed_at = now;
    refresh();
    detach_display_feedback(&s);
    dispatch_feedback();
    assert(presented == 55 && when == completed_at && discarded == 8);
    defer_dispatch = 0;
    dispatch_feedback();
    for (int i = 0; i < 64; i++) assert(!events[i].callback);
}

static void display_disconnect(void) {
    struct surface s = {0};
    tracked_frame(&s, 1);
    finish(1);
    sc_layer_queue_pump(0);
    detach_display_feedback(&s);
    struct queued_feedback *old = &g_queued_feedback[0];
    assert(old->serial && !old->owner && old->list.requests == 1);
    const uint64_t serial = old->serial;
    wl_list_init(&old->list);   /* disconnect destroys the remaining feedback resource */
    tracked_frame(&s, 2);
    assert(old->serial && old->serial != serial);
    between(1);
    assert(!presented && !discarded);
    drain();
    assert(presented == 2 && !discarded);
}

static void display_reservation_unused(void) {
    struct surface s = {0};
    s.feedback.requests = 1;
    struct sc_layer_submission submission = {0};
    struct queued_feedback *reserved = reserve_layer_feedback(&s, &submission, 1);
    assert(reserved && retry_scheduled());
    zerofg_pass = 1;    /* engine selection changed after the compositor chose the route */
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, &submission) >= 0);
    assert(!submission.queued && !submission.dropped && nshown == 3);
    layer_feedback(&s, submission, reserved);
    assert(!g_feedback_pending && !retry_scheduled() && !reserved->serial);
    assert(s.feedback.requests == 1 && !presented && !discarded);
    feedback_present_all(&s.feedback, now, feedback_refresh_ns());
    assert(presented == 1 && feedback_period == 33333333);
}

static void display_wake_unavailable(void) {
    struct surface s = {0};
    fail_wake = unlatched = 1;
    tracked_frame(&s, 3);
    assert(nshown == 3 && !presented && !discarded && g_feedback_pending);
    retry_tick();
    assert(!presented && !discarded);
    between(1);
    retry_tick();
    assert(!presented && discarded == 3);
    fail_wake = unlatched = 0;
    tracked_frame(&s, 4);
    between(1);
    assert(nshown == 6 && presented == 4 && discarded == 3 && !g_feedback_pending);
    s.feedback.requests = 8;
    struct sc_layer_submission submission = {0};
    assert(!reserve_layer_feedback(&s, &submission, 0));
    assert(submission.wait_for_gpu && s.feedback.requests == 8 && discarded == 3);
}

static void display_unavailable(void) {
    struct surface s = {0};
    fail_wake = fail_timer_arm = 1;
    tracked_frame(&s, 1);
    assert(!nshown && presented == 1 && !discarded && !g_feedback_pending);
    fail_timer_arm = 0;
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 2);
    between(1);
    retry_tick();
    assert(nshown == 3 && presented == 1 && !discarded);
    fence_timestamp = now - PERIOD;
    assert(eventfd_write(display_fence, 1) == 0);
    retry_tick();
    assert(presented == 3 && !discarded && when == fence_timestamp && !retry_scheduled());
    close(display_fence);
}

static void display_retry_unavailable(void) {
    struct surface s = {0};
    fail_timer_watch = 1;
    tracked_frame(&s, 1);
    between(1);
    assert(nshown == 3 && presented == 1 && !discarded && !retry_scheduled());
    fail_timer_watch = 0;
    fail_timer_arm = unlatched = 1;
    tracked_frame(&s, 2);
    between(1);
    assert(nshown == 6 && presented == 1 && discarded == 2 && !retry_scheduled());
    fail_timer_arm = unlatched = 0;
    tracked_frame(&s, 4);
    assert(retry_scheduled());
    between(1);
    assert(nshown == 9 && shown[8] == 39 && presented == 5 && discarded == 2 && !retry_scheduled());
    finish_display_feedback();
    assert(!retry_timer.callback && g_feedback_retry_fd < 0 && !g_feedback_pending);
}

static void display_watch_failure(void) {
    struct surface s = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 1);
    tracked_frame(&s, 2);
    assert(retry_scheduled());
    fail_timer_watch = fail_timer_arm = 1;   /* cannot create or rearm any timer after submission */
    fail_feedback_watch = 1;
    between(2);
    refresh(); refresh(); refresh();
    assert(!presented && !discarded);
    retry_tick();
    assert(!presented && !discarded);
    detach_display_feedback(&s);
    fence_timestamp = now - PERIOD;
    assert(eventfd_write(display_fence, 1) == 0);
    retry_tick();   /* no new render */
    assert(presented == 3 && !discarded && when == fence_timestamp && !retry_scheduled());
    fail_feedback_watch = fail_timer_watch = fail_timer_arm = 0;
    tracked_frame(&s, 4);
    fail_feedback_watch = 1;
    fence_status = -EIO;
    between(1);
    if (retry_scheduled()) retry_tick();
    assert(presented == 3 && discarded == 4 && !retry_scheduled());
    close(display_fence);
    for (int i = 0; i < 64; i++) assert(!events[i].callback);
}

static void display_fence_copy_failure(void) {
    struct surface s = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 1);
    fail_dup = EMFILE;
    between(1);
    assert(nshown == 3 && presented == 1 && when == now && !discarded && !g_feedback_pending);
    tracked_frame(&s, 2);
    fail_dup = ENFILE;
    between(1);
    assert(nshown == 6 && presented == 3 && when == now && !discarded && !g_feedback_pending);
    fail_dup = 0;
    tracked_frame(&s, 4);
    between(1);
    assert(presented == 3 && !discarded);
    fence_timestamp = now;
    assert(eventfd_write(display_fence, 1) == 0);
    dispatch_feedback();
    assert(presented == 7 && when == fence_timestamp && !g_feedback_pending);
    close(display_fence);
    display_fence = -1;
    tracked_frame(&s, 8);
    finish(1);
    sc_layer_queue_pump(0);
    refresh(); refresh();
    errno = EMFILE;
    refresh();
    assert(presented == 15 && when == now && !discarded);
    unlatched = 1;
    tracked_frame(&s, 16);
    fail_dup = EMFILE;
    between(1);
    assert(presented == 15 && discarded == 16 && !g_feedback_pending);
}

static void display_estimate(void) {
    struct surface s = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    fail_fence_info = 1;
    tracked_frame(&s, 1);
    between(1);
    const int64_t completed = now;
    refresh();
    assert(!presented && !discarded);
    assert(eventfd_write(display_fence, 1) == 0);
    dispatch_feedback();
    assert(presented == 1 && when == completed && !discarded);
    close(display_fence);
    fail_fence_info = 0;
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    fail_timer_arm = 1;
    tracked_frame(&s, 2);
    fail_feedback_watch = 1;
    assert(!retry_scheduled() && presented == 1 && !discarded);
    between(1);
    assert(presented == 3 && when == now && !discarded && !g_feedback_pending);
    close(display_fence);
}

static void display_mode_switch(void) {
    struct surface s = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 1);
    between(1);
    fence_timestamp = now;
    assert(eventfd_write(display_fence, 1) == 0);
    atomic_store(&g_output_refresh_mhz, 120000);
    atomic_fetch_add(&g_refresh_generation, 1);
    dispatch_feedback();
    assert(presented == 1 && when == fence_timestamp && !feedback_period);
    close(display_fence);
    display_fence = -1;
    tracked_frame(&s, 2);
    between(1);
    assert(presented == 3 && feedback_period == 8333333);
    tracked_frame(&s, 4);
    atomic_store(&g_output_refresh_mhz, 60000);
    atomic_fetch_add(&g_refresh_generation, 1);
    atomic_store(&g_output_refresh_mhz, 120000);
    atomic_fetch_add(&g_refresh_generation, 1);
    between(1);
    assert(presented == 7 && !feedback_period && !discarded);
}

static void display_completion(void) {
    struct surface s = {0};
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    tracked_frame(&s, 1);
    between(1);
    dispatch_feedback();
    assert(!presented && !discarded);
    fence_timestamp = now + PERIOD;
    refresh(); refresh();
    assert(eventfd_write(display_fence, 1) == 0);
    dispatch_feedback();
    assert(presented == 1 && when == fence_timestamp && when < now);
    fence_status = -1;
    tracked_frame(&s, 2);
    between(1);
    dispatch_feedback();
    assert(discarded == 2 && presented == 1);
    close(display_fence);
    display_fence = -1;
    unlatched = 1;
    tracked_frame(&s, 4);
    between(1);
    assert(discarded == 6 && presented == 1);
    unlatched = 0;
    tracked_frame(&s, 8);
    finish(1);
    sc_layer_queue_pump(0);
    finish_display_feedback();   /* compositor shutdown */
    tracked_frame(&s, 16);
    between(1);   /* old callback after the same slot was reused */
    assert(discarded == 6 && released == 8 && presented == 1);
    drain();
    assert(presented == 17 && discarded == 6 && released == 8);
    fail_feedback_watch = 1;
    const int before = nshown;
    tracked_frame(&s, 32);
    between(1);
    assert(discarded == 6 && released == 8 && presented == 17 && nshown == before + 3);
    retry_tick();
    assert(discarded == 6 && presented == 49 && !g_feedback_pending);
    for (int i = 0; i < 64; i++) assert(!events[i].callback);
}

static void feedback_drop(void) {
    struct surface s = {0};
    tracked_frame(&s, 1);
    sc_layer_surface_gone(&s);
    assert(discarded == 1);
    tracked_frame(&s, 2);   /* the old surface's address may already be in use again */
    between(1);
    assert(!nshown && !presented && discarded == 1);
    sc_layer_hide();
    assert(discarded == 3 && g_pace.undrawn == 2);
    drain();
    tracked_frame(&s, 4);
    between(1);
    assert(presented == 4 && discarded == 3);
    s.feedback.requests = 8;
    layer_feedback(&s, (struct sc_layer_submission){0}, NULL);
    assert(s.feedback.requests == 8);
    layer_feedback(&s, (struct sc_layer_submission){.dropped = 1}, NULL);
    assert(wl_list_empty(&s.feedback) && discarded == 11);
}

static void surface_gone(void) {
    struct surface old = {0}, live = {0}, parent = {.children = &old};
    tracked_frame(&old, 0);
    tracked_frame(&live, 1);
    tracked_frame(&old, 2);
    cancel_layer_tree(&parent, 0);
    assert(discarded == 2 && !nshown && !presented);
    between(1);
    assert(!nshown);
    between(2);
    assert(nshown == 3 && shown[2] == 29 && presented == 1 && discarded == 2);
    tracked_frame(&old, 4);  /* a new surface at the same address */
    between(1);
    assert(nshown == 6 && shown[5] == 49 && presented == 5 && discarded == 2);
}

static void handoff(void) {
    struct surface a = {0}, b = {0};
    tracked_frame(&a, 1);
    tracked_frame(&a, 0);
    finish(1);
    sc_layer_select_surface(&b);   /* both windows stay mapped */
    tracked_frame(&b, 2);          /* pumps the ready picture of a */
    assert(!nshown && !presented && discarded == 1 && completed == 1);
    sc_layer_select_surface(&b);
    between(2);
    assert(nshown == 3 && shown[2] == 39 && presented == 2 && discarded == 1);
    tracked_frame(&b, 4);
    sc_layer_select_surface(NULL);
    between(1);
    assert(nshown == 3 && presented == 2 && discarded == 5);
}

static void watch_cancel(int off) {
    struct surface s = {0};
    tracked_frame(&s, 1);
    watch_queued_frames();
    assert(g_pictures_source == &watch && watch.callback);
    finish(1);
    if (off) engine_on = 0;
    else cancel_layer_tree(&s, 0);
    assert(watch.callback(watch.fd, WL_EVENT_READABLE, watch.data) == 0);
    assert(!nshown && !presented && discarded == 1 && !g_pictures_source && sc_layer_queue_fd() < 0);
    engine_on = 1;
    tracked_frame(&s, 2);
    between(1);
    assert(nshown == 3 && shown[2] == 29 && presented == 2 && discarded == 1);
}

static void watch_dispatch(void) {
    frame();
    frame();
    watch_queued_frames();
    const int first = watch.fd;
    for (int pass = 0; pass < 2; ++pass) {
        assert(g_pictures_source == &watch && watch.callback && watch.fd == sc_layer_queue_fd());
        assert(watches == pass + 1 && removals == pass);
        if (pass) assert(watch.fd != first);
        struct pollfd p = {watch.fd, POLLIN, 0};
        assert(poll(&p, 1, 0) == 0);
        finish(1);
        assert(poll(&p, 1, 0) == 1 && (p.revents & POLLIN));
        assert(watch.callback(watch.fd, WL_EVENT_READABLE, watch.data) == 0);
        assert(in_order() == pass + 1 && shown[nshown - 1] == (pass + 1) * 10 + 9);
        assert(flushes == pass + 1);
    }
    assert(!g_pictures_source && !watch.callback && removals == 2 && sc_layer_queue_fd() < 0);
}

static void watch_reuse(void) {
    reuse_export = 1;
    frame();
    watch_queued_frames();
    const int first = watch.fd;
    assert(g_pictures_source && watches == 1 && !removals && first == sc_layer_queue_fd());
    between(1);
    assert(sc_layer_queue_fd() < 0);
    frame();
    assert(first == sc_layer_queue_fd());
    watch_queued_frames();
    assert(g_pictures_source && watches == 2 && removals == 1 && watch.fd == first);
    between(1);
    watch_queued_frames();
    assert(!g_pictures_source && removals == 2 && in_order() == 2);
}

static void watch_failure(void) {
    struct surface s = {0};
    tracked_frame(&s, 1);
    watch_queued_frames();
    tracked_frame(&s, 2);
    watch_queued_frames();
    assert(watches == 1 && !removals && g_pictures_source && watch.fd == sc_layer_queue_fd());
    tracked_frame(&s, 4);
    finish(1);
    sc_layer_queue_pump(0);   /* a render gets to the first fence before its callback */
    fail_watch = fail_dup = 1;
    watch_queued_frames();
    assert(watches == 2 && removals == 1 && !g_pictures_source && sc_layer_queue_fd() >= 0);
    assert(!presented && !discarded && completed == 1 && !idles);
    fail_timer_arm = 1;   /* only the timer already reserved for feedback is available */
    retry_tick();
    assert(!g_pictures_source && completed == 1 && in_order() == 1);
    finish(1);
    retry_tick();
    assert(sc_layer_queue_fd() >= 0 && in_order() == 2);
    finish(1);
    retry_tick();   /* no more draws to advance the queue */
    assert(sc_layer_queue_fd() < 0 && in_order() == 3 && !presented && !discarded);
    while (ncompletions) refresh();
    assert(presented == 7 && !retry_scheduled() && !idles);
    fail_watch = fail_dup = fail_timer_arm = 0;
    tracked_frame(&s, 8);
    watch_queued_frames();
    assert(g_pictures_source && watch.fd == sc_layer_queue_fd());
    between(1);
    watch_queued_frames();
    assert(!g_pictures_source && removals == 2 && presented == 15 && !discarded);
}

static void watch_without_feedback(void) {
    frame();
    fail_watch = 1;
    watch_queued_frames();
    assert(!g_pictures_source && retry_scheduled());
    finish(1);
    retry_tick();
    assert(in_order() == 1 && !retry_scheduled() && sc_layer_queue_fd() < 0);
    frame();
    watch_queued_frames();
    fail_watch = 0;
    retry_tick();
    assert(g_pictures_source && watch.fd == sc_layer_queue_fd() && retry_scheduled());
    between(1);
    watch_queued_frames();
    assert(in_order() == 2 && !g_pictures_source && !retry_scheduled());
}

static void reserve_without_feedback(void) {
    struct surface s = {0};
    fail_timer_watch = 1;
    tracked_frame(&s, 0);
    assert(sc_layer_queue_fd() < 0 && !retry_scheduled() && in_order() == 1);
    fail_timer_watch = 0;
    fail_timer_arm = 1;
    tracked_frame(&s, 0);
    assert(sc_layer_queue_fd() < 0 && !retry_scheduled() && in_order() == 2);
    fail_timer_arm = 0;
    while (ncompletions) refresh();

    tracked_frame(&s, 0);
    watch_queued_frames();
    assert(g_pictures_source && retry_scheduled() && !g_feedback_pending);
    tracked_frame(&s, 0);
    watch_queued_frames();
    fail_watch = fail_timer_watch = fail_timer_arm = fail_dup = 1;
    finish(1);
    sc_layer_queue_pump(0);
    watch_queued_frames();
    for (int i = 0; i < 5; i++) retry_tick();   /* GPU still busy beyond the synchronous recovery budget */
    assert(!g_pictures_source && sc_layer_queue_fd() >= 0 && in_order() == 3);
    finish(1);
    retry_tick();
    assert(in_order() == 4 && sc_layer_queue_fd() < 0 && !retry_scheduled());
    assert(!presented && !discarded && !idles);
}

static int budget_wait;
int test_poll(struct pollfd *fds, nfds_t n, int timeout) {
    if (!budget_wait || timeout <= 0) return poll(fds, n, timeout);
    ++budget_wait;
    if (budget_wait == 2) {
        assert(timeout == 100);
        now += 21000000;
        errno = EINTR;
        return -1;
    } else if (budget_wait == 3) {
        assert(timeout == 79);
        now += 42000000;
        finish(1);
    } else {
        assert(budget_wait == 4 && timeout == 37);
        now += 37000000;
        errno = EINTR;
        return -1;
    }
    return poll(fds, n, 0);
}

static void watch_no_timer(void) {
    fail_watch = fail_timer_watch = 1;
    frame();
    finish(1);
    watch_queued_frames();
    assert(in_order() == 1 && sc_layer_queue_fd() < 0 && !retry_scheduled());
    frame();
    frame();
    budget_wait = fail_dup = 1;
    watch_queued_frames();   /* first fence takes 63 ms, second is still busy at the deadline */
    assert(budget_wait == 4 && completed == 2 && in_order() == 2 && !idles && sc_layer_queue_fd() < 0);
    budget_wait = fail_watch = fail_timer_watch = fail_dup = 0;
    drain();
    frame();
    between(1);
    assert(in_order() == 3 && shown[nshown - 1] == 49);
}

static void overlay(void) {
    assert(framegen_composed_pass(0, 1, 0));
    const int composed = framegen_composed_pass(0, 1, 1);
    assert(!composed);
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, composed, NULL, NULL) >= 0);
    assert(submitted == 1 && blocked == 1 && !exports && sc_layer_queue_fd() < 0);
}

int fail_transaction;
static void feedback_refused(void) {
    struct surface s = {0};
    tracked_frame(&s, 1);
    fail_transaction = generations + 1;   /* only the real picture is refused */
    between(1);
    assert(nshown == 2 && shown[1] == 12 && !presented && discarded == 1);
    tracked_frame(&s, 2);
    between(1);
    assert(nshown == 5 && shown[4] == 29 && presented == 2 && discarded == 1);
}

enum handoff_kind { OTHER_WINDOW, REUSED_ADDRESS, REMAP, REMAP_PARENT, RESELECT, RESHOW };
static void backlog_handoff(enum handoff_kind kind) {
    struct surface a = {0}, b = {0}, parent = {.children = &a};
    generations = 0;
    for (int i = 0; i < 8; i++) {
        tracked_frame(&a, 1u << i);
        finish(1);
        sc_layer_queue_pump(0);
    }
    assert(nshown == 8 && ncompletions == 8 && sc_layer_queue_fd() < 0);
    if (kind == REUSED_ADDRESS || kind == REMAP) cancel_layer_tree(&a, 0);
    if (kind == REUSED_ADDRESS) detach_display_feedback(&a);
    if (kind == REMAP_PARENT) cancel_layer_tree(&parent, 0);
    if (kind == RESELECT) sc_layer_select_surface(&b);
    if (kind == RESHOW) sc_layer_hide();
    struct surface *next = kind == OTHER_WINDOW ? &b : &a;
    sc_layer_select_surface(next);
    tracked_frame(next, kind == REUSED_ADDRESS ? 0 : 256);
    finish(1);
    sc_layer_queue_pump(0);
    assert(in_order() == 9 && !presented && !discarded);
    for (int i = 0; i < 8; i++) refresh();
    assert(presented == 255 && !discarded);
    /* Late completions for the old owner must not reduce the new owner's count. */
    for (int i = 9; i <= 16; i++) {
        tracked_frame(next, 1u << i);
        finish(1);
        sc_layer_queue_pump(0);
    }
    assert(in_order() == 16 && !discarded && sc_layer_queue_needs_retry());
    drain();
    assert(in_order() == 17 && presented == (kind == REUSED_ADDRESS ? 0x1feff : 0x1ffff));
}

static void feedback_backlog(void) {
    struct surface s = {0};
    generations = 0;
    for (int i = 0; i < 9; i++) {
        tracked_frame(&s, 1u << i);
        finish(1);
        sc_layer_queue_pump(0);
    }
    assert(!presented && nshown == 8 && !discarded && sc_layer_queue_needs_retry());
    watch_queued_frames();
    refresh();
    retry_tick();
    assert(nshown == 9 && !sc_layer_queue_needs_retry());
    drain();
    assert(presented == 511 && !discarded && !retry_scheduled());
}

static void backlog_crop(int cancel) {
    struct surface s = {0};
    generations = 0;
    for (int i = 0; i < 8; i++) {
        tracked_frame(&s, 0);
        finish(1);
        sc_layer_queue_pump(0);
    }
    for (int x = 2; x <= 8; x += 6) {
        draw.sx = x;
        draw.sw = 64 - x;
        queue_redraw(&s);
        watch_queued_frames();
        finish(1);
        if (watch.callback) watch.callback(watch.fd, WL_EVENT_READABLE, watch.data);
        else retry_tick();
        assert(nshown == 8 && !g_pictures_source && sc_layer_queue_needs_retry());
    }
    retry_tick();
    assert(nshown == 8 && !shown_view.srcOffsets[0].x);
    if (cancel) sc_layer_surface_gone(&s);
    refresh();
    retry_tick();
    assert(!sc_layer_queue_needs_retry() && !retry_scheduled());
    assert(nshown == (cancel ? 8 : 9));
    assert(shown_view.srcOffsets[0].x == (cancel ? 0 : 8));
    drain();
}

static void backlog_submission(int failure) {
    struct surface s = {0};
    generations = 0;
    for (int i = 0; i < 8; i++) {
        tracked_frame(&s, 0);
        finish(1);
        sc_layer_queue_pump(0);
    }
    draw.sx = 2;
    draw.sw = 62;
    tracked_frame(&s, 1);
    finish(1);
    sc_layer_queue_pump(0);
    watch_queued_frames();
    assert(nshown == 8 && sc_layer_queue_needs_retry());
    generations = 2;    /* backpressure leaves one intermediate before the original */
    draw.sx = 8;
    draw.sw = 56;
    tracked_frame(&s, 2);
    fail_transaction = failure;
    finish(1);
    sc_layer_queue_pump(0);
    watch_queued_frames();
    assert(!presented);
    if (failure == 1) {
        assert(nshown == 8 && discarded == 2 && sc_layer_queue_needs_retry());
        refresh();
        retry_tick();
        assert(nshown == 9 && shown[8] == 99 && shown_view.srcOffsets[0].x == 2);
    } else {
        assert(!sc_layer_queue_needs_retry() && shown[8] == 101);
        assert(nshown == (failure ? 9 : 10) && discarded == (failure ? 3 : 1));
    }
    drain();
    assert(nshown == (failure ? 9 : 10) && !g_feedback_pending && !retry_scheduled());
    assert(presented == (failure == 1 ? 1 : failure == 2 ? 0 : 2));
}

static void backlog_original(void) {
    struct surface s = {0};
    generations = 0;
    for (int i = 0; i < 8; i++) {
        tracked_frame(&s, 0);
        finish(1);
        sc_layer_queue_pump(0);
    }
    tracked_frame(&s, 1);
    finish(1);
    sc_layer_queue_pump(0);
    assert(nshown == 8 && sc_layer_queue_needs_retry());
    tracked_frame(&s, 2);
    /* Room for both by the time the newer one is ready. */
    refresh(); refresh();
    finish(1);
    sc_layer_queue_pump(0);
    assert(nshown == 9 && shown[8] == 109 && discarded == 1 && !sc_layer_queue_needs_retry());
    drain();
    assert(nshown == 9 && presented == 2 && discarded == 1);
}

static void backlog_replacement(int cancel) {
    struct surface s = {0};
    generations = 0;
    for (int i = 0; i < 8; i++) {
        tracked_frame(&s, 0);
        finish(1);
        sc_layer_queue_pump(0);
    }
    draw.sx = 2;
    draw.sw = 62;
    tracked_frame(&s, 1);
    finish(1);
    sc_layer_queue_pump(0);
    watch_queued_frames();
    assert(sc_layer_queue_needs_retry() && !g_pictures_source);
    draw.sx = 8;
    draw.sw = 56;
    tracked_frame(&s, 2);
    watch_queued_frames();
    retry_tick();   /* The newer GPU submission is not ready. */
    assert(nshown == 8 && sc_layer_queue_needs_retry() && g_pictures_source && !discarded);
    if (cancel) sc_layer_surface_gone(&s);
    finish(1);
    gpu_status = -EIO;
    watch.callback(watch.fd, WL_EVENT_READABLE, watch.data);
    gpu_status = 1;
    assert(discarded == (cancel ? 3 : 2) && !presented && !g_pictures_source);
    refresh();
    if (retry_scheduled()) retry_tick();
    assert(nshown == (cancel ? 8 : 9) && shown_view.srcOffsets[0].x == (cancel ? 0 : 2));
    drain();
    assert(!sc_layer_queue_needs_retry() && !retry_scheduled());
    assert(presented == (cancel ? 0 : 1) && discarded == (cancel ? 3 : 2));
}

static void export_feedback(int latched) {
    struct surface s = {0};
    struct sc_layer_submission submission = {0};
    s.feedback.requests = 1;
    struct queued_feedback *reserved = reserve_layer_feedback(&s, &submission, 1);
    assert(reserved);
    fail_export = 1;
    unlatched = !latched;
    display_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(display_fence >= 0);
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, &submission) == 2);
    assert(idles == 1 && nshown == 3 && !submission.queued && submission.submitted);
    layer_feedback(&s, submission, reserved);
    assert(!s.feedback.requests && !presented && !discarded);
    refresh(); refresh();
    assert(!presented && !discarded);
    refresh();
    if (latched) {
        assert(!presented && !discarded);
        fence_timestamp = now + PERIOD;
        refresh();
        assert(eventfd_write(display_fence, 1) == 0);
        dispatch_feedback();
        assert(presented == 1 && when == fence_timestamp && !discarded);
    } else assert(!presented && discarded == 1);
    assert(!g_feedback_pending);
    close(display_fence);
}

static void export_then_switch(int fail) {
    frame();
    between(1);
    fail_replacement = fail;
    fail_export = 1;
    frame();
    assert(in_order() == 2 && !vkp_queue_supported() && !vkp_queue_mark());
    assert(idles == 1 && sc_layer_queue_fd() < 0);
    fail_export = 0;
    npu_selected = 1;
    assert(vkp_queue_supported() == !fail);
    assert(retired == !fail);
    if (!fail) {
        /* Wrap the shared ring to signal the replacement semaphore again. */
        for (int i = 0; i <= VKP_QUEUE_FRAMES; i++) {
            int fd = send_npu_output();
            assert(fd >= 0);
            finish(1);
            assert(poll(&(struct pollfd){fd, POLLIN, 0}, 1, 0) == 1);
            close(fd);
        }
    }
    npu_selected = 0;
    assert(!vkp_queue_supported());
}

static void export_unknown(void) {
    fail_export = 1;
    idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, NULL) < 0);
    assert(idles == 1 && submitted == 1 && !completed && !nshown && sc_layer_queue_fd() < 0);
    assert(vkp_completion_unknown() && !vkp_device_lost() && !vkp_queue_supported());
    npu_selected = 1;
    assert(!vkp_queue_supported() && !retired && subs[0].sem && sems[subs[0].sem].pending);
}

static void export_lost(void) {
    fail_export = 1;
    idle_result = VK_ERROR_DEVICE_LOST;
    frame_number++;
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL, NULL) < 0);
    assert(vkp_device_lost() && submitted == 1 && !nshown && sc_layer_queue_fd() < 0);
    npu_selected = 1;
    assert(!vkp_queue_supported() && !retired);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    const char *name = argv[1];
    g_vk = (struct vk_api){.AllocateCommandBuffers = alloc_cmds, .CreateFence = create_fence, .CreateSemaphore = create_sem, .DestroySemaphore = destroy_sem,
        .GetDeviceProcAddr = proc, .ResetCommandBuffer = reset_cmd, .BeginCommandBuffer = begin_cmd, .EndCommandBuffer = end_cmd,
        .CmdPipelineBarrier = barrier, .CmdClearColorImage = clear, .CmdBlitImage = blit, .QueueSubmit = submit,
        .WaitForFences = wait_fences, .ResetFences = reset_fence, .DeviceWaitIdle = idle, .DestroyImage = destroy_image,
        .DestroySwapchainKHR = destroy_swapchain, .DestroySurfaceKHR = destroy_surface,
        .FreeMemory = free_memory, .CreateImage = create_image, .GetImageMemoryRequirements = image_needs,
        .AllocateMemory = alloc_memory, .BindImageMemory = bind_memory};
    present_setup();
    layer_setup();
    draw = (struct vkp_draw){test_image(GAME, 1), 0, 0, 64, 64, 0, 0, 64, 64, 0};
    engine_on = 1;
    pending_slot = -1;
    refresh();
    if (!strcmp(name, "order")) order();
    else if (!strcmp(name, "redraw")) redraw();
    else if (!strcmp(name, "redraw-waited")) redraw_geometry(1);
    else if (!strcmp(name, "redraw-no-request")) redraw_geometry(2);
    else if (!strcmp(name, "backlog-crop")) backlog_crop(0);
    else if (!strcmp(name, "backlog-replacement")) backlog_replacement(0);
    else if (!strcmp(name, "backlog-none")) backlog_submission(1);
    else if (!strcmp(name, "backlog-partial")) backlog_submission(2);
    else if (!strcmp(name, "backlog-all")) backlog_submission(0);
    else if (!strcmp(name, "backlog-original")) backlog_original();
    else if (!strcmp(name, "backlog-cancel-both")) backlog_replacement(1);
    else if (!strcmp(name, "display-mode-switch")) display_mode_switch();
    else if (!strcmp(name, "backlog-cancel")) backlog_crop(1);
    else if (!strcmp(name, "gpu-query")) gpu_query_failure();
    else if (!strcmp(name, "gpu-query-recovered")) gpu_query_recovered();
    else if (!strcmp(name, "gpu-pending")) gpu_query_pending(1, 0);
    else if (!strcmp(name, "gpu-pending-no-request")) gpu_query_pending(0, 0);
    else if (!strcmp(name, "gpu-pending-cancel")) gpu_query_pending(1, 1);
    else if (!strcmp(name, "redraw-queued")) redraw_geometry(0);
    else if (!strcmp(name, "redraw-zoom")) redraw_zoom();
    else if (!strcmp(name, "history-full")) history_only(0, 0);
    else if (!strcmp(name, "history-clipped")) history_only(1, 0);
    else if (!strcmp(name, "history-full-fail")) history_only(0, 1);
    else if (!strcmp(name, "history-clipped-fail")) history_only(1, 1);
    else if (!strcmp(name, "fifo-handoff")) fifo_handoff();
    else if (!strcmp(name, "feedback")) feedback();
    else if (!strcmp(name, "feedback-drop")) feedback_drop();
    else if (!strcmp(name, "display-estimate")) display_estimate();
    else if (!strcmp(name, "display-completion")) display_completion();
    else if (!strcmp(name, "display-fence-copy")) display_fence_copy_failure();
    else if (!strcmp(name, "display-watch-failure")) display_watch_failure();
    else if (!strcmp(name, "display-unavailable")) display_unavailable();
    else if (!strcmp(name, "display-retry-unavailable")) display_retry_unavailable();
    else if (!strcmp(name, "display-wake-unavailable")) display_wake_unavailable();
    else if (!strcmp(name, "display-unused")) display_reservation_unused();
    else if (!strcmp(name, "display-teardown")) display_teardown();
    else if (!strcmp(name, "display-shutdown")) display_shutdown();
    else if (!strcmp(name, "display-disconnect")) display_disconnect();
    else if (!strcmp(name, "display-handoff-destroy")) display_handoff_destroy();
    else if (!strcmp(name, "display-handoff")) display_handoff(0);
    else if (!strcmp(name, "display-full")) display_full();
    else if (!strcmp(name, "display-ready")) display_handoff(1);
    else if (!strcmp(name, "display-failed")) display_handoff(-EIO);
    else if (!strcmp(name, "display-two")) { fence_points = 2; display_handoff(1); }
    else if (!strcmp(name, "display-three")) { fence_points = 3; display_handoff(1); }
    else if (!strcmp(name, "display-many")) { fence_points = 5; display_handoff(1); }
    else if (!strcmp(name, "gpu-failure")) gpu_failure();
    else if (!strcmp(name, "surface-gone")) surface_gone();
    else if (!strcmp(name, "overlay")) overlay();
    else if (!strcmp(name, "watch")) watch_failure();
    else if (!strcmp(name, "watch-no-feedback")) watch_without_feedback();
    else if (!strcmp(name, "watch-no-timer")) watch_no_timer();
    else if (!strcmp(name, "reserve-no-feedback")) reserve_without_feedback();
    else if (!strcmp(name, "watch-off")) watch_cancel(1);
    else if (!strcmp(name, "watch-null")) watch_cancel(0);
    else if (!strcmp(name, "watch-dispatch")) watch_dispatch();
    else if (!strcmp(name, "watch-reuse")) watch_reuse();
    else if (!strcmp(name, "handoff")) handoff();
    else if (!strcmp(name, "feedback-backlog")) feedback_backlog();
    else if (!strcmp(name, "backlog-handoff")) backlog_handoff(OTHER_WINDOW);
    else if (!strcmp(name, "backlog-reuse")) backlog_handoff(REUSED_ADDRESS);
    else if (!strcmp(name, "backlog-remap")) backlog_handoff(REMAP);
    else if (!strcmp(name, "backlog-parent")) backlog_handoff(REMAP_PARENT);
    else if (!strcmp(name, "backlog-reselect")) backlog_handoff(RESELECT);
    else if (!strcmp(name, "backlog-reshow")) backlog_handoff(RESHOW);
    else if (!strcmp(name, "feedback-refused")) feedback_refused();
    else if (!strcmp(name, "export-feedback")) export_feedback(1);
    else if (!strcmp(name, "export-unlatched")) export_feedback(0);
    else if (!strcmp(name, "export-unknown")) export_unknown();
    else if (!strcmp(name, "export-lost")) export_lost();
    else if (!strcmp(name, "export-switch")) export_then_switch(0);
    else if (!strcmp(name, "export-replacement-failed")) export_then_switch(1);
    else if (!strcmp(name, "effects")) { effects_on = 1; order(); }
    else if (!strcmp(name, "behind")) behind();
    else if (!strcmp(name, "cut-colour")) cut_colour();
    else if (!strcmp(name, "slow")) slow();
    else if (!strcmp(name, "mixed")) mixed();
    else if (!strcmp(name, "stopped")) stopped();
    else if (!strcmp(name, "no-room")) no_room();
    else if (!strcmp(name, "off")) off();
    else if (!strcmp(name, "zerofg")) { zerofg_pass = 1; off_queued(); }
    else if (!strcmp(name, "direct")) direct();
    else if (!strcmp(name, "hdr")) hdr();
    else if (!strcmp(name, "no-copy")) no_copy();
    else if (!strcmp(name, "marks")) marks();
    else if (!strcmp(name, "uneven")) uneven();
    else if (!strncmp(name, "refused-", 8)) refused(name + 8);
    else return 2;
    return 0;
}
#endif
