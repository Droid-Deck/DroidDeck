// LSFG 4 pass chain from ARMSX3 (github.com/ARMSX2/ARMSX3, Lsfg4Chain by jpolo1224), ported to
// DroidDeck's LSFG helpers.
// SPDX-License-Identifier: GPL-2.0-or-later

#pragma once

#include <array>
#include <deque>
#include <map>
#include <vector>

#include "lsfg_common.hpp"

namespace lsfg {

class LsfgShaders;

// Per real frame: 401/402 copy the frame and build the pyramid, 416-421 features per level,
// 427-431 UI detection, then per level three flow estimates in both directions, and 403.
// Per generated frame only 404, which warps the two real frames.
class Lsfg4Chain {
public:
    Lsfg4Chain(const Device& device, const LsfgShaders& shaders, VkExtent2D extent, VkFormat format,
               float flow_scale);
    ~Lsfg4Chain();

    Lsfg4Chain(const Lsfg4Chain&) = delete;
    Lsfg4Chain& operator=(const Lsfg4Chain&) = delete;

    [[nodiscard]] bool Valid() const {
        return valid;
    }

    // Where the presented frame is copied before DispatchShared of the same frame.
    [[nodiscard]] LsfgImage& Input(uint64_t frame_count) {
        return direct_capture ? *frames[frame_count & 1] : *input;
    }

    [[nodiscard]] VkExtent2D FlowExtent() const {
        return flow;
    }

    [[nodiscard]] uint32_t Levels() const {
        return levels;
    }

    [[nodiscard]] size_t PassCount() const {
        return steps.size();
    }

    void DispatchShared(VkCommandBuffer cmdbuf, uint64_t frame_count);

    bool SetTarget(const Device& device, size_t generation_count, size_t generation,
                   uint32_t target, VkImageView view);

    bool DispatchGeneration(VkCommandBuffer cmdbuf, uint64_t frame_count, size_t generation_count,
                            size_t generation, uint32_t target, VkImage image, VkExtent2D extent);

    void ForgetTargets();

    // Clears the history again with the next frame: the commands that did may not have run.
    void Restart();

private:
    // What a translated shader binds, in order: constants, samplers, sampled images, storage images.
    struct PassLayout {
        bool uniform;
        bool sampler0;
        bool sampler1;
        uint32_t sampled;
        uint32_t storage;
    };

    // Two descriptor sets per step: even and odd frames swap the history images.
    struct Step {
        const LsfgPass* pass{};
        std::array<VkDescriptorSet, 2> sets{};
        uint32_t groups_x{};
        uint32_t groups_y{};
    };

    // nullptr binds the zero image, which is what an unbound D3D11 slot reads.
    struct StepImages {
        std::vector<const LsfgImage*> sampled;
        std::vector<const LsfgImage*> storage;
    };

    struct Target {
        VkImageView view{VK_NULL_HANDLE};
        std::array<VkDescriptorSet, 2> sets{};
    };

    LsfgImage* NewImage(VkExtent2D extent, VkFormat format);
    const LsfgPass* Pass(uint32_t id);
    template <typename Bind>
    void AddStep(uint32_t id, uint32_t groups_x, uint32_t groups_y, Bind&& bind);
    std::array<VkDescriptorSet, 2> AllocateSets(const LsfgPass& pass);
    void WriteSet(VkDescriptorSet set, const PassLayout& layout, VkBuffer buffer,
                  const StepImages& images, uint32_t id);
    void Initialize(VkCommandBuffer cmdbuf, uint64_t frame_count);

    [[nodiscard]] VkExtent2D FlowSize(uint32_t shift) const;
    [[nodiscard]] VkExtent2D FlowScaled(float factor) const;

    const Device* device{};
    const LsfgShaders* shaders{};
    VkDevice owner{VK_NULL_HANDLE};

    VkExtent2D extent{};
    VkExtent2D flow{};
    uint32_t levels{};
    float flow_scale{1.0f};
    bool hdr{};
    bool initialized{};
    bool valid{};

    VkDescriptorPool descriptor_pool{VK_NULL_HANDLE};
    std::map<uint32_t, LsfgPass> passes;
    std::map<uint32_t, PassLayout> layouts;
    VkSampler sampler_border{VK_NULL_HANDLE};
    VkSampler sampler_clamp{VK_NULL_HANDLE};
    Buffer shared_constants;
    std::array<Buffer, LSFG_GENERATION_SLOTS> slot_constants;

    std::deque<LsfgImage> images;
    LsfgImage* input{};
    // The presented frame is copied straight into frames[], so 401 only builds the pyramid and its
    // copy stores go to the 1x1 sink.
    bool direct_capture{};
    LsfgImage* sink{};
    std::array<LsfgImage*, 2> frames{};
    LsfgImage* zero_sampled{};
    LsfgImage* zero_storage{};

    std::vector<Step> steps;

    std::vector<const LsfgImage*> generate_inputs;
    std::array<std::array<Target, LSFG_MAX_TARGETS>, LSFG_GENERATION_SLOTS> generation_targets{};
};

}
