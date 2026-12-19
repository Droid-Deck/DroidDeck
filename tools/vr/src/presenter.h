#pragma once
#include <algorithm>
#include <chrono>
#include <cstdint>
#include "xr_frame.h"
#include "shared_image_table.h"

namespace droiddeck {

struct EyeFrame {
    uint64_t texture[2];
    float bounds[2][4];
    DroidDeckXrFrameHeader render;
    uint32_t layers = 0;
};

inline std::chrono::seconds RetryDelay(std::chrono::seconds previous) {
    if (previous.count() <= 0) return std::chrono::seconds(1);
    return std::min(previous * 2, std::chrono::seconds(8));
}

class Presenter {
public:
    static void AddTextures(const uint64_t handles[3], const int fds[3], uint32_t vkFormat, uint32_t width, uint32_t height,
                            uint32_t producerPid);
    static bool AddTexture(uint64_t handle, int fd, const droiddeck_shared_image &image);
    static bool TakeRejected(uint64_t handle);
    static void RemoveTexture(uint64_t handle);
    static void Submit(const EyeFrame &frame);
    static void Shutdown();
};

}
