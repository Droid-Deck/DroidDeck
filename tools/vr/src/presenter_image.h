#pragma once
#include <vulkan/vulkan_core.h>
#include <algorithm>
#include "shared_image_table.h"

namespace droiddeck {

inline VkFormat AlternateEyeFormat(VkFormat format) {
    switch (format) {
    case VK_FORMAT_R8G8B8A8_SRGB: return VK_FORMAT_R8G8B8A8_UNORM;
    case VK_FORMAT_R8G8B8A8_UNORM: return VK_FORMAT_R8G8B8A8_SRGB;
    case VK_FORMAT_B8G8R8A8_SRGB: return VK_FORMAT_B8G8R8A8_UNORM;
    case VK_FORMAT_B8G8R8A8_UNORM: return VK_FORMAT_B8G8R8A8_SRGB;
    default: return format;
    }
}

inline bool SrgbEyeFormat(VkFormat format) {
    return format == VK_FORMAT_R8G8B8A8_SRGB || format == VK_FORMAT_B8G8R8A8_SRGB;
}

struct SharedEyeImage {
    static constexpr VkImageUsageFlags kUsage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                                                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                                                VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT;
    VkFormat formats[DROIDDECK_SHARED_IMAGE_VIEW_FORMATS];
    VkImageFormatListCreateInfo list;
    VkExternalMemoryImageCreateInfo external;
    VkImageCreateInfo info;

    SharedEyeImage(VkFormat format, uint32_t width, uint32_t height)
        : SharedEyeImage(Swap(format, width, height)) {}

    explicit SharedEyeImage(const droiddeck_shared_image &image)
        : formats{},
          list{VK_STRUCTURE_TYPE_IMAGE_FORMAT_LIST_CREATE_INFO, nullptr,
               std::min<uint32_t>(image.view_format_count, DROIDDECK_SHARED_IMAGE_VIEW_FORMATS), formats},
          external{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, list.viewFormatCount ? &list : nullptr,
                   VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT},
          info{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &external, image.flags, VK_IMAGE_TYPE_2D,
               (VkFormat)image.format, {image.width, image.height, 1}, std::max<uint32_t>(image.mip_levels, 1),
               std::max<uint32_t>(image.array_layers, 1), VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL, image.usage,
               VK_SHARING_MODE_EXCLUSIVE, 0, nullptr, VK_IMAGE_LAYOUT_UNDEFINED} {
        for (uint32_t i = 0; i < list.viewFormatCount; i++) formats[i] = (VkFormat)image.view_formats[i];
    }
    SharedEyeImage(const SharedEyeImage &) = delete;
    SharedEyeImage &operator=(const SharedEyeImage &) = delete;

    static droiddeck_shared_image Swap(VkFormat format, uint32_t width, uint32_t height) {
        droiddeck_shared_image image{};
        image.format = format; image.width = width; image.height = height;
        image.flags = VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT; image.usage = kUsage;
        image.mip_levels = image.array_layers = 1;
        image.view_formats[0] = format;
        image.view_formats[1] = AlternateEyeFormat(format);
        image.view_format_count = image.view_formats[0] == image.view_formats[1] ? 1u : 2u;
        return image;
    }
};

inline bool ImportAllocation(const droiddeck_shared_image &image, const VkMemoryRequirements &req, int fallbackType,
                             uint32_t typeCount, VkMemoryAllocateInfo *out) {
    if (!image.allocation_size) {
        if (fallbackType < 0) return false;
        out->allocationSize = req.size;
        out->memoryTypeIndex = (uint32_t)fallbackType;
        return true;
    }
    if (image.memory_type >= typeCount || !(req.memoryTypeBits & (1u << image.memory_type)) || image.allocation_size < req.size)
        return false;
    out->allocationSize = image.allocation_size;
    out->memoryTypeIndex = image.memory_type;
    return true;
}

inline uint32_t EyeSourceLayer(bool sharedTexture, uint32_t layers, const float (&bounds)[2][4], int eye) {
    if (!sharedTexture || layers < 2) return 0;
    for (int i = 0; i < 4; i++)
        if (bounds[0][i] != bounds[1][i]) return 0;
    return (uint32_t)eye;
}

inline bool EyeSurfaceFormat(VkFormat eye, const VkSurfaceFormatKHR *formats, uint32_t count, VkSurfaceFormatKHR *out) {
    const bool srgb = SrgbEyeFormat(eye);
    if (count == 1 && formats[0].format == VK_FORMAT_UNDEFINED) {
        *out = {srgb ? VK_FORMAT_B8G8R8A8_SRGB : VK_FORMAT_B8G8R8A8_UNORM, formats[0].colorSpace};
        return out->colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
    }
    for (uint32_t i = 0; i < count; i++) {
        const auto &f = formats[i];
        if (f.colorSpace != VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) continue;
        if (srgb ? SrgbEyeFormat(f.format) :
                   f.format == VK_FORMAT_R8G8B8A8_UNORM || f.format == VK_FORMAT_B8G8R8A8_UNORM) {
            *out = f;
            return true;
        }
    }
    return false;
}

}
