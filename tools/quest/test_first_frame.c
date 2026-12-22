#include <assert.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdio.h>

struct vkp_image;
struct vkp_draw { struct vkp_image *img; float sx, sy, sw, sh; int dx, dy, dw, dh, blend; };
struct vkp_hdr_frame;
struct droiddeck_color;
static int quest, framegen, g_mirror_capture, cardboard, pass_result, gen_result, base_result, pass_shown, gen_shown;
static int first_frames, pass_calls, gen_calls, base_calls, fallback_calls;
static int hides, settled, g_framegen_layer, g_capture_hold, fallback_result;
static void settle_unwaited(void) { settled++; }
static int vkp_quest_layer_presentation(void) { return quest; }
static int vkp_framegen_active(void) { return framegen; }
static int vkp_cardboard_active(void) { return cardboard; }
static void vkp_apply_window_request(void) {}
static void sc_layer_hide_overlay(void) {}
static void sc_layer_hide(void) { hides++; }
static void droiddeck_log(const char *tag, const char *message, ...) {}
static void vkp_signal_first_frame(void) { first_frames++; }
static int vkp_base_black(int w, int h) { base_calls++; return base_result; }
static int sc_layer_present_pass(const struct vkp_draw *draws, int n, int w, int h) {
    pass_calls++;
    if (pass_result == 0 && pass_shown) vkp_signal_first_frame();
    return pass_result;
}
static int sc_layer_present_generated(const struct vkp_draw *draws, int n_draws,
                                      const struct vkp_hdr_frame *hf, int w, int h,
                                      int composed, const struct droiddeck_color *color) {
    (void)w; (void)h;
    assert(composed == 1 && hf == NULL && color == NULL);
    gen_calls++;
    if (gen_result >= 0 && gen_shown) vkp_signal_first_frame();
    return gen_result;
}
static int render_impl(int w, int h, const struct vkp_draw *draws, int n,
                       const void *hdr, int *how, int fifo_copy) {
    assert(!fifo_copy);
    fallback_calls++;
    return fallback_result;
}

#include "vkp_render_under_test.inc"
static int vkp_render_hdr(int w, int h, const struct vkp_draw *draws, int n,
                          const struct vkp_hdr_frame *hf, int *how) {
    return vkp_render(w, h, draws, n);
}
#include "hide_under_test.inc"

static struct vkp_image *g_stream_img;
static atomic_int g_stream_on;
static int g_dirty, g_scene_w, g_scene_h, g_stat_frames, watches, gen_at_watch;
static long long g_dirty_since_ns;
static void *g_zero_copy_shown;
static int vkp_image_width(struct vkp_image *img) { return 1280; }
static int vkp_image_height(struct vkp_image *img) { return 720; }
static void watch_queued_frames(void) { watches++; gen_at_watch = gen_calls; }

#include "render_stream_under_test.inc"

static void stream_scene(void) {
#include "stream_route_under_test.inc"
}

static int compositor_route(int hdr_route, int cursor_on, int ahb_only,
                            const struct vkp_draw *draws) {
    const int w = 1280, h = 720;
    const struct { const struct vkp_draw *d; int n; } dl = {draws, 1};
    int rendered = -2;
#include "quest_route_under_test.inc"
    return rendered;
}

static void reset(void) {
    quest = 1;
    settled = hides = 0;
    g_framegen_layer = -1;
    g_capture_hold = 0;
    fallback_result = 17;
    framegen = cardboard = pass_result = gen_result = base_result = pass_shown = gen_shown = 0;
    first_frames = pass_calls = gen_calls = base_calls = fallback_calls = 0;
    g_stream_img = (struct vkp_image *)&quest;
    atomic_store(&g_stream_on, 1);
    g_stat_frames = watches = gen_at_watch = 0;
}

int main(void) {
    const struct vkp_draw draw = {0};
    reset();
    for (int i = 0; i < 3; i++) assert(vkp_render(1280, 720, NULL, 0) == 0);
    assert(base_calls == 3 && pass_calls == 0 && gen_calls == 0 && first_frames == 0);

    reset();
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    assert(pass_calls == 1 && gen_calls == 0 && base_calls == 1 && first_frames == 0);

    reset(); pass_shown = 1;
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    assert(first_frames == 1);
    assert(vkp_render(1280, 720, NULL, 0) == 0);
    assert(first_frames == 1);

    reset(); pass_result = -1;
    assert(vkp_render(1280, 720, &draw, 1) == -1);
    assert(first_frames == 0 && base_calls == 0);
    reset(); base_result = -1;
    assert(vkp_render(1280, 720, NULL, 0) == -1);
    assert(first_frames == 0);

    for (int mode = 0; mode < 4; mode++) {
        reset();
        if (mode == 0) quest = 0;
        if (mode == 1) cardboard = 1;
        if (mode == 2) { quest = 0; framegen = 1; }
        if (mode == 3) { framegen = 1; cardboard = 1; }
        assert(vkp_render(1280, 720, &draw, 1) == 17);
        assert(fallback_calls == 1 && pass_calls == 0 && gen_calls == 0 && base_calls == 0);
        assert(first_frames == 0);
    }

    reset(); framegen = 1;
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    assert(gen_calls == 1 && pass_calls == 0 && fallback_calls == 0 && base_calls == 1);

    reset(); framegen = 1; gen_result = -1;
    assert(vkp_render(1280, 720, &draw, 1) == -1);
    assert(gen_calls == 1 && fallback_calls == 0 && base_calls == 0 && first_frames == 0);

    reset(); framegen = 1; gen_shown = 1;
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    assert(first_frames == 1);
    assert(vkp_render(1280, 720, NULL, 0) == 0);
    assert(first_frames == 1);

    reset(); framegen = 1; g_capture_hold = 1;
    assert(vkp_render(1280, 720, &draw, 1) == 17);
    assert(fallback_calls == 1 && gen_calls == 0 && pass_calls == 0 && base_calls == 0);
    reset(); g_capture_hold = 1;
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    assert(pass_calls == 1 && fallback_calls == 0);

    reset(); framegen = 1;
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    framegen = 0;
    assert(vkp_render(1280, 720, &draw, 1) == 0);
    assert(gen_calls == 1 && pass_calls == 1 && fallback_calls == 0 && first_frames == 0);
    for (int count = 1; count <= 2; count++) {
        for (int shown = 0; shown <= 1; shown++) {
            reset(); framegen = 1; gen_result = count; gen_shown = shown;
            assert(vkp_render(1280, 720, &draw, 1) == 0);
            assert(gen_calls == 1 && pass_calls == 0 && fallback_calls == 0);
            assert(base_calls == 1 && first_frames == shown);
            assert(vkp_render(1280, 720, NULL, 0) == 0);
            assert(gen_calls == 1 && base_calls == 2 && first_frames == shown);
        }
        reset(); framegen = 1; gen_result = count; gen_shown = 1; base_result = -1;
        assert(vkp_render(1280, 720, &draw, 1) == -1);
        assert(gen_calls == 1 && base_calls == 1 && first_frames == 1);
        assert(pass_calls == 0 && fallback_calls == 0);
    }

    for (int route = 0; route <= 3; route++) {
        for (int flags = 0; flags < 32; flags++) {
            reset();
            quest = flags & 1;
            framegen = (flags >> 1) & 1;
            cardboard = (flags >> 2) & 1;
            const int cursor = (flags >> 3) & 1;
            const int ahb = (flags >> 4) & 1;
            const int selected = route == 0 && quest && !cardboard && !cursor && !ahb;
            gen_result = 2; gen_shown = pass_shown = 1;
            assert(compositor_route(route, cursor, ahb, &draw) == (selected ? 1 : -2));
            assert(settled == selected && base_calls == selected);
            assert(gen_calls == (selected && framegen));
            assert(pass_calls == (selected && !framegen));
            assert(first_frames == selected && fallback_calls == 0);
            assert(g_framegen_layer == (selected ? framegen : -1));
            assert(quest == (flags & 1));
            assert(framegen == ((flags >> 1) & 1));
            assert(cardboard == ((flags >> 2) & 1));
        }
    }
    reset(); framegen = 1; gen_result = 2;
    assert(compositor_route(0, 0, 0, &draw) == 1);
    assert(g_framegen_layer == 1);
    framegen = 0;
    assert(compositor_route(0, 0, 0, &draw) == 1);
    assert(g_framegen_layer == 0 && gen_calls == 1 && pass_calls == 1 && base_calls == 2);
    reset(); framegen = 1; gen_result = -1;
    assert(compositor_route(0, 0, 0, &draw) == 0);
    assert(settled == 1 && gen_calls == 1 && base_calls == 0 && fallback_calls == 0);
    for (int flags = 0; flags < 16; flags++) {
        reset();
        quest = flags & 1;
        framegen = (flags >> 1) & 1;
        cardboard = (flags >> 2) & 1;
        g_capture_hold = (flags >> 3) & 1;
        const int stays = quest && !cardboard && !(g_capture_hold && framegen);
        hide_unless_layered();
        assert(hides == !stays);
    }
    for (int flags = 0; flags < 32; flags++) {
        reset();
        quest = flags & 1;
        framegen = (flags >> 1) & 1;
        cardboard = (flags >> 2) & 1;
        g_capture_hold = (flags >> 3) & 1;
        gen_result = 2;
        fallback_result = (flags & 16) ? 0 : 17;
        const int stays = quest && !cardboard && !(g_capture_hold && framegen);
        stream_scene();
        assert(hides == (!stays && (quest || !fallback_result)));
        assert(gen_calls == (stays && framegen));
        assert(pass_calls == (stays && !framegen));
        assert(fallback_calls == !stays);
        assert(g_stat_frames == (stays || !fallback_result));
        assert(watches == 1 && gen_at_watch == gen_calls);
    }
    puts("PASS: Quest first-frame notification and display-layer frame generation");
    return 0;
}
