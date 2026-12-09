#include "presenter_image.h"
#include "presenter.h"
#include <cassert>
#include <cstdio>
#include <initializer_list>

int main() {
    droiddeck::SharedEyeImage image(VK_FORMAT_R8G8B8A8_SRGB, 1728, 1080);
    const auto &info = image.info;
    assert(info.format == 43 && info.flags == 8 && info.usage == 0x97);
    assert(info.extent.width == 1728 && info.extent.height == 1080 && info.extent.depth == 1);
    assert(info.samples == VK_SAMPLE_COUNT_1_BIT && info.mipLevels == 1 && info.arrayLayers == 1);
    assert(info.tiling == VK_IMAGE_TILING_OPTIMAL && info.sharingMode == VK_SHARING_MODE_EXCLUSIVE);
    const auto *external = static_cast<const VkExternalMemoryImageCreateInfo *>(info.pNext);
    assert(external->handleTypes == VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT);
    const auto *list = static_cast<const VkImageFormatListCreateInfo *>(external->pNext);
    assert(list->viewFormatCount == 2 && list->pViewFormats[0] == 43 && list->pViewFormats[1] == 37);

    droiddeck_shared_image recorded{};
    recorded.format = VK_FORMAT_B8G8R8A8_SRGB; recorded.width = 1536; recorded.height = 1440;
    recorded.flags = 0; recorded.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    recorded.mip_levels = 1; recorded.array_layers = 2;
    recorded.view_format_count = 3;
    recorded.view_formats[0] = VK_FORMAT_B8G8R8A8_SRGB;
    recorded.view_formats[1] = VK_FORMAT_B8G8R8A8_UNORM;
    recorded.view_formats[2] = VK_FORMAT_R8G8B8A8_UNORM;
    droiddeck::SharedEyeImage foreign(recorded);
    assert(foreign.info.format == VK_FORMAT_B8G8R8A8_SRGB && foreign.info.flags == 0 && foreign.info.usage == 0x5);
    assert(foreign.info.extent.width == 1536 && foreign.info.extent.height == 1440 && foreign.info.arrayLayers == 2);
    assert(foreign.info.mipLevels == 1 && foreign.info.tiling == VK_IMAGE_TILING_OPTIMAL);
    const auto *foreignExternal = static_cast<const VkExternalMemoryImageCreateInfo *>(foreign.info.pNext);
    assert(foreignExternal->handleTypes == VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT);
    const auto *foreignList = static_cast<const VkImageFormatListCreateInfo *>(foreignExternal->pNext);
    assert(foreignList->viewFormatCount == 3 && foreignList->pViewFormats[0] == 50 && foreignList->pViewFormats[1] == 44 &&
           foreignList->pViewFormats[2] == 37);
    recorded.view_format_count = 0;
    droiddeck::SharedEyeImage unlisted(recorded);
    assert(static_cast<const VkExternalMemoryImageCreateInfo *>(unlisted.info.pNext)->pNext == nullptr);

    const VkMemoryRequirements req{4096, 256, 0x6};
    VkMemoryAllocateInfo allocation{};
    droiddeck_shared_image swap = droiddeck::SharedEyeImage::Swap(VK_FORMAT_R8G8B8A8_SRGB, 64, 64);
    assert(droiddeck::ImportAllocation(swap, req, 1, 4, &allocation));
    assert(allocation.allocationSize == 4096 && allocation.memoryTypeIndex == 1);
    assert(!droiddeck::ImportAllocation(swap, req, -1, 4, &allocation));
    droiddeck_shared_image imported = recorded;
    imported.allocation_size = 8192; imported.memory_type = 2;
    allocation = {};
    assert(droiddeck::ImportAllocation(imported, req, 1, 4, &allocation));
    assert(allocation.allocationSize == 8192 && allocation.memoryTypeIndex == 2);
    imported.memory_type = 0;
    assert(!droiddeck::ImportAllocation(imported, req, 1, 4, &allocation));
    imported.memory_type = 5;
    assert(!droiddeck::ImportAllocation(imported, {4096, 256, 0xff}, 1, 4, &allocation));
    imported.memory_type = 2; imported.allocation_size = 2048;
    assert(!droiddeck::ImportAllocation(imported, req, 1, 4, &allocation));

    using std::chrono::seconds;
    assert(droiddeck::RetryDelay(seconds(0)) == seconds(1) && droiddeck::RetryDelay(seconds(1)) == seconds(2));
    assert(droiddeck::RetryDelay(seconds(4)) == seconds(8) && droiddeck::RetryDelay(seconds(8)) == seconds(8));

    const float same[2][4] = {{0, 0, 0.62f, 0.6f}, {0, 0, 0.62f, 0.6f}};
    const float sideBySide[2][4] = {{0, 0, 0.31f, 0.6f}, {0.31f, 0, 0.62f, 0.6f}};
    assert(droiddeck::EyeSourceLayer(true, 2, same, 0) == 0 && droiddeck::EyeSourceLayer(true, 2, same, 1) == 1);
    assert(droiddeck::EyeSourceLayer(true, 2, sideBySide, 1) == 0);
    assert(droiddeck::EyeSourceLayer(true, 1, same, 1) == 0);
    assert(droiddeck::EyeSourceLayer(false, 2, same, 1) == 0);

    const VkSurfaceFormatKHR choices[] = {
        {VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR},
        {VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR},
        {VK_FORMAT_B8G8R8A8_SRGB, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR},
        {VK_FORMAT_R8G8B8A8_SRGB, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR},
    };
    VkSurfaceFormatKHR selected{};
    for (VkFormat eye : {VK_FORMAT_R8G8B8A8_SRGB, VK_FORMAT_B8G8R8A8_SRGB}) {
        assert(droiddeck::EyeSurfaceFormat(eye, choices, 4, &selected));
        assert(droiddeck::SrgbEyeFormat(selected.format));
        assert(!droiddeck::EyeSurfaceFormat(eye, choices, 2, &selected));
    }
    for (VkFormat eye : {VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_B8G8R8A8_UNORM}) {
        assert(droiddeck::EyeSurfaceFormat(eye, choices, 4, &selected));
        assert(!droiddeck::SrgbEyeFormat(selected.format));
        assert(!droiddeck::EyeSurfaceFormat(eye, choices + 2, 2, &selected));
    }
    assert(!droiddeck::EyeSurfaceFormat(VK_FORMAT_R8G8B8A8_SRGB, nullptr, 0, &selected));
    const VkSurfaceFormatKHR any{VK_FORMAT_UNDEFINED, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR};
    assert(droiddeck::EyeSurfaceFormat(VK_FORMAT_R8G8B8A8_SRGB, &any, 1, &selected));
    assert(selected.format == VK_FORMAT_B8G8R8A8_SRGB);
    std::puts("PASS: shared eye imports match SteamVR, foreign images keep their recorded layout and allocation, color encoding survives presentation");
}
