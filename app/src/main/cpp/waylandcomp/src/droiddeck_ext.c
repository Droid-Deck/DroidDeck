#define _GNU_SOURCE 1
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <limits.h>
#include <linux/input-event-codes.h>
#include <android/log.h>
#include "droiddeck_ext.h"
#include "ahb_swapchain.h"
#include "droiddeck_color.h"

#if defined(__GNUC__)
extern uint32_t droiddeck_ime_target_serial(void) __attribute__((weak));
#endif

static uint32_t current_target_serial(void) {
#if defined(__GNUC__)
    if (droiddeck_ime_target_serial) return droiddeck_ime_target_serial();
#endif
    return 0;
}

enum host_kind { HOST_CLIPBOARD = 1, HOST_TEXT_COMMIT, HOST_TEXT_PREEDIT, HOST_TEXT_DELETE, HOST_ZERO_COPY, HOST_HDR_OUTPUT, HOST_KEY, HOST_SELECT_GAME_FIELD, HOST_MIRROR_CAPTURE };

struct host_msg {
    enum host_kind kind;
    char *text;
    size_t len;
    int a, b;
    uint32_t generation;
    uint32_t batch;
    uint32_t target_epoch;
    uint32_t target_serial;
    uint32_t key_token;
    int hardware;
    int control_fallback;
    int epoch_bound;
    int deferred;
    struct host_msg *next;
};

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static struct host_msg *g_head, *g_tail;
static int g_wake[2] = {-1, -1};

/* Compositor-thread-only fallback ordering state. */
static int g_pending_token, g_pending_submit;
static uint32_t g_pending_submit_generation, g_pending_batch, g_pending_submit_target_epoch;
static uint32_t g_pending_submit_target_serial;
static int g_fallback_failed;
static int g_next_token = 1;
static struct host_msg *g_deferred_head, *g_deferred_tail;
static size_t g_deferred_count, g_deferred_bytes;
static int g_deferred_overflow;
static int g_completed_token, g_completed_result;

#define DROIDDECK_EVDEV_KEY_MAX 768
#define DROIDDECK_TEXT_DEFERRED_LIMIT 256
#define DROIDDECK_TEXT_DEFERRED_BYTES (256 * 1024)
static unsigned char g_ordered_key_down[DROIDDECK_EVDEV_KEY_MAX];
static uint32_t g_tagged_key_owner[DROIDDECK_EVDEV_KEY_MAX];

void droiddeck_host_forget_key_owner(uint32_t evdev) {
    if (evdev < DROIDDECK_EVDEV_KEY_MAX) {
        g_tagged_key_owner[evdev] = 0;
        g_ordered_key_down[evdev] = 0;
    }
}

void droiddeck_host_text_input_fallback_complete(int token, int result) {
    pthread_mutex_lock(&g_mu);
    g_completed_token = token;
    g_completed_result = result;
    pthread_mutex_unlock(&g_mu);
    if (g_wake[1] >= 0) {
        char c = 1;
        ssize_t n = write(g_wake[1], &c, 1);
        (void)n;
    }
}

static void host_post_from_epoch_full(enum host_kind kind, const char *text, size_t len, int a, int b,
                                      uint32_t generation, uint32_t batch, uint32_t target_epoch,
                                      uint32_t key_token, int hardware, int control_fallback,
                                      int epoch_bound) {
    struct host_msg *m = calloc(1, sizeof(*m));
    if (!m) return;
    m->kind = kind;
    m->a = a; m->b = b;
    m->batch = batch;
    m->key_token = key_token;
    m->target_serial = current_target_serial();
    m->hardware = hardware;
    m->control_fallback = control_fallback;
    m->epoch_bound = epoch_bound;
    if (kind == HOST_TEXT_COMMIT || kind == HOST_TEXT_PREEDIT || kind == HOST_TEXT_DELETE ||
        kind == HOST_KEY || kind == HOST_SELECT_GAME_FIELD)
        m->generation = generation;
    if (kind == HOST_TEXT_COMMIT || kind == HOST_TEXT_DELETE || kind == HOST_KEY ||
        kind == HOST_SELECT_GAME_FIELD)
        m->target_epoch = target_epoch;
    if (text && len) {
        if (!(m->text = malloc(len + 1))) { free(m); return; }
        memcpy(m->text, text, len);
        m->text[len] = 0;
        m->len = len;
    }
    pthread_mutex_lock(&g_mu);
    if (g_tail) g_tail->next = m; else g_head = m;
    g_tail = m;
    pthread_mutex_unlock(&g_mu);
    if (g_wake[1] >= 0) {
        char c = 1;
        ssize_t n = write(g_wake[1], &c, 1);
        (void)n;
    }
}

static void host_post_from_epoch(enum host_kind kind, const char *text, size_t len, int a, int b,
                                 uint32_t generation, uint32_t batch, uint32_t target_epoch,
                                 uint32_t key_token, int hardware) {
    host_post_from_epoch_full(kind, text, len, a, b, generation, batch, target_epoch, key_token,
                              hardware, 0, 0);
}

static void host_post_from(enum host_kind kind, const char *text, size_t len, int a, int b,
                           uint32_t generation, uint32_t batch) {
    host_post_from_epoch(kind, text, len, a, b, generation, batch, droiddeck_ime_target_epoch(), 0, 0);
}

static void host_post(enum host_kind kind, const char *text, size_t len, int a, int b) {
    uint32_t generation = 0;
    if (kind == HOST_TEXT_COMMIT || kind == HOST_TEXT_PREEDIT || kind == HOST_TEXT_DELETE ||
        kind == HOST_KEY || kind == HOST_SELECT_GAME_FIELD)
        generation = text_input_generation();
    host_post_from(kind, text, len, a, b, generation, 0);
}

void droiddeck_host_clipboard_text(const char *utf8, int len) {
    host_post(HOST_CLIPBOARD, utf8, len > 0 ? (size_t)len : 0, 0, 0);
}
void droiddeck_host_text_commit(const char *utf8, int len) {
    host_post(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0);
}
void droiddeck_host_text_commit_batch(const char *utf8, int len, uint32_t batch) {
    host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0,
                              text_input_generation(), batch, droiddeck_ime_target_epoch(), 0, 0, 0, 0);
}
void droiddeck_host_text_commit_batch_hardware(const char *utf8, int len, uint32_t batch,
                                                int hardware) {
    host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0,
                              text_input_generation(), batch, droiddeck_ime_target_epoch(), 0,
                              hardware ? 1 : 0, 0, 0);
}
void droiddeck_host_text_commit_from(const char *utf8, int len, uint32_t generation, uint32_t batch) {
    host_post_from(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0, generation, batch);
}
void droiddeck_host_text_commit_from_epoch(const char *utf8, int len, uint32_t generation,
                                           uint32_t target_epoch, uint32_t batch) {
    host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0,
                              generation, batch, target_epoch, 0, 0, 0, 1);
}

void droiddeck_host_text_commit_from_epoch_hardware(const char *utf8, int len, uint32_t generation,
                                                    uint32_t target_epoch, uint32_t batch, int hardware) {
    host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0,
                              generation, batch, target_epoch, 0, hardware, 0, 1);
}

void droiddeck_host_text_commit_from_hardware(const char *utf8, int len, uint32_t generation,
                                              uint32_t batch, int hardware) {
    host_post_from_epoch(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0, generation, batch,
                         droiddeck_ime_target_epoch(), 0, hardware);
}

void droiddeck_host_text_control_from_epoch(const char *utf8, int len, uint32_t generation,
                                            uint32_t target_epoch, uint32_t batch) {
    host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0,
                              generation, batch, target_epoch, 0, 0, 1, 0);
}

void droiddeck_host_text_control(const char *utf8, int len, uint32_t batch) {
    host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, len > 0 ? (size_t)len : 0, 0, 0,
                              text_input_generation(), batch, droiddeck_ime_target_epoch(), 0, 0, 1, 0);
}
void droiddeck_host_text_commit_and_submit(const char *utf8, int len) {
    if (len > 0)
        host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, (size_t)len, 1, 0,
                                  text_input_generation(), 0, droiddeck_ime_target_epoch(),
                                  0, 0, 0, 1);
}
void droiddeck_host_text_commit_and_submit_from(const char *utf8, int len, uint32_t generation) {
    if (len > 0)
        host_post_from_epoch_full(HOST_TEXT_COMMIT, utf8, (size_t)len, 1, 0,
                                  generation, 0, droiddeck_ime_target_epoch(), 0, 0, 0, 1);
}
void droiddeck_host_text_preedit(const char *utf8, int len, int cursor_begin, int cursor_end) {
    host_post(HOST_TEXT_PREEDIT, utf8, len > 0 ? (size_t)len : 0, cursor_begin, cursor_end);
}
void droiddeck_host_text_preedit_from(const char *utf8, int len, int cursor_begin, int cursor_end,
                                      uint32_t generation) {
    host_post_from(HOST_TEXT_PREEDIT, utf8, len > 0 ? (size_t)len : 0, cursor_begin, cursor_end, generation, 0);
}
void droiddeck_host_text_delete(int before, int after) {
    host_post(HOST_TEXT_DELETE, NULL, 0, before, after);
}
void droiddeck_host_text_delete_from(int before, int after, uint32_t generation) {
    host_post_from(HOST_TEXT_DELETE, NULL, 0, before, after, generation, 0);
}
void droiddeck_host_zero_copy(int on, int live) {
    host_post(HOST_ZERO_COPY, NULL, 0, on, live);
}
void droiddeck_host_mirror_capture(int on) {
    host_post(HOST_MIRROR_CAPTURE, NULL, 0, on, 0);
}
void droiddeck_host_hdr_output(int on) {
    host_post(HOST_HDR_OUTPUT, NULL, 0, on, 0);
}
void droiddeck_host_key(int evdev, int state) {
    host_post(HOST_KEY, NULL, 0, evdev, state);
}

void droiddeck_host_key_from(int evdev, int state, uint32_t generation) {
    host_post_from(HOST_KEY, NULL, 0, evdev, state, generation, 0);
}

void droiddeck_host_key_from_epoch(int evdev, int state, uint32_t generation, uint32_t target_epoch,
                                   uint32_t key_token) {
    host_post_from_epoch(HOST_KEY, NULL, 0, evdev, state, generation, 0, target_epoch, key_token, 0);
}

void droiddeck_host_key_from_epoch_hardware(int evdev, int state, uint32_t generation,
                                            uint32_t target_epoch, uint32_t key_token, int hardware) {
    host_post_from_epoch(HOST_KEY, NULL, 0, evdev, state, generation, 0, target_epoch, key_token,
                         hardware ? 1 : 0);
}

void droiddeck_host_select_game_field(int copy) {
    host_post(HOST_SELECT_GAME_FIELD, NULL, 0, copy, 0);
}

/* Taps [key] without draining again, cancelling if the text recipient or live target moved on. */
static int tap_unheld_key_checked(uint32_t key, uint32_t generation, uint32_t target_epoch) {
    if (text_input_generation() != generation) return 0;
    if (droiddeck_ime_target_epoch() != target_epoch) return 0;
    if (droiddeck_key_is_down(key)) return 1;
    droiddeck_inject_key(key, 1);
    droiddeck_inject_key(key, 0);
    return 1;
}

/* Applies raw input for the held state, then taps unless the text recipient or target moved on. */
static int tap_unheld_key_from(uint32_t key, uint32_t generation, uint32_t target_epoch) {
    droiddeck_dispatch_pending_input();
    return tap_unheld_key_checked(key, generation, target_epoch);
}

static void select_game_field(int copy, uint32_t generation, uint32_t target_epoch,
                              uint32_t target_serial) {
    /* Apply pending raw input before taking temporary Ctrl: draining while Ctrl is held can
       swallow a physical Ctrl press that cleanup would then release. */
    droiddeck_dispatch_pending_input();
    if (text_input_generation() != generation) return;
    if (droiddeck_ime_target_epoch() != target_epoch) return;
    if (target_serial != current_target_serial()) return;
    int temporary_ctrl = !droiddeck_key_is_down(KEY_LEFTCTRL) && !droiddeck_key_is_down(KEY_RIGHTCTRL);
    if (temporary_ctrl) droiddeck_inject_key(KEY_LEFTCTRL, 1);
    if (tap_unheld_key_checked(KEY_A, generation, target_epoch) && copy)
        tap_unheld_key_checked(KEY_C, generation, target_epoch);
    if (temporary_ctrl) droiddeck_inject_key(KEY_LEFTCTRL, 0);
}

static void restore_deferred_to_front(void) {
    if (g_deferred_head) {
        g_deferred_tail->next = g_head;
        if (!g_head) g_tail = g_deferred_tail;
        g_head = g_deferred_head;
        g_deferred_head = g_deferred_tail = NULL;
        g_deferred_count = g_deferred_bytes = 0;
    }
}

/* Only suppress the queued submit for this commit, not a later commit or a held-key release. */
static void discard_queued_submit(uint32_t batch) {
    struct host_msg *prev = NULL;
    struct host_msg *m = g_head;
    int enter_held = g_ordered_key_down[KEY_ENTER];
    int key_pad_enter_held = g_ordered_key_down[KEY_KPENTER];
    while (m) {
        /* Preserve another action's message and keep looking for this batch's submit. */
        if (m->batch != batch) {
            prev = m;
            m = m->next;
            continue;
        }
        int soft_submit = 0;
        if (m->kind == HOST_TEXT_COMMIT) {
            if (m->a || m->len == 0) break;
            soft_submit = 1;
            size_t i = 0;
            for (; i < m->len; i++) {
                char c = m->text[i];
                if (c != '\r' && c != '\n' && c != '\t') soft_submit = 0;
                if (c != '\r' && c != '\n' && c != '\t' && c != '\b' && c != 0x7f) break;
            }
            if (i != m->len) break;
        }
        struct host_msg *next = m->next;
        int *held = m->a == KEY_ENTER ? &enter_held : m->a == KEY_KPENTER ? &key_pad_enter_held : NULL;
        int tagged_accepted = m->kind == HOST_KEY && m->key_token != 0 && m->a >= 0 &&
                              m->a < DROIDDECK_EVDEV_KEY_MAX &&
                              g_tagged_key_owner[m->a] == m->key_token;
        /* Unbatched ordered keys are independent actions unless the caller tags them. */
        if (soft_submit || (m->kind == HOST_KEY && m->batch != 0 && held && !tagged_accepted &&
                            (m->b != 0 || !*held))) {
            if (prev) prev->next = next; else g_head = next;
            if (g_tail == m) g_tail = prev;
            free(m->text);
            free(m);
        } else {
            if (m->kind == HOST_KEY && held) *held = 0;
            prev = m;
        }
        m = next;
    }
}

static int release_held_key(const struct host_msg *m) {
    int k = m->a;
    if (m->kind != HOST_KEY || m->b != 0 || k < 0 || k >= DROIDDECK_EVDEV_KEY_MAX) return 0;
    if (m->key_token != 0) {
        if (g_tagged_key_owner[k] != m->key_token) return 0;
        g_tagged_key_owner[k] = 0;
    } else {
        if (!g_ordered_key_down[k]) return 0;
        g_ordered_key_down[k] = 0;
    }
    droiddeck_inject_key((uint32_t)k, 0);
    return 1;
}

/* Text belongs to the guest recipient and keyboard focus current when it was posted. */
static int stale_recipient(const struct host_msg *m) {
    if (m->generation == text_input_generation()) return 0;
    droiddeck_log("text-input", "dropped queued text after the guest text recipient changed");
    return 1;
}

static void discard_deferred_input(void) {
    struct host_msg *m = g_deferred_head;
    while (m) {
        struct host_msg *next = m->next;
        release_held_key(m);
        free(m->text);
        free(m);
        m = next;
    }
    g_deferred_head = g_deferred_tail = NULL;
    g_deferred_count = g_deferred_bytes = 0;
}

static int host_control_evdev(unsigned char c) {
    switch (c) {
    case '\r':
    case '\n': return KEY_ENTER;
    case '\b': return KEY_BACKSPACE;
    case 0x7f: return KEY_DELETE;
    case '\t': return KEY_TAB;
    default: return -1;
    }
}

/* Native receiver selection has no Wayland text target, so deliver ordered raw controls. */
static int tap_raw_control(uint32_t code, uint32_t generation, uint32_t target_epoch) {
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) return 0;
    droiddeck_dispatch_pending_input();
    if (text_input_generation() != generation || droiddeck_ime_target_epoch() != target_epoch) return 0;
    if (droiddeck_key_is_down(code)) return 1;
    droiddeck_inject_key(code, 1);
    droiddeck_inject_key(code, 0);
    return 1;
}

static int on_wake(int fd, uint32_t mask, void *data) {
    char buf[64];
    while (read(fd, buf, sizeof(buf)) > 0) {}
    for (;;) {
        int deferred = 0, submit = 0;
        uint32_t submit_generation = 0, submit_target_epoch = 0, submit_target_serial = 0;
        pthread_mutex_lock(&g_mu);
        if (g_pending_token != 0 && g_completed_token == g_pending_token) {
            int result = g_completed_result;
            g_completed_token = 0;
            restore_deferred_to_front();
            if (result == DROIDDECK_TEXT_PARTIAL)
                droiddeck_log("text-input", "fallback may have applied part of the text");
            if (result != DROIDDECK_TEXT_DELIVERED)
                discard_queued_submit(g_pending_batch);
            if (result == DROIDDECK_TEXT_UNRESOLVED) {
                g_fallback_failed = 1;
            } else {
                if (result == DROIDDECK_TEXT_DELIVERED) {
                    submit = g_pending_submit;
                    submit_generation = g_pending_submit_generation;
                    submit_target_epoch = g_pending_submit_target_epoch;
                    submit_target_serial = g_pending_submit_target_serial;
                }
                g_pending_submit = 0;
                g_pending_submit_generation = 0;
                g_pending_submit_target_epoch = 0;
                g_pending_submit_target_serial = 0;
                g_pending_batch = 0;
                g_pending_token = 0;
                g_fallback_failed = 0;
                g_deferred_overflow = 0;
            }
        }
        struct host_msg *m = g_head;
        if (m) { g_head = m->next; if (!g_head) g_tail = NULL; m->next = NULL; }
        pthread_mutex_unlock(&g_mu);
        if (submit) {
            if (submit_target_serial == current_target_serial() &&
                submit_target_epoch == droiddeck_ime_target_epoch())
                (void)tap_unheld_key_from(KEY_ENTER, submit_generation, submit_target_epoch);
            else
                droiddeck_log("text-input", "dropped fallback submit after the raw key target changed");
        }
        if (!m) break;
        if (g_pending_token != 0 &&
            (m->kind == HOST_TEXT_COMMIT || m->kind == HOST_TEXT_PREEDIT ||
             m->kind == HOST_TEXT_DELETE || m->kind == HOST_KEY ||
             m->kind == HOST_SELECT_GAME_FIELD)) {
            int released_during_recovery = g_fallback_failed && release_held_key(m);
            if (released_during_recovery || g_deferred_overflow ||
                g_deferred_count == DROIDDECK_TEXT_DEFERRED_LIMIT ||
                m->len > DROIDDECK_TEXT_DEFERRED_BYTES - g_deferred_bytes) {
                if (!released_during_recovery) {
                    /* An incomplete queue could replay a submit or lose a paired release. */
                    if (!g_deferred_overflow)
                        droiddeck_log("text-input", "deferred input exceeded the recovery queue limit");
                    discard_deferred_input();
                    release_held_key(m);
                    g_deferred_overflow = 1;
                }
                free(m->text);
                free(m);
                continue;
            }
            if (m->kind == HOST_TEXT_COMMIT || m->kind == HOST_TEXT_PREEDIT || m->kind == HOST_TEXT_DELETE)
                m->deferred = 1;
            if (g_deferred_tail) g_deferred_tail->next = m; else g_deferred_head = m;
            g_deferred_tail = m;
            g_deferred_count++;
            g_deferred_bytes += m->len;
            deferred = 1;
        }
        if (deferred) continue;
        switch (m->kind) {
        case HOST_CLIPBOARD:
            clipboard_host_text(m->text, m->len);
            m->text = NULL;
            break;
        case HOST_TEXT_COMMIT: {
            if (stale_recipient(m)) {
                if (m->hardware && m->batch != 0) {
                    pthread_mutex_lock(&g_mu);
                    discard_queued_submit(m->batch);
                    pthread_mutex_unlock(&g_mu);
                }
                break;
            }
            if (!m->hardware && m->epoch_bound &&
                m->target_epoch != droiddeck_ime_target_epoch()) {
                droiddeck_log("text-input", "dropped checked text after the key target changed");
                break;
            }
            if (m->a) {
                if (m->generation != text_input_generation() ||
                    m->target_epoch != droiddeck_ime_target_epoch() ||
                    m->target_serial != current_target_serial()) {
                    droiddeck_log("text-input", "dropped combined commit after the target changed");
                    break;
                }
                droiddeck_dispatch_pending_input();
                if (m->generation != text_input_generation() ||
                    m->target_epoch != droiddeck_ime_target_epoch() ||
                    m->target_serial != current_target_serial()) {
                    droiddeck_log("text-input", "dropped combined commit after draining input");
                    break;
                }
            }
            uint32_t generation = text_input_generation();
            if (!text_input_host_commit(m->text ? m->text : "", m->len,
                                        m->generation, m->target_epoch, m->hardware)) {
                if (m->hardware) {
                    droiddeck_log("text-input", "dropped physical commit without a live Wayland receiver");
                    if (m->batch != 0) {
                        pthread_mutex_lock(&g_mu);
                        discard_queued_submit(m->batch);
                        pthread_mutex_unlock(&g_mu);
                    }
                    break;
                }
                if (m->control_fallback) {
                    if (m->target_epoch != droiddeck_ime_target_epoch() ||
                        m->target_serial != current_target_serial()) {
                        droiddeck_log("text-input", "dropped raw control fallback after the key target changed");
                        break;
                    }
                    for (size_t i = 0; i < m->len; i++) {
                        int code = host_control_evdev((unsigned char)m->text[i]);
                        if (code < 0 ||
                            !tap_raw_control((uint32_t)code, m->generation, m->target_epoch)) {
                            droiddeck_log("text-input", "stopped raw control fallback after the target changed");
                            break;
                        }
                    }
                    break;
                }
                int token = 0;
                if (g_next_token == INT_MAX) g_next_token = 1;
                else g_next_token++;
                token = g_next_token;
                g_pending_token = 0;
                if (droiddeck_on_text_input_fallback(m->text ? m->text : "", (int)m->len, token, m->generation, m->hardware)) {
                    g_pending_token = token;
                    g_pending_submit = m->a;
                    g_pending_submit_generation = generation;
                    g_pending_submit_target_epoch = m->target_epoch;
                    g_pending_submit_target_serial = m->target_serial;
                    g_pending_batch = m->batch;
                } else {
                    droiddeck_log("text-input", "fallback had no accepting Android listener");
                    if (m->batch != 0) {
                        pthread_mutex_lock(&g_mu);
                        discard_queued_submit(m->batch);
                        pthread_mutex_unlock(&g_mu);
                    }
                }
            } else if (m->a && !tap_unheld_key_from(KEY_ENTER, generation, m->target_epoch)) {
                droiddeck_log("text-input", "committed text but dropped Enter after the key target changed");
            }
            break;
        }
        case HOST_TEXT_PREEDIT:
            if (stale_recipient(m)) break;
            text_input_host_preedit(m->text ? m->text : "", m->len, m->a, m->b);
            break;
        case HOST_TEXT_DELETE:
            if (stale_recipient(m)) break;
            if (m->target_epoch != droiddeck_ime_target_epoch() ||
                m->target_serial != current_target_serial()) {
                droiddeck_log("text-input", "dropped queued deletion after the guest text target changed");
                break;
            }
            text_input_host_delete(m->a, m->b, m->generation, m->target_epoch);
            break;
        case HOST_ZERO_COPY:
            ahb_swapchain_set_mode(m->a, m->b);
            break;
        case HOST_MIRROR_CAPTURE:
            droiddeck_set_mirror_capture(m->a);
            break;
        case HOST_HDR_OUTPUT:
            droiddeck_color_set_output(m->a);
            break;
        case HOST_SELECT_GAME_FIELD:
            if (m->generation != text_input_generation() ||
                m->target_epoch != droiddeck_ime_target_epoch() ||
                m->target_serial != current_target_serial()) {
                droiddeck_log("text-input", "dropped queued selection after the guest text recipient changed");
                break;
            }
            select_game_field(m->a, m->generation, m->target_epoch, m->target_serial);
            break;
        case HOST_KEY: {
            int k = m->a;
            int valid = k >= 0 && k < DROIDDECK_EVDEV_KEY_MAX;
            uint32_t token = m->key_token;
            if (m->generation != text_input_generation() ||
                m->target_epoch != droiddeck_ime_target_epoch() ||
                m->target_serial != current_target_serial()) {
                if (valid && m->b == 0) {
                    if (token != 0 && g_tagged_key_owner[k] == token) {
                        g_tagged_key_owner[k] = 0;
                        droiddeck_inject_key((uint32_t)k, 0);
                    } else if (token == 0 && g_ordered_key_down[k]) {
                        g_ordered_key_down[k] = 0;
                        droiddeck_inject_key((uint32_t)k, 0);
                    }
                }
                droiddeck_log("text-input", "dropped queued key after the guest text recipient changed");
                break;
            }
            if (m->b == 1 && token != 0 && m->hardware && !text_input_target_is_live()) {
                droiddeck_log("text-input", "dropped tagged control press after the live key target changed");
                break;
            }
            if (m->b == 1) {
                /* An ordered press owns its release only if it actually engaged the key. */
                if (valid && !g_ordered_key_down[k] && !g_tagged_key_owner[k] &&
                    !droiddeck_key_is_down((uint32_t)k)) {
                    if (token != 0) g_tagged_key_owner[k] = token;
                    else g_ordered_key_down[k] = 1;
                    droiddeck_inject_key((uint32_t)k, 1);
                }
            } else if (m->b == 0) {
                if (valid) {
                    if (token != 0) {
                        if (g_tagged_key_owner[k] == token) {
                            g_tagged_key_owner[k] = 0;
                            droiddeck_inject_key((uint32_t)k, 0);
                        }
                    } else if (g_ordered_key_down[k]) {
                        g_ordered_key_down[k] = 0;
                        droiddeck_inject_key((uint32_t)k, 0);
                    }
                }
            } else {
                droiddeck_inject_key((uint32_t)m->a, m->b);
            }
            break;
        }
        }
        free(m->text);
        free(m);
    }
    wl_display_flush_clients(droiddeck_get_display());
    return 0;
}

void droiddeck_ext_init(struct wl_display *display) {
    struct wl_event_loop *loop = wl_display_get_event_loop(display);
    if (pipe2(g_wake, O_CLOEXEC | O_NONBLOCK) == 0) {
        wl_event_loop_add_fd(loop, g_wake[0], WL_EVENT_READABLE, on_wake, NULL);
        pthread_mutex_lock(&g_mu);
        int queued = g_head != NULL;
        pthread_mutex_unlock(&g_mu);
        if (queued) { char c = 1; ssize_t n = write(g_wake[1], &c, 1); (void)n; }
    } else
        __android_log_print(ANDROID_LOG_ERROR, "DroidDeckWayland", "host queue pipe failed");
    clipboard_init(display);
    text_input_init(display);
    toplevel_icon_init(display);
    single_pixel_init(display);
}
