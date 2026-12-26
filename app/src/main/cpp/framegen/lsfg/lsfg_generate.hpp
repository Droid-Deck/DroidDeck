// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

// SPDX-FileCopyrightText: Copyright 2025 lsfg-vk
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <array>
#include <vector>

#include "lsfg_common.hpp"

namespace lsfg {

class LsfgShaders;

class LsfgGenerate {
public:
    LsfgGenerate() = default;
    LsfgGenerate(const Device& device, const LsfgShaders& shaders, LsfgResources& resources,
                 VkDescriptorPool descriptor_pool, LsfgImagePair& frames,
                 std::vector<LsfgImage*> motion, bool lsfg4 = false);

    void SetTarget(const Device& device, size_t slot, uint32_t target, VkImageView view);

    void ForgetTargets();

    void Dispatch(VkCommandBuffer cmdbuf, uint64_t frame_count, size_t slot, uint32_t target,
                  VkImage image, VkExtent2D extent);

    // Direct ring sampling for NPU queued frames (samples Queued(k-1) and Queued(k) directly
    // without copying into frames[0..1], and caches rotating external target VkImageViews).
    static constexpr size_t kQueueFlights = 6;
    static constexpr size_t kQueueTargets = 12;
    bool InitQueue(const Device& device, VkDescriptorPool descriptor_pool,
                   std::array<LsfgImagePair, 3>& queue_frames);
    void DropQueue();
    void DispatchQueued(const Device& device, VkCommandBuffer cmdbuf, size_t queue_slot,
                        size_t slot, VkImage image, VkImageView view, VkExtent2D extent);

    [[nodiscard]] bool Valid() const {
        return pass.Valid() && allocated;
    }

private:
    struct Target {
        std::array<VkDescriptorSet, 2> descriptor_sets{};
        VkImageView view{VK_NULL_HANDLE};
    };

    struct QueueTarget {
        VkDescriptorSet set{VK_NULL_HANDLE};
        VkImageView view{VK_NULL_HANDLE};
        uint64_t last_used{};
    };

    struct Generation {
        std::array<Target, LSFG_MAX_TARGETS> targets{};
        std::array<std::array<QueueTarget, kQueueTargets>, kQueueFlights> queue_targets{};
        VkBuffer buffer{VK_NULL_HANDLE};
    };

    LsfgImagePair* frames{};
    std::array<LsfgImage*, kQueueFlights> queue_imgs{};
    std::vector<LsfgImage*> motion;   // what the pass reads besides the two frames, in its order
    VkSampler sampler{VK_NULL_HANDLE};
    VkSampler edge_sampler{VK_NULL_HANDLE};

    LsfgPass pass;
    std::array<Generation, LSFG_GENERATION_SLOTS> generations{};
    uint64_t queue_use_tick{};
    bool allocated{};
    bool queue_allocated{};
};

}
