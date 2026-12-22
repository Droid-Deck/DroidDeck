// LSFG 4 pass chain from ARMSX3 (github.com/ARMSX2/ARMSX3, Lsfg4Chain by jpolo1224), ported to
// DroidDeck's LSFG helpers.
// SPDX-License-Identifier: GPL-2.0-or-later

#include "lsfg4_chain.hpp"

#include "lsfg_dll.h"
#include "lsfg_shaders.hpp"

#include <algorithm>
#include <cmath>
#include <initializer_list>
#include <utility>

#include <android/log.h>

#define LSFG4_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "Lsfg4Chain", __VA_ARGS__)
#define LSFG4_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "Lsfg4Chain", __VA_ARGS__)

namespace lsfg {
namespace {

// The constant buffer every LSFG 4 shader declares: 32 bytes.
struct Lsfg4Constants {
    uint32_t input_offset[2];
    uint32_t advanced_color_kind;
    uint32_t hdr_support;
    float resolution_inv_scale;
    float timestamp;
    uint32_t padding[2];
};
static_assert(sizeof(Lsfg4Constants) == 32);

constexpr VkFormat FORMAT_RGBA8 = VK_FORMAT_R8G8B8A8_UNORM;
constexpr VkFormat FORMAT_RGBA16F = VK_FORMAT_R16G16B16A16_SFLOAT;
constexpr VkFormat FORMAT_RG16F = VK_FORMAT_R16G16_SFLOAT;
constexpr VkFormat FORMAT_R16F = VK_FORMAT_R16_SFLOAT;
constexpr VkFormat FORMAT_R8 = VK_FORMAT_R8_UNORM;

// 401 always writes 7 pyramid images and 402 writes 3 more.
constexpr uint32_t MIP_IMAGES = 10;
constexpr uint32_t MAX_LEVELS = 10;
// Levels that get the second flow estimate ("B").
constexpr uint32_t B_LEVELS = 3;

constexpr uint32_t POOL_SETS = 2048;
constexpr uint32_t POOL_UNIFORMS = 2048;
constexpr uint32_t POOL_SAMPLERS = 4096;
constexpr uint32_t POOL_SAMPLED = 16384;
constexpr uint32_t POOL_STORAGE = 8192;

uint32_t DivCeil(uint32_t value, uint32_t divisor) {
    return (value + divisor - 1) / divisor;
}

uint32_t ShiftCeil(uint32_t value, uint32_t shift) {
    return std::max(1u, static_cast<uint32_t>(std::ceil(static_cast<double>(value) /
                                                        std::ldexp(1.0, static_cast<int>(shift)))));
}

void ComputeBarrier(VkCommandBuffer cmdbuf) {
    VkMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &barrier, 0, nullptr, 0,
                           nullptr);
}

VkImageMemoryBarrier ToGeneral(VkImage image, VkAccessFlags src_access, VkAccessFlags dst_access,
                               VkImageLayout old_layout) {
    VkImageMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barrier.srcAccessMask = src_access;
    barrier.dstAccessMask = dst_access;
    barrier.oldLayout = old_layout;
    barrier.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = image;
    barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    barrier.subresourceRange.levelCount = 1;
    barrier.subresourceRange.layerCount = 1;
    return barrier;
}

Buffer MakeConstants(const Device& device, float flow_scale, bool hdr, float timestamp) {
    Buffer buffer(device, sizeof(Lsfg4Constants));
    if (!buffer.Valid()) return buffer;
    Lsfg4Constants constants{};
    constants.hdr_support = hdr ? 1u : 0u;
    constants.resolution_inv_scale = 1.0f / flow_scale;
    constants.timestamp = timestamp;
    buffer.Upload(&constants, sizeof(constants));
    return buffer;
}

VkDescriptorPool CreatePool(const Device& device) {
    const VkDescriptorPoolSize sizes[] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, POOL_UNIFORMS},
        {VK_DESCRIPTOR_TYPE_SAMPLER, POOL_SAMPLERS},
        {VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, POOL_SAMPLED},
        {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, POOL_STORAGE},
    };
    VkDescriptorPoolCreateInfo pool_ci{};
    pool_ci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    pool_ci.maxSets = POOL_SETS;
    pool_ci.poolSizeCount = static_cast<uint32_t>(std::size(sizes));
    pool_ci.pPoolSizes = sizes;
    VkDescriptorPool pool = VK_NULL_HANDLE;
    if (vkd.CreateDescriptorPool(device.Handle(), &pool_ci, nullptr, &pool) != VK_SUCCESS) {
        return VK_NULL_HANDLE;
    }
    return pool;
}

}

Lsfg4Chain::Lsfg4Chain(const Device& device_, const LsfgShaders& shaders_, VkExtent2D extent_,
                       VkFormat format, float flow_scale_)
    : device{&device_}, shaders{&shaders_}, owner{device_.Handle()}, extent{extent_},
      flow_scale{flow_scale_} {
    if (!shaders_.HasLsfg4() || !vkd.CmdClearColorImage) return;

    using L = PassLayout;
    layouts = {
        {401, L{true, false, true, 1, 8}},   {402, L{false, false, true, 1, 3}},
        {403, L{false, true, true, 4, 2}},   {404, L{true, true, true, 13, 1}},
        {405, L{false, true, true, 9, 3}},   {406, L{false, true, false, 3, 4}},
        {407, L{false, true, false, 4, 4}},  {408, L{false, true, false, 4, 4}},
        {409, L{false, true, false, 4, 4}},  {410, L{false, true, true, 5, 1}},
        {411, L{false, true, true, 9, 4}},   {412, L{false, true, false, 4, 4}},
        {413, L{false, true, false, 4, 4}},  {414, L{false, true, false, 4, 4}},
        {415, L{false, true, true, 5, 1}},   {416, L{false, true, false, 1, 2}},
        {417, L{false, true, false, 2, 2}},  {418, L{false, true, false, 4, 2}},
        {419, L{false, true, false, 2, 4}},  {420, L{false, true, false, 6, 4}},
        {421, L{false, true, false, 4, 4}},  {422, L{false, true, true, 10, 2}},
        {423, L{false, true, false, 2, 2}},  {424, L{false, true, false, 2, 2}},
        {425, L{false, true, false, 2, 2}},  {426, L{false, true, true, 4, 2}},
        {427, L{false, true, false, 4, 2}},  {428, L{false, true, false, 3, 2}},
        {429, L{false, true, false, 2, 2}},  {430, L{false, true, false, 2, 2}},
        {431, L{false, true, false, 2, 2}},  {432, L{false, false, true, 4, 4}},
    };

    hdr = format == FORMAT_RGBA16F;
    const VkFormat frame_format = hdr ? FORMAT_RGBA16F : FORMAT_RGBA8;

    flow = VkExtent2D{
        std::max(1u, static_cast<uint32_t>(std::floor(static_cast<float>(extent.width) * flow_scale))),
        std::max(1u, static_cast<uint32_t>(std::floor(static_cast<float>(extent.height) * flow_scale))),
    };

    // As many levels as keep the coarsest one's smaller side at two pixels or more.
    const uint32_t smaller = std::min(flow.width, flow.height);
    levels = MAX_LEVELS;
    while (levels > 1 && ShiftCeil(smaller, levels + 1) < 2) --levels;
    // The coarsest level is a few pixels across: it costs its ~30 passes' fixed overhead and adds little.
    if (levels > 2) --levels;

    descriptor_pool = CreatePool(device_);
    if (descriptor_pool == VK_NULL_HANDLE) return;

    sampler_border = CreateLsfgSampler(device_, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER,
                                       VK_COMPARE_OP_NEVER, false);
    sampler_clamp = CreateLsfgSampler(device_, VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
                                      VK_COMPARE_OP_NEVER, false);
    if (sampler_border == VK_NULL_HANDLE || sampler_clamp == VK_NULL_HANDLE) return;

    shared_constants = MakeConstants(device_, flow_scale, hdr, 0.0f);
    if (!shared_constants.Valid()) return;
    for (size_t slot = 0; slot < LSFG_GENERATION_SLOTS; ++slot) {
        slot_constants[slot] = MakeConstants(device_, flow_scale, hdr, LsfgSlotTimestamp(slot));
        if (!slot_constants[slot].Valid()) return;
    }

    bool images_ok = true;
    const auto image = [&](VkExtent2D size, VkFormat image_format) {
        LsfgImage* made = NewImage(size, image_format);
        images_ok = images_ok && made->Valid();
        return made;
    };

    // A frame in the history's format is copied straight into history, so pass 401 only builds the
    // pyramid: over the motion image's tiles, since each tile's part comes from its own pixels, with
    // its copy stores sent to a 1x1 sink (Vulkan discards stores outside an image).
    direct_capture = format == frame_format;
    if (direct_capture) {
        sink = image(VkExtent2D{1, 1}, frame_format);
    } else {
        input = image(extent, format);
    }
    for (auto& frame : frames) frame = image(extent, frame_format);
    zero_sampled = image(FlowSize(2), FORMAT_RGBA8);
    zero_storage = image(FlowSize(2), FORMAT_RGBA8);

    std::array<LsfgImage*, MIP_IMAGES> mip{};
    for (uint32_t l = 0; l < MIP_IMAGES; ++l) mip[l] = image(FlowSize(l), FORMAT_RGBA8);

    // feat[parity][level][4]: each frame's features, kept for the next frame.
    std::array<std::vector<std::array<LsfgImage*, 4>>, 2> feat;
    for (auto& history : feat) {
        history.resize(levels);
        for (uint32_t l = 0; l < levels; ++l) {
            for (auto& slot : history[l]) slot = image(FlowSize(l + 2), FORMAT_RGBA8);
        }
    }

    // uip[parity][2]: the finest features, kept for UI detection.
    std::array<std::array<LsfgImage*, 2>, 2> uip{};
    for (auto& pair : uip) {
        for (auto& slot : pair) slot = image(FlowSize(1), FORMAT_RGBA8);
    }

    // Scratch, level s at 1/2^(s+1), reused by every network.
    std::vector<std::array<LsfgImage*, 8>> scr(levels + 2);
    for (uint32_t s = 0; s < levels + 2; ++s) {
        for (uint32_t k = 0; k < 8; ++k) scr[s][k] = image(FlowSize(s + 1), FORMAT_RGBA8);
    }

    // Flow outputs, forward (f) and backward (b), level l at 1/2^(l+2).
    std::vector<LsfgImage*> af(levels), ab(levels), c1f(levels), c1b(levels), c2f(levels),
        c2b(levels);
    std::array<LsfgImage*, B_LEVELS> bf{}, bb{};
    for (uint32_t l = 0; l < levels; ++l) {
        af[l] = image(FlowSize(l + 2), FORMAT_RG16F);
        ab[l] = image(FlowSize(l + 2), FORMAT_RG16F);
    }
    for (uint32_t l = 0; l < B_LEVELS; ++l) {
        bf[l] = image(FlowSize(l + 2), FORMAT_RG16F);
        bb[l] = image(FlowSize(l + 2), FORMAT_RG16F);
    }
    for (uint32_t l = 0; l < levels; ++l) {
        c1f[l] = image(FlowSize(l + 2), FORMAT_R16F);
        c1b[l] = image(FlowSize(l + 2), FORMAT_R16F);
        c2f[l] = image(FlowSize(l + 2), FORMAT_R16F);
        c2b[l] = image(FlowSize(l + 2), FORMAT_R16F);
    }
    LsfgImage* const d1 = image(FlowScaled(0.25f), FORMAT_R16F);
    LsfgImage* const d2 = image(FlowScaled(0.25f), FORMAT_R16F);
    LsfgImage* const ui_mask = image(FlowScaled(0.5f), FORMAT_R8);
    LsfgImage* const ui_state = image(FlowScaled(0.5f), FORMAT_R16F);
    if (!images_ok) {
        LSFG4_LOGE("image allocation failed at %ux%u", extent.width, extent.height);
        return;
    }

    // 8x8 groups over a level, and the 8x4 groups the flow networks use.
    const auto sq = [&](uint32_t shift) {
        const VkExtent2D size = FlowSize(shift);
        return std::pair{DivCeil(size.width, 8), DivCeil(size.height, 8)};
    };
    const auto wide = [&](uint32_t shift) {
        const VkExtent2D size = FlowSize(shift);
        return std::pair{DivCeil(size.width, 8), DivCeil(size.height, 4)};
    };
    const auto scaled_sq = [&](float factor) {
        const VkExtent2D size = FlowScaled(factor);
        return std::pair{DivCeil(size.width, 8), DivCeil(size.height, 8)};
    };

    using Images = std::vector<const LsfgImage*>;
    const auto cat = [](std::initializer_list<Images> parts) {
        Images out;
        for (const auto& part : parts) out.insert(out.end(), part.begin(), part.end());
        return out;
    };
    const auto s4 = [&](uint32_t s, uint32_t k) {
        return Images{scr[s][k], scr[s][k + 1], scr[s][k + 2], scr[s][k + 3]};
    };
    const auto s2 = [&](uint32_t s, uint32_t k) { return Images{scr[s][k], scr[s][k + 1]}; };
    const auto f4 = [&](uint32_t parity, uint32_t level) {
        const auto& f = feat[parity][level];
        return Images{f[0], f[1], f[2], f[3]};
    };
    const auto u2 = [&](uint32_t parity) { return Images{uip[parity][0], uip[parity][1]}; };

    // Frame copy and pyramid.
    if (direct_capture) {
        AddStep(401, DivCeil(flow.width, 64), DivCeil(flow.height, 64), [&](uint32_t cur) {
            return StepImages{{frames[cur]}, {sink, mip[0], mip[1], mip[2], mip[3], mip[4], mip[5], mip[6]}};
        });
    } else {
        AddStep(401, DivCeil(extent.width, 64), DivCeil(extent.height, 64), [&](uint32_t cur) {
            return StepImages{{input}, {frames[cur], mip[0], mip[1], mip[2], mip[3], mip[4], mip[5], mip[6]}};
        });
    }
    if (levels > 7) {
        AddStep(402, DivCeil(flow.width, 512), DivCeil(flow.height, 512), [&](uint32_t) {
            return StepImages{{mip[6]}, {mip[7], mip[8], mip[9]}};
        });
    }

    // Features, coarse to fine.
    for (uint32_t n = 0; n < levels; ++n) {
        const uint32_t i = levels - 1 - n;
        const auto [x1, y1] = sq(i + 1);
        const auto [x2, y2] = sq(i + 2);
        AddStep(416, x1, y1, [&, i](uint32_t) { return StepImages{{mip[i]}, s2(i, 0)}; });
        AddStep(417, x1, y1, [&, i](uint32_t) { return StepImages{s2(i, 0), s2(i, 2)}; });
        AddStep(418, x1, y1, [&, i](uint32_t cur) {
            return StepImages{s4(i, 0), i == 0 ? u2(cur) : s2(i, 4)};
        });
        AddStep(419, x2, y2, [&, i](uint32_t cur) {
            return StepImages{i == 0 ? u2(cur) : s2(i, 4), s4(i + 1, 0)};
        });
        AddStep(420, x2, y2, [&, i](uint32_t cur) {
            return StepImages{cat({i == 0 ? u2(cur) : s2(i, 4), s4(i + 1, 0)}), s4(i + 1, 4)};
        });
        AddStep(421, x2, y2, [&, i](uint32_t cur) { return StepImages{s4(i + 1, 4), f4(cur, i)}; });
    }

    // UI detection.
    {
        const auto [hx, hy] = scaled_sq(0.5f);
        const auto [qx, qy] = scaled_sq(0.25f);
        AddStep(427, hx, hy, [&](uint32_t cur) {
            return StepImages{cat({u2(cur ^ 1), u2(cur)}), s2(0, 0)};
        });
        AddStep(428, qx, qy, [&](uint32_t) { return StepImages{cat({s2(0, 0), {ui_state}}), s2(1, 2)}; });
        AddStep(429, qx, qy, [&](uint32_t) { return StepImages{s2(1, 2), s2(1, 0)}; });
        AddStep(430, qx, qy, [&](uint32_t) { return StepImages{s2(1, 0), s2(1, 2)}; });
        AddStep(431, hx, hy, [&](uint32_t) { return StepImages{s2(1, 2), {ui_mask, ui_state}}; });
    }

    // Flow, coarse to fine, both directions: forward reads (previous, current), backward swaps them.
    for (uint32_t n = 0; n < levels; ++n) {
        const uint32_t i = levels - 1 - n;
        const bool coarser = i + 1 < levels;
        const auto [ax, ay] = wide(i + 2);
        const auto [bx, by] = wide(i + 3);

        for (uint32_t dir = 0; dir < 2; ++dir) {
            const auto& a_out = dir == 0 ? af : ab;
            const auto xy = [&, i, dir](uint32_t cur) {
                const uint32_t x = dir == 0 ? (cur ^ 1) : cur;
                return cat({f4(x, i), f4(x ^ 1, i)});
            };
            const LsfgImage* const a_coarse = coarser ? a_out[i + 1] : nullptr;
            AddStep(405, ax, ay, [&, i, xy, a_coarse](uint32_t cur) {
                return StepImages{cat({xy(cur), {a_coarse}}), Images{scr[i + 1][0], scr[i + 1][1], scr[i + 1][2]}};
            });
            AddStep(406, bx, by, [&, i](uint32_t) {
                return StepImages{Images{scr[i + 1][0], scr[i + 1][1], scr[i + 1][2]}, s4(i + 2, 0)};
            });
            AddStep(407, bx, by, [&, i](uint32_t) { return StepImages{s4(i + 2, 0), s4(i + 2, 4)}; });
            AddStep(408, bx, by, [&, i](uint32_t) { return StepImages{s4(i + 2, 4), s4(i + 2, 0)}; });
            AddStep(409, bx, by, [&, i](uint32_t) { return StepImages{s4(i + 2, 0), s4(i + 2, 4)}; });
            AddStep(432, ax, ay, [&, i](uint32_t) { return StepImages{s4(i + 2, 4), s4(i + 1, 0)}; });
            AddStep(410, ax, ay, [&, i, a_coarse](uint32_t) {
                return StepImages{cat({s4(i + 1, 0), {a_coarse}}), {a_out[i]}};
            });
        }

        if (i < B_LEVELS) {
            for (uint32_t dir = 0; dir < 2; ++dir) {
                const auto& b_out = dir == 0 ? bf : bb;
                const auto xy = [&, i, dir](uint32_t cur) {
                    const uint32_t x = dir == 0 ? (cur ^ 1) : cur;
                    return cat({f4(x, i), f4(x ^ 1, i)});
                };
                const LsfgImage* const b_coarse = i + 1 < B_LEVELS ? b_out[i + 1] : nullptr;
                AddStep(411, ax, ay, [&, i, xy, b_coarse](uint32_t cur) {
                    return StepImages{cat({xy(cur), {b_coarse}}), s4(i + 1, 0)};
                });
                AddStep(412, bx, by, [&, i](uint32_t) { return StepImages{s4(i + 1, 0), s4(i + 2, 0)}; });
                AddStep(413, bx, by, [&, i](uint32_t) { return StepImages{s4(i + 2, 0), s4(i + 2, 4)}; });
                AddStep(414, bx, by, [&, i](uint32_t) { return StepImages{s4(i + 2, 4), s4(i + 2, 0)}; });
                AddStep(432, ax, ay, [&, i](uint32_t) { return StepImages{s4(i + 2, 0), s4(i + 1, 0)}; });
                AddStep(415, ax, ay, [&, i, b_coarse](uint32_t) {
                    return StepImages{cat({s4(i + 1, 0), {b_coarse}}), {b_out[i]}};
                });
            }
        }

        for (uint32_t dir = 0; dir < 2; ++dir) {
            const auto& a_out = dir == 0 ? af : ab;
            const auto& b_out = dir == 0 ? bf : bb;
            const auto& c1_out = dir == 0 ? c1f : c1b;
            const auto& c2_out = dir == 0 ? c2f : c2b;
            const auto xy = [&, i, dir](uint32_t cur) {
                const uint32_t x = dir == 0 ? (cur ^ 1) : cur;
                return cat({f4(x, i), f4(x ^ 1, i)});
            };
            const LsfgImage* const b_here = i < B_LEVELS ? b_out[i] : nullptr;
            const LsfgImage* const c1_coarse = coarser ? c1_out[i + 1] : nullptr;
            const LsfgImage* const c2_coarse = coarser ? c2_out[i + 1] : nullptr;
            AddStep(422, ax, ay, [&, i, xy, b_here](uint32_t cur) {
                return StepImages{cat({xy(cur), {a_out[i], b_here}}), s2(i + 1, 0)};
            });
            AddStep(423, bx, by, [&, i](uint32_t) { return StepImages{s2(i + 1, 0), s2(i + 2, 0)}; });
            AddStep(424, bx, by, [&, i](uint32_t) { return StepImages{s2(i + 2, 0), s2(i + 2, 2)}; });
            AddStep(425, bx, by, [&, i](uint32_t) { return StepImages{s2(i + 2, 2), s2(i + 2, 0)}; });
            AddStep(432, ax, ay, [&, i](uint32_t) {
                return StepImages{Images{scr[i + 2][0], scr[i + 2][1], nullptr, nullptr},
                                  Images{scr[i + 1][0], scr[i + 1][1], nullptr, nullptr}};
            });
            AddStep(426, ax, ay, [&, i, c1_coarse, c2_coarse](uint32_t) {
                return StepImages{cat({s2(i + 1, 0), {c1_coarse, c2_coarse}}),
                                  {c1_out[i], c2_out[i]}};
            });
        }
    }

    AddStep(403, DivCeil(extent.width, 64), DivCeil(extent.height, 64), [&](uint32_t) {
        return StepImages{{bf[0], bb[0], c2f[0], c2b[0]}, {d1, d2}};
    });

    generate_inputs = {af[0], ab[0], bf[0], bb[0], c1f[0], c1b[0], c2f[0], c2b[0], d1, d2, ui_mask};
    if (!Pass(404)) return;

    for (const Step& step : steps) {
        if (!step.pass || step.sets[0] == VK_NULL_HANDLE || step.sets[1] == VK_NULL_HANDLE) return;
    }
    valid = true;
    LSFG4_LOGI("built at %ux%u: %u levels, %zu passes per frame, motion %ux%u, frame copied %s",
               extent.width, extent.height, levels, steps.size(), flow.width, flow.height,
               direct_capture ? "straight into history" : "through the first pass");
}

Lsfg4Chain::~Lsfg4Chain() {
    passes.clear();
    if (owner != VK_NULL_HANDLE) {
        if (descriptor_pool != VK_NULL_HANDLE) vkd.DestroyDescriptorPool(owner, descriptor_pool, nullptr);
        if (sampler_border != VK_NULL_HANDLE) vkd.DestroySampler(owner, sampler_border, nullptr);
        if (sampler_clamp != VK_NULL_HANDLE) vkd.DestroySampler(owner, sampler_clamp, nullptr);
    }
}

VkExtent2D Lsfg4Chain::FlowSize(uint32_t shift) const {
    return VkExtent2D{ShiftCeil(flow.width, shift), ShiftCeil(flow.height, shift)};
}

VkExtent2D Lsfg4Chain::FlowScaled(float factor) const {
    return VkExtent2D{
        std::max(1u, static_cast<uint32_t>(std::ceil(static_cast<float>(flow.width) * factor))),
        std::max(1u, static_cast<uint32_t>(std::ceil(static_cast<float>(flow.height) * factor))),
    };
}

LsfgImage* Lsfg4Chain::NewImage(VkExtent2D size, VkFormat format) {
    return &images.emplace_back(*device, size, format);
}

const LsfgPass* Lsfg4Chain::Pass(uint32_t id) {
    if (const auto hit = passes.find(id); hit != passes.end()) {
        return hit->second.Valid() ? &hit->second : nullptr;
    }
    const PassLayout& layout = layouts.at(id);
    const uint32_t samplers = (layout.sampler0 ? 1u : 0u) + (layout.sampler1 ? 1u : 0u);
    const LsfgPass& pass =
        passes.emplace(id, LsfgPass(*device, *shaders, id,
                                    {{layout.uniform ? 1u : 0u, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER},
                                     {samplers, VK_DESCRIPTOR_TYPE_SAMPLER},
                                     {layout.sampled, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE},
                                     {layout.storage, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE}}))
            .first->second;
    if (!pass.Valid()) {
        LSFG4_LOGE("pipeline for shader %u failed", id);
        return nullptr;
    }
    return &pass;
}

std::array<VkDescriptorSet, 2> Lsfg4Chain::AllocateSets(const LsfgPass& pass) {
    const std::vector<VkDescriptorSet> sets =
        AllocateLsfgDescriptorSets(*device, descriptor_pool, pass.SetLayout(), 2);
    if (sets.size() != 2) return {};
    return {sets[0], sets[1]};
}

void Lsfg4Chain::WriteSet(VkDescriptorSet set, const PassLayout& layout, VkBuffer buffer,
                          const StepImages& bound, uint32_t id) {
    if (bound.sampled.size() != layout.sampled || bound.storage.size() != layout.storage) {
        LSFG4_LOGE("pass %u: %zu/%zu images where the shader declares %u/%u", id,
                   bound.sampled.size(), bound.storage.size(), layout.sampled, layout.storage);
    }
    LsfgDescriptorWriter writer(set);
    if (layout.uniform) writer.AddUniformBuffer(buffer, sizeof(Lsfg4Constants));
    if (layout.sampler0) writer.AddSampler(sampler_border);
    if (layout.sampler1) writer.AddSampler(sampler_clamp);
    for (uint32_t n = 0; n < layout.sampled; ++n) {
        const LsfgImage* image = n < bound.sampled.size() ? bound.sampled[n] : nullptr;
        writer.AddSampledImage(image ? *image : *zero_sampled);
    }
    for (uint32_t n = 0; n < layout.storage; ++n) {
        const LsfgImage* image = n < bound.storage.size() ? bound.storage[n] : nullptr;
        writer.AddStorageImage(image ? *image : *zero_storage);
    }
    writer.Build(*device);
}

template <typename Bind>
void Lsfg4Chain::AddStep(uint32_t id, uint32_t groups_x, uint32_t groups_y, Bind&& bind) {
    Step step{};
    step.pass = Pass(id);
    step.groups_x = std::max(1u, groups_x);
    step.groups_y = std::max(1u, groups_y);
    if (step.pass) {
        step.sets = AllocateSets(*step.pass);
        const PassLayout& layout = layouts.at(id);
        for (uint32_t parity = 0; parity < 2; ++parity) {
            if (step.sets[parity] != VK_NULL_HANDLE) {
                WriteSet(step.sets[parity], layout, shared_constants.Handle(), bind(parity), id);
            }
        }
    }
    steps.push_back(step);
}

void Lsfg4Chain::Initialize(VkCommandBuffer cmdbuf, uint64_t frame_count) {
    // Every image starts as zeros: the first frames read history that was never written. The
    // frame copied in for this dispatch is already in place.
    const LsfgImage* const captured = &Input(frame_count);
    std::vector<VkImageMemoryBarrier> to_general;
    to_general.reserve(images.size());
    for (LsfgImage& image : images) {
        if (&image == input || &image == captured) continue;
        to_general.push_back(ToGeneral(image.Handle(), 0, VK_ACCESS_TRANSFER_WRITE_BIT,
                                       VK_IMAGE_LAYOUT_UNDEFINED));
        image.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           0, 0, nullptr, 0, nullptr, static_cast<uint32_t>(to_general.size()),
                           to_general.data());

    const VkClearColorValue zero{};
    VkImageSubresourceRange range{};
    range.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    range.levelCount = 1;
    range.layerCount = 1;
    for (LsfgImage& image : images) {
        if (&image == input || &image == captured) continue;
        vkd.CmdClearColorImage(cmdbuf, image.Handle(), VK_IMAGE_LAYOUT_GENERAL, &zero, 1, &range);
    }

    VkMemoryBarrier cleared{};
    cleared.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    cleared.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    cleared.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &cleared, 0, nullptr, 0,
                           nullptr);
    initialized = true;
}

void Lsfg4Chain::DispatchShared(VkCommandBuffer cmdbuf, uint64_t frame_count) {
    if (!valid) return;
    if (!initialized) Initialize(cmdbuf, frame_count);
    const uint32_t parity = static_cast<uint32_t>(frame_count & 1);
    const LsfgPass* bound = nullptr;
    for (const Step& step : steps) {
        if (step.pass != bound) {
            step.pass->BindPipeline(cmdbuf);
            bound = step.pass;
        }
        step.pass->BindSet(cmdbuf, step.sets[parity]);
        vkd.CmdDispatch(cmdbuf, step.groups_x, step.groups_y, 1);
        ComputeBarrier(cmdbuf);
    }
}

bool Lsfg4Chain::SetTarget(const Device& device_, size_t generation_count, size_t generation,
                           uint32_t target, VkImageView view) {
    if (!valid || target >= LSFG_MAX_TARGETS) return false;
    const size_t slot = LsfgGenerationSlot(generation_count, generation);
    if (slot >= LSFG_GENERATION_SLOTS) return false;
    Target& entry = generation_targets[slot][target];
    if (entry.view == view) return true;
    if (entry.sets[0] == VK_NULL_HANDLE) entry.sets = AllocateSets(*Pass(404));
    if (entry.sets[0] == VK_NULL_HANDLE) {
        LSFG4_LOGE("no descriptor sets for generation target %u", target);
        return false;
    }
    entry.view = view;
    for (uint32_t parity = 0; parity < 2; ++parity) {
        LsfgDescriptorWriter writer(entry.sets[parity]);
        writer.AddUniformBuffer(slot_constants[slot].Handle(), sizeof(Lsfg4Constants))
            .AddSampler(sampler_border)
            .AddSampler(sampler_clamp)
            .AddSampledImage(*frames[parity ^ 1])
            .AddSampledImage(*frames[parity]);
        for (const LsfgImage* image : generate_inputs) writer.AddSampledImage(*image);
        writer.AddStorageView(view);
        writer.Build(device_);
    }
    return true;
}

bool Lsfg4Chain::DispatchGeneration(VkCommandBuffer cmdbuf, uint64_t frame_count,
                                    size_t generation_count, size_t generation, uint32_t target,
                                    VkImage image, VkExtent2D target_extent) {
    if (!valid || target >= LSFG_MAX_TARGETS) return false;
    const size_t slot = LsfgGenerationSlot(generation_count, generation);
    if (slot >= LSFG_GENERATION_SLOTS) return false;
    const Target& entry = generation_targets[slot][target];
    const uint32_t parity = static_cast<uint32_t>(frame_count & 1);
    if (entry.sets[parity] == VK_NULL_HANDLE) return false;

    const VkImageMemoryBarrier before =
        ToGeneral(image, 0, VK_ACCESS_SHADER_WRITE_BIT, VK_IMAGE_LAYOUT_UNDEFINED);
    vkd.CmdPipelineBarrier(cmdbuf,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT |
                               VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr, 0, nullptr, 1,
                           &before);

    passes.at(404).Bind(cmdbuf, entry.sets[parity]);
    vkd.CmdDispatch(cmdbuf, DivCeil(target_extent.width, 16), DivCeil(target_extent.height, 16), 1);

    const VkImageMemoryBarrier after =
        ToGeneral(image, VK_ACCESS_SHADER_WRITE_BIT,
                  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT,
                  VK_IMAGE_LAYOUT_GENERAL);
    vkd.CmdPipelineBarrier(cmdbuf, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                               VK_PIPELINE_STAGE_TRANSFER_BIT,
                           0, 0, nullptr, 0, nullptr, 1, &after);
    return true;
}

void Lsfg4Chain::Restart() {
    initialized = false;
    for (LsfgImage& image : images) image.SetLayout(VK_IMAGE_LAYOUT_UNDEFINED);
}

void Lsfg4Chain::ForgetTargets() {
    for (auto& slot : generation_targets) {
        for (Target& entry : slot) entry.view = VK_NULL_HANDLE;
    }
}

}
