// Completion tracking for the work the upscaler records into the game's command buffers.
//
// The layer records its passes into the GAME's command buffers (from the vkCmdUpdateBuffer doorbell). A recording can
// still be executable (not submitted yet, or submittable again) or pending on a queue long after the engine returns,
// so anything it references (descriptor sets, UBO slots, image views, images, memory, query slots) may be reused or
// destroyed only once that recording can no longer run on the GPU. One WlRetire exists per VkDevice; engines reach it
// as WlVkDispatch.retire (fsr4_pipeline.h).
//
// How engines use it:
//   1. Record time: tok = wl_retire_mark(vk->retire, cb) while recording into cb (once per dispatch is enough; every
//      call for the same recording returns the same token). Store tok with every ring slot, cached view, scratch
//      image or query slot this recording uses. When a resource is used again, keep the newest token.
//   2. Reuse: call wl_retire_poll(vk->retire) once per dispatch, then reuse a slot that one recording at a time uses
//      only if wl_retire_done(vk->retire, slot_tok). A resource several recordings share (a cached view, a stand-in
//      image) is free only if wl_retire_done_through(vk->retire, newest_tok): a newer recording can be done (thrown
//      away unsubmitted) while an older one using the same resource is still pending. When nothing is free, skip
//      or fall back for this frame (or grow the ring); never wait.
//   3. Release: instead of destroying a resource an unfinished recording may use, defer it with its newest token:
//          wl_retire_defer_destroy(vk->retire, tok, WL_RETIRE_IMAGE_VIEW, (uint64_t)(uintptr_t)view);
//      or wl_retire_defer(vk->retire, tok, fn, ctx, arg) for anything else. A deferral runs once tok and every
//      recording marked before it are done (wl_retire_done_through); at once when that already holds. A deferral
//      returns 0 only when the tracker is out of memory: the object is then still the caller's, to keep (never to
//      destroy while a recording may use it).
//   4. Engine teardown runs after wl_retire_flush (device idle): destroy directly there.
//
// Rules:
//   - Token 0 means "no recording" and is always done. Engines always get a tracker (the layer creates no pipeline
//     without one). The functions also accept NULL and then act untracked: mark returns 0, done and done_through
//     report 1, defer runs fn at once, defer_destroy does nothing.
//   - Deferred callbacks run on any thread: inside wl_retire_defer (token already done), from the layer's submit and
//     command buffer hooks, from wl_retire_poll, or at device destruction after vkDeviceWaitIdle. They run with no
//     layer lock held by the tracker, but possibly under the caller's own locks (an engine calling defer or poll
//     holds the pipeline lock). So a callback must only release objects (vkDestroy*/vkFree* through a dispatch that
//     outlives it, free()): no g_mu, no pipeline lock, no wl_retire_* calls. ctx must stay valid until the callback
//     runs; the built-in kinds of wl_retire_defer_destroy need no ctx.
//   - All functions are thread-safe. Lock order: callers may hold g_mu or the pipeline lock while calling in; the
//     tracker's own mutex is innermost and is never held while it calls back.
//
// A recording is done when it can no longer execute: it was discarded (cb begun again, reset, freed, its pool reset
// or destroyed) and every submission of it has completed; or it was begun ONE_TIME_SUBMIT and its one submission has
// completed. Submissions complete when a fence the layer queues right behind the game's submit signals (an empty
// vkQueueSubmit signals only after all earlier work on that queue; when it cannot be queued, the next one queued on
// that queue covers the submission too). Secondary command buffers count as done only when
// discarded (they run inside a primary the tracker does not follow).
#pragma once

#include <stdint.h>
#include <vulkan/vulkan.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct WlRetire WlRetire;
typedef uint64_t WlRetireToken;
// What mark returns when the tracker cannot store the recording (out of memory): never done before device teardown,
// and shared by every such recording, so it does not name one.
#define WL_RETIRE_UNTRACKED UINT64_MAX
typedef void (*WlRetireFn)(void *ctx, uint64_t arg);

typedef enum {
    WL_RETIRE_IMAGE_VIEW,
    WL_RETIRE_IMAGE,
    WL_RETIRE_BUFFER,
    WL_RETIRE_MEMORY,
} WlRetireObject;

// ---- Engine API ----
WlRetireToken wl_retire_mark(WlRetire *r, VkCommandBuffer cb);
int           wl_retire_done(WlRetire *r, WlRetireToken tok);
int           wl_retire_done_through(WlRetire *r, WlRetireToken tok);
// 1 = queued (or run at once); 0 = the tracker is out of memory: nothing was queued, the caller still owns the objects.
int           wl_retire_defer(WlRetire *r, WlRetireToken tok, WlRetireFn fn, void *ctx, uint64_t arg);
int           wl_retire_defer_destroy(WlRetire *r, WlRetireToken tok, WlRetireObject kind, uint64_t handle);
// Both or neither (an image and its memory).
int           wl_retire_defer_destroy2(WlRetire *r, WlRetireToken tok, WlRetireObject kind1, uint64_t handle1,
                                       WlRetireObject kind2, uint64_t handle2);
void          wl_retire_poll(WlRetire *r);
// Tells whether a recording ran, for state its commands set up (a query reset, an image clear): done alone cannot tell
// a recording that completed from one thrown away unsubmitted. wl_retire_watch(r, tok, &w) right after marking tok;
// once wl_retire_done(r, w.tok), w.ran is 1 if a submission of that recording completed on the GPU, else 0. w is the
// caller's (embed it in the state it guards) and may be watched again only once w.tok is done.
typedef struct WlRetireWatch {
    struct WlRetireWatch *next;   // tracker-owned while w.tok is not done
    WlRetireToken tok;
    int ran;
} WlRetireWatch;
void          wl_retire_watch(WlRetire *r, WlRetireToken tok, WlRetireWatch *w);

// ---- Layer API (fsr4_layer.c hooks; next-layer entry points) ----
typedef struct {
    VkDevice                  device;
    PFN_vkQueueSubmit         QueueSubmit;
    PFN_vkCreateFence         CreateFence;
    PFN_vkDestroyFence        DestroyFence;
    PFN_vkGetFenceStatus      GetFenceStatus;
    PFN_vkResetFences         ResetFences;
    PFN_vkDestroyImageView    DestroyImageView;
    PFN_vkDestroyImage        DestroyImage;
    PFN_vkDestroyBuffer       DestroyBuffer;
    PFN_vkFreeMemory          FreeMemory;
} WlRetireDispatch;

WlRetire *wl_retire_create(const WlRetireDispatch *vk);
// After the next layer's call succeeded (allocate, begin, resets) or before it (free, pool destroy: handles can be
// reused as soon as the next layer returns).
void wl_retire_on_allocate(WlRetire *r, VkCommandPool pool, VkCommandBufferLevel level, uint32_t n,
                           const VkCommandBuffer *cbs);
void wl_retire_on_begin(WlRetire *r, VkCommandBuffer cb, VkCommandBufferUsageFlags flags);
void wl_retire_on_reset(WlRetire *r, VkCommandBuffer cb);
void wl_retire_on_free(WlRetire *r, uint32_t n, const VkCommandBuffer *cbs);
void wl_retire_on_pool_reset(WlRetire *r, VkCommandPool pool);
void wl_retire_on_pool_destroy(WlRetire *r, VkCommandPool pool);
// Around the next layer's vkQueueSubmit*, inside the game's call (the queue's external sync is held): prepare before
// it pins the recordings being submitted, done after it with its result queues their completion fence (VK_SUCCESS) or
// unpins them. Pinning first keeps a command buffer that another thread begins again, once this submission has
// completed but before done runs, from being taken for the recording submitted here. done never waits.
#define WL_RETIRE_SUBMIT_LOCAL 16u
typedef struct {
    WlRetireToken local[WL_RETIRE_SUBMIT_LOCAL];
    WlRetireToken *tok;
    uint32_t n, cap;
} WlRetireSubmit;
void wl_retire_submit_prepare(WlRetire *r, uint32_t n, const VkSubmitInfo *submits, WlRetireSubmit *s);
void wl_retire_submit2_prepare(WlRetire *r, uint32_t n, const VkSubmitInfo2 *submits, WlRetireSubmit *s);
void wl_retire_submit_done(WlRetire *r, VkQueue queue, WlRetireSubmit *s, VkResult result);
// With the device idle: every recording counts as done and all deferred callbacks run; later marks return 0 and
// later defers run at once. wl_retire_destroy flushes first if needed, then frees the tracker and its fences.
void wl_retire_flush(WlRetire *r);
void wl_retire_destroy(WlRetire *r);

#ifdef __cplusplus
}
#endif
