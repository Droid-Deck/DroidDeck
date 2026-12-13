// Completion tracking for upscaler work recorded into the game's command buffers (see fsr4_retire.h).
#include "fsr4_retire.h"

#include "dd_upscale_compat.h"
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#define RT_TAG "DroidDeckUpscaleRetire"

// Returned when the tracker cannot store a recording (allocation failure): reported not done until the device is
// idle at destruction, so nothing it guards is reused early.
#define TOK_UNTRACKED WL_RETIRE_UNTRACKED

enum { CB_PRIMARY = 0, CB_SECONDARY = 1, CB_UNKNOWN = 2 };

typedef struct {
    VkCommandBuffer cb;       // VK_NULL_HANDLE = empty slot
    VkCommandPool pool;
    uint8_t level;
    uint8_t one_time;         // ONE_TIME_SUBMIT of the last begin seen; 0 when that begin was not seen
    WlRetireToken cur;        // recording marked since the last begin (validated against recs before use)
} CbEnt;

typedef struct Deferred {
    struct Deferred *next;
    WlRetireToken tok;
    WlRetireFn fn;
    void *ctx;
    uint64_t arg;
} Deferred;

typedef struct {
    Deferred *head;
    Deferred **tail;
} DList;

typedef struct {
    WlRetireToken tok;
    VkCommandPool pool;
    uint32_t pending;         // submissions whose completion has not been seen
    uint8_t closed;           // cannot be submitted again
    uint8_t one_time;
    WlRetireWatch *watch;     // wl_retire_watch nodes, unlinked when the recording is done
} Rec;

enum { FENCE_FREE = 0, FENCE_RESERVED, FENCE_BUSY };

typedef struct {
    VkQueue queue;
    WlRetireToken tok;
} Carry;

typedef struct {
    VkFence fence;
    int state;
    WlRetireToken *cover;     // recordings whose submission this fence completes
    uint32_t ncover, cap;
} FenceEnt;

struct WlRetire {
    pthread_mutex_t mu;
    int live;                 // recordings not done; read without the lock by the fast paths
    int closing;
    // Set by the first mark. Until then begins take the lock-free path and record no flags (one_time stays 0, so a
    // recording on such a begin is held until discarded); from then on every begin records its flags.
    int marked;
    WlRetireToken next_tok;
    WlRetireDispatch vk;
    CbEnt *cbs;
    uint32_t cb_cap, cb_count;
    Rec *recs;                // ascending tok
    uint32_t nrec, rec_cap;
    FenceEnt *fences;
    uint32_t nfence;
    Deferred *deferred;       // ascending tok; each runs once no recording up to its tok is live
    Deferred *orphans;        // deferred on TOK_UNTRACKED: run at flush
    Carry *carry;             // submitted recordings whose completion fence could not be queued yet
    uint32_t ncarry, carry_cap;
};

static int live_now(WlRetire *r) {
    return __atomic_load_n(&r->live, __ATOMIC_ACQUIRE);
}

static void dlist_init(DList *l) {
    l->head = NULL;
    l->tail = &l->head;
}

static void dlist_push(DList *l, Deferred *d) {
    d->next = NULL;
    *l->tail = d;
    l->tail = &d->next;
}

static void dlist_run(DList *l) {
    Deferred *d = l->head;
    while (d) {
        Deferred *n = d->next;
        d->fn(d->ctx, d->arg);
        free(d);
        d = n;
    }
    dlist_init(l);
}

// ---- command buffer table: open addressing, linear probing, load <= 1/2 ----
static uint32_t cb_slot(VkCommandBuffer cb, uint32_t cap) {
    uint64_t h = (uint64_t)(uintptr_t)cb * 0x9E3779B97F4A7C15ull;
    return (uint32_t)(h >> 32) & (cap - 1u);
}

static CbEnt *cb_find(WlRetire *r, VkCommandBuffer cb) {
    if (!r->cb_cap || cb == VK_NULL_HANDLE) return NULL;
    for (uint32_t i = cb_slot(cb, r->cb_cap);; i = (i + 1u) & (r->cb_cap - 1u)) {
        if (r->cbs[i].cb == cb) return &r->cbs[i];
        if (r->cbs[i].cb == VK_NULL_HANDLE) return NULL;
    }
}

static int cb_grow(WlRetire *r) {
    uint32_t cap = r->cb_cap ? r->cb_cap * 2u : 256u;
    CbEnt *n = (CbEnt *)calloc(cap, sizeof *n);
    if (!n) return 0;
    for (uint32_t i = 0; i < r->cb_cap; i++) {
        if (r->cbs[i].cb == VK_NULL_HANDLE) continue;
        uint32_t j = cb_slot(r->cbs[i].cb, cap);
        while (n[j].cb != VK_NULL_HANDLE) j = (j + 1u) & (cap - 1u);
        n[j] = r->cbs[i];
    }
    free(r->cbs);
    r->cbs = n;
    r->cb_cap = cap;
    return 1;
}

static CbEnt *cb_insert(WlRetire *r, VkCommandBuffer cb) {
    CbEnt *e = cb_find(r, cb);
    if (e) return e;
    if ((r->cb_count + 1u) * 2u > r->cb_cap && !cb_grow(r)) return NULL;
    uint32_t i = cb_slot(cb, r->cb_cap);
    while (r->cbs[i].cb != VK_NULL_HANDLE) i = (i + 1u) & (r->cb_cap - 1u);
    memset(&r->cbs[i], 0, sizeof r->cbs[i]);
    r->cbs[i].cb = cb;
    r->cb_count++;
    return &r->cbs[i];
}

static void cb_remove(WlRetire *r, CbEnt *e) {
    uint32_t mask = r->cb_cap - 1u;
    uint32_t i = (uint32_t)(e - r->cbs);
    memset(&r->cbs[i], 0, sizeof r->cbs[i]);
    r->cb_count--;
    for (uint32_t j = (i + 1u) & mask; r->cbs[j].cb != VK_NULL_HANDLE; j = (j + 1u) & mask) {
        uint32_t home = cb_slot(r->cbs[j].cb, r->cb_cap);
        if (((j - home) & mask) >= ((j - i) & mask)) {
            r->cbs[i] = r->cbs[j];
            memset(&r->cbs[j], 0, sizeof r->cbs[j]);
            i = j;
        }
    }
}

// ---- recordings ----
static Rec *rec_find(WlRetire *r, WlRetireToken tok) {
    uint32_t lo = 0, hi = r->nrec;
    while (lo < hi) {
        uint32_t mid = lo + (hi - lo) / 2u;
        if (r->recs[mid].tok < tok) lo = mid + 1u;
        else hi = mid;
    }
    return (lo < r->nrec && r->recs[lo].tok == tok) ? &r->recs[lo] : NULL;
}

// Every recording up to tok is done (recs is sorted, so only the oldest live one matters).
static int done_through_locked(const WlRetire *r, WlRetireToken tok) {
    return r->closing || (tok != TOK_UNTRACKED && (r->nrec == 0 || r->recs[0].tok > tok));
}

static void release_ready_locked(WlRetire *r, DList *ready) {
    while (r->deferred && done_through_locked(r, r->deferred->tok)) {
        Deferred *d = r->deferred;
        r->deferred = d->next;
        dlist_push(ready, d);
    }
}

// The recording marked for this command buffer if it is still being recorded or executable.
static Rec *rec_current(WlRetire *r, const CbEnt *e) {
    if (!e || !e->cur) return NULL;
    Rec *x = rec_find(r, e->cur);
    return (x && !x->closed) ? x : NULL;
}

static void rec_retire(WlRetire *r, Rec *x, DList *ready) {
    for (WlRetireWatch *w = x->watch, *n; w; w = n) {
        n = w->next;
        w->next = NULL;
    }
    uint32_t i = (uint32_t)(x - r->recs);
    memmove(&r->recs[i], &r->recs[i + 1u], (size_t)(r->nrec - i - 1u) * sizeof *r->recs);
    r->nrec--;
    __atomic_sub_fetch(&r->live, 1, __ATOMIC_RELEASE);
    if (i == 0) release_ready_locked(r, ready);
}

// Returns 1 when x was retired (x is then invalid).
static int rec_check(WlRetire *r, Rec *x, DList *ready) {
    if (!x->closed || x->pending) return 0;
    rec_retire(r, x, ready);
    return 1;
}

static void rec_close(WlRetire *r, Rec *x, DList *ready) {
    if (!x) return;
    x->closed = 1;
    rec_check(r, x, ready);
}

static void close_pool_recs(WlRetire *r, VkCommandPool pool, DList *ready) {
    if (pool == VK_NULL_HANDLE) return;
    for (uint32_t i = 0; i < r->nrec;) {
        Rec *x = &r->recs[i];
        if (x->pool == pool && !x->closed) {
            x->closed = 1;
            if (rec_check(r, x, ready)) continue;
        }
        i++;
    }
}

// ---- fences ----
// ran = 0: the work counts as complete without having run (lost device).
static void fence_complete(WlRetire *r, FenceEnt *f, DList *ready, int ran) {
    for (uint32_t k = 0; k < f->ncover; k++) {
        Rec *x = rec_find(r, f->cover[k]);
        if (x && x->pending) {
            x->pending--;
            if (ran) for (WlRetireWatch *w = x->watch; w; w = w->next) w->ran = 1;
            rec_check(r, x, ready);
        }
    }
    f->ncover = 0;
}

static void poll_fences_locked(WlRetire *r, DList *ready) {
    for (uint32_t i = 0; i < r->nfence; i++) {
        FenceEnt *f = &r->fences[i];
        if (f->state != FENCE_BUSY) continue;
        VkResult s = r->vk.GetFenceStatus(r->vk.device, f->fence);
        // A lost device runs nothing more, so its work counts as complete.
        if (s != VK_SUCCESS && s != VK_ERROR_DEVICE_LOST) continue;
        fence_complete(r, f, ready, s == VK_SUCCESS);
        if (s != VK_SUCCESS || r->vk.ResetFences(r->vk.device, 1, &f->fence) != VK_SUCCESS) {
            r->vk.DestroyFence(r->vk.device, f->fence, NULL);
            f->fence = VK_NULL_HANDLE;
        }
        f->state = FENCE_FREE;
    }
}

// A free slot with an unsignaled fence, or -1.
static int fence_acquire_locked(WlRetire *r) {
    int idx = -1;
    for (uint32_t i = 0; i < r->nfence && idx < 0; i++) {
        if (r->fences[i].state == FENCE_FREE && r->fences[i].fence != VK_NULL_HANDLE) idx = (int)i;
    }
    for (uint32_t i = 0; i < r->nfence && idx < 0; i++) {
        if (r->fences[i].state == FENCE_FREE) idx = (int)i;
    }
    if (idx < 0) {
        FenceEnt *n = (FenceEnt *)realloc(r->fences, (r->nfence + 1u) * sizeof *n);
        if (!n) return -1;
        r->fences = n;
        memset(&n[r->nfence], 0, sizeof n[r->nfence]);
        idx = (int)r->nfence++;
    }
    FenceEnt *f = &r->fences[idx];
    if (f->fence == VK_NULL_HANDLE) {
        VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
        if (r->vk.CreateFence(r->vk.device, &fci, NULL, &f->fence) != VK_SUCCESS) {
            f->fence = VK_NULL_HANDLE;
            return -1;
        }
    }
    return idx;
}

static int fence_set_cover(FenceEnt *f, const WlRetireToken *tok, uint32_t n) {
    if (n > f->cap) {
        WlRetireToken *c = (WlRetireToken *)realloc(f->cover, n * sizeof *c);
        if (!c) return 0;
        f->cover = c;
        f->cap = n;
    }
    memcpy(f->cover, tok, n * sizeof *tok);
    f->ncover = n;
    return 1;
}

// ---- engine API ----
WlRetireToken wl_retire_mark(WlRetire *r, VkCommandBuffer cb) {
    if (!r || cb == VK_NULL_HANDLE) return 0;
    WlRetireToken tok = 0;
    pthread_mutex_lock(&r->mu);
    if (r->closing) goto out;
    CbEnt *e = cb_find(r, cb);
    if (!e && (e = cb_insert(r, cb)) != NULL) e->level = CB_UNKNOWN;
    if (rec_current(r, e)) {
        tok = e->cur;
        goto out;
    }
    if (r->nrec == r->rec_cap) {
        uint32_t cap = r->rec_cap ? r->rec_cap * 2u : 64u;
        Rec *n = (Rec *)realloc(r->recs, cap * sizeof *n);
        if (!n) {
            tok = TOK_UNTRACKED;
            goto out;
        }
        r->recs = n;
        r->rec_cap = cap;
    }
    if (!r->marked) __atomic_store_n(&r->marked, 1, __ATOMIC_RELEASE);
    Rec *x = &r->recs[r->nrec++];
    memset(x, 0, sizeof *x);
    x->tok = ++r->next_tok;
    if (e) {
        x->pool = e->pool;
        x->one_time = e->level == CB_PRIMARY && e->one_time;
        e->cur = x->tok;
    }
    __atomic_add_fetch(&r->live, 1, __ATOMIC_RELEASE);
    tok = x->tok;
out:
    pthread_mutex_unlock(&r->mu);
    return tok;
}

int wl_retire_done(WlRetire *r, WlRetireToken tok) {
    if (!r || !tok) return 1;
    if (tok != TOK_UNTRACKED && live_now(r) == 0) return 1;
    pthread_mutex_lock(&r->mu);
    int done = r->closing || (tok != TOK_UNTRACKED && !rec_find(r, tok));
    pthread_mutex_unlock(&r->mu);
    return done;
}

int wl_retire_done_through(WlRetire *r, WlRetireToken tok) {
    if (!r || !tok) return 1;
    if (tok != TOK_UNTRACKED && live_now(r) == 0) return 1;
    pthread_mutex_lock(&r->mu);
    int done = done_through_locked(r, tok);
    pthread_mutex_unlock(&r->mu);
    return done;
}

// Queues the n (at most 2) releases on tok, all or none. 1 = queued, or run at once when tok is done; 0 = out of
// memory: nothing queued and nothing run, the caller keeps the objects.
static int defer_n(WlRetire *r, WlRetireToken tok, uint32_t n, const WlRetireFn *fn, void *const *ctx, const uint64_t *arg) {
    if (r && tok) {
        pthread_mutex_lock(&r->mu);
        if (!done_through_locked(r, tok)) {
            Deferred *d[2] = {NULL, NULL};
            for (uint32_t i = 0; i < n; i++) {
                if (!fn[i]) continue;
                d[i] = (Deferred *)malloc(sizeof *d[i]);
                if (!d[i]) {
                    pthread_mutex_unlock(&r->mu);
                    for (uint32_t k = 0; k < i; k++) free(d[k]);
                    dd_upscale_log(DD_LOG_WARN, RT_TAG, "out of memory: a release waiting for the GPU is not queued");
                    return 0;
                }
            }
            for (uint32_t i = 0; i < n; i++) {
                if (!d[i]) continue;
                *d[i] = (Deferred){NULL, tok, fn[i], ctx[i], arg[i]};
                Deferred **at = tok == TOK_UNTRACKED ? &r->orphans : &r->deferred;
                if (tok != TOK_UNTRACKED) while (*at && (*at)->tok <= tok) at = &(*at)->next;
                d[i]->next = *at;
                *at = d[i];
            }
            pthread_mutex_unlock(&r->mu);
            return 1;
        }
        pthread_mutex_unlock(&r->mu);
    }
    for (uint32_t i = 0; i < n; i++) {
        if (fn[i]) fn[i](ctx[i], arg[i]);
    }
    return 1;
}

int wl_retire_defer(WlRetire *r, WlRetireToken tok, WlRetireFn fn, void *ctx, uint64_t arg) {
    return defer_n(r, tok, 1, &fn, &ctx, &arg);
}

static void destroy_image_view(void *ctx, uint64_t h) {
    WlRetire *r = (WlRetire *)ctx;
    r->vk.DestroyImageView(r->vk.device, (VkImageView)(uintptr_t)h, NULL);
}
static void destroy_image(void *ctx, uint64_t h) {
    WlRetire *r = (WlRetire *)ctx;
    r->vk.DestroyImage(r->vk.device, (VkImage)(uintptr_t)h, NULL);
}
static void destroy_buffer(void *ctx, uint64_t h) {
    WlRetire *r = (WlRetire *)ctx;
    r->vk.DestroyBuffer(r->vk.device, (VkBuffer)(uintptr_t)h, NULL);
}
static void free_memory(void *ctx, uint64_t h) {
    WlRetire *r = (WlRetire *)ctx;
    r->vk.FreeMemory(r->vk.device, (VkDeviceMemory)(uintptr_t)h, NULL);
}

static WlRetireFn destroy_fn(const WlRetire *r, WlRetireObject kind) {
    switch (kind) {
        case WL_RETIRE_IMAGE_VIEW: return r->vk.DestroyImageView ? destroy_image_view : NULL;
        case WL_RETIRE_IMAGE:      return r->vk.DestroyImage ? destroy_image : NULL;
        case WL_RETIRE_BUFFER:     return r->vk.DestroyBuffer ? destroy_buffer : NULL;
        case WL_RETIRE_MEMORY:     return r->vk.FreeMemory ? free_memory : NULL;
    }
    return NULL;
}

int wl_retire_defer_destroy(WlRetire *r, WlRetireToken tok, WlRetireObject kind, uint64_t handle) {
    if (!r || !handle) return 1;
    return wl_retire_defer(r, tok, destroy_fn(r, kind), r, handle);
}

int wl_retire_defer_destroy2(WlRetire *r, WlRetireToken tok, WlRetireObject kind1, uint64_t handle1,
                             WlRetireObject kind2, uint64_t handle2) {
    if (!r) return 1;
    WlRetireFn fn[2] = { handle1 ? destroy_fn(r, kind1) : NULL, handle2 ? destroy_fn(r, kind2) : NULL };
    void *ctx[2] = { r, r };
    uint64_t arg[2] = { handle1, handle2 };
    return defer_n(r, tok, 2, fn, ctx, arg);
}

void wl_retire_watch(WlRetire *r, WlRetireToken tok, WlRetireWatch *w) {
    if (!w) return;
    w->next = NULL;
    w->tok = tok;
    w->ran = 0;
    if (!r || !tok || tok == TOK_UNTRACKED) return;
    pthread_mutex_lock(&r->mu);
    Rec *x = rec_find(r, tok);
    if (x) {
        w->next = x->watch;
        x->watch = w;
    }
    pthread_mutex_unlock(&r->mu);
}

void wl_retire_poll(WlRetire *r) {
    if (!r || live_now(r) == 0) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    poll_fences_locked(r, &ready);
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

// ---- layer API ----
WlRetire *wl_retire_create(const WlRetireDispatch *vk) {
    if (!vk || !vk->device || !vk->QueueSubmit || !vk->CreateFence || !vk->DestroyFence || !vk->GetFenceStatus ||
        !vk->ResetFences)
        return NULL;
    WlRetire *r = (WlRetire *)calloc(1, sizeof *r);
    if (!r) return NULL;
    if (pthread_mutex_init(&r->mu, NULL) != 0) {
        free(r);
        return NULL;
    }
    r->vk = *vk;
    return r;
}

void wl_retire_on_allocate(WlRetire *r, VkCommandPool pool, VkCommandBufferLevel level, uint32_t n,
                           const VkCommandBuffer *cbs) {
    if (!r || !cbs) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    for (uint32_t i = 0; i < n; i++) {
        CbEnt *e = cb_insert(r, cbs[i]);
        if (!e) continue;  // unknown at mark time: tracked without a pool, never treated as ONE_TIME
        // A reused handle: the old command buffer was freed, so its recording is over.
        rec_close(r, rec_current(r, e), &ready);
        e->pool = pool;
        e->level = level == VK_COMMAND_BUFFER_LEVEL_SECONDARY ? CB_SECONDARY : CB_PRIMARY;
        e->one_time = 0;
        e->cur = 0;
    }
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

void wl_retire_on_begin(WlRetire *r, VkCommandBuffer cb, VkCommandBufferUsageFlags flags) {
    if (!r || (live_now(r) == 0 && !__atomic_load_n(&r->marked, __ATOMIC_ACQUIRE))) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    CbEnt *e = cb_find(r, cb);
    if (e) {
        rec_close(r, rec_current(r, e), &ready);
        e->cur = 0;
        e->one_time = (flags & VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT) ? 1 : 0;
    }
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

void wl_retire_on_reset(WlRetire *r, VkCommandBuffer cb) {
    if (!r || live_now(r) == 0) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    CbEnt *e = cb_find(r, cb);
    if (e) {
        rec_close(r, rec_current(r, e), &ready);
        e->cur = 0;
        e->one_time = 0;
    }
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

void wl_retire_on_free(WlRetire *r, uint32_t n, const VkCommandBuffer *cbs) {
    if (!r || !cbs) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    for (uint32_t i = 0; i < n; i++) {
        CbEnt *e = cb_find(r, cbs[i]);
        if (!e) continue;
        rec_close(r, rec_current(r, e), &ready);
        cb_remove(r, e);
    }
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

void wl_retire_on_pool_reset(WlRetire *r, VkCommandPool pool) {
    if (!r || live_now(r) == 0) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    close_pool_recs(r, pool, &ready);
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

void wl_retire_on_pool_destroy(WlRetire *r, VkCommandPool pool) {
    if (!r || pool == VK_NULL_HANDLE) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    close_pool_recs(r, pool, &ready);
    // A removal can shift a later entry into slot i, so slot i is looked at again.
    for (uint32_t i = 0; i < r->cb_cap;) {
        if (r->cbs[i].cb != VK_NULL_HANDLE && r->cbs[i].pool == pool) cb_remove(r, &r->cbs[i]);
        else i++;
    }
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

static int tok_push(WlRetireSubmit *l, WlRetireToken tok) {
    if (l->n == l->cap) {
        uint32_t cap = l->cap * 2u;
        WlRetireToken *t = (WlRetireToken *)malloc(cap * sizeof *t);
        if (!t) return 0;
        memcpy(t, l->tok, l->n * sizeof *t);
        if (l->tok != l->local) free(l->tok);
        l->tok = t;
        l->cap = cap;
    }
    l->tok[l->n++] = tok;
    return 1;
}

static void submit_init(WlRetireSubmit *l) {
    l->tok = l->local;
    l->n = 0;
    l->cap = WL_RETIRE_SUBMIT_LOCAL;
}

static void submit_pin_locked(WlRetire *r, VkCommandBuffer cb, WlRetireSubmit *l) {
    Rec *x = rec_current(r, cb_find(r, cb));
    // Without room the recording is not counted: it then waits for the game to discard the command buffer, which the
    // game may only do once this submission has completed.
    if (!x || !tok_push(l, x->tok)) return;
    x->pending++;
}

void wl_retire_submit_prepare(WlRetire *r, uint32_t n, const VkSubmitInfo *submits, WlRetireSubmit *s) {
    submit_init(s);
    if (!r || !submits || live_now(r) == 0) return;
    pthread_mutex_lock(&r->mu);
    for (uint32_t i = 0; i < n; i++) {
        for (uint32_t j = 0; j < submits[i].commandBufferCount; j++)
            submit_pin_locked(r, submits[i].pCommandBuffers[j], s);
    }
    pthread_mutex_unlock(&r->mu);
}

void wl_retire_submit2_prepare(WlRetire *r, uint32_t n, const VkSubmitInfo2 *submits, WlRetireSubmit *s) {
    submit_init(s);
    if (!r || !submits || live_now(r) == 0) return;
    pthread_mutex_lock(&r->mu);
    for (uint32_t i = 0; i < n; i++) {
        for (uint32_t j = 0; j < submits[i].commandBufferInfoCount; j++)
            submit_pin_locked(r, submits[i].pCommandBufferInfos[j].commandBuffer, s);
    }
    pthread_mutex_unlock(&r->mu);
}

// Keeps the submissions whose completion fence could not be queued: the next fence queued on the same queue signals
// after them too. Returns 0 when there is no room (they then stay pending until the device is idle at destruction).
static int carry_add_locked(WlRetire *r, VkQueue queue, const WlRetireSubmit *l) {
    uint32_t need = r->ncarry + l->n;
    if (need > r->carry_cap) {
        uint32_t cap = r->carry_cap ? r->carry_cap : 16u;
        while (cap < need) cap *= 2u;
        Carry *c = (Carry *)realloc(r->carry, cap * sizeof *c);
        if (!c) return 0;
        r->carry = c;
        r->carry_cap = cap;
    }
    for (uint32_t i = 0; i < l->n; i++) r->carry[r->ncarry + i] = (Carry){queue, l->tok[i]};
    __atomic_store_n(&r->ncarry, need, __ATOMIC_RELAXED);
    return 1;
}

// Moves the carried submissions of this queue into l, so the fence queued now covers them.
static void carry_take_locked(WlRetire *r, VkQueue queue, WlRetireSubmit *l) {
    uint32_t n = r->ncarry;
    for (uint32_t i = 0; i < n;) {
        if (r->carry[i].queue == queue && tok_push(l, r->carry[i].tok)) r->carry[i] = r->carry[--n];
        else i++;
    }
    __atomic_store_n(&r->ncarry, n, __ATOMIC_RELAXED);
}

// Queues a fence behind the submission that put the recordings in l on the queue; unlocks r->mu. Never waits: a game
// may submit work that waits for a semaphore it signals from the host only after its submit has returned.
static void submit_finish(WlRetire *r, VkQueue queue, WlRetireSubmit *l, DList *ready) {
    if (l->n == 0) {
        pthread_mutex_unlock(&r->mu);
        dlist_run(ready);
        return;
    }
    int fi = fence_acquire_locked(r);
    if (fi >= 0 && !fence_set_cover(&r->fences[fi], l->tok, l->n)) fi = -1;
    VkFence fence = VK_NULL_HANDLE;
    if (fi >= 0) {
        r->fences[fi].state = FENCE_RESERVED;
        fence = r->fences[fi].fence;
    }
    pthread_mutex_unlock(&r->mu);

    // The empty batch signals once everything submitted to this queue before it has completed.
    VkResult sr = fence != VK_NULL_HANDLE ? r->vk.QueueSubmit(queue, 0, NULL, fence) : VK_ERROR_OUT_OF_HOST_MEMORY;

    pthread_mutex_lock(&r->mu);
    if (sr == VK_SUCCESS) {
        r->fences[fi].state = FENCE_BUSY;
    } else {
        if (fi >= 0) {
            r->fences[fi].ncover = 0;
            r->fences[fi].state = FENCE_FREE;
        }
        if (sr == VK_ERROR_DEVICE_LOST) {
            // A lost device runs nothing more.
            FenceEnt tmp = { .cover = l->tok, .ncover = l->n };
            fence_complete(r, &tmp, ready, 0);
        } else if (!carry_add_locked(r, queue, l)) {
            dd_upscale_log(DD_LOG_WARN, RT_TAG, "completion fence not queued (%d); its work counts as pending until the device is destroyed", sr);
        }
    }
    poll_fences_locked(r, ready);
    pthread_mutex_unlock(&r->mu);
    dlist_run(ready);
}

void wl_retire_submit_done(WlRetire *r, VkQueue queue, WlRetireSubmit *s, VkResult result) {
    if (!s) return;
    if (r && (s->n || __atomic_load_n(&r->ncarry, __ATOMIC_RELAXED))) {
        DList ready;
        dlist_init(&ready);
        pthread_mutex_lock(&r->mu);
        for (uint32_t i = 0; i < s->n; i++) {
            Rec *x = rec_find(r, s->tok[i]);
            if (!x) continue;
            if (result != VK_SUCCESS) {
                // Not submitted: the command buffers stay as they were.
                x->pending--;
                rec_check(r, x, &ready);
            } else if (x->one_time) {
                x->closed = 1;
            }
        }
        if (result != VK_SUCCESS) s->n = 0;
        if (r->ncarry) carry_take_locked(r, queue, s);
        submit_finish(r, queue, s, &ready);
    }
    if (s->tok != s->local) free(s->tok);
    s->tok = s->local;
    s->n = 0;
}

void wl_retire_flush(WlRetire *r) {
    if (!r) return;
    DList ready;
    dlist_init(&ready);
    pthread_mutex_lock(&r->mu);
    r->closing = 1;
    while (r->nrec) rec_retire(r, &r->recs[r->nrec - 1u], &ready);
    release_ready_locked(r, &ready);
    while (r->orphans) {
        Deferred *d = r->orphans;
        r->orphans = d->next;
        dlist_push(&ready, d);
    }
    for (uint32_t i = 0; i < r->nfence; i++) r->fences[i].ncover = 0;
    __atomic_store_n(&r->ncarry, 0u, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&r->mu);
    dlist_run(&ready);
}

void wl_retire_destroy(WlRetire *r) {
    if (!r) return;
    if (!r->closing) wl_retire_flush(r);
    uint32_t queued = 0;
    for (uint32_t i = 0; i < r->nfence; i++) {
        FenceEnt *f = &r->fences[i];
        // Still queued when the device could not be waited for: left alone rather than destroyed while in use.
        if (f->fence != VK_NULL_HANDLE && f->state == FENCE_BUSY &&
            r->vk.GetFenceStatus(r->vk.device, f->fence) == VK_NOT_READY)
            queued++;
        else if (f->fence != VK_NULL_HANDLE)
            r->vk.DestroyFence(r->vk.device, f->fence, NULL);
        free(f->cover);
    }
    if (queued) dd_upscale_log(DD_LOG_WARN, RT_TAG, "%u completion fences still queued at destruction are not destroyed", queued);
    free(r->fences);
    free(r->carry);
    free(r->recs);
    free(r->cbs);
    pthread_mutex_destroy(&r->mu);
    free(r);
}
