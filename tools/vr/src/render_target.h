#ifndef DROIDDECK_RENDER_TARGET_H
#define DROIDDECK_RENDER_TARGET_H

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>

namespace droiddeck {

struct EyeProjection {
    float tanHalf, aspect;
    uint32_t renderHeight, panelHeight;
    bool mono;

    bool matches(const EyeProjection &other) const {
        return std::abs(tanHalf - other.tanHalf) <= 1e-3f && std::abs(aspect - other.aspect) <= 1e-3f &&
               renderHeight == other.renderHeight && panelHeight == other.panelHeight && mono == other.mono;
    }
};

class ProjectionChange {
    EyeProjection active_, pending_{};
    std::chrono::steady_clock::time_point since_{};
public:
    explicit ProjectionChange(EyeProjection active) : active_(active) {}

    bool ready(EyeProjection next, std::chrono::steady_clock::time_point now) {
        if (active_.matches(next) || !(next.tanHalf > 0 && next.aspect > 0 && next.panelHeight)) {
            pending_ = {};
            return false;
        }
        // A display handoff can publish the new FOV before the replacement surface has its final dimensions.
        if (!pending_.matches(next)) {
            pending_ = next;
            since_ = now;
            return false;
        }
        if (now - since_ < std::chrono::milliseconds(200)) return false;
        active_ = next;
        pending_ = {};
        return true;
    }
};

struct RenderTargetSize { uint32_t width, height; };

inline RenderTargetSize RenderTarget(float aspect, uint32_t selectedHeight, uint32_t panelHeight) {
    uint32_t height = selectedHeight > 0 ? std::min(selectedHeight, 8192u) : 720u;
    if (panelHeight > 0) height = std::min(height, panelHeight);
    if (!std::isfinite(aspect) || aspect <= 0.0f) aspect = 1.0f;
    const float width = std::clamp(height * aspect, 1.0f, 8192.0f);
    return {static_cast<uint32_t>(std::lround(width)), height};
}

}
#endif
