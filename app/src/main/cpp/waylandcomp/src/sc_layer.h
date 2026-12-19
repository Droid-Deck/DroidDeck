#ifndef SC_LAYER_H
#define SC_LAYER_H
#include <stddef.h>
#include <stdint.h>
#include <android/hardware_buffer.h>

#ifdef __cplusplus
extern "C" {
#endif

struct vkp_image;
struct vkp_draw;
struct droiddeck_color;
struct vkp_hdr_frame;

enum sc_layer_id { SC_LAYER_GAME = 0, SC_LAYER_OVERLAY = 1, SC_LAYER_COUNT = 2 };
enum sc_overlay_result { SC_OVERLAY_FAILED = -1, SC_OVERLAY_NONE, SC_OVERLAY_SHOWN, SC_OVERLAY_DROPPED };

int sc_layer_available(void);
#define SC_LAYER_AHB_USAGE_VENDOR_UBWC (1ULL << 28)
int sc_layer_ahb_fd(AHardwareBuffer *ahb, uint64_t need);

void sc_layer_probe_dmabuf_fd(int fd);

int sc_layer_can_tag_hdr(void);
void sc_layer_hdr_symbols(char *out, size_t size);


int sc_layer_present(struct vkp_image *src, int scene_w, int scene_h, const struct vkp_draw *draw,
                     const struct droiddeck_color *color, const struct vkp_draw *over, int *over_shown);

int sc_layer_present_pass(const struct vkp_draw *draws, int n, int scene_w, int scene_h);
/* For a queued GPU pass, fill in the returned feedback before the next game-layer operation.
 * Discard runs on the compositor thread. Completion can run on any thread and hands off the present fence. */
struct sc_layer_feedback {
    const void *owner;
    int cancelled, redraw;
    uint64_t revision;   /* changes with the selected buffer or its geometry */
    void (*discard)(void *data);
    void (*complete)(void *data, uint64_t serial, int64_t completed_ns, int fence);
    uint64_t serial;
    void *data;
};
void sc_layer_surface_gone(const void *owner);
void sc_layer_select_surface(const void *owner);

struct sc_layer_submission {
    int wait_for_gpu;   /* input: the compositor could not track a queued picture */
    struct sc_layer_feedback feedback;
    struct sc_layer_feedback *queued;
    int submitted;   /* the original went straight to Android with its completion callback */
    int dropped;
    int use_compositor;   /* use the full scene if the display layer cannot track an original */
};
int sc_layer_present_generated(const struct vkp_draw *draws, int n_draws, const struct vkp_hdr_frame *hf,
                               int scene_w, int scene_h, int composed, const struct droiddeck_color *color,
                               struct sc_layer_submission *submission);

int sc_layer_present_hdr_scene(const struct vkp_draw *draws, int n, const struct vkp_hdr_frame *hf,
                               int scene_w, int scene_h, const struct droiddeck_color *color);

int sc_layer_present_ahb(AHardwareBuffer *ahb, int w, int h, int acquire_fd, void *token,
                         int scene_w, int scene_h, const struct vkp_draw *draw, const struct droiddeck_color *color, uint32_t ahb_format);

void sc_layer_set_frame_rate(float fps);

int sc_layer_overlay_affordable(void);

int sc_layer_queues(void);

int sc_layer_present_overlay(struct vkp_image *src, const int geo[8], int translucent);

/* Shows the queued frames (vk_present.h) that can be shown. With make_room the engine's answer for the oldest one is waited
 * for when the queue is full. Pictures that the display has no place for yet hold it up for 100 ms at most. queue_fd is
 * readable when the next pictures are finished (-1 when empty or waiting on the retry timer). */
void sc_layer_queue_pump(int make_room);
int sc_layer_queue_fd(void);
int sc_layer_queue_needs_retry(void);
uint64_t sc_layer_queue_serial(void);
void sc_layer_wait_pictures(void);

void sc_layer_hide(void);
int sc_layer_prepare_fifo(void);
void sc_layer_begin_scene(void);
int sc_layer_needs_backdrop(void);
int sc_layer_scene_queued(void);
int sc_layer_base_black(int width, int height);
void sc_layer_hide_base(void);
void sc_layer_hide_overlay(void);

void sc_layer_window_gone(void);

void sc_layer_frame_timeline(int64_t present_ns, int64_t deadline_ns, int64_t period_ns);
void sc_layer_aim_take(unsigned *next, unsigned *later, unsigned *even);
/* The refresh the next game-layer frame is timed for, instead of the layer's own spacing (0: the layer's). */
void sc_layer_set_planned(int64_t present_ns);
/* The display's frame timeline: the next expected present and the refresh period (0 until known). */
void sc_layer_timeline(int64_t *present_ns, int64_t *period_ns);
void sc_layer_cadence_info(int64_t *gap_ns, int *group_frames);
unsigned sc_layer_frames_take(void);
unsigned sc_layer_drops_take(void);

#ifdef __cplusplus
}
#endif

#endif
