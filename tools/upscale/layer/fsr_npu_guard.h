#pragma once

#include <stdint.h>
#include <time.h>
#include <vulkan/vulkan.h>

#include "fsr4_pipeline.h"

#define WL_NPU_GUARD_MARK_SLOT    2u
#define WL_NPU_GUARD_HOLD_MIN_MS  1000u
#define WL_NPU_GUARD_HOLD_MAX_MS  64000u
#define WL_NPU_GUARD_MARK_RENEW_NS 3000000000LL
#define WL_NPU_GUARD_MARK_FAST_NS  200000000LL

typedef struct {
    uint32_t done_seq[2];
    int late[2];
    uint32_t hold_ms;
    int busy;
    volatile int paused;
    int64_t pause_ns;
    int64_t mark_ns;
    uint32_t mark_seq;
} WlNpuGuard;

static inline int64_t wl_npu_guard_now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000LL + (int64_t)t.tv_nsec;
}

static inline int wl_npu_guard_paused(const WlNpuGuard *g) {
    return __atomic_load_n(&g->paused, __ATOMIC_ACQUIRE);
}

static inline void wl_npu_guard_release_late(WlNpuGuard *g, const WlVkDispatch *vk, const volatile uint32_t *retired,
                                             const VkEvent ev_done[2]) {
    if ((!g->late[0] && !g->late[1]) || !vk->SetEvent || !vk->GetEventStatus) return;
    for (int s = 0; s < 2; s++) {
        if (!g->late[s] || !ev_done[s]) continue;
        const uint32_t ran = __atomic_load_n(&retired[s], __ATOMIC_ACQUIRE);
        if ((int32_t)(ran - g->done_seq[s]) > 0) {
            g->late[s] = 0;
            continue;
        }
        const int unset = vk->GetEventStatus(vk->device, ev_done[s]) == VK_EVENT_RESET;
        const uint32_t next = __atomic_load_n(&retired[s ^ 1], __ATOMIC_ACQUIRE);
        if (unset && (int32_t)(next - ran) < 0) vk->SetEvent(vk->device, ev_done[s]);
        if (ran == g->done_seq[s]) g->late[s] = 0;
    }
}

static inline int wl_npu_guard_wait_prepass(WlNpuGuard *g, const WlVkDispatch *vk, const void *retire_map,
                                            const VkEvent ev_done[2], int slot, uint32_t seq, int gpu_wait,
                                            const volatile int *stop) {
    const volatile uint32_t *retired = (const volatile uint32_t *)retire_map;
    const int retry = __atomic_load_n(&g->hold_ms, __ATOMIC_RELAXED) != 0u;
    const int max_iter = wl_npu_guard_paused(g) ? 1 : gpu_wait && !retry ? 8000 : 1000;
    for (int iter = 0; iter < max_iter && !*stop; iter++) {
        if ((int32_t)(__atomic_load_n(&retired[slot], __ATOMIC_ACQUIRE) - seq) >= 0) return 1;
        if (gpu_wait) wl_npu_guard_release_late(g, vk, retired, ev_done);
        struct timespec ts = { 0, (iter == 0) ? 1000000L : 250000L };
        clock_nanosleep(CLOCK_MONOTONIC, 0, &ts, NULL);
    }
    return 0;
}

static inline void wl_npu_guard_job_done(WlNpuGuard *g, int slot, uint32_t seq, int timed_out, int exec_ok) {
    g->done_seq[slot] = seq;
    if (timed_out) g->late[slot] = 1;
    if (exec_ok) __atomic_store_n(&g->hold_ms, 0u, __ATOMIC_RELAXED);
}

static inline int wl_npu_guard_pause(WlNpuGuard *g) {
    if (wl_npu_guard_paused(g)) return 0;
    uint32_t hold = g->hold_ms ? g->hold_ms * 2u : WL_NPU_GUARD_HOLD_MIN_MS;
    if (hold > WL_NPU_GUARD_HOLD_MAX_MS) hold = WL_NPU_GUARD_HOLD_MAX_MS;
    __atomic_store_n(&g->hold_ms, hold, __ATOMIC_RELAXED);
    __atomic_store_n(&g->paused, 1, __ATOMIC_RELEASE);
    return 1;
}

static inline int wl_npu_guard_caught_up(WlNpuGuard *g, const void *retire_map) {
    const volatile uint32_t *retired = (const volatile uint32_t *)retire_map;
    const int64_t now = wl_npu_guard_now();
    if (!g->pause_ns) {
        g->pause_ns = now;
        g->mark_ns = 0;
    }
    if (!g->mark_ns) return 0;
    const int64_t took = now - g->mark_ns;
    if (__atomic_load_n(&retired[WL_NPU_GUARD_MARK_SLOT], __ATOMIC_ACQUIRE) != g->mark_seq) {
        if (took > WL_NPU_GUARD_MARK_RENEW_NS) g->mark_ns = 0;
        return 0;
    }
    g->mark_ns = 0;
    return took <= WL_NPU_GUARD_MARK_FAST_NS &&
           now - g->pause_ns >= (int64_t)__atomic_load_n(&g->hold_ms, __ATOMIC_RELAXED) * 1000000LL;
}

static inline void wl_npu_guard_mark(WlNpuGuard *g, const WlVkDispatch *vk, VkCommandBuffer cb, VkBuffer retire_buf) {
    if (g->mark_ns) return;
    VkMemoryBarrier done = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT };
    VkMemoryBarrier seen = { VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT };
    vk->CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                           1, &done, 0, NULL, 0, NULL);
    vk->CmdFillBuffer(cb, retire_buf, (VkDeviceSize)WL_NPU_GUARD_MARK_SLOT * 4u, 4u, ++g->mark_seq);
    vk->CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0,
                           1, &seen, 0, NULL, 0, NULL);
    g->mark_ns = wl_npu_guard_now();
}

static inline void wl_npu_guard_resume(WlNpuGuard *g) {
    g->late[0] = g->late[1] = 0;
    g->pause_ns = 0;
    g->mark_ns = 0;
    __atomic_store_n(&g->paused, 0, __ATOMIC_RELEASE);
}
