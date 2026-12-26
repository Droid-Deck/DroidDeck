#define _GNU_SOURCE
#include "npu_sr.h"

#include "fsr4_qnn.h"
#include "npu_sr_graph.h"
#include "vk_loader.h"
#include "vk_present.h"

#include <android/hardware_buffer.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

/* LSFG owns the process-wide FastRPC session generation and serializes DSP kills against opens. These symbols are
 * optional in standalone builds which do not link the in-process LSFG engine. */
extern unsigned lsfg_npu_local_dsp_generation(void) __attribute__((weak));
extern int lsfg_npu_local_dsp_kill_pending(void) __attribute__((weak));
extern int lsfg_npu_local_dsp_can_open(void) __attribute__((weak));
extern void lsfg_npu_local_dsp_cleanup_begin(void) __attribute__((weak));
extern void lsfg_npu_local_dsp_cleanup_end(void) __attribute__((weak));
extern int lsfg_npu_local_kill_stuck_session(unsigned expected_generation) __attribute__((weak));

#define PAGE_ALIGN(n) (((uint64_t)(n) + 4095u) & ~(uint64_t)4095u)
#define MIN_SIDE 64
#define MAX_SIDE 2048
#define MAX_PIXELS (1920 * 1200)
/* A graph takes up to a few seconds to prepare the first time, so passing sizes (a splash screen) get none. */
#define SETTLE_FRAMES 15
#define IDLE_FREE_S 60
/* LSFG's threads have no way to wake this file's worker: normally a wait or two, and rare ones if LSFG is stuck. */
#define ROOM_POLL_MS 10
#define ROOM_POLL_MAX_MS 320
/* Half of what every supported Hexagon has. Frame generation on the NPU keeps its share from open to close, and a run
 * waits without a limit for the VTCM its graph was made for. */
#define VTCM_MB 4
#define RUN_LIMIT_MS 50
#ifndef RUN_RECOVERY_MS
#define RUN_RECOVERY_MS 5000 /* Match LSFG's stuck-call watchdog; do not kill a merely slow inference. */
#endif
#ifndef BUILD_RECOVERY_MS
#define BUILD_RECOVERY_MS 30000 /* a healthy one can take several seconds */
#endif
#define RECOVERY_RETRY_MS 1000 /* after one that was put off */
#define LATE_RUNS_MAX 3
#define LATE_FORGIVEN_RUNS 3600 /* a minute of runs in time: a hiccup now and then is no broken NPU */
#define STATS_FRAMES 3600

/* Guarded by g_mu. */
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cv, g_run_cv, g_watch_cv; /* set up with the worker; g_cv is only the worker's */
static char g_dir[512];
static int g_worker;
static int g_want_w, g_want_h; /* asked for, not taken by the worker yet */
static int g_building;
static int g_failed_w, g_failed_h;
/* A build had to be ended: none of any size is tried until the user explicitly picks this filter again. */
static int g_build_ended;
/* What was started before the filter was picked again, or its files set, does not count against it. */
static unsigned g_pick, g_setup;
static unsigned g_run_pick, g_run_setup; /* the ones g_run was asked for under */
static wl_fsr4_qnn *g_graph;
static int g_w, g_h;
static unsigned g_generation; /* of g_graph */
static unsigned g_graph_dsp_generation; /* the LSFG FastRPC session generation at which QNN built this graph */
/* A graph keeps the QNN libraries it was built with loaded, so it goes when the files it came from are withdrawn. */
static unsigned g_files, g_graph_files;
static int g_unused;          /* another filter is chosen: the graph goes at once */
static struct timespec g_used;
static enum { RUN_NONE, RUN_ASKED, RUN_ACTIVE } g_run; /* the worker's, with g_graph, until it is RUN_NONE again */
static int g_run_ok, g_run_late, g_late_runs, g_runs_in_time;
static double g_run_ms;
static unsigned g_run_id, g_run_dsp_generation;
static struct timespec g_run_started; /* when it became RUN_ACTIVE */
static int g_run_returned;            /* the NPU has answered, and the worker is not done with it */
static int g_run_recovery; /* 0: none, 1: kill being attempted, 2: DSP session invalidated, -1: recovery refused */
static unsigned g_build_id;
static struct timespec g_build_started;
static int g_build_returned;
static int g_build_recovery; /* 0: none, 1: kill being attempted, 2: session invalidated, -1: refused */

/* The compositor thread's. */
static VkBuffer g_buf;
static VkDeviceMemory g_mem;
static unsigned g_buf_generation;
static int g_seen_w, g_seen_h, g_seen;
static double g_ms_sum, g_ms_max;
static int g_ms_count;

static uint64_t in_size(int w, int h) { return PAGE_ALIGN((uint64_t)w * (uint64_t)h * 4u); }
static uint64_t out_size(int w, int h) { return PAGE_ALIGN((uint64_t)w * (uint64_t)h * 16u); }

static double ms_between(const struct timespec *a, const struct timespec *b) {
    return (double)(b->tv_sec - a->tv_sec) * 1e3 + (double)(b->tv_nsec - a->tv_nsec) / 1e6;
}

static unsigned dsp_generation(void) {
    return lsfg_npu_local_dsp_generation ? lsfg_npu_local_dsp_generation() : 0u;
}

static int dsp_kill_pending(void) {
    return lsfg_npu_local_dsp_kill_pending && lsfg_npu_local_dsp_kill_pending();
}

static int dsp_can_open(void) {
    return !lsfg_npu_local_dsp_can_open || lsfg_npu_local_dsp_can_open();
}

static void free_graph(wl_fsr4_qnn *q) {
    if (!q) return;
    if (lsfg_npu_local_dsp_cleanup_begin) lsfg_npu_local_dsp_cleanup_begin();
    wl_fsr4_qnn_free(q);
    if (lsfg_npu_local_dsp_cleanup_end) lsfg_npu_local_dsp_cleanup_end();
}

/* g_mu held. */
static void wait_ms(pthread_cond_t *cv, int ms) {
    struct timespec until;
    clock_gettime(CLOCK_MONOTONIC, &until);
    until.tv_sec += ms / 1000;
    until.tv_nsec += (ms % 1000) * 1000000L;
    if (until.tv_nsec >= 1000000000L) {
        until.tv_nsec -= 1000000000L;
        until.tv_sec++;
    }
    pthread_cond_timedwait(cv, &g_mu, &until);
}

struct run_watchdog_args {
    unsigned run_id, dsp_generation;
};

static void *run_watchdog(void *arg) {
    struct run_watchdog_args *watch = arg;
    const unsigned id = watch->run_id, generation = watch->dsp_generation;
    free(watch);
    pthread_mutex_lock(&g_mu);
    for (;;) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        if (g_run_id != id || g_run == RUN_NONE || g_run_returned) {
            pthread_mutex_unlock(&g_mu);
            return NULL;
        }
        const double left = RUN_RECOVERY_MS - (g_run == RUN_ACTIVE ? ms_between(&g_run_started, &now) : 0);
        if (left > 0) {
            wait_ms(&g_watch_cv, (int)left + 1);
            continue;
        }
        g_run_recovery = 1;
        pthread_mutex_unlock(&g_mu);
        const int rc = lsfg_npu_local_kill_stuck_session
                           ? lsfg_npu_local_kill_stuck_session(generation)
                           : wl_fsr4_qnn_kill_stuck_dsp_session();
        pthread_mutex_lock(&g_mu);
        g_run_recovery = rc > 0 ? 2 : rc < 0 ? -1 : 0;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        if (rc > 0) {
            droiddeck_log("effects", "NPU upscaler: ended a stuck DSP session; waiting for QNN to return before releasing its graph");
            return NULL;
        }
        if (rc < 0) {
            droiddeck_log("error", "NPU upscaler: DSP session recovery was refused; keeping its resources reserved");
            return NULL;
        }
        pthread_mutex_lock(&g_mu);
        if (g_run_id == id && g_run != RUN_NONE && !g_run_returned) wait_ms(&g_watch_cv, RECOVERY_RETRY_MS);
    }
}

static void watch_run(unsigned run_id, unsigned generation) {
    struct run_watchdog_args *args = malloc(sizeof *args);
    if (!args) {
        droiddeck_log("error", "NPU upscaler: cannot start DSP recovery monitor");
        return;
    }
    args->run_id = run_id;
    args->dsp_generation = generation;
    pthread_t thread;
    if (pthread_create(&thread, NULL, run_watchdog, args) != 0) {
        free(args);
        droiddeck_log("error", "NPU upscaler: cannot start DSP recovery monitor");
        return;
    }
    pthread_detach(thread);
}

struct build_watchdog_args { unsigned build_id, dsp_generation; };

static void *build_watchdog(void *arg) {
    struct build_watchdog_args *watch = arg;
    const unsigned id = watch->build_id, generation = watch->dsp_generation;
    free(watch);
    pthread_mutex_lock(&g_mu);
    for (;;) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        if (g_build_id != id || !g_building || g_build_returned) {
            pthread_mutex_unlock(&g_mu);
            return NULL;
        }
        const double left = BUILD_RECOVERY_MS - ms_between(&g_build_started, &now);
        if (left > 0) {
            wait_ms(&g_watch_cv, (int)left + 1);
            continue;
        }
        g_build_recovery = 1;
        pthread_mutex_unlock(&g_mu);
        const int rc = lsfg_npu_local_kill_stuck_session
                           ? lsfg_npu_local_kill_stuck_session(generation)
                           : wl_fsr4_qnn_kill_stuck_dsp_session();
        pthread_mutex_lock(&g_mu);
        if (g_build_id == id)
            g_build_recovery = rc > 0 ? 2 : rc < 0 ? -1 : 0;
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        if (rc > 0) {
            droiddeck_log("effects", "NPU upscaler: ended a stuck DSP session during graph initialization");
            return NULL;
        }
        if (rc < 0) {
            droiddeck_log("error", "NPU upscaler: graph initialization is stuck and DSP recovery was refused; keeping its resources reserved");
            return NULL;
        }
        pthread_mutex_lock(&g_mu);
        if (g_build_id == id && !g_build_returned) wait_ms(&g_watch_cv, RECOVERY_RETRY_MS);
    }
}

static void watch_build(unsigned id, unsigned generation) {
    struct build_watchdog_args *args = malloc(sizeof *args);
    if (!args) {
        droiddeck_log("error", "NPU upscaler: cannot start graph initialization recovery monitor");
        return;
    }
    args->build_id = id;
    args->dsp_generation = generation;
    pthread_t thread;
    if (pthread_create(&thread, NULL, build_watchdog, args) != 0) {
        free(args);
        droiddeck_log("error", "NPU upscaler: cannot start graph initialization recovery monitor");
        return;
    }
    pthread_detach(thread);
}

static wl_fsr4_qnn *build(const char *dir, int w, int h) {
    size_t bytes = 0;
    uint8_t *pack = npu_sr_graph_build((uint32_t)w, (uint32_t)h, &bytes);
    if (!pack) return NULL;
    char cache[64];
    snprintf(cache, sizeof(cache), "quicksrnet_s_x2_%dx%d_v%d.bin", w, h, VTCM_MB);
    const uint64_t in[2] = {0, 0}, out[2] = {in_size(w, h), in_size(w, h)};
    wl_fsr4_qnn *q = wl_fsr4_qnn_init_built_layout(dir, pack, bytes, VTCM_MB, cache, "quicksrnet_s_x2", "low",
                                                   (size_t)(in_size(w, h) + out_size(w, h)), in, out);
    free(pack);
    return q;
}

/* g_mu held, but not while the NPU works: it may never answer. */
static void run_graph(void) {
    /* A process-wide DSP kill can begin after the compositor queued this run but before the worker starts it. Never
     * start QNN on a graph whose session was killed, and never free QNN contexts during the kill control call. */
    while (dsp_kill_pending()) wait_ms(&g_cv, ROOM_POLL_MS);
    if (g_graph && g_graph_dsp_generation != dsp_generation()) {
        wl_fsr4_qnn *stale = g_graph;
        g_graph = NULL;
        g_generation++;
        g_building = 1;
        pthread_mutex_unlock(&g_mu);
        free_graph(stale);
        pthread_mutex_lock(&g_mu);
        g_building = 0;
        g_failed_w = g_failed_h = 0;
        g_run_ok = g_run_late = g_run_recovery = 0;
        g_run = RUN_NONE;
        pthread_cond_broadcast(&g_watch_cv);
        pthread_cond_broadcast(&g_cv);
        pthread_cond_signal(&g_run_cv);
        droiddeck_log("effects", "NPU upscaler: discarded the queued graph from an ended DSP session");
        return;
    }
    wl_fsr4_qnn *q = g_graph;
    const int w = g_w, h = g_h;
    const unsigned id = g_run_id, graph_generation = g_graph_dsp_generation;
    double ms = 0;
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    g_run_started = t0;
    g_run_returned = 0;
    g_run = RUN_ACTIVE;
    pthread_mutex_unlock(&g_mu);
    const int ok = wl_fsr4_qnn_exec_offsets_zc(q, 0, 0, (uint32_t)(w * h * 4), in_size(w, h), (uint32_t)(w * h * 16), 1,
                                               &ms);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    const unsigned after_generation = dsp_generation();
    pthread_mutex_lock(&g_mu);
    g_run_returned = 1;
    pthread_cond_broadcast(&g_watch_cv);
    /* If the execute returns while the kill request is in flight, do not tear down QNN or publish its result before the
     * session decision completes. On a refused kill the call remains authoritative and retains its graph. */
    while (g_run_id == id && g_run_recovery == 1) pthread_cond_wait(&g_cv, &g_mu);
    /* Another LSFG watchdog may be killing the same process-wide DSP session. Wait for its control call to finish before
     * freeing QNN contexts, even when that call eventually reports a refusal. */
    while (g_run_id == id && dsp_kill_pending()) wait_ms(&g_cv, ROOM_POLL_MS);
    const unsigned settled_generation = dsp_generation();
    const int invalidated = g_run_id == id &&
                            (g_run_recovery == 2 || after_generation != graph_generation ||
                             settled_generation != graph_generation);
    if (invalidated) {
        if (g_graph == q) g_graph = NULL;
        g_generation++;
        g_building = 1;
        g_run_ok = 0;
        g_run_ms = ms;
        g_used = t1;
        pthread_mutex_unlock(&g_mu);
        free_graph(q);
        pthread_mutex_lock(&g_mu);
        g_building = 0;
        g_failed_w = g_failed_h = 0;
        droiddeck_log("effects", "NPU upscaler: discarded the graph from an ended DSP session");
    } else {
        g_run_ok = ok;
        g_run_ms = ms;
        g_used = t1;
        if (!ok) {
            if (g_run_setup == g_setup) {
                g_failed_w = w;
                g_failed_h = h;
            }
            droiddeck_log("error", "NPU upscaler: a run failed; FSR instead");
        } else if (g_run_late) {
            droiddeck_log("effects", "NPU upscaler: the NPU answered after %.0f ms", ms_between(&t0, &t1));
        }
    }
    g_run_late = 0;
    g_run_recovery = 0;
    g_run = RUN_NONE;
    pthread_cond_broadcast(&g_cv);
    pthread_cond_signal(&g_run_cv);
}

static void *worker(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "dd-npu-upscale");
    int room_wait = ROOM_POLL_MS;
    pthread_mutex_lock(&g_mu);
    for (;;) {
        if (g_run == RUN_ASKED) {
            run_graph();
            continue;
        }
        if (!g_want_w) {
            room_wait = ROOM_POLL_MS;
            struct timespec now, until = g_used;
            clock_gettime(CLOCK_MONOTONIC, &now);
            until.tv_sec += IDLE_FREE_S;
            if (!g_graph) {
                pthread_cond_wait(&g_cv, &g_mu);
            } else if (!g_unused && g_graph_files == g_files && g_graph_dsp_generation == dsp_generation() &&
                       now.tv_sec < until.tv_sec) {
                pthread_cond_timedwait(&g_cv, &g_mu, &until);
            } else {
                wl_fsr4_qnn *idle = g_graph;
                g_graph = NULL;
                g_building = 1;
                pthread_mutex_unlock(&g_mu);
                free_graph(idle);
                pthread_mutex_lock(&g_mu);
                g_building = 0;
                droiddeck_log("effects", "NPU upscaler: no longer used, its graph is unloaded");
            }
            continue;
        }
        /* Read before the check below, so that a kill after it is noticed. */
        const unsigned build_generation = dsp_generation();
        /* After a session kill, LSFG retires each stale handle on its serving thread before any new DSP graph opens. */
        if (!dsp_can_open()) {
            wait_ms(&g_cv, room_wait);
            room_wait = room_wait * 2 < ROOM_POLL_MAX_MS ? room_wait * 2 : ROOM_POLL_MAX_MS;
            continue;
        }
        /* Frame generation makes room at its next frame, because the filter is in use by now. */
        if (!lsfg_npu_leaves_room()) {
            wait_ms(&g_cv, room_wait);
            room_wait = room_wait * 2 < ROOM_POLL_MAX_MS ? room_wait * 2 : ROOM_POLL_MAX_MS;
            continue;
        }
        char dir[sizeof(g_dir)];
        const int w = g_want_w, h = g_want_h;
        const unsigned setup = g_setup, files = g_files, pick = g_pick;
        wl_fsr4_qnn *old = g_graph;
        snprintf(dir, sizeof(dir), "%s", g_dir);
        g_want_w = g_want_h = 0;
        room_wait = ROOM_POLL_MS;
        g_graph = NULL;
        g_building = 1;
        pthread_mutex_unlock(&g_mu);
        free_graph(old);
        struct timespec t0, t1;
        clock_gettime(CLOCK_MONOTONIC, &t0);
        pthread_mutex_lock(&g_mu);
        const unsigned build_id = ++g_build_id;
        g_build_started = t0;
        g_build_returned = 0;
        g_build_recovery = 0;
        pthread_mutex_unlock(&g_mu);
        watch_build(build_id, build_generation);
        wl_fsr4_qnn *q = build(dir, w, h);
        clock_gettime(CLOCK_MONOTONIC, &t1);
        pthread_mutex_lock(&g_mu);
        g_build_returned = 1;
        pthread_cond_broadcast(&g_watch_cv);
        while (g_build_id == build_id && g_build_recovery == 1) pthread_cond_wait(&g_cv, &g_mu);
        while (g_build_id == build_id && dsp_kill_pending()) wait_ms(&g_cv, ROOM_POLL_MS);
        const int ended = g_build_recovery == 2;
        pthread_mutex_unlock(&g_mu);
        const unsigned completed_generation = dsp_generation();
        const int session_changed = ended || completed_generation != build_generation;
        if (session_changed) {
            free_graph(q);
            q = NULL;
        }
        if (q) {
            droiddeck_log("effects", "NPU upscaler: %dx%d to %dx%d ready after %.0f ms", w, h, w * 2, h * 2,
                          ms_between(&t0, &t1));
        } else if (session_changed) {
            droiddeck_log("effects", "NPU upscaler: the DSP session ended during the build of %dx%d", w, h);
        } else {
            droiddeck_log("error", "NPU upscaler: no graph for %dx%d (%s); FSR instead", w, h, wl_fsr4_qnn_last_error());
        }
        pthread_mutex_lock(&g_mu);
        g_building = 0;
        g_graph = q;
        g_graph_files = files;
        g_graph_dsp_generation = q ? completed_generation : 0;
        g_used = t1;
        if (q) {
            g_w = w;
            g_h = h;
            g_generation++;
        } else if (ended && files == g_files && pick == g_pick) {
            /* Keep an ended build out until an explicit filter pick, independent of setup notifications. */
            g_build_ended = 1;
        } else if (!session_changed && setup == g_setup) {
            g_failed_w = w;
            g_failed_h = h;
        }
    }
    return NULL;
}

void npu_sr_set_dir(const char *dir) {
    char to[sizeof(g_dir)];
    snprintf(to, sizeof(to), "%s", dir ? dir : "");
    pthread_mutex_lock(&g_mu);
    if (strcmp(to, g_dir)) {
        memcpy(g_dir, to, sizeof(g_dir));
        g_files++;
        if (g_worker) pthread_cond_signal(&g_cv);
    }
    g_failed_w = g_failed_h = 0;
    g_setup++;
    /* Do not clear g_build_ended here; only an explicit filter pick retries an ended build. */
    pthread_mutex_unlock(&g_mu);
}

void npu_sr_picked(void) {
    pthread_mutex_lock(&g_mu);
    g_failed_w = g_failed_h = 0;
    g_build_ended = 0;
    g_late_runs = 0;
    g_setup++;
    g_pick++;
    pthread_mutex_unlock(&g_mu);
}

void npu_sr_unused(void) {
    pthread_mutex_lock(&g_mu);
    g_want_w = g_want_h = 0;
    if (!g_unused) {
        g_unused = 1;
        if (g_worker) pthread_cond_signal(&g_cv);
    }
    pthread_mutex_unlock(&g_mu);
}

/* g_mu held. Whatever the size: only picking the filter again gives a slow NPU another chance. */
static int too_late(void) { return g_late_runs >= LATE_RUNS_MAX; }

int npu_sr_in_use(void) {
    pthread_mutex_lock(&g_mu);
    const int used = g_want_w || g_building || g_run != RUN_NONE ||
                     (g_graph && !too_late() && !(g_w == g_failed_w && g_h == g_failed_h));
    pthread_mutex_unlock(&g_mu);
    return used;
}

void npu_sr_release(VkDevice dev) {
    if (!g_buf && !g_mem) return;
    vkp_queue_settle();
    if (vkp_completion_unknown()) return;
    if (g_buf) g_vk.DestroyBuffer(dev, g_buf, NULL);
    if (g_mem) g_vk.FreeMemory(dev, g_mem, NULL);
    g_buf = VK_NULL_HANDLE;
    g_mem = VK_NULL_HANDLE;
    g_buf_generation = 0;
}

/* An imported buffer has one memory type at best, and which one is up to the driver. */
static int import_memory(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp, const void *import, VkDeviceSize size,
                         uint32_t types) {
    VkMemoryRequirements req;
    g_vk.GetBufferMemoryRequirements(dev, g_buf, &req);
    types &= req.memoryTypeBits;
    for (uint32_t i = 0; i < mp->memoryTypeCount; i++) {
        if (!(types & (1u << i))) continue;
        const VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = import,
                                          .allocationSize = size, .memoryTypeIndex = i};
        if (g_vk.AllocateMemory(dev, &mai, NULL, &g_mem) != VK_SUCCESS) {
            g_mem = VK_NULL_HANDLE;
            continue;
        }
        return g_vk.BindBufferMemory(dev, g_buf, g_mem, 0) == VK_SUCCESS ? 0 : -1;
    }
    return -1;
}

static int create_buffer(VkDevice dev, VkDeviceSize size, VkExternalMemoryHandleTypeFlags handle) {
    const VkExternalMemoryBufferCreateInfo ext = {.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
                                                  .handleTypes = handle};
    const VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .pNext = &ext, .size = size,
                                    .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                                    .sharingMode = VK_SHARING_MODE_EXCLUSIVE};
    if (g_vk.CreateBuffer(dev, &bci, NULL, &g_buf) == VK_SUCCESS) return 0;
    g_buf = VK_NULL_HANDLE;
    return -1;
}

static int import_ahb(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp, AHardwareBuffer *ahb, VkDeviceSize size) {
    if (!ahb || !vkp_ahb_memory()) return -1;
    VkAndroidHardwareBufferPropertiesANDROID props = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID};
    if (g_vk.GetAndroidHardwareBufferPropertiesANDROID(dev, ahb, &props) != VK_SUCCESS || props.allocationSize < size ||
        create_buffer(dev, size, VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID) != 0)
        return -1;
    const VkImportAndroidHardwareBufferInfoANDROID import = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .buffer = ahb};
    return import_memory(dev, mp, &import, props.allocationSize, props.memoryTypeBits);
}

static int import_dmabuf(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp, int fd, VkDeviceSize size) {
    if (fd < 0 || !g_vk.GetMemoryFdPropertiesKHR) return -1;
    VkMemoryFdPropertiesKHR props = {.sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR};
    if (g_vk.GetMemoryFdPropertiesKHR(dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &props) != VK_SUCCESS ||
        create_buffer(dev, size, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT) != 0)
        return -1;
    const VkImportMemoryFdInfoKHR import = {.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
                                            .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, .fd = dup(fd)};
    if (import.fd < 0) return -1;
    if (import_memory(dev, mp, &import, size, props.memoryTypeBits) == 0) return 0;
    if (!g_mem) close(import.fd); /* a successful import owns it */
    return -1;
}

/* g_mu held. */
static int import_graph(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp) {
    if (g_buf_generation == g_generation) return 0;
    npu_sr_release(dev);
    if (g_buf || vkp_completion_unknown()) return -1;
    const VkDeviceSize size = in_size(g_w, g_h) + out_size(g_w, g_h);
    if (import_ahb(dev, mp, wl_fsr4_qnn_ahb(g_graph), size) != 0) {
        npu_sr_release(dev);
        if (import_dmabuf(dev, mp, wl_fsr4_qnn_dmabuf_fd(g_graph), size) != 0) {
            npu_sr_release(dev);
            g_failed_w = g_w;
            g_failed_h = g_h;
            droiddeck_log("error", "NPU upscaler: %s cannot import the NPU's memory; FSR instead", vkp_gpu_name());
            return -1;
        }
    }
    g_buf_generation = g_generation;
    return 0;
}

/* g_mu held. */
static void ask(int w, int h) {
    if (w != g_seen_w || h != g_seen_h) {
        g_seen_w = w;
        g_seen_h = h;
        g_seen = 0;
    }
    if (++g_seen < SETTLE_FRAMES) return;
    g_seen = 0;
    if (!g_worker) {
        pthread_condattr_t monotonic;
        pthread_condattr_init(&monotonic);
        pthread_condattr_setclock(&monotonic, CLOCK_MONOTONIC);
        pthread_cond_init(&g_cv, &monotonic);
        pthread_cond_init(&g_run_cv, &monotonic);
        pthread_cond_init(&g_watch_cv, &monotonic);
        pthread_condattr_destroy(&monotonic);
        pthread_t t;
        if (pthread_create(&t, NULL, worker, NULL) != 0) return;
        pthread_detach(t);
        g_worker = 1;
    }
    droiddeck_log("effects", "NPU upscaler: preparing %dx%d; FSR until then", w, h);
    g_want_w = w;
    g_want_h = h;
    pthread_cond_signal(&g_cv);
}

int npu_sr_ready(VkDevice dev, const VkPhysicalDeviceMemoryProperties *mp, int w, int h, struct npu_sr_frame *frame) {
    if (w < MIN_SIDE || h < MIN_SIDE || w > MAX_SIDE || h > MAX_SIDE || w * h > MAX_PIXELS ||
        dsp_kill_pending()) return 0;
    const unsigned current_generation = dsp_generation();
    int ready = 0;
    pthread_mutex_lock(&g_mu);
    g_unused = 0;
    if (g_dir[0] && !g_building && !g_want_w && g_run == RUN_NONE && !too_late() && !g_build_ended &&
        !(w == g_failed_w && h == g_failed_h)) {
        if (!g_graph || g_graph_files != g_files || w != g_w || h != g_h ||
            g_graph_dsp_generation != current_generation) {
            if (g_graph && g_graph_dsp_generation != current_generation) pthread_cond_signal(&g_cv);
            ask(w, h);
        } else if (lsfg_npu_leaves_room() && import_graph(dev, mp) == 0) {
            g_seen = 0;
            clock_gettime(CLOCK_MONOTONIC, &g_used);
            *frame = (struct npu_sr_frame){.buf = g_buf, .in = 0, .in_bytes = (VkDeviceSize)w * (VkDeviceSize)h * 4u,
                                           .out = in_size(w, h), .out_bytes = (VkDeviceSize)w * (VkDeviceSize)h * 16u};
            ready = 1;
        }
    }
    pthread_mutex_unlock(&g_mu);
    return ready;
}

int npu_sr_execute(void) {
    double ms = 0;
    int ok = 0;
    pthread_mutex_lock(&g_mu);
    if (!dsp_kill_pending() && g_graph && g_graph_files == g_files && g_run == RUN_NONE &&
        g_graph_dsp_generation == dsp_generation()) {
        struct timespec until;
        clock_gettime(CLOCK_MONOTONIC, &until);
        until.tv_nsec += RUN_LIMIT_MS * 1000000L;
        if (until.tv_nsec >= 1000000000L) {
            until.tv_nsec -= 1000000000L;
            until.tv_sec++;
        }
        g_run_pick = g_pick;
        g_run_setup = g_setup;
        g_run_dsp_generation = g_graph_dsp_generation;
        g_run_id++;
        if (!g_run_id) g_run_id++;
        g_run_recovery = 0;
        g_run_returned = 0;
        g_run = RUN_ASKED;
        pthread_cond_signal(&g_cv);
        while (g_run != RUN_NONE && pthread_cond_timedwait(&g_run_cv, &g_mu, &until) == 0) {}
        if (g_run == RUN_NONE) {
            ok = g_run_ok && g_graph_files == g_files;
            ms = g_run_ms;
            if (++g_runs_in_time == LATE_FORGIVEN_RUNS) g_late_runs = 0;
        } else {
            g_run_late = 1;
            watch_run(g_run_id, g_run_dsp_generation);
            if (g_run_pick == g_pick) {
                g_runs_in_time = 0;
                g_late_runs++;
            }
            droiddeck_log("error", "NPU upscaler: no answer from the NPU in %d ms; FSR %s", RUN_LIMIT_MS,
                          too_late() ? "instead" : "until it answers");
        }
    }
    const int w = g_w, h = g_h;
    pthread_mutex_unlock(&g_mu);
    if (!ok) return 0;
    g_ms_sum += ms;
    if (ms > g_ms_max) g_ms_max = ms;
    if (++g_ms_count == STATS_FRAMES) {
        droiddeck_log("effects", "NPU upscaler: %dx%d to %dx%d takes %.2f ms (longest %.2f ms)", w, h, w * 2, h * 2,
                      g_ms_sum / STATS_FRAMES, g_ms_max);
        g_ms_sum = g_ms_max = 0;
        g_ms_count = 0;
    }
    return 1;
}
