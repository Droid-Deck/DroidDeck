// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

// SPDX-FileCopyrightText: Copyright 2025 lsfg-vk
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <array>
#include <vector>

#include "lsfg_alpha.hpp"
#include "lsfg_beta.hpp"
#include "lsfg_common.hpp"
#include "lsfg_delta.hpp"
#include "lsfg_gamma.hpp"
#include "lsfg_generate.hpp"
#include "lsfg_mipmaps.hpp"

namespace lsfg {

class LsfgShaders;

constexpr size_t LSFG_FIRST_DELTA_LEVEL = 4;
constexpr size_t LSFG_LAST_DELTA_LEVEL = LSFG_MIP_LEVELS - 1;
constexpr size_t LSFG_DELTA_INSTANCES = LSFG_LAST_DELTA_LEVEL + 1 - LSFG_FIRST_DELTA_LEVEL;

class LsfgChain {
public:
    // npu_only: the pyramid and the generate pass alone, with the motion images between them for the
    // compute DSP to fill. Only there can the two passes be LSFG 4's (Lsfg4Chain is all of it).
    LsfgChain(const Device& device, const LsfgShaders& shaders, VkExtent2D extent, VkFormat format,
              float flow_scale, VkExtent2D flow_override = {}, bool npu_only = false,
              bool lsfg4 = false);
    ~LsfgChain();

    LsfgChain(const LsfgChain&) = delete;
    LsfgChain& operator=(const LsfgChain&) = delete;

    void DispatchShared(VkCommandBuffer cmdbuf, uint64_t frame_count);

    void DispatchGeneration(VkCommandBuffer cmdbuf, uint64_t frame_count, size_t generation_count,
                            size_t generation, uint32_t target, VkImage image, VkExtent2D extent);

    void SetTarget(const Device& device, size_t generation_count, size_t generation,
                   uint32_t target, VkImageView view) {
        generate.SetTarget(device, LsfgGenerationSlot(generation_count, generation), target, view);
    }

    void ForgetTargets() {
        generate.ForgetTargets();
    }

    [[nodiscard]] LsfgImage& Input(uint64_t frame_count) {
        return frames[frame_count % frames.size()];
    }

    [[nodiscard]] LsfgImage& FlowLevel(size_t level, size_t slot = 0) {
        return mipmaps.Output(level, slot);
    }

    [[nodiscard]] bool HasLinearMips() const {
        return mipmaps.IsLinearHost();
    }

    [[nodiscard]] bool HasLinearQueuedMips() const {
        for (const auto& m : queue_mipmaps) {
            if (!m.IsLinearHost()) return false;
        }
        return true;
    }

    [[nodiscard]] bool Valid() const {
        return valid;
    }

    [[nodiscard]] bool IsLsfg4() const {
        return lsfg4_;
    }

    [[nodiscard]] size_t MotionImages() const {
        return npu_only_ ? npu_motion.size() : 3;
    }

    // The images the generate pass reads. LSFG 3.1: gamma's finest motion and delta's two outputs.
    // LSFG 4: the LSFG4_MOTION_IMAGES of npu/lsfg_npu.h (LSFG_NPU_L4_FLOW_A ..).
    [[nodiscard]] LsfgImage& Motion(size_t index) {
        if (npu_only_) return npu_motion[index];
        return index == 0 ? gamma[LSFG_MIP_LEVELS - 1].Output()
             : index == 1 ? delta[LSFG_DELTA_INSTANCES - 1].Output1()
                          : delta[LSFG_DELTA_INSTANCES - 1].Output2();
    }

    void DispatchMipmaps(VkCommandBuffer cmdbuf, uint64_t frame_count) {
        mipmaps.Dispatch(cmdbuf, frame_count);
    }

    // Frames queued on the GPU: a picture for each, and the mipmaps pass and its levels for two in turn.
    bool MakeQueue(const Device& device, const LsfgShaders& shaders, VkFormat format);
    void DropQueue();

    [[nodiscard]] LsfgImage& Queued(size_t slot) { return queue_frames[slot / 2][slot % 2]; }
    [[nodiscard]] LsfgImage& QueuedLevel(size_t slot, size_t level) {
        return queue_mipmaps[slot / 2].Output(level, slot % 2);
    }
    void DispatchQueued(VkCommandBuffer cmdbuf, size_t slot) {
        queue_mipmaps[slot / 2].Dispatch(cmdbuf, slot % 2);
    }

    void DispatchGenerate(VkCommandBuffer cmdbuf, uint64_t frame_count, size_t generation_count,
                          size_t generation, uint32_t target, VkImage image, VkExtent2D extent) {
        generate.Dispatch(cmdbuf, frame_count, LsfgGenerationSlot(generation_count, generation),
                          target, image, extent);
    }

    void DispatchGenerateQueued(const Device& device, VkCommandBuffer cmdbuf, size_t queue_slot,
                                size_t generation_count, size_t generation, VkImage image,
                                VkImageView view, VkExtent2D extent) {
        generate.DispatchQueued(device, cmdbuf, queue_slot,
                                LsfgGenerationSlot(generation_count, generation), image, view,
                                extent);
    }

private:
    LsfgResources resources;
    VkDevice owner{VK_NULL_HANDLE};
    VkDescriptorPool descriptor_pool{VK_NULL_HANDLE};

    LsfgImagePair frames;
    LsfgMipmaps mipmaps;
    LsfgAlphaPasses alpha_passes;
    std::array<LsfgAlpha, LSFG_MIP_LEVELS> alpha;
    LsfgBeta beta;
    std::array<LsfgGamma, LSFG_MIP_LEVELS> gamma;
    std::array<LsfgDelta, LSFG_DELTA_INSTANCES> delta;
    std::vector<LsfgImage> npu_motion;
    LsfgGenerate generate;
    VkDescriptorPool queue_pool{VK_NULL_HANDLE};
    std::array<LsfgImagePair, 3> queue_frames;
    std::array<LsfgMipmaps, 3> queue_mipmaps;
    bool npu_only_{};
    bool lsfg4_{};
    bool valid{};
};

}
