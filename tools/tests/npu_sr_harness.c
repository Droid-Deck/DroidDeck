/* The NPU scaling filter's runtime (npu_sr.c) with an NPU that answers, answers late, or does not. */
#define _GNU_SOURCE
#include <assert.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int lsfg_npu_local_wait_full_vtcm_release(int timeout_ms) {
    (void)timeout_ms;
    return 1;
}

#define VK_PRESENT_H
const char *vkp_gpu_name(void) { return "test"; }
void droiddeck_log(const char *tag, const char *fmt, ...);
void vkp_queue_settle(void) {}
int vkp_completion_unknown(void) { return 0; }
int vkp_ahb_memory(void) { return 1; }

#include "npu_sr.c"

struct vk_api g_vk;

static _Atomic int builds, frees, runs, late_lines;
static _Atomic uint32_t vtcm;
static _Atomic int stuck, broken;
static int graph;

void droiddeck_log(const char *tag, const char *fmt, ...) {
    (void)tag;
    if (strstr(fmt, "no answer")) late_lines++;
}

uint8_t *npu_sr_graph_build(uint32_t w, uint32_t h, size_t *bytes) {
    (void)w; (void)h;
    *bytes = 16;
    return calloc(1, 16);
}
wl_fsr4_qnn *wl_fsr4_qnn_init_built_layout(const char *dir, const uint8_t *wpack, size_t bytes, uint32_t vtcm_mb,
                                           const char *cache, const char *name, const char *power, size_t total,
                                           const uint64_t in[2], const uint64_t out[2]) {
    (void)dir; (void)wpack; (void)bytes; (void)cache; (void)name; (void)power; (void)total; (void)in; (void)out;
    vtcm = vtcm_mb;
    builds++;
    return (wl_fsr4_qnn *)&graph;
}
void wl_fsr4_qnn_free(wl_fsr4_qnn *q) { (void)q; frees++; }
const char *wl_fsr4_qnn_last_error(void) { return ""; }
void *wl_fsr4_qnn_ahb(const wl_fsr4_qnn *q) { return (void *)q; }
int wl_fsr4_qnn_dmabuf_fd(const wl_fsr4_qnn *q) { (void)q; return -1; }
int wl_fsr4_qnn_exec_offsets_zc(wl_fsr4_qnn *q, int slot, uint64_t in, uint32_t in_bytes, uint64_t out,
                                uint32_t out_bytes, int zero_copy, double *ms) {
    (void)q; (void)slot; (void)in; (void)in_bytes; (void)out; (void)out_bytes; (void)zero_copy;
    runs++;
    while (stuck) usleep(1000);
    *ms = 1;
    return !broken;
}

static VkResult VKAPI_CALL ahb_props(VkDevice d, const struct AHardwareBuffer *b, VkAndroidHardwareBufferPropertiesANDROID *p) {
    (void)d; (void)b;
    p->allocationSize = 1u << 30;
    p->memoryTypeBits = 1;
    return VK_SUCCESS;
}
static VkResult VKAPI_CALL create_vk_buffer(VkDevice d, const VkBufferCreateInfo *i, const VkAllocationCallbacks *a, VkBuffer *b) {
    (void)d; (void)i; (void)a;
    *b = (VkBuffer)(uintptr_t)5;
    return VK_SUCCESS;
}
static void VKAPI_CALL destroy_vk_buffer(VkDevice d, VkBuffer b, const VkAllocationCallbacks *a) { (void)d; (void)b; (void)a; }
static void VKAPI_CALL requirements(VkDevice d, VkBuffer b, VkMemoryRequirements *r) {
    (void)d; (void)b;
    *r = (VkMemoryRequirements){.size = 4096, .alignment = 1, .memoryTypeBits = 1};
}
static VkResult VKAPI_CALL allocate(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *m) {
    (void)d; (void)i; (void)a;
    *m = (VkDeviceMemory)(uintptr_t)6;
    return VK_SUCCESS;
}
static void VKAPI_CALL free_memory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) { (void)d; (void)m; (void)a; }
static VkResult VKAPI_CALL bind(VkDevice d, VkBuffer b, VkDeviceMemory m, VkDeviceSize o) {
    (void)d; (void)b; (void)m; (void)o;
    return VK_SUCCESS;
}

static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec * 1e3 + (double)t.tv_nsec / 1e6;
}
static const VkPhysicalDeviceMemoryProperties mp = {.memoryTypeCount = 1};
static int ready(int w, int h) {
    struct npu_sr_frame f;
    return npu_sr_ready((VkDevice)(uintptr_t)1, &mp, w, h, &f);
}
static void wait_ready(int w, int h) {
    for (int i = 0; i < 5000; i++) {
        if (ready(w, h)) return;
        usleep(1000);
    }
    assert(!"no graph");
}

int main(void) {
    g_vk.GetAndroidHardwareBufferPropertiesANDROID = ahb_props;
    g_vk.CreateBuffer = create_vk_buffer;
    g_vk.DestroyBuffer = destroy_vk_buffer;
    g_vk.GetBufferMemoryRequirements = requirements;
    g_vk.AllocateMemory = allocate;
    g_vk.FreeMemory = free_memory;
    g_vk.BindBufferMemory = bind;

    /* Without the QNN files, and for a size that does not hold, nothing is built. */
    for (int i = 0; i < 40; i++) assert(!ready(960, 540));
    npu_sr_set_dir("/data");
    for (int i = 0; i < 60; i++) assert(!ready(i & 1 ? 960 : 640, 540));
    assert(builds == 0 && !npu_sr_in_use());

    wait_ready(960, 540);
    assert(builds == 1 && vtcm == VTCM_MB && npu_sr_in_use());
    assert(npu_sr_execute() == 1 && runs == 1);

    /* An NPU that does not answer costs one frame its deadline. Nobody else waits for it, the settings included, and the
     * graph is left alone until it answers. */
    stuck = 1;
    double t = now_ms();
    assert(npu_sr_execute() == 0);
    t = now_ms() - t;
    assert(t >= RUN_LIMIT_MS - 1 && t < 2000 && late_lines == 1);
    t = now_ms();
    npu_sr_set_dir("/data");
    assert(npu_sr_in_use());
    for (int i = 0; i < 100; i++) assert(!ready(960, 540) && !ready(1280, 720) && npu_sr_execute() == 0);
    assert(now_ms() - t < 1000 && runs == 2 && builds == 1 && frees == 0);

    stuck = 0;
    wait_ready(960, 540);
    assert(npu_sr_execute() == 1 && builds == 1);

    /* Hiccups far apart do not add up. */
    for (int i = 0; i < 2 * LATE_RUNS_MAX; i++) {
        for (int k = 0; k < LATE_FORGIVEN_RUNS; k++) assert(npu_sr_execute() == 1);
        stuck = 1;
        assert(npu_sr_execute() == 0);
        stuck = 0;
        wait_ready(960, 540);
    }
    for (int k = 0; k < LATE_FORGIVEN_RUNS; k++) assert(npu_sr_execute() == 1);

    /* One that keeps missing it is left out until the filter is picked again, and its VTCM is not held for it. */
    late_lines = 0;
    while (late_lines < LATE_RUNS_MAX) {
        stuck = 1;
        assert(npu_sr_execute() == 0 && npu_sr_in_use());
        stuck = 0;
        if (late_lines < LATE_RUNS_MAX) wait_ready(960, 540);
    }
    usleep(20000);
    for (int i = 0; i < 40; i++) assert(!ready(960, 540));
    /* The disabled graph remains loaded until its in-flight run returns and keeps its VTCM reservation. */
    assert(npu_sr_in_use());
    npu_sr_set_dir("/data");
    wait_ready(960, 540);
    assert(npu_sr_in_use() && npu_sr_execute() == 1);

    /* Another size takes the graph's place, and a failed run ends its use. */
    wait_ready(1280, 720);
    assert(builds == 2 && frees == 1);
    broken = 1;
    assert(npu_sr_execute() == 0);
    for (int i = 0; i < 40; i++) assert(!ready(1280, 720));
    /* A failed inference disables this resolution, but its loaded graph still owns the NPU reservation. */
    assert(npu_sr_in_use() && builds == 2);
    puts("PASS");
    return 0;
}
