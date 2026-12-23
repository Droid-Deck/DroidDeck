"""Compiled FIFO regression for the native host queue in droiddeck_ext.c."""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

CC = shutil.which("cc")
ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "app/src/main/cpp/waylandcomp/src/droiddeck_ext.c"
HEADER = SOURCE.with_name("droiddeck_ext.h")

WAYLAND_H = """
#ifndef STUB_WAYLAND_SERVER_H
#define STUB_WAYLAND_SERVER_H
#include <stdint.h>
struct wl_display;
struct wl_event_loop;
struct wl_resource;
struct wl_client;
struct wl_event_source;
#define WL_EVENT_READABLE 1u
struct wl_event_loop *wl_display_get_event_loop(struct wl_display *);
void wl_display_flush_clients(struct wl_display *);
struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *, int, uint32_t,
    int (*)(int, uint32_t, void *), void *);
#endif
"""

ANDROID_H = """
#ifndef STUB_ANDROID_LOG_H
#define STUB_ANDROID_LOG_H
#define ANDROID_LOG_ERROR 6
int __android_log_print(int, const char *, const char *, ...);
#endif
"""

AHB_H = """
#ifndef STUB_AHB_SWAPCHAIN_H
#define STUB_AHB_SWAPCHAIN_H
void ahb_swapchain_set_mode(int, int);
#endif
"""

COLOR_H = """
#ifndef STUB_DROIDDECK_COLOR_H
#define STUB_DROIDDECK_COLOR_H
void droiddeck_color_set_output(int);
#endif
"""

PROGRAM = """
#define _GNU_SOURCE 1
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "android/log.h"
#include "droiddeck_ext.h"
#include "ahb_swapchain.h"
#include "droiddeck_color.h"
#include "droiddeck_ext.c"

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "check failed at line %d", __LINE__); return 1; } } while (0)

struct ev { int kind; uint32_t a; int b; char text[64]; };
static struct ev g_ev[32];
static int g_n;
static int g_native_key_down[KEY_CNT];
static uint32_t g_pending_raw_release;
static int g_display_stub;
static int g_loop_stub;
static int g_fallback_accept;
static int g_fallback_token;
static int g_reject_controls;
static uint32_t g_text_generation;
static uint32_t g_target_epoch;
static uint32_t g_target_serial;
static int g_target_live = 1;
static int g_dispatch_bumps_generation;
static int g_dispatch_count;
static int g_hdr_count;
static int g_delete_count;
static int g_mirror_count, g_mirror_capture;

int text_input_host_commit(const char *u, size_t n, uint32_t generation, uint32_t target_epoch, int hardware)
{
    (void)generation; (void)target_epoch; (void)hardware;
    struct ev *e;
    if (n == 3 && memcmp(u, "x11", 3) == 0)
        return 0;
    if (g_reject_controls && n == 1 && u[0] == '\\n')
        return 0;
    if (g_n >= 32 || n >= sizeof(g_ev[0].text))
        return 0;
    e = &g_ev[g_n++];
    e->kind = 1;
    e->a = (uint32_t)n;
    memcpy(e->text, u, n);
    e->text[n] = 0;
    return 1;
}

void text_input_host_preedit(const char *u, size_t n, int a, int b)
{
    (void)u; (void)n; (void)a; (void)b;
}

void text_input_host_delete(int a, int b, uint32_t generation, uint32_t target_epoch) { (void)a; (void)b; (void)generation; (void)target_epoch; g_delete_count++; }
void clipboard_host_text(char *u, size_t n) { (void)n; free(u); }
int droiddeck_on_text_input_fallback(const char *u, int n, int token, uint32_t generation, int hardware)
{
    (void)generation; (void)hardware;
    if (!g_fallback_accept) return 0;
    if (n == 3 && memcmp(u, "x11", 3) == 0) {
        g_fallback_token = token;
        return 1;
    }
    g_fallback_token = token;
    return 1;
}

int droiddeck_key_is_down(uint32_t k)
{
    return k < KEY_CNT && g_native_key_down[k];
}

uint32_t text_input_generation(void)
{
    return g_text_generation;
}

uint32_t droiddeck_ime_target_epoch(void)
{
    return g_target_epoch;
}

uint32_t droiddeck_ime_target_serial(void)
{
    return g_target_serial;
}

int text_input_target_is_live(void)
{
    return g_target_live;
}

void droiddeck_inject_key(uint32_t k, int s)
{
    if (k < KEY_CNT)
        g_native_key_down[k] = s;
    if (g_n < 32) {
        g_ev[g_n].kind = 2;
        g_ev[g_n].a = k;
        g_ev[g_n].b = s;
        g_ev[g_n].text[0] = 0;
        g_n++;
    }
}

void droiddeck_dispatch_pending_input(void)
{
    g_dispatch_count++;
    if (g_dispatch_bumps_generation) g_text_generation++;
    if (!g_pending_raw_release) return;
    droiddeck_inject_key(g_pending_raw_release, 0);
    g_pending_raw_release = 0;
}

void clipboard_init(struct wl_display *d) { (void)d; }
void text_input_init(struct wl_display *d) { (void)d; }
void toplevel_icon_init(struct wl_display *d) { (void)d; }
void single_pixel_init(struct wl_display *d) { (void)d; }
void ahb_swapchain_set_mode(int a, int b) { (void)a; (void)b; }
void droiddeck_color_set_output(int a) { (void)a; g_hdr_count++; }
void droiddeck_set_mirror_capture(int on) { g_mirror_capture = on; g_mirror_count++; }

struct wl_display *droiddeck_get_display(void) { return (struct wl_display *)&g_display_stub; }
void wl_display_flush_clients(struct wl_display *d) { (void)d; }

struct wl_event_loop *wl_display_get_event_loop(struct wl_display *d)
{
    (void)d;
    return (struct wl_event_loop *)&g_loop_stub;
}

struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *l, int fd,
    uint32_t m, int (*f)(int, uint32_t, void *), void *d)
{
    (void)l; (void)fd; (void)m; (void)f; (void)d;
    return NULL;
}

void droiddeck_log(const char *t, const char *f, ...) { (void)t; (void)f; }

int __android_log_print(int p, const char *t, const char *f, ...)
{
    (void)p; (void)t; (void)f;
    return 0;
}

int main(void)
{
    int saved;
    CHECK(pipe2(g_wake, O_CLOEXEC | O_NONBLOCK) == 0);
    droiddeck_host_text_commit("中文", (int)strlen("中文"));
    droiddeck_host_key(28, 1);
    droiddeck_host_key(28, 0);
    droiddeck_host_text_commit("日本語", (int)strlen("日本語"));
    droiddeck_host_key(14, 1);
    droiddeck_host_key(14, 0);
    droiddeck_host_key(111, 1);
    droiddeck_host_key(111, 0);
    droiddeck_host_key(15, 1);
    droiddeck_host_key(15, 0);
    CHECK(g_n == 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 10);
    CHECK(g_ev[0].kind == 1 && strcmp(g_ev[0].text, "中文") == 0);
    CHECK(g_ev[1].kind == 2 && g_ev[1].a == 28u && g_ev[1].b == 1);
    CHECK(g_ev[2].kind == 2 && g_ev[2].a == 28u && g_ev[2].b == 0);
    CHECK(g_ev[3].kind == 1 && strcmp(g_ev[3].text, "日本語") == 0);
    CHECK(g_ev[4].kind == 2 && g_ev[4].a == 14u && g_ev[4].b == 1);
    CHECK(g_ev[5].kind == 2 && g_ev[5].a == 14u && g_ev[5].b == 0);
    CHECK(g_ev[6].kind == 2 && g_ev[6].a == 111u && g_ev[6].b == 1);
    CHECK(g_ev[7].kind == 2 && g_ev[7].a == 111u && g_ev[7].b == 0);
    CHECK(g_ev[8].kind == 2 && g_ev[8].a == 15u && g_ev[8].b == 1);
    CHECK(g_ev[9].kind == 2 && g_ev[9].a == 15u && g_ev[9].b == 0);
    saved = g_n;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved);
    droiddeck_host_text_commit("尾", (int)strlen("尾"));
    droiddeck_host_key(16, 1);
    droiddeck_host_key(16, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 3);
    CHECK(g_ev[saved].kind == 1 && strcmp(g_ev[saved].text, "尾") == 0);
    CHECK(g_ev[saved + 1].kind == 2 && g_ev[saved + 1].a == 16u && g_ev[saved + 1].b == 1);
    CHECK(g_ev[saved + 2].kind == 2 && g_ev[saved + 2].a == 16u && g_ev[saved + 2].b == 0);
    CHECK(g_head == NULL && g_tail == NULL);
    saved = g_n;
    g_fallback_accept = 1;
    droiddeck_host_text_commit("x11", 3);
    droiddeck_host_key(29, 1);
    droiddeck_host_key(28, 1);
    droiddeck_host_key(28, 0);
    droiddeck_host_key(29, 0);
    droiddeck_host_text_commit("later", 5);
    droiddeck_host_hdr_output(1);
    droiddeck_host_mirror_capture(1);
    CHECK(g_mirror_count == 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_mirror_count == 1 && g_mirror_capture == 1);
    CHECK(g_n == saved);
    CHECK(g_hdr_count == 1);
    CHECK(g_fallback_token > 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token + 1, DROIDDECK_TEXT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved);
    droiddeck_host_key(30, 1);
    droiddeck_host_key(30, 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 7);
    CHECK(g_ev[saved].kind == 2 && g_ev[saved].a == 29u && g_ev[saved].b == 1);
    CHECK(g_ev[saved + 1].kind == 2 && g_ev[saved + 1].a == 28u && g_ev[saved + 1].b == 1);
    CHECK(g_ev[saved + 2].kind == 2 && g_ev[saved + 2].a == 28u && g_ev[saved + 2].b == 0);
    CHECK(g_ev[saved + 3].kind == 2 && g_ev[saved + 3].a == 29u && g_ev[saved + 3].b == 0);
    CHECK(g_ev[saved + 4].kind == 1 && strcmp(g_ev[saved + 4].text, "later") == 0);
    CHECK(g_ev[saved + 5].kind == 2 && g_ev[saved + 5].a == 30u && g_ev[saved + 5].b == 1);
    CHECK(g_ev[saved + 6].kind == 2 && g_ev[saved + 6].a == 30u && g_ev[saved + 6].b == 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 7);
    g_fallback_accept = 0;
    droiddeck_host_text_commit("x11", 3);
    droiddeck_host_key(31, 1);
    droiddeck_host_key(31, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 9);
    CHECK(g_ev[saved + 7].kind == 2 && g_ev[saved + 7].a == 31u && g_ev[saved + 7].b == 1);
    CHECK(g_ev[saved + 8].kind == 2 && g_ev[saved + 8].a == 31u && g_ev[saved + 8].b == 0);
    CHECK(g_head == NULL && g_tail == NULL);
    g_n = saved = 0;
    g_fallback_accept = 1;
    droiddeck_host_key(29, 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 1);
    CHECK(g_ev[saved].kind == 2 && g_ev[saved].a == 29u && g_ev[saved].b == 1);
    droiddeck_host_text_commit("x11", 3);
    droiddeck_host_select_game_field(0);
    droiddeck_host_text_commit("discard", 7);
    droiddeck_host_key(29, 0);
    droiddeck_host_key(32, 1);
    droiddeck_host_key(32, 0);
    droiddeck_host_hdr_output(0);
    droiddeck_host_mirror_capture(0);
    CHECK(g_mirror_count == 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_mirror_count == 2 && g_mirror_capture == 0);
    CHECK(g_n == saved + 1);
    CHECK(g_hdr_count == 2);
    CHECK(g_fallback_token > 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_UNRESOLVED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 2);
    CHECK(g_ev[saved + 1].kind == 2 && g_ev[saved + 1].a == 29u && g_ev[saved + 1].b == 0);
    droiddeck_host_text_commit("held", 4);
    droiddeck_host_key(33, 1);
    droiddeck_host_key(33, 0);
    droiddeck_host_key(34, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 2);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_NOT_DELIVERED);
    droiddeck_host_text_commit("resume", 6);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == saved + 13);
    CHECK(g_ev[saved + 2].a == KEY_LEFTCTRL && g_ev[saved + 2].b == 1);
    CHECK(g_ev[saved + 3].a == KEY_A && g_ev[saved + 3].b == 1);
    CHECK(g_ev[saved + 5].a == KEY_LEFTCTRL && g_ev[saved + 5].b == 0);
    CHECK(g_ev[saved + 6].kind == 1 && strcmp(g_ev[saved + 6].text, "discard") == 0);
    CHECK(g_ev[saved + 7].a == 32u && g_ev[saved + 7].b == 1);
    CHECK(g_ev[saved + 9].kind == 1 && strcmp(g_ev[saved + 9].text, "held") == 0);
    CHECK(g_ev[saved + 12].kind == 1 && strcmp(g_ev[saved + 12].text, "resume") == 0);
    CHECK(g_head == NULL && g_tail == NULL);
    for (int pending = 0; pending <= 1; ++pending) {
        g_n = 0;
        droiddeck_inject_key(KEY_LEFTCTRL, 1);
        if (pending)
            droiddeck_host_text_commit("x11", 3);
        droiddeck_host_select_game_field(0);
        droiddeck_host_text_commit("body", 4);
        if (pending) {
            CHECK(on_wake(g_wake[0], 0, NULL) == 0);
            CHECK(g_n == 1);
        }
        droiddeck_inject_key(KEY_LEFTCTRL, 0);
        if (pending)
            droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_DELIVERED);
        CHECK(on_wake(g_wake[0], 0, NULL) == 0);
        CHECK(g_n == 7);
        CHECK(g_ev[2].kind == 2 && g_ev[2].a == KEY_LEFTCTRL && g_ev[2].b == 1);
        CHECK(g_ev[3].kind == 2 && g_ev[3].a == KEY_A && g_ev[3].b == 1);
        CHECK(g_ev[4].kind == 2 && g_ev[4].a == KEY_A && g_ev[4].b == 0);
        CHECK(g_ev[5].kind == 2 && g_ev[5].a == KEY_LEFTCTRL && g_ev[5].b == 0);
        CHECK(g_ev[6].kind == 1 && strcmp(g_ev[6].text, "body") == 0);
        CHECK(!droiddeck_key_is_down(KEY_LEFTCTRL));
        CHECK(g_head == NULL && g_tail == NULL);
    }

    g_n = 0;
    droiddeck_inject_key(KEY_RIGHTCTRL, 1);
    droiddeck_host_select_game_field(1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 5);
    CHECK(g_ev[1].kind == 2 && g_ev[1].a == KEY_A && g_ev[1].b == 1);
    CHECK(g_ev[2].kind == 2 && g_ev[2].a == KEY_A && g_ev[2].b == 0);
    CHECK(g_ev[3].kind == 2 && g_ev[3].a == KEY_C && g_ev[3].b == 1);
    CHECK(g_ev[4].kind == 2 && g_ev[4].a == KEY_C && g_ev[4].b == 0);
    CHECK(droiddeck_key_is_down(KEY_RIGHTCTRL));
    droiddeck_inject_key(KEY_RIGHTCTRL, 0);
    CHECK(g_head == NULL && g_tail == NULL);

    for (int copy = 0; copy <= 1; ++copy) {
        uint32_t key = copy ? KEY_C : KEY_A;
        g_n = 0;
        droiddeck_inject_key(key, 1);
        g_pending_raw_release = key;
        droiddeck_host_select_game_field(copy);
        droiddeck_host_text_commit("body", 4);
        CHECK(on_wake(g_wake[0], 0, NULL) == 0);
        CHECK(g_pending_raw_release == 0);
        CHECK(g_n == (copy ? 9 : 7));
        CHECK(g_ev[1].kind == 2 && g_ev[1].a == key && g_ev[1].b == 0);
        CHECK(g_ev[2].kind == 2 && g_ev[2].a == KEY_LEFTCTRL && g_ev[2].b == 1);
        CHECK(g_ev[3].kind == 2 && g_ev[3].a == KEY_A && g_ev[3].b == 1);
        if (copy) CHECK(g_ev[5].kind == 2 && g_ev[5].a == KEY_C && g_ev[5].b == 1);
        CHECK(g_ev[g_n - 1].kind == 1 && strcmp(g_ev[g_n - 1].text, "body") == 0);
        CHECK(!droiddeck_key_is_down(key));
    }

    droiddeck_inject_key(KEY_LEFTCTRL, 0);
    droiddeck_inject_key(KEY_RIGHTCTRL, 0);
    g_n = 0;
    g_dispatch_count = 0;
    droiddeck_host_select_game_field(0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_dispatch_count == 1);
    CHECK(g_n == 4);

    for (int held = 0; held <= 1; ++held) {
        g_n = 0;
        if (held) {
            droiddeck_host_key(KEY_ENTER, 1);
            CHECK(on_wake(g_wake[0], 0, NULL) == 0);
            CHECK(droiddeck_key_is_down(KEY_ENTER));
            g_n = 0;
        }
        droiddeck_host_text_commit("x11", 3);
        droiddeck_host_key(KEY_LEFTCTRL, 1);
        if (!held) droiddeck_host_key(KEY_ENTER, 1);
        droiddeck_host_key(KEY_ENTER, 0);
        droiddeck_host_key(KEY_KPENTER, 1);
        droiddeck_host_key(KEY_KPENTER, 0);
        droiddeck_host_text_commit("\\r", 1);
        droiddeck_host_key(KEY_LEFTCTRL, 0);
        CHECK(on_wake(g_wake[0], 0, NULL) == 0);
        CHECK(g_n == 0);
        droiddeck_host_text_commit("later", 5);
        droiddeck_host_key(KEY_ENTER, 1);
        droiddeck_host_key(KEY_ENTER, 0);
        droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_NOT_DELIVERED);
        CHECK(on_wake(g_wake[0], 0, NULL) == 0);
        CHECK(g_n == (held ? 8 : 9));
        CHECK(g_ev[0].a == KEY_LEFTCTRL && g_ev[0].b == 1);
        if (held) {
            CHECK(g_ev[1].a == KEY_ENTER && g_ev[1].b == 0);
            CHECK(g_ev[2].a == KEY_KPENTER && g_ev[2].b == 1);
            CHECK(g_ev[3].a == KEY_KPENTER && g_ev[3].b == 0);
        } else {
            CHECK(g_ev[1].a == KEY_ENTER && g_ev[1].b == 1);
            CHECK(g_ev[2].a == KEY_ENTER && g_ev[2].b == 0);
            CHECK(g_ev[3].a == KEY_KPENTER && g_ev[3].b == 1);
            CHECK(g_ev[4].a == KEY_KPENTER && g_ev[4].b == 0);
        }
        CHECK(g_ev[g_n - 4].a == KEY_LEFTCTRL && g_ev[g_n - 4].b == 0);
        CHECK(g_ev[g_n - 3].kind == 1 && strcmp(g_ev[g_n - 3].text, "later") == 0);
        for (int i = 0; i < g_n - 3; i++)
            CHECK(!(g_ev[i].kind == 1 && strcmp(g_ev[i].text, "\\r") == 0));
        CHECK(g_ev[g_n - 2].a == KEY_ENTER && g_ev[g_n - 2].b == 1);
        CHECK(g_ev[g_n - 1].a == KEY_ENTER && g_ev[g_n - 1].b == 0);
        CHECK(!droiddeck_key_is_down(KEY_ENTER) && !droiddeck_key_is_down(KEY_LEFTCTRL));
    }

    g_n = 0;
    droiddeck_host_text_commit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_key(KEY_ENTER, 1);
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 2 && g_ev[0].a == KEY_ENTER && g_ev[0].b == 1 && g_ev[1].b == 0);

    g_n = 0;
    droiddeck_host_text_commit_and_submit("wayland", 7);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 3 && g_ev[0].kind == 1 && strcmp(g_ev[0].text, "wayland") == 0);
    CHECK(g_ev[1].a == KEY_ENTER && g_ev[1].b == 1);
    CHECK(g_ev[2].a == KEY_ENTER && g_ev[2].b == 0);

    for (int result = DROIDDECK_TEXT_NOT_DELIVERED; result <= DROIDDECK_TEXT_DELIVERED; ++result) {
        g_n = 0;
        droiddeck_host_text_commit_and_submit("x11", 3);
        CHECK(on_wake(g_wake[0], 0, NULL) == 0);
        CHECK(g_n == 0);
        droiddeck_host_text_commit("later", 5);
        droiddeck_host_text_input_fallback_complete(g_fallback_token, result);
        CHECK(on_wake(g_wake[0], 0, NULL) == 0);
        CHECK(g_n == (result == DROIDDECK_TEXT_DELIVERED ? 3 : 1));
        if (result == DROIDDECK_TEXT_DELIVERED) {
            CHECK(g_ev[0].a == KEY_ENTER && g_ev[0].b == 1);
            CHECK(g_ev[1].a == KEY_ENTER && g_ev[1].b == 0);
        }
        CHECK(g_ev[g_n - 1].kind == 1 && strcmp(g_ev[g_n - 1].text, "later") == 0);
    }

    g_n = 0;
    g_fallback_accept = 0;
    droiddeck_host_text_commit_and_submit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);
    droiddeck_host_text_commit("next", 4);
    droiddeck_host_key(KEY_ENTER, 1);
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 3 && g_ev[0].kind == 1 && strcmp(g_ev[0].text, "next") == 0);
    CHECK(g_ev[1].a == KEY_ENTER && g_ev[1].b == 1);
    CHECK(g_ev[2].a == KEY_ENTER && g_ev[2].b == 0);

    g_n = 0;
    g_fallback_accept = 1;
    droiddeck_host_key(KEY_LEFTCTRL, 1);
    droiddeck_host_text_commit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_UNRESOLVED);
    droiddeck_host_key(KEY_LEFTCTRL, 0);
    droiddeck_host_key(KEY_ENTER, 1);
    for (int i = 0; i <= DROIDDECK_TEXT_DEFERRED_LIMIT; i++)
        droiddeck_host_text_commit("queued", 6);
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 2 && !droiddeck_key_is_down(KEY_LEFTCTRL));
    CHECK(g_deferred_overflow && !g_deferred_head && !g_deferred_count && !g_deferred_bytes);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_key(KEY_ENTER, 1);
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 4 && !droiddeck_key_is_down(KEY_ENTER));

    g_n = 0;
    droiddeck_host_text_commit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_UNRESOLVED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_text_commit("\\r", 1);
    droiddeck_host_text_commit("next", 4);
    droiddeck_host_key(KEY_ENTER, 1);
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0 && g_n == 0);
    droiddeck_host_text_input_fallback_complete(g_fallback_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0 && g_n == 3);
    CHECK(g_ev[0].kind == 1 && strcmp(g_ev[0].text, "next") == 0);
    CHECK(g_ev[1].a == KEY_ENTER && g_ev[1].b == 1);
    CHECK(g_ev[2].a == KEY_ENTER && g_ev[2].b == 0);

    g_n = 0;
    g_dispatch_bumps_generation = 1;
    droiddeck_host_text_commit_and_submit("wayland", 7);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);
    CHECK(g_head == NULL && g_tail == NULL);
    g_dispatch_bumps_generation = 0;

    g_n = 0;
    g_fallback_accept = 1;
    g_text_generation = 1;
    droiddeck_host_text_commit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    int stale_token = g_fallback_token;
    droiddeck_host_text_commit("stale", 5);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    g_text_generation = 2;
    droiddeck_host_text_input_fallback_complete(stale_token, DROIDDECK_TEXT_UNRESOLVED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_text_input_fallback_complete(stale_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);
    CHECK(g_head == NULL && g_tail == NULL);

    /* A text posted for one recipient keeps that recipient even if focus moves before first deferral. */
    g_n = 0;
    g_fallback_accept = 1;
    g_text_generation = 10;
    droiddeck_host_text_commit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    int queued_token = g_fallback_token;
    droiddeck_host_text_commit("late", 4);
    g_text_generation = 11;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);
    droiddeck_host_text_input_fallback_complete(queued_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);
    CHECK(g_head == NULL && g_tail == NULL);

    /* A non-deferred commit also drops when the recipient moves before it is delivered. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 12;
    droiddeck_host_text_commit("drift", 5);
    g_text_generation = 13;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* An ordered key posted for one recipient is dropped after that recipient changes. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 20;
    droiddeck_host_key(KEY_ENTER, 1);
    g_text_generation = 21;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A release for a key whose press was delivered is still sent so no key sticks down. */
    g_n = 0;
    g_text_generation = 22;
    droiddeck_host_key(KEY_ENTER, 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && droiddeck_key_is_down(KEY_ENTER));
    droiddeck_host_key(KEY_ENTER, 0);
    g_text_generation = 23;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 2 && !droiddeck_key_is_down(KEY_ENTER));

    /* Submit cleanup only removes submits queued by the same input action batch. */
    g_n = 0;
    g_fallback_accept = 1;
    g_text_generation = 40;
    droiddeck_host_text_commit_from("x11", 3, 40, 7);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    int failed_token = g_fallback_token;
    droiddeck_host_text_commit_from("\\r", 1, 40, 8);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0 && g_n == 0);
    droiddeck_host_text_input_fallback_complete(failed_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && g_ev[0].kind == 1 && strcmp(g_ev[0].text, "\\r") == 0);

    g_n = 0;
    droiddeck_host_text_commit_from("x11", 3, 40, 9);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    failed_token = g_fallback_token;
    droiddeck_host_text_commit_from("\\r", 1, 40, 9);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0 && g_n == 0);
    droiddeck_host_text_input_fallback_complete(failed_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0 && g_n == 0);

    /* A queued select/copy command is dropped after its recipient changes. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 30;
    droiddeck_host_select_game_field(1);
    g_text_generation = 31;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A deferred ordered key is dropped when mapping changes the live target without a generation change. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 50;
    g_target_epoch = 5;
    droiddeck_host_key(KEY_ENTER, 1);
    g_target_epoch = 6;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A queued select/copy command is also dropped when only the live target changes. */
    g_n = 0;
    g_text_generation = 51;
    g_target_epoch = 7;
    droiddeck_host_select_game_field(0);
    g_target_epoch = 8;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A direct commit-and-submit skips Enter when mapping changes the live target. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 60;
    g_target_epoch = 10;
    droiddeck_host_text_commit_and_submit("wayland", 7);
    g_target_epoch = 11;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A fallback commit-and-submit skips Enter when the live target changed while pending. */
    g_n = 0;
    g_fallback_accept = 1;
    g_text_generation = 62;
    g_target_epoch = 20;
    droiddeck_host_text_commit_and_submit("x11", 3);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    int submit_token = g_fallback_token;
    g_target_epoch = 21;
    droiddeck_host_text_input_fallback_complete(submit_token, DROIDDECK_TEXT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* An ordered release does not end a physical hold that blocked its press. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 61;
    g_target_epoch = 12;
    droiddeck_inject_key(KEY_ENTER, 1);
    CHECK(g_n == 1 && droiddeck_key_is_down(KEY_ENTER));
    g_n = 0;
    droiddeck_host_key(KEY_ENTER, 1);
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0 && droiddeck_key_is_down(KEY_ENTER));
    droiddeck_inject_key(KEY_ENTER, 0);

    /* Cleanup keeps scanning past a foreign action's control message for its own submit. */
    g_n = 0;
    g_fallback_accept = 1;
    g_text_generation = 70;
    droiddeck_host_text_commit_from("x11", 3, 70, 11);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    int submit_token2 = g_fallback_token;
    droiddeck_host_text_commit_from("\\t", 1, 70, 0);
    droiddeck_host_text_commit_from("\\r", 1, 70, 11);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0 && g_n == 0);
    droiddeck_host_text_input_fallback_complete(submit_token2, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && g_ev[0].kind == 1 && strcmp(g_ev[0].text, "\t") == 0);

    /* A failed composition frame also suppresses the same batch's queued Tab. */
    g_n = 0;
    g_fallback_accept = 1;
    g_text_generation = 75;
    g_target_epoch = 40;
    droiddeck_host_text_commit_from("x11", 3, 75, 33);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_fallback_token > 0);
    int tab_token = g_fallback_token;
    droiddeck_host_text_commit_from("\t", 1, 75, 33);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    droiddeck_host_text_input_fallback_complete(tab_token, DROIDDECK_TEXT_NOT_DELIVERED);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A deletion queued for one live target is dropped when mapping changes the target. */
    g_delete_count = 0;
    g_text_generation = 71;
    g_target_epoch = 30;
    droiddeck_host_text_delete(1, 0);
    g_target_epoch = 31;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_delete_count == 0);
    g_text_generation = 72;
    g_target_epoch = 32;
    droiddeck_host_text_delete(0, 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_delete_count == 1);

    /* A second keyboard's tagged press does not release a key held by another source. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 80;
    g_target_epoch = 50;
    droiddeck_host_key(KEY_ENTER, 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && droiddeck_key_is_down(KEY_ENTER));
    g_n = 0;
    droiddeck_host_key_from_epoch(KEY_ENTER, 1, 80, 50, 7);
    droiddeck_host_key_from_epoch(KEY_ENTER, 0, 80, 50, 7);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0 && droiddeck_key_is_down(KEY_ENTER));
    droiddeck_host_key(KEY_ENTER, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && !droiddeck_key_is_down(KEY_ENTER));

    /* Only the tagged press that engaged the key owns its release. */
    g_n = 0;
    droiddeck_host_key_from_epoch(KEY_TAB, 1, 80, 50, 11);
    droiddeck_host_key_from_epoch(KEY_TAB, 1, 80, 50, 12);
    droiddeck_host_key_from_epoch(KEY_TAB, 0, 80, 50, 12);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && droiddeck_key_is_down(KEY_TAB));
    droiddeck_host_key_from_epoch(KEY_TAB, 0, 80, 50, 11);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 2 && !droiddeck_key_is_down(KEY_TAB));

    /* A hardware tagged control press is dropped when only the live key target changes. */
    g_n = 0;
    g_target_live = 1;
    droiddeck_host_key_from_epoch_hardware(KEY_ENTER, 1, 80, 50, 13, 1);
    g_target_live = 0;
    droiddeck_host_key_from_epoch_hardware(KEY_ENTER, 0, 80, 50, 13, 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0 && !droiddeck_key_is_down(KEY_ENTER));

    /* Software tagged controls keep working without a live text target when identity matches. */
    g_n = 0;
    g_text_generation = 81;
    g_target_epoch = 51;
    g_target_live = 0;
    droiddeck_host_key_from_epoch(KEY_ENTER, 1, 81, 51, 14);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 1 && droiddeck_key_is_down(KEY_ENTER));
    droiddeck_host_key_from_epoch(KEY_ENTER, 0, 81, 51, 14);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 2 && !droiddeck_key_is_down(KEY_ENTER));
    g_target_live = 1;

    /* Queued selection and legacy keys stop when the receiving raw target changes. */
    g_n = 0;
    g_text_generation = 101;
    g_target_epoch = 70;
    g_target_serial = 5;
    droiddeck_host_select_game_field(0);
    g_target_serial = 6;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);
    g_n = 0;
    droiddeck_host_key(KEY_ENTER, 1);
    g_target_serial = 7;
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0 && !droiddeck_key_is_down(KEY_ENTER));
    g_target_serial = 0;

    /* Dropping a physical text frame discards its same-batch queued submit. */
    g_n = 0;
    g_fallback_accept = 0;
    g_text_generation = 103;
    g_target_epoch = 72;
    g_target_serial = 0;
    droiddeck_host_text_commit_from_epoch_hardware("x11", 3, 103, 72, 9, 1);
    droiddeck_host_text_commit_from_epoch_hardware("\\r", 1, 103, 72, 9, 1);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 0);

    /* A software control with no Wayland receiver falls back to ordered raw keys. */
    g_n = 0;
    g_text_generation = 102;
    g_target_epoch = 71;
    g_target_serial = 8;
    g_reject_controls = 1;
    droiddeck_host_text_control_from_epoch("\\n", 1, 102, 71, 0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 2 && g_ev[0].a == KEY_ENTER && g_ev[0].b == 1 &&
          g_ev[1].a == KEY_ENTER && g_ev[1].b == 0);
    g_reject_controls = 0;
    g_target_serial = 0;

    /* Desktop-only selection still runs when no text target is live. */
    g_n = 0;
    g_text_generation = 90;
    g_target_epoch = 60;
    g_target_live = 0;
    droiddeck_host_select_game_field(0);
    CHECK(on_wake(g_wake[0], 0, NULL) == 0);
    CHECK(g_n == 4);
    CHECK(g_ev[1].a == KEY_A && g_ev[1].b == 1);
    g_target_live = 1;

    close(g_wake[0]);
    close(g_wake[1]);
    return 0;
}
"""

@unittest.skipUnless(sys.platform.startswith("linux"), "requires Linux pipe2")
@unittest.skipUnless(CC, "requires cc")
class WaylandHostOrderTest(unittest.TestCase):
    def test_fifo_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / "android").mkdir()
            (tmp / "android/log.h").write_text(ANDROID_H)
            (tmp / "wayland-server.h").write_text(WAYLAND_H)
            (tmp / "ahb_swapchain.h").write_text(AHB_H)
            (tmp / "droiddeck_color.h").write_text(COLOR_H)
            shutil.copyfile(SOURCE, tmp / "droiddeck_ext.c")
            shutil.copyfile(HEADER, tmp / "droiddeck_ext.h")
            (tmp / "program.c").write_text(PROGRAM, encoding="utf-8")
            subprocess.run([CC, "-std=c11", "-Wall", "-Wextra", "-Werror",
                "-Wno-unused-parameter", "-pthread", "-I", str(tmp),
                "-o", str(tmp / "probe"), str(tmp / "program.c")],
                cwd=tmp, check=True, timeout=30)
            subprocess.run([str(tmp / "probe")], cwd=tmp, check=True, timeout=10)

if __name__ == "__main__":
    unittest.main()
