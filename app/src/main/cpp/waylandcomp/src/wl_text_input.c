#define _GNU_SOURCE 1
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <limits.h>
#include <fcntl.h>
#include <unistd.h>
#include "droiddeck_ext.h"
#include "text-input-unstable-v3-server-protocol.h"

#ifndef KEY_BACKSPACE
#define KEY_BACKSPACE 14
#endif
#ifndef KEY_DELETE
#define KEY_DELETE 111
#endif
#ifndef KEY_ENTER
#define KEY_ENTER 28
#endif
#ifndef KEY_TAB
#define KEY_TAB 15
#endif

static struct wl_display *g_disp;

struct text_input {
    struct wl_resource *res;
    struct wl_client *client;
    struct wl_list link;
    struct wl_resource *entered;
    uint32_t serial;

    int p_enable, p_disable, p_rect_set, p_content_set;
    int p_rect[4];
    uint32_t p_hint, p_purpose;
    int enabled;
    int rect[4];
    uint32_t hint, purpose;
    int has_preedit;
};
static struct wl_list g_inputs;
static struct wl_resource *g_target;

static int g_told_enabled, g_told_rect[4];
static struct text_input *g_told_ti;

/* The guest recipient and keyboard focus that queued host text was typed for. */
static struct text_input *g_recipient;
static uint32_t g_generation;
static char g_generation_path[PATH_MAX];
static char g_target_epoch_path[PATH_MAX];
static char g_state_path[PATH_MAX];

static int publish_value(const char *path, const char *value) {
    if (!path || !path[0]) return 0;
    char tmp[PATH_MAX + 5];
    if (snprintf(tmp, sizeof(tmp), "%s.tmp", path) >= (int)sizeof(tmp)) {
        unlink(path);
        return 0;
    }
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) { unlink(path); return 0; }
    size_t len = strlen(value);
    ssize_t written = write(fd, value, len);
    close(fd);
    if (written != (ssize_t)len) {
        unlink(tmp);
        /* Without a current value readers must refuse frames instead of trusting a stale file. */
        unlink(path);
        return 0;
    }
    if (rename(tmp, path) != 0) {
        unlink(tmp);
        unlink(path);
        return 0;
    }
    return 1;
}

static void publish_number(const char *path, uint32_t value) {
    char buf[16];
    snprintf(buf, sizeof(buf), "%u\n", value);
    publish_value(path, buf);
}

static int g_state_transitions;
static char g_published_state[32];

static void publish_state(void) {
    if (!g_state_path[0] || g_state_transitions > 0) return;
    char buf[32];
    snprintf(buf, sizeof(buf), "%u %u %d\n", text_input_generation(),
             droiddeck_ime_target_epoch(), text_input_target_is_live() ? 1 : 0);
    if (g_published_state[0] && strcmp(g_published_state, buf) == 0) return;
    if (publish_value(g_state_path, buf)) snprintf(g_published_state, sizeof(g_published_state), "%s", buf);
    else g_published_state[0] = 0;
}

void text_input_begin_state_transition(void) { g_state_transitions++; }

void text_input_end_state_transition(void) {
    if (g_state_transitions > 0) g_state_transitions--;
    if (g_state_transitions == 0) publish_state();
}

void text_input_publish_state(void) { publish_state(); }

static void publish_generation(uint32_t generation) {
    publish_number(g_generation_path, generation);
    publish_state();
}

void text_input_publish_target_epoch(uint32_t epoch) {
    publish_number(g_target_epoch_path, epoch);
    publish_state();
}

void text_input_set_generation_path(const char *path) {
    g_published_state[0] = 0;
    if (!path) {
        g_generation_path[0] = '\0';
        g_target_epoch_path[0] = '\0';
        g_state_path[0] = '\0';
        return;
    }
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(g_generation_path)) return;
    memcpy(g_generation_path, path, len + 1);
    if (snprintf(g_target_epoch_path, sizeof(g_target_epoch_path), "%s.target", path) >=
        (int)sizeof(g_target_epoch_path)) {
        g_target_epoch_path[0] = '\0';
    }
    if (snprintf(g_state_path, sizeof(g_state_path), "%s.state", path) >=
        (int)sizeof(g_state_path)) {
        g_state_path[0] = '\0';
    }
    publish_generation(text_input_generation());
    text_input_publish_target_epoch(droiddeck_ime_target_epoch());
}

static void bump_generation(void) {
    uint32_t generation = __atomic_add_fetch(&g_generation, 1, __ATOMIC_RELAXED);
    publish_generation(generation);
}

static const char *ti_program(struct text_input *ti) { return droiddeck_client_name(ti->client); }

static struct text_input *active_input(void) {
    struct text_input *ti;
    if (!g_target) return NULL;
    wl_list_for_each(ti, &g_inputs, link)
        if (ti->entered == g_target && ti->enabled) return ti;
    return NULL;
}

uint32_t text_input_generation(void) { return __atomic_load_n(&g_generation, __ATOMIC_RELAXED); }

static int g_target_is_live;

static void refresh_live_target(void) {
    int live = g_target && droiddeck_ime_target() == g_target;
    __atomic_store_n(&g_target_is_live, live, __ATOMIC_RELEASE);
}

void text_input_refresh_live_target(void) { refresh_live_target(); }

int text_input_target_is_live(void) { return __atomic_load_n(&g_target_is_live, __ATOMIC_ACQUIRE); }


static void tell_app(void) {
    struct text_input *ti = active_input();
    int enabled = ti != NULL, rect[4] = {0, 0, 0, 0};
    if (ti != g_recipient) {
        g_recipient = ti;
        bump_generation();
    }
    if (ti) {
        int ox = 0, oy = 0;
        droiddeck_surface_scene_origin(ti->entered, &ox, &oy);
        rect[0] = ti->rect[0] + ox; rect[1] = ti->rect[1] + oy;
        rect[2] = ti->rect[2]; rect[3] = ti->rect[3];
    }
    if (enabled == g_told_enabled && ti == g_told_ti && !memcmp(rect, g_told_rect, sizeof(rect))) return;
    if (enabled && (!g_told_enabled || ti != g_told_ti))
        droiddeck_log("text-input", "text input enabled by %s (cursor rect %d,%d %dx%d)", ti_program(ti),
                   rect[0], rect[1], rect[2], rect[3]);
    else if (enabled)
        droiddeck_log("text-input", "cursor rect from %s: %d,%d %dx%d", ti_program(ti), rect[0], rect[1], rect[2], rect[3]);
    else
        droiddeck_log("text-input", "text input disabled%s%s", g_told_ti ? " by " : "", g_told_ti ? ti_program(g_told_ti) : "");
    g_told_enabled = enabled;
    g_told_ti = ti;
    memcpy(g_told_rect, rect, sizeof(rect));
    droiddeck_on_text_input(enabled, enabled ? ti_program(ti) : "", rect[0], rect[1], rect[2], rect[3]);
}


static void send_leave(struct text_input *ti) {
    if (!ti->entered) return;
    zwp_text_input_v3_send_leave(ti->res, ti->entered);
    ti->entered = NULL;
    ti->enabled = 0;
    ti->has_preedit = 0;
}

void droiddeck_text_input_refocus(void) {
    struct wl_resource *t = droiddeck_ime_target();
    struct text_input *ti;
    if (t == g_target) {
        refresh_live_target();
        return;
    }
    wl_list_for_each(ti, &g_inputs, link)
        if (ti->entered && ti->entered != t) send_leave(ti);
    g_target = t;
    /* The keyboard focus moved: text queued for the previous focus must not follow it. */
    bump_generation();
    if (t) {
        struct wl_client *c = wl_resource_get_client(t);
        wl_list_for_each(ti, &g_inputs, link) {
            if (ti->client != c || ti->entered == t) continue;
            ti->entered = t;
            zwp_text_input_v3_send_enter(ti->res, t);
        }
    }
    tell_app();
    refresh_live_target();
    wl_display_flush_clients(g_disp);
}

void droiddeck_text_input_surface_gone(struct wl_resource *surface) {
    struct text_input *ti;
    wl_list_for_each(ti, &g_inputs, link)
        if (ti->entered == surface) { ti->entered = NULL; ti->enabled = 0; ti->has_preedit = 0; }
    if (g_target == surface) { g_target = NULL; bump_generation(); }
    {
        struct text_input *active = active_input();
        if (active != g_recipient) { g_recipient = active; bump_generation(); }
    }
    if (g_told_ti && g_told_ti->entered == NULL && g_told_enabled) tell_app();
    refresh_live_target();
}


static void ti_res_destroy(struct wl_resource *r) {
    struct text_input *ti = wl_resource_get_user_data(r);
    if (!ti) return;
    wl_list_remove(&ti->link);
    if (g_recipient == ti) { g_recipient = NULL; bump_generation(); }
    if (g_told_ti == ti) { g_told_ti = NULL; g_told_enabled = 0; memset(g_told_rect, 0, sizeof(g_told_rect));
                           droiddeck_on_text_input(0, "", 0, 0, 0, 0); }
    free(ti);
}

static void ti_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void ti_enable(struct wl_client *c, struct wl_resource *r) {
    struct text_input *ti = wl_resource_get_user_data(r);
    if (ti) { ti->p_enable = 1; ti->p_disable = 0; }
}
static void ti_disable(struct wl_client *c, struct wl_resource *r) {
    struct text_input *ti = wl_resource_get_user_data(r);
    if (ti) { ti->p_disable = 1; ti->p_enable = 0; }
}
static void ti_set_surrounding_text(struct wl_client *c, struct wl_resource *r, const char *text, int32_t cursor, int32_t anchor) {}
static void ti_set_text_change_cause(struct wl_client *c, struct wl_resource *r, uint32_t cause) {}
static void ti_set_content_type(struct wl_client *c, struct wl_resource *r, uint32_t hint, uint32_t purpose) {
    struct text_input *ti = wl_resource_get_user_data(r);
    if (ti) { ti->p_hint = hint; ti->p_purpose = purpose; ti->p_content_set = 1; }
}
static void ti_set_cursor_rectangle(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {
    struct text_input *ti = wl_resource_get_user_data(r);
    if (!ti) return;
    ti->p_rect[0] = x; ti->p_rect[1] = y; ti->p_rect[2] = w; ti->p_rect[3] = h;
    ti->p_rect_set = 1;
}
static void ti_commit(struct wl_client *c, struct wl_resource *r) {
    struct text_input *ti = wl_resource_get_user_data(r);
    if (!ti) return;
    ti->serial++;
    if (ti->p_enable) {
        ti->enabled = ti->entered != NULL;
        memset(ti->rect, 0, sizeof(ti->rect));
        ti->hint = 0; ti->purpose = 0;
        ti->has_preedit = 0;
    }
    if (ti->p_disable) { ti->enabled = 0; ti->has_preedit = 0; }
    if (ti->p_rect_set) memcpy(ti->rect, ti->p_rect, sizeof(ti->rect));
    if (ti->p_content_set) { ti->hint = ti->p_hint; ti->purpose = ti->p_purpose; }
    ti->p_enable = ti->p_disable = ti->p_rect_set = ti->p_content_set = 0;
    tell_app();
}
static void ti_set_available_actions(struct wl_client *c, struct wl_resource *r, struct wl_array *a) {}
static void ti_show_input_panel(struct wl_client *c, struct wl_resource *r) {}
static void ti_hide_input_panel(struct wl_client *c, struct wl_resource *r) {}

static const struct zwp_text_input_v3_interface ti_impl = {
    .destroy = ti_destroy, .enable = ti_enable, .disable = ti_disable,
    .set_surrounding_text = ti_set_surrounding_text, .set_text_change_cause = ti_set_text_change_cause,
    .set_content_type = ti_set_content_type, .set_cursor_rectangle = ti_set_cursor_rectangle,
    .commit = ti_commit, .set_available_actions = ti_set_available_actions,
    .show_input_panel = ti_show_input_panel, .hide_input_panel = ti_hide_input_panel,
};

static void tim_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void tim_get_text_input(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *seat) {
    struct text_input *ti = calloc(1, sizeof(*ti));
    if (!ti) { wl_client_post_no_memory(c); return; }
    ti->res = wl_resource_create(c, &zwp_text_input_v3_interface, wl_resource_get_version(r), id);
    if (!ti->res) { free(ti); wl_client_post_no_memory(c); return; }
    ti->client = c;
    wl_resource_set_implementation(ti->res, &ti_impl, ti, ti_res_destroy);
    wl_list_insert(&g_inputs, &ti->link);
    if (g_target && wl_resource_get_client(g_target) == c) {
        ti->entered = g_target;
        zwp_text_input_v3_send_enter(ti->res, g_target);
    }
}
static const struct zwp_text_input_manager_v3_interface tim_impl = {
    .destroy = tim_destroy, .get_text_input = tim_get_text_input,
};
static void bind_text_input_manager(struct wl_client *c, void *data, uint32_t ver, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_text_input_manager_v3_interface, ver, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &tim_impl, NULL, NULL);
}


static size_t utf8_chars(const char *s, size_t len) {
    size_t n = 0;
    for (size_t i = 0; i < len; i++) if (((unsigned char)s[i] & 0xC0) != 0x80) n++;
    return n;
}

static int32_t utf8_offset(const char *s, size_t len, int chars) {
    if (chars < 0) return (int32_t)len;
    size_t i = 0;
    while (i < len && chars > 0) {
        i++;
        while (i < len && ((unsigned char)s[i] & 0xC0) == 0x80) i++;
        chars--;
    }
    return (int32_t)i;
}

static int control_evdev(unsigned char c) {
    switch (c) {
    case '\r': case '\n': return KEY_ENTER;
    case '\b': return KEY_BACKSPACE;
    case 0x7f: return KEY_DELETE;
    case '\t': return KEY_TAB;
    default: return -1;
    }
}

static int all_controls(const char *utf8, size_t len) {
    for (size_t i = 0; i < len; i++)
        if (control_evdev((unsigned char)utf8[i]) < 0) return 0;
    return 1;
}

/* Taps [code] unless raw input still holds it: a tap's release must not end another source's hold.
 * Draining raw input can move the guest recipient or live target; both identities must still match. */
static int tap_unheld_control(uint32_t code, uint32_t generation, uint32_t target_epoch) {
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) return 0;
    if (!text_input_target_is_live()) return 0;
    droiddeck_dispatch_pending_input();
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) return 0;
    if (!text_input_target_is_live()) return 0;
    if (droiddeck_key_is_down(code)) return 1;
    droiddeck_inject_key(code, 1);
    droiddeck_inject_key(code, 0);
    return 1;
}

/* Software editing controls follow the live raw keyboard target rather than the prior receiver. */
static int tap_unheld_control_live(uint32_t code, uint32_t generation, uint32_t target_epoch) {
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) return 0;
    droiddeck_dispatch_pending_input();
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) return 0;
    if (droiddeck_key_is_down(code)) return 1;
    droiddeck_inject_key(code, 1);
    droiddeck_inject_key(code, 0);
    return 1;
}

int text_input_host_commit(const char *utf8, size_t len, uint32_t generation, uint32_t target_epoch,
                           int hardware) {
    struct text_input *ti = active_input();
    if (!ti) {
        droiddeck_log("text-input", "typed text (%zu chars): no program accepts Wayland text input", utf8_chars(utf8, len));
        return 0;
    }
    if (hardware && (!text_input_target_is_live() ||
                     droiddeck_ime_target_epoch() != target_epoch)) {
        droiddeck_log("text-input", "dropped physical commit after the live key target changed");
        return 0;
    }
    if (len > 0 && all_controls(utf8, len)) {
        if (text_input_generation() != generation ||
            (hardware && droiddeck_ime_target_epoch() != target_epoch)) {
            droiddeck_log("text-input", "dropped stale soft controls after the guest target changed");
            return 1;
        }
        for (size_t i = 0; i < len; i++) {
            uint32_t code = (uint32_t)control_evdev((unsigned char)utf8[i]);
            int tapped = hardware ? tap_unheld_control(code, generation, target_epoch)
                                  : tap_unheld_control_live(code, generation, target_epoch);
            if (!tapped) {
                droiddeck_log("text-input", "stopped soft controls after the guest text recipient changed");
                return 1;
            }
        }
        droiddeck_log("text-input", "injected %zu soft control(s) to %s", len, ti_program(ti));
        return 1;
    }
    if (ti->has_preedit) { zwp_text_input_v3_send_preedit_string(ti->res, "", 0, 0); ti->has_preedit = 0; }
    zwp_text_input_v3_send_commit_string(ti->res, utf8);
    zwp_text_input_v3_send_done(ti->res, ti->serial);
    droiddeck_log("text-input", "committed %zu chars to %s", utf8_chars(utf8, len), ti_program(ti));
    return 1;
}

void text_input_host_preedit(const char *utf8, size_t len, int cursor_begin, int cursor_end) {
    struct text_input *ti = active_input();
    if (!ti) return;
    if (!len && !ti->has_preedit) return;
    zwp_text_input_v3_send_preedit_string(ti->res, len ? utf8 : "",
                                          utf8_offset(utf8, len, cursor_begin), utf8_offset(utf8, len, cursor_end));
    zwp_text_input_v3_send_done(ti->res, ti->serial);
    ti->has_preedit = len > 0;
}

void text_input_host_delete(int before, int after, uint32_t generation, uint32_t target_epoch) {
    if (before <= 0 && after <= 0) return;
    if (before > 64) before = 64;
    if (after > 64) after = 64;
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) {
        droiddeck_log("text-input", "dropped stale deletion after the guest target changed");
        return;
    }
    struct text_input *ti = active_input();
    if (ti && ti->has_preedit) {
        zwp_text_input_v3_send_preedit_string(ti->res, "", 0, 0);
        zwp_text_input_v3_send_done(ti->res, ti->serial);
        ti->has_preedit = 0;
    }
    for (int i = 0; i < before; i++) {
        if (!tap_unheld_control(KEY_BACKSPACE, generation, target_epoch)) {
            droiddeck_log("text-input", "stopped deleting after the guest text recipient changed");
            return;
        }
    }
    for (int i = 0; i < after; i++) {
        if (!tap_unheld_control(KEY_DELETE, generation, target_epoch)) {
            droiddeck_log("text-input", "stopped deleting after the guest text recipient changed");
            return;
        }
    }
    droiddeck_log("text-input", "deleted %d before / %d after the caret (as key presses)", before, after);
}

void text_input_init(struct wl_display *display) {
    g_disp = display;
    wl_list_init(&g_inputs);
    wl_global_create(display, &zwp_text_input_manager_v3_interface, 1, NULL, bind_text_input_manager);
}
