#pragma once
#include <stdint.h>
#include <wayland-server.h>

void droiddeck_log(const char *tag, const char *fmt, ...);
void droiddeck_log_switch(const char *path);


void droiddeck_ext_init(struct wl_display *display);
void droiddeck_clipboard_keyboard_focus(struct wl_client *client);
void droiddeck_text_input_refocus(void);
void droiddeck_text_input_surface_gone(struct wl_resource *surface);

const char *droiddeck_client_name(struct wl_client *client);
struct wl_display *droiddeck_get_display(void);
struct wl_resource *droiddeck_ime_target(void);
void droiddeck_surface_scene_origin(struct wl_resource *surface, int *x, int *y);
void droiddeck_inject_key(uint32_t evdev, int pressed);
void droiddeck_inject_key_tap_on(struct wl_resource *surface, uint32_t evdev);
int droiddeck_key_is_down(uint32_t evdev);
void droiddeck_host_forget_key_owner(uint32_t evdev);
void droiddeck_dispatch_pending_input(void);

void droiddeck_on_clipboard_text(const char *utf8, int len);
int droiddeck_on_text_input_fallback(const char *utf8, int len, int token, uint32_t generation, int hardware);
void droiddeck_on_text_input(int enabled, const char *program, int x, int y, int w, int h);


void droiddeck_host_clipboard_text(const char *utf8, int len);
void droiddeck_host_text_commit(const char *utf8, int len);
void droiddeck_host_text_commit_batch(const char *utf8, int len, uint32_t batch);
void droiddeck_host_text_commit_batch_hardware(const char *utf8, int len, uint32_t batch, int hardware);
void droiddeck_host_text_commit_from(const char *utf8, int len, uint32_t generation, uint32_t batch);
void droiddeck_host_text_commit_and_submit(const char *utf8, int len);
void droiddeck_host_text_commit_and_submit_from(const char *utf8, int len, uint32_t generation);
void droiddeck_host_text_preedit(const char *utf8, int len, int cursor_begin, int cursor_end);
void droiddeck_host_text_preedit_from(const char *utf8, int len, int cursor_begin, int cursor_end,
                                      uint32_t generation);
void droiddeck_host_text_delete(int before, int after);
void droiddeck_host_text_delete_from(int before, int after, uint32_t generation);
void droiddeck_host_zero_copy(int on, int live);
void droiddeck_host_mirror_capture(int on);
void droiddeck_set_mirror_capture(int on);
void droiddeck_host_hdr_output(int on);
void droiddeck_host_key(int evdev, int state);
void droiddeck_host_key_from(int evdev, int state, uint32_t generation);
void droiddeck_host_select_game_field(int copy);
enum droiddeck_text_input_result {
    DROIDDECK_TEXT_NOT_DELIVERED = 0,
    DROIDDECK_TEXT_DELIVERED = 1,
    DROIDDECK_TEXT_UNRESOLVED = 2,
    DROIDDECK_TEXT_PARTIAL = 3,
};
void droiddeck_host_text_input_fallback_complete(int token, int result);

void clipboard_init(struct wl_display *display);
void clipboard_host_text(char *utf8, size_t len);
void text_input_init(struct wl_display *display);
int text_input_host_commit(const char *utf8, size_t len, uint32_t generation, uint32_t target_epoch, int hardware);
uint32_t text_input_generation(void);
int text_input_target_is_live(void);
void text_input_refresh_live_target(void);
uint32_t droiddeck_ime_target_epoch(void);
void text_input_set_generation_path(const char *path);
void text_input_publish_target_epoch(uint32_t epoch);
void text_input_publish_state(void);
void text_input_begin_state_transition(void);
void text_input_end_state_transition(void);
void droiddeck_host_key_from_epoch(int evdev, int state, uint32_t generation, uint32_t target_epoch, uint32_t key_token);
void droiddeck_host_key_from_epoch_hardware(int evdev, int state, uint32_t generation, uint32_t target_epoch,
                                            uint32_t key_token, int hardware);
void droiddeck_host_text_commit_from_epoch(const char *utf8, int len, uint32_t generation, uint32_t target_epoch, uint32_t batch);
void droiddeck_host_text_commit_from_epoch_hardware(const char *utf8, int len, uint32_t generation,
                                                    uint32_t target_epoch, uint32_t batch, int hardware);
void droiddeck_host_text_commit_from_hardware(const char *utf8, int len, uint32_t generation, uint32_t batch, int hardware);
void droiddeck_host_text_control_from_epoch(const char *utf8, int len, uint32_t generation,
                                            uint32_t target_epoch, uint32_t batch);
void droiddeck_host_text_control(const char *utf8, int len, uint32_t batch);
void text_input_host_preedit(const char *utf8, size_t len, int cursor_begin, int cursor_end);
void text_input_host_delete(int before, int after, uint32_t generation, uint32_t target_epoch);
void toplevel_icon_init(struct wl_display *display);
void single_pixel_init(struct wl_display *display);
int single_pixel_buffer_get(struct wl_resource *buffer, uint8_t bgra[4]);
