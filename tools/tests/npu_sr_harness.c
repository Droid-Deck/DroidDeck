/* The NPU scaling filter's runtime (npu_sr.c) with an NPU that answers, answers late, or does not. */
#define _GNU_SOURCE
#include <assert.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define VK_PRESENT_H
const char *vkp_gpu_name(void) { return "test"; }
void droiddeck_log(const char *tag, const char *fmt, ...);
void vkp_queue_settle(void) {}
int vkp_completion_unknown(void) { return 0; }
int vkp_ahb_memory(void) { return 1; }
static _Atomic int room = 1;
int lsfg_npu_leaves_room(void) { return room; }

#include <pthread.h>
static _Atomic int threads, refuse_thread;
static int counted_create(pthread_t *t, const pthread_attr_t *a, void *(*f)(void *), void *arg) {
    if (refuse_thread && !--refuse_thread) return 1;
    threads++;
    return pthread_create(t, a, f, arg);
}
#define pthread_create counted_create
static _Atomic int timed_waits;
static int counted_wait(pthread_cond_t *cv, pthread_mutex_t *mu, const struct timespec *until) {
    timed_waits++;
    return pthread_cond_timedwait(cv, mu, until);
}
#define pthread_cond_timedwait counted_wait
#define RUN_RECOVERY_MS 400
#define BUILD_RECOVERY_MS 1200
#include "npu_sr.c"

struct vk_api g_vk;

static _Atomic int builds, frees, runs, late_lines;
static _Atomic uint32_t vtcm;
static _Atomic int stuck, broken, build_stuck, build_fails, build_entered, withdrawn_in_run;
static _Atomic unsigned dsp_session = 1;
static _Atomic int kill_calls, kills_put_off;
static _Atomic int kill_answer = -1; /* refused, put off (0), done (1) or done with no session count (2) */
static int graph;

void droiddeck_log(const char *tag, const char *fmt, ...) {
    (void)tag;
    if (strstr(fmt, "no answer")) late_lines++;
}

unsigned lsfg_npu_local_dsp_generation(void) {
    return dsp_session;
}

int lsfg_npu_local_dsp_kill_pending(void) { return 0; }

int lsfg_npu_local_kill_stuck_session(unsigned expected_generation) {
    if (!kill_answer) kills_put_off++;
    if (kill_answer <= 0) return kill_answer;
    if (dsp_session != expected_generation) return 1;
    kill_calls++;
    if (kill_answer == 1) dsp_session++;
    stuck = 0; /* the fake FastRPC session kill makes the outstanding graphExecute return */
    build_stuck = 0; /* and releases a graph initialization blocked in DSP setup */
    return 1;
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
    const int fails = build_fails;
    build_entered++;
    while (build_stuck) usleep(1000);
    return fails ? NULL : (wl_fsr4_qnn *)&graph;
}
void wl_fsr4_qnn_free(wl_fsr4_qnn *q) { (void)q; frees++; }
int wl_fsr4_qnn_kill_stuck_dsp_session(void) { return -1; }
const char *wl_fsr4_qnn_last_error(void) { return ""; }
void *wl_fsr4_qnn_ahb(const wl_fsr4_qnn *q) { return (void *)q; }
int wl_fsr4_qnn_dmabuf_fd(const wl_fsr4_qnn *q) { (void)q; return -1; }
int wl_fsr4_qnn_exec_offsets_zc(wl_fsr4_qnn *q, int slot, uint64_t in, uint32_t in_bytes, uint64_t out,
                                uint32_t out_bytes, int zero_copy, double *ms) {
    (void)q; (void)slot; (void)in; (void)in_bytes; (void)out; (void)out_bytes; (void)zero_copy;
    runs++;
    while (stuck) usleep(1000);
    if (withdrawn_in_run) npu_sr_set_dir(NULL);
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

/* The last runs before earlier late ones are forgiven: all of them would take a busy machine past a deadline. */
static void runs_until_forgiven(void) {
    g_runs_in_time = LATE_FORGIVEN_RUNS - 3;
    for (int i = 0; i < 2; i++) assert(npu_sr_execute() == 1);
    assert(npu_sr_execute() == 1 && !g_late_runs);
}

static void *pick_during_a_run(void *arg) {
    pthread_mutex_lock(&g_mu);
    while (g_run == RUN_NONE) {
        pthread_mutex_unlock(&g_mu);
        usleep(100);
        pthread_mutex_lock(&g_mu);
    }
    pthread_mutex_unlock(&g_mu);
    npu_sr_picked();
    return arg;
}

static int recovery(void) {
    pthread_mutex_lock(&g_mu);
    const int r = g_run_recovery;
    pthread_mutex_unlock(&g_mu);
    return r;
}

static void wait_let_go(void) {
    for (int i = 0; i < 5000 && npu_sr_in_use(); i++) usleep(1000);
    assert(!npu_sr_in_use());
}

static void not_tried_again(int entered) {
    for (int i = 0; i < 200; i++) {
        assert(i < 100 ? !ready(800, 450) : !ready(640, 360));
        usleep(1000);
    }
    pthread_mutex_lock(&g_mu);
    assert(build_entered == entered && !g_want_w && !g_building && !g_graph);
    pthread_mutex_unlock(&g_mu);
}

/* Another filter is chosen: the graph goes at once, but never under a run, nor when the filter is back in time. */
static void another_filter(void) {
    int had = builds, freed = frees;
    npu_sr_unused();
    wait_let_go();
    assert(frees == freed + 1);
    wait_ready(960, 540);
    assert(builds == ++had);

    stuck = 1;
    freed = frees;
    assert(npu_sr_execute() == 0);
    npu_sr_unused();
    usleep(20000);
    assert(npu_sr_in_use() && frees == freed);
    stuck = 0;
    wait_let_go();
    assert(frees == freed + 1);

    /* A graph is only built once there is room, and not at all when the filter is gone by then. */
    room = 0;
    for (int i = 0; i < 40; i++) assert(!ready(960, 540));
    usleep(5 * ROOM_POLL_MS * 1000);
    assert(npu_sr_in_use() && builds == had);
    npu_sr_unused();
    assert(!npu_sr_in_use());
    room = 1;
    usleep(5 * ROOM_POLL_MS * 1000);
    assert(builds == had);
    room = 0;
    for (int i = 0; i < 40; i++) assert(!ready(960, 540));
    room = 1;
    wait_ready(960, 540);
    assert(builds == had + 1 && npu_sr_execute() == 1);
}

/* The filter is picked again before the worker has taken a run that then fails. */
static void picked_before_the_run_began(void) {
    pthread_mutex_lock(&g_mu);
    g_run_pick = g_pick++;
    g_run_setup = g_setup++;
    broken = 1;
    run_graph();
    broken = 0;
    assert(!g_failed_w && !g_failed_h);
    pthread_mutex_unlock(&g_mu);
}

/* The files are withdrawn and given again: no graph from before that is used, not even one still being built. */
static void files_withdrawn(void) {
    int had = builds, freed = frees;
    assert(ready(960, 540));
    npu_sr_set_dir(NULL);
    assert(npu_sr_execute() == 0);
    wait_let_go();
    assert(frees == freed + 1);
    npu_sr_set_dir("/data");
    wait_ready(960, 540);
    assert(builds == ++had);

    build_stuck = 1;
    freed = frees;
    const int entered = build_entered;
    while (build_entered == entered) assert(!ready(640, 360));
    npu_sr_set_dir(NULL);
    npu_sr_set_dir("/data");
    build_stuck = 0;
    wait_ready(640, 360);
    assert(builds == had + 2 && frees == freed + 2);

    /* The same files given again, as any change to the screen effects does, start no build over. */
    build_stuck = 1;
    const int begun = build_entered;
    while (build_entered == begun) assert(!ready(960, 540));
    npu_sr_set_dir("/data");
    build_stuck = 0;
    wait_ready(960, 540);
    assert(builds == had + 3);

    /* Nor is the picture of a run that was under way when they were withdrawn. */
    withdrawn_in_run = 1;
    assert(npu_sr_execute() == 0 && g_run_ok);
    withdrawn_in_run = 0;
    wait_let_go();
    npu_sr_set_dir("/data");
    wait_ready(960, 540);
    assert(npu_sr_execute() == 1);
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

    /* Nor while one of the two threads cannot be started: nothing would end a build that gets stuck. */
    for (int started = 0; started < 2; started++) {
        refuse_thread = started + 1;
        while (refuse_thread) assert(!ready(960, 540));
        assert(threads == started && builds == 0 && !npu_sr_in_use());
    }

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
        runs_until_forgiven();
        stuck = 1;
        assert(npu_sr_execute() == 0);
        stuck = 0;
        wait_ready(960, 540);
        assert(g_late_runs == 1 && g_runs_in_time == 0);
    }
    runs_until_forgiven();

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
    for (int i = 0; i < 40; i++) assert(!ready(1280, 720));
    assert(!npu_sr_in_use() && builds == 1);
    /* Setting the same filter up again, as any change to the screen effects does, is not picking it. */
    npu_sr_set_dir("/data");
    for (int i = 0; i < 40; i++) assert(!ready(960, 540));
    assert(!npu_sr_in_use());
    npu_sr_picked();
    wait_ready(960, 540);
    assert(npu_sr_in_use() && npu_sr_execute() == 1);

    /* Nothing runs before frame generation has made room, which it does because the filter is in use. */
    room = 0;
    for (int i = 0; i < 500; i++) assert(!ready(960, 540) && npu_sr_in_use());
    room = 1;
    assert(ready(960, 540));

    /* A run from before the filter was picked again does not count against it, however it ends. */
    stuck = broken = 1;
    pthread_t picker;
    assert(pthread_create(&picker, NULL, pick_during_a_run, NULL) == 0);
    assert(npu_sr_execute() == 0 && pthread_join(picker, NULL) == 0);
    assert(g_run_late && !g_late_runs);
    stuck = 0;
    for (int i = 0; i < 5000 && !ready(960, 540); i++) usleep(1000);
    broken = 0;
    assert(ready(960, 540) && npu_sr_execute() == 1);

    picked_before_the_run_began();

    wait_ready(960, 540);
    another_filter();
    files_withdrawn();

    /* Another size takes the graph's place, and a failed run ends its use. */
    const int had = builds, freed = frees;
    wait_ready(1280, 720);
    assert(builds == had + 1 && frees == freed + 1);
    broken = 1;
    assert(npu_sr_execute() == 0);
    for (int i = 0; i < 40; i++) assert(!ready(1280, 720));
    assert(!npu_sr_in_use() && builds == had + 1);
    broken = 0;

    /* Nor does a build from before it. */
    build_stuck = build_fails = 1;
    const int entered = build_entered;
    while (build_entered == entered) assert(!ready(640, 360));
    npu_sr_set_dir("/data");
    build_stuck = build_fails = 0;
    wait_ready(640, 360);
    assert(builds == had + 3);

    /* Nor does one that the end of the DSP session made fail: the size is tried again. */
    build_stuck = build_fails = 1;
    const int before_end = build_entered, had_then = builds;
    while (build_entered == before_end) assert(!ready(960, 540));
    dsp_session++;
    build_stuck = build_fails = 0;
    wait_ready(960, 540);
    assert(builds == had_then + 2);

    /* A graph of a session that has ended goes at once and is built again. Two threads do it all. */
    const int frees_before_end = frees;
    dsp_session++;
    wait_ready(960, 540);
    assert(builds == had_then + 3 && frees == frees_before_end + 1);
    wait_ready(640, 360);
    for (int i = 0; i < 20; i++) {
        wait_ready(640, 360);
        npu_sr_execute();
    }
    assert(threads == 3); /* one of them is this test's own */

    /* Neither looks at anything on a timer while the graph waits for frames, nor once it is gone. */
    for (int gone = 0; gone < 2; gone++) {
        if (gone) npu_sr_unused();
        usleep(50000);
        const int waits_before = timed_waits;
        usleep(300000);
        assert(timed_waits == waits_before && npu_sr_in_use() == !gone);
    }

    /* A kill that is put off is not made up for once the NPU has answered: the graph stays in use. */
    npu_sr_picked();
    wait_ready(640, 360);
    const int frees_before_answer = frees;
    kill_answer = 0;
    stuck = 1;
    assert(npu_sr_execute() == 0);
    for (int i = 0; i < 800 && !kills_put_off; i++) usleep(10000);
    assert(kills_put_off);
    stuck = 0;
    wait_ready(640, 360);
    assert(npu_sr_execute() == 1 && !kill_calls && frees == frees_before_answer);

    /* A request that stays blocked past the recovery deadline kills the shared DSP session. The worker frees the graph
     * only after graphExecute returns, and picking the filter again builds and runs a graph in the new session. */
    const int frees_before_stuck = frees;
    kill_answer = 1;
    stuck = 1;
    assert(npu_sr_execute() == 0);
    npu_sr_set_dir(NULL);
    for (int i = 0; i < 800 && !kill_calls; i++) usleep(10000);
    assert(kill_calls == 1);
    for (int i = 0; i < 5000 && npu_sr_in_use(); i++) usleep(1000);
    assert(!npu_sr_in_use() && frees >= frees_before_stuck + 1);
    npu_sr_set_dir("/data");
    npu_sr_picked();
    wait_ready(640, 360);
    assert(npu_sr_execute() == 1);

    /* A refused recovery must not free the graph or release its VTCM while graphExecute still owns it. */
    const int frees_before_refusal = frees;
    kill_answer = -1;
    stuck = 1;
    assert(npu_sr_execute() == 0);
    for (int i = 0; i < 800 && recovery() != -1; i++) usleep(10000);
    assert(recovery() == -1 && npu_sr_in_use() && frees == frees_before_refusal);
    npu_sr_set_dir(NULL);
    stuck = 0;
    wait_let_go();
    assert(frees == frees_before_refusal + 1);
    npu_sr_set_dir("/data");
    npu_sr_picked();
    wait_ready(640, 360);
    assert(npu_sr_execute() == 1);

    /* A graph initialization stuck in QNN setup also gets a DSP recovery attempt; after the user leaves,
     * a successful kill lets initialization return and the abandoned graph is discarded before LSFG resumes. */
    kill_calls = 0;
    kill_answer = 1;
    build_fails = 0;
    npu_sr_set_dir(NULL);
    wait_let_go();
    const int frees_before_build_stuck = frees;
    npu_sr_set_dir("/data");
    npu_sr_picked();
    build_stuck = 1;
    const int entered_stuck_build = build_entered;
    while (build_entered == entered_stuck_build) assert(!ready(640, 360));
    const int waits_before_kill = timed_waits;
    pthread_mutex_lock(&g_mu);
    const struct timespec build_started = g_build_started;
    pthread_mutex_unlock(&g_mu);
    const double stuck_since = (double)build_started.tv_sec * 1e3 + (double)build_started.tv_nsec / 1e6;
    npu_sr_set_dir(NULL);
    for (int i = 0; i < 800 && !kill_calls; i++) usleep(10000);
    assert(kill_calls == 1 && now_ms() - stuck_since > BUILD_RECOVERY_MS - 200);
    assert(timed_waits - waits_before_kill < 4); /* the watchdog sleeps until its deadline */
    wait_let_go();
    assert(frees == frees_before_build_stuck + 1 && !npu_sr_in_use());

    /* The graph of an ended session is not used where nothing counts the sessions either, and no size is tried
     * until the filter is picked. */
    kill_answer = 2;
    npu_sr_set_dir("/data");
    npu_sr_picked();
    build_stuck = 1;
    const int entered_uncounted = build_entered;
    while (build_entered == entered_uncounted) assert(!ready(640, 360));
    /* A same-directory setup notification must not hide the ended-build marker on completion. */
    npu_sr_set_dir("/data");
    for (int i = 0; i < 800 && kill_calls < 2; i++) usleep(10000);
    assert(kill_calls == 2);
    wait_let_go();
    assert(frees == frees_before_build_stuck + 2);
    not_tried_again(entered_uncounted + 1);
    npu_sr_set_dir("/data");
    not_tried_again(entered_uncounted + 1);
    npu_sr_picked();
    wait_ready(640, 360);
    assert(npu_sr_execute() == 1);

    /* A worker that frame generation keeps waiting asks less and less often. */
    npu_sr_set_dir(NULL);
    wait_let_go();
    npu_sr_set_dir("/data");
    room = 0;
    while (!npu_sr_in_use()) assert(!ready(640, 360));
    const int waits_before_room = timed_waits;
    usleep(1000000);
    assert(timed_waits - waits_before_room < 15);
    room = 1;
    wait_ready(640, 360);
    puts("PASS");
    return 0;
}
