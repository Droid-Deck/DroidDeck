// glibc build of the wl_fsr4_qnn_* API (DroidDeck-Proton games, glibc guest): a glibc process cannot load Qualcomm's
// bionic FastRPC/QNN libraries, so every graph lives in DroidDeck's Android-side NPU helper (fsr4_npu_host.c) and this
// file talks to it (protocol: fsr4_npu_rpc.h). The helper hands over the dma-buf fd of the graph's shared buffer; the
// engines import that fd into Vulkan (wl_fsr4_qnn_dmabuf_fd), so the GPU and the NPU share memory as in a Bionic game.
// A frame costs one exec request and its reply on the socket.
//
// No helper (DROIDDECK_UPSCALE_NPU_HOST unset, not listening, gone): every init fails and the engines keep their GPU
// paths, as before. A helper that dies or stalls mid-game fails the job; the engines' existing failure counts then move
// the game to the GPU engine.
#ifdef DD_UPSCALE_NO_ANDROID
#define _GNU_SOURCE
#include "dd_upscale_compat.h"
#include "fsr4_npu_rpc.h"
#include "fsr4_qnn.h"

#include <errno.h>
#include <stdarg.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define R_TAG "DroidDeckUpscaleNPU"
#define R_LOGI(...) dd_upscale_log(DD_LOG_INFO, R_TAG, __VA_ARGS__)
#define R_LOGW(...) dd_upscale_log(DD_LOG_WARN, R_TAG, __VA_ARGS__)

// A graph compile on the helper takes seconds (first start on a device); a frame's job takes milliseconds.
#define R_INIT_TIMEOUT_MS  90000
#define R_EXEC_TIMEOUT_MS  2000
#define R_QUERY_TIMEOUT_MS 5000
// The helper is started with the session; a game's first engine init can come before it listens.
#define R_CONNECT_WAIT_MS  1000
#define R_MAX_LIVE 8

struct wl_fsr4_qnn {
    int sock;
    int dead;       // the helper went away or stalled: no more requests
    uint32_t seq;
    pthread_mutex_t mu; // one request/reply at a time per connection
    int dmabuf_fd;
    uint8_t *mapped;
    size_t bytes;
    size_t dline;
};

static __thread char g_err[64] = "none";
static pthread_mutex_t g_live_mu = PTHREAD_MUTEX_INITIALIZER;
static wl_fsr4_qnn *g_live[R_MAX_LIVE];
static char g_power[32] = "balanced";

static void set_err(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void set_err(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g_err, sizeof g_err, fmt, ap);
    va_end(ap);
}

const char *wl_fsr4_qnn_last_error(void) { return g_err; }

static const char *host_name(void) {
    const char *n = dd_upscale_env("NPU_HOST");
    if (n && *n == '@') n++;
    return (n && *n) ? n : NULL;
}

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static int connect_host(void) {
    const char *name = host_name();
    if (!name) {
        set_err("npu_needs_bionic");
        return -1;
    }
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    const size_t nl = strlen(name);
    if (nl + 1 > sizeof a.sun_path) {
        set_err("npu_host_name");
        return -1;
    }
    memcpy(a.sun_path + 1, name, nl);
    const socklen_t al = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nl);
    const int64_t until = now_ms() + R_CONNECT_WAIT_MS;
    for (;;) {
        int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            set_err("npu_host_socket_%d", errno);
            return -1;
        }
        if (connect(fd, (struct sockaddr *)&a, al) == 0) return fd;
        const int err = errno;
        close(fd);
        if ((err != ECONNREFUSED && err != ENOENT && err != EAGAIN) || now_ms() >= until) {
            set_err("npu_host_unreachable_%d", err);
            return -1;
        }
        struct timespec ts = { 0, 100000000L };
        nanosleep(&ts, NULL);
    }
}

static int send_all(int fd, const void *msg, size_t len) {
    ssize_t n;
    do n = send(fd, msg, len, MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
    return n == (ssize_t)len;
}

// One reply of exactly `len` bytes within `timeout_ms`; *fd_out gets a passed fd when asked (else it is closed).
static int recv_reply(int fd, void *msg, size_t len, int timeout_ms, int *fd_out) {
    if (fd_out) *fd_out = -1;
    const int64_t until = now_ms() + timeout_ms;
    for (;;) {
        struct pollfd p = { fd, POLLIN, 0 };
        int64_t left = until - now_ms();
        if (left < 0) left = 0;
        int pr = poll(&p, 1, (int)left);
        if (pr < 0 && errno == EINTR) continue;
        if (pr <= 0) return 0;
        char cbuf[CMSG_SPACE(sizeof(int))];
        struct iovec io = { msg, len };
        struct msghdr mh = { .msg_iov = &io, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof cbuf };
        ssize_t n = recvmsg(fd, &mh, MSG_CMSG_CLOEXEC);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return 0; // e.g. ECONNRESET: cbuf was not filled
        int got = -1;
        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm)) {
            if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS && cm->cmsg_len >= CMSG_LEN(sizeof(int)))
                memcpy(&got, CMSG_DATA(cm), sizeof(int));
        }
        if (fd_out) *fd_out = got;
        else if (got >= 0) close(got);
        if (n != (ssize_t)len || (mh.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) {
            if (fd_out && *fd_out >= 0) { close(*fd_out); *fd_out = -1; }
            return 0;
        }
        return 1;
    }
}

static void live_add(wl_fsr4_qnn *q) {
    pthread_mutex_lock(&g_live_mu);
    for (int i = 0; i < R_MAX_LIVE; i++) {
        if (!g_live[i]) { g_live[i] = q; break; }
    }
    pthread_mutex_unlock(&g_live_mu);
}

static void live_remove(wl_fsr4_qnn *q) {
    pthread_mutex_lock(&g_live_mu);
    for (int i = 0; i < R_MAX_LIVE; i++) {
        if (g_live[i] == q) g_live[i] = NULL;
    }
    pthread_mutex_unlock(&g_live_mu);
}

static size_t dcache_line(void) {
#if defined(__aarch64__)
    uint64_t ctr = 0;
    __asm__ volatile("mrs %0, ctr_el0" : "=r"(ctr));
    size_t sz = (size_t)4u << ((ctr >> 16) & 0xfu);
    return sz >= 16u ? sz : 64u;
#else
    return 64u;
#endif
}

static void civac_range(uint8_t *p, size_t n, size_t line) {
#if defined(__aarch64__)
    if (!p || !n) return;
    uintptr_t a = (uintptr_t)p & ~((uintptr_t)line - 1u), end = (uintptr_t)p + n;
    for (; a < end; a += line) __asm__ volatile("dc civac, %0" ::"r"(a) : "memory");
    __asm__ volatile("dsb sy" ::: "memory");
#else
    (void)p; (void)n; (void)line;
#endif
}

static int dmabuf_sync(int fd, uint64_t flags) {
    struct dma_buf_sync s = { .flags = flags };
    int rc;
    do rc = ioctl(fd, DMA_BUF_IOCTL_SYNC, &s); while (rc < 0 && errno == EINTR);
    return rc == 0;
}

static void copy_str(char *dst, size_t n, const char *src) { snprintf(dst, n, "%s", src ? src : ""); }

static wl_fsr4_qnn *remote_init(int kind, const char *wpack_rel, const char *cache_rel, const char *graph_name,
                                const char *power_mode, size_t total, const uint64_t in_offs[2],
                                const uint64_t out_offs[2]) {
    set_err("none");
    if (!cache_rel || !in_offs || !out_offs || total == 0u || (kind == WL_NPU_INIT_WPACK && !wpack_rel)) {
        set_err("qnn_nodir");
        return NULL;
    }
    int fd = connect_host();
    if (fd < 0) return NULL;
    WlNpuInitReq r;
    memset(&r, 0, sizeof r);
    wl_npu_hdr(&r.h, WL_NPU_OP_INIT, 1u, sizeof r);
    r.kind = (uint32_t)kind;
    r.total_bytes = total;
    memcpy(r.in_offs, in_offs, sizeof r.in_offs);
    memcpy(r.out_offs, out_offs, sizeof r.out_offs);
    copy_str(r.wpack_rel, sizeof r.wpack_rel, wpack_rel);
    copy_str(r.cache_rel, sizeof r.cache_rel, cache_rel);
    copy_str(r.graph_name, sizeof r.graph_name, graph_name);
    copy_str(r.power_mode, sizeof r.power_mode, power_mode ? power_mode : g_power);
    WlNpuInitRep rep;
    int buf_fd = -1;
    if (!send_all(fd, &r, sizeof r) || !recv_reply(fd, &rep, sizeof rep, R_INIT_TIMEOUT_MS, &buf_fd) ||
        !wl_npu_hdr_ok(&rep.h, WL_NPU_OP_INIT, sizeof rep)) {
        if (buf_fd >= 0) close(buf_fd);
        close(fd);
        set_err("npu_host_no_reply");
        return NULL;
    }
    if (!rep.ok || buf_fd < 0) {
        rep.error[sizeof rep.error - 1] = 0;
        set_err("%s", rep.ok ? "npu_host_no_fd" : (rep.error[0] ? rep.error : "npu_host_failed"));
        if (buf_fd >= 0) close(buf_fd);
        close(fd);
        return NULL;
    }
    // The fd's own size may be page-rounded; it must hold the whole layout.
    off_t sz = lseek(buf_fd, 0, SEEK_END);
    if (sz < 0 || (uint64_t)sz < total) {
        set_err("npu_host_small_buffer");
        close(buf_fd);
        close(fd);
        return NULL;
    }
    wl_fsr4_qnn *q = (wl_fsr4_qnn *)calloc(1, sizeof *q);
    if (!q) {
        set_err("qnn_alloc_oom");
        close(buf_fd);
        close(fd);
        return NULL;
    }
    q->sock = fd;
    q->dmabuf_fd = buf_fd;
    q->bytes = total;
    q->dline = dcache_line();
    q->seq = 1u;
    pthread_mutex_init(&q->mu, NULL);
    void *m = mmap(NULL, total, PROT_READ | PROT_WRITE, MAP_SHARED, buf_fd, 0);
    q->mapped = (m == MAP_FAILED) ? NULL : (uint8_t *)m;
    if (power_mode && *power_mode) copy_str(g_power, sizeof g_power, power_mode);
    live_add(q);
    R_LOGI("NPU graph '%s' ready in DroidDeck's NPU helper (%zu B shared, dma-buf fd %d%s)",
           graph_name ? graph_name : cache_rel, total, buf_fd, q->mapped ? "" : ", no CPU mapping");
    return q;
}

wl_fsr4_qnn *wl_fsr4_qnn_init_wpack_layout(const char *fsr4_dir, const char *wpack_rel,
                                           const char *cache_rel, const char *graph_name,
                                           const char *power_mode,
                                           size_t total_ahb_bytes,
                                           const uint64_t in_offs[2], const uint64_t out_offs[2]) {
    (void)fsr4_dir; // the helper reads the same data folder under its Android path
    return remote_init(WL_NPU_INIT_WPACK, wpack_rel, cache_rel, graph_name, power_mode, total_ahb_bytes, in_offs,
                       out_offs);
}

wl_fsr4_qnn *wl_fsr4_qnn_load_cache_layout(const char *fsr4_dir, const char *cache_rel, const char *graph_name,
                                           const char *power_mode,
                                           size_t total_ahb_bytes,
                                           const uint64_t in_offs[2], const uint64_t out_offs[2]) {
    (void)fsr4_dir;
    return remote_init(WL_NPU_INIT_CACHE, NULL, cache_rel, graph_name, power_mode, total_ahb_bytes, in_offs, out_offs);
}

wl_fsr4_qnn *wl_fsr4_qnn_init_wpack(const char *fsr4_dir, const char *wpack_rel,
                                    const char *cache_name, const char *graph_name,
                                    const char *power_mode,
                                    uint32_t in_bytes, uint32_t out_bytes) {
    size_t total = 2u * (size_t)in_bytes + 2u * (size_t)out_bytes;
    uint64_t in_offs[2] = { 0u, (uint64_t)in_bytes };
    uint64_t out_offs[2] = { 2u * (uint64_t)in_bytes, 2u * (uint64_t)in_bytes + (uint64_t)out_bytes };
    return wl_fsr4_qnn_init_wpack_layout(fsr4_dir, wpack_rel, cache_name, graph_name, power_mode, total, in_offs,
                                         out_offs);
}

// FSR 4.0.2 built-in and preset graphs: not dispatched since upstream r5, not offered through the helper.
wl_fsr4_qnn *wl_fsr4_qnn_init(const char *fsr4_dir, int preset, const char *power_mode) {
    (void)fsr4_dir; (void)preset; (void)power_mode;
    set_err("npu_needs_bionic");
    return NULL;
}

wl_fsr4_qnn *wl_fsr4_qnn_init_builtin(const char *fsr4_dir, const char *power_mode,
                                      uint8_t out_pass0_wb[WL_FSR4_PASS0_WB_BYTES]) {
    (void)fsr4_dir; (void)power_mode; (void)out_pass0_wb;
    set_err("npu_needs_bionic");
    return NULL;
}

int wl_fsr4_qnn_load_preset(wl_fsr4_qnn *q, int preset) { (void)q; (void)preset; return 0; }
int wl_fsr4_qnn_exec(wl_fsr4_qnn *q, int preset, int slot, double *out_ms) {
    (void)q; (void)preset; (void)slot;
    if (out_ms) *out_ms = 0.0;
    return 0;
}
int wl_fsr4_qnn_exec_builtin(wl_fsr4_qnn *q, int slot, double *out_ms) {
    (void)q; (void)slot;
    if (out_ms) *out_ms = 0.0;
    return 0;
}

// The helper went away or a reply was late (it could still come and pair with the next request): stop using it.
static void mark_dead(wl_fsr4_qnn *q, const char *why) {
    if (!q->dead) R_LOGW("DroidDeck's NPU helper %s: this graph's NPU jobs fail from now on", why);
    q->dead = 1;
    shutdown(q->sock, SHUT_RDWR);
}

int wl_fsr4_qnn_exec_offsets_zc(wl_fsr4_qnn *q, int slot,
                                uint64_t in_off, uint32_t in_bytes,
                                uint64_t out_off, uint32_t out_bytes,
                                int zero_copy, double *out_ms) {
    if (out_ms) *out_ms = 0.0;
    if (!q || (slot != 0 && slot != 1)) return 0;
    // Staging copies go through this process's mapping; without it the job would run on stale input.
    if (!zero_copy && !q->mapped) {
        set_err("npu_host_no_mapping");
        return 0;
    }
    // Staging copies (zero_copy 0) made through this process's mapping: the helper cleans and invalidates the same
    // memory through its own mapping around the job (cache maintenance by address reaches every core's cache).
    pthread_mutex_lock(&q->mu);
    if (q->dead) {
        pthread_mutex_unlock(&q->mu);
        return 0;
    }
    WlNpuExecReq r;
    memset(&r, 0, sizeof r);
    const uint32_t seq = ++q->seq;
    wl_npu_hdr(&r.h, WL_NPU_OP_EXEC, seq, sizeof r);
    r.slot = slot;
    r.zero_copy = zero_copy ? 1 : 0;
    r.in_off = in_off;
    r.in_bytes = in_bytes;
    r.out_off = out_off;
    r.out_bytes = out_bytes;
    WlNpuExecRep rep;
    int ok = 0;
    if (!send_all(q->sock, &r, sizeof r)) {
        mark_dead(q, "is gone");
    } else if (!recv_reply(q->sock, &rep, sizeof rep, R_EXEC_TIMEOUT_MS, NULL)) {
        mark_dead(q, "did not answer in time or is gone");
    } else if (!wl_npu_hdr_ok(&rep.h, WL_NPU_OP_EXEC, sizeof rep) || rep.h.seq != seq) {
        mark_dead(q, "sent a reply out of order");
    } else {
        ok = rep.ok ? 1 : 0;
        if (out_ms) *out_ms = rep.ms;
    }
    pthread_mutex_unlock(&q->mu);
    return ok;
}

int wl_fsr4_qnn_exec_offsets(wl_fsr4_qnn *q, int slot, uint64_t in_off, uint32_t in_bytes,
                             uint64_t out_off, uint32_t out_bytes, double *out_ms) {
    return wl_fsr4_qnn_exec_offsets_zc(q, slot, in_off, in_bytes, out_off, out_bytes, 0, out_ms);
}

int wl_fsr4_qnn_exec_custom(wl_fsr4_qnn *q, int slot, uint32_t in_bytes, uint32_t out_bytes, double *out_ms) {
    uint64_t off_in = (uint64_t)slot * (uint64_t)in_bytes;
    uint64_t off_out = 2u * (uint64_t)in_bytes + (uint64_t)slot * (uint64_t)out_bytes;
    return wl_fsr4_qnn_exec_offsets(q, slot, off_in, in_bytes, off_out, out_bytes, out_ms);
}

// As the Android build: inside a dma-buf CPU access bracket, through this process's mapping of the shared buffer.
int wl_fsr4_qnn_copy_zc(wl_fsr4_qnn *q, uint64_t dst_off, uint64_t src_off, uint32_t bytes) {
    if (!q || !q->mapped || !bytes) return 0;
    const uint64_t size = (uint64_t)q->bytes;
    if (dst_off > size || src_off > size || bytes > size - dst_off || bytes > size - src_off) return 0;
    if (dst_off < src_off + bytes && src_off < dst_off + bytes) return 0;
    if (!dmabuf_sync(q->dmabuf_fd, DMA_BUF_SYNC_START | DMA_BUF_SYNC_RW)) return 0;
    civac_range(q->mapped + src_off, bytes, q->dline);
    civac_range(q->mapped + dst_off, bytes, q->dline);
    memcpy(q->mapped + dst_off, q->mapped + src_off, bytes);
    civac_range(q->mapped + dst_off, bytes, q->dline);
    return dmabuf_sync(q->dmabuf_fd, DMA_BUF_SYNC_END | DMA_BUF_SYNC_RW);
}

// The helper has one QNN runtime for all of this game's graphs: the mode goes over any live connection.
int wl_fsr4_qnn_set_power_mode(const char *power_mode) {
    if (!power_mode || !*power_mode) return 0;
    pthread_mutex_lock(&g_live_mu);
    copy_str(g_power, sizeof g_power, power_mode);
    wl_fsr4_qnn *q = NULL;
    for (int i = 0; i < R_MAX_LIVE && !q; i++) {
        if (g_live[i] && !g_live[i]->dead) q = g_live[i];
    }
    int sent = 0;
    if (q) {
        WlNpuPowerReq r;
        memset(&r, 0, sizeof r);
        pthread_mutex_lock(&q->mu);
        wl_npu_hdr(&r.h, WL_NPU_OP_POWER, ++q->seq, sizeof r);
        copy_str(r.mode, sizeof r.mode, power_mode);
        sent = !q->dead && send_all(q->sock, &r, sizeof r);
        pthread_mutex_unlock(&q->mu);
    }
    pthread_mutex_unlock(&g_live_mu);
    return sent;
}

const char *wl_fsr4_qnn_get_power_mode(void) { return g_power; }

void *wl_fsr4_qnn_ahb(const wl_fsr4_qnn *q) { (void)q; return NULL; }
void *wl_fsr4_qnn_mapped(const wl_fsr4_qnn *q) { return q ? q->mapped : NULL; }
int wl_fsr4_qnn_dmabuf_fd(const wl_fsr4_qnn *q) { return q ? q->dmabuf_fd : -1; }

void wl_fsr4_qnn_free(wl_fsr4_qnn *q) {
    if (!q) return;
    live_remove(q);
    pthread_mutex_lock(&q->mu);
    if (q->sock >= 0) close(q->sock); // the helper frees the graph and its buffer when the connection ends
    q->sock = -1;
    pthread_mutex_unlock(&q->mu);
    if (q->mapped) munmap(q->mapped, q->bytes);
    if (q->dmabuf_fd >= 0) close(q->dmabuf_fd);
    pthread_mutex_destroy(&q->mu);
    free(q);
}

// The cache lives in the helper's arch folder (a link the app keeps): asked there, not looked up here.
int wl_fsr4_qnn_cache_ready(const char *fsr4_dir, const char *cache_rel) {
    (void)fsr4_dir;
    if (!cache_rel || !host_name()) return 0;
    int fd = connect_host();
    if (fd < 0) return 0;
    WlNpuCacheReq r;
    memset(&r, 0, sizeof r);
    wl_npu_hdr(&r.h, WL_NPU_OP_CACHE_READY, 1u, sizeof r);
    copy_str(r.cache_rel, sizeof r.cache_rel, cache_rel);
    WlNpuCacheRep rep;
    int ok = send_all(fd, &r, sizeof r) && recv_reply(fd, &rep, sizeof rep, R_QUERY_TIMEOUT_MS, NULL) &&
             wl_npu_hdr_ok(&rep.h, WL_NPU_OP_CACHE_READY, sizeof rep) && rep.ok;
    close(fd);
    return ok;
}

int wl_fsr4_qnn_cache_path(const char *fsr4_dir, const char *name, char *out, size_t out_sz) {
    if (!fsr4_dir || !*fsr4_dir || !name || !out || !out_sz) return 0;
    const char *arch = dd_upscale_env("HTP_ARCH");
    int n = snprintf(out, out_sz, "%s/%s/%s", fsr4_dir, arch ? arch : "htp", name);
    return n > 0 && (size_t)n < out_sz;
}

int wl_fsr4_qnn_precompile(const char *fsr4_dir, const char *wpack_rel, const char *cache_rel,
                           const char *graph_name, const char *power_mode) {
    (void)fsr4_dir; (void)wpack_rel; (void)cache_rel; (void)graph_name; (void)power_mode;
    set_err("npu_needs_bionic");
    return 0;
}

// Same as the Android build: keep the NPU worker off the fastest cores the game's threads need.
void wl_fsr4_pin_worker_non_prime(const char *worker_name) {
    long ncpus_l = sysconf(_SC_NPROCESSORS_CONF);
    int ncpus = (ncpus_l > 0 && ncpus_l <= 32) ? (int)ncpus_l : 8;
    if (ncpus < 4) return;
    long freqs[32];
    long max_freq = 0;
    int freq_count = 0;
    for (int i = 0; i < ncpus; i++) {
        freqs[i] = 0;
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        FILE *f = fopen(path, "r");
        if (f) {
            long khz = 0;
            if (fscanf(f, "%ld", &khz) == 1 && khz > 0) {
                freqs[i] = khz;
                if (khz > max_freq) max_freq = khz;
                freq_count++;
            }
            fclose(f);
        }
    }
    cpu_set_t cpuset;
    CPU_ZERO(&cpuset);
    int pinned = 0;
    if (freq_count >= 4 && max_freq > 0) {
        for (int i = 0; i < ncpus; i++) {
            if (freqs[i] > 0 && freqs[i] < max_freq) {
                CPU_SET(i, &cpuset);
                pinned++;
            }
        }
    }
    if (pinned < 2 && ncpus >= 8) {
        CPU_ZERO(&cpuset);
        pinned = 0;
        int limit = ncpus - 2;
        if (limit > 6) limit = 6;
        for (int i = 0; i < limit; i++) {
            CPU_SET(i, &cpuset);
            pinned++;
        }
    }
    if (pinned >= 2 && sched_setaffinity(0, sizeof cpuset, &cpuset) == 0)
        R_LOGI("Pinned %s worker to %d non-Prime CPUs", worker_name ? worker_name : "npu", pinned);
}

int wl_fsr4_qnn_remote_configured(void) { return host_name() != NULL; }

#endif /* DD_UPSCALE_NO_ANDROID */
