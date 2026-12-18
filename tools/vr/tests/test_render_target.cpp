#include "render_target.h"
#include "../../../app/src/main/cpp/waylandcomp/src/headpose_shm.h"
#include <cassert>
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <limits>

static void check(float aspect, uint32_t selected, uint32_t panel, uint32_t w, uint32_t h) {
    const auto result = droiddeck::RenderTarget(aspect, selected, panel);
    if (result.width != w || result.height != h) {
        std::fprintf(stderr, "FAIL: aspect %g, height %u, panel %u gave %ux%u, expected %ux%u\n",
                     aspect, selected, panel, result.width, result.height, w, h);
        std::abort();
    }
}

static void display_handoff() {
    using namespace std::chrono_literals;
    const auto now = std::chrono::steady_clock::time_point{};
    droiddeck::EyeProjection glasses{1.f, 1.6f, 1080, 1200, true};
    droiddeck::EyeProjection intermediate{0.577f, 1.6f, 1080, 1200, true};
    droiddeck::EyeProjection phone{0.577f, 2520.f / 1080, 1080, 1080, true};
    droiddeck::ProjectionChange change(glasses);
    assert(!change.ready(intermediate, now));
    assert(!change.ready(phone, now + 21ms));
    assert(!change.ready(phone, now + 200ms));
    assert(change.ready(phone, now + 221ms));
    assert(!change.ready(phone, now + 600ms));
    assert(!change.ready(glasses, now + 700ms));
    assert(!change.ready(phone, now + 750ms));
    assert(!change.ready(glasses, now + 950ms));
    assert(change.ready(glasses, now + 1150ms));
}

int main() {
    display_handoff();
    static_assert(sizeof(droiddeck_headpose) == 128);
    static_assert(offsetof(droiddeck_headpose, render_height) == 84);
    check(1920.0f / 1080, 720, 1080, 1280, 720);
    check(1920.0f / 1080, 900, 1080, 1600, 900);
    check(1920.0f / 1080, 1080, 1080, 1920, 1080);
    check(1920.0f / 1080, 1440, 1080, 1920, 1080);
    check(1920.0f / 1200, 1200, 1200, 1920, 1200);
    check(960.0f / 1080, 720, 1080, 640, 720);
    check(1200.0f / 1080, 720, 1080, 800, 720);
    check(16.0f / 9, 720, 0, 1280, 720);
    check(16.0f / 9, 0, 1080, 1280, 720);
    check(16.0f / 9, 720, 480, 853, 480);
    check(0, 0, 0, 720, 720);
    check(std::numeric_limits<float>::quiet_NaN(), 720, 1080, 720, 720);
    check(std::numeric_limits<float>::infinity(), 720, 1080, 720, 720);
    check(-1, 720, 1080, 720, 720);
    check(1, UINT32_MAX, 0, 8192, 8192);
    check(100, 720, 1080, 8192, 720);
    std::puts("PASS: VR render targets follow the selected height and fit the panel");
}
