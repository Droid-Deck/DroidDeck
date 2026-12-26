/* The presenter (vk_present.c) and the display layer (sc_layer.c), both unmodified, with a GPU and a display that stop the
 * test at every misuse. test_queued_frames.py compiles this file once for each part. */
#define _GNU_SOURCE
#include <stdint.h>

struct vkp_image;
struct vkp_image *test_image(uintptr_t image, int dmabuf);
void test_game_size(struct vkp_image *game, int size);
void test_game_rect(struct vkp_image *game, int w, int h);
void present_set_surface_rot(int deg);
void present_set_zoom(float zoom);
void present_set_extent(int w, int h);
void layer_last_geometry(int src[4], int dst[4], int *xform);
void layer_test_rotate_t2_crop(int out_rot, int t2_w, int t2_h, const int r[8], int rr[8]);
void test_blittable(struct vkp_image *img, int yes);
void test_storage_ok(struct vkp_image *img, int yes);
void present_setup(void);
void layer_setup(void);
void ordinary_targets(void);
int layer_time_asked(int last_of_group);
int layer_pool(void);
void layer_blittable(int yes);
void layer_storage_ok(int yes);
void layer_refill(void);
void layer_enable_t2_alloc(int on);
int layer_t2_live_ahbs(void);
int layer_t2_in_refs(int idx);
int layer_t2_in_sf_busy(int idx);
int layer_t2_out_busy_count(void);
int layer_waiting(void);
void layer_swap_next(int fails);
int layer_swap_pending(void);
int layer_queue_reserve(void);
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
    *img = (struct vkp_image){.image = (VkImage)image, .w = 64, .h = 64, .dmabuf = dmabuf, .blit_dst = !dmabuf, .fmt = SCENE_FMT, .source_fd = -1};
    return img;
}

static struct vkp_draw shm_draw;
struct vkp_draw *shm_frame(void) {
    shm_draw = (struct vkp_draw){test_image(7, 0), 0, 0, 64, 64, 0, 0, 64, 64, 0};
    shm_draw.img->blit_dst = 0;
    return &shm_draw;
}
int shm_in_general(void) { return shm_draw.img->in_general; }
int shm_pass(int abort);
/* A pass recorded after an abandoned one. */
int shm_queued_after_abort(void) {
    int rw, rh;
    if (shm_pass(1) != -1 || vkp_pass_begin_queued(0, &rw, &rh) < 0) return -1;
    return vkp_pass_queue() != VK_NULL_HANDLE;
}
int shm_blit(void) {
    const struct vkp_blit blit = {.src = shm_draw.img, .dst = test_image(1100, 0), .wait_fd = -1, .src_fd = -1};
    return vkp_blit_images(&blit, 1);
}
int shm_pass(int abort) {
    int rw, rh;
    struct vkp_image *dst = test_image(1100, 0);
    if (vkp_pass_begin(64, 64, &shm_draw, 1, &rw, &rh) != 0 || shm_draw.img->in_general) return -2;
    if (abort) { vkp_pass_abort(); return -1; }
    return vkp_pass_copy_to(dst, -1);
}
void shm_split_begin(void) {
    const VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    shm_draw = (struct vkp_draw){.img = test_image(7, 0)};
    shm_draw.img->blit_dst = 0;
    g_vk.ResetCommandBuffer(g_cmds[0], 0);
    g_vk.BeginCommandBuffer(g_cmds[0], &bi);
    g_effects_draws = &shm_draw;
    g_effects_draw_count = 1;
}
int shm_split_send(int *in_general) {
    const int r = vkp_submit_recorded(g_cmds[0]);
    *in_general = shm_draw.img->in_general;
    g_effects_draw_count = 0;
    return r;
}

void test_game_size(struct vkp_image *game, int size) { game->w = game->h = g_scene.w = g_scene.h = size; }
void test_game_rect(struct vkp_image *game, int w, int h) { game->w = g_scene.w = w; game->h = g_scene.h = h; }
void present_set_surface_rot(int deg) {
    g_surface_transform_known = 1;
    if (deg == 90) g_surface_transform = VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR;
    else if (deg == 270) g_surface_transform = VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR;
    else g_surface_transform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
}
void present_set_zoom(float zoom) { g_zoom = zoom; g_map.valid = 0; }
void present_set_extent(int w, int h) { g_extent = g_caps_extent = (VkExtent2D){(uint32_t)w, (uint32_t)h}; g_map.valid = 0; }
void test_blittable(struct vkp_image *img, int yes) { img->blit_dst = yes; }
void test_storage_ok(struct vkp_image *img, int yes) { img->storage_ok = yes; }

void present_setup(void) {
    g_dev_state = 1;
    g_drm_modifiers = 1;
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
    g_vk.CreateFence(g_dev, &fi, NULL, &g_split_fence);
    g_vk.AllocateCommandBuffers(g_dev, &ai, g_cmds);
}

static VkResult acquire(VkDevice d, VkSwapchainKHR s, uint64_t t, VkSemaphore sem, VkFence f, uint32_t *i) { *i = 0; return VK_SUCCESS; }
int present_render(int w, int h, const struct vkp_draw *draw) {
    g_vk.AcquireNextImageKHR = acquire;
    g_swap_extra = vkp_framegen_extra_images();
    return vkp_render(w, h, draw, 1);
}
int present_quarantined(void) { return vkp_completion_unknown(); }

#elif defined(PART_LAYER)
#include <sys/mman.h>
#include <time.h>
int test_clock(clockid_t id, struct timespec *t);
#include <stdlib.h>
static int fail_calloc;
#define calloc(n, size) (fail_calloc ? NULL : calloc(n, size))
#define clock_gettime test_clock
#include "sc_layer.c"
#include <assert.h>

void ordinary_targets(void) {
    const int64_t p = 8333333, gap = 3 * p / 2;
    for (int i = 1; i <= 300; i++) {
        int64_t t = i * 3 * p;
        assert(separate_present_target(t, p, gap, 1) == t);
        assert(separate_present_target(t, p, gap, 1) == t + p);
        assert(separate_present_target(t, p, gap, 1) == t + p);
    }
    int64_t t = 1000 * p;
    assert(separate_present_target(t, p, gap, 1) == t);
    assert(separate_present_target(t, p, p, 1) == t);
    assert(separate_present_target(t, 2 * p, 3 * p, 1) == t);
    assert(separate_present_target(t, 2 * p, 3 * p, 0) == t);
    assert(separate_present_target(t, 2 * p, 3 * p, 1) == t);
}

static int g_time_asked;
static void note_time(ASurfaceTransaction *t, int64_t ns) { g_time_asked = 1; }
int layer_time_asked(int last_of_group) {
    void (*kept)(ASurfaceTransaction *, int64_t) = api.setDesiredPresentTime;
    api.setDesiredPresentTime = note_time;
    g_time_asked = 0;
    if (last_of_group) { g_group_frames = 2; g_group_index = 1; }
    apply_present_time(NULL, 1, 0);
    api.setDesiredPresentTime = kept;
    return g_time_asked;
}

ASurfaceTransaction *display_begin(void);
void display_buffer(uintptr_t img, int t2_fd);
void display_complete(void *ctx, void (*fn)(void *, void *));
void display_time(int64_t ns);
void display_apply(void);

#define LAYER_IMAGE 1000
struct AHardwareBuffer {
    int slot;
    int dynamic;
    int w, h;
    uint32_t stride;
    int fd;
    int refcount;
    struct {
        int version;
        int numFds;
        int numInts;
        int data[4];
    } nh;
};
static struct AHardwareBuffer g_ahbs[POOL_MAX];
static int g_t2_alloc_enabled;
static int g_t2_live_ahbs;
static ASurfaceControl *create_sc(ANativeWindow *w, const char *n) { return (ASurfaceControl *)(uintptr_t)7; }
static void release_sc(ASurfaceControl *s) {}
static ASurfaceTransaction *tx_create(void) { return (ASurfaceTransaction *)(uintptr_t)8; }
static void tx_delete(ASurfaceTransaction *t) {}
static void tx_apply(ASurfaceTransaction *t) { display_apply(); }
static void set_buffer(ASurfaceTransaction *t, ASurfaceControl *s, AHardwareBuffer *b, int fd) {
    if (b >= g_ahbs && b < g_ahbs + POOL_MAX) {
        display_buffer(LAYER_IMAGE + (uintptr_t)b->slot, -1);
        return;
    }
    if (b && b->dynamic) {
        struct layer *l = layer_of(SC_LAYER_GAME);
        for (int i = 0; i < POOL_MAX; i++) {
            if (l->slots[i].ahb == b && l->slots[i].img) {
                display_buffer((uintptr_t)vkp_image_vk_handle(l->slots[i].img), -1);
                return;
            }
        }
        display_buffer(0, b->fd);
        return;
    }
    display_buffer(0, -1);
}
static void set_z(ASurfaceTransaction *t, ASurfaceControl *s, int32_t z) {}
static void set_visible(ASurfaceTransaction *t, ASurfaceControl *s, int8_t v) {}
static int g_geo_src[4], g_geo_dst[4], g_geo_xform;
static void set_geometry(ASurfaceTransaction *t, ASurfaceControl *s, const ARect *a, const ARect *b, int32_t r) {
    if (a) { g_geo_src[0] = a->left; g_geo_src[1] = a->top; g_geo_src[2] = a->right; g_geo_src[3] = a->bottom; }
    if (b) { g_geo_dst[0] = b->left; g_geo_dst[1] = b->top; g_geo_dst[2] = b->right; g_geo_dst[3] = b->bottom; }
    g_geo_xform = (int)r;
}
void layer_last_geometry(int src[4], int dst[4], int *xform) {
    memcpy(src, g_geo_src, sizeof(g_geo_src));
    memcpy(dst, g_geo_dst, sizeof(g_geo_dst));
    *xform = g_geo_xform;
}
void layer_test_rotate_t2_crop(int out_rot, int t2_w, int t2_h, const int r[8], int rr[8]) {
    rotate_t2_crop(out_rot, t2_w, t2_h, r, rr);
}
static void set_parent(ASurfaceTransaction *t, ASurfaceControl *s, ASurfaceControl *p) {}
static sc_complete_fn on_shown;
static void shown_adapter(void *ctx, void *stats) { on_shown(ctx, stats); }
static void set_complete(ASurfaceTransaction *t, void *ctx, sc_complete_fn fn) { on_shown = fn; display_complete(ctx, shown_adapter); }
static int release_fence(ASurfaceTransactionStats *s, ASurfaceControl *c) { return -1; }
static void set_time(ASurfaceTransaction *t, int64_t ns) { display_time(ns); }
static const void *get_native_handle(const AHardwareBuffer *b) { return b && b->dynamic ? &b->nh : NULL; }

int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *d, AHardwareBuffer **b) {
    if (!g_t2_alloc_enabled || !d || !b) return -1;
    struct AHardwareBuffer *a = calloc(1, sizeof(*a));
    if (!a) return -1;
    const size_t bytes = (size_t)d->width * 4 * (size_t)d->height;
    int fd = memfd_create("t2-ahb", 0);
    if (fd < 0 || ftruncate(fd, (off_t)bytes) != 0) {
        if (fd >= 0) close(fd);
        free(a);
        return -1;
    }
    a->slot = -1;
    a->dynamic = 1;
    a->w = (int)d->width;
    a->h = (int)d->height;
    a->stride = d->width;
    a->fd = fd;
    a->refcount = 1;
    a->nh.version = 12;
    a->nh.numFds = 1;
    a->nh.numInts = 2;
    a->nh.data[0] = fd;
    a->nh.data[1] = ('g' << 24) | ('m' << 16) | ('s' << 8) | 'm';
    a->nh.data[2] = 0; /* MOD_LINEAR */
    g_t2_live_ahbs++;
    *b = a;
    return 0;
}
void AHardwareBuffer_describe(const AHardwareBuffer *b, AHardwareBuffer_Desc *d) {
    *d = (AHardwareBuffer_Desc){0};
    if (!b) return;
    d->width = (uint32_t)b->w;
    d->height = (uint32_t)b->h;
    d->stride = b->stride;
    d->layers = 1;
    d->format = AHB_RGBA8;
}
int AHardwareBuffer_lock(AHardwareBuffer *b, uint64_t u, int32_t f, const ARect *r, void **p) { return -1; }
int AHardwareBuffer_unlock(AHardwareBuffer *b, int32_t *f) { return -1; }
void AHardwareBuffer_acquire(AHardwareBuffer *b) { if (b && b->dynamic) b->refcount++; }
void AHardwareBuffer_release(AHardwareBuffer *b) {
    if (!b || !b->dynamic) return;
    if (--b->refcount == 0) {
        if (b->fd >= 0) close(b->fd);
        g_t2_live_ahbs--;
        free(b);
    }
}
void ahb_swapchain_layer_released(void *token, int fd) {}

void layer_setup(void) {
    api.state = 1;
    api.createFromWindow = create_sc; api.release = release_sc; api.txCreate = tx_create; api.txDelete = tx_delete;
    api.txApply = tx_apply; api.setBuffer = set_buffer; api.setZOrder = set_z; api.setVisibility = set_visible;
    api.setGeometry = set_geometry; api.setBufferTransparency = set_visible; api.reparent = set_parent;
    api.setOnComplete = set_complete; api.prevReleaseFence = release_fence; api.setDesiredPresentTime = set_time;
    api.getNativeHandle = get_native_handle;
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
void layer_storage_ok(int yes) {
    for (int i = 0; i < POOL_MAX; i++) test_storage_ok(layer_of(SC_LAYER_GAME)->slots[i].img, yes);
}
void layer_refill(void) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    for (int i = 0; i < POOL_MAX; i++) {
        struct slot *s = &l->slots[i];
        if (s->ahb) continue;
        s->ahb = &g_ahbs[i];
        s->img = test_image(LAYER_IMAGE + (uintptr_t)i, 0);
        s->w = s->h = 64;
        s->fmt = AHB_RGBA8;
        test_storage_ok(s->img, 1);
    }
}
void layer_enable_t2_alloc(int on) { g_t2_alloc_enabled = on; }
int layer_t2_live_ahbs(void) { return g_t2_live_ahbs; }
int layer_t2_in_refs(int idx) { return (idx >= 0 && idx < T2_IN_RING) ? g_t2_in[idx].npu_refs : -1; }
int layer_t2_in_sf_busy(int idx) { return (idx >= 0 && idx < T2_IN_RING) ? g_t2_in[idx].sf_busy : -1; }
int layer_t2_out_busy_count(void) {
    struct layer *l = layer_of(SC_LAYER_GAME);
    int n = 0;
    for (int i = 0; i < l->pool_n; i++) if (l->slots[i].busy) n++;
    return n;
}
void layer_swap_next(int fails) { layer_of(SC_LAYER_GAME)->recreate_pending = 1; fail_calloc = fails; }
int layer_swap_pending(void) { fail_calloc = 0; return layer_of(SC_LAYER_GAME)->recreate_pending; }
int layer_waiting(void) { return layer_of(SC_LAYER_GAME)->pending_callbacks; }
int layer_queue_reserve(void) { return QUEUE_RESERVE; }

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
enum { SCENE = 5, GAME = 6, RING = 500, PICTURE = 600, T2_IMG = 800, LAYER = 1000, IMAGES = 1200, HANDLES = 256, SUBMITS = 8192 };
static struct { int recording, pending, client_images; } cmds[HANDLES];
static struct { int signalled, pending; } fences[HANDLES];
static struct { int signalled, pending, imported, fd; } sems[HANDLES];
static struct { uintptr_t cmd, fence, sem; } subs[SUBMITS];
static int next_cmd = 1, next_fence = 1, next_sem = 1, next_t2_img = T2_IMG, next_mem = 1, submitted, completed;
static int blocked, idles, exports, fail_export, fail_submit, fail_idle, fail_end, fail_begin;
static int frozen;                            /* nothing may be recorded or submitted any more */
static int tags[IMAGES], last_use[IMAGES];    /* what an image holds, and the submission that used it last */
static int layer_blits, scene_blits, created_views, destroyed_views;
/* The image behind each view: a destroyed view's handle goes to the next one, as drivers do. And what the engine's descriptor
 * set for a view draws into: it finds the set by the handle, until it is told to forget. */
enum { VIEWS = 64 };
static uintptr_t view_image[VIEWS], engine_bound[VIEWS];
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
    cmds[(uintptr_t)c].recording = cmds[(uintptr_t)c].client_images = 0;
    nuses = 0;
    return VK_SUCCESS;
}
static VkResult begin_cmd(VkCommandBuffer c, const VkCommandBufferBeginInfo *b) {
    assert(!cmds[(uintptr_t)c].pending && !cmds[(uintptr_t)c].recording && history_cmd != (uintptr_t)c && !frozen);
    if (fail_begin) return VK_ERROR_OUT_OF_HOST_MEMORY;
    cmds[(uintptr_t)c].recording = 1;
    return VK_SUCCESS;
}
static VkResult end_cmd(VkCommandBuffer c) {
    assert(cmds[(uintptr_t)c].recording);
    cmds[(uintptr_t)c].recording = 0;
    if (fail_end) { fail_end = 0; return VK_ERROR_OUT_OF_HOST_MEMORY; }
    return VK_SUCCESS;
}
static void record(VkCommandBuffer c) { assert(cmds[(uintptr_t)c].recording && !cmds[(uintptr_t)c].pending && !frozen); }
static void barrier(VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags d, VkDependencyFlags f, uint32_t nm,
                    const VkMemoryBarrier *m, uint32_t nb, const VkBufferMemoryBarrier *b, uint32_t ni, const VkImageMemoryBarrier *i) {
    record(c);
    for (uint32_t k = 0; k < ni; k++) {
        if ((uintptr_t)i[k].image != GAME) continue;
        if (i[k].srcQueueFamilyIndex == VK_QUEUE_FAMILY_FOREIGN_EXT) assert(!cmds[(uintptr_t)c].client_images++);
        if (i[k].dstQueueFamilyIndex == VK_QUEUE_FAMILY_FOREIGN_EXT) assert(!--cmds[(uintptr_t)c].client_images);
    }
}
static void clear(VkCommandBuffer c, VkImage i, VkImageLayout l, const VkClearColorValue *v, uint32_t n, const VkImageSubresourceRange *r) { record(c); }
static void blit(VkCommandBuffer c, VkImage s, VkImageLayout sl, VkImage d, VkImageLayout dl, uint32_t n, const VkImageBlit *b, VkFilter f) {
    record(c);
    if ((uintptr_t)d >= T2_IMG && (uintptr_t)d < IMAGES) {
        tags[(uintptr_t)d] = tags[(uintptr_t)s];
        if ((uintptr_t)d >= LAYER) layer_blits++;
    }
    if ((uintptr_t)d == SCENE) scene_blits++;
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)s;
    uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)d;
}
static VkResult submit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f) {
    const uintptr_t c = (uintptr_t)s->pCommandBuffers[0], fence = (uintptr_t)f;
    assert(n == 1 && s->commandBufferCount == 1 && !cmds[c].recording && !cmds[c].pending && submitted < SUBMITS && !frozen);
    if (history_cmd == c) history_cmd = 0;
    /* The producer gets its image back from the submission that took it: another one may not follow. */
    assert(!cmds[c].client_images);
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
static int late_waits;   /* this many waits run out before the GPU is done */
static VkResult wait_fences(VkDevice d, uint32_t n, const VkFence *f, VkBool32 all, uint64_t t) {
    const uintptr_t i = (uintptr_t)*f;
    if (late_waits) { late_waits--; return VK_TIMEOUT; }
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
static void destroy_image(VkDevice d, VkImage i, const VkAllocationCallbacks *a) {
    if ((uintptr_t)i < IMAGES) assert(last_use[(uintptr_t)i] <= completed);
}
static void free_memory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) {}
static VkResult create_image(VkDevice d, const VkImageCreateInfo *i, const VkAllocationCallbacks *a, VkImage *out) {
    *out = (VkImage)(uintptr_t)(next_t2_img++);
    return VK_SUCCESS;
}
static void get_img_mem_req(VkDevice d, VkImage i, VkMemoryRequirements *req) {
    *req = (VkMemoryRequirements){.size = 4096, .alignment = 64, .memoryTypeBits = 1};
}
static VkResult alloc_mem(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *m) {
    const VkBaseInStructure *p = (const VkBaseInStructure *)i->pNext;
    while (p) {
        if (p->sType == VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR) {
            const VkImportMemoryFdInfoKHR *imp = (const VkImportMemoryFdInfoKHR *)p;
            if (imp->fd >= 0) close(imp->fd);
        }
        p = p->pNext;
    }
    *m = (VkDeviceMemory)(uintptr_t)(next_mem++);
    return VK_SUCCESS;
}
static VkResult bind_img_mem(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o) { return VK_SUCCESS; }
static VkResult create_view(VkDevice d, const VkImageViewCreateInfo *i, const VkAllocationCallbacks *a, VkImageView *out) {
    created_views++;
    uintptr_t v = 1;
    while (view_image[v]) assert(++v < VIEWS);
    view_image[v] = (uintptr_t)i->image;
    *out = (VkImageView)v;
    return VK_SUCCESS;
}
static void destroy_view(VkDevice d, VkImageView v, const VkAllocationCallbacks *a) {
    destroyed_views++;
    assert(view_image[(uintptr_t)v] && !engine_bound[(uintptr_t)v]);
    view_image[(uintptr_t)v] = 0;
}

/* ---------- the display ---------- */
static int shown[4096], nshown, pending_t2_fd = -1, auto_complete;
static uintptr_t pending_img;
static int t2_fd_tags[1024];
enum { PERIOD = 8333333 };
static int64_t now = 1000000000LL, pending_ns, last_ns, close_presents;
/* For each picture: the refresh it was asked for, when it was handed over, and how many presents were not reported back. */
static int64_t shown_at[4096], shown_asked[4096];
static int shown_waiting[4096];
/* At or above 0 the display reports a picture this many refreshes after the refresh it was asked for, as a panel does;
 * below 0 it reports one picture a refresh, whenever it was asked for. For the next `deaf` refreshes it reports nothing. */
static int timed = -1, deaf;
int test_clock(clockid_t id, struct timespec *t) {
    *t = (struct timespec){now / 1000000000LL, now % 1000000000LL};
    return 0;
}
static struct { void *ctx; void (*fn)(void *, void *); int64_t due; } completions[64];
static int ncompletions;
void sc_layer_frame_timeline(int64_t present_ns, int64_t deadline_ns, int64_t period_ns);
static int last_of_group;
static int time_asked_after(int quarters) {
    now += (int64_t)PERIOD * quarters / 4;
    const int64_t next = (now / PERIOD + 1) * PERIOD;
    sc_layer_frame_timeline(next + PERIOD, next, PERIOD);
    return layer_time_asked(last_of_group);
}
static void close_frames(void) {
    for (int i = 0; i < 40; i++) time_asked_after(12);
    for (int i = 0; i < 20; i++) {
        assert(time_asked_after(12));
        assert(time_asked_after(20));
        assert(!time_asked_after(4));
    }
    assert(time_asked_after(20));
    last_of_group = 1;
    assert(time_asked_after(4));
    last_of_group = 0;
    for (int i = 0; i < 80; i++) time_asked_after(4);
    for (int i = 0; i < 20; i++) assert(time_asked_after(4));
}
void display_buffer(uintptr_t img, int t2_fd) { pending_img = img; pending_t2_fd = t2_fd; }
void display_complete(void *ctx, void (*fn)(void *, void *)) {
    completions[ncompletions].ctx = ctx; completions[ncompletions].due = -1; completions[ncompletions++].fn = fn;
}
void display_time(int64_t ns) { pending_ns = ns; }
static void drain_completions_now(void) {
    while (ncompletions) {
        void *ctx = completions[0].ctx;
        void (*fn)(void *, void *) = completions[0].fn;
        memmove(completions, completions + 1, sizeof(completions[0]) * (size_t)--ncompletions);
        fn(ctx, NULL);
    }
}
static void note_shown(int tag) {
    shown_at[nshown] = pending_ns + PERIOD / 2;
    shown_asked[nshown] = now;
    shown_waiting[nshown] = layer_waiting() - 1;
    shown[nshown++] = tag;
    close_presents += pending_ns - last_ns < PERIOD * 3 / 4;
    last_ns = pending_ns;
}
void display_apply(void) {
    if (ncompletions && completions[ncompletions - 1].due < 0)
        completions[ncompletions - 1].due = pending_ns + PERIOD / 2 + (timed > 0 ? timed : 0) * (int64_t)PERIOD;
    if (pending_img >= T2_IMG && pending_img < IMAGES) {
        assert(last_use[pending_img] <= completed);   /* a finished picture */
        note_shown(tags[pending_img]);
    } else if (pending_t2_fd >= 0 && pending_t2_fd < 1024) {
        note_shown(t2_fd_tags[pending_t2_fd]);
    }
    pending_img = 0;
    pending_t2_fd = -1;
    pending_ns = 0;
    if (auto_complete) drain_completions_now();
}
static void refresh(void) {
    now += PERIOD;
    sc_layer_frame_timeline(now + 2 * PERIOD, now + PERIOD, PERIOD);
    if (deaf > 0) { deaf--; return; }
    while (ncompletions && (timed < 0 || completions[0].due <= now)) {
        void *ctx = completions[0].ctx;
        void (*fn)(void *, void *) = completions[0].fn;
        memmove(completions, completions + 1, sizeof(completions[0]) * (size_t)--ncompletions);
        fn(ctx, NULL);
        if (timed < 0) break;
    }
}

/* ---------- the engine: the order and the limit of lsfg_npu_host.cpp ---------- */
static int engine_on, bare, direct_every, generations = 2, frame_number, outs, forced;
static int direct_compose_on, direct_compose_hits, direct_gen_hits;
static struct { int number, w, h; VkFence inputs; } flights[8];
static int nflights;

/* ---------- Tier 2 simulated engine ---------- */
static int t2_on, t2_decline_submit, t2_abort_next, t2_not_ready_next;
static fge_t2_callbacks t2_cb;
static int t2_submits, t2_takes, t2_aborts, t2_forgets;
static struct {
    int number, w, h;
    fge_t2_buf in;
    VkFence fence;
} t2_q[8];
static int t2_qn;

VkImage vkp_framegen_queued_image(int w, int h, VkFormat fmt) {
    if (!direct_compose_on || !engine_on || nflights >= VKP_QUEUE_FRAMES - 1) return VK_NULL_HANDLE;
    return (VkImage)(uintptr_t)(PICTURE + (frame_number % 6));
}
int vkp_framegen_queue_peek(int make_room, int *w, int *h, int *ngen) {
    if (!vkp_framegen_queue_ready(make_room)) return 0;
    if (w) *w = flights[0].w;
    if (h) *h = flights[0].h;
    if (ngen) *ngen = generations;
    return 1;
}
int vkp_framegen_run(VkCommandBuffer c, VkImage s, VkImageView v, int w, int h, VkFormat f, VkImage gens[VKP_FG_MAX_GENERATIONS]) {
    const int direct = !engine_on || (direct_every && frame_number % direct_every == 0);
    if (direct_compose_on && (uintptr_t)s == (uintptr_t)(PICTURE + (frame_number % 6))) direct_compose_hits++;
    tags[SCENE] = frame_number * 10 + 9;
    if (direct || nflights >= VKP_QUEUE_FRAMES - 1 || !vkp_pass_can_queue()) return 0;
    const VkFence done = vkp_pass_queue();
    if (!done) return 0;
    flights[nflights].number = frame_number;
    flights[nflights].w = w; flights[nflights].h = h;
    flights[nflights++].inputs = done;
    return 0;
}
int vkp_framegen_queues(void) { return engine_on || t2_on; }
int vkp_framegen_queue_ready(int make_room) {
    if (!nflights) return 0;
    return bare || fences[(uintptr_t)flights[0].inputs].signalled || (make_room && nflights == VKP_QUEUE_FRAMES - 1);
}
int vkp_framegen_queue_out(VkCommandBuffer c, VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) {
    record(c);
    history_cmd = (uintptr_t)c;
    if (!bare && !fences[(uintptr_t)flights[0].inputs].signalled) { forced++; while (!fences[(uintptr_t)flights[0].inputs].signalled) finish(1); }
    const int n = flights[0].number;
    *w = flights[0].w; *h = flights[0].h;
    memmove(flights, flights + 1, sizeof(flights[0]) * (size_t)--nflights);
    for (int g = 0; g < generations; g++) { gens[g] = (VkImage)(uintptr_t)(RING + g); tags[RING + g] = n * 10 + g + 1; }
    *real = (VkImage)(uintptr_t)(PICTURE + n % 6);
    tags[PICTURE + n % 6] = n * 10 + 9;
    outs++;
    return generations;
}
int vkp_framegen_queue_out_direct(VkCommandBuffer c, const VkImage *dst_images, const VkImageView *dst_views, int dst_count,
                                  VkImage gens[VKP_FG_MAX_GENERATIONS], VkImage *real, int *w, int *h) {
    record(c);
    history_cmd = (uintptr_t)c;
    if (!bare && !fences[(uintptr_t)flights[0].inputs].signalled) { forced++; while (!fences[(uintptr_t)flights[0].inputs].signalled) finish(1); }
    const int n = flights[0].number;
    *w = flights[0].w; *h = flights[0].h;
    memmove(flights, flights + 1, sizeof(flights[0]) * (size_t)--nflights);
    for (int g = 0; g < generations; g++) {
        if (g < dst_count && dst_images[g] && dst_views[g]) {
            uintptr_t *bound = &engine_bound[(uintptr_t)dst_views[g]];
            if (!*bound) *bound = view_image[(uintptr_t)dst_views[g]];
            assert(*bound == (uintptr_t)dst_images[g]);
            gens[g] = dst_images[g];
            tags[(uintptr_t)dst_images[g]] = n * 10 + g + 1;
            uses[nuses].cmd = (uintptr_t)c; uses[nuses++].image = (uintptr_t)dst_images[g];
            direct_gen_hits++;
        } else {
            gens[g] = (VkImage)(uintptr_t)(RING + g);
            tags[RING + g] = n * 10 + g + 1;
        }
    }
    *real = (VkImage)(uintptr_t)(PICTURE + n % 6);
    tags[PICTURE + n % 6] = n * 10 + 9;
    outs++;
    return generations;
}
void vkp_framegen_set_t2_callbacks(const fge_t2_callbacks *cb) {
    if (cb) t2_cb = *cb;
    else memset(&t2_cb, 0, sizeof(t2_cb));
}
static int t2_rot_cur;
void vkp_framegen_t2_set_rot(int rot) { t2_rot_cur = (rot == 1 || rot == 3) ? rot : 0; }
int vkp_framegen_t2_supported(int w, int h) { return t2_on && engine_on && w > 0 && h > 0; }
int vkp_framegen_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, int w, int h) {
    if (!t2_on || t2_decline_submit || t2_qn >= VKP_QUEUE_FRAMES - 1) return 0;
    assert(in && in->fd >= 0 && in->stride >= (uint32_t)w * 4 && in->size >= in->stride * (uint32_t)h);
    assert(gpu_fence != VK_NULL_HANDLE);
    assert(layer_t2_in_refs(in->slot_id) == 2);
    t2_q[t2_qn].number = frame_number;
    t2_q[t2_qn].w = w; t2_q[t2_qn].h = h;
    t2_q[t2_qn].in = *in;
    t2_q[t2_qn].fence = gpu_fence;
    t2_qn++;
    t2_submits++;
    return 1;
}
int vkp_framegen_t2_take(int make_room, fge_t2_done *out) {
    if (!t2_qn) return 0;
    const int ready = fences[(uintptr_t)t2_q[0].fence].signalled || (make_room && t2_qn == VKP_QUEUE_FRAMES - 1);
    if (!ready) return 0;
    while (!fences[(uintptr_t)t2_q[0].fence].signalled) finish(1);
    const int n = t2_q[0].number, w = t2_q[0].w, h = t2_q[0].h;
    const fge_t2_buf in = t2_q[0].in;
    memmove(t2_q, t2_q + 1, sizeof(t2_q[0]) * (size_t)--t2_qn);
    memset(out, 0, sizeof(*out));
    out->w = (uint32_t)w; out->h = (uint32_t)h;
    out->real_ready = 1;
    out->real = in;
    out->real_rot.fd = -1;
    out->real_rot.slot_id = -1;
    if (in.fd >= 0 && in.fd < 1024) t2_fd_tags[in.fd] = n * 10 + 9;
    if (t2_not_ready_next) {
        t2_not_ready_next = 0;
        out->real_ready = 0;
        out->ngen = 0;
        t2_takes++;
        return 1;
    }
    const int want_total = generations + (t2_rot_cur ? 1 : 0);
    if (want_total > 0 && t2_cb.acquire_out) {
        const uint32_t dw = t2_rot_cur ? (uint32_t)h : (uint32_t)w;
        const uint32_t dh = t2_rot_cur ? (uint32_t)w : (uint32_t)h;
        fge_t2_buf outs_buf[VKP_FG_MAX_GENERATIONS + 1];
        const int got = t2_cb.acquire_out(t2_cb.ctx, dw, dh, want_total, outs_buf);
        if (t2_abort_next) {
            t2_abort_next = 0;
            if (got > 0 && t2_cb.abort_out) { t2_cb.abort_out(t2_cb.ctx, outs_buf, got); t2_aborts++; }
            out->ngen = 0;
        } else if (t2_rot_cur && got > 0) {
            out->out_rot = t2_rot_cur;
            out->real_rot = outs_buf[got - 1];
            if (out->real_rot.fd >= 0 && out->real_rot.fd < 1024)
                t2_fd_tags[out->real_rot.fd] = n * 10 + 9;
            out->ngen = got - 1;
            for (int g = 0; g < out->ngen; g++) {
                out->gen[g] = outs_buf[g];
                if (outs_buf[g].fd >= 0 && outs_buf[g].fd < 1024)
                    t2_fd_tags[outs_buf[g].fd] = n * 10 + g + 1;
            }
        } else {
            out->ngen = got;
            for (int g = 0; g < got; g++) {
                out->gen[g] = outs_buf[g];
                if (outs_buf[g].fd >= 0 && outs_buf[g].fd < 1024)
                    t2_fd_tags[outs_buf[g].fd] = n * 10 + g + 1;
            }
        }
    }
    t2_takes++;
    return 1;
}
void vkp_framegen_forget_views(void) { memset(engine_bound, 0, sizeof(engine_bound)); }
void vkp_framegen_t2_forget_fd(int fd) { if (fd >= 0) t2_forgets++; }
void vkp_framegen_queue_drop(void) { nflights = 0; t2_qn = 0; }
static int npu_handed_over;
int vkp_framegen_share_npu(void) {
    const int dropped = npu_handed_over;
    npu_handed_over = 0;
    if (dropped) nflights = t2_qn = 0;
    return dropped;
}
void vkp_framegen_queue_shown(int n) {}
void vkp_framegen_presented(int n) {}

/* ---------- what is not the subject ---------- */
int __android_log_print(int p, const char *t, const char *f, ...) { return 0; }
void droiddeck_log(const char *t, const char *f, ...) {}
void droiddeck_on_first_frame(void) {}
static int win_w = 64, win_h = 64;
int32_t ANativeWindow_getWidth(ANativeWindow *w) { (void)w; return win_w; }
int32_t ANativeWindow_getHeight(ANativeWindow *w) { (void)w; return win_h; }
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
enum { NO_FILTER, LIGHT, HEAVY };
static int filter, fg_order, upscaled, upscaled_real;
int vkp_effects_active(void) { return filter; }
int vkp_effects_upscaling(void) { return filter; }
int vkp_effects_light_upscaler(void) { return filter == LIGHT; }
int vkp_effects_framegen_order(void) { return fg_order; }
int vkp_effects_sharpening(void) { return 0; }
int vkp_effects_postprocessing(void) { return 0; }
void vkp_effects_release_generated_sources(void) {}
int vkp_effects_prepare_generated(int in_w, int in_h, int out_w, int out_h) { (void)in_w; (void)in_h; (void)out_w; (void)out_h; return filter; }
VkImage vkp_effects_run_before_generated(VkCommandBuffer c, VkImage i, int w, int h, int *rw, int *rh) { return i; }
VkImage vkp_effects_run_generated(VkCommandBuffer c, VkImage i, int w, int h, int ow, int oh, int slot, int *rw, int *rh) {
    record(c);
    assert(w == 32 && h == 32 && ow == 64 && oh == 64);
    assert(slot == ((uintptr_t)i >= PICTURE ? VKP_FX_QUEUED_SLOT : (int)((uintptr_t)i - RING)));
    upscaled++;
    upscaled_real += slot == VKP_FX_QUEUED_SLOT;
    *rw = ow; *rh = oh;
    return i;
}
VkFilter vkp_effects_blit_filter(void) { return VK_FILTER_NEAREST; }
void vkp_effects_set_formats(VkFormat a, VkFormat b, int pq) {}
enum { SPLIT = 1, SPLIT_FIRST_FAILS, SPLIT_BEGIN_FAILS, SPLIT_SECOND_FAILS, SPLIT_LATE };
static int split, splits;
VkImage vkp_effects_run(VkCommandBuffer c, VkImage i, int w, int h, int ow, int oh, int *rw, int *rh) {
    if (split) {
        const int client = cmds[(uintptr_t)c].client_images;
        assert(client == 1);
        splits++;
        fail_submit = split == SPLIT_FIRST_FAILS;
        fail_begin = split == SPLIT_BEGIN_FAILS;
        late_waits = split == SPLIT_LATE ? 3 : 0;
        const int failed = vkp_submit_recorded(c);
        assert(!failed == (split == SPLIT || split == SPLIT_SECOND_FAILS || split == SPLIT_LATE));
        if (failed) return VK_NULL_HANDLE;
        assert(cmds[(uintptr_t)c].client_images == client);
        fail_submit = split == SPLIT_SECOND_FAILS;
    }
    *rw = filter ? ow : w; *rh = filter ? oh : h;
    return i;
}
void vkp_effects_forget_image(VkImage i) {}
const void *vkp_framegen_device_features(VkInstance i, PFN_vkGetInstanceProcAddr p, VkPhysicalDevice d) { return NULL; }
void vkp_framegen_device_ready(VkDevice d, VkQueue q, uint32_t f, int e) {}
void vkp_framegen_device_lost(void) {}
int vkp_framegen_active(void) { return 1; }
int vkp_framegen_lsfg_npu(void) { return 1; }
void vkp_framegen_set_layer_timing(int layer) {}
void vkp_framegen_set_paced_route(int composed) {}
void vkp_framegen_completed(void) {}
void vkp_framegen_timing_submitted(void) {}
void vkp_framegen_timing_completed(void) {}
void vkp_framegen_timing_aborted(void) {}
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
static int begin_frame_waits, begun;
/* The effects chain settles the queued frames before it frees the NPU's buffers. */
void vkp_effects_begin_frame(void) {
    begun++;
    if (!begin_frame_waits) return;
    vkp_queue_settle();
    frozen = present_quarantined();
}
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
    assert(!nflights && !t2_qn && sc_layer_queue_fd() < 0);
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

/* A light filter runs on every picture shown, a heavy one once, before generation; switched while frames are on their way. */
static void upscale(void) {
    test_game_size(draw.img, 32);
    draw.sw = draw.sh = 32;
    filter = LIGHT;
    for (int i = 0; i < 100; i++) { frame(); for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); } }
    drain();
    assert(outs == 100 && upscaled == 300 && upscaled_real == 100);
    frame(); frame(); frame();
    filter = HEAVY;
    frame();
    drain();
    assert(outs == 104 && upscaled == 309 && upscaled_real == 103);
    for (int i = 0; i < 20; i++) { frame(); for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); } }
    drain();
    assert(upscaled == 309 && idles == 0 && in_order() == 124);
}

/* Tier 1 direct-compose into Queued(k) + direct-to-display-AHB LsfgGenerate skips g_scene and generated blits. */
static void direct_tier1(void) {
    direct_compose_on = 1;
    layer_storage_ok(1);
    for (int i = 0; i < 60; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(outs == 60 && direct_compose_hits == 60 && direct_gen_hits == 120);
    assert(scene_blits == 0);
    /* Only the 60 real frames blitted to layer slots; all 120 generated frames were written directly! */
    assert(layer_blits == 60);
    assert(created_views > 0 && blocked == 0 && idles == 0 && close_presents == 0);
    assert(nshown == 180 && in_order() == 60);

    /* Turning Snapdragon GSR (post-upscale) on cleanly falls back from direct-generate to post-upscale path. */
    test_game_size(draw.img, 32);
    draw.sw = draw.sh = 32;
    filter = LIGHT;
    for (int i = 0; i < 10; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(outs == 70 && upscaled == 30 && upscaled_real == 10 && direct_gen_hits == 120);
    assert(in_order() == 70);
}

/* A pause of frame generation, such as the probe of the game's own rate, frees the buffers that only generated frames need.
 * The new ones get the old views' handles, and the frames after the pause still have to land in them. */
static void direct_after_a_pause(void) {
    direct_compose_on = 1;
    layer_storage_ok(1);
    timed = 3;   /* a display that holds enough pictures for the frames to need the extra buffers */
    for (int pause = 0; pause < 4; pause++) {
        const int hits = direct_gen_hits, views = created_views, gone = destroyed_views;
        for (int i = 0; i < 30; i++) {
            frame();
            for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
        }
        assert(direct_gen_hits > hits && created_views > views && layer_pool() == 16);
        engine_on = 0;
        for (int i = 0; i < 10; i++) {
            frame();
            for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
        }
        drain();
        assert(destroyed_views > gone && layer_pool() == 8);
        layer_refill();
        engine_on = 1;
    }
    in_order();
}

/* Tier 2: single GPU detile submit per game frame, zero 2nd GPU pass, refcounted linear input ring, clean teardown. */
static void tier2(void) {
    layer_enable_t2_alloc(1);
    t2_on = 1;
    for (int i = 0; i < 80; i++) {
        if (i == 25) t2_abort_next = 1;
        if (i == 40) t2_not_ready_next = 1;
        frame();
        for (int e = 0; e < 3; e++) { finish(1); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(t2_submits == 80 && t2_takes == 80 && t2_aborts == 1);
    /* ZERO 2nd GPU pass: exactly 1 GPU submission per game frame, zero semaphore exports! */
    assert(submitted == 80 && exports == 0 && outs == 0 && layer_blits == 0);
    assert(blocked == 0 && idles == 0 && close_presents == 0);
    /* 78 normal frames x 3 + 1 aborted x 1 (real only) + 1 real_ready=0 x 0 (skipped) = 235 shown, 79 reals! */
    assert(nshown == 78 * 3 + 1 && in_order() == 79);
    /* Exactly 1 input slot still holds ref=1 as prev for the next frame; all others have ref=0. */
    int ref_sum = 0;
    for (int i = 0; i < 8; i++) {
        assert(layer_t2_in_refs(i) >= 0 && layer_t2_in_refs(i) <= 1);
        ref_sum += layer_t2_in_refs(i);
    }
    assert(ref_sum == 1);
    assert(layer_t2_live_ahbs() > 0);

    /* Teardown drops queues, forgets all registered linear DMA-BUF fds, and releases every dynamic AHB! */
    auto_complete = 1;
    drain_completions_now();
    sc_layer_window_gone();
    auto_complete = 0;
    assert(t2_forgets > 0 && layer_t2_live_ahbs() == 0);
    for (int i = 0; i < 8; i++) assert(layer_t2_in_refs(i) == 0 && layer_t2_in_sf_busy(i) == 0);
    assert(layer_t2_out_busy_count() == 0);
}

/* The NPU changes hands with Tier 2 frames on their way: their input slots are free again, the new frame keeps its own. */
static void tier2_npu_shared(void) {
    layer_enable_t2_alloc(1);
    t2_on = 1;
    for (int i = 0; i < 40; i++) {
        frame();
        frame();
        assert(t2_qn >= 1);
        npu_handed_over = 1;
        frame();
        assert(!npu_handed_over && t2_qn == 1);
        int ref_sum = 0;
        for (int s = 0; s < 8; s++) ref_sum += layer_t2_in_refs(s);
        assert(ref_sum == 2);
        for (int e = 0; e < 6; e++) { finish(1); sc_layer_queue_pump(0); refresh(); }
    }
    assert(t2_submits == 120 && outs == 0);   /* never short of a slot */
}

/* Tier 2 portrait pre-rotation preserves mapped source crops (zoom=1, zoom=2, and asymmetric crops for 90/270 deg). */
static void tier2_rot_crop(void) {
    /* Asymmetric crop check: distinguishes out_rot=1 (90 CW -> ROT_270) from out_rot=3 (270 CW -> ROT_90). */
    const int asym[8] = {100, 40, 500, 240, 10, 20, 1910, 1060};
    int rr[8];
    layer_test_rotate_t2_crop(1, 1280, 720, asym, rr);
    assert(rr[0] == 480 && rr[1] == 100 && rr[2] == 680 && rr[3] == 500);
    assert(rr[4] == 10 && rr[5] == 20 && rr[6] == 1910 && rr[7] == 1060);
    layer_test_rotate_t2_crop(3, 1280, 720, asym, rr);
    assert(rr[0] == 40 && rr[1] == 780 && rr[2] == 240 && rr[3] == 1180);
    assert(rr[4] == 10 && rr[5] == 20 && rr[6] == 1910 && rr[7] == 1060);

    /* End-to-end presenter + display layer check at 1280x720 -> 1920x1080 with zoom=1 and zoom=2 on 90/270 panels. */
    layer_enable_t2_alloc(1);
    t2_on = 1;
    win_w = 1920; win_h = 1080;
    present_set_extent(1920, 1080);
    test_game_rect(draw.img, 1280, 720);
    draw.sw = draw.dw = 1280;
    draw.sh = draw.dh = 720;

    int src[4], dst[4], xform = -1;
    const struct { int deg; float zoom; int want_xform; int want_src[4]; } cases[] = {
        { 90, 1.0f, 7, {  0,   0, 720, 1280}},
        { 90, 2.0f, 7, {180, 320, 540,  960}},
        {270, 2.0f, 4, {180, 320, 540,  960}},
        {270, 1.0f, 4, {  0,   0, 720, 1280}},
    };
    for (size_t c = 0; c < sizeof(cases) / sizeof(cases[0]); c++) {
        present_set_surface_rot(cases[c].deg);
        present_set_zoom(cases[c].zoom);
        for (int i = 0; i < 4; i++) {
            frame_number++;
            assert(sc_layer_present_generated(&draw, 1, NULL, 1280, 720, 1, NULL) >= 0);
            for (int e = 0; e < 3; e++) { finish(1); sc_layer_queue_pump(0); refresh(); }
        }
        drain();
        layer_last_geometry(src, dst, &xform);
        assert(xform == cases[c].want_xform);
        assert(src[0] == cases[c].want_src[0] && src[1] == cases[c].want_src[1] &&
               src[2] == cases[c].want_src[2] && src[3] == cases[c].want_src[3]);
        assert(dst[0] == 0 && dst[1] == 0 && dst[2] == 1920 && dst[3] == 1080);
        /* 1280x720 -> 1920x1080 is genuinely scaled, so overlay_affordable must reject it. */
        assert(sc_layer_overlay_affordable() == 0);
    }

    /* Unscaled 1280x720 -> 1280x720 on 90/270 panels: buffer is rotated 720x1280, but logical source matches
     * destination so overlay_affordable must allow a separate overlay layer; zoom=2 still counts as scaling. */
    win_w = 1280; win_h = 720;
    present_set_extent(1280, 720);
    const struct { int deg; float zoom; int want_affordable; } ov_cases[] = {
        { 90, 1.0f, 1},
        {270, 1.0f, 1},
        { 90, 2.0f, 0},
        {270, 2.0f, 0},
    };
    for (size_t c = 0; c < sizeof(ov_cases) / sizeof(ov_cases[0]); c++) {
        present_set_surface_rot(ov_cases[c].deg);
        present_set_zoom(ov_cases[c].zoom);
        for (int i = 0; i < 4; i++) {
            frame_number++;
            assert(sc_layer_present_generated(&draw, 1, NULL, 1280, 720, 1, NULL) >= 0);
            for (int e = 0; e < 3; e++) { finish(1); sc_layer_queue_pump(0); refresh(); }
        }
        drain();
        assert(sc_layer_overlay_affordable() == ov_cases[c].want_affordable);
    }
    auto_complete = 1;
    drain_completions_now();
    sc_layer_window_gone();
    auto_complete = 0;
    assert(layer_t2_live_ahbs() == 0);
}

/* Tier 2 fallback: declining submit or enabling post-upscale falls seamlessly back to Tier 1 without drops or reorder. */
static void tier2_fallback(void) {
    layer_enable_t2_alloc(1);
    t2_on = 1;
    for (int i = 0; i < 20; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(t2_submits == 20 && outs == 0);

    /* Decline Tier 2 submit -> seamlessly falls back to Tier 1 queued path! */
    t2_decline_submit = 1;
    for (int i = 0; i < 15; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(t2_submits == 20 && outs == 15);

    /* Re-enable Tier 2, then turn on Snapdragon GSR (LIGHT post-upscale) -> Tier 2 declines cleanly for GSR! */
    t2_decline_submit = 0;
    test_game_size(draw.img, 32);
    draw.sw = draw.sh = 32;
    filter = LIGHT;
    fg_order = VKP_FX_FG_ORDER_AUTO;
    for (int i = 0; i < 10; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(t2_submits == 20 && outs == 25 && upscaled == 30 && upscaled_real == 10);

    /* Explicit BEFORE moves GSR before frame generation -> Tier 2 becomes eligible again at the upscaled size! */
    fg_order = VKP_FX_FG_ORDER_BEFORE;
    for (int i = 0; i < 6; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(t2_submits == 26 && outs == 25 && upscaled == 30);

    /* Explicit AFTER moves heavy upscaler (FSR/NIS) after frame generation -> Tier 2 declines for post-upscale! */
    filter = HEAVY;
    fg_order = VKP_FX_FG_ORDER_AFTER;
    for (int i = 0; i < 6; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    assert(t2_submits == 26 && outs == 31 && upscaled == 48 && upscaled_real == 16);
    fg_order = VKP_FX_FG_ORDER_AUTO;
    assert(in_order() == 57);
    auto_complete = 1;
    drain_completions_now();
    sc_layer_window_gone();
    auto_complete = 0;
    assert(layer_t2_live_ahbs() == 0);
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

static void swapping(void) {
    engine_on = 0;
    frame();
    drain_completions_now();
    assert(!sc_layer_game_arriving());
    layer_swap_next(1);
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL) < 0);
    assert(layer_swap_pending() && !ncompletions);
    assert(!sc_layer_game_arriving());
    frame();
    assert(!layer_swap_pending());
    assert(sc_layer_game_arriving());
    drain_completions_now();
    assert(!sc_layer_game_arriving());
    frame();
    layer_swap_next(0);
    frame();
    assert(!layer_swap_pending() && ncompletions == 2);
    refresh();
    assert(ncompletions == 1 && sc_layer_game_arriving());
    drain_completions_now();
    assert(!sc_layer_game_arriving());
    sc_layer_hide();
    drain_completions_now();
    frame();
    layer_swap_next(1);
    assert(sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL) < 0);
    assert(layer_swap_pending() && sc_layer_game_arriving());
    drain_completions_now();
    assert(!sc_layer_game_arriving());
}

static void queued_then_hidden(void) {
    frame();
    assert(nflights && sc_layer_scene_queued() && sc_layer_game_arriving());
    sc_layer_hide();
    assert(!nflights && !sc_layer_scene_queued() && !sc_layer_game_arriving());
    drain();
}

static void arriving(void) {
    engine_on = 0;
    assert(!sc_layer_game_arriving());
    frame();
    assert(sc_layer_game_arriving());
    refresh();
    drain_completions_now();
    assert(!sc_layer_game_arriving());
    frame();
    assert(!sc_layer_game_arriving());
    sc_layer_hide();
    assert(!sc_layer_game_arriving());
    frame();
    assert(sc_layer_game_arriving());
    ncompletions--;
    struct { void *ctx; void (*fn)(void *, void *); } newest = {completions[ncompletions].ctx, completions[ncompletions].fn};
    drain_completions_now();
    assert(sc_layer_game_arriving());
    newest.fn(newest.ctx, NULL);
    assert(!sc_layer_game_arriving());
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

/* An effect sends the frame's first half early. Whatever then fails, the game has its image back and the next frame is
   drawn. A GPU that is late with that half is waited for: giving up on it would leave the screen black for good. */
static void split_frame(int how) {
    frame();
    drain();
    for (int i = 0; i < 2; i++) {
        const int before = submitted, splits_before = splits;
        split = how;
        sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL);
        assert(splits == splits_before + 1);
        assert(submitted - before >= (how == SPLIT || how == SPLIT_LATE ? 2 : how != SPLIT_FIRST_FAILS));
        assert(!present_quarantined());
        split = fail_submit = fail_begin = 0;
        const int good = submitted;
        sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL);
        assert(submitted > good);
    }
}

struct vkp_draw *shm_frame(void);
int shm_in_general(void);
int shm_pass(int abort);
int shm_blit(void);
int shm_queued_after_abort(void);
/* The images of an abandoned pass are not taken for those of the next one. */
static void moved_images_abandoned(void) {
    frame();
    frame();
    for (int i = 0; i < nflights; i++) fences[(uintptr_t)flights[i].inputs].signalled = 1;
    shm_frame();
    assert(shm_queued_after_abort() == 1 && !shm_in_general());
}
/* A pass that is not submitted leaves its shared-memory images in the layout they had. */
static void moved_images(void) {
    shm_frame();
    assert(shm_pass(1) == -1 && !shm_in_general());
    fail_submit = 1;
    assert(shm_pass(0) == -1 && !shm_in_general());
    fail_submit = 0;
    assert(shm_pass(0) == 0 && shm_in_general());

    shm_frame();
    fail_submit = 1;
    assert(shm_blit() == -1 && !shm_in_general());
    fail_submit = 0;
    assert(shm_blit() == 0 && shm_in_general());

    const struct vkp_draw *d = shm_frame();
    fail_submit = 1;
    sc_layer_present_generated(d, 1, NULL, 64, 64, 1, NULL);
    assert(!shm_in_general());
    fail_submit = 0;
    sc_layer_present_generated(d, 1, NULL, 64, 64, 1, NULL);
    assert(shm_in_general());
}

void shm_split_begin(void);
int shm_split_send(int *in_general);
/* A shared-memory image has its new layout once the first half ran, whatever becomes of the second. */
static void split_shm(void) {
    int in_general;
    shm_split_begin();
    fail_submit = 1;
    assert(shm_split_send(&in_general) == -1 && !in_general);
    fail_submit = 0;
    shm_split_begin();
    fail_begin = 1;
    assert(shm_split_send(&in_general) == -1 && in_general);
    fail_begin = 0;
    shm_split_begin();
    assert(shm_split_send(&in_general) == 0 && in_general);
}

/* The effects' own wait at the start of a frame fails: nothing more is recorded or submitted. */
static void begin_frame_quarantine(int queued) {
    frame();
    fail_idle = begin_frame_waits = 1;
    const int before = submitted, begun_before = begun;
    if (queued) sc_layer_present_generated(&draw, 1, NULL, 64, 64, 1, NULL);
    else assert(present_render(64, 64, &draw) == -1);
    assert(begun == begun_before + 1 && frozen && present_quarantined() && submitted == before);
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

/* ---------- the queue rule: a game frame that leaves a generated image out ---------- */
/* A game frame every `gap` refreshes with `gens` generated images. Frame `late_at` comes `late` refreshes late and the
   one after it on time; after frame `extra_at` the game sends one more a refresh later, and the next one on time. Before
   frame `stall_at` the game sends nothing for `stall` refreshes while the queue goes on being shown. */
static int stall_at = -1, stall;
static void play(int t2, int gens, int gap, int frames, int late_at, int late, int extra_at) {
    if (t2) { layer_enable_t2_alloc(1); t2_on = 1; }
    generations = gens;
    for (int i = 0; i < frames; i++) {
        const int k = i == late_at ? late : 0;
        if (i == stall_at) for (int e = 0; e < stall; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
        for (int e = 0; e < k; e++) refresh();
        frame();
        int left = gap - k;
        if (i == extra_at) { finish(2); sc_layer_queue_pump(0); refresh(); frame(); left--; }
        for (int e = 0; e < left; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
}
static int64_t refresh_of(int i) { return (shown_at[i] - 1000000000LL) / PERIOD; }
/* The pictures of one game frame are shown[i] up to shown[frame_end(i) - 1]. */
static int frame_end(int i) {
    int j = i;
    while (j < nshown && shown[j] / 10 == shown[i] / 10) j++;
    return j;
}

/* Where no image is left out: a frame's pictures at these refreshes from its first, the next frame `gap` after it. */
static const int *plain_schedule(int gens, int gap) {
    static const struct { int gens, gap, at[4]; } schedules[] = {
        {1, 4, {0, 2}}, {2, 4, {0, 1, 3}}, {3, 4, {0, 1, 2, 3}}, {1, 2, {0, 1}}, {2, 3, {0, 1, 2}},
    };
    for (size_t s = 0; s < sizeof(schedules) / sizeof(schedules[0]); s++)
        if (schedules[s].gens == gens && schedules[s].gap == gap) return schedules[s].at;
    assert(0);
    return NULL;
}

/* A game frame every `gap` refreshes with `gens` generated images (x4 and x3 at 30 fps, x3 at 40, x2 at 60), on a
   display that reports a picture `delay` refreshes after its refresh. One frame `late` refreshes late with the next one
   on time, or with `extra` one game frame more a refresh after another (frames one and three refreshes apart, as seen
   on the device when a stretch began), can leave the queue deeper than the rule allows. While it is, a frame leaves an
   image out, shows its other pictures back to back, and the next frame starts exactly one refresh before its even step,
   whichever sets that start: the even cadence (after a late frame) or the picture before it (after the extra frame).
   From the deepest such frame on, a take a step later finds fewer waiting: one fewer where each refresh shows a picture
   (x4 at 30 fps, x3 at 40, x2 at 60), one or two fewer at x3 and 30 fps; before the deepest, at report delays of 3 and
   4, it can find as many, or more. With every such frame's earlier start used, how many frames leave an image out
   depends on the report delay: steady + rise - QUEUE_RESERVE (sc_layer.c), or none, where steady is `waiting` at a take
   with the frames on time and rise is `late` (`late` * 3 / 4, rounded down, at x3 and 30 fps) or, for the extra frame,
   a frame's pictures. After the last of them every frame is on its plain schedule again. */
static void cut(int t2, int gens, int gap, int delay, int late, int extra) {
    const int *at = plain_schedule(gens, gap);
    timed = delay;
    play(t2, gens, gap, 40, 5, late, extra ? 10 : -1);
    in_order();
    assert(close_presents == 0);
    /* The queue with the frames on time: `waiting` at the take of frame 4, before any frame is late or extra. */
    int steady = -1;
    for (int i = 0; i < nshown && steady < 0; i++)
        if (shown[i] / 10 == 4) steady = shown_waiting[i];
    assert(steady >= 0);
    const int rise = extra ? gens + 1 : late * (gens + 1) / gap;
    const int past = steady + rise - layer_queue_reserve(), want = past > 0 ? past : 0;
    int cuts = 0, last = 0, at_cut[64], deepest = 0;
    for (int i = 0, j; i < nshown; i = j) {
        j = frame_end(i);
        if (j - i == gens + 1) continue;
        assert(j - i == gens && shown[j - 1] % 10 == 9);
        for (int k = 0; k < gens - 1; k++) assert(shown[i + k] % 10 == k + 1);
        for (int k = 1; k < gens; k++) assert(refresh_of(i + k) == refresh_of(i) + k);
        assert(j < nshown && refresh_of(j) == refresh_of(i) + gap - 1);
        assert(cuts < 64);
        if (!cuts || shown_waiting[i] >= shown_waiting[at_cut[deepest]]) deepest = cuts;
        at_cut[cuts++] = i;
        last = j;
    }
    assert(cuts == want);
    for (int c = deepest; c < cuts; c++) {
        const int i = at_cut[c], j = frame_end(i);
        if (shown_asked[j] - shown_asked[i] != gap * PERIOD) continue;
        const int most = gens + 1 == gap ? 1 : 2;   /* one fewer, or at x3 and 30 fps one or two */
        assert(shown_waiting[j] < shown_waiting[i] && shown_waiting[j] >= shown_waiting[i] - most);
    }
    if (!cuts)   /* nothing left out: from frame 14, well after the late or extra frame */
        while (last < nshown && shown[last] / 10 < 14) last++;
    int plain = 0;
    for (int i = last, j; i < nshown; i = j) {
        j = frame_end(i);
        assert(j - i == gens + 1);
        for (int k = 0; k <= gens; k++) assert(refresh_of(i + k) == refresh_of(i) + at[k]);
        if (j < nshown) assert(refresh_of(j) == refresh_of(i) + gap);
        plain++;
    }
    assert(plain >= 15);
}

/* x4 at 30 fps: a frame leaves an image out, and the game's next frame comes `n` refreshes late. While the refresh one
   before the even step can still be made the next frame starts there; from the first stall that is too long for it, it
   starts on the first refresh it can make and is not asked for one that has passed. No picture is asked for a refresh
   before the next one it can make, or for one that another picture already has. */
static void cut_stall(int t2, int n) {
    timed = 1;
    stall_at = 8;
    stall = n;
    play(t2, 3, 4, 40, 5, 4, -1);
    in_order();
    assert(close_presents == 0);
    int cuts = 0;
    for (int i = 0, j; i < nshown; i = j) {
        j = frame_end(i);
        if (j - i == 4) continue;
        assert(j - i == 3 && j < nshown && shown[i] / 10 == 8);
        const int64_t sooner = refresh_of(i) + 3, can = (shown_asked[j] - 1000000000LL) / PERIOD + 2;
        assert(refresh_of(j) == (sooner > can ? sooner : can));
        cuts++;
    }
    assert(cuts == 1);
    for (int i = 0; i < nshown; i++) {
        assert(shown_at[i] >= shown_asked[i] + 2 * PERIOD);
        assert(i == 0 || shown_at[i] >= shown_at[i - 1] + PERIOD);
    }
}

/* x4 at 30 fps: frame 8 leaves an image out, and frame 9 is shown without the queue (the engine gave no generated images
   for it). The start kept for the next queued frame is not for such a picture: it is asked for the first refresh it can
   make, as it was before frames that leave an image out kept a start. */
static void cut_then_direct(void) {
    timed = 1;
    direct_every = 9;
    play(0, 3, 4, 40, 5, 4, -1);
    in_order();
    int seen = 0;
    for (int i = 0, j; i < nshown; i = j) {
        j = frame_end(i);
        if (shown[i] / 10 != 8) continue;
        assert(j - i == 3 && j < nshown && shown[j] / 10 == 9 && frame_end(j) - j == 1);
        assert(refresh_of(j) == (shown_asked[j] - 1000000000LL) / PERIOD + 2);
        seen = 1;
    }
    assert(seen);
}

/* The rule counts presents the display has not reported, not how far ahead they were asked for: while the display
   reports nothing, frames leave an image out although their refreshes are near. Then x4 at 40 fps, more pictures than
   refreshes, where the rule acts at every frame and the next frame cannot start a refresh sooner. No picture is asked
   for a refresh before the next one it can make, or for one that another picture already has. */
static void cut_floor(int t2) {
    timed = 1;
    if (t2) { layer_enable_t2_alloc(1); t2_on = 1; }
    generations = 3;
    for (int i = 0; i < 30; i++) {
        if (i == 10) deaf = 8;
        frame();
        for (int e = 0; e < 4; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    const int near = nshown;
    for (int i = 0; i < 30; i++) {
        frame();
        for (int e = 0; e < 3; e++) { finish(2); sc_layer_queue_pump(0); refresh(); }
    }
    drain();
    in_order();
    assert(close_presents == 0);
    int cuts[2] = {0, 0};
    for (int i = 0, j; i < nshown; i = j) {
        j = frame_end(i);
        if (j - i < 4) cuts[i >= near]++;
    }
    assert(cuts[0] >= 1 && cuts[1] >= 10);
    for (int i = 0; i < nshown; i++) {
        assert(shown_at[i] >= shown_asked[i] + 2 * PERIOD);
        assert(i == 0 || shown_at[i] >= shown_at[i - 1] + PERIOD);
    }
}

/* Where the rule does not act the schedule is what it was before frames that leave an image out started the next one
   sooner: a frame's pictures at these refreshes from its first, and the next frame `gap` refreshes after the first. */
static void unchanged(int t2, int gens, int gap) {
    const int *at = plain_schedule(gens, gap);
    timed = 1;
    play(t2, gens, gap, 40, 5, 2, -1);
    in_order();
    assert(close_presents == 0);
    int checked = 0;
    for (int i = 0, j; i < nshown; i = j) {
        j = frame_end(i);
        assert(j - i == gens + 1);
        if (shown[i] / 10 < 13 || j == nshown) continue;
        for (int k = 0; k <= gens; k++) assert(refresh_of(i + k) == refresh_of(i) + at[k]);
        assert(refresh_of(j) == refresh_of(i) + gap);
        checked++;
    }
    assert(checked >= 25);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    const char *name = argv[1];
    g_vk = (struct vk_api){.AllocateCommandBuffers = alloc_cmds, .CreateFence = create_fence, .CreateSemaphore = create_sem,
        .GetDeviceProcAddr = proc, .ResetCommandBuffer = reset_cmd, .BeginCommandBuffer = begin_cmd, .EndCommandBuffer = end_cmd,
        .CmdPipelineBarrier = barrier, .CmdClearColorImage = clear, .CmdBlitImage = blit, .QueueSubmit = submit,
        .WaitForFences = wait_fences, .ResetFences = reset_fence, .DeviceWaitIdle = idle, .DestroyImage = destroy_image,
        .FreeMemory = free_memory, .CreateImage = create_image, .GetImageMemoryRequirements = get_img_mem_req,
        .AllocateMemory = alloc_mem, .BindImageMemory = bind_img_mem, .CreateImageView = create_view,
        .DestroyImageView = destroy_view};
    present_setup();
    layer_setup();
    draw = (struct vkp_draw){test_image(GAME, 1), 0, 0, 64, 64, 0, 0, 64, 64, 0};
    engine_on = 1;
    pending_img = 0;
    refresh();
    if (!strcmp(name, "order")) order(1);
    else if (!strcmp(name, "slow-gpu")) order(0);
    else if (!strcmp(name, "mixed")) mixed();
    else if (!strcmp(name, "stopped")) stopped();
    else if (!strcmp(name, "arriving")) arriving();
    else if (!strcmp(name, "swapping")) swapping();
    else if (!strcmp(name, "queued-then-hidden")) queued_then_hidden();
    else if (!strcmp(name, "off")) off();
    else if (!strcmp(name, "marks")) marks();
    else if (!strcmp(name, "ordinary-targets")) ordinary_targets();
    else if (!strcmp(name, "close-frames")) close_frames();
    else if (!strcmp(name, "uneven")) uneven();
    else if (!strcmp(name, "upscale")) upscale();
    else if (!strcmp(name, "direct-tier1")) direct_tier1();
    else if (!strcmp(name, "direct-after-a-pause")) direct_after_a_pause();
    else if (!strcmp(name, "tier2")) tier2();
    else if (!strcmp(name, "tier2-npu-shared")) tier2_npu_shared();
    else if (!strcmp(name, "tier2-rot-crop")) tier2_rot_crop();
    else if (!strcmp(name, "tier2-fallback")) tier2_fallback();
    else if (!strcmp(name, "no-engine")) no_engine();
    else if (!strncmp(name, "refused-", 8)) refused(name + 8);
    else if (!strcmp(name, "scene-quarantine")) scene_quarantine();
    else if (!strcmp(name, "split-shm")) split_shm();
    else if (!strcmp(name, "moved-images")) moved_images();
    else if (!strcmp(name, "moved-images-abandoned")) moved_images_abandoned();
    else if (!strncmp(name, "split-", 6)) split_frame(name[6] - '0');
    else if (!strcmp(name, "begin-frame-quarantine")) begin_frame_quarantine(0);
    else if (!strcmp(name, "queued-begin-frame-quarantine")) begin_frame_quarantine(1);
    else if (!strcmp(name, "framegen-resize-quarantine")) framegen_resize_quarantine();
    else if (!strcmp(name, "recording-refused")) recording_refused();
    else if (!strcmp(name, "undrawable")) undrawable();
    else if (!strcmp(name, "cut-floor-1") || !strcmp(name, "cut-floor-2")) cut_floor(name[10] == '2');
    else if (!strcmp(name, "cut-direct")) cut_then_direct();
    else if (!strncmp(name, "cut-stall-", 10)) {
        int tier, n;
        const int got = sscanf(name, "cut-stall-%d-%d", &tier, &n);
        assert(got == 2);
        cut_stall(tier == 2, n);
    }
    else if (!strncmp(name, "cut-", 4)) {
        int tier, gens, gap, delay, late, extra;
        const int got = sscanf(name, "cut-%d-%d-%d-%d-%d-%d", &tier, &gens, &gap, &delay, &late, &extra);
        assert(got == 6);
        cut(tier == 2, gens, gap, delay, late, extra);
    } else if (!strncmp(name, "unchanged-", 10)) {
        int tier, gens, gap;
        const int got = sscanf(name, "unchanged-%d-%d-%d", &tier, &gens, &gap);
        assert(got == 3);
        unchanged(tier == 2, gens, gap);
    } else return 2;
    return 0;
}
#endif
