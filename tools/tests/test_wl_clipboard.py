"""Compiled regression tests for clipboard reader pipe draining in wl_clipboard.c."""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

CC = shutil.which("cc")
ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "app/src/main/cpp/waylandcomp/src/wl_clipboard.c"
HEADER = SOURCE.with_name("droiddeck_ext.h")

WAYLAND_H = """
#ifndef STUB_WAYLAND_SERVER_H
#define STUB_WAYLAND_SERVER_H
#include <stddef.h>
#include <stdint.h>

struct wl_display;
struct wl_event_loop;
struct wl_client;
struct wl_resource;
struct wl_event_source;
struct wl_global;
struct wl_interface { const char *name; };

struct wl_list { struct wl_list *prev, *next; };
static inline void wl_list_init(struct wl_list *l) { l->prev = l; l->next = l; }
static inline void wl_list_insert(struct wl_list *l, struct wl_list *e) {
    e->prev = l; e->next = l->next; l->next = e; e->next->prev = e;
}
static inline void wl_list_remove(struct wl_list *e) {
    e->prev->next = e->next; e->next->prev = e->prev; e->next = NULL; e->prev = NULL;
}
#define wl_container_of(ptr, sample, member) \
    ((__typeof__(sample))((char *)(ptr) - offsetof(__typeof__(*sample), member)))
#define wl_list_for_each(pos, head, member) \
    for (pos = wl_container_of((head)->next, pos, member); \
         &pos->member != (head); \
         pos = wl_container_of(pos->member.next, pos, member))
#define wl_list_for_each_safe(pos, tmp, head, member) \
    for (pos = wl_container_of((head)->next, pos, member), \
         tmp = wl_container_of((pos)->member.next, tmp, member); \
         &pos->member != (head); \
         pos = tmp, tmp = wl_container_of(pos->member.next, tmp, member))

struct wl_listener {
    struct wl_list link;
    void (*notify)(struct wl_listener *, void *);
};

#define WL_EVENT_READABLE 1u
#define WL_EVENT_WRITABLE 2u
#define WL_EVENT_HANGUP   4u
#define WL_EVENT_ERROR    8u

typedef void (*wl_resource_destroy_func_t)(struct wl_resource *);
typedef void (*wl_global_bind_func_t)(struct wl_client *, void *, uint32_t, uint32_t);
typedef int (*wl_event_loop_fd_func_t)(int, uint32_t, void *);
typedef int (*wl_event_loop_timer_func_t)(void *);

struct wl_data_offer_interface {
    void (*accept)(struct wl_client *, struct wl_resource *, uint32_t, const char *);
    void (*receive)(struct wl_client *, struct wl_resource *, const char *, int32_t);
    void (*destroy)(struct wl_client *, struct wl_resource *);
    void (*finish)(struct wl_client *, struct wl_resource *);
    void (*set_actions)(struct wl_client *, struct wl_resource *, uint32_t, uint32_t);
};
struct wl_data_source_interface {
    void (*offer)(struct wl_client *, struct wl_resource *, const char *);
    void (*destroy)(struct wl_client *, struct wl_resource *);
    void (*set_actions)(struct wl_client *, struct wl_resource *, uint32_t);
};
struct wl_data_device_interface {
    void (*start_drag)(struct wl_client *, struct wl_resource *, struct wl_resource *,
                       struct wl_resource *, struct wl_resource *, uint32_t);
    void (*set_selection)(struct wl_client *, struct wl_resource *, struct wl_resource *, uint32_t);
    void (*release)(struct wl_client *, struct wl_resource *);
};
struct wl_data_device_manager_interface {
    void (*create_data_source)(struct wl_client *, struct wl_resource *, uint32_t);
    void (*get_data_device)(struct wl_client *, struct wl_resource *, uint32_t, struct wl_resource *);
    void (*release)(struct wl_client *, struct wl_resource *);
};

extern const struct wl_interface wl_data_offer_interface;
extern const struct wl_interface wl_data_source_interface;
extern const struct wl_interface wl_data_device_interface;
extern const struct wl_interface wl_data_device_manager_interface;

struct wl_event_loop *wl_display_get_event_loop(struct wl_display *);
void wl_display_flush_clients(struct wl_display *);
void wl_display_add_destroy_listener(struct wl_display *, struct wl_listener *);
struct wl_global *wl_global_create(struct wl_display *, const struct wl_interface *, int, void *, wl_global_bind_func_t);
struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *, int, uint32_t, wl_event_loop_fd_func_t, void *);
struct wl_event_source *wl_event_loop_add_timer(struct wl_event_loop *, wl_event_loop_timer_func_t, void *);
int wl_event_source_timer_update(struct wl_event_source *, int);
int wl_event_source_remove(struct wl_event_source *);
struct wl_resource *wl_resource_create(struct wl_client *, const struct wl_interface *, int, uint32_t);
void wl_resource_set_implementation(struct wl_resource *, const void *, void *, wl_resource_destroy_func_t);
void *wl_resource_get_user_data(struct wl_resource *);
struct wl_client *wl_resource_get_client(struct wl_resource *);
int wl_resource_get_version(struct wl_resource *);
void wl_resource_destroy(struct wl_resource *);
void wl_client_post_no_memory(struct wl_client *);
void wl_data_source_send_send(struct wl_resource *, const char *, int32_t);
void wl_data_source_send_cancelled(struct wl_resource *);
void wl_data_device_send_data_offer(struct wl_resource *, struct wl_resource *);
void wl_data_device_send_selection(struct wl_resource *, struct wl_resource *);
void wl_data_offer_send_offer(struct wl_resource *, const char *);
#endif
"""

WLR_DATA_CONTROL_H = """
#ifndef STUB_WLR_DATA_CONTROL_H
#define STUB_WLR_DATA_CONTROL_H
#include "wayland-server.h"

struct zwlr_data_control_offer_v1_interface {
    void (*receive)(struct wl_client *, struct wl_resource *, const char *, int32_t);
    void (*destroy)(struct wl_client *, struct wl_resource *);
};
struct zwlr_data_control_source_v1_interface {
    void (*offer)(struct wl_client *, struct wl_resource *, const char *);
    void (*destroy)(struct wl_client *, struct wl_resource *);
};
struct zwlr_data_control_device_v1_interface {
    void (*set_selection)(struct wl_client *, struct wl_resource *, struct wl_resource *);
    void (*destroy)(struct wl_client *, struct wl_resource *);
    void (*set_primary_selection)(struct wl_client *, struct wl_resource *, struct wl_resource *);
};
struct zwlr_data_control_manager_v1_interface {
    void (*create_data_source)(struct wl_client *, struct wl_resource *, uint32_t);
    void (*get_data_device)(struct wl_client *, struct wl_resource *, uint32_t, struct wl_resource *);
    void (*destroy)(struct wl_client *, struct wl_resource *);
};

extern const struct wl_interface zwlr_data_control_offer_v1_interface;
extern const struct wl_interface zwlr_data_control_source_v1_interface;
extern const struct wl_interface zwlr_data_control_device_v1_interface;
extern const struct wl_interface zwlr_data_control_manager_v1_interface;

void zwlr_data_control_source_v1_send_send(struct wl_resource *, const char *, int32_t);
void zwlr_data_control_source_v1_send_cancelled(struct wl_resource *);
void zwlr_data_control_device_v1_send_data_offer(struct wl_resource *, struct wl_resource *);
void zwlr_data_control_device_v1_send_selection(struct wl_resource *, struct wl_resource *);
void zwlr_data_control_offer_v1_send_offer(struct wl_resource *, const char *);
#endif
"""

PROGRAM = """
#define _GNU_SOURCE 1
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "droiddeck_ext.h"
#include "wlr-data-control-unstable-v1-server-protocol.h"
#include "wl_clipboard.c"

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "FAIL line %d: %s\\n", __LINE__, #c); return 1; } } while (0)

const struct wl_interface wl_data_offer_interface = {"wl_data_offer"};
const struct wl_interface wl_data_source_interface = {"wl_data_source"};
const struct wl_interface wl_data_device_interface = {"wl_data_device"};
const struct wl_interface wl_data_device_manager_interface = {"wl_data_device_manager"};
const struct wl_interface zwlr_data_control_offer_v1_interface = {"zwlr_data_control_offer_v1"};
const struct wl_interface zwlr_data_control_source_v1_interface = {"zwlr_data_control_source_v1"};
const struct wl_interface zwlr_data_control_device_v1_interface = {"zwlr_data_control_device_v1"};
const struct wl_interface zwlr_data_control_manager_v1_interface = {"zwlr_data_control_manager_v1"};

struct wl_resource {
    struct wl_client *client;
    int version;
    void *user_data;
    wl_resource_destroy_func_t destroy;
};

struct wl_event_source {
    int kind; /* 1=fd, 2=timer */
    int fd;
    wl_event_loop_fd_func_t fd_cb;
    wl_event_loop_timer_func_t timer_cb;
    void *data;
    int active;
};

#define MAX_SOURCES 128
static struct wl_event_source g_sources[MAX_SOURCES];
static int g_active_fd_sources;
static int g_active_timer_sources;
static int g_fail_next_timer;
static int g_fail_next_timer_update;
static struct wl_listener *g_destroy_listener;
static int g_last_send_fd = -1;
static int g_cb_count;
static char g_cb_text[256];
static int g_display_stub;
static int g_loop_stub;
static int g_client_stub;

void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
const char *droiddeck_client_name(struct wl_client *client) { (void)client; return "gamescope"; }

void droiddeck_on_clipboard_text(const char *utf8, int len) {
    g_cb_count++;
    size_t n = (size_t)len < sizeof(g_cb_text) - 1 ? (size_t)len : sizeof(g_cb_text) - 1;
    memcpy(g_cb_text, utf8, n);
    g_cb_text[n] = 0;
}

struct wl_event_loop *wl_display_get_event_loop(struct wl_display *d) {
    (void)d; return (struct wl_event_loop *)&g_loop_stub;
}
void wl_display_flush_clients(struct wl_display *d) { (void)d; }
void wl_display_add_destroy_listener(struct wl_display *d, struct wl_listener *l) {
    (void)d; g_destroy_listener = l;
}
struct wl_global *wl_global_create(struct wl_display *d, const struct wl_interface *i, int v,
                                   void *data, wl_global_bind_func_t b) {
    (void)d; (void)i; (void)v; (void)data; (void)b; return NULL;
}

struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *l, int fd, uint32_t mask,
                                             wl_event_loop_fd_func_t cb, void *data) {
    (void)l; (void)mask;
    for (int i = 0; i < MAX_SOURCES; i++) {
        if (!g_sources[i].active) {
            g_sources[i] = (struct wl_event_source){ .kind = 1, .fd = fd, .fd_cb = cb, .data = data, .active = 1 };
            g_active_fd_sources++;
            return &g_sources[i];
        }
    }
    return NULL;
}

struct wl_event_source *wl_event_loop_add_timer(struct wl_event_loop *l,
                                                wl_event_loop_timer_func_t cb, void *data) {
    (void)l;
    if (g_fail_next_timer) {
        g_fail_next_timer = 0;
        return NULL;
    }
    for (int i = 0; i < MAX_SOURCES; i++) {
        if (!g_sources[i].active) {
            g_sources[i] = (struct wl_event_source){ .kind = 2, .fd = -1, .timer_cb = cb, .data = data, .active = 1 };
            g_active_timer_sources++;
            return &g_sources[i];
        }
    }
    return NULL;
}

int wl_event_source_timer_update(struct wl_event_source *s, int ms) {
    (void)s; (void)ms;
    if (g_fail_next_timer_update) {
        g_fail_next_timer_update = 0;
        return -1;
    }
    return 0;
}
int wl_event_source_remove(struct wl_event_source *s) {
    if (s && s->active) {
        if (s->kind == 1) g_active_fd_sources--;
        if (s->kind == 2) g_active_timer_sources--;
        s->active = 0;
    }
    return 0;
}

struct wl_resource *wl_resource_create(struct wl_client *c, const struct wl_interface *i, int v, uint32_t id) {
    (void)i; (void)id;
    struct wl_resource *r = calloc(1, sizeof(*r));
    r->client = c;
    r->version = v;
    return r;
}
void wl_resource_set_implementation(struct wl_resource *r, const void *impl, void *data,
                                    wl_resource_destroy_func_t destroy) {
    (void)impl; r->user_data = data; r->destroy = destroy;
}
void *wl_resource_get_user_data(struct wl_resource *r) { return r->user_data; }
struct wl_client *wl_resource_get_client(struct wl_resource *r) { return r->client; }
int wl_resource_get_version(struct wl_resource *r) { return r->version; }
void wl_resource_destroy(struct wl_resource *r) {
    if (r->destroy) r->destroy(r);
    free(r);
}
void wl_client_post_no_memory(struct wl_client *c) { (void)c; }

static void capture_send_fd(int32_t fd) {
    if (g_last_send_fd >= 0) close(g_last_send_fd);
    g_last_send_fd = dup(fd);
}
void wl_data_source_send_send(struct wl_resource *r, const char *m, int32_t fd) { (void)r; (void)m; capture_send_fd(fd); }
void wl_data_source_send_cancelled(struct wl_resource *r) { (void)r; }
void wl_data_device_send_data_offer(struct wl_resource *r, struct wl_resource *o) { (void)r; (void)o; }
void wl_data_device_send_selection(struct wl_resource *r, struct wl_resource *o) { (void)r; (void)o; }
void wl_data_offer_send_offer(struct wl_resource *r, const char *m) { (void)r; (void)m; }
void zwlr_data_control_source_v1_send_send(struct wl_resource *r, const char *m, int32_t fd) { (void)r; (void)m; capture_send_fd(fd); }
void zwlr_data_control_source_v1_send_cancelled(struct wl_resource *r) { (void)r; }
void zwlr_data_control_device_v1_send_data_offer(struct wl_resource *r, struct wl_resource *o) { (void)r; (void)o; }
void zwlr_data_control_device_v1_send_selection(struct wl_resource *r, struct wl_resource *o) { (void)r; (void)o; }
void zwlr_data_control_offer_v1_send_offer(struct wl_resource *r, const char *m) { (void)r; (void)m; }

static int pump_fd_sources(void) {
    int ran = 0;
    for (int i = 0; i < MAX_SOURCES; i++) {
        if (!g_sources[i].active || g_sources[i].kind != 1) continue;
        struct pollfd p = { .fd = g_sources[i].fd, .events = POLLIN };
        if (poll(&p, 1, 0) > 0) {
            uint32_t mask = 0;
            if (p.revents & POLLIN) mask |= WL_EVENT_READABLE;
            if (p.revents & POLLHUP) mask |= WL_EVENT_HANGUP;
            if (p.revents & POLLERR) mask |= WL_EVENT_ERROR;
            g_sources[i].fd_cb(g_sources[i].fd, mask, g_sources[i].data);
            ran++;
        }
    }
    return ran;
}

static int fire_all_timers(void) {
    int ran = 0;
    for (int i = 0; i < MAX_SOURCES; i++) {
        if (!g_sources[i].active || g_sources[i].kind != 2) continue;
        g_sources[i].timer_cb(g_sources[i].data);
        ran++;
    }
    return ran;
}

static struct wl_resource *make_text_source(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct source *s = calloc(1, sizeof(*s));
    s->res = wl_resource_create(c, &wl_data_source_interface, 3, 1);
    wl_resource_set_implementation(s->res, &data_source_impl, s, source_res_destroy);
    source_offer(c, s->res, "text/plain;charset=utf-8");
    return s->res;
}

static int take_send_fd(void) {
    int fd = g_last_send_fd;
    g_last_send_fd = -1;
    return fd;
}

static int test_host_text_race_does_not_epipe(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct wl_resource *src = make_text_source();
    set_selection(c, src);
    int wfd = take_send_fd();
    CHECK(wfd >= 0);

    /* Exact #4800 order: host text arrives before gamescope writes to the send pipe. */
    clipboard_host_text(strdup("123456"), 6);
    CHECK(g_reader == NULL);
    CHECK(g_active_fd_sources == 1);

    ssize_t wrote = write(wfd, "123456", 6);
    CHECK(wrote == 6);
    close(wfd);

    CHECK(pump_fd_sources() == 1);
    CHECK(g_cb_count == 0);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    wl_resource_destroy(src);
    return 0;
}

static int test_superseded_selection_drains_old_and_reads_new(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct wl_resource *src1 = make_text_source();
    struct wl_resource *src2 = make_text_source();

    set_selection(c, src1);
    int wfd1 = take_send_fd();
    CHECK(wfd1 >= 0);

    set_selection(c, src2);
    int wfd2 = take_send_fd();
    CHECK(wfd2 >= 0);
    CHECK(g_active_fd_sources == 2);

    /* Both clients write; stale pipe must succeed without EPIPE and not invoke callback. */
    CHECK(write(wfd1, "stale", 5) == 5);
    close(wfd1);
    CHECK(write(wfd2, "fresh", 5) == 5);
    close(wfd2);

    while (pump_fd_sources() > 0) {}
    CHECK(g_cb_count == 1);
    CHECK(strcmp(g_cb_text, "fresh") == 0);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);

    wl_resource_destroy(src1);
    wl_resource_destroy(src2);
    return 0;
}

static int test_source_destroy_drains_without_epipe_or_uaf(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct wl_resource *src = make_text_source();
    set_selection(c, src);
    int wfd = take_send_fd();
    CHECK(wfd >= 0);

    /* Source destroyed while client still holds write end. */
    wl_resource_destroy(src);
    CHECK(g_reader == NULL);
    CHECK(g_active_fd_sources == 1);

    CHECK(write(wfd, "late", 4) == 4);
    close(wfd);
    CHECK(pump_fd_sources() == 1);
    CHECK(g_cb_count == 0);
    CHECK(g_active_fd_sources == 0);
    return 0;
}

static int test_oversized_write_drains_without_epipe(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct wl_resource *src = make_text_source();
    set_selection(c, src);
    int wfd = take_send_fd();
    CHECK(wfd >= 0);
    CHECK(fcntl(wfd, F_SETFL, fcntl(wfd, F_GETFL) | O_NONBLOCK) == 0);

    char chunk[16384];
    memset(chunk, 'A', sizeof(chunk));
    size_t total = 0;
    size_t target = CLIP_MAX_BYTES + CLIP_DRAIN_BUDGET * 2;
    while (total < target) {
        size_t n = target - total < sizeof(chunk) ? target - total : sizeof(chunk);
        ssize_t w = write(wfd, chunk, n);
        if (w > 0) {
            total += (size_t)w;
        } else {
            CHECK(w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR));
        }
        pump_fd_sources();
    }
    close(wfd);
    while (pump_fd_sources() > 0) {}
    CHECK(g_cb_count == 0);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    wl_resource_destroy(src);
    return 0;
}

static int test_drain_yields_after_budget_and_timer_failure_aborts_reader(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct wl_resource *src = make_text_source();
    g_fail_next_timer = 1;
    set_selection(c, src);
    CHECK(take_send_fd() < 0);
    CHECK(g_reader == NULL);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    wl_resource_destroy(src);

    src = make_text_source();
    g_fail_next_timer_update = 1;
    set_selection(c, src);
    CHECK(take_send_fd() < 0);
    CHECK(g_reader == NULL);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    wl_resource_destroy(src);

    src = make_text_source();
    set_selection(c, src);
    int wfd = take_send_fd();
    CHECK(wfd >= 0);
    CHECK(fcntl(wfd, F_SETFL, fcntl(wfd, F_GETFL) | O_NONBLOCK) == 0);
    clipboard_host_text(strdup("budget"), 6);
    CHECK(g_active_fd_sources == 1);

    char chunk[16384];
    memset(chunk, 'B', sizeof(chunk));
    size_t buffered = 0;
    for (;;) {
        ssize_t w = write(wfd, chunk, sizeof(chunk));
        if (w > 0) {
            buffered += (size_t)w;
            if (buffered >= CLIP_DRAIN_BUDGET) break;
        } else {
            CHECK(w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK));
            break;
        }
    }
    close(wfd);
    if (buffered >= CLIP_DRAIN_BUDGET) {
        CHECK(pump_fd_sources() == 1);
        CHECK(g_active_fd_sources == 1);
    }
    while (pump_fd_sources() > 0) {}
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    wl_resource_destroy(src);
    return 0;
}

static int test_silent_discarded_reader_cleans_up_on_timeout_and_display_destroy(void) {
    struct wl_client *c = (struct wl_client *)&g_client_stub;
    struct wl_resource *src = make_text_source();
    set_selection(c, src);
    int wfd = take_send_fd();
    CHECK(wfd >= 0);

    clipboard_host_text(strdup("timeout-test"), 12);
    CHECK(g_active_fd_sources == 1);
    CHECK(fire_all_timers() == 1);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    close(wfd);
    wl_resource_destroy(src);

    /* Display destroy tears down any remaining draining readers cleanly. */
    src = make_text_source();
    set_selection(c, src);
    wfd = take_send_fd();
    clipboard_host_text(strdup("destroy-test"), 12);
    CHECK(g_active_fd_sources == 1);
    CHECK(g_destroy_listener != NULL);
    g_destroy_listener->notify(g_destroy_listener, &g_display_stub);
    CHECK(g_active_fd_sources == 0);
    CHECK(g_active_timer_sources == 0);
    close(wfd);
    wl_resource_destroy(src);
    return 0;
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    clipboard_init((struct wl_display *)&g_display_stub);
    if (test_host_text_race_does_not_epipe()) return 1;
    g_cb_count = 0;
    if (test_superseded_selection_drains_old_and_reads_new()) return 1;
    g_cb_count = 0;
    if (test_source_destroy_drains_without_epipe_or_uaf()) return 1;
    g_cb_count = 0;
    if (test_oversized_write_drains_without_epipe()) return 1;
    g_cb_count = 0;
    if (test_silent_discarded_reader_cleans_up_on_timeout_and_display_destroy()) return 1;
    g_cb_count = 0;
    if (test_drain_yields_after_budget_and_timer_failure_aborts_reader()) return 1;
    return 0;
}
"""


@unittest.skipUnless(CC, "C compiler required")
class WlClipboardDrainTest(unittest.TestCase):
    def test_superseded_and_oversized_readers_drain_without_epipe(self):
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            (t / "wayland-server.h").write_text(WAYLAND_H)
            (t / "wlr-data-control-unstable-v1-server-protocol.h").write_text(WLR_DATA_CONTROL_H)
            (t / "droiddeck_ext.h").write_text(HEADER.read_text())
            (t / "wl_clipboard.c").write_text(SOURCE.read_text())
            src = t / "test.c"
            exe = t / "test"
            src.write_text(PROGRAM)
            compiled = subprocess.run(
                [CC, "-Wall", "-Wextra", "-Wno-unused-parameter", "-I", str(t), str(src), "-o", str(exe)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(compiled.returncode, 0, compiled.stderr)
            ran = subprocess.run([str(exe)], capture_output=True, text=True, timeout=15)
            self.assertEqual(ran.returncode, 0, ran.stderr)


if __name__ == "__main__":
    unittest.main()
