// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

// SPDX-FileCopyrightText: Copyright 2025 lsfg-vk
// SPDX-License-Identifier: GPL-3.0-or-later

#include "lsfg_mipmaps.hpp"
#include "lsfg_dll.h"
#include "lsfg_shaders.hpp"

#include <algorithm>
#include <vector>

namespace lsfg {

namespace {

constexpr uint32_t DISPATCH_TILE_SHIFT = 6;

[[nodiscard]] uint32_t GroupCount(uint32_t size) {
    return (size + (1u << DISPATCH_TILE_SHIFT) - 1) >> DISPATCH_TILE_SHIFT;
}

[[nodiscard]] bool CanUseLinearHostR8(const Device& device, VkExtent2D extent) {
    const VkPhysicalDevice pd = device.PhysicalHandle();
    if (pd == VK_NULL_HANDLE || !vkd.GetPhysicalDeviceFormatProperties ||
        !vkd.GetImageSubresourceLayout) {
        return false;
    }
    VkFormatProperties fp{};
    vkd.GetPhysicalDeviceFormatProperties(pd, LSFG_FLOW_FORMAT, &fp);
    if ((fp.linearTilingFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) == 0) {
        return false;
    }
    if (vkd.GetPhysicalDeviceImageFormatProperties) {
        VkImageFormatProperties ifp{};
        if (vkd.GetPhysicalDeviceImageFormatProperties(
                pd, LSFG_FLOW_FORMAT, VK_IMAGE_TYPE_2D, VK_IMAGE_TILING_LINEAR,
                VK_IMAGE_USAGE_STORAGE_BIT, 0, &ifp) != VK_SUCCESS) {
            return false;
        }
        if (ifp.maxExtent.width < extent.width || ifp.maxExtent.height < extent.height) {
            return false;
        }
    }
    return true;
}

}

LsfgMipmaps::LsfgMipmaps(const Device& device, const LsfgShaders& shaders,
                         LsfgResources& resources, VkDescriptorPool descriptor_pool,
                         LsfgImagePair& frames_, float flow_scale, VkExtent2D flow_override,
                         bool allow_linear_host)
    : frames{&frames_} {
    pass = LsfgPass(device, shaders, LSFG_SHADER_MIPMAPS,
                    {{1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER},
                     {1, VK_DESCRIPTOR_TYPE_SAMPLER},
                     {1, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE},
                     {LSFG_MIP_LEVELS, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE}});
    if (!pass.Valid()) return;

    const VkExtent2D input_extent = (*frames)[0].Extent();
    flow_extent = VkExtent2D{
        std::max(1u, static_cast<uint32_t>(static_cast<float>(input_extent.width) * flow_scale)),
        std::max(1u, static_cast<uint32_t>(static_cast<float>(input_extent.height) * flow_scale)),
    };

    if (flow_override.width && flow_override.height) flow_extent = flow_override;

    if (allow_linear_host && CanUseLinearHostR8(device, flow_extent)) {
        bool all_ok = true;
        for (size_t s = 0; s < out_images.size() && all_ok; ++s) {
            for (size_t i = 0; i < LSFG_MIP_LEVELS; ++i) {
                const VkExtent2D level_extent{
                    std::max(1u, flow_extent.width >> i),
                    std::max(1u, flow_extent.height >> i),
                };
                out_images[s][i] =
                    LsfgImage::CreateLinearHost(device, level_extent, LSFG_FLOW_FORMAT);
                if (!out_images[s][i].Valid()) {
                    all_ok = false;
                    break;
                }
            }
        }
        if (all_ok) {
            linear_host = true;
        } else {
            for (auto& bank : out_images) {
                for (auto& img : bank) img = LsfgImage{};
            }
        }
    }

    if (!linear_host) {
        for (size_t i = 0; i < LSFG_MIP_LEVELS; ++i) {
            const VkExtent2D level_extent{
                std::max(1u, flow_extent.width >> i),
                std::max(1u, flow_extent.height >> i),
            };
            out_images[0][i] = LsfgImage(device, level_extent, LSFG_FLOW_FORMAT);
            if (!out_images[0][i].Valid()) return;
        }
    }

    const std::vector<VkDescriptorSet> sets = AllocateLsfgDescriptorSets(
        device, descriptor_pool, pass.SetLayout(),
        static_cast<uint32_t>(descriptor_sets.size()));
    if (sets.size() != descriptor_sets.size()) return;

    const VkSampler sampler = resources.GetSampler();
    const VkBuffer buffer = resources.GetBuffer();

    for (size_t i = 0; i < descriptor_sets.size(); ++i) {
        descriptor_sets[i] = sets[i];
        LsfgDescriptorWriter(descriptor_sets[i])
            .AddUniformBuffer(buffer, LsfgResources::BufferSize())
            .AddSampler(sampler)
            .AddSampledImage((*frames)[i])
            .AddStorageImages(out_images[linear_host ? i : 0])
            .Build(device);
    }
}

void LsfgMipmaps::Dispatch(VkCommandBuffer cmdbuf, uint64_t frame_count) {
    const size_t slot = frame_count % descriptor_sets.size();

    LsfgBarriers(cmdbuf)
        .WriteToRead((*frames)[slot])
        .ReadToWriteAll(out_images[linear_host ? slot : 0])
        .Build();

    pass.Bind(cmdbuf, descriptor_sets[slot]);
    vkd.CmdDispatch(cmdbuf, GroupCount(flow_extent.width), GroupCount(flow_extent.height), 1);
}

}
