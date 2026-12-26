// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

// SPDX-FileCopyrightText: Copyright 2025 lsfg-vk
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <array>

#include "lsfg_common.hpp"

namespace lsfg {

class LsfgShaders;

class LsfgMipmaps {
public:
    LsfgMipmaps() = default;
    LsfgMipmaps(const Device& device, const LsfgShaders& shaders, LsfgResources& resources,
                VkDescriptorPool descriptor_pool, LsfgImagePair& frames, float flow_scale,
                VkExtent2D flow_override = {}, bool allow_linear_host = false, bool lsfg4 = false);

    void Dispatch(VkCommandBuffer cmdbuf, uint64_t frame_count);

    [[nodiscard]] LsfgImage& Output(size_t level, size_t slot = 0) {
        return out_images[linear_host ? (slot % 2) : 0][level];
    }

    [[nodiscard]] bool IsLinearHost() const {
        return linear_host;
    }

    [[nodiscard]] VkExtent2D FlowExtent() const {
        return flow_extent;
    }

    [[nodiscard]] bool Valid() const {
        return pass.Valid() && descriptor_sets[0] != VK_NULL_HANDLE;
    }

private:
    LsfgImagePair* frames{};

    LsfgPass pass;
    std::array<VkDescriptorSet, 2> descriptor_sets{};
    // LSFG 4's first pass also copies the frame. Nothing reads that copy: its stores go here (Vulkan
    // discards the ones outside the image).
    LsfgImage sink;

    VkExtent2D flow_extent{};
    std::array<std::array<LsfgImage, LSFG_MIP_LEVELS>, 2> out_images;
    bool linear_host{};
};

}
