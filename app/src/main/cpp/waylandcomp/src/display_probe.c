#include "display_probe.h"

#include "framegen_bridge.h"

#include <linux/sync_file.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

void droiddeck_log(const char *tag, const char *fmt, ...) __attribute__((format(printf, 2, 3)));

#define PENDING_MAX 256
#define SAMPLES_MAX 4096
#define PENDING_TIMEOUT_NS 500000000LL
#define OFF_TARGET_NS 4000000LL

struct pending {
    struct dprobe_meta meta;
    int fd;
    int64_t added_ns;
};

struct sample {
    struct dprobe_meta meta;
    int64_t shown_ns;
};

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static struct pending g_pending[PENDING_MAX];
static int g_pending_n;
static unsigned g_no_fence, g_lost;

static struct dprobe_meta g_next;
static int g_next_set;
static uint64_t g_seq;

static struct sample g_samples[SAMPLES_MAX];
static int g_samples_n;
static int64_t g_window_start_ns;

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

void dprobe_set_next(int kind, int64_t issue_ns, int64_t content_ns) {
    g_next = (struct dprobe_meta){.seq = ++g_seq, .kind = kind, .issue_ns = issue_ns, .content_ns = content_ns};
    g_next_set = 1;
}

void dprobe_set_planned(int64_t planned_ns) {
    if (g_next_set) g_next.planned_ns = planned_ns;
}

int dprobe_take_next(struct dprobe_meta *out) {
    if (!g_next_set) return 0;
    *out = g_next;
    g_next_set = 0;
    return 1;
}

void dprobe_complete(const struct dprobe_meta *meta, int present_fd) {
    pthread_mutex_lock(&g_lock);
    if (present_fd < 0) {
        g_no_fence++;
    } else if (g_pending_n < PENDING_MAX) {
        g_pending[g_pending_n++] = (struct pending){.meta = *meta, .fd = present_fd, .added_ns = now_ns()};
        present_fd = -1;
    } else {
        g_lost++;
    }
    pthread_mutex_unlock(&g_lock);
    if (present_fd >= 0) close(present_fd);
}

/* 1 signalled (*at: the latest fence's signal time), 0 not yet, -1 unreadable. */
static int fence_signalled(int fd, int64_t *at) {
    struct sync_fence_info fences[4];
    struct sync_file_info info;
    memset(&info, 0, sizeof(info));
    memset(fences, 0, sizeof(fences));
    info.num_fences = 4;
    info.sync_fence_info = (uint64_t)(uintptr_t)fences;
    if (ioctl(fd, SYNC_IOC_FILE_INFO, &info) != 0) return -1;
    if (info.status < 0) return -1;
    if (info.status == 0) return 0;
    uint64_t latest = 0;
    for (uint32_t i = 0; i < info.num_fences && i < 4; i++)
        if (fences[i].timestamp_ns > latest) latest = fences[i].timestamp_ns;
    if (!latest) return -1;
    *at = (int64_t)latest;
    return 1;
}

void dprobe_poll(void) {
    struct pending done[PENDING_MAX];
    int64_t shown[PENDING_MAX];
    int n_done = 0;
    const int64_t now = now_ns();
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < g_pending_n;) {
        int64_t at = 0;
        const int r = fence_signalled(g_pending[i].fd, &at);
        if (r == 0 && now - g_pending[i].added_ns < PENDING_TIMEOUT_NS) { i++; continue; }
        if (r == 1) { done[n_done] = g_pending[i]; shown[n_done++] = at; }
        else g_lost++;
        close(g_pending[i].fd);
        g_pending[i] = g_pending[--g_pending_n];
    }
    pthread_mutex_unlock(&g_lock);
    for (int i = 0; i < n_done; i++) {
        if (g_samples_n < SAMPLES_MAX) g_samples[g_samples_n++] = (struct sample){.meta = done[i].meta, .shown_ns = shown[i]};
        if (done[i].meta.kind == DPROBE_REAL && done[i].meta.planned_ns > 0)
            vkp_framegen_real_shown(done[i].meta.planned_ns, shown[i]);
    }
}

static int by_shown(const void *a, const void *b) {
    const struct sample *x = a, *y = b;
    if (x->shown_ns != y->shown_ns) return x->shown_ns < y->shown_ns ? -1 : 1;
    return x->meta.seq < y->meta.seq ? -1 : x->meta.seq > y->meta.seq;
}

static int by_value(const void *a, const void *b) {
    const int64_t x = *(const int64_t *)a, y = *(const int64_t *)b;
    return x < y ? -1 : x > y;
}

static double pct_ms(int64_t *v, int n, int p) {
    if (n <= 0) return 0.0;
    int i = (n * p + 99) / 100 - 1;
    if (i < 0) i = 0;
    if (i >= n) i = n - 1;
    return (double)v[i] / 1e6;
}

void dprobe_summary(unsigned paced) {
    dprobe_poll();
    const int64_t now = now_ns();
    const double seconds = g_window_start_ns ? (double)(now - g_window_start_ns) / 1e9 : 10.0;
    g_window_start_ns = now;
    pthread_mutex_lock(&g_lock);
    const unsigned no_fence = g_no_fence, lost = g_lost;
    g_no_fence = g_lost = 0;
    pthread_mutex_unlock(&g_lock);
    const int n = g_samples_n;
    g_samples_n = 0;
    if (n == 0 || seconds <= 0.0) {
        if (no_fence) droiddeck_log("probe", "last 10 s: the display gave no present fences (%u frames)", no_fence);
        return;
    }
    qsort(g_samples, (size_t)n, sizeof(g_samples[0]), by_shown);
    /* Two transactions latched for one refresh share its present fence: only the newer was shown. */
    int shown = 0;
    for (int i = 0; i < n; i++) {
        if (shown && g_samples[i].shown_ns - g_samples[shown - 1].shown_ns < 1000000LL) g_samples[shown - 1] = g_samples[i];
        else g_samples[shown++] = g_samples[i];
    }
    static int64_t ages[SAMPLES_MAX], intervals[SAMPLES_MAX], errors[SAMPLES_MAX];
    int n_age = 0, n_int = 0, n_err = 0, real = 0, generated = 0, fallback = 0, planned = 0, off_target = 0;
    for (int i = 0; i < shown; i++) {
        const struct sample *s = &g_samples[i];
        if (s->meta.kind == DPROBE_REAL) {
            real++;
            if (s->meta.issue_ns > 0 && s->shown_ns > s->meta.issue_ns) ages[n_age++] = s->shown_ns - s->meta.issue_ns;
        } else if (s->meta.kind == DPROBE_FALLBACK) {
            fallback++;
        } else {
            generated++;
        }
        if (s->meta.planned_ns > 0) {
            planned++;
            const int64_t d = s->shown_ns - s->meta.planned_ns;
            if (d > OFF_TARGET_NS || d < -OFF_TARGET_NS) off_target++;
        }
        if (i > 0) {
            const struct sample *p = &g_samples[i - 1];
            const int64_t dt = s->shown_ns - p->shown_ns;
            if (dt < 250000000LL) {
                intervals[n_int++] = dt;
                if (s->meta.content_ns > 0 && p->meta.content_ns > 0) {
                    const int64_t e = dt - (s->meta.content_ns - p->meta.content_ns);
                    errors[n_err++] = e < 0 ? -e : e;
                }
            }
        }
    }
    qsort(ages, (size_t)n_age, sizeof(int64_t), by_value);
    qsort(intervals, (size_t)n_int, sizeof(int64_t), by_value);
    qsort(errors, (size_t)n_err, sizeof(int64_t), by_value);
    droiddeck_log("probe", "last %.0f s: shown %.1f/s (%.1f real + %.1f generated + %.1f fallback), real age p50/p95/p99 %.1f/%.1f/%.1f ms, "
                  "interval p50/p95/p99 %.1f/%.1f/%.1f ms, motion error p95/p99 %.1f/%.1f ms, %d of %d off their timed "
                  "refresh, %u timed by the pacer, %d replaced, %u without a present fence, %u lost",
                  seconds, shown / seconds, real / seconds, generated / seconds, fallback / seconds,
                  pct_ms(ages, n_age, 50), pct_ms(ages, n_age, 95), pct_ms(ages, n_age, 99),
                  pct_ms(intervals, n_int, 50), pct_ms(intervals, n_int, 95), pct_ms(intervals, n_int, 99),
                  pct_ms(errors, n_err, 95), pct_ms(errors, n_err, 99), off_target, planned, paced, n - shown, no_fence, lost);
}
