// Android side of the NPU helper protocol (fsr4_npu_rpc.h): runs in UpscaleNpuHostService's own process
// (":upscale_npu"), which loads the APK's upscaler layer library like UpscaleNpuPrepService does. Serves the glibc layer
// of DroidDeck-Proton games: each connection gets one graph from the same QNN runtime a Bionic game uses
// (fsr4_qnn.c), and the dma-buf fd of that graph's shared buffer. Android build only (CMakeLists.txt).
#define _GNU_SOURCE
#include <jni.h>

#include "dd_upscale_compat.h"
#include "fsr4_npu_rpc.h"
#include "fsr4_qnn.h"

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define H_TAG "DroidDeckUpscaleNpuHost"
#define H_LOGI(...) dd_upscale_log(DD_LOG_INFO, H_TAG, __VA_ARGS__)
#define H_LOGW(...) dd_upscale_log(DD_LOG_WARN, H_TAG, __VA_ARGS__)

#define H_MAX_CONN 8
// A connection without a graph must send its first request within this time, so idle peers cannot hold the slots.
#define H_IDLE_MS 10000

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_listen = -1;
static int g_conn[H_MAX_CONN];
static int g_nconn;
static int g_served; // graphs set up since the start, for the service's log
static unsigned g_gen; // changes at every start and stop; an accept from an older listener is refused
static pthread_cond_t g_cv = PTHREAD_COND_INITIALIZER;
static int g_accepting; // accept threads that still hold a listener descriptor (they keep its name bound)
static char g_dir[512];
static char g_name[108];

// 1 = added; 0 = full; -1 = the listener that accepted it was stopped or replaced.
static int conn_add(int fd, unsigned gen) {
    pthread_mutex_lock(&g_mu);
    int rc = gen != g_gen ? -1 : g_nconn >= H_MAX_CONN ? 0 : 1;
    if (rc == 1) g_conn[g_nconn++] = fd;
    pthread_mutex_unlock(&g_mu);
    return rc;
}

static void conn_remove(int fd) {
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < g_nconn; i++) {
        if (g_conn[i] == fd) {
            g_conn[i] = g_conn[--g_nconn];
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
}

static void cstr(char *s, size_t n) { s[n - 1] = 0; }

// A file name from a game: relative to the data folder and without "..".
static int rel_ok(const char *s) { return s[0] != '/' && !strstr(s, ".."); }

static int send_reply(int fd, const void *msg, size_t len, int pass_fd) {
    struct iovec io = { (void *)msg, len };
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr mh = { .msg_iov = &io, .msg_iovlen = 1 };
    if (pass_fd >= 0) {
        memset(cbuf, 0, sizeof cbuf);
        mh.msg_control = cbuf;
        mh.msg_controllen = sizeof cbuf;
        struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &pass_fd, sizeof(int));
    }
    ssize_t n;
    do n = sendmsg(fd, &mh, MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
    return n == (ssize_t)len;
}

static int range_ok(uint64_t off, uint32_t bytes, uint64_t total) {
    return bytes > 0 && off <= total && (uint64_t)bytes <= total - off;
}

typedef union {
    WlNpuHdr h;
    WlNpuInitReq init;
    WlNpuExecReq exec;
    WlNpuPowerReq power;
    WlNpuCacheReq cache;
} HostMsg;

static void *conn_thread(void *arg) {
    const int fd = (int)(intptr_t)arg;
    wl_fsr4_qnn *q = NULL;
    uint64_t total = 0;
    for (;;) {
        if (!q) {
            struct pollfd p = { fd, POLLIN, 0 };
            int pr;
            do pr = poll(&p, 1, H_IDLE_MS); while (pr < 0 && errno == EINTR);
            if (pr == 0) {
                H_LOGW("a connection sent nothing for %d s: closing", H_IDLE_MS / 1000);
                break;
            }
        }
        HostMsg m;
        ssize_t n;
        do n = recv(fd, &m, sizeof m, 0); while (n < 0 && errno == EINTR);
        if (n <= 0 || (size_t)n < sizeof(WlNpuHdr)) break;
        const uint16_t op = m.h.op;
        if (op == WL_NPU_OP_EXEC && n == (ssize_t)sizeof m.exec && wl_npu_hdr_ok(&m.h, op, sizeof m.exec)) {
            WlNpuExecRep rep;
            memset(&rep, 0, sizeof rep);
            wl_npu_hdr(&rep.h, op, m.h.seq, sizeof rep);
            const WlNpuExecReq *e = &m.exec;
            if (q && (e->slot == 0 || e->slot == 1) && range_ok(e->in_off, e->in_bytes, total) &&
                range_ok(e->out_off, e->out_bytes, total)) {
                rep.ok = wl_fsr4_qnn_exec_offsets_zc(q, e->slot, e->in_off, e->in_bytes, e->out_off, e->out_bytes,
                                                     e->zero_copy ? 1 : 0, &rep.ms);
            }
            if (!send_reply(fd, &rep, sizeof rep, -1)) break;
        } else if (op == WL_NPU_OP_INIT && n == (ssize_t)sizeof m.init && wl_npu_hdr_ok(&m.h, op, sizeof m.init)) {
            WlNpuInitReq *r = &m.init;
            cstr(r->wpack_rel, sizeof r->wpack_rel);
            cstr(r->cache_rel, sizeof r->cache_rel);
            cstr(r->graph_name, sizeof r->graph_name);
            cstr(r->power_mode, sizeof r->power_mode);
            WlNpuInitRep rep;
            memset(&rep, 0, sizeof rep);
            wl_npu_hdr(&rep.h, op, m.h.seq, sizeof rep);
            int pass = -1;
            if (q) {
                snprintf(rep.error, sizeof rep.error, "npu_host_graph_exists");
            } else if (r->total_bytes == 0 || r->total_bytes > ((uint64_t)1 << 30)) {
                snprintf(rep.error, sizeof rep.error, "npu_host_bad_size");
            } else if (!rel_ok(r->wpack_rel) || !rel_ok(r->cache_rel)) {
                snprintf(rep.error, sizeof rep.error, "npu_host_bad_name");
            } else {
                const char *pm = r->power_mode[0] ? r->power_mode : "balanced";
                const char *gn = r->graph_name[0] ? r->graph_name : NULL;
                q = r->kind == WL_NPU_INIT_CACHE
                        ? wl_fsr4_qnn_load_cache_layout(g_dir, r->cache_rel, gn, pm, (size_t)r->total_bytes,
                                                        r->in_offs, r->out_offs)
                        : wl_fsr4_qnn_init_wpack_layout(g_dir, r->wpack_rel, r->cache_rel, gn, pm,
                                                        (size_t)r->total_bytes, r->in_offs, r->out_offs);
                if (!q) {
                    snprintf(rep.error, sizeof rep.error, "%s", wl_fsr4_qnn_last_error());
                } else if ((pass = wl_fsr4_qnn_dmabuf_fd(q)) < 0) {
                    // Only a dma-buf can be shared with the game; a heap fallback buffer cannot.
                    wl_fsr4_qnn_free(q);
                    q = NULL;
                    snprintf(rep.error, sizeof rep.error, "npu_host_no_dmabuf");
                } else {
                    total = r->total_bytes;
                    rep.ok = 1;
                    rep.bytes = total;
                    pthread_mutex_lock(&g_mu);
                    g_served++;
                    pthread_mutex_unlock(&g_mu);
                    H_LOGI("graph %s ready for a game (%llu B shared)", gn ? gn : r->cache_rel,
                           (unsigned long long)total);
                }
            }
            if (!rep.ok) H_LOGW("graph %s not set up: %s", r->graph_name[0] ? r->graph_name : r->cache_rel, rep.error);
            if (!send_reply(fd, &rep, sizeof rep, rep.ok ? pass : -1)) break;
        } else if (op == WL_NPU_OP_POWER && n == (ssize_t)sizeof m.power && wl_npu_hdr_ok(&m.h, op, sizeof m.power)) {
            cstr(m.power.mode, sizeof m.power.mode);
            if (q && m.power.mode[0]) wl_fsr4_qnn_set_power_mode(m.power.mode); // only a connection with a graph
        } else if (op == WL_NPU_OP_CACHE_READY && n == (ssize_t)sizeof m.cache &&
                   wl_npu_hdr_ok(&m.h, op, sizeof m.cache)) {
            cstr(m.cache.cache_rel, sizeof m.cache.cache_rel);
            WlNpuCacheRep rep;
            memset(&rep, 0, sizeof rep);
            wl_npu_hdr(&rep.h, op, m.h.seq, sizeof rep);
            rep.ok = rel_ok(m.cache.cache_rel) && wl_fsr4_qnn_cache_ready(g_dir, m.cache.cache_rel);
            if (!send_reply(fd, &rep, sizeof rep, -1)) break;
        } else {
            H_LOGW("unknown or malformed request (op %u, %zd B): closing", (unsigned)op, n);
            break;
        }
    }
    // The game closed its engine, exited or died: its graph and buffer go with the connection.
    if (q) wl_fsr4_qnn_free(q);
    conn_remove(fd);
    close(fd);
    return NULL;
}

typedef struct {
    int fd;
    unsigned gen;
} HostListener;

static void *accept_thread(void *arg) {
    const HostListener l = *(HostListener *)arg;
    free(arg);
    const int lfd = l.fd; // this thread's own reference to the listening socket; closed when it exits
    const uid_t me = getuid();
    for (;;) {
        int fd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR || errno == ECONNABORTED) continue;
            break; // closed by nativeStop
        }
        // Abstract sockets are reachable from other apps: only processes of this app (its guest) are served.
        struct ucred cr;
        socklen_t cl = sizeof cr;
        if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cr, &cl) != 0 || cr.uid != me) {
            H_LOGW("refused a connection from uid %d", cl == sizeof cr ? (int)cr.uid : -1);
            close(fd);
            continue;
        }
        const int added = conn_add(fd, l.gen);
        if (added <= 0) {
            close(fd);
            if (added < 0) break; // stopped or replaced after this accept
            continue;
        }
        pthread_t t;
        pthread_attr_t at;
        pthread_attr_init(&at);
        pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&t, &at, conn_thread, (void *)(intptr_t)fd) != 0) {
            conn_remove(fd);
            close(fd);
        }
        pthread_attr_destroy(&at);
    }
    close(lfd);
    pthread_mutex_lock(&g_mu);
    g_accepting--;
    pthread_cond_broadcast(&g_cv);
    pthread_mutex_unlock(&g_mu);
    return NULL;
}

// 0 = listening on the abstract socket `name` (also when it already was), else -errno. A new session's name replaces
// the old one; graphs of connections that are still open stay as they are.
static int host_start(const char *name, const char *fsr4_dir) {
    pthread_mutex_lock(&g_mu);
    if (g_listen >= 0 && !strcmp(g_name, name)) {
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    // Retire the old generation first: whatever the old listener still accepts is refused, even if this start fails.
    const unsigned gen = ++g_gen;
    if (g_listen >= 0) {
        shutdown(g_listen, SHUT_RDWR);
        close(g_listen);
        g_listen = -1;
    }
    // A retired accept thread still holds its descriptor for a moment; the name stays bound until it closes it.
    // The wait releases g_mu, so that thread can finish.
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += 2;
    while (g_accepting > 0 && pthread_cond_timedwait(&g_cv, &g_mu, &until) == 0) {
    }
    snprintf(g_dir, sizeof g_dir, "%s", fsr4_dir);
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    const size_t nl = strlen(name);
    if (nl == 0 || nl + 1 > sizeof a.sun_path) {
        pthread_mutex_unlock(&g_mu);
        return -EINVAL;
    }
    memcpy(a.sun_path + 1, name, nl);
    const socklen_t al = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nl);
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0 || bind(fd, (struct sockaddr *)&a, al) != 0 || listen(fd, H_MAX_CONN) != 0) {
        const int err = errno;
        if (fd >= 0) close(fd);
        pthread_mutex_unlock(&g_mu);
        return -err;
    }
    HostListener *l = (HostListener *)malloc(sizeof *l);
    // The accept thread gets its own descriptor, so its number cannot be reused by a later listener while it runs;
    // shutdown() of g_listen still ends its accept (same socket).
    const int tfd = l ? fcntl(fd, F_DUPFD_CLOEXEC, 0) : -1;
    if (tfd < 0) {
        const int err = l ? errno : ENOMEM;
        free(l);
        close(fd);
        pthread_mutex_unlock(&g_mu);
        return -err;
    }
    l->fd = tfd;
    l->gen = gen;
    pthread_t t;
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    const int rc = pthread_create(&t, &at, accept_thread, l);
    pthread_attr_destroy(&at);
    if (rc != 0) {
        free(l);
        close(tfd);
        close(fd);
        pthread_mutex_unlock(&g_mu);
        return -rc;
    }
    g_accepting++;
    g_listen = fd;
    snprintf(g_name, sizeof g_name, "%s", name);
    pthread_mutex_unlock(&g_mu);
    H_LOGI("NPU helper listening on @%s (data %s)", name, g_dir);
    return 0;
}

// Stops accepting and ends every connection (their threads free the graphs).
static void host_stop(void) {
    pthread_mutex_lock(&g_mu);
    g_gen++;
    if (g_listen >= 0) {
        shutdown(g_listen, SHUT_RDWR);
        close(g_listen);
        g_listen = -1;
    }
    for (int i = 0; i < g_nconn; i++) shutdown(g_conn[i], SHUT_RDWR);
    pthread_mutex_unlock(&g_mu);
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_UpscaleNpuHostNative_nativeStart(JNIEnv *env, jclass cls, jstring name, jstring dir) {
    (void)cls;
    if (!name || !dir) return -EINVAL;
    const char *n = (*env)->GetStringUTFChars(env, name, NULL);
    const char *d = (*env)->GetStringUTFChars(env, dir, NULL);
    const int rc = (n && d) ? host_start(n, d) : -EINVAL;
    if (d) (*env)->ReleaseStringUTFChars(env, dir, d);
    if (n) (*env)->ReleaseStringUTFChars(env, name, n);
    return rc;
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_session_UpscaleNpuHostNative_nativeStop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    host_stop();
}

// Connections open now (one per game NPU graph) and graphs set up since the start.
JNIEXPORT jintArray JNICALL
Java_com_droiddeck_launcher_session_UpscaleNpuHostNative_nativeCounts(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_mu);
    jint v[2] = { g_nconn, g_served };
    pthread_mutex_unlock(&g_mu);
    jintArray out = (*env)->NewIntArray(env, 2);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, 2, v);
    return out;
}
