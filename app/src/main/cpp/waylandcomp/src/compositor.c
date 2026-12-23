#define _GNU_SOURCE 1
#define _POSIX_C_SOURCE 200809L
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdint.h>
#include <stdatomic.h>
#include <fcntl.h>
#include <time.h>
#include <stdarg.h>
#include <errno.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/timerfd.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <android/log.h>
#include <android/hardware_buffer.h>
#include <wayland-server.h>

#include "xdg-shell-server-protocol.h"
#include "linux-dmabuf-v1-server-protocol.h"
#include "sc_layer.h"
#include "ahb_swapchain.h"
#include "frame_acquire.h"
#ifdef DROIDDECK_FRAME_ACQUIRE_PROBE
#include "droiddeck-frame-acquire-v1-server-protocol.h"
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/stat.h>
#include "frame_worker_peer.h"
#endif
#include "display_buffers.h"
#include "viewporter-server-protocol.h"
#include "droiddeck-desktop-v1-server-protocol.h"
#include "shell_identity.h"
#include "droiddeck-refresh-v1-server-protocol.h"
#include "presentation-time-server-protocol.h"
#include "pointer-constraints-unstable-v1-server-protocol.h"
#include "relative-pointer-unstable-v1-server-protocol.h"
#include "vk_present.h"
#include "vsync_idle.h"
#include "framegen_bridge.h"
#include <pthread.h>
#include "effects_chain.h"
#include "cardboard.h"
#include "droiddeck_ext.h"
#include "droiddeck_color.h"
#include "compositor_internal.h"
#include "clock_domain.h"

#define WLOGI(...) __android_log_print(ANDROID_LOG_INFO, "DroidDeckWayland", __VA_ARGS__)
#define WLOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DroidDeckWayland", __VA_ARGS__)


#define SESSION_LOG_DIR "/storage/emulated/0/Download/Wayland-logs"

static FILE *g_log;

#define PRELOG_MAX 32
static pthread_mutex_t g_log_lock = PTHREAD_MUTEX_INITIALIZER;
static char *g_prelog[PRELOG_MAX];
static int g_prelog_n;

void droiddeck_log(const char *tag, const char *fmt, ...) {
    char msg[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    WLOGI("[%s] %s", tag, msg);
    struct timespec ts;
    struct tm tm;
    clock_gettime(CLOCK_REALTIME, &ts);
    localtime_r(&ts.tv_sec, &tm);
    char line[640];
    snprintf(line, sizeof(line), "%02d:%02d:%02d.%03ld  %-9s %s\n", tm.tm_hour, tm.tm_min, tm.tm_sec,
             ts.tv_nsec / 1000000, tag, msg);
    pthread_mutex_lock(&g_log_lock);
    if (g_log) fputs(line, g_log);
    else if (g_prelog_n < PRELOG_MAX) g_prelog[g_prelog_n++] = strdup(line);
    pthread_mutex_unlock(&g_log_lock);
}

static void open_session_log(void) {
    char path[256], stamp[32];
    time_t now = time(NULL);
    struct tm tm;
    FILE *f;

    localtime_r(&now, &tm);
    strftime(stamp, sizeof(stamp), "%Y-%m-%d_%H-%M-%S", &tm);
    const char *given = getenv("DD_WAYLAND_LOG");
    if (given && *given) {
        snprintf(path, sizeof(path), "%s", given);
    } else {
        mkdir("/storage/emulated/0/Download", 0775);
        if (mkdir(SESSION_LOG_DIR, 0775) != 0 && errno != EEXIST)
            WLOGE("can't create %s: %s", SESSION_LOG_DIR, strerror(errno));
        snprintf(path, sizeof(path), "%s/wayland-%s.log", SESSION_LOG_DIR, stamp);
    }
    if (!(f = fopen(path, "w"))) {
        WLOGE("can't open session log %s: %s", path, strerror(errno));
        return;
    }
    setvbuf(f, NULL, _IOLBF, 0);
    strftime(stamp, sizeof(stamp), "%Y-%m-%d %H:%M:%S", &tm);
    fprintf(f,
            "DroidDeck Wayland session\n"
            "=========================\n"
            "Started   %s\n"
            "Display   Wayland: programs draw through the DroidDeck compositor.\n"
            "          gamescope and the desktop start their own Xwayland for X11 programs.\n"
            "Log       %s\n\n"
            "Time          Area      Event\n"
            "------------  --------  -----------------------------------------------------\n",
            stamp, path);
    pthread_mutex_lock(&g_log_lock);
    for (int i = 0; i < g_prelog_n; i++) { fputs(g_prelog[i], f); free(g_prelog[i]); g_prelog[i] = NULL; }
    g_prelog_n = 0;
    g_log = f;
    pthread_mutex_unlock(&g_log_lock);
    WLOGI("session log: %s", path);
}

static int log_budget(void) {
    static struct timespec window;
    static int used;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    if (now.tv_sec != window.tv_sec) { window = now; used = 0; }
    return used++ < 10;
}

#ifndef BTN_LEFT
#define BTN_LEFT 0x110
#endif
#ifndef BTN_RIGHT
#define BTN_RIGHT 0x111
#endif
#ifndef BTN_MIDDLE
#define BTN_MIDDLE 0x112
#endif

#define INPUT_SPACE_W 1920
#define INPUT_SPACE_H 1080

static struct wl_display *g_display;

static struct client_info *g_clients;

struct client_info *client_info_of(struct wl_client *client) {
    for (struct client_info *ci = g_clients; ci; ci = ci->next)
        if (ci->client == client) return ci;
    return NULL;
}

static const char *client_name(struct wl_client *client) {
    struct client_info *ci = client_info_of(client);
    return ci ? ci->name : "a program";
}

static void on_client_destroyed(struct wl_listener *l, void *data) {
    struct client_info *ci = wl_container_of(l, ci, destroy), **pp;
    droiddeck_log("program", "disconnected: %s (pid %d)", ci->name, (int)ci->pid);
    droiddeck_color_client_gone(ci->client);
    for (pp = &g_clients; *pp; pp = &(*pp)->next)
        if (*pp == ci) { *pp = ci->next; break; }
    free(ci);
}

/* libwayland's own reasons for dropping a client (a failed read or flush, an invalid object, a
 * malformed request) go through wl_log, which on Android writes to a closed stderr. */
static void wl_log_to_session(const char *fmt, va_list ap) {
    char line[512];
    vsnprintf(line, sizeof(line), fmt, ap);
    size_t n = strlen(line);
    while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
    droiddeck_log("program", "libwayland: %s", line);
}

static void log_protocol_error(void *data, enum wl_protocol_logger_type type,
                               const struct wl_protocol_logger_message *m) {
    if (type != WL_PROTOCOL_LOGGER_EVENT || m->message != &wl_display_interface.events[WL_DISPLAY_ERROR] ||
        m->arguments_count < 3) return;
    struct wl_resource *object = (struct wl_resource *)m->arguments[0].o;
    const char *message = m->arguments[2].s;
    droiddeck_log("program", "protocol error sent to %s: %s@%u error %u: %s",
                  client_name(wl_resource_get_client(m->resource)),
                  object ? wl_resource_get_class(object) : "?", object ? wl_resource_get_id(object) : 0,
                  m->arguments[1].u, message ? message : "");
}

#define CMDLINE_LIMIT (4u << 20)

/* The native loader places its computed --library-path before the Wine and desktop
 * arguments, so a fixed small prefix is not enough to authenticate the shell. */
static char *read_proc_cmdline(pid_t pid, size_t *length) {
    char path[64];
    size_t cap = 4096, len = 0;
    snprintf(path, sizeof(path), "/proc/%d/cmdline", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return NULL;
    char *buf = malloc(cap);
    if (!buf) { close(fd); return NULL; }
    for (;;) {
        if (len + 1 >= cap) {
            if (cap >= CMDLINE_LIMIT) break;
            size_t next = cap * 2;
            if (next > CMDLINE_LIMIT) next = CMDLINE_LIMIT;
            char *grown = realloc(buf, next);
            if (!grown) break;
            buf = grown;
            cap = next;
        }
        ssize_t got = read(fd, buf + len, cap - len - 1);
        if (got > 0) { len += (size_t)got; continue; }
        if (got < 0 && errno == EINTR) continue;
        break;
    }
    close(fd);
    if (!len) { free(buf); return NULL; }
    buf[len] = 0;
    *length = len;
    return buf;
}

static void on_client_created(struct wl_listener *l, void *data) {
    struct wl_client *client = data;
    struct client_info *ci = calloc(1, sizeof(*ci));
    char path[64], exe[256] = "";
    uid_t uid; gid_t gid;
    size_t n = 0;

    if (!ci) return;
    ci->client = client;
    wl_client_get_credentials(client, &ci->pid, &uid, &gid);
    snprintf(ci->name, sizeof(ci->name), "pid %d", (int)ci->pid);
    char *buf = read_proc_cmdline(ci->pid, &n);
    snprintf(path, sizeof(path), "/proc/%d/exe", (int)ci->pid);
    ssize_t en = readlink(path, exe, sizeof(exe) - 1);
    if (en > 0) exe[en] = 0;
    ci->trusted_shell = buf &&
        droiddeck_shell_identity(exe, buf, n, ci->name, sizeof(ci->name));
    const char *exe_base = strrchr(exe, '/');
    exe_base = exe_base ? exe_base + 1 : exe;
    ci->relay_peer = strcmp(exe_base, "ddwlrelay") == 0 ||
        (buf && (strstr(buf, "/ddwlrelay") || strncmp(buf, "ddwlrelay", 9) == 0));
    free(buf);
    ci->destroy.notify = on_client_destroyed;
    wl_client_add_destroy_listener(client, &ci->destroy);
    ci->next = g_clients;
    g_clients = ci;
    droiddeck_log("program", "connected over Wayland: %s (pid %d)%s", ci->name, (int)ci->pid,
                  ci->trusted_shell ? " [desktop shell]" : "");
}


enum surface_role { ROLE_NONE, ROLE_TOPLEVEL, ROLE_SUBSURFACE, ROLE_DESKTOP, ROLE_CURSOR };

#define DAMAGE_RECTS 8
struct damage_list { int32_t r[DAMAGE_RECTS][4]; int n; };

struct copy_cadence {
    int64_t start, last, period;
    unsigned samples, misses;
    int steady;
};

struct surface {
    struct copy_cadence copy_cadence;
    struct wl_resource *resource;
    struct wl_list link;

    struct wl_resource *pending_buffer;
    struct dd_frame_acquire pending_frame_acquire, frame_acquire;
    struct wl_listener pending_buffer_destroy;
    int pending_attach;
    int pending_src_set, pending_dst_set;
    float pending_src[4];
    int pending_dst[2];
    struct wl_list pending_frames;
    struct wl_list pending_feedback;


    struct vkp_image *shm_img;
    int black_fill;
    struct wl_resource *dmabuf;
    struct dmabuf_buffer *dmabuf_buf;
    struct wl_listener dmabuf_destroy;
    const void *last_dmabuf;
    int buf_w, buf_h, has_content;
    int buf_alpha;
    int opaque[4], pending_opaque[4], pending_opaque_set;
    struct damage_list damage_buf, pending_damage_buf, damage_local, pending_damage_local;
    int src_set, dst_set;
    float src[4];
    int dst[2];
    struct wl_list frames;
    struct wl_list feedback;
    int drawn;
    int64_t next_release_ns;
    int releases_pending;
    int release_pace_open;

    enum surface_role role;
    struct wl_resource *idle_buffer;
    struct wl_listener idle_buffer_destroy;
    struct surface_state *waiting;
    struct wl_event_source *waiting_source, *waiting_timer;
    int waiting_fd;
    int64_t waiting_since_ns;
    uint32_t *idle_px;
    int idle_w, idle_h;
    struct wl_resource *xdg_surface, *xdg_toplevel;
    struct wl_resource *viewport;


    int mapped;
    struct wl_list toplevel_link;
    struct wl_list input_link;
    int keep_on_top;
    int x, y, placed;
    uint32_t hwnd;

    struct surface *parent;
    struct wl_resource *subsurface;
    struct wl_list children;
    struct wl_list child_link;
    int sub_x, sub_y, sub_pending_x, sub_pending_y, sub_pending;
    int below_parent;
    int sub_desync;
    int fullscreen;
    int toplevel_committed;

    char *title;
    int announced_vulkan;
    uint32_t hdr_fmt_logged;
};

static struct wl_list g_surfaces;
static struct wl_list g_toplevels;
static struct wl_list g_input_toplevels;
static struct surface *g_desktop;
static uint32_t *g_zorder;
static size_t g_zorder_count;
static uint32_t *g_owner_zorder;
static size_t g_owner_zorder_count;
static struct wl_event_source *g_render_idle, *g_frame_timer;





static int g_dirty;
static int64_t g_dirty_since_ns;
volatile int g_render_on_commit = 1;
static int64_t g_rendered_tick_ns;
static int g_tick_spare;
static int g_scene_queues;
static int g_tick_held;
static int64_t g_hold_missed_ns;
#define HOLD_RETRY_NS 1000000000LL
#define RELEASE_PACE_DEPTH 8
#define PACE_BUFFERS 32
static struct {
    unsigned ticks, ticks_late_2ms, renders, commit_renders, null_attaches, reattaches, presented, replaced, undrawn, distinct;
    int64_t tick_late_ns, tick_late_max_ns, wait_ns, wait_max_ns;
    const void *buffers[PACE_BUFFERS];
    uint64_t game_frames_seen;
    unsigned gaps[4];
} g_pace;
static int64_t g_game_frame_ns;

static void note_game_frame_gap(void);

static void pace_note_buffer(const void *buffer) {
    for (unsigned i = 0; i < g_pace.distinct && i < PACE_BUFFERS; i++)
        if (g_pace.buffers[i] == buffer) return;
    if (g_pace.distinct < PACE_BUFFERS) g_pace.buffers[g_pace.distinct] = buffer;
    g_pace.distinct++;
}
static int64_t g_last_vsync_ns;
static int64_t g_tick_vsync_ns;
static int64_t g_refresh_ns = 16666667;
static struct wl_event_source *g_fallback_timer;
static int g_fallback_armed;

volatile int g_fps_limit;
volatile int g_release_unpaced;

volatile int g_bfi;
volatile int g_bfi_picture_hold;
static int g_bfi_running;
static unsigned g_bfi_phase;
static const char *g_bfi_blocked;
static int g_scene_layer_only;
static struct { unsigned lit, dark, failed; } g_bfi_stats;

volatile int g_hide_shell;

volatile int g_zero_copy;
static int g_zero_copy_paused;
static int g_mirror_capture;
extern volatile int g_display_buffer_driver;
extern void droiddeck_on_overlay_planes(int planes);
static int g_overlay_planes_told = -1;
static int g_overlay_retry_pending;

static void tell_overlay_planes(int64_t now) {
    static int64_t affordable_since, retry_delay;
    const int planes = (g_zero_copy && g_display_buffer_driver) ? (sc_layer_overlay_affordable() ? 1 : 0) : -1;
    if (planes != 1) affordable_since = 0;
    if (planes == g_overlay_planes_told) return;
    if (planes < 0) {
        g_overlay_retry_pending = 0;
    } else if (planes == 0) {
        retry_delay = g_overlay_retry_pending ? 60000000000LL : 2000000000LL;
    } else if (g_overlay_planes_told == 0) {
        /* Gamescope's combined image is output-sized even while the game is scaled.
         * Retrying immediately makes the two compositors alternate on every update. */
        if (!affordable_since || now < affordable_since) affordable_since = now;
        if (now - affordable_since < retry_delay) return;
        g_overlay_retry_pending = 1;
    }
    g_overlay_planes_told = planes;
    droiddeck_on_overlay_planes(planes);
}
static int g_zero_copy_fx_skip_said;

volatile int g_ubwc = 1;

volatile int g_no_render_node;

static atomic_int g_output_refresh_mhz = 60000;
static atomic_int g_output_refresh_pending;
static int g_output_announced_refresh_mhz = 60000;

volatile int g_output_w, g_output_h;
struct pending_release {
    struct wl_resource *buffer;
    struct wl_listener destroy;
    struct surface *surface;
    struct surface *held_by;
    int64_t at_ns;
    int64_t since_ns;
    uint64_t mark;   /* vkp_queue_mark */
    struct wl_list link;
};
static struct wl_list g_pending_releases;
static int g_release_timer_fd = -1;
static struct wl_event_source *g_release_source;
static int g_scene_w, g_scene_h;
static int g_desktop_w, g_desktop_h;
static unsigned g_stat_frames, g_stat_dmabuf, g_stat_shm;

static struct {
    unsigned ticks;
    unsigned scenes;
    int64_t scene_ns, scene_max_ns;
    unsigned copy_scenes;
    unsigned releases, releases_held;
    int64_t release_ns, release_max_ns;
    unsigned commit_waits, commit_wait_limits;
    int64_t commit_wait_ns, commit_wait_max_ns;
} g_perf;

static void schedule_render(void);
static void on_commit_idle(void *data);

static int64_t now_ns(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void perf_note_release(int64_t since_ns) {
    if (since_ns <= 0) return;
    int64_t d = now_ns() - since_ns;
    if (d < 0) d = 0;
    g_perf.releases++;
    g_perf.release_ns += d;
    if (d > g_perf.release_max_ns) g_perf.release_max_ns = d;
    if (d >= 1000000LL) g_perf.releases_held++;
}


/* Completion-unknown is terminal for externally owned DMA-BUF contents too.
 * Keeping a VkImage alone cannot stop the client from overwriting its backing
 * memory after wl_buffer.release. All paths (including cursors and idle roles)
 * use this gate; copied SHM buffers retain their normal release behaviour. */
static struct dmabuf_buffer *get_dmabuf(struct wl_resource *buffer);
static int buffer_release_blocked(struct wl_resource *buffer) {
    return vkp_completion_unknown() && get_dmabuf(buffer) != NULL;
}
/* Buffer tracing on a GPU that is not an Adreno (no KGSL node): every attach and release of the
 * first 400 buffer events, by wl_buffer id and the line that sent it, and any release of a buffer
 * already released and not attached again since (gamescope: "Compositor released us but we were
 * not acquired"). Off on an Adreno. */
static int g_buf_trace = -1;
static int g_buf_trace_left = 400;
static uint32_t g_released_ids[128];
static int buf_trace_on(void) {
    if (g_buf_trace < 0) g_buf_trace = access("/dev/kgsl-3d0", F_OK) != 0;
    return g_buf_trace;
}
static void buf_trace_attach(struct wl_resource *buffer) {
    if (!buffer || !buf_trace_on()) return;
    uint32_t id = wl_resource_get_id(buffer);
    for (int i = 0; i < 128; i++) if (g_released_ids[i] == id) g_released_ids[i] = 0;
    if (g_buf_trace_left > 0) { g_buf_trace_left--; droiddeck_log("buffer", "attach id %u", id); }
}
static void buf_trace_release(struct wl_resource *buffer, int line) {
    if (!buffer || !buf_trace_on()) return;
    uint32_t id = wl_resource_get_id(buffer);
    int twice = 0, slot = -1;
    for (int i = 0; i < 128; i++) {
        if (g_released_ids[i] == id) twice = 1;
        if (slot < 0 && g_released_ids[i] == 0) slot = i;
    }
    if (twice) droiddeck_log("buffer", "DOUBLE release id %u (line %d): released again without an attach", id, line);
    else if (slot >= 0) g_released_ids[slot] = id;
    if (g_buf_trace_left > 0) { g_buf_trace_left--; droiddeck_log("buffer", "release id %u (line %d)", id, line); }
}

#define send_buffer_release(b) send_buffer_release_at((b), __LINE__)
static void send_buffer_release_at(struct wl_resource *buffer, int line) {
    if (!buffer_release_blocked(buffer)) { buf_trace_release(buffer, line); wl_buffer_send_release(buffer); }
}

/* Whether a surface other than `except` is showing this buffer right now. gamescope's Wayland
 * backend moves one buffer between its planes (the game's frame goes from the window to a
 * subsurface above a black backing while a Steam notification is up): releasing it when the first
 * surface lets go handed gamescope a buffer still on screen ("Compositor released us but we were
 * not acquired"). Only the last surface to let go releases it. */
static int buffer_shown_elsewhere(struct wl_resource *buffer, const struct surface *except) {
    struct surface *o;
    if (!buffer) return 0;
    wl_list_for_each(o, &g_surfaces, link)
        if (o != except && o->dmabuf == buffer) return 1;
    return 0;
}

static void pending_release_free(struct pending_release *pr) {
    if (pr->surface && pr->surface->releases_pending > 0) pr->surface->releases_pending--;
    wl_list_remove(&pr->destroy.link);
    wl_list_remove(&pr->link);
    free(pr);
}

static void release_due_buffers(void);
static void arm_release_timer(void);

static void pending_releases_forget_surface(struct surface *s) {
    struct pending_release *pr;
    int unheld = 0;
    wl_list_for_each(pr, &g_pending_releases, link) {
        if (pr->surface == s) pr->surface = NULL;
        if (pr->held_by == s) { pr->held_by = NULL; unheld = 1; }
    }
    if (unheld) { release_due_buffers(); arm_release_timer(); }
}

static void pending_releases_cancel(struct wl_resource *buffer) {
    struct pending_release *pr, *tmp;
    wl_list_for_each_safe(pr, tmp, &g_pending_releases, link)
        if (pr->buffer == buffer) pending_release_free(pr);
}

static void pending_releases_apply(struct surface *holder) {
    struct pending_release *pr;
    int unheld = 0;
    wl_list_for_each(pr, &g_pending_releases, link)
        if (pr->held_by == holder) { pr->held_by = NULL; unheld = 1; }
    if (unheld) { release_due_buffers(); arm_release_timer(); }
}

static struct surface *sync_holder(struct surface *s) {
    struct surface *holder = NULL;
    for (int depth = 0; s && s->role == ROLE_SUBSURFACE && s->parent && depth < 8; depth++) {
        if (!s->sub_desync) holder = s->parent;
        s = s->parent;
    }
    return holder;
}

static void pending_releases_rehold(struct surface *changed) {
    struct pending_release *pr;
    int unheld = 0;
    wl_list_for_each(pr, &g_pending_releases, link) {
        if (!pr->held_by || !pr->surface) continue;
        struct surface *s = pr->surface;
        for (int depth = 0; s && s != changed && depth < 8; depth++) s = s->parent;
        if (s != changed) continue;
        pr->held_by = sync_holder(pr->surface);
        if (!pr->held_by) unheld = 1;
    }
    if (unheld) { release_due_buffers(); arm_release_timer(); }
}

static void on_pending_release_buffer_destroyed(struct wl_listener *l, void *data) {
    struct pending_release *pr = wl_container_of(l, pr, destroy);
    pending_release_free(pr);
}

static void arm_release_timer(void) {
    struct pending_release *pr;
    int64_t earliest = 0;
    if (g_release_timer_fd < 0) return;
    wl_list_for_each(pr, &g_pending_releases, link) {
        if (pr->held_by || buffer_release_blocked(pr->buffer)) continue;
        int64_t at = pr->at_ns;
        if (!vkp_queue_passed(pr->mark)) {
            const int64_t again = now_ns() + 1500000;
            if (at < again) at = again;
        }
        if (!earliest || at < earliest) earliest = at;
    }
    struct itimerspec its = {0};
    if (earliest) { its.it_value.tv_sec = earliest / 1000000000LL; its.it_value.tv_nsec = earliest % 1000000000LL; }
    timerfd_settime(g_release_timer_fd, TFD_TIMER_ABSTIME, &its, NULL);
}

static void release_due_buffers(void) {
    struct pending_release *pr, *tmp;
    int64_t now = now_ns() + 300000;
    wl_list_for_each_safe(pr, tmp, &g_pending_releases, link) {
        if (!pr->held_by && pr->at_ns <= now && !buffer_release_blocked(pr->buffer) && vkp_queue_passed(pr->mark)) {
            /* Attached again since (to its surface or another): that surface releases it later. */
            if (buffer_shown_elsewhere(pr->buffer, NULL)) {
                pending_release_free(pr);
                continue;
            }
            send_buffer_release(pr->buffer);
            perf_note_release(pr->since_ns);
            pending_release_free(pr);
        }
    }
}

static int on_release_timer(int fd, uint32_t mask, void *data) {
    uint64_t expirations;
    if (read(fd, &expirations, sizeof(expirations)) < 0 && errno != EAGAIN) return 0;
    release_due_buffers();
    wl_display_flush_clients(g_display);
    arm_release_timer();
    return 0;
}

static void describe(const struct surface *s, char *out, size_t size);

static void release_buffer(struct surface *s, struct wl_resource *buffer, int64_t since_ns, struct surface *holder) {
    /* No allocation or immediate-release fallback is allowed for a quarantined
     * DMA-BUF. Existing queued releases stay held; their timer is disarmed. */
    if (buffer_release_blocked(buffer)) return;
    const int limit = g_fps_limit;
    const int64_t interval = limit > 0 ? 1000000000LL / limit : g_refresh_ns;
    int paced = !g_release_unpaced && interval > 0 && g_release_timer_fd >= 0;
    if (paced && s->releases_pending >= RELEASE_PACE_DEPTH) {
        paced = 0;
        if (!s->release_pace_open) {
            char name[160];
            describe(s, name, sizeof(name));
            droiddeck_log("pace", "%s keeps drawing into new buffers instead of waiting for releases: "
                       "its releases beyond %d are no longer held for the frame limit", name, RELEASE_PACE_DEPTH);
            s->release_pace_open = 1;
        }
    }
    if (g_release_timer_fd < 0) vkp_queue_settle();
    const uint64_t mark = vkp_queue_mark();
    if (!paced && !holder && !mark) { send_buffer_release(buffer); perf_note_release(since_ns); return; }
    int64_t now = now_ns();
    int64_t at = now;
    if (paced) {
        int64_t latest = now + interval * (int64_t)(s->releases_pending + 1);
        at = s->next_release_ns + interval;
        if (at < now) at = now;
        if (at > latest) at = latest;
        s->next_release_ns = at;
    }
    struct pending_release *pr = calloc(1, sizeof(*pr));
    if (!pr) { vkp_queue_settle(); send_buffer_release(buffer); perf_note_release(since_ns); return; }
    pr->buffer = buffer;
    pr->surface = s;
    pr->held_by = holder;
    pr->at_ns = at;
    pr->since_ns = since_ns;
    pr->mark = mark;
    pr->destroy.notify = on_pending_release_buffer_destroyed;
    wl_resource_add_destroy_listener(buffer, &pr->destroy);
    wl_list_insert(g_pending_releases.prev, &pr->link);
    s->releases_pending++;
    arm_release_timer();
}


struct seat_pointer { struct wl_resource *ptr; struct wl_resource *focus; };
struct seat_keyboard { struct wl_resource *kb; struct wl_resource *focus; };
struct seat_touch { struct wl_resource *touch; struct wl_resource *focus; };
#define MAX_PTRS 32
#define MAX_TOUCH_POINTS 32
static struct seat_pointer g_ptrs[MAX_PTRS];
static int g_nptrs;
static struct seat_keyboard g_kbs[MAX_PTRS];
static int g_nkbs;
static uint32_t g_mods_depressed, g_mods_locked;
static uint32_t g_mod_keys_held;
static uint8_t g_keys_down[0x300 / 8];
static uint8_t g_keys_orphaned[0x300 / 8];
static int g_host_key_injecting;

#define MAX_KEY_CLIENT_HOLDS 32
struct key_client_hold {
    struct wl_client *client;
    struct wl_listener destroy;
    uint8_t down[sizeof(g_keys_down)];
};
static struct key_client_hold g_key_client_holds[MAX_KEY_CLIENT_HOLDS];

static void on_key_client_destroyed(struct wl_listener *l, void *data) {
    (void)data;
    struct key_client_hold *hold = wl_container_of(l, hold, destroy);
    for (size_t i = 0; i < sizeof(hold->down); i++) g_keys_orphaned[i] |= hold->down[i];
    hold->client = NULL;
    memset(hold->down, 0, sizeof(hold->down));
}

static void note_key_owner(struct wl_client *client, uint32_t evdev, int pressed) {
    if (evdev >= sizeof(g_keys_down) * 8) return;
    uint8_t bit = (uint8_t)(1u << (evdev & 7));
    if (!pressed) {
        for (int i = 0; i < MAX_KEY_CLIENT_HOLDS; i++) {
            if (g_key_client_holds[i].client)
                g_key_client_holds[i].down[evdev >> 3] &= (uint8_t)~bit;
        }
        return;
    }
    if (!client) return;
    g_keys_orphaned[evdev >> 3] &= (uint8_t)~bit;
    struct key_client_hold *free_slot = NULL;
    for (int i = 0; i < MAX_KEY_CLIENT_HOLDS; i++) {
        if (g_key_client_holds[i].client == client) {
            g_key_client_holds[i].down[evdev >> 3] |= bit;
            return;
        }
        if (!g_key_client_holds[i].client && !free_slot) free_slot = &g_key_client_holds[i];
    }
    if (!free_slot) {
        for (int i = 0; i < MAX_KEY_CLIENT_HOLDS; i++) {
            struct key_client_hold *hold = &g_key_client_holds[i];
            if (!hold->client) continue;
            int empty = 1;
            for (size_t b = 0; b < sizeof(hold->down); b++) {
                if (hold->down[b]) { empty = 0; break; }
            }
            if (!empty) continue;
            wl_list_remove(&hold->destroy.link);
            hold->client = NULL;
            free_slot = hold;
            break;
        }
    }
    if (!free_slot) return;
    free_slot->client = client;
    memset(free_slot->down, 0, sizeof(free_slot->down));
    free_slot->destroy.notify = on_key_client_destroyed;
    wl_client_add_destroy_listener(client, &free_slot->destroy);
    free_slot->down[evdev >> 3] |= bit;
}

static struct wl_client *key_hold_owner(uint32_t evdev) {
    if (evdev >= sizeof(g_keys_down) * 8) return NULL;
    uint8_t bit = (uint8_t)(1u << (evdev & 7));
    for (int i = 0; i < MAX_KEY_CLIENT_HOLDS; i++)
        if (g_key_client_holds[i].client && (g_key_client_holds[i].down[evdev >> 3] & bit))
            return g_key_client_holds[i].client;
    return NULL;
}

static struct seat_touch g_touches[MAX_PTRS];
static int g_ntouches;

#define CURSOR_MAX_PX (256 * 256)
static pthread_mutex_t g_cursor_lock = PTHREAD_MUTEX_INITIALIZER;
static struct surface *g_cursor_surface;
static struct surface *g_cursor_shown;
static int g_cursor_hx, g_cursor_hy;
static uint32_t g_cursor_px[CURSOR_MAX_PX];
static uint32_t g_cursor_rb[CURSOR_MAX_PX];
static int g_cursor_w, g_cursor_h;
static int g_cursor_hidden = 1;
static int g_cursor_serial;

#define CURSOR_MAX_DRAWS 2
static struct vkp_image *g_cursor_img;
static int g_cursor_img_w, g_cursor_img_h, g_cursor_img_serial = -1;
static atomic_int g_cursor_composite;
static atomic_int g_cursor_composite_want;

static void cursor_publish_shown(void) {
    pthread_mutex_lock(&g_cursor_lock);
    if (g_cursor_w > 0) { g_cursor_hidden = 0; g_cursor_serial++; }
    pthread_mutex_unlock(&g_cursor_lock);
}

static void cursor_publish_hidden(void) {
    pthread_mutex_lock(&g_cursor_lock);
    // A client that hides the cursor before ever showing one (gamescope drawing its own) must still be reported.
    if (!g_cursor_hidden || g_cursor_serial == 0) { g_cursor_hidden = 1; g_cursor_serial++; }
    pthread_mutex_unlock(&g_cursor_lock);
}

static void cursor_publish_pixels(const uint8_t *src, int w, int h, size_t stride, int hx, int hy) {
    if (w <= 0 || h <= 0 || (int64_t)w * h > CURSOR_MAX_PX) return;
    pthread_mutex_lock(&g_cursor_lock);
    for (int y = 0; y < h; y++)
        memcpy(&g_cursor_px[y * w], src + (size_t)y * stride, (size_t)w * 4);
    g_cursor_w = w; g_cursor_h = h;
    g_cursor_hx = hx; g_cursor_hy = hy;
    g_cursor_hidden = 0;
    g_cursor_serial++;
    pthread_mutex_unlock(&g_cursor_lock);
}

static void cursor_publish_shm(struct wl_shm_buffer *shm, int hx, int hy) {
    int32_t w = wl_shm_buffer_get_width(shm), h = wl_shm_buffer_get_height(shm);
    int32_t stride = wl_shm_buffer_get_stride(shm);
    if (w <= 0 || h <= 0 || (int64_t)w * h > CURSOR_MAX_PX) return;
    if ((int64_t)stride < (int64_t)w * 4) return;
    wl_shm_buffer_begin_access(shm);
    cursor_publish_pixels((const uint8_t *)wl_shm_buffer_get_data(shm), w, h, (size_t)stride, hx, hy);
    wl_shm_buffer_end_access(shm);
}

int droiddeck_cursor_serial(void) {
    return __atomic_load_n(&g_cursor_serial, __ATOMIC_RELAXED);
}

int droiddeck_cursor_snapshot(int *out, int cap) {
    int n = 0;
    pthread_mutex_lock(&g_cursor_lock);
    int need = 6 + (g_cursor_hidden ? 0 : g_cursor_w * g_cursor_h);
    if (cap >= need) {
        out[0] = g_cursor_serial; out[1] = g_cursor_hidden;
        out[2] = g_cursor_w; out[3] = g_cursor_h;
        out[4] = g_cursor_hx; out[5] = g_cursor_hy;
        if (!g_cursor_hidden)
            memcpy(out + 6, g_cursor_px, (size_t)g_cursor_w * g_cursor_h * 4);
        n = need;
    }
    pthread_mutex_unlock(&g_cursor_lock);
    return n;
}
struct active_touch { struct surface *surface; int pointer_fallback; };
static struct active_touch g_touch_points[MAX_TOUCH_POINTS];
#define PEN_IN (1 << 0)
#define PEN_TIP (1 << 1)
#define PEN_RIGHT (1 << 2)
#define PEN_MIDDLE (1 << 3)
#define PEN_BIT(button) (1 << ((button) - BTN_LEFT))
struct pen_state { int in, buttons; struct surface *grab; };
static struct pen_state g_pen;
static void touch_cancel_surface(struct surface *surface);
static struct surface *g_grab;
static void publish_query_state(void);
static struct surface *g_key_target;
static struct surface *g_ime_click;
static struct wl_resource *g_ime_target_seen;
static uint32_t g_ime_target_epoch;
static struct wl_resource *g_key_target_seen;
static uint32_t g_key_target_serial;

static void note_ime_target(void);
static void note_key_target(void);
uint32_t droiddeck_ime_target_serial(void);
static int g_input_pipe[2] = {-1, -1};
struct input_msg { int type; int p1; int p2; int p3; int p4; };
static atomic_int g_zoom_request_percent = 100;
static atomic_int g_zoom_request_pending = 0;

struct surface;
static void constraints_surface_gone(struct surface *s);
static void constraints_surface_commit(struct surface *s);
static void constraints_pointer_gone(struct wl_resource *pointer);
static void relative_pointers_pointer_gone(struct wl_resource *pointer);
static void constraints_focus_entered(struct wl_resource *target, struct wl_client *client);


void dmabuf_buffer_unref(struct dmabuf_buffer *b) {
    /* Surface/client destruction must not close the backing FDs or free the
     * imported-buffer record while a GPU read may still be pending. Retain the
     * reference without allocating a quarantine node; process exit reclaims it. */
    if (!b || vkp_completion_unknown() || --b->refs > 0) return;
    vkp_image_destroy(b->img);
    for (int i = 0; i < b->n_planes; i++)
        if (b->fd[i] >= 0) close(b->fd[i]);
    free(b);
}

static void dbuf_buffer_destroy_req(struct wl_client *c, struct wl_resource *r) {
    wl_resource_destroy(r);
}
const struct wl_buffer_interface dbuf_buffer_impl = {
    .destroy = dbuf_buffer_destroy_req,
};

static struct vkp_image *import_dmabuf(struct dmabuf_buffer *b) {
    AHardwareBuffer *ahb = ahb_swapchain_display_buffer(b);
    struct vkp_image *img = ahb ? vkp_image_from_ahb(ahb) : NULL;
    return img ? img : vkp_image_from_dmabuf(b->fd[0], b->format, b->modifier, b->width, b->height, b->stride[0],
                                             b->offset[0]);
}

static struct dmabuf_buffer *get_dmabuf(struct wl_resource *buffer) {
    if (buffer && wl_resource_instance_of(buffer, &wl_buffer_interface, &dbuf_buffer_impl))
        return wl_resource_get_user_data(buffer);
    return NULL;
}


static void surface_size(const struct surface *s, int *w, int *h) {
    if (s->dst_set) { *w = s->dst[0]; *h = s->dst[1]; }
    else if (s->src_set) { *w = (int)(s->src[2] + 0.5f); *h = (int)(s->src[3] + 0.5f); }
    else { *w = s->buf_w; *h = s->buf_h; }
}

static void describe(const struct surface *s, char *out, size_t size) {
    const struct surface *w = s;
    while (w->parent) w = w->parent;
    const char *prog = client_name(wl_resource_get_client(w->resource));
    if (w->title && *w->title) {
        /* The HUD reads the client from the suffix, so a long title gives way to it. */
        const size_t fixed = strlen(prog) + sizeof "\"\" ()";
        size_t n = strlen(w->title);
        if (n + fixed > size) {
            n = size > fixed ? size - fixed : 0;
            while (n > 0 && (w->title[n] & 0xC0) == 0x80) n--;
        }
        snprintf(out, size, "\"%.*s\" (%s)", (int)n, w->title, prog);
    } else if (w->role == ROLE_DESKTOP) snprintf(out, size, "the desktop (%s)", prog);
    else snprintf(out, size, "window %#x (%s)", w->hwnd, prog);
}

static int is_steam_client_surface(const struct surface *s) {
    const char *name = client_name(wl_resource_get_client(s->resource));
    return strcmp(name, "steam") == 0 || strstr(name, "steamwebhelper") != NULL;
}

static struct surface *toplevel_by_hwnd(uint32_t hwnd) {
    struct surface *s, *found = NULL;
    wl_list_for_each(s, &g_toplevels, toplevel_link) {
        if (s->hwnd != hwnd) continue;
        if (found) return NULL; /* ambiguous handle: never redirect an action to either surface */
        found = s;
    }
    return found;
}

static int hwnd_claimed_elsewhere(const struct surface *s, uint32_t hwnd) {
    if (!hwnd) return 0;
    struct surface *other;
    wl_list_for_each(other, &g_surfaces, link)
        if (other != s && other->hwnd == hwnd) return 1;
    return 0;
}

static void raise_kept_on_top(void);

static void apply_zorder(void) {
    for (size_t i = g_zorder_count; i-- > 0;) {
        struct surface *s = toplevel_by_hwnd(g_zorder[i]);
        if (!s) continue;
        wl_list_remove(&s->toplevel_link);
        wl_list_insert(g_toplevels.prev, &s->toplevel_link);
    }
    raise_kept_on_top();
}

static void raise_kept_on_top(void) {
    struct surface *s, *tmp, *kept[4];
    int n = 0;
    wl_list_for_each_safe(s, tmp, &g_toplevels, toplevel_link) {
        if (s->keep_on_top && n < 4) { wl_list_remove(&s->toplevel_link); kept[n++] = s; }
    }
    for (int i = 0; i < n; i++) wl_list_insert(g_toplevels.prev, &kept[i]->toplevel_link);
}

/* Input targeting follows owner-authorized order; non-owner visual stacking cannot move it. */
static void sync_input_toplevels(void) {
    struct surface *s;
    wl_list_for_each(s, &g_surfaces, link) {
        wl_list_remove(&s->input_link);
        wl_list_init(&s->input_link);
    }
    wl_list_for_each(s, &g_toplevels, toplevel_link)
        wl_list_insert(g_input_toplevels.prev, &s->input_link);
}

static void clear_owner_zorder(void) {
    free(g_owner_zorder);
    g_owner_zorder = NULL;
    g_owner_zorder_count = 0;
    /* Until a successor reports, input follows the current visual stack as in the base. */
    sync_input_toplevels();
}

static void revoke_owner_hwnd(uint32_t hwnd) {
    if (!hwnd || !g_owner_zorder_count) return;
    size_t kept = 0;
    for (size_t i = 0; i < g_owner_zorder_count; i++)
        if (g_owner_zorder[i] != hwnd) g_owner_zorder[kept++] = g_owner_zorder[i];
    g_owner_zorder_count = kept;
}

static int zorder_rank(uint32_t hwnd, size_t *rank) {
    if (!hwnd) return 0;
    for (size_t i = 0; i < g_owner_zorder_count; i++) {
        if (g_owner_zorder[i] != hwnd) continue;
        *rank = i;
        return 1;
    }
    return 0;
}

static void rebuild_input_order(void);

/* A newly mapped window joins the owner-ranked order without outranking ranked peers. */
static void insert_mapped_input(struct surface *s) {
    wl_list_remove(&s->input_link);
    wl_list_init(&s->input_link);
    wl_list_insert(g_input_toplevels.prev, &s->input_link);
    rebuild_input_order();
}

/* Rebuild input order from the owner snapshot, keeping unordered peers in prior order. */
static void rebuild_input_order(void) {
    struct wl_list unranked;
    struct surface *s, *tmp;
    wl_list_init(&unranked);
    wl_list_for_each_safe(s, tmp, &g_input_toplevels, input_link) {
        wl_list_remove(&s->input_link);
        wl_list_init(&s->input_link);
        size_t rank;
        if (zorder_rank(s->hwnd, &rank) && toplevel_by_hwnd(s->hwnd) == s) continue;
        wl_list_insert(unranked.prev, &s->input_link);
    }
    /* Unordered windows stay below owner-ranked windows, preserving their prior relative order. */
    while (!wl_list_empty(&unranked)) {
        s = wl_container_of(unranked.next, s, input_link);
        wl_list_remove(&s->input_link);
        wl_list_insert(g_input_toplevels.prev, &s->input_link);
    }
    for (size_t i = g_owner_zorder_count; i-- > 0;) {
        s = toplevel_by_hwnd(g_owner_zorder[i]);
        if (!s || !s->mapped || !wl_list_empty(&s->input_link)) continue;
        wl_list_insert(g_input_toplevels.prev, &s->input_link);
    }
}

static void map_toplevel(struct surface *s) {
    int w, h;
    if (s->mapped) return;
    s->mapped = 1;
    surface_size(s, &w, &h);
    {
        char name[160];
        describe(s, name, sizeof(name));
        droiddeck_log("window", "opened %s %dx%d at %d,%d%s", name, w, h, s->x, s->y,
                   s->placed ? "" : " (no desktop position yet)");
    }
    wl_list_insert(g_toplevels.prev, &s->toplevel_link);
    raise_kept_on_top();
    if (!g_desktop) g_key_target = s;
    apply_zorder();
    insert_mapped_input(s);
    text_input_begin_state_transition();
    note_key_target();
    /* A new window changes the live raw target; the text recipient stays where it was. */
    text_input_refresh_live_target();
    text_input_end_state_transition();
    publish_query_state();
}

static void unmap_toplevel(struct surface *s) {
    if (!s->mapped) return;
    s->mapped = 0;
    {
        char name[160];
        describe(s, name, sizeof(name));
        droiddeck_log("window", "closed %s", name);
    }
    uint32_t released_hwnd = s->hwnd;
    int unique_owner = released_hwnd && toplevel_by_hwnd(released_hwnd) == s;
    if (unique_owner) revoke_owner_hwnd(released_hwnd);
    wl_list_remove(&s->toplevel_link);
    wl_list_init(&s->toplevel_link);
    wl_list_remove(&s->input_link);
    wl_list_init(&s->input_link);
    if (g_ime_click == s) g_ime_click = NULL;
    text_input_begin_state_transition();
    rebuild_input_order();
    note_key_target();
    droiddeck_text_input_refocus();
    note_ime_target();
    text_input_end_state_transition();
}

static void drop_dmabuf(struct surface *s, int paced) {
    dd_frame_acquire_clear(&s->frame_acquire);
    if (s->dmabuf) {
        wl_list_remove(&s->dmabuf_destroy.link);
        if (buffer_shown_elsewhere(s->dmabuf, s)) {
        } else if (!ahb_swapchain_defer_release(s->dmabuf_buf, s->dmabuf, s, paced)) {
            if (paced) release_buffer(s, s->dmabuf, now_ns(), sync_holder(s));
            else { vkp_queue_settle(); send_buffer_release(s->dmabuf); }
        }
        s->dmabuf = NULL;
    }
    dmabuf_buffer_unref(s->dmabuf_buf);
    s->dmabuf_buf = NULL;
}

static void on_dmabuf_destroyed(struct wl_listener *l, void *data) {
    struct surface *s = wl_container_of(l, s, dmabuf_destroy);
    dd_frame_acquire_clear(&s->frame_acquire);
    wl_list_remove(&s->dmabuf_destroy.link);
    s->dmabuf = NULL;
}

static void on_pending_buffer_destroyed(struct wl_listener *l, void *data) {
    struct surface *s = wl_container_of(l, s, pending_buffer_destroy);
    dd_frame_acquire_clear(&s->pending_frame_acquire);
    wl_list_remove(&s->pending_buffer_destroy.link);
    wl_list_init(&s->pending_buffer_destroy.link);
    s->pending_buffer = NULL;
}

struct surface_state {
    struct dd_frame_acquire frame_acquire;
    struct wl_resource *buffer;
    struct wl_listener buffer_destroy;
    int attach;
    int src_set, dst_set, opaque_set;
    float src[4];
    int dst[2], opaque[4];
    struct damage_list damage_buf, damage_local;
    struct wl_list frames, feedback;
};

static void on_state_buffer_destroyed(struct wl_listener *l, void *data) {
    struct surface_state *st = wl_container_of(l, st, buffer_destroy);
    dd_frame_acquire_clear(&st->frame_acquire);
    wl_list_remove(&st->buffer_destroy.link);
    wl_list_init(&st->buffer_destroy.link);
    st->buffer = NULL;
    st->attach = 0;
}

static void surface_state_take(struct surface *s, struct surface_state *st) {
    st->attach = s->pending_attach;
    st->frame_acquire = s->pending_frame_acquire;
    s->pending_frame_acquire.fd_plus_one = 0;
    st->buffer = s->pending_buffer;
    wl_list_init(&st->buffer_destroy.link);
    if (st->buffer) {
        wl_list_remove(&s->pending_buffer_destroy.link);
        wl_list_init(&s->pending_buffer_destroy.link);
        st->buffer_destroy.notify = on_state_buffer_destroyed;
        wl_resource_add_destroy_listener(st->buffer, &st->buffer_destroy);
    }
    s->pending_buffer = NULL;
    s->pending_attach = 0;
    st->src_set = s->pending_src_set;
    memcpy(st->src, s->pending_src, sizeof(st->src));
    st->dst_set = s->pending_dst_set;
    memcpy(st->dst, s->pending_dst, sizeof(st->dst));
    st->opaque_set = s->pending_opaque_set;
    memcpy(st->opaque, s->pending_opaque, sizeof(st->opaque));
    s->pending_src_set = s->pending_dst_set = s->pending_opaque_set = 0;
    st->damage_buf = s->pending_damage_buf;
    st->damage_local = s->pending_damage_local;
    s->pending_damage_buf.n = s->pending_damage_local.n = 0;
    wl_list_init(&st->frames);
    wl_list_insert_list(&st->frames, &s->pending_frames);
    wl_list_init(&s->pending_frames);
    wl_list_init(&st->feedback);
    wl_list_insert_list(&st->feedback, &s->pending_feedback);
    wl_list_init(&s->pending_feedback);
}

static void fire_frames(struct wl_list *frames) {
    struct wl_resource *cb, *tmp;
    uint32_t t;
    t = droiddeck_clock_domain_now_ms();
    wl_resource_for_each_safe(cb, tmp, frames) {
        wl_callback_send_done(cb, t);
        wl_resource_destroy(cb);
    }
}

static void scene_size(int *w, int *h);
static int64_t damage_area(const struct damage_list *d, int bound_w, int bound_h);
static struct surface *g_hud_surface, *g_hud_shm;
static int64_t g_hud_shm_ns;
static int64_t g_hud_last_ns, g_hud_alive_ns;
static int g_hud_fresh;
static int g_hud_new;
#define HUD_TIMES 256
static pthread_mutex_t g_hud_times_lock = PTHREAD_MUTEX_INITIALIZER;
static float g_hud_times[HUD_TIMES];
static int64_t g_hud_times_total, g_hud_shown_ns;

static void hud_frame_shown(int64_t t) {
    const int64_t previous = g_hud_shown_ns;
    g_hud_shown_ns = t;
    if (!previous || t <= previous) return;
    pthread_mutex_lock(&g_hud_times_lock);
    g_hud_times[g_hud_times_total % HUD_TIMES] = (float)((t - previous) / 1e6);
    g_hud_times_total++;
    pthread_mutex_unlock(&g_hud_times_lock);
}

static int tree_rank(const struct surface *s, const struct surface *want, int *rank, int depth) {
    const struct surface *c;
    if (depth > 8) return 0;
    wl_list_for_each(c, &s->children, child_link)
        if (c->below_parent && tree_rank(c, want, rank, depth + 1)) return 1;
    if (s == want) return 1;
    (*rank)++;
    wl_list_for_each(c, &s->children, child_link)
        if (!c->below_parent && tree_rank(c, want, rank, depth + 1)) return 1;
    return 0;
}

static int render_rank(const struct surface *want) {
    const struct surface *s;
    int rank = 0;
    if (g_desktop && tree_rank(g_desktop, want, &rank, 0)) return rank;
    wl_list_for_each(s, &g_toplevels, toplevel_link)
        if (tree_rank(s, want, &rank, 0)) return rank;
    return -1;
}

static int below_surface(const struct surface *s, const struct surface *other) {
    const int a = render_rank(s), b = render_rank(other);
    return a >= 0 && b >= 0 && a < b;
}

int droiddeck_hud_frame_times(float *out, int len, int64_t *total) {
    pthread_mutex_lock(&g_hud_times_lock);
    *total = g_hud_times_total;
    int64_t n = *total < len ? *total : len;
    if (n > HUD_TIMES) n = HUD_TIMES;
    for (int64_t i = 0; i < n; i++) out[i] = g_hud_times[(*total - n + i) % HUD_TIMES];
    pthread_mutex_unlock(&g_hud_times_lock);
    return (int)n;
}
static uint64_t g_game_frames;
extern void droiddeck_on_game_surface(const char *window, const char *gpu);
extern void droiddeck_on_game_frame(void);
extern void droiddeck_on_compositor_frame(void);
extern void droiddeck_on_content_rate(int fps);
static int64_t g_cadence_ns;
static int64_t g_cadence_frames;
static int g_content_fps;
static int g_framegen_layer_said;
static int g_framegen_layer;
extern void droiddeck_on_game_program(int pid, const char *program);

static struct vkp_image *shm_image_for(struct vkp_image *old, int w, int h) {
    if (old && vkp_image_width(old) == w && vkp_image_height(old) == h && vkp_image_mapped(old)) return old;
    if (old && (vkp_image_width(old) != w || vkp_image_height(old) != h)) {
        vkp_image_destroy(old);
        old = NULL;
    }
    struct vkp_image *fresh = vkp_image_create_shm(w, h);
    if (fresh) {
        if (old) vkp_image_destroy(old);
        return fresh;
    }
    return old;
}

static void take_shm(struct surface *s, struct wl_shm_buffer *shm, struct wl_resource *buffer) {
    int32_t w = wl_shm_buffer_get_width(shm), h = wl_shm_buffer_get_height(shm);
    int32_t stride = wl_shm_buffer_get_stride(shm);

    s->shm_img = shm_image_for(s->shm_img, w, h);
    if (s->shm_img) {
        wl_shm_buffer_begin_access(shm);
        vkp_image_upload_shm(s->shm_img, wl_shm_buffer_get_data(shm), stride);
        wl_shm_buffer_end_access(shm);
    }
    send_buffer_release(buffer);
    s->buf_w = w;
    s->buf_h = h;
    s->buf_alpha = wl_shm_buffer_get_format(shm) == WL_SHM_FORMAT_ARGB8888;
    s->black_fill = 0;
    s->has_content = s->shm_img != NULL;
    g_stat_shm++;
    struct client_info *ci = client_info_of(wl_resource_get_client(s->resource));
    if (ci && ci->asked_feedback) ci->shm_frames++;
    int local_w, local_h;
    surface_size(s, &local_w, &local_h);
    const double region = s->src_set ? (double)s->src[2] * s->src[3] : (double)w * h;
    const int64_t local_max = damage_area(&s->damage_local, local_w, local_h);
    const int64_t local = local_w > 0 && local_h > 0
        ? (int64_t)((double)local_max * region / ((double)local_w * local_h)) : local_max;
    const int64_t buffer_max = damage_area(&s->damage_buf, w, h);
    const int64_t area = (int64_t)w * h;
    int64_t damaged = buffer_max > local ? buffer_max : local;
    if (damaged > area) damaged = area;
    const int64_t now = now_ns();
    if (damaged * 16 >= area && (!g_hud_surface || now - g_hud_last_ns > 1000000000LL) &&
        (s == g_hud_shm || !g_hud_shm || now - g_hud_shm_ns > 1000000000LL)) {
        const struct surface *top = s;
        int scene_w, scene_h, top_w, top_h, depth = 0;
        while (top->parent && depth++ < 8) top = top->parent;
        scene_size(&scene_w, &scene_h);
        surface_size(top, &top_w, &top_h);
        int64_t shown = (int64_t)local_w * local_h;
        if ((int64_t)top_w * top_h > shown) shown = (int64_t)top_w * top_h;
        if (top->role == ROLE_TOPLEVEL && top->mapped && shown * 2 >= (int64_t)scene_w * scene_h) {
            g_hud_shm = s;
            g_hud_shm_ns = now;
            g_hud_new = 1;
        }
    }
    if (s == g_hud_shm && (!g_hud_surface || now_ns() - g_hud_last_ns > 1000000000LL))
        droiddeck_on_compositor_frame();
}

static void take_pixel(struct surface *s, const uint8_t bgra[4], struct wl_resource *buffer) {
    s->shm_img = shm_image_for(s->shm_img, 1, 1);
    if (s->shm_img) vkp_image_upload_shm(s->shm_img, bgra, 4);
    send_buffer_release(buffer);
    s->buf_w = 1;
    s->buf_h = 1;
    s->buf_alpha = bgra[3] != 0xff;
    s->black_fill = !bgra[0] && !bgra[1] && !bgra[2] && bgra[3] == 0xff;
    s->has_content = s->shm_img != NULL;
}

static void take_dmabuf(struct surface *s, struct dmabuf_buffer *b, struct wl_resource *buffer) {
    const int repeat = s->dmabuf == buffer && s->dmabuf_buf == b;
    if (!repeat) {
        if (!s->dmabuf && s->last_dmabuf == buffer) g_pace.reattaches++;
        s->last_dmabuf = buffer;
        pace_note_buffer(buffer);
        drop_dmabuf(s, 1);
        pending_releases_cancel(buffer);
        s->dmabuf = buffer;
        s->dmabuf_buf = b;
        b->refs++;
        s->dmabuf_destroy.notify = on_dmabuf_destroyed;
        wl_resource_add_destroy_listener(buffer, &s->dmabuf_destroy);
    }
    if (!b->img && !b->import_failed && b->n_planes >= 1) {
        b->img = import_dmabuf(b);
        if (b->img && g_zero_copy) sc_layer_probe_dmabuf_fd(b->fd[0]);
        if (!b->img) {
            b->import_failed = 1;
            WLOGE("dmabuf import failed (%dx%d fmt=0x%08x mod=0x%llx)", b->width, b->height,
                  b->format, (unsigned long long)b->modifier);
        }
    }
    if (s->shm_img) { vkp_image_destroy(s->shm_img); s->shm_img = NULL; }
    if (s->announced_vulkan && s->buf_w && s->buf_h &&
        (s->buf_w != b->width || s->buf_h != b->height)) {
        char name[160];
        describe(s, name, sizeof(name));
        droiddeck_log("vulkan", "%s changed its frame size: %dx%d -> %dx%d", name,
                   s->buf_w, s->buf_h, b->width, b->height);
    }
    s->buf_w = b->width;
    s->buf_h = b->height;
    s->buf_alpha = (b->format & 0xff) == 'A';
    s->has_content = b->img != NULL;
    if (!repeat) g_stat_dmabuf++;
    const int announced_now = !s->announced_vulkan;
    if (!s->announced_vulkan) {
        char name[160];
        s->announced_vulkan = 1;
        describe(s, name, sizeof(name));
        if (b->img)
            droiddeck_log("vulkan", "%s is presenting GPU frames through Wayland: %dx%d, format %c%c%c%c, %s (%s)",
                       name, b->width, b->height, b->format & 0xff, (b->format >> 8) & 0xff,
                       (b->format >> 16) & 0xff, (b->format >> 24) & 0xff,
                       vkp_modifier_name(b->modifier),
                       ahb_swapchain_has_ahb(b) ? "gralloc buffers: can go on the display layer without a copy"
                                                : "dma-buf: copied into the screen swapchain");
        else if (ahb_swapchain_has_ahb(b))
            droiddeck_log("vulkan", "%s is presenting GPU frames through Wayland: %dx%d on its own display layer only "
                       "(gralloc buffers the compositor cannot import for the copy path)",
                       name, b->width, b->height);
        else
            droiddeck_log("error", "could not import GPU frames from %s (%dx%d, modifier %#llx)",
                       name, b->width, b->height, (unsigned long long)b->modifier);
    }
    if (s != g_hud_surface && !is_steam_client_surface(s) &&
        (b->img || ahb_swapchain_has_ahb(b)) &&
        (!g_hud_surface || now_ns() - g_hud_alive_ns > 1000000000LL || (!repeat && below_surface(s, g_hud_surface)) ||
         (announced_now && !below_surface(g_hud_surface, s) &&
          (int64_t)b->width * b->height >= (int64_t)g_hud_surface->buf_w * g_hud_surface->buf_h))) {
        char name[160];
        describe(s, name, sizeof(name));
        g_hud_surface = s;
        droiddeck_on_game_surface(name, vkp_gpu_name());
        struct client_info *ci = client_info_of(wl_resource_get_client(s->resource));
        if (ci) droiddeck_on_game_program((int)ci->pid, strncmp(ci->name, "pid ", 4) ? ci->name : "");
    }
    if (b->format != s->hdr_fmt_logged && droiddeck_color_hdr_open()) {
        char name[160];
        uint32_t af = ahb_swapchain_ahb_format(b);
        int ten = b->format == FOURCC('A', 'B', '3', '0') || b->format == FOURCC('X', 'B', '3', '0');
        describe(s, name, sizeof(name));
        droiddeck_log("color", "%s presents %dx%d buffers in %c%c%c%c (%s), %s%s%s; %s", name, b->width, b->height,
                   b->format & 0xff, (b->format >> 8) & 0xff, (b->format >> 16) & 0xff, (b->format >> 24) & 0xff,
                   ten ? "10-bit A2B10G10R10" : "8-bit", vkp_modifier_name(b->modifier),
                   af ? ", gralloc " : ", no gralloc buffer (copy path only)", af ? droiddeck_ahb_format_name(af) : "",
                   b->img ? "the compositor imported it"
                          : af ? "the compositor's driver could NOT import it (display layer only, fullscreen)"
                               : "the compositor's driver could NOT import it (nothing can show it)");
        s->hdr_fmt_logged = b->format;
    }
    if (s == g_hud_surface && !is_steam_client_surface(s)) {
        g_hud_alive_ns = now_ns();
        if (!repeat) { g_hud_last_ns = g_hud_alive_ns; g_hud_fresh = 1; g_hud_new = 1; g_game_frames++; note_game_frame_gap(); droiddeck_on_game_frame(); }
    } else if (is_steam_client_surface(s) && !repeat &&
               (!g_hud_surface || now_ns() - g_hud_alive_ns > 1000000000LL)) {
        droiddeck_on_compositor_frame();
    }
}

static uint32_t nominal_refresh_ns(void);

static void track_copy_cadence(struct copy_cadence *c, int64_t now, int64_t period) {
    const int64_t gap = now - c->last;
    if (!c->last || period != c->period || gap <= 0 || gap >= 250000000LL) {
        *c = (struct copy_cadence){.start = now, .last = now, .period = period};
        return;
    }
    c->last = now;
    /* Once locked, count a miss only if the interval rounds to a different tick count. */
    const int64_t tolerance = c->steady ? period / 2 : period / 4;
    if (llabs(gap - 2 * period) > tolerance) c->misses++;
    if (c->misses >= 8) c->steady = 0;
    if (++c->samples < 32) return;
    const int64_t drift = llabs(now - c->start - 2 * period * c->samples);
    if (c->misses <= 2 && drift <= period) c->steady = 1;
    if (drift > 2 * period) c->steady = 0;
    c->start = now;
    c->samples = c->misses = 0;
}

static void note_game_frame_gap(void) {
    const int64_t now = now_ns();
    track_copy_cadence(&g_hud_surface->copy_cadence, now, nominal_refresh_ns());
    if (g_game_frame_ns && g_refresh_ns > 0) {
        const int64_t gap = (now - g_game_frame_ns + g_refresh_ns / 2) / g_refresh_ns;
        g_pace.gaps[gap < 1 ? 0 : gap > 4 ? 3 : gap - 1]++;
    }
    if (g_game_frame_ns && now - g_game_frame_ns >= 1000000000LL) { g_cadence_ns = 0; g_cadence_frames = 0; }
    g_game_frame_ns = now;
    if (!g_cadence_ns) g_cadence_ns = now;
    g_cadence_frames++;
    if (now - g_cadence_ns >= 1000000000LL) {
        g_content_fps = (int)((g_cadence_frames * 1000000000LL + (now - g_cadence_ns) / 2) / (now - g_cadence_ns));
        droiddeck_on_content_rate(g_content_fps);
        g_cadence_ns = now;
        g_cadence_frames = 0;
    }
}

uint64_t droiddeck_game_frames(void) { return g_game_frames; }

struct dmabuf_buffer *droiddeck_dmabuf_from_resource(struct wl_resource *buffer) { return get_dmabuf(buffer); }
int droiddeck_dmabuf_fd(const struct dmabuf_buffer *b) { return b && b->n_planes > 0 ? b->fd[0] : -1; }
void droiddeck_dmabuf_size(const struct dmabuf_buffer *b, int *w, int *h) { *w = b->width; *h = b->height; }
void **droiddeck_dmabuf_ahb_slot(struct dmabuf_buffer *b) { return &b->ahb_state; }
void droiddeck_dmabuf_ref(struct dmabuf_buffer *b) { b->refs++; }
void droiddeck_dmabuf_unref(struct dmabuf_buffer *b) { dmabuf_buffer_unref(b); }
void droiddeck_release_buffer(struct surface *s, struct wl_resource *buffer, int paced, int64_t since_ns) {
    if (buffer_release_blocked(buffer)) return;
    if (paced && s) release_buffer(s, buffer, since_ns, NULL);
    else { vkp_queue_settle(); send_buffer_release(buffer); perf_note_release(since_ns); }
}
void droiddeck_surface_describe(const struct surface *s, char *out, size_t size) { describe(s, out, size); }
const struct droiddeck_color *droiddeck_surface_color(const struct surface *s) {
    return s ? droiddeck_color_of(s->resource) : NULL;
}


static void surface_destroy(struct wl_client *c, struct wl_resource *r) {
    wl_resource_destroy(r);
}
static void surface_attach(struct wl_client *c, struct wl_resource *r,
                           struct wl_resource *buffer, int32_t x, int32_t y) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s->pending_buffer) wl_list_remove(&s->pending_buffer_destroy.link);
    wl_list_init(&s->pending_buffer_destroy.link);
    s->pending_buffer = buffer;
    dd_frame_acquire_clear(&s->pending_frame_acquire);
    s->pending_attach = 1;
    if (buffer) {
        s->pending_buffer_destroy.notify = on_pending_buffer_destroyed;
        wl_resource_add_destroy_listener(buffer, &s->pending_buffer_destroy);
    }
}
static int64_t rect_area(const int32_t *r, int bound_w, int bound_h) {
    int64_t x0 = r[0], y0 = r[1], x1 = (int64_t)r[0] + r[2], y1 = (int64_t)r[1] + r[3];
    if (bound_w > 0 && bound_h > 0) {
        if (x0 < 0) x0 = 0;
        if (y0 < 0) y0 = 0;
        if (x1 > bound_w) x1 = bound_w;
        if (y1 > bound_h) y1 = bound_h;
    }
    if (x1 <= x0 || y1 <= y0) return 0;
    const int64_t w = x1 - x0, h = y1 - y0;
    return (w < 65536 ? w : 65536) * (h < 65536 ? h : 65536);
}
static void note_damage(struct damage_list *d, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (w <= 0 || h <= 0) return;
    const int32_t rect[4] = { x, y, w, h };
    int slot = d->n;
    if (slot == DAMAGE_RECTS) {
        slot = 0;
        for (int i = 1; i < DAMAGE_RECTS; i++)
            if (rect_area(d->r[i], 0, 0) < rect_area(d->r[slot], 0, 0)) slot = i;
        if (rect_area(rect, 0, 0) <= rect_area(d->r[slot], 0, 0)) return;
    } else {
        d->n++;
    }
    memcpy(d->r[slot], rect, sizeof(rect));
}
static int64_t damage_area(const struct damage_list *d, int bound_w, int bound_h) {
    int64_t max = 0;
    for (int i = 0; i < d->n; i++) {
        const int64_t area = rect_area(d->r[i], bound_w, bound_h);
        if (area > max) max = area;
    }
    return max;
}
static void surface_damage(struct wl_client *c, struct wl_resource *r,
                           int32_t x, int32_t y, int32_t w, int32_t h) {
    struct surface *s = wl_resource_get_user_data(r);
    note_damage(&s->pending_damage_local, x, y, w, h);
}
static void frame_callback_destroy(struct wl_resource *r) {
    wl_list_remove(wl_resource_get_link(r));
}

static void feedback_resource_destroy(struct wl_resource *r) {
    wl_list_remove(wl_resource_get_link(r));
}

static unsigned feedback_discard_all(struct wl_list *list) {
    struct wl_resource *fb, *tmp;
    unsigned n = 0;
    wl_resource_for_each_safe(fb, tmp, list) {
        wp_presentation_feedback_send_discarded(fb);
        wl_resource_destroy(fb);
        n++;
    }
    return n;
}

static uint32_t nominal_refresh_ns(void) {
    int mhz = atomic_load(&g_output_refresh_mhz);
    if (mhz <= 0) mhz = 60000;
    return (uint32_t)(1000000000000LL / (int64_t)mhz);
}

static uint32_t feedback_refresh_ns(void) {
    const int limit = g_fps_limit;
    const uint32_t panel = nominal_refresh_ns();
    if (limit <= 0 || g_release_unpaced) return panel;
    const uint32_t paced = (uint32_t)(1000000000LL / limit);
    return paced > panel ? paced : panel;
}

static int64_t presented_ns(int64_t render_ns) {
    int64_t tick = g_tick_vsync_ns;
    int64_t refresh = (int64_t)nominal_refresh_ns();
    if (!tick || render_ns - g_last_vsync_ns > refresh)
        return render_ns;
    int64_t delta = render_ns - tick;
    if (delta > refresh || -delta > refresh)
        return render_ns;
    return tick;
}

static void feedback_present_all(struct wl_list *list, int64_t t) {
    struct wl_resource *fb, *tmp;
    t = droiddeck_clock_domain_adjust_ns(t);
    uint64_t sec = (uint64_t)(t / 1000000000LL);
    uint32_t nsec = (uint32_t)(t % 1000000000LL);
    wl_resource_for_each_safe(fb, tmp, list) {
        wp_presentation_feedback_send_presented(fb, (uint32_t)(sec >> 32), (uint32_t)sec, nsec,
                                                feedback_refresh_ns(), 0, 0,
                                                WP_PRESENTATION_FEEDBACK_KIND_VSYNC);
        wl_resource_destroy(fb);
        g_pace.presented++;
    }
}

static void presentation_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void presentation_feedback(struct wl_client *c, struct wl_resource *r,
                                  struct wl_resource *surface, uint32_t id) {
    struct surface *s = wl_resource_get_user_data(surface);
    struct wl_resource *fb = wl_resource_create(c, &wp_presentation_feedback_interface,
                                                wl_resource_get_version(r), id);
    if (!fb) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(fb, NULL, NULL, feedback_resource_destroy);
    if (!s) { wp_presentation_feedback_send_discarded(fb); wl_resource_destroy(fb); return; }
    wl_list_insert(s->pending_feedback.prev, wl_resource_get_link(fb));
}
static const struct wp_presentation_interface presentation_impl = {
    .destroy = presentation_destroy,
    .feedback = presentation_feedback,
};
static void bind_presentation(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wp_presentation_interface, ver, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &presentation_impl, NULL, NULL);
    wp_presentation_send_clock_id(r, CLOCK_MONOTONIC);
}
static void surface_frame(struct wl_client *c, struct wl_resource *r, uint32_t cb) {
    struct surface *s = wl_resource_get_user_data(r);
    struct wl_resource *callback = wl_resource_create(c, &wl_callback_interface, 1, cb);
    if (!callback) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(callback, NULL, NULL, frame_callback_destroy);
    wl_list_insert(s->pending_frames.prev, wl_resource_get_link(callback));
}
struct region { int set, exact; int x, y, w, h; };

static void surface_set_opaque(struct wl_client *c, struct wl_resource *r,
                               struct wl_resource *region) {
    struct surface *s = wl_resource_get_user_data(r);
    struct region *rg = region ? wl_resource_get_user_data(region) : NULL;
    memset(s->pending_opaque, 0, sizeof(s->pending_opaque));
    s->pending_opaque_set = 1;
    if (rg && rg->set && rg->exact) {
        s->pending_opaque[0] = rg->x;
        s->pending_opaque[1] = rg->y;
        s->pending_opaque[2] = rg->w;
        s->pending_opaque[3] = rg->h;
    }
    struct client_info *ci = client_info_of(c);
    if (ci) ci->declares_opaque = 1;
}
static void surface_set_input(struct wl_client *c, struct wl_resource *r,
                              struct wl_resource *region) {}

static void send_toplevel_configure(struct surface *s);

static void cursor_publish_buffer(struct surface *s, struct wl_resource *buffer) {
    struct dmabuf_buffer *db = get_dmabuf(buffer);
    struct wl_shm_buffer *shm = db ? NULL : wl_shm_buffer_get(buffer);
    if (shm) {
        cursor_publish_shm(shm, g_cursor_hx, g_cursor_hy);
    } else if (db && db->n_planes >= 1 && db->width > 0 && db->height > 0 &&
               (int64_t)db->width * db->height <= CURSOR_MAX_PX) {
        if (!db->img && !db->import_failed) {
            db->img = import_dmabuf(db);
            if (!db->img) db->import_failed = 1;
        }
        if (!db->img) return;
        struct pollfd p = {.fd = db->fd[0], .events = POLLIN};
        int r;
        do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);
        if (vkp_image_readback(db->img, g_cursor_rb, CURSOR_MAX_PX) != 0) return;
        const int row = vkp_image_width(db->img);
        cursor_publish_pixels((const uint8_t *)g_cursor_rb, db->width, db->height,
                              (size_t)(row > db->width ? row : db->width) * 4, g_cursor_hx, g_cursor_hy);
    } else {
        return;
    }
    g_cursor_shown = s;
}

static void surface_forget_idle_px(struct surface *s) {
    free(s->idle_px);
    s->idle_px = NULL;
    s->idle_w = s->idle_h = 0;
}

static void on_idle_buffer_destroyed(struct wl_listener *l, void *data) {
    struct surface *s = wl_container_of(l, s, idle_buffer_destroy);
    struct wl_shm_buffer *shm = wl_shm_buffer_get(s->idle_buffer);
    if (shm) {
        int32_t w = wl_shm_buffer_get_width(shm), h = wl_shm_buffer_get_height(shm);
        int32_t stride = wl_shm_buffer_get_stride(shm);
        uint32_t *px = w > 0 && h > 0 && (int64_t)w * h <= CURSOR_MAX_PX && (int64_t)stride >= (int64_t)w * 4
            ? realloc(s->idle_px, (size_t)w * h * 4) : NULL;
        if (px) {
            wl_shm_buffer_begin_access(shm);
            const uint8_t *src = wl_shm_buffer_get_data(shm);
            for (int y = 0; y < h; y++) memcpy(&px[(size_t)y * w], src + (size_t)y * stride, (size_t)w * 4);
            wl_shm_buffer_end_access(shm);
            s->idle_px = px;
            s->idle_w = w;
            s->idle_h = h;
        }
    }
    wl_list_remove(&s->idle_buffer_destroy.link);
    wl_list_init(&s->idle_buffer_destroy.link);
    s->idle_buffer = NULL;
}

static void surface_hold_idle(struct surface *s, struct wl_resource *buffer) {
    struct dmabuf_buffer *db = get_dmabuf(buffer);
    struct wl_shm_buffer *shm = db ? NULL : wl_shm_buffer_get(buffer);
    int64_t px = db ? (int64_t)db->width * db->height
               : shm ? (int64_t)wl_shm_buffer_get_width(shm) * wl_shm_buffer_get_height(shm) : 0;
    if (px <= 0 || px > CURSOR_MAX_PX) { send_buffer_release(buffer); return; }
    s->idle_buffer = buffer;
    s->idle_buffer_destroy.notify = on_idle_buffer_destroyed;
    wl_resource_add_destroy_listener(buffer, &s->idle_buffer_destroy);
}

static struct wl_resource *surface_take_idle(struct surface *s) {
    struct wl_resource *buffer = s->idle_buffer;
    if (!buffer) return NULL;
    wl_list_remove(&s->idle_buffer_destroy.link);
    wl_list_init(&s->idle_buffer_destroy.link);
    s->idle_buffer = NULL;
    return buffer;
}

static void surface_drop_idle(struct surface *s) {
    surface_forget_idle_px(s);
    struct wl_resource *buffer = surface_take_idle(s);
    if (buffer) send_buffer_release(buffer);
}

static void surface_state_apply(struct surface *s, struct surface_state *st) {
    struct surface *child;

    if (st->src_set) {
        s->src_set = st->src[2] > 0;
        memcpy(s->src, st->src, sizeof(s->src));
    }
    if (st->dst_set) {
        s->dst_set = st->dst[0] > 0;
        memcpy(s->dst, st->dst, sizeof(s->dst));
    }
    if (st->opaque_set) memcpy(s->opaque, st->opaque, sizeof(s->opaque));

    s->damage_buf = st->damage_buf;
    s->damage_local = st->damage_local;
    if (st->attach) {
        struct wl_resource *buffer = st->buffer;
        struct dmabuf_buffer *db = get_dmabuf(buffer);
        struct wl_shm_buffer *shm = buffer && !db ? wl_shm_buffer_get(buffer) : NULL;
        uint8_t pixel[4];

        g_pace.replaced += feedback_discard_all(&s->feedback);
        if (!buffer) g_pace.null_attaches++;
        else if (!db) s->last_dmabuf = NULL;

        wl_list_remove(&st->buffer_destroy.link);
        wl_list_init(&st->buffer_destroy.link);
        st->buffer = NULL;
        st->attach = 0;

        surface_drop_idle(s);
        buf_trace_attach(buffer);
        dd_frame_acquire_clear(&s->frame_acquire);
        if (s->role == ROLE_CURSOR) {
            if (!buffer) {
                cursor_publish_hidden();
            } else {
                cursor_publish_buffer(s, buffer);
                send_buffer_release(buffer);
            }
        } else if (s->role == ROLE_NONE) {
            if (buffer) surface_hold_idle(s, buffer);
        } else if (db) {
            take_dmabuf(s, db, buffer);
            s->frame_acquire = st->frame_acquire;
            st->frame_acquire.fd_plus_one = 0;
        } else if (shm) {
            drop_dmabuf(s, 1);
            take_shm(s, shm, buffer);
        } else if (single_pixel_buffer_get(buffer, pixel)) {
            drop_dmabuf(s, 1);
            take_pixel(s, pixel, buffer);
        } else {
            drop_dmabuf(s, 1);
            s->has_content = 0;
            if (buffer) send_buffer_release(buffer);
        }
    }
    dd_frame_acquire_clear(&st->frame_acquire);
    pending_releases_apply(s);

    wl_list_for_each(child, &s->children, child_link) {
        if (child->sub_pending) {
            child->sub_x = child->sub_pending_x;
            child->sub_y = child->sub_pending_y;
            child->sub_pending = 0;
        }
    }

    wl_list_insert_list(s->frames.prev, &st->frames);
    wl_list_init(&st->frames);
    wl_list_insert_list(s->feedback.prev, &st->feedback);
    wl_list_init(&st->feedback);
    constraints_surface_commit(s);
    droiddeck_color_commit(s->resource);

    if (s->role == ROLE_TOPLEVEL && s->xdg_toplevel) {
        if (s->has_content) map_toplevel(s);
        else unmap_toplevel(s);
    }
    schedule_render();
}

#define COMMIT_WAIT_LIMIT_MS 1000

static struct surface *g_zero_copy_shown, *g_unwaited;

static int state_unfinished_fd(const struct surface *s, const struct surface_state *st, int *unwaited) {
    struct dmabuf_buffer *db = st->attach ? get_dmabuf(st->buffer) : NULL;
    int fd = -1;
    *unwaited = 0;
    for (int i = 0; db && fd < 0 && i < db->n_planes; i++) {
        if (db->fd[i] < 0) continue;
        struct pollfd p = {.fd = db->fd[i], .events = POLLIN};
        int r;
        do { r = poll(&p, 1, 0); } while (r < 0 && errno == EINTR);
        if (r == 0) fd = db->fd[i];
    }
    if (fd >= 0 && s == g_zero_copy_shown && ahb_swapchain_has_ahb(db)) {
        *unwaited = 1;
        return -1;
    }
    return fd;
}

static void settle_unwaited(void) {
    struct surface *s = g_unwaited;
    if (!s) return;
    g_unwaited = NULL;
    struct dmabuf_buffer *db = s->dmabuf_buf;
    const int64_t deadline = now_ns() + 100000000LL;
    for (int i = 0; db && i < db->n_planes; i++) {
        if (db->fd[i] < 0) continue;
        struct pollfd p = {.fd = db->fd[i], .events = POLLIN};
        for (;;) {
            const int64_t left = deadline - now_ns();
            const int r = poll(&p, 1, left > 0 ? (int)((left + 999999) / 1000000) : 0);
            if (r >= 0 || errno != EINTR || left <= 0) break;
        }
    }
}

static void surface_state_discard(struct surface_state *st) {
    dd_frame_acquire_clear(&st->frame_acquire);
    struct wl_resource *cb, *tmp;
    wl_list_remove(&st->buffer_destroy.link);
    wl_resource_for_each_safe(cb, tmp, &st->frames) wl_resource_destroy(cb);
    feedback_discard_all(&st->feedback);
    free(st);
}

static void surface_state_merge(struct surface_state *older, struct surface_state *newer) {
    if (older->attach && !newer->attach) {
        newer->attach = 1;
        newer->buffer = older->buffer;
        newer->frame_acquire = older->frame_acquire;
        older->frame_acquire.fd_plus_one = 0;
        wl_list_remove(&older->buffer_destroy.link);
        wl_list_init(&older->buffer_destroy.link);
        if (newer->buffer) {
            newer->buffer_destroy.notify = on_state_buffer_destroyed;
            wl_resource_add_destroy_listener(newer->buffer, &newer->buffer_destroy);
        }
        wl_list_insert_list(&newer->feedback, &older->feedback);
        wl_list_init(&older->feedback);
    } else if (older->attach) {
        if (older->buffer && older->buffer != newer->buffer) send_buffer_release(older->buffer);
        g_pace.replaced += feedback_discard_all(&older->feedback);
    }
    if (older->src_set && !newer->src_set) {
        newer->src_set = 1;
        memcpy(newer->src, older->src, sizeof(newer->src));
    }
    if (older->dst_set && !newer->dst_set) {
        newer->dst_set = 1;
        memcpy(newer->dst, older->dst, sizeof(newer->dst));
    }
    if (older->opaque_set && !newer->opaque_set) {
        newer->opaque_set = 1;
        memcpy(newer->opaque, older->opaque, sizeof(newer->opaque));
    }
    for (int i = 0; i < older->damage_buf.n; i++)
        note_damage(&newer->damage_buf, older->damage_buf.r[i][0], older->damage_buf.r[i][1],
                    older->damage_buf.r[i][2], older->damage_buf.r[i][3]);
    for (int i = 0; i < older->damage_local.n; i++)
        note_damage(&newer->damage_local, older->damage_local.r[i][0], older->damage_local.r[i][1],
                    older->damage_local.r[i][2], older->damage_local.r[i][3]);
    wl_list_insert_list(&newer->frames, &older->frames);
    wl_list_init(&older->frames);
    surface_state_discard(older);
}

static void surface_wait_stop(struct surface *s) {
    if (s->waiting_source) wl_event_source_remove(s->waiting_source);
    if (s->waiting_timer) wl_event_source_remove(s->waiting_timer);
    if (s->waiting_fd >= 0) close(s->waiting_fd);
    s->waiting_source = s->waiting_timer = NULL;
    s->waiting_fd = -1;
}

static void surface_wait_end(struct surface *s, int over_limit) {
    struct surface_state *st = s->waiting;
    if (!st) return;
    surface_wait_stop(s);
    s->waiting = NULL;
    const int64_t waited = now_ns() - s->waiting_since_ns;
    g_perf.commit_waits++;
    g_perf.commit_wait_ns += waited;
    if (waited > g_perf.commit_wait_max_ns) g_perf.commit_wait_max_ns = waited;
    if (over_limit) g_perf.commit_wait_limits++;
    if (st->attach && g_unwaited == s) g_unwaited = NULL;
    surface_state_apply(s, st);
    free(st);
}

static int on_commit_ready(int fd, uint32_t mask, void *data) {
    surface_wait_end(data, 0);
    return 0;
}

static int on_commit_wait_limit(void *data) {
    static int said;
    if (!said) {
        said = 1;
        droiddeck_log("compositor", "a client's GPU writes ran past %d ms; its frame is shown as it is", COMMIT_WAIT_LIMIT_MS);
    }
    surface_wait_end(data, 1);
    return 0;
}

static int surface_wait_start(struct surface *s, int fd, int timeout_ms) {
    struct wl_event_loop *loop = wl_display_get_event_loop(g_display);
    s->waiting_fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (s->waiting_fd >= 0) {
        s->waiting_source = wl_event_loop_add_fd(loop, s->waiting_fd, WL_EVENT_READABLE, on_commit_ready, s);
        s->waiting_timer = wl_event_loop_add_timer(loop, on_commit_wait_limit, s);
    }
    if (!s->waiting_source || !s->waiting_timer ||
        wl_event_source_timer_update(s->waiting_timer, timeout_ms) != 0) {
        surface_wait_stop(s);
        return -1;
    }
    return 0;
}

static void surface_commit(struct wl_client *c, struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);

    if (s->xdg_toplevel && !s->toplevel_committed) {
        s->toplevel_committed = 1;
        send_toplevel_configure(s);
    }
    struct surface_state *st = calloc(1, sizeof(*st));
    if (!st) {
        struct surface_state now;
        surface_state_take(s, &now);
        surface_state_apply(s, &now);
        return;
    }
    surface_state_take(s, st);
    const int was_waiting = s->waiting != NULL;
    if (was_waiting) {
        surface_wait_stop(s);
        surface_state_merge(s->waiting, st);
        s->waiting = NULL;
    }
    int unwaited;
    const int fd = state_unfinished_fd(s, st, &unwaited);
    if (!was_waiting) s->waiting_since_ns = now_ns();
    const int64_t left_ms = COMMIT_WAIT_LIMIT_MS - (now_ns() - s->waiting_since_ns) / 1000000;
    if (fd >= 0 && left_ms > 0 && surface_wait_start(s, fd, (int)left_ms) == 0) {
        s->waiting = st;
        return;
    }
    const int attaches = st->attach;
    if (was_waiting) {
        s->waiting = st;
        surface_wait_end(s, fd >= 0 && left_ms <= 0);
    } else {
        surface_state_apply(s, st);
        free(st);
    }
    if (unwaited) g_unwaited = s;
    else if (attaches && g_unwaited == s) g_unwaited = NULL;
}
static void surface_set_buffer_transform(struct wl_client *c, struct wl_resource *r, int32_t t) {}
static void surface_set_buffer_scale(struct wl_client *c, struct wl_resource *r, int32_t s) {}
static void surface_damage_buffer(struct wl_client *c, struct wl_resource *r,
                                  int32_t x, int32_t y, int32_t w, int32_t h) {
    struct surface *s = wl_resource_get_user_data(r);
    note_damage(&s->pending_damage_buf, x, y, w, h);
}
static void surface_offset(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {}

static const struct wl_surface_interface surface_impl = {
    .destroy = surface_destroy,
    .attach = surface_attach,
    .damage = surface_damage,
    .frame = surface_frame,
    .set_opaque_region = surface_set_opaque,
    .set_input_region = surface_set_input,
    .commit = surface_commit,
    .set_buffer_transform = surface_set_buffer_transform,
    .set_buffer_scale = surface_set_buffer_scale,
    .damage_buffer = surface_damage_buffer,
    .offset = surface_offset,
};

int droiddeck_surface_dup_acquire(const struct surface *s, const struct dmabuf_buffer *b) {
    return s && s->dmabuf && s->dmabuf_buf == b ? dd_frame_acquire_dup(&s->frame_acquire) : -1;
}

#ifdef DROIDDECK_FRAME_ACQUIRE_PROBE
// Private signed fixture: only the app-owned worker decision may issue a grant.
static pthread_mutex_t frame_worker_lock = PTHREAD_MUTEX_INITIALIZER;
static char frame_worker_file[PATH_MAX];
static struct dd_worker_grant frame_worker_grant;
static int frame_worker_pidfd = -1;
static bool frame_worker_map_reported;

static enum dd_worker_stat_result frame_worker_starttime(pid_t pid, uint64_t *out) {
    char proc[64], line[4096];
    snprintf(proc, sizeof(proc), "/proc/%d/stat", pid);
    FILE *f = fopen(proc, "re");
    if (!f) return dd_worker_open_failure(errno);
    // Proc writes one bounded line; truncation is a read failure, not invisibility.
    bool read = fgets(line, sizeof(line), f) != NULL && strchr(line, '\n') != NULL;
    fclose(f);
    return read ? dd_worker_parse_start(line, out) : DD_WORKER_STAT_READ;
}

void droiddeck_frame_worker_revoke(int owner, int pid) {
    pthread_mutex_lock(&frame_worker_lock);
    if (frame_worker_grant.owner == (uint32_t)owner &&
        (!pid || frame_worker_grant.pid == (uint32_t)pid)) {
        if (frame_worker_pidfd >= 0) close(frame_worker_pidfd);
        frame_worker_pidfd = -1;
        frame_worker_grant = (struct dd_worker_grant){0};
    }
    pthread_mutex_unlock(&frame_worker_lock);
}

int droiddeck_frame_worker_grant(int owner, pid_t pid, uint64_t expires, const char *path,
                                 uint64_t expected_dev, uint64_t expected_ino, uint64_t receipt) {
    struct stat st;
    if (owner <= 0 || pid <= 1 || !receipt || !path ||
        strlen(path) >= sizeof(frame_worker_file) || lstat(path, &st) < 0 || !S_ISREG(st.st_mode) ||
        (uint64_t)st.st_dev != expected_dev || (uint64_t)st.st_ino != expected_ino ||
        st.st_uid != getuid()) {
        droiddeck_log("probe", "worker_admission=NATIVE_FILE");
        return 0;
    }
    int pidfd = syscall(__NR_pidfd_open, pid, 0);
    if (pidfd < 0) {
        droiddeck_log("probe", "worker_admission=NATIVE_PIDFD");
        return 0; // No fallback to a recyclable PID.
    }
    struct pollfd alive = {.fd = pidfd, .events = POLLIN};
    uint64_t raw_start = 0;
    enum dd_worker_stat_result stat = frame_worker_starttime(pid, &raw_start);
    switch (stat) {
    case DD_WORKER_STAT_OK:
        if (raw_start != receipt) droiddeck_log("probe", "worker_admission=NATIVE_STAT_MISMATCH");
        break;
    case DD_WORKER_STAT_DENIED: droiddeck_log("probe", "worker_admission=NATIVE_STAT_OPEN_DENIED"); break;
    case DD_WORKER_STAT_HIDDEN: droiddeck_log("probe", "worker_admission=NATIVE_STAT_OPEN_HIDDEN"); break;
    case DD_WORKER_STAT_OPEN: droiddeck_log("probe", "worker_admission=NATIVE_STAT_OPEN_OTHER"); break;
    case DD_WORKER_STAT_READ: droiddeck_log("probe", "worker_admission=NATIVE_STAT_READ"); break;
    case DD_WORKER_STAT_PARSE: droiddeck_log("probe", "worker_admission=NATIVE_STAT_PARSE"); break;
    case DD_WORKER_STAT_ZERO: droiddeck_log("probe", "worker_admission=NATIVE_STAT_ZERO"); break;
    }
    if (!dd_worker_receipt_allows_reserve(stat, raw_start, receipt)) { close(pidfd); return 0; }
    if (poll(&alive, 1, 0) != 0) {
        droiddeck_log("probe", "worker_admission=NATIVE_PIDFD_NOT_LIVE");
        close(pidfd);
        return 0;
    }
    pthread_mutex_lock(&frame_worker_lock);
    if (frame_worker_pidfd < 0) {
        strcpy(frame_worker_file, path);
        frame_worker_grant = (struct dd_worker_grant){
            .owner = owner, .uid = getuid(), .pid = pid, .start_ticks = receipt, .expires = expires,
            .dev_major = major(st.st_dev), .dev_minor = minor(st.st_dev), .ino = st.st_ino,
            .canonical_file = frame_worker_file, .app_launch_verified = true, .final_go = true,
        };
        frame_worker_map_reported = false;
        frame_worker_pidfd = pidfd;
        pidfd = -1;
    }
    pthread_mutex_unlock(&frame_worker_lock);
    if (pidfd >= 0) {
        droiddeck_log("probe", "worker_admission=NATIVE_ALREADY_RESERVED");
        close(pidfd);
        return 0;
    }
    droiddeck_log("probe", "frame acquire reserved one app-verified worker");
    return 1;
}

static bool frame_worker_verified_exec_locked(const struct dd_worker_grant *g, uint64_t now) {
    char proc[64], line[PATH_MAX + 128];
    const char *failure = "worker_admission=MAP_STARTTIME";
    uint64_t raw_start = 0;
    if (frame_worker_starttime(g->pid, &raw_start) != DD_WORKER_STAT_OK || raw_start != g->start_ticks)
        goto reject;
    snprintf(proc, sizeof(proc), "/proc/%u/maps", g->pid);
    FILE *f = fopen(proc, "re");
    failure = "worker_admission=MAP_OPEN";
    if (!f) goto reject;
    bool matched = false;
    size_t budget = 2 * 1024 * 1024;
    while (budget && fgets(line, sizeof(line), f)) {
        size_t n = strlen(line);
        if (!n || line[n - 1] != '\n' || n > budget) break;
        budget -= n;
        if (dd_worker_grant_matches(g, g->owner, g->uid, g->pid, raw_start, now, line)) {
            matched = true;
            break;
        }
    }
    fclose(f);
    if (matched) return true;
    failure = "worker_admission=MAP_IDENTITY";
reject:
    if (!frame_worker_map_reported) {
        frame_worker_map_reported = true;
        droiddeck_log("probe", "%s", failure);
    }
    return false;
}

static int frame_acquire_peer_allowed(const struct wl_client *client, bool verify_exec, bool bind) {
    pid_t pid = 0;
    uid_t uid = (uid_t)-1;
    wl_client_get_credentials(client, &pid, &uid, NULL);
    struct timespec t;
    if (clock_gettime(CLOCK_BOOTTIME, &t) < 0) return 0;
    uint64_t now = (uint64_t)t.tv_sec * 1000 + (uint64_t)t.tv_nsec / 1000000;
    pthread_mutex_lock(&frame_worker_lock);
    const struct dd_worker_grant *g = &frame_worker_grant;
    struct pollfd alive = {.fd = frame_worker_pidfd, .events = POLLIN};
    bool allowed = frame_worker_pidfd >= 0 && uid == getuid() && pid > 1 &&
                   g->pid == (uint32_t)pid && g->uid == uid && now < g->expires &&
                   poll(&alive, 1, 0) == 0 && (!verify_exec ||
                   (frame_worker_verified_exec_locked(g, now) && poll(&alive, 1, 0) == 0));
    // The short startup authorization may not be renewed by registry enumeration.
    // Only an authenticated bind activates the grant for the lifetime of this live,
    // unreplaced worker; session teardown revokes it independently of process exit.
    if (allowed && bind) frame_worker_grant.expires = UINT64_MAX;
    pthread_mutex_unlock(&frame_worker_lock);
    return allowed;
}

static bool frame_acquire_global_filter(const struct wl_client *client, const struct wl_global *global, void *data) {
    return wl_global_get_interface(global) != &droiddeck_frame_acquire_v1_interface ||
           frame_acquire_peer_allowed(client, true, false);
}

static void frame_acquire_destroy(struct wl_client *client, struct wl_resource *resource) {
    wl_resource_destroy(resource);
}

static void frame_acquire_set(struct wl_client *client, struct wl_resource *resource,
                              struct wl_resource *surface, struct wl_resource *buffer, int32_t fd) {
    if (!frame_acquire_peer_allowed(client, false, false)) {
        close(fd);
        wl_resource_post_error(resource, DROIDDECK_FRAME_ACQUIRE_V1_ERROR_UNAUTHORIZED_PEER,
                               "paired capture peer is not authorized");
        return;
    }
    struct surface *s = NULL;
    if (surface && buffer && wl_resource_get_client(surface) == client &&
        wl_resource_get_client(buffer) == client &&
        wl_resource_instance_of(surface, &wl_surface_interface, &surface_impl) &&
        get_dmabuf(buffer))
        s = wl_resource_get_user_data(surface);
    if (!s || !s->pending_attach || s->pending_buffer != buffer) {
        close(fd);
        wl_resource_post_error(resource, DROIDDECK_FRAME_ACQUIRE_V1_ERROR_INVALID_ATTACHMENT,
                               "fence does not match pending DMA-BUF attachment");
        return;
    }
    enum dd_frame_acquire_result result = dd_frame_acquire_set(&s->pending_frame_acquire, fd);
    if (result == DD_ACQUIRE_DUPLICATE)
        wl_resource_post_error(resource, DROIDDECK_FRAME_ACQUIRE_V1_ERROR_DUPLICATE_FENCE,
                               "pending attachment already has a fence");
    else if (result == DD_ACQUIRE_INVALID)
        wl_resource_post_error(resource, DROIDDECK_FRAME_ACQUIRE_V1_ERROR_INVALID_FENCE,
                               "expected an already signaled Linux sync_file");
}

static const struct droiddeck_frame_acquire_v1_interface frame_acquire_impl = {
    .destroy = frame_acquire_destroy,
    .set_acquire_fence = frame_acquire_set,
};

static void bind_frame_acquire(struct wl_client *client, void *data, uint32_t version, uint32_t id) {
    if (!frame_acquire_peer_allowed(client, true, true)) {
        wl_client_post_implementation_error(client, "paired capture peer is not authorized");
        return;
    }
    struct wl_resource *resource =
        wl_resource_create(client, &droiddeck_frame_acquire_v1_interface, 1, id);
    if (!resource) {
        wl_client_post_no_memory(client);
        return;
    }
    wl_resource_set_implementation(resource, &frame_acquire_impl, NULL, NULL);
    droiddeck_log("probe", "frame acquire bound to app-issued worker and exact executable map");
}
#endif

static void detach_from_parent(struct surface *s) {
    if (!s->parent) return;
    wl_list_remove(&s->child_link);
    wl_list_init(&s->child_link);
    s->parent = NULL;
}

static void surface_resource_destroy(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    dd_frame_acquire_clear(&s->pending_frame_acquire);
    struct surface *child, *tmp;
    struct wl_resource *cb, *cbtmp;

    if (!s) return;
    for (int i = 0; i < g_nptrs; i++) if (g_ptrs[i].focus == r) g_ptrs[i].focus = NULL;
    for (int i = 0; i < g_nkbs; i++) if (g_kbs[i].focus == r) g_kbs[i].focus = NULL;
    touch_cancel_surface(s);
    if (g_cursor_surface == s) { g_cursor_surface = NULL; cursor_publish_hidden(); }
    if (g_cursor_shown == s) g_cursor_shown = NULL;
    surface_take_idle(s);
    surface_forget_idle_px(s);
    if (g_grab == s) g_grab = NULL;
    if (g_key_target == s) g_key_target = NULL;
    if (g_ime_click == s) g_ime_click = NULL;
    if (g_pen.grab == s) g_pen.grab = NULL;
    droiddeck_text_input_surface_gone(r);
    int desktop_handoff = 0;
    if (g_desktop == s) {
        text_input_begin_state_transition();
        desktop_handoff = 1;
        g_desktop = NULL;
        clear_owner_zorder();
        note_key_target();
        droiddeck_log("desktop", "the desktop closed");
    }
    if (g_hud_surface == s) { g_hud_surface = NULL; droiddeck_on_game_surface(NULL, NULL); }
    if (g_hud_shm == s) g_hud_shm = NULL;
    constraints_surface_gone(s);

    unmap_toplevel(s);
    text_input_refresh_live_target();
    if (desktop_handoff) text_input_end_state_transition();
    else text_input_publish_state();
    detach_from_parent(s);
    wl_list_for_each_safe(child, tmp, &s->children, child_link) {
        wl_list_remove(&child->child_link);
        wl_list_init(&child->child_link);
        child->parent = NULL;
    }
    if (s->pending_buffer) wl_list_remove(&s->pending_buffer_destroy.link);
    if (s->waiting) {
        surface_wait_stop(s);
        surface_state_discard(s->waiting);
        s->waiting = NULL;
    }
    if (g_zero_copy_shown == s) g_zero_copy_shown = NULL;
    if (g_unwaited == s) g_unwaited = NULL;
    pending_releases_forget_surface(s);
    drop_dmabuf(s, 0);
    ahb_swapchain_surface_gone(s);
    vkp_image_destroy(s->shm_img);
    wl_resource_for_each_safe(cb, cbtmp, &s->pending_frames) wl_resource_destroy(cb);
    wl_resource_for_each_safe(cb, cbtmp, &s->frames) wl_resource_destroy(cb);
    feedback_discard_all(&s->pending_feedback);
    feedback_discard_all(&s->feedback);
    if (s->viewport) wl_resource_set_user_data(s->viewport, NULL);
    if (s->subsurface) wl_resource_set_user_data(s->subsurface, NULL);
    if (s->xdg_surface) wl_resource_set_user_data(s->xdg_surface, NULL);
    if (s->xdg_toplevel) wl_resource_set_user_data(s->xdg_toplevel, NULL);
    wl_list_remove(&s->link);
    free(s->title);
    free(s);
    schedule_render();
}


static void region_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void region_add(struct wl_client *c, struct wl_resource *r,
                       int32_t x, int32_t y, int32_t w, int32_t h) {
    struct region *rg = wl_resource_get_user_data(r);
    if (!rg || w <= 0 || h <= 0) return;
    if (!rg->set) { rg->x = x; rg->y = y; rg->w = w; rg->h = h; rg->set = rg->exact = 1; return; }
    long long x2 = (long long)rg->x + rg->w, y2 = (long long)rg->y + rg->h;
    long long nx2 = (long long)x + w, ny2 = (long long)y + h;
    int inside = x >= rg->x && y >= rg->y && nx2 <= x2 && ny2 <= y2;
    int around = x <= rg->x && y <= rg->y && nx2 >= x2 && ny2 >= y2;
    if (!inside && !around) rg->exact = 0;
    if (nx2 > x2) x2 = nx2;
    if (ny2 > y2) y2 = ny2;
    if (x < rg->x) rg->x = x;
    if (y < rg->y) rg->y = y;
    rg->w = (int)(x2 - rg->x > INT32_MAX ? INT32_MAX : x2 - rg->x);
    rg->h = (int)(y2 - rg->y > INT32_MAX ? INT32_MAX : y2 - rg->y);
}
static void region_subtract(struct wl_client *c, struct wl_resource *r,
                            int32_t x, int32_t y, int32_t w, int32_t h) {
    struct region *rg = wl_resource_get_user_data(r);
    if (rg && w > 0 && h > 0) rg->exact = 0;
}
static void region_resource_destroy(struct wl_resource *r) { free(wl_resource_get_user_data(r)); }
static const struct wl_region_interface region_impl = {
    .destroy = region_destroy,
    .add = region_add,
    .subtract = region_subtract,
};


static void compositor_create_surface(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct surface *s = calloc(1, sizeof(*s));
    if (!s) { wl_client_post_no_memory(c); return; }
    s->resource = wl_resource_create(c, &wl_surface_interface, wl_resource_get_version(r), id);
    if (!s->resource) { free(s); wl_client_post_no_memory(c); return; }
    wl_list_init(&s->pending_frames);
    wl_list_init(&s->frames);
    wl_list_init(&s->pending_feedback);
    wl_list_init(&s->feedback);
    wl_list_init(&s->children);
    wl_list_init(&s->child_link);
    wl_list_init(&s->toplevel_link);
    wl_list_init(&s->input_link);
    wl_list_init(&s->pending_buffer_destroy.link);
    s->waiting_fd = -1;
    wl_list_init(&s->idle_buffer_destroy.link);
    wl_list_insert(&g_surfaces, &s->link);
    wl_resource_set_implementation(s->resource, &surface_impl, s, surface_resource_destroy);
}
static void compositor_create_region(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *reg = wl_resource_create(c, &wl_region_interface, 1, id);
    if (!reg) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(reg, &region_impl, calloc(1, sizeof(struct region)),
                                   region_resource_destroy);
}
static const struct wl_compositor_interface compositor_impl = {
    .create_surface = compositor_create_surface,
    .create_region = compositor_create_region,
};
static void bind_compositor(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_compositor_interface, ver, id);
    wl_resource_set_implementation(r, &compositor_impl, NULL, NULL);
}


static void subsurface_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void subsurface_set_position(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    s->sub_pending_x = x;
    s->sub_pending_y = y;
    s->sub_pending = 1;
}
static void restack_child(struct surface *s, struct surface *sibling, int above) {
    if (!s || !s->parent || !sibling) return;
    if (sibling == s->parent) {
        s->below_parent = !above;
        wl_list_remove(&s->child_link);
        if (above) wl_list_insert(&s->parent->children, &s->child_link);
        else wl_list_insert(s->parent->children.prev, &s->child_link);
    } else if (sibling->parent == s->parent) {
        s->below_parent = sibling->below_parent;
        wl_list_remove(&s->child_link);
        if (above) wl_list_insert(&sibling->child_link, &s->child_link);
        else wl_list_insert(sibling->child_link.prev, &s->child_link);
    }
    schedule_render();
}
static void subsurface_place_above(struct wl_client *c, struct wl_resource *r,
                                   struct wl_resource *sibling) {
    restack_child(wl_resource_get_user_data(r), wl_resource_get_user_data(sibling), 1);
}
static void subsurface_place_below(struct wl_client *c, struct wl_resource *r,
                                   struct wl_resource *sibling) {
    restack_child(wl_resource_get_user_data(r), wl_resource_get_user_data(sibling), 0);
}
static void subsurface_set_sync(struct wl_client *c, struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s) s->sub_desync = 0;
}
static void subsurface_set_desync(struct wl_client *c, struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s) { s->sub_desync = 1; pending_releases_rehold(s); }
}
static const struct wl_subsurface_interface subsurface_impl = {
    .destroy = subsurface_destroy,
    .set_position = subsurface_set_position,
    .place_above = subsurface_place_above,
    .place_below = subsurface_place_below,
    .set_sync = subsurface_set_sync,
    .set_desync = subsurface_set_desync,
};
static void subsurface_resource_destroy(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    detach_from_parent(s);
    s->subsurface = NULL;
    s->role = ROLE_NONE;
    s->has_content = 0;
    drop_dmabuf(s, 1);
    schedule_render();
}

static void subcompositor_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void subcompositor_get_subsurface(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                         struct wl_resource *surface, struct wl_resource *parent) {
    struct surface *s = wl_resource_get_user_data(surface);
    struct surface *p = wl_resource_get_user_data(parent);
    struct wl_resource *sub = wl_resource_create(c, &wl_subsurface_interface, wl_resource_get_version(r), id);
    if (!sub) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(sub, &subsurface_impl, s, subsurface_resource_destroy);
    if (!s || !p || s == p) return;
    detach_from_parent(s);
    s->role = ROLE_SUBSURFACE;
    s->subsurface = sub;
    s->parent = p;
    s->below_parent = 0;
    s->sub_desync = 0;
    s->sub_x = s->sub_y = 0;
    wl_list_insert(p->children.prev, &s->child_link);
}
static const struct wl_subcompositor_interface subcompositor_impl = {
    .destroy = subcompositor_destroy,
    .get_subsurface = subcompositor_get_subsurface,
};
static void bind_subcompositor(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_subcompositor_interface, ver, id);
    wl_resource_set_implementation(r, &subcompositor_impl, NULL, NULL);
}


static void viewport_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void viewport_set_source(struct wl_client *c, struct wl_resource *r,
                                wl_fixed_t x, wl_fixed_t y, wl_fixed_t w, wl_fixed_t h) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    s->pending_src[0] = (float)wl_fixed_to_double(x);
    s->pending_src[1] = (float)wl_fixed_to_double(y);
    s->pending_src[2] = w == wl_fixed_from_int(-1) ? -1.0f : (float)wl_fixed_to_double(w);
    s->pending_src[3] = h == wl_fixed_from_int(-1) ? -1.0f : (float)wl_fixed_to_double(h);
    s->pending_src_set = 1;
}
static void viewport_set_destination(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    s->pending_dst[0] = w;
    s->pending_dst[1] = h;
    s->pending_dst_set = 1;
}
static const struct wp_viewport_interface viewport_impl = {
    .destroy = viewport_destroy,
    .set_source = viewport_set_source,
    .set_destination = viewport_set_destination,
};
static void viewport_resource_destroy(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    s->viewport = NULL;
    s->pending_src[2] = -1.0f; s->pending_src_set = 1;
    s->pending_dst[0] = -1; s->pending_dst_set = 1;
}

static void viewporter_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void viewporter_get_viewport(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                    struct wl_resource *surface) {
    struct surface *s = wl_resource_get_user_data(surface);
    struct wl_resource *vp = wl_resource_create(c, &wp_viewport_interface, wl_resource_get_version(r), id);
    if (!vp) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(vp, &viewport_impl, s, viewport_resource_destroy);
    if (s) s->viewport = vp;
}
static const struct wp_viewporter_interface viewporter_impl = {
    .destroy = viewporter_destroy,
    .get_viewport = viewporter_get_viewport,
};
static void bind_viewporter(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wp_viewporter_interface, ver, id);
    wl_resource_set_implementation(r, &viewporter_impl, NULL, NULL);
}


static void xdg_toplevel_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void xdg_toplevel_noop_parent(struct wl_client *c, struct wl_resource *r, struct wl_resource *p) {}
static void xdg_toplevel_set_title(struct wl_client *c, struct wl_resource *r, const char *title) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    int announce = s->mapped && title && *title && (!s->title || strcmp(s->title, title) != 0);
    char before[160];
    if (announce) describe(s, before, sizeof(before));
    free(s->title);
    s->title = title ? strdup(title) : NULL;
    if (announce) {
        char after[160];
        describe(s, after, sizeof(after));
        droiddeck_log("window", "renamed %s -> %s", before, after);
    }
}
static void xdg_toplevel_set_app_id(struct wl_client *c, struct wl_resource *r, const char *id) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s && id && !strcmp(id, "droiddeck-cardboard-vr")) s->keep_on_top = 1;
}
static void xdg_toplevel_show_menu(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat,
                                   uint32_t serial, int32_t x, int32_t y) {}
static void xdg_toplevel_move(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat,
                              uint32_t serial) {}
static void xdg_toplevel_resize(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat,
                                uint32_t serial, uint32_t edges) {}
static void xdg_toplevel_set_i32(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {}
static void xdg_toplevel_noop(struct wl_client *c, struct wl_resource *r) {}
static void send_toplevel_configure(struct surface *s) {
    struct wl_array states;
    wl_array_init(&states);
    uint32_t *st = wl_array_add(&states, sizeof(uint32_t));
    *st = XDG_TOPLEVEL_STATE_ACTIVATED;
    if (s->fullscreen) {
        st = wl_array_add(&states, sizeof(uint32_t));
        *st = XDG_TOPLEVEL_STATE_FULLSCREEN;
    }
    xdg_toplevel_send_configure(s->xdg_toplevel, g_output_w > 0 ? g_output_w : 0,
                                g_output_h > 0 ? g_output_h : 0, &states);
    wl_array_release(&states);
    xdg_surface_send_configure(s->xdg_surface, wl_display_next_serial(g_display));
}
static void xdg_toplevel_set_fullscreen(struct wl_client *c, struct wl_resource *r,
                                        struct wl_resource *output) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s || !s->xdg_surface || !s->xdg_toplevel || s->fullscreen) return;
    s->fullscreen = 1;
    send_toplevel_configure(s);
}
static void xdg_toplevel_unset_fullscreen(struct wl_client *c, struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s || !s->xdg_surface || !s->xdg_toplevel || !s->fullscreen) return;
    s->fullscreen = 0;
    send_toplevel_configure(s);
}
static const struct xdg_toplevel_interface xdg_toplevel_impl = {
    .destroy = xdg_toplevel_destroy_req,
    .set_parent = xdg_toplevel_noop_parent,
    .set_title = xdg_toplevel_set_title,
    .set_app_id = xdg_toplevel_set_app_id,
    .show_window_menu = xdg_toplevel_show_menu,
    .move = xdg_toplevel_move,
    .resize = xdg_toplevel_resize,
    .set_max_size = xdg_toplevel_set_i32,
    .set_min_size = xdg_toplevel_set_i32,
    .set_maximized = xdg_toplevel_noop,
    .unset_maximized = xdg_toplevel_noop,
    .set_fullscreen = xdg_toplevel_set_fullscreen,
    .unset_fullscreen = xdg_toplevel_unset_fullscreen,
    .set_minimized = xdg_toplevel_noop,
};
static void xdg_toplevel_resource_destroy(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    s->xdg_toplevel = NULL;
    s->toplevel_committed = 0;
    unmap_toplevel(s);
    s->placed = 0;
    s->hwnd = 0;
    schedule_render();
}

static void xdg_surface_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void xdg_surface_get_toplevel(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct surface *s = wl_resource_get_user_data(r);
    struct wl_resource *tl = wl_resource_create(c, &xdg_toplevel_interface, wl_resource_get_version(r), id);
    if (!tl) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(tl, &xdg_toplevel_impl, s, xdg_toplevel_resource_destroy);
    if (!s) return;
    s->role = ROLE_TOPLEVEL;
    s->xdg_toplevel = tl;
    send_toplevel_configure(s);
}
static void popup_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void popup_grab(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat, uint32_t serial) {}
static void popup_reposition(struct wl_client *c, struct wl_resource *r, struct wl_resource *positioner,
                             uint32_t token) {}
static const struct xdg_popup_interface popup_impl = {
    .destroy = popup_destroy,
    .grab = popup_grab,
    .reposition = popup_reposition,
};
static void xdg_surface_get_popup(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                  struct wl_resource *parent, struct wl_resource *positioner) {
    struct wl_resource *p = wl_resource_create(c, &xdg_popup_interface, wl_resource_get_version(r), id);
    if (!p) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(p, &popup_impl, NULL, NULL);
    xdg_popup_send_popup_done(p);
}
static void xdg_surface_set_geometry(struct wl_client *c, struct wl_resource *r,
                                     int32_t x, int32_t y, int32_t w, int32_t h) {}
static void xdg_surface_ack_configure(struct wl_client *c, struct wl_resource *r, uint32_t serial) {}
static const struct xdg_surface_interface xdg_surface_impl = {
    .destroy = xdg_surface_destroy_req,
    .get_toplevel = xdg_surface_get_toplevel,
    .get_popup = xdg_surface_get_popup,
    .set_window_geometry = xdg_surface_set_geometry,
    .ack_configure = xdg_surface_ack_configure,
};
static void xdg_surface_resource_destroy(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s) s->xdg_surface = NULL;
}

static void xdg_wm_base_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }

static void positioner_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void positioner_set_size(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {}
static void positioner_set_anchor_rect(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y,
                                       int32_t w, int32_t h) {}
static void positioner_set_anchor(struct wl_client *c, struct wl_resource *r, uint32_t a) {}
static void positioner_set_gravity(struct wl_client *c, struct wl_resource *r, uint32_t g) {}
static void positioner_set_constraint_adjustment(struct wl_client *c, struct wl_resource *r, uint32_t a) {}
static void positioner_set_offset(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {}
static void positioner_set_reactive(struct wl_client *c, struct wl_resource *r) {}
static void positioner_set_parent_size(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {}
static void positioner_set_parent_configure(struct wl_client *c, struct wl_resource *r, uint32_t serial) {}
static const struct xdg_positioner_interface positioner_impl = {
    .destroy = positioner_destroy,
    .set_size = positioner_set_size,
    .set_anchor_rect = positioner_set_anchor_rect,
    .set_anchor = positioner_set_anchor,
    .set_gravity = positioner_set_gravity,
    .set_constraint_adjustment = positioner_set_constraint_adjustment,
    .set_offset = positioner_set_offset,
    .set_reactive = positioner_set_reactive,
    .set_parent_size = positioner_set_parent_size,
    .set_parent_configure = positioner_set_parent_configure,
};

static void xdg_wm_base_create_positioner(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *p = wl_resource_create(c, &xdg_positioner_interface, wl_resource_get_version(r), id);
    if (!p) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(p, &positioner_impl, NULL, NULL);
}
static void xdg_wm_base_get_xdg_surface(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                        struct wl_resource *surf) {
    struct surface *s = wl_resource_get_user_data(surf);
    struct wl_resource *xs = wl_resource_create(c, &xdg_surface_interface, wl_resource_get_version(r), id);
    if (!xs) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(xs, &xdg_surface_impl, s, xdg_surface_resource_destroy);
    if (s) s->xdg_surface = xs;
}
static void xdg_wm_base_pong(struct wl_client *c, struct wl_resource *r, uint32_t serial) {}
static const struct xdg_wm_base_interface xdg_wm_base_impl = {
    .destroy = xdg_wm_base_destroy,
    .create_positioner = xdg_wm_base_create_positioner,
    .get_xdg_surface = xdg_wm_base_get_xdg_surface,
    .pong = xdg_wm_base_pong,
};
static void bind_xdg_wm_base(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &xdg_wm_base_interface, ver, id);
    wl_resource_set_implementation(r, &xdg_wm_base_impl, NULL, NULL);
}


static int caller_owns_desktop(struct wl_client *c) {
    return g_desktop && wl_resource_get_client(g_desktop->resource) == c;
}

static int caller_owns_window(struct wl_client *c, const struct surface *s) {
    return s && wl_resource_get_client(s->resource) == c;
}

static void desktop_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static int caller_is_designated_shell(struct wl_client *c) {
    const struct client_info *ci = client_info_of(c);
    if (!ci) return 0;
    /* ddwlrelay forwards each guest client on its own upstream connection, so its PID is
     * the relay's rather than Wine's; snapshot sessions still need the desktop shell role. */
    if (ci->relay_peer) return 1;
    return ci->trusted_shell && strcmp(ci->name, "explorer.exe") == 0;
}

static void desktop_set_desktop(struct wl_client *c, struct wl_resource *r, struct wl_resource *surface) {
    struct surface *s = wl_resource_get_user_data(surface);
    if (!s || (s->role != ROLE_NONE && s->role != ROLE_DESKTOP)) return;
    if (!caller_owns_window(c, s)) return;
    if (!g_desktop && !caller_is_designated_shell(c)) return;
    if (g_desktop && g_desktop != s && !caller_owns_desktop(c)) return;
    s->role = ROLE_DESKTOP;
    text_input_begin_state_transition();
    if (g_desktop != s) clear_owner_zorder();
    g_desktop = s;
    droiddeck_log("desktop", "Windows virtual desktop created by %s", client_name(c));
    note_key_target();
    text_input_refresh_live_target();
    text_input_end_state_transition();
    schedule_render();
}
static void desktop_set_window(struct wl_client *c, struct wl_resource *r, struct wl_resource *surface,
                               uint32_t hwnd, int32_t x, int32_t y) {
    struct surface *s = wl_resource_get_user_data(surface);
    if (!s) return;
    if (!caller_owns_desktop(c) && !caller_owns_window(c, s)) return;
    if (hwnd_claimed_elsewhere(s, hwnd)) {
        droiddeck_log("window", "%s reported a conflicting HWND %#x; keeping it ambiguous",
                   client_name(c), hwnd);
    }
    if (s->placed && (s->x != x || s->y != y) && s->mapped && log_budget()) {
        char name[160];
        describe(s, name, sizeof(name));
        droiddeck_log("window", "moved %s to %d,%d", name, x, y);
    }
    uint32_t old_hwnd = s->hwnd;
    if (old_hwnd && old_hwnd != hwnd && toplevel_by_hwnd(old_hwnd) == s)
        revoke_owner_hwnd(old_hwnd);
    s->hwnd = hwnd;
    s->x = x;
    s->y = y;
    s->placed = 1;
    if (s->mapped) {
        apply_zorder();
        if (old_hwnd != hwnd) {
            rebuild_input_order();
            text_input_begin_state_transition();
            note_key_target();
            text_input_refresh_live_target();
            text_input_end_state_transition();
        } else {
            text_input_refresh_live_target();
            text_input_publish_state();
        }
    }
    schedule_render();
}
static void desktop_set_zorder(struct wl_client *c, struct wl_resource *r, struct wl_array *hwnds) {
    size_t count = hwnds->size / sizeof(uint32_t);
    uint32_t *copy = count ? malloc(count * sizeof(uint32_t)) : NULL;
    if (count && !copy) return;
    if (count) memcpy(copy, hwnds->data, count * sizeof(uint32_t));
    int owns_desktop = caller_owns_desktop(c);
    uint32_t *input_copy = NULL;
    if (owns_desktop && count) {
        input_copy = malloc(count * sizeof(uint32_t));
        if (!input_copy) { free(copy); return; }
        memcpy(input_copy, copy, count * sizeof(uint32_t));
    }
    free(g_zorder);
    g_zorder = copy;
    g_zorder_count = count;
    if (owns_desktop) {
        free(g_owner_zorder);
        g_owner_zorder = input_copy;
        g_owner_zorder_count = count;
        text_input_begin_state_transition();
    }
    apply_zorder();
    /* Only the desktop owner may redirect the text recipient through a global stack report. */
    if (owns_desktop) {
        rebuild_input_order();
        note_key_target();
        droiddeck_text_input_refocus();
        note_ime_target();
        text_input_end_state_transition();
    } else {
        note_ime_target();
        text_input_refresh_live_target();
        text_input_publish_state();
    }
    schedule_render();
}
static const struct droiddeck_desktop_v1_interface desktop_impl = {
    .destroy = desktop_destroy_req,
    .set_desktop = desktop_set_desktop,
    .set_window = desktop_set_window,
    .set_zorder = desktop_set_zorder,
};
static void bind_desktop(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &droiddeck_desktop_v1_interface, ver, id);
    wl_resource_set_implementation(r, &desktop_impl, NULL, NULL);
}


static void output_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_output_interface output_impl = { .release = output_release };

static struct wl_list g_outputs;
static void output_resource_destroy(struct wl_resource *r) { wl_list_remove(wl_resource_get_link(r)); }

static void output_send_mode(struct wl_resource *r, int mhz) {
    wl_output_send_mode(r, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED,
                        g_output_w > 0 ? g_output_w : 1920, g_output_h > 0 ? g_output_h : 1080,
                        mhz);
}

#define PANEL_RATES_MAX 16
extern void droiddeck_on_refresh_target(int refresh, int frame_rate);
static pthread_mutex_t g_panel_rates_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_panel_rates[PANEL_RATES_MAX], g_panel_rate_count;
static atomic_int g_panel_rates_pending;
static struct wl_list g_refresh_clients;
static struct wl_resource *g_refresh_target_owner;

static void refresh_send_rates(struct wl_resource *r) {
    int rates[PANEL_RATES_MAX];
    pthread_mutex_lock(&g_panel_rates_lock);
    const int count = g_panel_rate_count;
    memcpy(rates, g_panel_rates, sizeof(rates));
    pthread_mutex_unlock(&g_panel_rates_lock);
    for (int i = 0; i < count; i++) droiddeck_refresh_v1_send_rate(r, (uint32_t)rates[i]);
    droiddeck_refresh_v1_send_done(r);
}

static void refresh_notify_rates(void) {
    struct wl_resource *r;
    wl_resource_for_each(r, &g_refresh_clients) refresh_send_rates(r);
}

static void refresh_resource_destroy(struct wl_resource *r) {
    wl_list_remove(wl_resource_get_link(r));
    if (g_refresh_target_owner != r) return;
    g_refresh_target_owner = NULL;
    droiddeck_on_refresh_target(0, 0);
}

static void refresh_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }

static void refresh_set_target(struct wl_client *c, struct wl_resource *r, uint32_t refresh, uint32_t frame_rate) {
    if (!refresh && !frame_rate && g_refresh_target_owner && g_refresh_target_owner != r) return;
    g_refresh_target_owner = refresh || frame_rate ? r : NULL;
    droiddeck_on_refresh_target((int)refresh, (int)frame_rate);
}

static const struct droiddeck_refresh_v1_interface refresh_impl = {
    .destroy = refresh_destroy_req,
    .set_target = refresh_set_target,
};

static void bind_refresh(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &droiddeck_refresh_v1_interface, ver, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &refresh_impl, NULL, refresh_resource_destroy);
    wl_list_insert(&g_refresh_clients, wl_resource_get_link(r));
    refresh_send_rates(r);
}

static void bind_output(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_output_interface, ver, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &output_impl, NULL, output_resource_destroy);
    wl_list_insert(&g_outputs, wl_resource_get_link(r));
    wl_output_send_geometry(r, 0, 0, 340, 190, WL_OUTPUT_SUBPIXEL_UNKNOWN,
                            "DroidDeck", "Wayland", WL_OUTPUT_TRANSFORM_NORMAL);
    output_send_mode(r, g_output_announced_refresh_mhz);
    if (ver >= WL_OUTPUT_NAME_SINCE_VERSION) {
        wl_output_send_name(r, "DroidDeck-1");
        wl_output_send_description(r, "DroidDeck display");
    }
    if (ver >= 2) {
        wl_output_send_scale(r, 1);
        wl_output_send_done(r);
    }
}


struct draw_list { struct vkp_draw *d; int n, cap; };

#define ZERO_COPY_FALLBACK_SIGNATURES 32u
enum zero_copy_fallback_reason {
    ZERO_COPY_NO_SURFACE_BUFFER = 1,
    ZERO_COPY_NO_GRALLOC_AHB = 2,
    ZERO_COPY_AHB_PRESENT_FAILED = 3
};
struct zero_copy_fallback_signature {
    uint32_t reason, format, stride, offset;
    int width, height;
    uint64_t modifier;
};
static struct zero_copy_fallback_signature g_zero_copy_fallbacks[ZERO_COPY_FALLBACK_SIGNATURES];
static uint32_t g_zero_copy_fallback_count;
static int g_zero_copy_fallback_limit_logged;

static int zero_copy_fallback_should_log(const struct dmabuf_buffer *b, uint32_t reason) {
    const struct zero_copy_fallback_signature key = {
        .reason = reason, .format = b ? b->format : 0,
        .stride = b && b->n_planes ? b->stride[0] : 0,
        .offset = b && b->n_planes ? b->offset[0] : 0,
        .width = b ? b->width : 0, .height = b ? b->height : 0,
        .modifier = b ? b->modifier : 0};
    for (uint32_t i = 0; i < g_zero_copy_fallback_count; i++) {
        const struct zero_copy_fallback_signature *seen = &g_zero_copy_fallbacks[i];
        if (seen->reason == key.reason && seen->format == key.format && seen->stride == key.stride &&
            seen->offset == key.offset && seen->width == key.width && seen->height == key.height &&
            seen->modifier == key.modifier)
            return 0;
    }
    if (g_zero_copy_fallback_count >= ZERO_COPY_FALLBACK_SIGNATURES) {
        if (!g_zero_copy_fallback_limit_logged) {
            g_zero_copy_fallback_limit_logged = 1;
            droiddeck_log("layer", "zero-copy: further fallback diagnostics suppressed after %u distinct buffer signatures",
                          ZERO_COPY_FALLBACK_SIGNATURES);
        }
        return 0;
    }
    g_zero_copy_fallbacks[g_zero_copy_fallback_count++] = key;
    return 1;
}

static void note_zero_copy_fallback(struct surface *s, const struct dmabuf_buffer *b, uint32_t reason,
                                    int scene_w, int scene_h, int present_result) {
    if (!zero_copy_fallback_should_log(b, reason)) return;
    char name[160] = "unknown surface";
    if (s) describe(s, name, sizeof(name));
    if (reason == ZERO_COPY_NO_SURFACE_BUFFER) {
        droiddeck_log("layer", "zero-copy: layer candidate %s has no associated Wayland surface buffer; using the layer-copy path",
                      name);
    } else {
        droiddeck_log("layer", "zero-copy: %s buffer %c%c%c%c %dx%d stride %u offset %u modifier 0x%llx %s; "
                      "scene %dx%d requires a copy (direct-present result %d)",
                      name, b->format & 0xff, (b->format >> 8) & 0xff, (b->format >> 16) & 0xff,
                      (b->format >> 24) & 0xff, b->width, b->height,
                      b->n_planes ? b->stride[0] : 0, b->n_planes ? b->offset[0] : 0,
                      (unsigned long long)b->modifier,
                      reason == ZERO_COPY_NO_GRALLOC_AHB
                          ? "has no registered gralloc AHardwareBuffer"
                          : "has a registered gralloc AHardwareBuffer but direct presentation failed",
                      scene_w, scene_h, present_result);
    }
}

static int add_cursor(struct draw_list *dl, int scene_w);

static struct vkp_image *surface_image(struct surface *s) {
    if (!s->has_content) return NULL;
    if (s->shm_img) return s->shm_img;
    return s->dmabuf_buf ? s->dmabuf_buf->img : NULL;
}

static struct surface *g_hdr_unimported;
static int g_hdr_unimported_rect[4], g_hdr_unimported_below;

static void note_hdr_unimported(const struct draw_list *dl, struct surface *s, int ox, int oy) {
    if (!s->dmabuf_buf || s->dmabuf_buf->img || !ahb_swapchain_has_ahb(s->dmabuf_buf)) return;
    const struct droiddeck_color *c = droiddeck_color_of(s->resource);
    if (!c || !c->dataspace) return;
    if (s->src_set && (s->src[0] != 0 || s->src[1] != 0 || (int)(s->src[2] + 0.5f) != s->buf_w ||
                       (int)(s->src[3] + 0.5f) != s->buf_h)) return;
    int dw, dh;
    surface_size(s, &dw, &dh);
    g_hdr_unimported = s;
    g_hdr_unimported_rect[0] = ox; g_hdr_unimported_rect[1] = oy;
    g_hdr_unimported_rect[2] = dw; g_hdr_unimported_rect[3] = dh;
    g_hdr_unimported_below = dl->n;
}

static int surface_translucent(const struct surface *s, int w, int h) {
    if (!s->buf_alpha) return 0;
    const struct client_info *ci = client_info_of(wl_resource_get_client(s->resource));
    if (!ci || !ci->declares_opaque) return 0;
    const int *o = s->opaque;
    return !(o[2] > 0 && o[0] <= 0 && o[1] <= 0 &&
             (long long)o[0] + o[2] >= w && (long long)o[1] + o[3] >= h);
}

static void add_surface(struct draw_list *dl, struct surface *s, int ox, int oy) {
    struct vkp_image *img = surface_image(s);
    float sx = 0, sy = 0, sw = (float)s->buf_w, sh = (float)s->buf_h;
    int dw, dh;

    if (!img) {
        if (g_zero_copy && droiddeck_color_hdr_open()) note_hdr_unimported(dl, s, ox, oy);
        return;
    }
    if (s->src_set) { sx = s->src[0]; sy = s->src[1]; sw = s->src[2]; sh = s->src[3]; }
    surface_size(s, &dw, &dh);
    if (dw <= 0 || dh <= 0 || sw <= 0 || sh <= 0) return;
    if (dl->n == dl->cap) {
        int cap = dl->cap ? dl->cap * 2 : 32;
        struct vkp_draw *d = realloc(dl->d, (size_t)cap * sizeof(*d));
        if (!d) return;
        dl->d = d;
        dl->cap = cap;
    }
    dl->d[dl->n++] = (struct vkp_draw){img, sx, sy, sw, sh, ox, oy, dw, dh,
                                      surface_translucent(s, dw, dh)};
    s->drawn = 1;
}

static void add_tree(struct draw_list *dl, struct surface *s, int ox, int oy, int depth) {
    struct surface *c;
    if (depth > 8) return;
    wl_list_for_each(c, &s->children, child_link)
        if (c->below_parent) add_tree(dl, c, ox + c->sub_x, oy + c->sub_y, depth + 1);
    add_surface(dl, s, ox, oy);
    wl_list_for_each(c, &s->children, child_link)
        if (!c->below_parent) add_tree(dl, c, ox + c->sub_x, oy + c->sub_y, depth + 1);
}

static void scene_size(int *w, int *h) {
    struct surface *s;
    long long best = 0;

    if (g_desktop && g_desktop->has_content) {
        surface_size(g_desktop, w, h);
        g_desktop_w = *w;
        g_desktop_h = *h;
        return;
    }
    if (g_desktop && g_desktop_w > 0) { *w = g_desktop_w; *h = g_desktop_h; return; }
    *w = *h = 0;
    wl_list_for_each(s, &g_toplevels, toplevel_link) {
        int sw, sh;
        surface_size(s, &sw, &sh);
        if ((long long)sw * sh > best) { best = (long long)sw * sh; *w = sw; *h = sh; }
    }
    if (*w <= 0 || *h <= 0) { *w = INPUT_SPACE_W; *h = INPUT_SPACE_H; }
}

static void fire_all_frames(void) {
    struct surface *s;
    wl_list_for_each(s, &g_surfaces, link) fire_frames(&s->frames);
}

static void pace_without_output(void) {
    struct surface *s;
    wl_list_for_each(s, &g_surfaces, link) {
        fire_frames(&s->frames);
        feedback_discard_all(&s->feedback);
    }
    wl_display_flush_clients(g_display);
}

static int on_frame_timer(void *data) {
    pace_without_output();
    if (vkp_has_window()) schedule_render();
    else if (g_frame_timer) wl_event_source_timer_update(g_frame_timer, 16);
    return 0;
}

static int black_fill_below(const struct draw_list *dl, int n) {
    for (int i = 0; i < n; i++) {
        struct surface *s, *found = NULL;
        wl_list_for_each(s, &g_surfaces, link)
            if (s->shm_img == dl->d[i].img) { found = s; break; }
        if (!found || !found->black_fill || dl->d[i].blend) return 0;
    }
    return 1;
}

#define LAYER_CANDIDATE_DIAGNOSTICS 32u
static unsigned g_layer_candidate_diag_count;
static int g_layer_candidate_diag_limit;

static void note_layer_candidate_skip(const struct vkp_draw *d, int index, int reason,
                                      int scene_w, int scene_h) {
    static int seen[LAYER_CANDIDATE_DIAGNOSTICS][8];
    const int key[8] = {index, reason, scene_w, scene_h, d->dx, d->dy, d->dw, d->dh};
    for (unsigned i = 0; i < g_layer_candidate_diag_count; i++)
        if (!memcmp(seen[i], key, sizeof(key))) return;
    if (g_layer_candidate_diag_count >= LAYER_CANDIDATE_DIAGNOSTICS) {
        if (!g_layer_candidate_diag_limit++) droiddeck_log("layer", "zero-copy: further candidate-rejection details suppressed after %u signatures",
                                                           LAYER_CANDIDATE_DIAGNOSTICS);
        return;
    }
    memcpy(seen[g_layer_candidate_diag_count++], key, sizeof(key));
    const char *why = reason == 1 ? "translucent draw" :
                      reason == 2 ? "image is not DMA-BUF" :
                      reason == 3 ? "source rectangle is outside/invalid" :
                      reason == 4 ? "draw rectangle is outside scene or invalid" :
                                    "not fullscreen and no black backing below";
    droiddeck_log("layer", "zero-copy: candidate draw %d rejected: %s; scene %dx%d, dst %dx%d at %d,%d, src %.2f,%.2f %.2fx%.2f, image %dx%d",
                  index, why, scene_w, scene_h, d->dw, d->dh, d->dx, d->dy,
                  d->sx, d->sy, d->sw, d->sh, vkp_image_width(d->img), vkp_image_height(d->img));
}

static int layer_candidate(const struct draw_list *dl, int scene_w, int scene_h) {
    for (int i = dl->n - 1; i >= 0 && i >= dl->n - 2; i--) {
        const struct vkp_draw *d = &dl->d[i];
        if (d->blend) { note_layer_candidate_skip(d, i, 1, scene_w, scene_h); continue; }
        if (!vkp_image_is_dmabuf(d->img)) { note_layer_candidate_skip(d, i, 2, scene_w, scene_h); continue; }
        if (d->sx < 0 || d->sy < 0 || d->sw < 1.0f || d->sh < 1.0f ||
            d->sx + d->sw >= vkp_image_width(d->img) + 1.0f ||
            d->sy + d->sh >= vkp_image_height(d->img) + 1.0f) {
            note_layer_candidate_skip(d, i, 3, scene_w, scene_h);
            continue;
        }
        if (d->dx == 0 && d->dy == 0 && d->dw == scene_w && d->dh == scene_h) return i;
        if (d->dx < 0 || d->dy < 0 || d->dw <= 0 || d->dh <= 0 || d->dx + d->dw > scene_w ||
            d->dy + d->dh > scene_h) {
            note_layer_candidate_skip(d, i, 4, scene_w, scene_h);
            continue;
        }
        if (!black_fill_below(dl, i)) {
            note_layer_candidate_skip(d, i, 5, scene_w, scene_h);
            continue;
        }
        return i;
    }
    return -1;
}

static void note_copy_scene(const struct draw_list *dl, int scene_w, int scene_h, int pointer) {
    static int said[6];
    const struct vkp_draw *t = dl->n > 0 ? &dl->d[dl->n - 1] : NULL;
    const int now[6] = {dl->n, pointer, t ? t->dw : 0, t ? t->dh : 0, scene_w, scene_h};
    if (!memcmp(now, said, sizeof(said))) return;
    memcpy(said, now, sizeof(said));
    if (pointer)
        droiddeck_log("layer", "zero-copy: copy path while the pointer is drawn into the scene");
    else if (t)
        droiddeck_log("layer", "zero-copy: copy path: no window fills the %dx%d scene on its own (%d surfaces, top one "
                   "%dx%d at %d,%d from %.2f,%.2f %.2fx%.2f of a %dx%d %s buffer%s)", scene_w, scene_h, dl->n, t->dw, t->dh,
                   t->dx, t->dy, t->sx, t->sy, t->sw, t->sh, vkp_image_width(t->img), vkp_image_height(t->img),
                   vkp_image_is_dmabuf(t->img) ? "GPU" : "memory", t->blend ? ", translucent" : "");
}

static struct surface *surface_for_image(const struct vkp_image *img);

static void note_layer_candidate_rejected(const struct draw_list *dl, int scene_w, int scene_h) {
    static int seen[32][14];
    static unsigned seen_count;
    static int limit_logged;
    static time_t window_start;
    struct timespec now_ts;
    const struct vkp_draw *a = dl->n > 0 ? &dl->d[dl->n - 1] : NULL;
    const struct vkp_draw *b = dl->n > 1 ? &dl->d[dl->n - 2] : NULL;
    struct surface *sa = a ? surface_for_image(a->img) : NULL;
    struct surface *sb = b ? surface_for_image(b->img) : NULL;
    const int signature[14] = {
        dl->n, scene_w, scene_h,
        a ? a->dw : 0, a ? a->dh : 0,
        a ? vkp_image_width(a->img) : 0, a ? vkp_image_height(a->img) : 0,
        a ? vkp_image_is_dmabuf(a->img) : 0, a ? a->blend : 0, sa && sa->dmabuf_buf ? 1 : 0,
        b ? b->dw : 0, b ? b->dh : 0, b ? vkp_image_is_dmabuf(b->img) : 0, sb && sb->dmabuf_buf ? 1 : 0
    };
    clock_gettime(CLOCK_MONOTONIC, &now_ts);
    if (!window_start || now_ts.tv_sec - window_start >= 30) {
        seen_count = 0;
        limit_logged = 0;
        window_start = now_ts.tv_sec;
    }
    for (unsigned i = 0; i < seen_count; i++)
        if (!memcmp(signature, seen[i], sizeof(signature))) return;
    if (seen_count >= 32) {
        if (!limit_logged++) droiddeck_log("layer", "zero-copy: further fullscreen-candidate rejection details suppressed after 32 signatures in 30 seconds");
        return;
    }
    memcpy(seen[seen_count++], signature, sizeof(signature));
    char below[48];
    if (b)
        snprintf(below, sizeof(below), "%s %dx%d",
                 vkp_image_is_dmabuf(b->img) ? "DMA-BUF" : "non-DMA-BUF", b->dw, b->dh);
    else
        snprintf(below, sizeof(below), "none");
    droiddeck_log("layer", "zero-copy: no eligible fullscreen DMA-BUF layer candidate: scene %dx%d, %d draws; "
                  "top draw %dx%d at %d,%d image %dx%d %s%s surface=%s dmabuf=%s; "
                  "draw below %s",
                  scene_w, scene_h, dl->n, a ? a->dw : 0, a ? a->dh : 0, a ? a->dx : 0, a ? a->dy : 0,
                  a ? vkp_image_width(a->img) : 0, a ? vkp_image_height(a->img) : 0,
                  a && vkp_image_is_dmabuf(a->img) ? "DMA-BUF" : "non-DMA-BUF",
                  a && a->blend ? " blended" : "",
                  sa ? "associated" : "unassociated",
                  sa && sa->dmabuf_buf ? "yes" : "no",
                  below);
}

static struct surface *surface_for_image(const struct vkp_image *img) {
    struct surface *s;
    wl_list_for_each(s, &g_surfaces, link)
        if (s->dmabuf_buf && s->dmabuf_buf->img == img) return s;
    return NULL;
}

static void note_overlay_result(int ov, struct surface *game, const struct vkp_image *image) {
    if (ov <= 0) sc_layer_hide_overlay();
    if (ov != SC_OVERLAY_SHOWN || !g_overlay_retry_pending || !game || !image) return;
    /* A different Wayland client can draw over Gamescope's still-combined frame. */
    struct surface *overlay = surface_for_image(image);
    if (overlay && overlay != game && wl_resource_get_client(overlay->resource) == wl_resource_get_client(game->resource))
        g_overlay_retry_pending = 0;
}

static struct surface *ahb_layer_only_candidate(int scene_w, int scene_h) {
    static struct {
        const struct surface *surface;
        int reason, scene_w, scene_h, w, h, buf_w, buf_h, x, y, src_set, dst_set, children;
    } seen[32];
    static unsigned seen_count;
    static int limit_logged;
    struct surface *s;
    int w = 0, h = 0, reason = 0;
    if (wl_list_empty(&g_toplevels)) return NULL;
    s = wl_container_of(g_toplevels.prev, s, toplevel_link);
    if (!s->dmabuf_buf) reason = 1;
    else if (s->dmabuf_buf->img) reason = 2;
    else if (!ahb_swapchain_has_ahb(s->dmabuf_buf)) reason = 3;
    else if ((g_desktop && !s->placed) || s->x != 0 || s->y != 0 || s->src_set || s->dst_set) reason = 4;
    else if (!wl_list_empty(&s->children)) reason = 5;
    else if (g_hide_shell && !strcmp(client_name(wl_resource_get_client(s->resource)), "explorer.exe")) reason = 6;
    surface_size(s, &w, &h);
    if (!reason && (w != scene_w || h != scene_h || s->buf_w != scene_w || s->buf_h != scene_h)) reason = 7;
    if (reason) {
        int found = 0;
        for (unsigned i = 0; i < seen_count; i++) {
            if (seen[i].surface == s && seen[i].reason == reason && seen[i].scene_w == scene_w &&
                seen[i].scene_h == scene_h && seen[i].w == w && seen[i].h == h &&
                seen[i].buf_w == s->buf_w && seen[i].buf_h == s->buf_h && seen[i].x == s->x &&
                seen[i].y == s->y && seen[i].src_set == s->src_set && seen[i].dst_set == s->dst_set &&
                seen[i].children == !wl_list_empty(&s->children)) { found = 1; break; }
        }
        if (!found && seen_count < 32) {
            seen[seen_count].surface = s; seen[seen_count].reason = reason;
            seen[seen_count].scene_w = scene_w; seen[seen_count].scene_h = scene_h;
            seen[seen_count].w = w; seen[seen_count].h = h; seen[seen_count].buf_w = s->buf_w; seen[seen_count].buf_h = s->buf_h;
            seen[seen_count].x = s->x; seen[seen_count].y = s->y; seen[seen_count].src_set = s->src_set;
            seen[seen_count].dst_set = s->dst_set; seen[seen_count].children = !wl_list_empty(&s->children);
            seen_count++;
            const char *why = reason == 1 ? "no DMA-BUF buffer" :
                              reason == 2 ? "buffer is already importable by Vulkan" :
                              reason == 3 ? "no registered gralloc AHardwareBuffer" :
                              reason == 4 ? "surface is positioned/cropped/scaled" :
                              reason == 5 ? "surface has child surfaces" :
                              reason == 6 ? "hidden shell surface" : "surface or buffer dimensions differ from scene";
            char name[160]; describe(s, name, sizeof(name));
            droiddeck_log("layer", "zero-copy: AHardwareBuffer-only candidate rejected: %s; %s, scene %dx%d, surface %dx%d at %d,%d, buffer %dx%d, crop=%d destination=%d children=%d",
                          why, name, scene_w, scene_h, w, h, s->x, s->y, s->buf_w, s->buf_h,
                          s->src_set, s->dst_set, !wl_list_empty(&s->children));
        } else if (!found && !limit_logged) {
            limit_logged = 1;
            droiddeck_log("layer", "zero-copy: further AHardwareBuffer-only candidate diagnostics suppressed after 32 signatures");
        }
        return NULL;
    }
    return s;
}


struct hdr_scene {
    struct vkp_hdr_frame hf;
    unsigned char *is_hdr;
    int n_hdr;
    const struct droiddeck_color *color;
    struct surface *who;
    const char *why;
};

static struct surface *hdr_unimported_fullscreen(const struct draw_list *dl, int w, int h) {
    if (!g_hdr_unimported || g_hdr_unimported_below != dl->n) return NULL;
    if (g_hdr_unimported_rect[0] != 0 || g_hdr_unimported_rect[1] != 0 ||
        g_hdr_unimported_rect[2] != w || g_hdr_unimported_rect[3] != h) return NULL;
    return g_hdr_unimported;
}

static int is_hdr_surface(struct surface *s) {
    const struct droiddeck_color *c = s ? droiddeck_color_of(s->resource) : NULL;
    return c && (c->dataspace || c->convert);
}

static int is_raw_hdr_surface(struct surface *s) {
    const struct droiddeck_color *c = s ? droiddeck_color_of(s->resource) : NULL;
    return c && c->dataspace;
}

static int framegen_fits_layer(void) {
    const int64_t rate = (int64_t)g_content_fps * (1 + vkp_framegen_extra_images()) * 1000;
    return g_content_fps > 0 &&
           rate * 100 <= (int64_t)atomic_load(&g_output_refresh_mhz) * (g_framegen_layer ? 108 : 104);
}

static int hdr_plan(const struct draw_list *dl, int w, int h, int fx_on, int framegen, struct hdr_scene *hs) {
    memset(hs, 0, sizeof(*hs));
    if (!droiddeck_color_hdr_open()) return 0;
    struct surface *un = hdr_unimported_fullscreen(dl, w, h);
    if (!un) {
        struct surface *lo = ahb_layer_only_candidate(w, h);
        if (lo && is_raw_hdr_surface(lo)) un = lo;
    }
    if (un && g_zero_copy) { hs->color = droiddeck_color_of(un->resource); hs->who = un; return 3; }
    hs->hf.tonemap = !droiddeck_color_output();
    if (dl->n <= 0 || !(hs->is_hdr = calloc((size_t)dl->n + CURSOR_MAX_DRAWS, 1))) return 0;
    for (int i = 0; i < dl->n; i++) {
        struct surface *s = surface_for_image(dl->d[i].img);
        if (!is_hdr_surface(s)) continue;
        const struct droiddeck_color *c = droiddeck_color_of(s->resource);
        if (c->convert && hs->hf.convert && (hs->hf.convert->gain != c->gain ||
                                             memcmp(hs->hf.convert->to2020, c->to2020, sizeof(c->to2020)) != 0)) {
            static int said;
            if (!said) {
                said = 1;
                droiddeck_log("color", "two windows need different colour conversions in one frame: the upper one is "
                           "shown as SDR");
            }
            continue;
        }
        hs->is_hdr[i] = c->convert ? 2 : 1;
        if (c->convert) hs->hf.convert = c;
        hs->n_hdr++;
        hs->color = c;
        hs->who = s;
    }
    if (!hs->n_hdr) { free(hs->is_hdr); hs->is_hdr = NULL; return 0; }
    if (hs->color->convert) {
        static struct droiddeck_color composed;
        composed = *hs->color;
        composed.dataspace = DROIDDECK_ADATASPACE_BT2020_PQ;
        composed.convert = 0;
        hs->color = &composed;
    }
    hs->hf.is_hdr = hs->is_hdr;
    hs->hf.color = hs->color;
    hs->hf.peak_nits = hs->color->max_cll > 0.0f ? hs->color->max_cll
                     : hs->color->has_st2086 ? hs->color->max_lum : 1000.0f;
    if (framegen) {
        if (!g_zero_copy || !framegen_fits_layer()) return 2;
        hs->why = "frame generation is on";
        return 1;
    }
    int li = g_zero_copy ? layer_candidate(dl, w, h) : -1;
    int over = li >= 0 ? dl->n - 1 - li : 0;
    if (!hs->hf.tonemap && !hs->hf.convert && !fx_on && li >= 0 && hs->is_hdr[li] &&
        (over == 0 || (over == 1 && sc_layer_overlay_affordable())))
        return 0;
    hs->why = hs->hf.tonemap ? "HDR output is switched off in the drawer"
            : fx_on ? "screen effects are on"
            : hs->hf.convert ? "its colours are converted to BT.2020 PQ"
            : !g_zero_copy ? "zero-copy presentation is off"
            : (li >= 0 && hs->is_hdr[li]) ? "a window is above the game and this display cannot compose a second layer"
            : "the HDR game is not one fullscreen window";
    return 1;
}

static void hdr_note_route(int route, const struct hdr_scene *hs) {
    static int said = -1, said_tm = -1;
    static const char *said_why;
    const int tm = route != 0 && !droiddeck_color_output();
    if (route == said && tm == said_tm && (route < 1 || route > 2 || hs->why == said_why)) return;
    int was = said;
    said = route; said_why = hs->why; said_tm = tm;
    char name[160] = "the HDR game";
    if (hs->who) describe(hs->who, name, sizeof(name));
    switch (route) {
    case 1:
        if (tm)
            droiddeck_log("color", "tone-mapped picture for %s: %s - the whole scene is composed and tone-mapped to SDR "
                       "(HDR peak %.0f nits rolled off to SDR white, screen effects applied after it) on the game's "
                       "display layer, untagged", name, hs->why ? hs->why : "?", hs->hf.peak_nits);
        else
            droiddeck_log("color", "HDR picture for %s: %s - the whole scene is composed into one 10-bit PQ BT.2020 picture "
                       "(SDR content at %.0f nits, screen effects applied in 10-bit) on the game's display layer, tagged "
                       "BT2020_PQ", name, hs->why ? hs->why : "?", droiddeck_color_sdr_white());
        break;
    case 2:
        if (g_mirror_capture) {
            droiddeck_log("color", "Mirror: %s is composed through the screen swapchain", name);
            break;
        }
        if (tm)
            droiddeck_log("color", "HDR with frame generation for %s, HDR output switched off: the scene is tone-mapped to "
                       "SDR and presented through an SDR screen swapchain", name);
        else
            droiddeck_log("color", "HDR with frame generation for %s: the scene is composed into PQ and presented through "
                       "the screen swapchain (HDR10 where the surface offers it, else tone-mapped to SDR)", name);
        break;
    case 3:
        if (tm)
            droiddeck_log("color", "HDR output is switched off, but %s's HDR frames cannot be imported by the compositor, "
                       "so nothing can tone-map them: they stay HDR on its own display layer", name);
        break;
    default:
        if (was == 1 || was == 2)
            droiddeck_log("color", "%s is back on its own display layer (no composition needed)", name);
        break;
    }
}

static void hdr_note_precedence(struct surface *hs, int fx_on, int framegen) {
    static int fx_said = -1, fg_said = -1;
    int fx_skip = hs && fx_on, fg_skip = hs && framegen;
    char name[160] = "the game";
    if (hs) describe(hs, name, sizeof(name));
    if (fx_skip != fx_said) {
        if (fx_skip)
            droiddeck_log("color", "screen effects are NOT applied to %s: its HDR frames cannot be imported by the "
                       "compositor, so only its own display layer can show them (as they are)", name);
        else if (fx_said == 1)
            droiddeck_log("color", "screen effects apply to the scene again (no HDR game on its layer, or effects off)");
        fx_said = fx_skip;
    }
    if (fg_skip != fg_said) {
        if (fg_skip)
            droiddeck_log("color", "frame generation is NOT applied to %s: its HDR frames cannot be imported by the "
                       "compositor, so only its own display layer can show them (as they are)", name);
        else if (fg_said == 1)
            droiddeck_log("color", "frame generation applies again (no HDR game on its layer, or frame generation off)");
        fg_said = fg_skip;
    }
}

static void hdr_count_copied(const struct draw_list *dl, const char *reason) {
    for (int i = 0; i < dl->n; i++) {
        struct surface *s = surface_for_image(dl->d[i].img);
        if (!is_hdr_surface(s)) continue;
        char name[160];
        describe(s, name, sizeof(name));
        droiddeck_color_frame_copied(name, reason);
    }
}

#define STREAM_SLOTS 6
static pthread_mutex_t g_stream_lock = PTHREAD_MUTEX_INITIALIZER;
static atomic_int g_stream_on;
static AHardwareBuffer *g_stream_pending;
static struct { AHardwareBuffer *ahb; struct vkp_image *img; uint64_t used; } g_stream_slots[STREAM_SLOTS];
static struct vkp_image *g_stream_img;
static uint64_t g_stream_seq;
static atomic_uint g_stream_frames;

static void stream_forget_all(void) {
    vkp_wait_idle();
    for (int i = 0; i < STREAM_SLOTS; i++) {
        if (g_stream_slots[i].img) vkp_image_destroy(g_stream_slots[i].img);
        if (g_stream_slots[i].ahb) AHardwareBuffer_release(g_stream_slots[i].ahb);
        g_stream_slots[i].img = NULL; g_stream_slots[i].ahb = NULL; g_stream_slots[i].used = 0;
    }
    g_stream_img = NULL;
}

static void stream_take(void) {
    pthread_mutex_lock(&g_stream_lock);
    AHardwareBuffer *ahb = g_stream_pending;
    g_stream_pending = NULL;
    pthread_mutex_unlock(&g_stream_lock);
    if (!ahb) return;
    if (!atomic_load(&g_stream_on)) { AHardwareBuffer_release(ahb); return; }
    int slot = -1, oldest = 0;
    for (int i = 0; i < STREAM_SLOTS; i++) {
        if (g_stream_slots[i].ahb == ahb) { slot = i; break; }
        if (g_stream_slots[i].used < g_stream_slots[oldest].used) oldest = i;
    }
    if (slot >= 0) {
        AHardwareBuffer_release(ahb);
    } else {
        struct vkp_image *img = vkp_image_from_ahb(ahb);
        if (!img) {
            static int said;
            if (!said) { said = 1; droiddeck_log("stream", "a decoded frame could not be imported: nothing to show"); }
            AHardwareBuffer_release(ahb);
            return;
        }
        droiddeck_log("stream", "decoded frame buffer imported (%dx%d)", vkp_image_width(img), vkp_image_height(img));
        slot = oldest;
        if (g_stream_slots[slot].img) {
            vkp_wait_idle();
            if (g_stream_img == g_stream_slots[slot].img) g_stream_img = NULL;
            vkp_image_destroy(g_stream_slots[slot].img);
        }
        if (g_stream_slots[slot].ahb) AHardwareBuffer_release(g_stream_slots[slot].ahb);
        g_stream_slots[slot].ahb = ahb;
        g_stream_slots[slot].img = img;
    }
    g_stream_slots[slot].used = ++g_stream_seq;
    g_stream_img = g_stream_slots[slot].img;
    atomic_fetch_add(&g_stream_frames, 1);
    schedule_render();
}

static void render_stream(void) {
    g_dirty = 0;
    struct vkp_image *img = g_stream_img;
    if (!img) return;
    int w = vkp_image_width(img), h = vkp_image_height(img);
    if (w != g_scene_w || h != g_scene_h) {
        droiddeck_log("stream", "picture %dx%d", w, h);
        g_scene_w = w;
        g_scene_h = h;
    }
    struct vkp_draw d = {.img = img, .sx = 0, .sy = 0, .sw = (float)w, .sh = (float)h, .dx = 0, .dy = 0, .dw = w, .dh = h, .blend = 0};
    vkp_apply_window_request();
    sc_layer_hide();
    int r = vkp_render(w, h, &d, 1);
    if (r == 0) {
        g_stat_frames++;
        static int first;
        if (!first) { first = 1; droiddeck_log("stream", "first stream frame presented"); }
    } else {
        static int failed;
        if (failed++ % 600 == 0) droiddeck_log("stream", "presenting a stream frame failed (%d, %d times)", r, failed);
    }
}

void droiddeck_stream_set(int on) {
    atomic_store(&g_stream_on, on ? 1 : 0);
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 21, on ? 1 : 0, 0, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_stream_frame(AHardwareBuffer *ahb) {
    if (!ahb || !atomic_load(&g_stream_on) || g_input_pipe[1] < 0) return;
    AHardwareBuffer_acquire(ahb);
    pthread_mutex_lock(&g_stream_lock);
    AHardwareBuffer *dropped = g_stream_pending;
    g_stream_pending = ahb;
    pthread_mutex_unlock(&g_stream_lock);
    if (dropped) { AHardwareBuffer_release(dropped); return; }
    struct input_msg m = { 20, 0, 0, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

unsigned droiddeck_stream_frames(void) { return atomic_load(&g_stream_frames); }

static int64_t g_scene_due_ns;

static int scene_held_for_limit(int64_t now, int64_t due, int limit, int unpaced) {
    if (limit <= 0 || unpaced || due <= 0) return 0;
    return now < due - 1000000LL;
}

static int64_t scene_next_due(int64_t now, int64_t due, int limit) {
    if (limit <= 0) return 0;
    const int64_t interval = 1000000000LL / limit;
    return due > 0 && now - due < interval ? due + interval : now + interval;
}

static struct wl_event_source *g_answer_source, *g_pictures_source;
static int on_engine_answer(int fd, uint32_t mask, void *data);
static int on_pictures_finished(int fd, uint32_t mask, void *data);

static void watch_queued_frames(void) {
    struct wl_event_loop *loop = wl_display_get_event_loop(g_display);
    const int answer = vkp_framegen_answer_fd(), pictures = sc_layer_queue_fd();
    if (!g_answer_source && answer >= 0)
        g_answer_source = wl_event_loop_add_fd(loop, answer, WL_EVENT_READABLE, on_engine_answer, NULL);
    if (!g_pictures_source && pictures >= 0)
        g_pictures_source = wl_event_loop_add_fd(loop, pictures, WL_EVENT_READABLE, on_pictures_finished, NULL);
}

static int on_engine_answer(int fd, uint32_t mask, void *data) {
    uint64_t answers;
    if (read(fd, &answers, sizeof(answers)) < 0 && errno != EAGAIN) return 0;
    sc_layer_queue_pump(0);
    watch_queued_frames();
    release_due_buffers();
    arm_release_timer();
    wl_display_flush_clients(g_display);
    return 0;
}

static int on_pictures_finished(int fd, uint32_t mask, void *data) {
    wl_event_source_remove(g_pictures_source);
    g_pictures_source = NULL;
    sc_layer_queue_pump(0);
    watch_queued_frames();
    return 0;
}

static void render_scene(int64_t scene_clock_ns) {
    sc_layer_begin_scene();
    g_scene_due_ns = scene_next_due(scene_clock_ns, g_scene_due_ns, g_fps_limit);
    if (atomic_load(&g_stream_on)) {
        g_dirty_since_ns = 0;
        g_zero_copy_shown = NULL;
        settle_unwaited();
        render_stream();
        return;
    }
    struct draw_list dl = {0};
    struct surface *s;
    int w, h;
    const int64_t t_scene = now_ns();
    int copy = 0;

    if (g_dirty_since_ns) {
        const int64_t wait = t_scene - g_dirty_since_ns;
        g_pace.wait_ns += wait;
        if (wait > g_pace.wait_max_ns) g_pace.wait_max_ns = wait;
        g_pace.renders++;
        g_dirty_since_ns = 0;
    }
    g_dirty = 0;
    if (g_rendered_tick_ns == g_tick_vsync_ns) g_tick_spare = 0;
    g_scene_queues = 0;
    g_rendered_tick_ns = g_tick_vsync_ns;
    g_tick_held = 0;
    g_hud_fresh = 0;
    g_hdr_unimported = NULL;
    wl_list_for_each(s, &g_surfaces, link) s->drawn = 0;
    scene_size(&w, &h);
    if (w != g_scene_w || h != g_scene_h) {
        if (g_desktop) droiddeck_log("desktop", "size %dx%d", w, h);
        else droiddeck_log("desktop", "no desktop: showing %dx%d (largest window)", w, h);
        g_scene_w = w;
        g_scene_h = h;
    }
    if (g_desktop && !g_hide_shell) add_tree(&dl, g_desktop, 0, 0, 0);
    wl_list_for_each(s, &g_toplevels, toplevel_link) {
        if (g_desktop && !s->placed) continue;
        if (g_hide_shell && !strcmp(client_name(wl_resource_get_client(s->resource)), "explorer.exe")) continue;
        add_tree(&dl, s, s->placed ? s->x : 0, s->placed ? s->y : 0, 0);
    }
    int vr_shown = 0;
    wl_list_for_each(s, &g_toplevels, toplevel_link) vr_shown |= s->keep_on_top && s->drawn;
    vkp_cardboard_set_vr_shown(vr_shown);

    int rendered = 0;
    int fx_on = vkp_effects_active();
    int framegen = vkp_framegen_active();
    if (!framegen) vkp_framegen_idle();
    const int cardboard = vkp_cardboard_active();
    struct hdr_scene hs;
    int hdr_route = hdr_plan(&dl, w, h, fx_on, framegen, &hs);
    /* Mirror's PixelCopy cannot see the separate game layer. Keep unimportable frames visible on top. */
    if (g_mirror_capture && hdr_route != 3 && hs.n_hdr > 0) {
        hdr_route = 2;
        hs.why = "Mirror needs the screen swapchain";
    }
    const char *hdr_copy = NULL;
    if (droiddeck_color_hdr_open()) {
        hdr_note_route(hdr_route, &hs);
        hdr_note_precedence(hdr_route == 3 ? hs.who : NULL, fx_on, framegen);
    }
    if (hdr_route == 3) { fx_on = 0; framegen = 0; }
    struct surface *ahb_only = ahb_layer_only_candidate(w, h);
    struct surface *layer_only = ahb_only ? ahb_only : hdr_unimported_fullscreen(&dl, w, h);
    g_scene_layer_only = hdr_route == 3 || layer_only;
    const int bfi = g_bfi_running && !g_scene_layer_only;
    /* The compositor pass BFI needs is route 2; a fullscreen HDR scene on route 0 would lose its HDR there too. */
    if (bfi && (hdr_route == 1 || (hdr_route == 0 && hs.n_hdr > 0))) hdr_route = 2;
    const int cursor_on = hdr_route == 3 || layer_only ? 0 : add_cursor(&dl, w);
    static int cursor_layer_said;
    if (layer_only && atomic_load(&g_cursor_composite) && !cursor_layer_said) {
        cursor_layer_said = 1;
        droiddeck_log("cursor", "the pointer stays out of the picture: the game's frames cannot be imported, "
                      "so the game is shown on its own display layer");
    } else if (!layer_only) {
        cursor_layer_said = 0;
    }
    static int cursor_hdr_said;
    if (cursor_on && hdr_route == 0 && hs.n_hdr > 0 && !cardboard) {
        hdr_route = 2;
        if (!cursor_hdr_said) {
            cursor_hdr_said = 1;
            droiddeck_log("cursor", "the pointer needs a composed scene: the HDR picture goes through the screen "
                          "swapchain instead of the game's own display layer");
        }
    } else {
        cursor_hdr_said = 0;
    }
    g_zero_copy_shown = NULL;
    if (hdr_route == 1 || hdr_route == 2) settle_unwaited();
    if (hdr_route == 1) {
        static int fell_back;
        vkp_apply_window_request();
        sc_layer_hide_overlay();
        const int generated = framegen ? sc_layer_present_generated(dl.d, dl.n, &hs.hf, w, h, 1, hs.color) : 0;
        if (framegen) g_framegen_layer = generated >= 0;
        if (generated > 0 && g_framegen_layer_said != 3) {
            g_framegen_layer_said = 3;
            droiddeck_log("framegen", "generated frames and the composed HDR picture go on the game's display layer");
        }
        if (framegen ? generated >= 0 : sc_layer_present_hdr_scene(dl.d, dl.n, &hs.hf, w, h, hs.color) == 0) {
            rendered = vkp_child_backdrop(w, h) == 0;
            if (fell_back) { fell_back = 0; droiddeck_log("color", "the composed picture is on the game's display layer again"); }
        } else {
            hdr_route = 2;
            if (!fell_back) {
                fell_back = 1;
                droiddeck_log("color", "the composed picture could not go on the game's display layer (no layer, or the "
                           "10-bit pass failed): it goes through the screen swapchain instead until that changes");
            }
        }
    }
    if (hdr_route == 2) {
        int how = 0;
        sc_layer_hide();
        rendered = vkp_render_hdr(w, h, dl.d, dl.n, &hs.hf, &how) == 0;
        copy = 1;
        if (rendered && how == 1) droiddeck_color_frame_shown(hs.color, DROIDDECK_HDR_SWAPCHAIN, 0);
        else if (rendered && how == 2) droiddeck_color_frame_shown(hs.color, DROIDDECK_HDR_TONEMAPPED, 0);
        else if (rendered) hdr_copy = "the HDR composition pass is unavailable on this driver";
    }
    if (hdr_route == 0 && !g_mirror_capture && vkp_quest_layer_presentation() && !framegen && !cardboard && !cursor_on &&
        !ahb_only) {
        settle_unwaited();
        rendered = vkp_render(w, h, dl.d, dl.n) == 0;
    } else if (hdr_route == 0 || hdr_route == 3) {
    const int pass_on = fx_on || framegen;
    tell_overlay_planes(scene_clock_ns);
    const int fg_layer = framegen && !g_mirror_capture && hdr_route == 0 &&
                         (vkp_framegen_queues() || framegen_fits_layer());
    g_framegen_layer = fg_layer;
    /* Linear with the ZeroFG pacer: composed through a plain copy, so the pacer times the game's frames too. */
    const int fg_linear = fg_layer && !fx_on && vkp_effects_linear_pass() && vkp_framegen_pacer_needs_pass();
    const int fx_pass = fx_on || fg_linear;
    int li = (g_zero_copy && !g_mirror_capture && (!framegen || fg_layer) && !bfi && !cardboard && !cursor_on) ? layer_candidate(&dl, w, h) : -1;
    int over = li >= 0 ? dl.n - 1 - li : 0;
    const int fx_blocks = (li >= 0 && fx_pass && over > 0);
    if (fx_blocks) { li = -1; over = 0; }
    const int ov_blocks = (li >= 0 && over > 0 && !fx_blocks && !sc_layer_overlay_affordable());
    if (ov_blocks) { li = -1; over = 0; }
    const int blocked = (framegen && !fg_layer) ? 1 : bfi ? 4 : (fx_blocks ? 2 : (ov_blocks ? 3 : 0));
    if (g_zero_copy && !cursor_on && blocked != g_zero_copy_paused) {
        g_zero_copy_paused = blocked;
        if (blocked == 1)
            droiddeck_log("framegen", "zero-copy paused: frame generation needs the compositor pass");
        else if (blocked == 2)
            droiddeck_log("effects", "zero-copy paused: a window above the game needs the compositor pass for the whole scene");
        else if (blocked == 4)
            droiddeck_log("bfi", "zero-copy paused: black frame insertion needs the compositor pass");
        else if (blocked == 3) {
            const struct vkp_draw *top = &dl.d[dl.n - 1];
            struct surface *ts = surface_for_image(top->img);
            droiddeck_log("layer", "zero-copy paused: a window above the game (%dx%d at %d,%d%s, %s) would need a second "
                                "display layer, which this display cannot compose in hardware - whole scene on the copy path",
                       top->dw, top->dh, top->dx, top->dy, top->blend ? ", translucent" : "",
                       ts ? client_name(wl_resource_get_client(ts->resource)) : "no client surface");
        }
        else
            droiddeck_log("effects", "zero-copy resumed: the game is back on its own display layer");
    }
    struct surface *ls = li >= 0 ? surface_for_image(dl.d[li].img) : NULL;
    const struct vkp_draw *ld = li >= 0 ? &dl.d[li] : NULL;
    if (li < 0) ls = layer_only;
    if (g_zero_copy && li < 0 && !ls && !blocked && !cardboard) {
        if (!cursor_on && !bfi) note_layer_candidate_rejected(&dl, w, h);
        note_copy_scene(&dl, w, h, cursor_on);
    }
    if (cardboard) ls = NULL;
    if (cursor_on) ls = NULL;
    if (bfi) ls = NULL;
    if (ls && pass_on && li < 0 && !g_zero_copy_fx_skip_said) {
        g_zero_copy_fx_skip_said = 1;
        droiddeck_log(framegen ? "framegen" : "effects",
                   "the game's frames cannot be imported by the compositor: shown zero-copy, %s skipped",
                   framegen ? "frame generation" : "effects");
    }
    if (li >= 0 || ls) {
        vkp_apply_window_request();
        int r = -1;
        const int fg_pass = framegen && (fx_pass || vkp_framegen_late_real()) && li >= 0;
        if (framegen && li >= 0) settle_unwaited();
        const int generated = (framegen && li >= 0)
                                  ? sc_layer_present_generated(&dl.d[li], 1, NULL, w, h, fg_pass,
                                                               ls ? droiddeck_surface_color(ls) : NULL) : 0;
        const int layer_say = fg_pass && fg_linear ? 4 : 1 + fg_pass;
        if (generated > 0 && g_framegen_layer_said != layer_say) {
            g_framegen_layer_said = layer_say;
            droiddeck_log("framegen", fg_pass && fg_linear
                       ? "Linear scaling: generated frames and copies of the game's frames go on the game's display layer, "
                         "scaled by the display"
                       : fg_pass
                       ? "generated frames and the game's frames go on the game's display layer straight from the screen effects pass"
                       : "generated frames go on the game's display layer between the game's own frames");
        }
        if (fg_pass)
            r = generated >= 0 ? 0 : -1;
        else if (generated >= 0 && !(fx_on && li >= 0) && ls && ls->dmabuf_buf && ahb_swapchain_has_ahb(ls->dmabuf_buf))
            r = ahb_swapchain_present(ls->dmabuf_buf, ls, w, h, ld);
        if (!fg_pass && generated >= 0 && !fx_on && !framegen && r != 0) {
            if (!ls || !ls->dmabuf_buf)
                note_zero_copy_fallback(ls, NULL, ZERO_COPY_NO_SURFACE_BUFFER, w, h, r);
            else if (!ahb_swapchain_has_ahb(ls->dmabuf_buf))
                note_zero_copy_fallback(ls, ls->dmabuf_buf, ZERO_COPY_NO_GRALLOC_AHB, w, h, r);
            else
                note_zero_copy_fallback(ls, ls->dmabuf_buf, ZERO_COPY_AHB_PRESENT_FAILED, w, h, r);
        }
        if (r == 0 && !fg_pass) g_zero_copy_shown = ls;
        else settle_unwaited();
        int ov = 0, ov_done = 0;
        /* At half refresh an independently latched copy can alternate between one
         * and three ticks. Keep direct buffers first, then use the FIFO swapchain. */
        const int fifo_copy = r != 0 && li >= 0 && !pass_on && !hs.n_hdr && !vkp_quest_layer_presentation() &&
                              vkp_fifo_available() && ls && ls == g_hud_surface &&
                              ls->copy_cadence.steady && ls->copy_cadence.period == nominal_refresh_ns() &&
                              t_scene - ls->copy_cadence.last < 250000000LL && sc_layer_prepare_fifo();
        const int fifo_result = fifo_copy ? vkp_try_fifo_copy(w, h, dl.d, dl.n) : VKP_FIFO_DECLINED;
        if (fifo_copy && fifo_result != 0) ls->copy_cadence = (struct copy_cadence){0};
        if (!fg_pass && generated >= 0 && r != 0 && li >= 0 && fifo_result == VKP_FIFO_DECLINED) {
            if (fx_on) {
                r = sc_layer_present_pass(&dl.d[li], 1, w, h);
            } else {
                r = sc_layer_present(dl.d[li].img, w, h, ld, ls ? droiddeck_surface_color(ls) : NULL,
                                     over == 1 ? &dl.d[li + 1] : NULL, &ov);
                ov_done = 1;
            }
        }
        if (r == 0) {
            if (ls) ls->drawn = 1;
            int go[8];
            if (!ov_done && over == 1 && li >= 0 && vkp_map_draw(&dl.d[li + 1], go))
                ov = sc_layer_present_overlay(dl.d[li + 1].img, go, dl.d[li + 1].blend);
            note_overlay_result(ov, ls, over == 1 && li >= 0 ? dl.d[li + 1].img : NULL);
            if (ov < 0) {
                settle_unwaited();
                sc_layer_hide();
                rendered = vkp_render(w, h, dl.d, dl.n) == 0;
                copy = 1;
                hdr_copy = "the overlay layer refused the window above it";
            } else {
                rendered = vkp_child_backdrop(w, h) == 0;
                g_scene_queues = sc_layer_queues();
            }
        } else {
            settle_unwaited();
            if (!fifo_copy) sc_layer_hide();
            rendered = (fifo_result == VKP_FIFO_DECLINED ? vkp_render(w, h, dl.d, dl.n) : fifo_result) == 0;
            copy = 1;
            if (fifo_copy) {
                if (rendered) sc_layer_hide();
            } else {
                hdr_copy = "its display layer was unavailable this frame";
            }
        }
    } else {
        settle_unwaited();
        sc_layer_hide();
        rendered = vkp_render(w, h, dl.d, dl.n) == 0;
        copy = 1;
        hdr_copy = ov_blocks ? "a window is above it and this display cannot compose a second layer in hardware"
                 : fx_blocks ? "a window is above it and screen effects need the whole scene"
                 : !g_zero_copy ? "zero-copy presentation is off"
                 : framegen ? "frame generation needs the compositor pass"
                 : bfi ? "black frame insertion needs the compositor pass"
                 : "it is not the one fullscreen window (only that one gets its own display layer)";
    }
    }
    free(hs.is_hdr);
    watch_queued_frames();
    if (hdr_copy && rendered && droiddeck_color_hdr_open()) hdr_count_copied(&dl, hdr_copy);
    if (rendered) {
        int64_t t = presented_ns(t_scene);
        g_stat_frames++;
        if (g_hud_new) {
            g_hud_new = 0;
            hud_frame_shown(t);
        }
        wl_list_for_each(s, &g_surfaces, link) {
            if (s->drawn) feedback_present_all(&s->feedback, t);
            else g_pace.undrawn += feedback_discard_all(&s->feedback);
        }
        fire_all_frames();
    } else {
        pace_without_output();
        if (!g_frame_timer)
            g_frame_timer = wl_event_loop_add_timer(wl_display_get_event_loop(g_display),
                                                    on_frame_timer, NULL);
        if (g_frame_timer) wl_event_source_timer_update(g_frame_timer, 16);
    }
    free(dl.d);
    wl_display_flush_clients(g_display);
    if (rendered && copy) g_perf.copy_scenes++;
    g_perf.scenes++;
    const int64_t scene_ns = now_ns() - t_scene;
    g_perf.scene_ns += scene_ns;
    if (scene_ns > g_perf.scene_max_ns) g_perf.scene_max_ns = scene_ns;
}

static int on_fallback_timer(void *data) {
    g_fallback_armed = 0;
    if (!g_dirty) return 0;
    if (scene_held_for_limit(now_ns(), g_scene_due_ns, g_fps_limit, g_release_unpaced)) schedule_render();
    else render_scene(now_ns());
    return 0;
}

static int commit_renders_on(void) {
    return g_render_on_commit && g_release_unpaced && !atomic_load(&g_stream_on) && !vkp_framegen_active() &&
           !g_bfi_running;
}

static int tick_takes_scene(void) {
    return g_rendered_tick_ns != g_tick_vsync_ns || (g_tick_spare && g_scene_queues);
}

static int render_on_commit(void) {
    return commit_renders_on() && !g_render_idle && tick_takes_scene();
}

static void schedule_render(void) {
    if (!g_dirty && !g_dirty_since_ns) g_dirty_since_ns = now_ns();
    g_dirty = 1;
    if (!g_display) return;
    const int resumed = droiddeck_vsync_wake();
    if ((resumed && render_on_commit()) || (g_last_vsync_ns && now_ns() - g_last_vsync_ns < 100000000LL)) {
        if (render_on_commit())
            g_render_idle = wl_event_loop_add_idle(wl_display_get_event_loop(g_display), on_commit_idle, NULL);
        return;
    }
    if (g_fallback_armed) return;
    if (!g_fallback_timer)
        g_fallback_timer = wl_event_loop_add_timer(wl_display_get_event_loop(g_display),
                                                   on_fallback_timer, NULL);
    if (!g_fallback_timer) return;
    g_fallback_armed = 1;
    wl_event_source_timer_update(g_fallback_timer, 8);
}

static int scene_waits_for_game(int64_t now) {
    return g_hud_surface && !g_hud_fresh && now - g_hud_last_ns < 100000000LL && vkp_framegen_active();
}

static void on_commit_idle(void *data) {
    g_render_idle = NULL;
    if (!g_dirty || !commit_renders_on() || !tick_takes_scene() || scene_waits_for_game(now_ns())) return;
    g_pace.commit_renders++;
    render_scene(now_ns());
}

/* Black frame insertion strobes on the display's refresh tick and paces the game to the lit refresh,
 * the design of BFI Presenter by artzox (https://github.com/artzox/BFI-Presenter, GPL-3.0), after Blur Busters'
 * research on MPRT and motion blur (https://blurbusters.com). No BFI Presenter code is used. */
/* The panel's refresh from its display mode, not the measured tick rate: BFI's own presents can make ticks run
 * late under load, and a measured rate would then dip under the limit and switch BFI off and on many times a
 * second. 99 Hz lets panels that report 99.9 Hz for 100 Hz through. */
#define BFI_MIN_REFRESH_MHZ 99000

static const char *bfi_blocked(void) {
    if (atomic_load(&g_stream_on)) return "the picture is being streamed";
    if (vkp_framegen_active()) return "frame generation is on";
    if (vkp_cardboard_active()) return "Cardboard VR is on";
    if (vkp_quest_layer_presentation()) return "this headset composes its own layers";
    if (g_scene_layer_only) return "the game's frames cannot be imported, so it is shown on its own display layer";
    if (atomic_load(&g_output_refresh_mhz) < BFI_MIN_REFRESH_MHZ) return "the screen runs below 100 Hz";
    return NULL;
}

static void bfi_update(void) {
    const char *why = g_bfi ? bfi_blocked() : NULL;
    const int run = g_bfi && !why;
    if (g_bfi && why && why != g_bfi_blocked)
        droiddeck_log("bfi", "black frame insertion waits: %s", why);
    g_bfi_blocked = why;
    if (run == g_bfi_running) return;
    g_bfi_running = run;
    g_bfi_phase = 0;
    g_dirty = 1;
    if (run) {
        const int mhz = atomic_load(&g_output_refresh_mhz);
        droiddeck_log("bfi", "black frame insertion on: %.0f Hz screen, a black refresh after every picture, "
                   "the game is paced to %.0f fps", mhz / 1000.0, mhz / 2000.0);
    } else {
        /* Lit refreshes advanced the frame deadline without being held to it; a stale one would stall rendering. */
        g_scene_due_ns = 0;
        droiddeck_log("bfi", "black frame insertion off");
    }
}

static void bfi_tick(void) {
    /* A capture copies the surface's last buffer: present pictures only, still composed into that surface. */
    if (g_bfi_picture_hold) {
        g_bfi_phase = 0;
        g_bfi_stats.lit++;
        render_scene(now_ns());
    } else if ((g_bfi_phase++ & 1) == 0) {
        g_bfi_stats.lit++;
        render_scene(now_ns());
    } else if (vkp_render_plain(g_scene_w, g_scene_h) == 0) {
        g_bfi_stats.dark++;
    } else {
        g_bfi_stats.failed++;
    }
}

static void on_vsync(int64_t frame_time_ns) {
    int64_t now = now_ns();
    g_perf.ticks++;
    if (frame_time_ns > 0 && now >= frame_time_ns) {
        const int64_t late = now - frame_time_ns;
        g_pace.ticks++;
        g_pace.tick_late_ns += late;
        if (late > g_pace.tick_late_max_ns) g_pace.tick_late_max_ns = late;
        if (late > 2000000LL) g_pace.ticks_late_2ms++;
    }
    if (g_last_vsync_ns) {
        int64_t d = now - g_last_vsync_ns;
        if (d > 3000000LL && d < 40000000LL) g_refresh_ns = (g_refresh_ns * 7 + d) / 8;
    }
    g_last_vsync_ns = now;
    g_tick_spare = g_rendered_tick_ns != g_tick_vsync_ns;
    g_tick_vsync_ns = frame_time_ns;
    int tick_change = 0;
    if (vkp_apply_window_request()) tick_change = 1;
    if (vkp_effects_sync()) tick_change = 1;
    if (vkp_cardboard_pose_changed()) tick_change = 1;
    if (tick_change) g_dirty = 1;
    bfi_update();
    if (g_bfi_running) {
        g_tick_held = 0;
        bfi_tick();
        return;
    }
    if (g_tick_held && g_dirty) g_hold_missed_ns = now;
    g_tick_held = 0;
    if (!tick_change && commit_renders_on() && g_dirty_since_ns && now - g_dirty_since_ns < g_refresh_ns &&
        now - g_hold_missed_ns >= HOLD_RETRY_NS) {
        g_tick_held = 1;
        return;
    }
    if (!g_dirty) {
        vkp_retry_backdrop(now);
        if (!g_bfi && !vkp_cardboard_active() && !vkp_backdrop_pending()) droiddeck_vsync_idle_tick();
        return;
    }
    int64_t clock_ns = now;
    /* A late callback must not move a capped composition deadline off its display tick. */
    if (g_fps_limit > 0 && !g_release_unpaced && !g_zero_copy && !atomic_load(&g_stream_on) &&
        !vkp_framegen_active() && frame_time_ns > 0 && frame_time_ns <= now &&
        now - frame_time_ns < nominal_refresh_ns())
        clock_ns = frame_time_ns;
    if (scene_held_for_limit(clock_ns, g_scene_due_ns, g_fps_limit, g_release_unpaced)) return;
    if (!scene_waits_for_game(now)) render_scene(clock_ns);
}


static uint32_t now_ms(void) {
    return droiddeck_clock_domain_now_ms();
}

static void pointer_set_cursor(struct wl_client *c, struct wl_resource *r, uint32_t serial,
                               struct wl_resource *surface, int32_t hx, int32_t hy) {
    if (!surface) {
        if (g_cursor_surface) g_cursor_surface->role = ROLE_NONE;
        g_cursor_surface = NULL;
        cursor_publish_hidden();
        if (atomic_load(&g_cursor_composite)) schedule_render();
        return;
    }
    struct surface *s = wl_resource_get_user_data(surface);
    if (!s) return;
    if (s->role != ROLE_NONE && s->role != ROLE_CURSOR) return;
    s->role = ROLE_CURSOR;
    g_cursor_surface = s;
    pthread_mutex_lock(&g_cursor_lock);
    g_cursor_hx = hx;
    g_cursor_hy = hy;
    pthread_mutex_unlock(&g_cursor_lock);
    struct wl_resource *buffer = surface_take_idle(s);
    if (buffer) {
        cursor_publish_buffer(s, buffer);
        send_buffer_release(buffer);
    } else if (g_cursor_shown == s) {
        cursor_publish_shown();
    } else if (s->idle_px) {
        cursor_publish_pixels((const uint8_t *)s->idle_px, s->idle_w, s->idle_h, (size_t)s->idle_w * 4, hx, hy);
        g_cursor_shown = s;
    }
    if (atomic_load(&g_cursor_composite)) schedule_render();
}
static void pointer_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_pointer_interface pointer_impl = {
    .set_cursor = pointer_set_cursor, .release = pointer_release,
};
static void pointer_res_destroy(struct wl_resource *r) {
    constraints_pointer_gone(r);
    relative_pointers_pointer_gone(r);
    for (int i = 0; i < g_nptrs; i++)
        if (g_ptrs[i].ptr == r) { g_ptrs[i] = g_ptrs[--g_nptrs]; break; }
}

static void keyboard_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_keyboard_interface keyboard_impl = { .release = keyboard_release };
static void keyboard_res_destroy(struct wl_resource *r) {
    for (int i = 0; i < g_nkbs; i++)
        if (g_kbs[i].kb == r) { g_kbs[i] = g_kbs[--g_nkbs]; break; }
}
static void touch_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_touch_interface touch_impl = { .release = touch_release };
static void touch_res_destroy(struct wl_resource *r) {
    for (int i = 0; i < g_ntouches; i++)
        if (g_touches[i].touch == r) { g_touches[i] = g_touches[--g_ntouches]; break; }
    publish_query_state();
}

static void seat_get_pointer(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *p = wl_resource_create(c, &wl_pointer_interface, wl_resource_get_version(r), id);
    if (!p) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(p, &pointer_impl, NULL, pointer_res_destroy);
    if (g_nptrs < MAX_PTRS) { g_ptrs[g_nptrs].ptr = p; g_ptrs[g_nptrs].focus = NULL; g_nptrs++; }
}
static void seat_get_keyboard(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *k = wl_resource_create(c, &wl_keyboard_interface, wl_resource_get_version(r), id);
    if (!k) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(k, &keyboard_impl, NULL, keyboard_res_destroy);
    if (g_nkbs < MAX_PTRS) { g_kbs[g_nkbs].kb = k; g_kbs[g_nkbs].focus = NULL; g_nkbs++; }
    const char *rt = getenv("XDG_RUNTIME_DIR");
    char path[512];
    snprintf(path, sizeof(path), "%s/keymap.xkb", rt ? rt : ".");
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        struct stat st;
        if (fstat(fd, &st) == 0 && st.st_size > 0)
            wl_keyboard_send_keymap(k, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, (uint32_t)st.st_size);
        close(fd);
    } else {
        WLOGE("keymap open failed: %s", path);
    }
    if (wl_resource_get_version(k) >= WL_KEYBOARD_REPEAT_INFO_SINCE_VERSION)
        wl_keyboard_send_repeat_info(k, 25, 500);
}
static void seat_get_touch(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *t = wl_resource_create(c, &wl_touch_interface, wl_resource_get_version(r), id);
    if (!t) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(t, &touch_impl, NULL, touch_res_destroy);
    if (g_ntouches < MAX_PTRS) {
        g_touches[g_ntouches].touch = t;
        g_touches[g_ntouches].focus = NULL;
        g_ntouches++;
    }
    publish_query_state();
}
static void seat_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_seat_interface seat_impl = {
    .get_pointer = seat_get_pointer, .get_keyboard = seat_get_keyboard,
    .get_touch = seat_get_touch, .release = seat_release,
};
static void bind_seat(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_seat_interface, ver, id);
    wl_resource_set_implementation(r, &seat_impl, NULL, NULL);
    wl_seat_send_capabilities(r, WL_SEAT_CAPABILITY_POINTER | WL_SEAT_CAPABILITY_KEYBOARD | WL_SEAT_CAPABILITY_TOUCH);
    if (ver >= 2) wl_seat_send_name(r, "droiddeck-seat");
}

static struct seat_pointer *pointer_for(struct wl_client *client) {
    for (int i = 0; i < g_nptrs; i++)
        if (wl_resource_get_client(g_ptrs[i].ptr) == client) return &g_ptrs[i];
    return NULL;
}
static struct seat_keyboard *keyboard_for(struct wl_client *client) {
    for (int i = 0; i < g_nkbs; i++)
        if (wl_resource_get_client(g_kbs[i].kb) == client) return &g_kbs[i];
    return NULL;
}

#define for_each_pointer_of(client, sp) \
    for (int _i = 0; _i < g_nptrs; _i++) \
        if (((sp) = &g_ptrs[_i]), wl_resource_get_client((sp)->ptr) == (client))
#define for_each_keyboard_of(client, sk) \
    for (int _i = 0; _i < g_nkbs; _i++) \
        if (((sk) = &g_kbs[_i]), wl_resource_get_client((sk)->kb) == (client))
#define for_each_touch_of(client, st) \
    for (int _i = 0; _i < g_ntouches; _i++) \
        if (((st) = &g_touches[_i]), wl_resource_get_client((st)->touch) == (client))

static struct surface *toplevel_at(double x, double y) {
    struct surface *s;
    wl_list_for_each_reverse(s, &g_toplevels, toplevel_link) {
        int w, h, sx = s->placed ? s->x : 0, sy = s->placed ? s->y : 0;
        surface_size(s, &w, &h);
        if (x >= sx && y >= sy && x < sx + w && y < sy + h) return s;
    }
    return NULL;
}

static void pointer_focus(struct wl_resource *target, wl_fixed_t fx, wl_fixed_t fy) {
    struct wl_client *client = wl_resource_get_client(target);
    for (int i = 0; i < g_nptrs; i++) {
        if (!g_ptrs[i].focus || g_ptrs[i].focus == target) continue;
        wl_pointer_send_leave(g_ptrs[i].ptr, wl_display_next_serial(g_display), g_ptrs[i].focus);
        if (wl_resource_get_version(g_ptrs[i].ptr) >= WL_POINTER_FRAME_SINCE_VERSION)
            wl_pointer_send_frame(g_ptrs[i].ptr);
        g_ptrs[i].focus = NULL;
    }
    struct seat_pointer *sp;
    int entered = 0;
    for_each_pointer_of(client, sp) {
        if (sp->focus == target) continue;
        sp->focus = target;
        wl_pointer_send_enter(sp->ptr, wl_display_next_serial(g_display), target, fx, fy);
        entered = 1;
    }
    if (entered) constraints_focus_entered(target, client);
}

static void keyboard_focus_impl(struct wl_resource *target, int notify_clipboard, int include_held) {
    struct wl_client *client = wl_resource_get_client(target);
    struct seat_keyboard *sk;
    int need = 0;
    for_each_keyboard_of(client, sk) if (sk->focus != target) need = 1;
    if (!need) return;
    for (int i = 0; i < g_nkbs; i++) {
        if (!g_kbs[i].focus || g_kbs[i].focus == target) continue;
        wl_keyboard_send_leave(g_kbs[i].kb, wl_display_next_serial(g_display), g_kbs[i].focus);
        g_kbs[i].focus = NULL;
    }
    struct wl_array keys;
    wl_array_init(&keys);
    if (include_held) {
        for (int i = 0; i < MAX_KEY_CLIENT_HOLDS; i++) {
            if (g_key_client_holds[i].client != client) continue;
            for (uint32_t code = 0; code < (uint32_t)(sizeof(g_keys_down) * 8); code++) {
                if (!(g_key_client_holds[i].down[code >> 3] & (1u << (code & 7)))) continue;
                uint32_t *held = wl_array_add(&keys, sizeof(*held));
                if (held) *held = code;
            }
            break;
        }
    }
    for_each_keyboard_of(client, sk) {
        if (sk->focus == target) continue;
        sk->focus = target;
        wl_keyboard_send_enter(sk->kb, wl_display_next_serial(g_display), target, &keys);
        wl_keyboard_send_modifiers(sk->kb, wl_display_next_serial(g_display),
                                   g_mods_depressed, 0, g_mods_locked, 0);
    }
    wl_array_release(&keys);
    if (notify_clipboard) droiddeck_clipboard_keyboard_focus(client);
}

static void keyboard_focus(struct wl_resource *target) {
    keyboard_focus_impl(target, 1, 0);
}

static void notify_focused_modifiers(void) {
    for (int i = 0; i < g_nkbs; i++) {
        if (!g_kbs[i].focus) continue;
        wl_keyboard_send_modifiers(g_kbs[i].kb, wl_display_next_serial(g_display),
                                   g_mods_depressed, 0, g_mods_locked, 0);
    }
}


struct constraint {
    struct wl_list link;
    struct wl_resource *resource;
    struct wl_resource *pointer;
    struct surface *surface;
    int is_lock;
    uint32_t lifetime;
    int active;
    int defunct;
    struct region region, pending_region;
    int pending_region_set;
    int hint_set, pending_hint_set;
    double hint_x, hint_y, pending_hint_x, pending_hint_y;
    int gave_keys;
};
static struct wl_list g_constraints;
static struct constraint *g_active_constraint;

struct relative_pointer {
    struct wl_list link;
    struct wl_resource *resource;
    struct wl_resource *pointer;
};
static struct wl_list g_relative_pointers;

static double g_ptr_x, g_ptr_y;
static int g_ptr_known;
static double g_raw_x, g_raw_y;
static int g_raw_valid;

static int pointer_locked_for_cursor(void) {
    return g_active_constraint && g_active_constraint->is_lock;
}

static int cursor_scene_positions(int scene_w, int source, int ptr_x, int hx, int out[2]) {
    out[0] = ptr_x - hx; out[1] = -1;
    if (source != CARDBOARD_SOURCE_SBS || scene_w <= 1) return 1;
    const int half = scene_w / 2;
    out[1] = (ptr_x < half ? ptr_x + half : ptr_x - half) - hx;
    return 2;
}

static int cursor_clip_to_eye(int scene_w, int eye, int x0, int w, int *dx, int *sx, int *dw) {
    int left = x0, right = x0 + w;
    if (eye >= 0 && scene_w > 1) {
        const int half = scene_w / 2;
        const int band = eye ? half : 0;
        if (left < band) left = band;
        if (right > band + half) right = band + half;
    }
    if (right <= left) return 0;
    *dx = left;
    *sx = left - x0;
    *dw = right - left;
    return 1;
}

static int add_cursor(struct draw_list *dl, int scene_w) {
    if (!atomic_load(&g_cursor_composite) || !g_ptr_known || pointer_locked_for_cursor()) return 0;

    int hidden, w, h, hx, hy, serial;
    uint32_t *copy = NULL;
    pthread_mutex_lock(&g_cursor_lock);
    hidden = g_cursor_hidden;
    w = g_cursor_w; h = g_cursor_h;
    hx = g_cursor_hx; hy = g_cursor_hy;
    serial = g_cursor_serial;
    if (!hidden && w > 0 && h > 0 && serial != g_cursor_img_serial) {
        copy = malloc((size_t)w * (size_t)h * 4);
        if (copy) memcpy(copy, g_cursor_px, (size_t)w * (size_t)h * 4);
    }
    pthread_mutex_unlock(&g_cursor_lock);
    if (hidden || w <= 0 || h <= 0) return 0;

    if (copy) {
        if (g_cursor_img && (g_cursor_img_w != w || g_cursor_img_h != h)) {
            vkp_wait_idle();
            vkp_image_destroy(g_cursor_img);
            g_cursor_img = NULL;
        }
        if (!g_cursor_img) g_cursor_img = vkp_image_create_shm(w, h);
        if (g_cursor_img) {
            g_cursor_img_w = w; g_cursor_img_h = h;
            vkp_image_upload_shm(g_cursor_img, copy, w * 4);
            g_cursor_img_serial = serial;
        }
        free(copy);
    }
    if (!g_cursor_img || g_cursor_img_serial != serial) return 0;

    int xs[CURSOR_MAX_DRAWS];
    const int source = vkp_cardboard_source();
    const int ptr_x = (int)(g_ptr_x + 0.5);
    const int count = cursor_scene_positions(scene_w, source, ptr_x, hx, xs);
    static int said_w = -1, said_source = -1, said_count = -1;
    if (scene_w != said_w || source != said_source || count != said_count) {
        said_w = scene_w; said_source = source; said_count = count;
        droiddeck_log("cursor", "pointer drawn %d time(s) in a %d wide scene (%s picture)", count, scene_w,
                      source == CARDBOARD_SOURCE_SBS ? "side-by-side" : "single");
    }
    if (dl->n + count > dl->cap) {
        int cap = dl->cap ? dl->cap : 32;
        while (cap < dl->n + count) cap *= 2;
        struct vkp_draw *d = realloc(dl->d, (size_t)cap * sizeof(*d));
        if (!d) return 0;
        dl->d = d; dl->cap = cap;
    }
    const int sbs = source == CARDBOARD_SOURCE_SBS && scene_w > 1;
    const int pointer_eye = ptr_x < scene_w / 2 ? 0 : 1;
    int appended = 0;
    for (int i = 0; i < count; i++) {
        int dx, sx, cw;
        const int eye = sbs ? (i ? 1 - pointer_eye : pointer_eye) : -1;
        if (!cursor_clip_to_eye(scene_w, eye, xs[i], w, &dx, &sx, &cw)) continue;
        dl->d[dl->n++] = (struct vkp_draw){g_cursor_img, (float)sx, 0, (float)cw, (float)h,
                                           dx, (int)(g_ptr_y + 0.5) - hy, cw, h, 1};
        appended++;
    }
    return appended ? 1 : 0;
}

extern void droiddeck_on_pointer_lock(int locked, int x, int y);

static void sync_lock_notify(void) {
    static int last;
    int locked = g_active_constraint && g_active_constraint->is_lock;
    if (locked == last) return;
    last = locked;
    droiddeck_on_pointer_lock(locked, (int)g_ptr_x, (int)g_ptr_y);
    if (atomic_load(&g_cursor_composite)) schedule_render();
}

static void constraint_describe(const struct constraint *k, char *out, size_t size) {
    if (k->surface) describe(k->surface, out, size);
    else snprintf(out, size, "a closed window");
}

static void constraint_origin(const struct constraint *k, int *x, int *y) {
    *x = *y = 0;
    if (k->surface && k->surface != g_desktop && k->surface->placed) { *x = k->surface->x; *y = k->surface->y; }
}

static void confine_clamp(const struct constraint *k, double *x, double *y) {
    int ox, oy, w, h, rx = 0, ry = 0, rw, rh;
    if (!k->surface) return;
    constraint_origin(k, &ox, &oy);
    surface_size(k->surface, &w, &h);
    rw = w; rh = h;
    if (k->region.set) {
        int x2 = rx + rw < k->region.x + k->region.w ? rx + rw : k->region.x + k->region.w;
        int y2 = ry + rh < k->region.y + k->region.h ? ry + rh : k->region.y + k->region.h;
        if (k->region.x > rx) rx = k->region.x;
        if (k->region.y > ry) ry = k->region.y;
        rw = x2 - rx; rh = y2 - ry;
    }
    if (rw <= 0 || rh <= 0) return;
    if (*x < ox + rx) *x = ox + rx;
    if (*x > ox + rx + rw - 1) *x = ox + rx + rw - 1;
    if (*y < oy + ry) *y = oy + ry;
    if (*y > oy + ry + rh - 1) *y = oy + ry + rh - 1;
}

static void constraint_send_state(struct constraint *k, int on) {
    if (k->is_lock) {
        if (on) zwp_locked_pointer_v1_send_locked(k->resource);
        else zwp_locked_pointer_v1_send_unlocked(k->resource);
    } else {
        if (on) zwp_confined_pointer_v1_send_confined(k->resource);
        else zwp_confined_pointer_v1_send_unconfined(k->resource);
    }
}

static void constraint_end(struct constraint *k, int tell_client, const char *why) {
    char name[160];
    if (!k->active) return;
    k->active = 0;
    if (g_active_constraint == k) g_active_constraint = NULL;
    if (k->lifetime == ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT) k->defunct = 1;
    if (k->is_lock && k->hint_set && k->surface) {
        int ox, oy;
        constraint_origin(k, &ox, &oy);
        g_ptr_x = ox + k->hint_x;
        g_ptr_y = oy + k->hint_y;
        g_ptr_known = 1;
    }
    g_raw_valid = 0;
    if (k->gave_keys) {
        k->gave_keys = 0;
        for (int i = 0; i < g_nkbs; i++) {
            if (!k->surface || g_kbs[i].focus != k->surface->resource) continue;
            wl_keyboard_send_leave(g_kbs[i].kb, wl_display_next_serial(g_display), g_kbs[i].focus);
            g_kbs[i].focus = NULL;
        }
    }
    if (tell_client) constraint_send_state(k, 0);
    constraint_describe(k, name, sizeof(name));
    droiddeck_log("pointer", "%s: %s (%s), pointer at %d,%d", k->is_lock ? "unlocked" : "unconfined",
               name, why, (int)g_ptr_x, (int)g_ptr_y);
    sync_lock_notify();
}

static void constraint_activate(struct constraint *k) {
    char name[160];
    int ox, oy;
    if (k->active || k->defunct || !k->surface || !k->pointer) return;
    if (g_active_constraint && g_active_constraint != k)
        constraint_end(g_active_constraint, 1, "replaced by a newer request");
    k->active = 1;
    g_active_constraint = k;
    const double was_x = g_ptr_x, was_y = g_ptr_y;
    if (!k->is_lock) confine_clamp(k, &g_ptr_x, &g_ptr_y);
    if ((g_ptr_x != was_x || g_ptr_y != was_y) && atomic_load(&g_cursor_composite))
        schedule_render();
    constraint_origin(k, &ox, &oy);
    pointer_focus(k->surface->resource, wl_fixed_from_double(g_ptr_x - ox), wl_fixed_from_double(g_ptr_y - oy));
    int focused = 0;
    for (int i = 0; i < g_nkbs; i++) if (g_kbs[i].focus) focused = 1;
    if (k->is_lock && !focused && keyboard_for(wl_resource_get_client(k->surface->resource))) {
        keyboard_focus(k->surface->resource);
        k->gave_keys = 1;
    }
    constraint_send_state(k, 1);
    constraint_describe(k, name, sizeof(name));
    if (k->is_lock)
        droiddeck_log("pointer", "locked: %s (%s), pointer frozen at %d,%d", name,
                   k->lifetime == ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT ? "oneshot" : "persistent",
                   (int)g_ptr_x, (int)g_ptr_y);
    else if (k->region.set)
        droiddeck_log("pointer", "confined: %s (%s) to %dx%d at %d,%d of the window", name,
                   k->lifetime == ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT ? "oneshot" : "persistent",
                   k->region.w, k->region.h, k->region.x, k->region.y);
    else
        droiddeck_log("pointer", "confined: %s (%s) to the whole window", name,
                   k->lifetime == ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT ? "oneshot" : "persistent");
    sync_lock_notify();
    wl_display_flush_clients(g_display);
}

static void constraints_focus_entered(struct wl_resource *target, struct wl_client *client) {
    struct constraint *k;
    if (g_active_constraint) return;
    wl_list_for_each(k, &g_constraints, link) {
        if (k->active || k->defunct || !k->surface || !k->pointer) continue;
        if (k->surface->resource != target || wl_resource_get_client(k->pointer) != client) continue;
        constraint_activate(k);
        return;
    }
}

static void constraints_surface_gone(struct surface *s) {
    struct constraint *k;
    wl_list_for_each(k, &g_constraints, link) {
        if (k->surface != s) continue;
        constraint_end(k, 1, "window closed");
        k->surface = NULL;
        k->defunct = 1;
    }
}

static void constraints_pointer_gone(struct wl_resource *pointer) {
    struct constraint *k;
    wl_list_for_each(k, &g_constraints, link) {
        if (k->pointer != pointer) continue;
        constraint_end(k, 1, "pointer released");
        k->pointer = NULL;
        k->defunct = 1;
    }
}

static void constraints_surface_commit(struct surface *s) {
    struct constraint *k;
    const double was_x = g_ptr_x, was_y = g_ptr_y;
    wl_list_for_each(k, &g_constraints, link) {
        if (k->surface != s) continue;
        if (k->pending_hint_set) {
            k->hint_set = 1;
            k->hint_x = k->pending_hint_x;
            k->hint_y = k->pending_hint_y;
            k->pending_hint_set = 0;
            if (k->active && k->is_lock) {
                int ox, oy;
                constraint_origin(k, &ox, &oy);
                g_ptr_x = ox + k->hint_x;
                g_ptr_y = oy + k->hint_y;
                g_ptr_known = 1;
                if (log_budget())
                    droiddeck_log("pointer", "position hint: pointer moved to %d,%d", (int)g_ptr_x, (int)g_ptr_y);
            }
        }
        if (k->pending_region_set) {
            k->region = k->pending_region;
            k->pending_region_set = 0;
            if (k->active && !k->is_lock) confine_clamp(k, &g_ptr_x, &g_ptr_y);
        }
    }
    if ((g_ptr_x != was_x || g_ptr_y != was_y) && atomic_load(&g_cursor_composite))
        schedule_render();
}

static void constraint_resource_destroy(struct wl_resource *r) {
    struct constraint *k = wl_resource_get_user_data(r);
    if (!k) return;
    constraint_end(k, 0, "released by the program");
    wl_list_remove(&k->link);
    free(k);
}

static void constraint_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void locked_pointer_set_cursor_position_hint(struct wl_client *c, struct wl_resource *r,
                                                    wl_fixed_t x, wl_fixed_t y) {
    struct constraint *k = wl_resource_get_user_data(r);
    if (!k) return;
    k->pending_hint_set = 1;
    k->pending_hint_x = wl_fixed_to_double(x);
    k->pending_hint_y = wl_fixed_to_double(y);
}
static void locked_pointer_set_region(struct wl_client *c, struct wl_resource *r, struct wl_resource *region) {
}
static const struct zwp_locked_pointer_v1_interface locked_pointer_impl = {
    .destroy = constraint_destroy_req,
    .set_cursor_position_hint = locked_pointer_set_cursor_position_hint,
    .set_region = locked_pointer_set_region,
};
static void confined_pointer_set_region(struct wl_client *c, struct wl_resource *r, struct wl_resource *region) {
    struct constraint *k = wl_resource_get_user_data(r);
    struct region *rg = region ? wl_resource_get_user_data(region) : NULL;
    if (!k) return;
    k->pending_region_set = 1;
    if (rg) k->pending_region = *rg;
    else memset(&k->pending_region, 0, sizeof(k->pending_region));
}
static const struct zwp_confined_pointer_v1_interface confined_pointer_impl = {
    .destroy = constraint_destroy_req,
    .set_region = confined_pointer_set_region,
};

static void constraint_create(struct wl_client *c, struct wl_resource *r, uint32_t id,
                              struct wl_resource *surface_res, struct wl_resource *pointer_res,
                              struct wl_resource *region_res, uint32_t lifetime, int is_lock) {
    struct surface *s = wl_resource_get_user_data(surface_res);
    struct constraint *k;
    struct wl_resource *res;
    char name[160];

    wl_list_for_each(k, &g_constraints, link) {
        if (k->defunct || k->surface != s || k->pointer != pointer_res) continue;
        wl_resource_post_error(r, ZWP_POINTER_CONSTRAINTS_V1_ERROR_ALREADY_CONSTRAINED,
                               "the surface already has a pointer constraint for this pointer");
        return;
    }
    res = wl_resource_create(c, is_lock ? &zwp_locked_pointer_v1_interface : &zwp_confined_pointer_v1_interface,
                             wl_resource_get_version(r), id);
    if (!res || !(k = calloc(1, sizeof(*k)))) { wl_client_post_no_memory(c); return; }
    k->resource = res;
    k->pointer = pointer_res;
    k->surface = s;
    k->is_lock = is_lock;
    k->lifetime = lifetime == ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT
                  ? ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT : ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT;
    if (!is_lock && region_res) {
        struct region *rg = wl_resource_get_user_data(region_res);
        if (rg) k->region = *rg;
    }
    wl_resource_set_implementation(res, is_lock ? (const void *)&locked_pointer_impl : (const void *)&confined_pointer_impl,
                                   k, constraint_resource_destroy);
    wl_list_insert(g_constraints.prev, &k->link);
    if (!s) { k->defunct = 1; return; }
    constraint_describe(k, name, sizeof(name));
    droiddeck_log("pointer", "%s requested by %s for %s", is_lock ? "lock" : "confine", client_name(c), name);
    constraint_activate(k);
}

static void pointer_constraints_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void pointer_constraints_lock_pointer(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                             struct wl_resource *surface, struct wl_resource *pointer,
                                             struct wl_resource *region, uint32_t lifetime) {
    constraint_create(c, r, id, surface, pointer, region, lifetime, 1);
}
static void pointer_constraints_confine_pointer(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                                struct wl_resource *surface, struct wl_resource *pointer,
                                                struct wl_resource *region, uint32_t lifetime) {
    constraint_create(c, r, id, surface, pointer, region, lifetime, 0);
}
static const struct zwp_pointer_constraints_v1_interface pointer_constraints_impl = {
    .destroy = pointer_constraints_destroy,
    .lock_pointer = pointer_constraints_lock_pointer,
    .confine_pointer = pointer_constraints_confine_pointer,
};
static void bind_pointer_constraints(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_pointer_constraints_v1_interface, ver, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &pointer_constraints_impl, NULL, NULL);
}


static void relative_pointer_resource_destroy(struct wl_resource *r) {
    struct relative_pointer *rp = wl_resource_get_user_data(r);
    if (!rp) return;
    droiddeck_log("pointer", "relative pointer released by %s", client_name(wl_resource_get_client(r)));
    wl_list_remove(&rp->link);
    free(rp);
}
static void relative_pointer_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct zwp_relative_pointer_v1_interface relative_pointer_impl = {
    .destroy = relative_pointer_destroy_req,
};

static void relative_pointer_manager_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void relative_pointer_manager_get(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                         struct wl_resource *pointer) {
    struct wl_resource *res = wl_resource_create(c, &zwp_relative_pointer_v1_interface, wl_resource_get_version(r), id);
    struct relative_pointer *rp;
    if (!res || !(rp = calloc(1, sizeof(*rp)))) { wl_client_post_no_memory(c); return; }
    rp->resource = res;
    rp->pointer = pointer;
    wl_resource_set_implementation(res, &relative_pointer_impl, rp, relative_pointer_resource_destroy);
    wl_list_insert(g_relative_pointers.prev, &rp->link);
    droiddeck_log("pointer", "relative pointer created for %s (motion arrives as deltas)", client_name(c));
}
static const struct zwp_relative_pointer_manager_v1_interface relative_pointer_manager_impl = {
    .destroy = relative_pointer_manager_destroy,
    .get_relative_pointer = relative_pointer_manager_get,
};
static void bind_relative_pointer_manager(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_relative_pointer_manager_v1_interface, ver, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &relative_pointer_manager_impl, NULL, NULL);
}

static void relative_pointers_pointer_gone(struct wl_resource *pointer) {
    struct relative_pointer *rp;
    wl_list_for_each(rp, &g_relative_pointers, link)
        if (rp->pointer == pointer) rp->pointer = NULL;
}

static int send_relative_motion(struct wl_client *client, double dx, double dy) {
    struct relative_pointer *rp;
    uint64_t ut;
    int sent = 0;
    if (dx == 0 && dy == 0) return 0;
    ut = (uint64_t)(droiddeck_clock_domain_now_ns() / 1000);
    wl_list_for_each(rp, &g_relative_pointers, link) {
        if (!rp->pointer || wl_resource_get_client(rp->pointer) != client) continue;
        zwp_relative_pointer_v1_send_relative_motion(rp->resource, (uint32_t)(ut >> 32), (uint32_t)ut,
                                                     wl_fixed_from_double(dx), wl_fixed_from_double(dy),
                                                     wl_fixed_from_double(dx), wl_fixed_from_double(dy));
        sent = 1;
    }
    return sent;
}


static void pointer_input(double x, double y, int relative, uint32_t button, int pressed) {
    struct surface *target;
    struct constraint *k = g_active_constraint;
    double dx, dy;

    if (relative) {
        dx = x; dy = y;
    } else {
        dx = g_raw_valid ? x - g_raw_x : 0;
        dy = g_raw_valid ? y - g_raw_y : 0;
        g_raw_x = x; g_raw_y = y; g_raw_valid = 1;
    }

    if (k && k->is_lock) {
        target = k->surface;
    } else {
        if (relative) {
            int w, h;
            scene_size(&w, &h);
            x = g_ptr_x + dx; y = g_ptr_y + dy;
            if (x < 0) x = 0;
            if (y < 0) y = 0;
            if (x > w - 1) x = w - 1;
            if (y > h - 1) y = h - 1;
        }
        if (k) confine_clamp(k, &x, &y);
        g_ptr_x = x; g_ptr_y = y;
        g_ptr_known = 1;
        if (relative && !button && (dx != 0.0 || dy != 0.0)) {
            int ow, oh;
            double ox, oy;
            vkp_output_size(&ow, &oh);
            if (ow > 0 && oh > 0 &&
                    vkp_scene_to_output(g_ptr_x, g_ptr_y, &ox, &oy) &&
                    vkp_zoom_pan_cursor(ox, oy))
                schedule_render();
        }
        if (atomic_load(&g_cursor_composite)) schedule_render();
        if (k) {
            target = k->surface;
        } else if (g_desktop) {
            target = g_desktop;
        } else {
            target = g_grab ? g_grab : toplevel_at(x, y);
            if (button && pressed) { g_grab = target; g_key_target = target; }
            if (button && !pressed) g_grab = NULL;
        }
    }
    publish_query_state();
    if (!target) return;

    struct wl_client *client = wl_resource_get_client(target->resource);
    struct seat_pointer *sp;
    if (!pointer_for(client)) return;
    int tx = 0, ty = 0;
    if (target != g_desktop && target->placed) { tx = target->x; ty = target->y; }
    wl_fixed_t fx = wl_fixed_from_double(g_ptr_x - tx), fy = wl_fixed_from_double(g_ptr_y - ty);
    uint32_t t = now_ms();

    pointer_focus(target->resource, fx, fy);
    int rel_consumed = send_relative_motion(client, dx, dy);
    if (!(k && k->is_lock) && !(relative && rel_consumed) && (!relative || dx != 0 || dy != 0))
        for_each_pointer_of(client, sp) wl_pointer_send_motion(sp->ptr, t, fx, fy);
    for_each_pointer_of(client, sp) {
        if (button)
            wl_pointer_send_button(sp->ptr, wl_display_next_serial(g_display), t, button,
                                   pressed ? WL_POINTER_BUTTON_STATE_PRESSED : WL_POINTER_BUTTON_STATE_RELEASED);
        if (wl_resource_get_version(sp->ptr) >= WL_POINTER_FRAME_SINCE_VERSION)
            wl_pointer_send_frame(sp->ptr);
    }
    if (button && pressed && !(k && k->is_lock)) {
        struct surface *clicked = toplevel_at(g_ptr_x, g_ptr_y);
        if (clicked) g_ime_click = clicked;
        text_input_begin_state_transition();
        note_key_target();
        droiddeck_text_input_refocus();
        note_ime_target();
        text_input_end_state_transition();
    }
    wl_display_flush_clients(g_display);
}

static void pointer_event(double x, double y, uint32_t button, int pressed) {
    pointer_input(x, y, 0, button, pressed);
}

static void pointer_delta(double dx, double dy) {
    pointer_input(dx, dy, 1, 0, 0);
}

static void pointer_button(uint32_t button, int pressed) {
    if (pressed) {
        pointer_input(0, 0, 1, button, pressed);
        return;
    }
    uint32_t t = now_ms();
    for (int i = 0; i < g_nptrs; i++) {
        struct seat_pointer *sp = &g_ptrs[i];
        if (!sp->focus) continue;
        wl_pointer_send_button(sp->ptr, wl_display_next_serial(g_display), t, button,
                               WL_POINTER_BUTTON_STATE_RELEASED);
        if (wl_resource_get_version(sp->ptr) >= WL_POINTER_FRAME_SINCE_VERSION)
            wl_pointer_send_frame(sp->ptr);
    }
    g_grab = NULL;
    wl_display_flush_clients(g_display);
}

static void deliver_pointer(const struct input_msg *m) {
    static int last_x, last_y, last_valid;
    int w, h, ow, oh;
    double x, y;
    int moved = last_valid && (m->p2 != last_x || m->p3 != last_y);
    last_x = m->p2;
    last_y = m->p3;
    last_valid = 1;
    scene_size(&w, &h);
    vkp_output_size(&ow, &oh);

    if (ow <= 0 || oh <= 0) {
        x = (double)m->p2 * w / INPUT_SPACE_W;
        y = (double)m->p3 * h / INPUT_SPACE_H;
    } else {
        double ox = (double)m->p2 * ow / INPUT_SPACE_W;
        double oy = (double)m->p3 * oh / INPUT_SPACE_H;
        if (m->p1 == 1 && !pointer_locked_for_cursor() &&
                (moved || ox <= 0.0 || oy <= 0.0 || ox >= ow || oy >= oh) &&
                vkp_zoom_pan_cursor(ox, oy))
            schedule_render();
        if (!vkp_output_to_scene(ox, oy, &x, &y)) {
            schedule_render();
            if (g_ptr_known) {
                x = g_ptr_x;
                y = g_ptr_y;
            } else {
                x = (double)m->p2 * w / INPUT_SPACE_W;
                y = (double)m->p3 * h / INPUT_SPACE_H;
            }
        }
    }

    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x > w - 1) x = w - 1;
    if (y > h - 1) y = h - 1;
    pointer_event(x, y, m->p1 == 1 ? 0 : BTN_LEFT, m->p1 == 0);
}

static void input_output_to_scene(double px, double py, double *x, double *y) {
    int w, h, ow, oh;
    scene_size(&w, &h);
    vkp_output_size(&ow, &oh);

    if (ow <= 0 || oh <= 0 ||
        !vkp_output_to_scene(px * ow / INPUT_SPACE_W, py * oh / INPUT_SPACE_H, x, y)) {
        *x = px * w / INPUT_SPACE_W;
        *y = py * h / INPUT_SPACE_H;
    }
    if (*x < 0) *x = 0;
    if (*y < 0) *y = 0;
    if (*x > w - 1) *x = w - 1;
    if (*y > h - 1) *y = h - 1;
}

static int touch_points_for_client(struct wl_client *client) {
    for (int i = 0; i < MAX_TOUCH_POINTS; i++) {
        struct surface *surface = g_touch_points[i].surface;
        if (surface && wl_resource_get_client(surface->resource) == client) return 1;
    }
    return 0;
}

static void touch_frame(struct wl_client *client) {
    struct seat_touch *st;
    for_each_touch_of(client, st)
        if (wl_resource_get_version(st->touch) >= WL_TOUCH_FRAME_SINCE_VERSION)
            wl_touch_send_frame(st->touch);
}

static void touch_cancel_client(struct wl_client *client) {
    struct seat_touch *st;
    int release_pointer = 0;
    for_each_touch_of(client, st) {
        if (st->focus) wl_touch_send_cancel(st->touch);
        st->focus = NULL;
    }
    for (int i = 0; i < MAX_TOUCH_POINTS; i++) {
        struct surface *surface = g_touch_points[i].surface;
        if (surface && wl_resource_get_client(surface->resource) == client) {
            release_pointer |= g_touch_points[i].pointer_fallback;
            memset(&g_touch_points[i], 0, sizeof(g_touch_points[i]));
        }
    }
    if (release_pointer) pointer_button(BTN_LEFT, 0);
    wl_display_flush_clients(g_display);
}

static void touch_cancel_all(void) {
    int release_pointer = 0;
    for (int i = 0; i < g_ntouches; i++) {
        if (g_touches[i].focus) wl_touch_send_cancel(g_touches[i].touch);
        g_touches[i].focus = NULL;
    }
    for (int i = 0; i < MAX_TOUCH_POINTS; i++)
        release_pointer |= g_touch_points[i].pointer_fallback;
    memset(g_touch_points, 0, sizeof(g_touch_points));
    if (release_pointer) pointer_button(BTN_LEFT, 0);
    wl_display_flush_clients(g_display);
}

static void touch_cancel_surface(struct surface *surface) {
    struct wl_client *client = wl_resource_get_client(surface->resource);
    for (int i = 0; i < MAX_TOUCH_POINTS; i++)
        if (g_touch_points[i].surface == surface) {
            touch_cancel_client(client);
            return;
        }
}

static struct surface *touch_target_at(double x, double y) {
    struct surface *target = toplevel_at(x, y);
    if (target) return target;
    if (g_desktop) return g_desktop;
    return g_grab ? g_grab : g_key_target;
}

static pthread_mutex_t g_query_lock = PTHREAD_MUTEX_INITIALIZER;
struct query_snapshot {
    int has_position;
    int input_x, input_y;
    int focus_takes_touch;
};
static struct query_snapshot g_query = { 0, 0, 0, 1 };

static void publish_query_state(void) {
    struct surface *target = g_key_target ? g_key_target : (g_grab ? g_grab : toplevel_at(g_ptr_x, g_ptr_y));
    int takes_touch = 1;
    if (target) {
        struct wl_client *client = wl_resource_get_client(target->resource);
        struct seat_touch *st;
        takes_touch = 0;
        for_each_touch_of(client, st) takes_touch = 1;
    }
    int w = 0, h = 0, ow = 0, oh = 0, input_x = 0, input_y = 0, has_position = 0;
    scene_size(&w, &h);
    vkp_output_size(&ow, &oh);
    if (g_ptr_known && w > 0 && h > 0) {
        double ox, oy;
        if (ow > 0 && oh > 0 && vkp_scene_to_output(g_ptr_x, g_ptr_y, &ox, &oy)) {
            input_x = (int)(ox * INPUT_SPACE_W / ow);
            input_y = (int)(oy * INPUT_SPACE_H / oh);
        } else {
            input_x = (int)(g_ptr_x * INPUT_SPACE_W / w);
            input_y = (int)(g_ptr_y * INPUT_SPACE_H / h);
        }
        has_position = 1;
    }
    pthread_mutex_lock(&g_query_lock);
    g_query.focus_takes_touch = takes_touch;
    g_query.has_position = has_position;
    g_query.input_x = input_x;
    g_query.input_y = input_y;
    pthread_mutex_unlock(&g_query_lock);
}

int droiddeck_focus_takes_touch(void) {
    pthread_mutex_lock(&g_query_lock);
    int takes_touch = g_query.focus_takes_touch;
    pthread_mutex_unlock(&g_query_lock);
    return takes_touch;
}

int droiddeck_cursor_input_pos(int *x, int *y) {
    pthread_mutex_lock(&g_query_lock);
    int has_position = g_query.has_position;
    int input_x = g_query.input_x, input_y = g_query.input_y;
    pthread_mutex_unlock(&g_query_lock);
    if (!has_position) return 0;
    *x = input_x;
    *y = input_y;
    return 1;
}

static void touch_down(int id, double x, double y) {
    if (id < 0 || id >= MAX_TOUCH_POINTS) return;
    struct surface *target = touch_target_at(x, y);
    if (!target) return;
    struct wl_client *client = wl_resource_get_client(target->resource);
    if (g_touch_points[id].surface) touch_cancel_client(client);
    int any_active = 0;
    for (int i = 0; i < MAX_TOUCH_POINTS; i++) {
        struct surface *active = g_touch_points[i].surface;
        if (!active) continue;
        if (active != target) {
            touch_cancel_all();
            any_active = 0;
            break;
        }
        any_active = 1;
    }
    struct seat_touch *st;
    int has_touch = 0;
    for_each_touch_of(client, st) has_touch = 1;
    if (!any_active) {
        char name[160];
        describe(target, name, sizeof(name));
        droiddeck_log("touch", "%s gets %s", name, has_touch ? "touch" : "the pointer (it takes no touch)");
    }
    if (!has_touch) {
        if (any_active) return;
        g_touch_points[id].surface = target;
        g_touch_points[id].pointer_fallback = 1;
        pointer_event(x, y, BTN_LEFT, 1);
        wl_display_flush_clients(g_display);
        return;
    }
    int tx = 0, ty = 0;
    if (target != g_desktop && target->placed) { tx = target->x; ty = target->y; }
    wl_fixed_t fx = wl_fixed_from_double(x - tx), fy = wl_fixed_from_double(y - ty);
    int sent = 0;
    for_each_touch_of(client, st) {
        st->focus = target->resource;
        wl_touch_send_down(st->touch, wl_display_next_serial(g_display), now_ms(),
                           target->resource, id, fx, fy);
        sent = 1;
    }
    if (!sent) return;
    g_touch_points[id].surface = target;
    touch_frame(client);
    wl_display_flush_clients(g_display);
}

static void touch_motion(int id, double x, double y) {
    if (id < 0 || id >= MAX_TOUCH_POINTS) return;
    struct surface *target = g_touch_points[id].surface;
    if (!target) return;
    if (g_touch_points[id].pointer_fallback) {
        pointer_event(x, y, 0, 0);
        wl_display_flush_clients(g_display);
        return;
    }
    struct wl_client *client = wl_resource_get_client(target->resource);
    int tx = 0, ty = 0;
    if (target != g_desktop && target->placed) { tx = target->x; ty = target->y; }
    wl_fixed_t fx = wl_fixed_from_double(x - tx), fy = wl_fixed_from_double(y - ty);
    struct seat_touch *st;
    for_each_touch_of(client, st)
        if (st->focus == target->resource)
            wl_touch_send_motion(st->touch, now_ms(), id, fx, fy);
    touch_frame(client);
    wl_display_flush_clients(g_display);
}

static void touch_up(int id, double x, double y) {
    if (id < 0 || id >= MAX_TOUCH_POINTS) return;
    struct surface *target = g_touch_points[id].surface;
    if (!target) return;
    if (g_touch_points[id].pointer_fallback) {
        memset(&g_touch_points[id], 0, sizeof(g_touch_points[id]));
        pointer_event(x, y, BTN_LEFT, 0);
        wl_display_flush_clients(g_display);
        return;
    }
    struct wl_client *client = wl_resource_get_client(target->resource);
    struct seat_touch *st;
    for_each_touch_of(client, st)
        if (st->focus == target->resource)
            wl_touch_send_up(st->touch, wl_display_next_serial(g_display), now_ms(), id);
    memset(&g_touch_points[id], 0, sizeof(g_touch_points[id]));
    touch_frame(client);
    if (!touch_points_for_client(client))
        for_each_touch_of(client, st) st->focus = NULL;
    wl_display_flush_clients(g_display);
}

static void deliver_touch(const struct input_msg *m) {
    static int last_x[MAX_TOUCH_POINTS], last_y[MAX_TOUCH_POINTS];
    static int pan_start_x[MAX_TOUCH_POINTS], pan_start_y[MAX_TOUCH_POINTS];
    static unsigned char last_valid[MAX_TOUCH_POINTS];
    static unsigned char pan_started[MAX_TOUCH_POINTS];
    double x, y;
    int id = m->p2;
    int valid_id = id >= 0 && id < MAX_TOUCH_POINTS;

    if (valid_id && m->p1 == 0) {
        pan_start_x[id] = m->p3;
        pan_start_y[id] = m->p4;
        pan_started[id] = 0;
    }
    if (valid_id && g_touch_points[id].surface &&
            m->p1 == 1 && last_valid[id] && !pan_started[id]) {
        int dx = m->p3 - pan_start_x[id];
        int dy = m->p4 - pan_start_y[id];
        if (dx * dx + dy * dy >= 400)
            pan_started[id] = 1;
    }
    if (valid_id && g_touch_points[id].surface &&
            m->p1 == 1 && pan_started[id] && last_valid[id] &&
            (m->p3 != last_x[id] || m->p4 != last_y[id])) {
        int ow, oh;
        vkp_output_size(&ow, &oh);
        if (ow > 0 && oh > 0 &&
                vkp_zoom_pan_cursor((double)m->p3 * ow / INPUT_SPACE_W,
                                    (double)m->p4 * oh / INPUT_SPACE_H))
            schedule_render();
    }

    input_output_to_scene(m->p3, m->p4, &x, &y);
    if (m->p1 == 0) {
        if (valid_id) {
            last_x[id] = m->p3;
            last_y[id] = m->p4;
            last_valid[id] = 1;
        }
        touch_down(id, x, y);
    } else if (m->p1 == 1) {
        if (valid_id) {
            last_x[id] = m->p3;
            last_y[id] = m->p4;
            last_valid[id] = 1;
        }
        touch_motion(id, x, y);
    } else if (m->p1 == 2) {
        touch_up(id, x, y);
        if (valid_id) {
            last_valid[id] = 0;
            pan_started[id] = 0;
        }
    } else if (m->p1 == 3) {
        touch_cancel_all();
        memset(last_valid, 0, sizeof(last_valid));
        memset(pan_started, 0, sizeof(pan_started));
    }
    publish_query_state();
}

static void pen_log_target(void) {
    static struct wl_client *said;
    for (int i = 0; i < g_nptrs; i++) {
        if (!g_ptrs[i].focus) continue;
        struct wl_client *client = wl_resource_get_client(g_ptrs[i].focus);
        if (client != said && log_budget()) {
            char name[160];
            describe(wl_resource_get_user_data(g_ptrs[i].focus), name, sizeof(name));
            droiddeck_log("pen", "%s gets the pen as the pointer", name);
        }
        said = client;
        return;
    }
}

static int pen_buttons(int flags) {
    int held = 0;
    if (flags & PEN_TIP) held |= PEN_BIT(BTN_LEFT);
    if (flags & PEN_RIGHT) held |= PEN_BIT(BTN_RIGHT);
    if (flags & PEN_MIDDLE) held |= PEN_BIT(BTN_MIDDLE);
    return held;
}

static void pen_release(int buttons) {
    for (uint32_t button = BTN_LEFT; button <= BTN_MIDDLE; button++)
        if (buttons & PEN_BIT(button)) pointer_button(button, 0);
}

static void deliver_pen(const struct input_msg *m) {
    if (!(m->p1 & PEN_IN)) {
        pen_release(g_pen.buttons);
        if (g_pen.in) g_raw_valid = 0;
        memset(&g_pen, 0, sizeof(g_pen));
        return;
    }
    int held = pen_buttons(m->p1);
    if (!g_pen.in) g_raw_valid = 0;
    g_pen.in = 1;
    double x, y;
    input_output_to_scene(m->p2 / 256.0, m->p3 / 256.0, &x, &y);
    if (g_pen.buttons) g_grab = g_pen.grab;
    if (!pointer_locked_for_cursor()) pointer_event(x, y, 0, 0);
    for (uint32_t button = BTN_LEFT; button <= BTN_MIDDLE; button++)
        if (held & ~g_pen.buttons & PEN_BIT(button)) pointer_button(button, 1);
    g_pen.grab = g_grab;
    pen_release(g_pen.buttons & ~held);
    if (held) g_grab = g_pen.grab;
    g_pen.buttons = held;
    pen_log_target();
}

static void key_event(uint32_t evdev, int pressed);
struct wl_resource *droiddeck_ime_target(void);
static void deliver_scene_pointer(int x, int y) {
    int w, h;
    scene_size(&w, &h);
    pointer_event((double)x * w / INPUT_SPACE_W, (double)y * h / INPUT_SPACE_H, 0, 0);
}

static void deliver_key(const struct input_msg *m) {
    key_event((uint32_t)m->p1, m->p2);
}

static void send_axis(struct seat_pointer *sp, uint32_t t, uint32_t axis, int value120) {
    if (!value120) return;
    if (wl_resource_get_version(sp->ptr) >= WL_POINTER_AXIS_VALUE120_SINCE_VERSION)
        wl_pointer_send_axis_value120(sp->ptr, axis, value120);
    else if (wl_resource_get_version(sp->ptr) >= WL_POINTER_AXIS_DISCRETE_SINCE_VERSION && value120 % 120 == 0)
        wl_pointer_send_axis_discrete(sp->ptr, axis, value120 / 120);
    wl_pointer_send_axis(sp->ptr, t, axis, wl_fixed_from_double(value120 / 12.0));
}

static void axis_event(int vertical120, int horizontal120, int finger) {
    struct surface *target = g_active_constraint ? g_active_constraint->surface
                           : g_desktop ? g_desktop : (g_grab ? g_grab : toplevel_at(g_ptr_x, g_ptr_y));
    if (!target || (!finger && !vertical120 && !horizontal120)) return;
    struct wl_client *client = wl_resource_get_client(target->resource);
    struct seat_pointer *sp;
    if (!pointer_for(client)) return;
    int tx = 0, ty = 0;
    if (target != g_desktop && target->placed) { tx = target->x; ty = target->y; }
    uint32_t t = now_ms();
    pointer_focus(target->resource, wl_fixed_from_double(g_ptr_x - tx), wl_fixed_from_double(g_ptr_y - ty));
    for_each_pointer_of(client, sp) {
        int version = wl_resource_get_version(sp->ptr);
        if (!finger) {
            send_axis(sp, t, WL_POINTER_AXIS_VERTICAL_SCROLL, vertical120);
            send_axis(sp, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL, horizontal120);
        } else {
            if (version >= WL_POINTER_AXIS_SOURCE_SINCE_VERSION)
                wl_pointer_send_axis_source(sp->ptr, WL_POINTER_AXIS_SOURCE_FINGER);
            if (!vertical120 && !horizontal120) {
                if (version >= WL_POINTER_AXIS_STOP_SINCE_VERSION) {
                    wl_pointer_send_axis_stop(sp->ptr, t, WL_POINTER_AXIS_VERTICAL_SCROLL);
                    wl_pointer_send_axis_stop(sp->ptr, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL);
                }
            } else {
                if (vertical120)
                    wl_pointer_send_axis(sp->ptr, t, WL_POINTER_AXIS_VERTICAL_SCROLL, wl_fixed_from_double(vertical120 / 12.0));
                if (horizontal120)
                    wl_pointer_send_axis(sp->ptr, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL, wl_fixed_from_double(horizontal120 / 12.0));
            }
        }
        if (version >= WL_POINTER_FRAME_SINCE_VERSION)
            wl_pointer_send_frame(sp->ptr);
    }
    wl_display_flush_clients(g_display);
}

static void scroll_event(int steps) {
    axis_event(steps * 120, 0, 0);
}

static int update_modifiers(uint32_t evdev, int pressed) {
    static const struct { uint32_t evdev, mask; } mod_keys[] = {
        { 42, 0x1 }, { 54, 0x1 },
        { 29, 0x4 }, { 97, 0x4 },
        { 56, 0x8 }, { 100, 0x8 },
        { 125, 0x40 }, { 126, 0x40 },
    };
    uint32_t depressed = g_mods_depressed, locked = g_mods_locked;
    if (evdev == 58) {
        if (pressed) locked ^= 0x2;
    } else {
        int i, n = (int)(sizeof(mod_keys) / sizeof(mod_keys[0]));
        for (i = 0; i < n && mod_keys[i].evdev != evdev; i++) {}
        if (i == n) return 0;
        if (pressed) g_mod_keys_held |= 1u << i; else g_mod_keys_held &= ~(1u << i);
        depressed = 0;
        for (int j = 0; j < n; j++) if (g_mod_keys_held & (1u << j)) depressed |= mod_keys[j].mask;
    }
    if (depressed == g_mods_depressed && locked == g_mods_locked) return 0;
    g_mods_depressed = depressed;
    g_mods_locked = locked;
    return 1;
}

static void key_event_on(struct wl_resource *forced_surface, uint32_t evdev, int pressed,
                         int notify_clipboard) {
    int orphaned = 0;
    if (evdev < 0x300) {
        uint8_t bit = (uint8_t)(1u << (evdev & 7));
        int was_down = (g_keys_down[evdev >> 3] & bit) != 0;
        if (pressed && was_down) return;
        if (!pressed && !g_host_key_injecting && was_down)
            droiddeck_host_forget_key_owner(evdev);
        if (!pressed && (g_keys_orphaned[evdev >> 3] & bit)) {
            orphaned = 1;
            g_keys_orphaned[evdev >> 3] &= (uint8_t)~bit;
        }
        if (pressed) g_keys_down[evdev >> 3] |= bit; else g_keys_down[evdev >> 3] &= (uint8_t)~bit;
    }
    struct wl_client *held_owner = !pressed ? key_hold_owner(evdev) : NULL;
    if (!pressed) note_key_owner(NULL, evdev, 0);
    int mods_changed = update_modifiers(evdev, pressed);
    if (orphaned) {
        if (mods_changed) notify_focused_modifiers();
        wl_display_flush_clients(g_display);
        return;
    }
    if (!pressed && held_owner && !forced_surface) {
        /* A release belongs to the client that received the matching press, never the new target. */
        struct seat_keyboard *owner_kb = keyboard_for(held_owner);
        if (mods_changed) notify_focused_modifiers();
        if (!owner_kb) {
            wl_display_flush_clients(g_display);
            return;
        }
        for_each_keyboard_of(held_owner, owner_kb) {
            if (!owner_kb->focus) continue;
            wl_keyboard_send_key(owner_kb->kb, wl_display_next_serial(g_display), now_ms(), evdev,
                                 WL_KEYBOARD_KEY_STATE_RELEASED);
        }
        wl_display_flush_clients(g_display);
        return;
    }
    struct surface *target = NULL;
    if (forced_surface) target = wl_resource_get_user_data(forced_surface);
    if (!target) {
        struct wl_resource *ime = droiddeck_ime_target();
        if (ime) target = wl_resource_get_user_data(ime);
    }
    if (!target && g_key_target && g_key_target->mapped && g_key_target != g_desktop) target = g_key_target;
    if (!target) target = g_desktop;
    if (!target) {
        struct surface *s;
        wl_list_for_each_reverse(s, &g_input_toplevels, input_link) { target = s; break; }
    }
    if (!target) return;
    struct wl_client *client = wl_resource_get_client(target->resource);
    struct seat_keyboard *sk = keyboard_for(client);
    if (pressed && sk) note_key_owner(client, evdev, 1);
    if (!sk) return;
    if (notify_clipboard) keyboard_focus(target->resource);
    else keyboard_focus_impl(target->resource, 0, 0);
    if (mods_changed) notify_focused_modifiers();
    for_each_keyboard_of(client, sk) {
        wl_keyboard_send_key(sk->kb, wl_display_next_serial(g_display), now_ms(), evdev,
                             pressed ? WL_KEYBOARD_KEY_STATE_PRESSED : WL_KEYBOARD_KEY_STATE_RELEASED);
    }
    wl_display_flush_clients(g_display);
}

static void output_notify_mode(void) {
    int mhz = atomic_load(&g_output_refresh_mhz);
    struct wl_resource *r;
    wl_resource_for_each(r, &g_outputs) {
        output_send_mode(r, mhz);
        if (wl_resource_get_version(r) >= 2) wl_output_send_done(r);
    }
    g_output_announced_refresh_mhz = mhz;
}

static void output_resized(void) {
    struct surface *s;
    output_notify_mode();
    wl_list_for_each(s, &g_surfaces, link)
        if (s->xdg_toplevel && s->toplevel_committed) send_toplevel_configure(s);
    droiddeck_log("display", "output resized to %dx%d", g_output_w, g_output_h);
    wl_display_flush_clients(g_display);
}

static void dispatch_input(int fd, int remaining) {
    struct input_msg m;
    int vsync = 0;
    int64_t vsync_ns = 0;
    while (remaining != 0) {
        ssize_t n = read(fd, &m, sizeof(m));
        if (n < 0 && errno == EINTR) continue;
        if (n != (ssize_t)sizeof(m)) break;
        if (remaining > 0) --remaining;
        switch (m.type) {
        case 1: deliver_key(&m); break;
        case 2: pointer_event(m.p1, m.p2, 0, 0); break;
        case 3: pointer_button(m.p1, m.p2); break;
        case 4: scroll_event(m.p1); break;
        case 5: vsync = 1; vsync_ns = ((int64_t)m.p1 << 32) | (uint32_t)m.p2; break;
        case 6: pointer_delta(m.p1 / 256.0, m.p2 / 256.0); break;
        case 7: deliver_touch(&m); break;
        case 8: output_resized(); break;
        case 9:
            vk_present_set_scale_mode(m.p1, m.p2);
            schedule_render();
            break;
        case 10: break;
        case 11: axis_event(m.p1, m.p2, 0); break;
        case 12: axis_event(m.p1, m.p2, 1); break;
        case 13: deliver_pen(&m); break;
        case 14:
            atomic_store(&g_zoom_request_pending, 1);
            break;
        case 18: deliver_scene_pointer(m.p1, m.p2); break;
        case 20: stream_take(); break;
        case 21: if (!m.p1) stream_forget_all(); schedule_render(); break;
        case 22: schedule_render(); break;
        default: deliver_pointer(&m); break;
        }
    }
    if (atomic_exchange(&g_zoom_request_pending, 0)) {
        int zoom_percent = atomic_load(&g_zoom_request_percent);
        vk_present_set_zoom((float)zoom_percent / 100.0f);
        schedule_render();
    }
    if (atomic_exchange(&g_output_refresh_pending, 0) &&
            atomic_load(&g_output_refresh_mhz) != g_output_announced_refresh_mhz) {
        output_notify_mode();
        wl_display_flush_clients(g_display);
    }
    if (atomic_exchange(&g_panel_rates_pending, 0)) {
        refresh_notify_rates();
        wl_display_flush_clients(g_display);
    }
    if (vsync) on_vsync(vsync_ns);
}

static int on_input_readable(int fd, uint32_t mask, void *data) {
    dispatch_input(fd, -1);
    return 0;
}

void droiddeck_dispatch_pending_input(void) {
    int fd = g_input_pipe[0];
    if (fd < 0) return;

    int bytes;
    int result;
    do {
        result = ioctl(fd, FIONREAD, &bytes);
    } while (result < 0 && errno == EINTR);
    if (result == 0 && bytes >= (int)sizeof(struct input_msg)) {
        dispatch_input(fd, bytes / (int)sizeof(struct input_msg));
    }
}

void droiddeck_wayland_set_scale_mode(int mode, int alignment) {
    if (g_input_pipe[1] < 0) {
        vk_present_set_scale_mode(mode, alignment);
        return;
    }
    struct input_msg m = { 9, mode, alignment, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_set_zoom(int zoom_percent) {
    if (zoom_percent < 100) zoom_percent = 100;
    if (zoom_percent > 300) zoom_percent = 300;
    if (g_input_pipe[1] < 0) {
        vk_present_set_zoom((float)zoom_percent / 100.0f);
        return;
    }
    atomic_store(&g_zoom_request_percent, zoom_percent);
    atomic_store(&g_zoom_request_pending, 1);
    struct input_msg m = { 14, zoom_percent, 0, 0, 0 };
    ssize_t n;
    do {
        n = write(g_input_pipe[1], &m, sizeof(m));
    } while (n < 0 && errno == EINTR);
    (void)n;
}

void droiddeck_wayland_send_pointer(int action, int x, int y) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 0, action, x, y, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_send_touch(int action, int pointer_id, int x, int y) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 7, action, pointer_id, x, y };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_send_pen(int flags, int x, int y) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 13, flags, x, y, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_send_key(int evdev, int state) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 1, evdev, state, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_output_resized(void) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 8, 0, 0, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_set_panel_rates(const int *rates, int count) {
    if (count > PANEL_RATES_MAX) count = PANEL_RATES_MAX;
    pthread_mutex_lock(&g_panel_rates_lock);
    const int same = count == g_panel_rate_count && !memcmp(rates, g_panel_rates, (size_t)count * sizeof(int));
    if (!same) {
        memcpy(g_panel_rates, rates, (size_t)count * sizeof(int));
        g_panel_rate_count = count;
    }
    pthread_mutex_unlock(&g_panel_rates_lock);
    if (same || g_input_pipe[1] < 0) return;
    atomic_store(&g_panel_rates_pending, 1);
    struct input_msg m = { 10, 0, 0, 0, 0 };
    ssize_t n;
    do { n = write(g_input_pipe[1], &m, sizeof(m)); } while (n < 0 && errno == EINTR);
    (void)n;
}

void droiddeck_wayland_set_output_refresh_rate(int mhz) {
    if (mhz <= 0) mhz = 60000;
    if (atomic_exchange(&g_output_refresh_mhz, mhz) == mhz || g_input_pipe[1] < 0) return;
    atomic_store(&g_output_refresh_pending, 1);
    struct input_msg m = { 10, 0, 0, 0, 0 };
    ssize_t n;
    do { n = write(g_input_pipe[1], &m, sizeof(m)); } while (n < 0 && errno == EINTR);
    (void)n;
}

void droiddeck_wayland_vsync(int64_t frame_time_ns) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 5, (int)(frame_time_ns >> 32), (int)(uint32_t)frame_time_ns, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_send_scene_input(int type, int a, int b) {
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { type, a, b, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}

void droiddeck_wayland_set_cursor_composite(int on) {
    const int want = on ? 1 : 0;
    if (atomic_exchange(&g_cursor_composite_want, want) == want) return;
    atomic_store(&g_cursor_composite, want);
    droiddeck_log("cursor", "compositing the pointer into the output: %s", on ? "on" : "off");
    if (g_input_pipe[1] < 0) return;
    struct input_msg m = { 22, on ? 1 : 0, 0, 0, 0 };
    ssize_t n = write(g_input_pipe[1], &m, sizeof(m));
    (void)n;
}


const char *droiddeck_client_name(struct wl_client *client) { return client_name(client); }
struct wl_display *droiddeck_get_display(void) { return g_display; }
void droiddeck_request_redraw(void) { schedule_render(); }

void droiddeck_set_mirror_capture(int on) {
    if (g_mirror_capture == on) return;
    g_mirror_capture = on;
    schedule_render();
}

struct wl_resource *droiddeck_ime_target(void) {
    struct surface *s;
    if (g_ime_click && g_ime_click->mapped) return g_ime_click->resource;
    struct wl_client *shell = g_desktop ? wl_resource_get_client(g_desktop->resource) : NULL;
    wl_list_for_each_reverse(s, &g_input_toplevels, input_link)
        if (!shell || wl_resource_get_client(s->resource) != shell) return s->resource;
    return NULL;
}

/* Identifies the surface raw keys currently reach, independent of text recipient epochs. */
static void note_key_target(void) {
    struct wl_resource *ime = droiddeck_ime_target();
    struct wl_resource *t = ime;
    if (!t && g_key_target && g_key_target->mapped && g_key_target != g_desktop) t = g_key_target->resource;
    if (!t && g_desktop) t = g_desktop->resource;
    if (!t) {
        struct surface *s;
        wl_list_for_each_reverse(s, &g_input_toplevels, input_link) { t = s->resource; break; }
    }
    if (t == g_key_target_seen) return;
    g_key_target_seen = t;
    g_ime_target_seen = ime;
    __atomic_add_fetch(&g_key_target_serial, 1, __ATOMIC_RELEASE);
    uint32_t epoch = __atomic_add_fetch(&g_ime_target_epoch, 1, __ATOMIC_RELEASE);
    text_input_publish_target_epoch(epoch);
}

uint32_t droiddeck_ime_target_serial(void) {
    return __atomic_load_n(&g_key_target_serial, __ATOMIC_ACQUIRE);
}

static void note_ime_target(void) {
    struct wl_resource *t = droiddeck_ime_target();
    text_input_refresh_live_target();
    if (t == g_ime_target_seen) return;
    g_ime_target_seen = t;
    uint32_t epoch = __atomic_add_fetch(&g_ime_target_epoch, 1, __ATOMIC_RELEASE);
    text_input_publish_target_epoch(epoch);
}

uint32_t droiddeck_ime_target_epoch(void) {
    return __atomic_load_n(&g_ime_target_epoch, __ATOMIC_ACQUIRE);
}

void droiddeck_surface_scene_origin(struct wl_resource *surface, int *x, int *y) {
    struct surface *s = surface ? wl_resource_get_user_data(surface) : NULL;
    *x = 0; *y = 0;
    if (s && s->placed) { *x = s->x; *y = s->y; }
}

static void key_event(uint32_t evdev, int pressed) { key_event_on(NULL, evdev, pressed, 1); }
void droiddeck_inject_key(uint32_t evdev, int pressed) {
    g_host_key_injecting++;
    key_event_on(NULL, evdev, pressed, 1);
    g_host_key_injecting--;
}
/* Delivers a tap to a specific text receiver without transferring clipboard focus or leaving it focused. */
void droiddeck_inject_key_tap_on(struct wl_resource *surface, uint32_t evdev) {
    if (!surface) return;
    struct wl_resource *previous = NULL;
    for (int i = 0; i < g_nkbs; i++) {
        if (g_kbs[i].focus) { previous = g_kbs[i].focus; break; }
    }
    g_host_key_injecting++;
    key_event_on(surface, evdev, 1, 0);
    key_event_on(surface, evdev, 0, 0);
    g_host_key_injecting--;
    if (previous) {
        keyboard_focus_impl(previous, 0, 1);
    } else {
        for (int i = 0; i < g_nkbs; i++) {
            if (!g_kbs[i].focus) continue;
            wl_keyboard_send_leave(g_kbs[i].kb, wl_display_next_serial(g_display), g_kbs[i].focus);
            g_kbs[i].focus = NULL;
        }
    }
    wl_display_flush_clients(g_display);
}

int droiddeck_key_is_down(uint32_t evdev) {
    return evdev < sizeof(g_keys_down) * 8 &&
        (g_keys_down[evdev >> 3] & (1u << (evdev & 7))) != 0;
}


static struct wl_event_source *g_stats_timer;
volatile unsigned g_zero_copy_last;

static int on_stats_timer(void *data) {
    int windows = 0;
    struct surface *s;
    wl_list_for_each(s, &g_toplevels, toplevel_link) windows++;
    unsigned zero_copy = ahb_swapchain_stats_take();
    unsigned verified = ahb_swapchain_producer_fence_stats_take();
    unsigned layer_frames = sc_layer_frames_take();
    g_zero_copy_last = zero_copy;
    unsigned generated = vkp_framegen_stats_take();
    if (g_stat_frames || g_stat_dmabuf || g_stat_shm || generated) {
        char extra[160] = "";
        int off = 0;
        if (g_zero_copy || zero_copy) off += snprintf(extra + off, sizeof(extra) - (size_t)off, " | %u zero-copy frames", zero_copy);
        if (layer_frames) off += snprintf(extra + off, sizeof(extra) - (size_t)off, " | %u layer frames", layer_frames);
        if (generated) off += snprintf(extra + off, sizeof(extra) - (size_t)off, " | %u generated frames", generated);
        if (verified) snprintf(extra + off, sizeof(extra) - (size_t)off, " | %u verified acquire frames", verified);
        droiddeck_log("stats", "last 10 s: %u frames on screen (%.1f fps) | %u GPU frames from games | %u window redraws | %d windows open%s",
                   g_stat_frames + generated, (g_stat_frames + generated) / 10.0, g_stat_dmabuf, g_stat_shm, windows, extra);
    }
    {
        struct vkp_perf vp;
        vkp_perf_take(&vp);
        const unsigned drops = sc_layer_drops_take();
        unsigned aimed_next, aimed_later, aimed_even;
        sc_layer_aim_take(&aimed_next, &aimed_later, &aimed_even);
#define PERF_MS(sum, n) ((n) ? (double)(sum) / 1e6 / (double)(n) : 0.0)
        if (g_perf.scenes || vp.presents || g_perf.releases || drops || g_perf.commit_waits)
            droiddeck_log("perf", "last 10 s: %u ticks, %u scenes, %u on screen (copy %u, zero-copy %u, layer copy %u) | "
                       "render_scene %.2f/%.2f ms | base %u black kept, %u presented | acquire %.2f/%.2f ms | "
                       "present %.2f/%.2f ms (%u) | fence wait %.2f/%.2f ms (%u, %u GPU release waits) | "
                       "release %.2f/%.2f ms (%u, %u held) | commits held for client writes %.2f/%.2f ms (%u, %u past the limit) | "
                       "%u pool drops | layer frames timed for the next refresh %u, "
                       "the one after %u, held to an even step %u",
                       g_perf.ticks, g_perf.scenes, g_stat_frames, g_perf.copy_scenes, zero_copy, layer_frames,
                       PERF_MS(g_perf.scene_ns, g_perf.scenes), (double)g_perf.scene_max_ns / 1e6,
                       vp.base_kept, vp.base_presents,
                       PERF_MS(vp.acquire_ns, vp.acquires), (double)vp.acquire_max_ns / 1e6,
                       PERF_MS(vp.present_ns, vp.presents), (double)vp.present_max_ns / 1e6, vp.presents,
                       PERF_MS(vp.wait_ns, vp.waits), (double)vp.wait_max_ns / 1e6, vp.waits, vp.gpu_release_waits,
                       PERF_MS(g_perf.release_ns, g_perf.releases), (double)g_perf.release_max_ns / 1e6,
                       g_perf.releases, g_perf.releases_held,
                       PERF_MS(g_perf.commit_wait_ns, g_perf.commit_waits), (double)g_perf.commit_wait_max_ns / 1e6,
                       g_perf.commit_waits, g_perf.commit_wait_limits, drops, aimed_next, aimed_later, aimed_even);
#undef PERF_MS
        memset(&g_perf, 0, sizeof(g_perf));
    }
    const uint64_t game = g_game_frames - g_pace.game_frames_seen;
    if (g_pace.ticks || g_pace.renders || game || g_pace.reattaches || g_pace.null_attaches || g_pace.distinct ||
        g_pace.presented || g_pace.replaced || g_pace.undrawn) {
        droiddeck_log("pacing", "last 10 s: tick reaches compositor %.2f/%.2f ms late (%u ticks, %u over 2 ms) | "
                   "new frame waits %.2f/%.2f ms to be drawn (%u scenes, %u on arrival) | %llu game frames, %u re-attached after an "
                   "empty attach, %u empty attaches, %u distinct buffers | feedback %u shown, %u replaced before drawing, "
                   "%u not drawn | game frames arrived 1/2/3/4+ refreshes apart %u/%u/%u/%u",
                   g_pace.ticks ? (double)g_pace.tick_late_ns / 1e6 / g_pace.ticks : 0.0, (double)g_pace.tick_late_max_ns / 1e6,
                   g_pace.ticks, g_pace.ticks_late_2ms,
                   g_pace.renders ? (double)g_pace.wait_ns / 1e6 / g_pace.renders : 0.0, (double)g_pace.wait_max_ns / 1e6,
                   g_pace.renders, g_pace.commit_renders, (unsigned long long)game, g_pace.reattaches, g_pace.null_attaches, g_pace.distinct,
                   g_pace.presented, g_pace.replaced, g_pace.undrawn, g_pace.gaps[0], g_pace.gaps[1], g_pace.gaps[2], g_pace.gaps[3]);
    }
    if (g_bfi_stats.lit || g_bfi_stats.dark || g_bfi_stats.failed) {
        droiddeck_log("bfi", "last 10 s: %u pictures, %u black refreshes, %u black refreshes not presented",
                   g_bfi_stats.lit, g_bfi_stats.dark, g_bfi_stats.failed);
        memset(&g_bfi_stats, 0, sizeof(g_bfi_stats));
    }
    {
        const uint64_t seen = g_game_frames;
        memset(&g_pace, 0, sizeof(g_pace));
        g_pace.game_frames_seen = seen;
    }
    g_stat_frames = g_stat_dmabuf = g_stat_shm = 0;
    droiddeck_color_stats_tick();



    for (struct client_info *ci = g_clients; ci; ci = ci->next) {
        if (!ci->asked_feedback || ci->dmabuf_buffers || ci->shm_gl_said || ci->shm_frames < 150)
            continue;
        ci->shm_gl_said = 1;
        droiddeck_log("opengl", "%s asked for GPU buffers but has drawn only software (shared-memory) "
                   "frames: its OpenGL fell back to software rendering, which the Wayland layer cannot "
                   "draw - expect a black picture (main device %u:%u)", ci->name,
                   (unsigned)major(g_main_device), (unsigned)minor(g_main_device));
    }
    if (now_ns() - g_game_frame_ns >= 2000000000LL) vkp_framegen_idle();
    if (g_content_fps > 0 && now_ns() - g_game_frame_ns >= 2000000000LL) {
        g_content_fps = 0;
        g_cadence_ns = 0;
        g_cadence_frames = 0;
        droiddeck_on_content_rate(0);
    }
    wl_event_source_timer_update(g_stats_timer, 10000);
    return 0;
}


static char g_test_buf[512];
static size_t g_test_len;

static void test_input_line(const char *line) {
    double x, y;
    unsigned code;
    char cmd[16];
    int n = sscanf(line, "%15s %lf %lf", cmd, &x, &y);

    if (n < 2) return;
    droiddeck_log("test", "input: %s", line);
    if (!strcmp(cmd, "key") || !strcmp(cmd, "keydown") || !strcmp(cmd, "keyup")) {
        code = (unsigned)x;
        if (strcmp(cmd, "keyup")) key_event(code, 1);
        if (strcmp(cmd, "keydown")) key_event(code, 0);
        return;
    }
    if (n < 3) return;
    if (!strcmp(cmd, "move")) pointer_event(x, y, 0, 0);
    else if (!strcmp(cmd, "rel")) pointer_delta(x, y);
    else if (!strcmp(cmd, "down")) pointer_event(x, y, BTN_LEFT, 1);
    else if (!strcmp(cmd, "up")) pointer_event(x, y, BTN_LEFT, 0);
    else if (!strcmp(cmd, "rdown")) pointer_event(x, y, BTN_RIGHT, 1);
    else if (!strcmp(cmd, "rup")) pointer_event(x, y, BTN_RIGHT, 0);
    else if (!strcmp(cmd, "click") || !strcmp(cmd, "rclick") || !strcmp(cmd, "dclick")) {
        uint32_t button = cmd[0] == 'r' ? BTN_RIGHT : BTN_LEFT;
        int times = cmd[0] == 'd' ? 2 : 1;
        pointer_event(x, y, 0, 0);
        for (int i = 0; i < times; i++) {
            pointer_event(x, y, button, 1);
            pointer_event(x, y, button, 0);
        }
    }
}

static int on_test_input(int fd, uint32_t mask, void *data) {
    ssize_t r;
    while ((r = read(fd, g_test_buf + g_test_len, sizeof(g_test_buf) - 1 - g_test_len)) > 0) {
        char *start = g_test_buf, *nl;
        g_test_len += (size_t)r;
        g_test_buf[g_test_len] = 0;
        while ((nl = strchr(start, '\n'))) {
            *nl = 0;
            test_input_line(start);
            start = nl + 1;
        }
        g_test_len = strlen(start);
        memmove(g_test_buf, start, g_test_len);
        if (g_test_len >= sizeof(g_test_buf) - 1) g_test_len = 0;
    }
    return 0;
}

static void start_test_input(struct wl_event_loop *loop) {
    const char *rt = getenv("XDG_RUNTIME_DIR");
    char path[512];
    int fd;

    if (!rt || !*rt) return;
    snprintf(path, sizeof(path), "%s/test-input", rt);
    unlink(path);
    if (mkfifo(path, 0600) != 0) return;
    if ((fd = open(path, O_RDWR | O_NONBLOCK | O_CLOEXEC)) < 0) return;
    wl_event_loop_add_fd(loop, fd, WL_EVENT_READABLE, on_test_input, NULL);
}


static struct wl_listener g_client_created = { .notify = on_client_created };

int droiddeck_wayland_run(void) {
    wl_list_init(&g_surfaces);
    wl_list_init(&g_toplevels);
    wl_list_init(&g_input_toplevels);
    wl_list_init(&g_outputs);
    wl_list_init(&g_refresh_clients);
    wl_list_init(&g_constraints);
    wl_list_init(&g_relative_pointers);
    open_session_log();

    if (vkp_ready() != 0) WLOGE("renderer unavailable; clients will connect but nothing is drawn");
    if (vkp_quest_layer_presentation() && sc_layer_available()) g_zero_copy = 1;

    struct wl_display *display = wl_display_create();
    if (!display) {
        WLOGE("wl_display_create failed");
        return 1;
    }

    const char *rt = getenv("XDG_RUNTIME_DIR");
    if (rt && *rt) {
        char p[512];
        snprintf(p, sizeof(p), "%s/wayland-0", rt);      unlink(p);
        snprintf(p, sizeof(p), "%s/wayland-0.lock", rt); unlink(p);
    }
    if (wl_display_add_socket(display, "wayland-0") != 0) {
        WLOGE("add_socket(wayland-0) failed in XDG_RUNTIME_DIR=%s (errno path/perms?)",
              rt ? rt : "(null)");
        return 1;
    }
    droiddeck_log("display", "Wayland compositor listening on %s/wayland-0", rt ? rt : "?");
    wl_log_set_handler_server(wl_log_to_session);
    wl_display_add_protocol_logger(display, log_protocol_error, NULL);
    /* A client that falls behind reading (gamescope at a few fps) must not be dropped for a full
     * event buffer: libwayland's default is 4 KB per direction. */
    wl_display_set_default_max_buffer_size(display, 1u << 20);
    wl_display_add_client_created_listener(display, &g_client_created);

    wl_global_create(display, &wl_compositor_interface, 6, NULL, bind_compositor);
    wl_global_create(display, &wl_subcompositor_interface, 1, NULL, bind_subcompositor);
    wl_global_create(display, &wp_viewporter_interface, 1, NULL, bind_viewporter);
    wl_display_init_shm(display);

    wl_global_create(display, &wl_output_interface, 4, NULL, bind_output);
    wl_global_create(display, &droiddeck_refresh_v1_interface, 1, NULL, bind_refresh);
    wl_global_create(display, &xdg_wm_base_interface, 1, NULL, bind_xdg_wm_base);
    wl_global_create(display, &zwp_linux_dmabuf_v1_interface, 4, NULL, bind_dmabuf);
    droiddeck_android_wlegl_init(display);
    wl_global_create(display, &wl_seat_interface, 9, NULL, bind_seat);
    wl_global_create(display, &droiddeck_desktop_v1_interface, 1, NULL, bind_desktop);
    wl_global_create(display, &wp_presentation_interface, 2, NULL, bind_presentation);
    wl_global_create(display, &zwp_pointer_constraints_v1_interface, 1, NULL, bind_pointer_constraints);
    wl_global_create(display, &zwp_relative_pointer_manager_v1_interface, 1, NULL, bind_relative_pointer_manager);
    droiddeck_ext_init(display);
    ahb_swapchain_init(display);
#ifdef DROIDDECK_FRAME_ACQUIRE_PROBE
    if (ahb_swapchain_advertised()) {
        wl_display_set_global_filter(display, frame_acquire_global_filter, NULL);
        wl_global_create(display, &droiddeck_frame_acquire_v1_interface, 1, NULL, bind_frame_acquire);
    }
#endif
    display_buffers_init(display);


    droiddeck_color_init(display);



    wl_list_init(&g_pending_releases);
    g_release_timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (g_release_timer_fd >= 0)
        g_release_source = wl_event_loop_add_fd(wl_display_get_event_loop(display), g_release_timer_fd,
                                                WL_EVENT_READABLE, on_release_timer, NULL);

    g_display = display;
    if (pipe2(g_input_pipe, O_CLOEXEC | O_NONBLOCK) == 0) {
        wl_event_loop_add_fd(wl_display_get_event_loop(display), g_input_pipe[0],
                             WL_EVENT_READABLE, on_input_readable, NULL);
    } else {
        WLOGE("input pipe creation failed");
    }
    start_test_input(wl_display_get_event_loop(display));
    if ((g_stats_timer = wl_event_loop_add_timer(wl_display_get_event_loop(display), on_stats_timer, NULL)))
        wl_event_source_timer_update(g_stats_timer, 10000);

    g_output_announced_refresh_mhz = atomic_load(&g_output_refresh_mhz);
    wl_display_run(display);

    wl_display_destroy(display);
    return 0;
}
