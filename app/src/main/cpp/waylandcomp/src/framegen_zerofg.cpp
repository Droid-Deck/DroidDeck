#include "framegen_zerofg.h"
#include "sc_layer.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <memory>

#include <android/log.h>
#include <sys/system_properties.h>
#include <cstring>

/* TEST ONLY (#3611 build, never in a DroidDeck PR): make Auto fail on purpose to watch the Compat fallback on device. */
static bool test_fail_auto(const char *where) {
    char prop[PROP_VALUE_MAX] = {0};
    __system_property_get("debug.droiddeck.zfg_fail_auto", prop);
    return std::strcmp(prop, where) == 0;
}
#include <zerofg/zerofg.h>

#define ZFG_LOG(...) __android_log_print(ANDROID_LOG_INFO, "DroidDeckWayland", "ZeroFG: " __VA_ARGS__)
#define ZFG_ERR(...) __android_log_print(ANDROID_LOG_ERROR, "DroidDeckWayland", "ZeroFG: " __VA_ARGS__)

namespace {
PFN_vkGetInstanceProcAddr g_gipa = nullptr;
PFN_vkGetDeviceProcAddr g_gdpa = nullptr;
VkInstance g_instance = VK_NULL_HANDLE;
VkPhysicalDevice g_physical = VK_NULL_HANDLE;
VkDevice g_device = VK_NULL_HANDLE;
uint32_t g_api_version = VK_API_VERSION_1_0;
bool g_synchronization2 = false, g_extended_formats = false;
bool g_ready = false, g_supported = false, g_failed = false;
char g_reason[160] = "device has not been checked";

PFN_vkGetPhysicalDeviceMemoryProperties g_GetPhysicalDeviceMemoryProperties = nullptr;
PFN_vkGetPhysicalDeviceFormatProperties g_GetPhysicalDeviceFormatProperties = nullptr;
PFN_vkCreateImage g_CreateImage = nullptr;
PFN_vkDestroyImage g_DestroyImage = nullptr;
PFN_vkCreateImageView g_CreateImageView = nullptr;
PFN_vkDestroyImageView g_DestroyImageView = nullptr;
PFN_vkGetImageMemoryRequirements g_GetImageMemoryRequirements = nullptr;
PFN_vkAllocateMemory g_AllocateMemory = nullptr;
PFN_vkFreeMemory g_FreeMemory = nullptr;
PFN_vkBindImageMemory g_BindImageMemory = nullptr;
PFN_vkCmdPipelineBarrier g_CmdPipelineBarrier = nullptr;
PFN_vkCmdCopyImage g_CmdCopyImage = nullptr;
PFN_vkDeviceWaitIdle g_DeviceWaitIdle = nullptr;
VkPhysicalDeviceMemoryProperties g_memory_properties{};

std::unique_ptr<zerofg::Interpolator> g_interpolator;
zerofg::CreateInfo g_create_info{};  // what the live engine was created with, to recreate it on Compat
VkImage g_history = VK_NULL_HANDLE;
VkImageView g_history_view = VK_NULL_HANDLE;
VkDeviceMemory g_history_memory = VK_NULL_HANDLE;
uint32_t g_width = 0, g_height = 0;
VkFormat g_format = VK_FORMAT_UNDEFINED;
bool g_history_layout_defined = false, g_history_valid = false;
uint64_t g_history_sequence = 0;
bool g_history_recorded_pending = false;
uint64_t g_history_recorded_sequence = 0;
std::array<bool, 4> g_fallback_outputs{};
VkImage g_current = VK_NULL_HANDLE;
VkImageView g_current_view = VK_NULL_HANDLE;
uint64_t g_current_sequence = 0;
bool g_pair_pending = false;
// The interpolator keeps per-pair work and the prepared Real by sequence. A pass dropped after recording
// Interpolate never ran on the GPU, so the next pair's A gets a fresh identity no record has seen: nothing the
// dropped pass would have prepared is reused, nor its flow start. The identity is stable for the whole pair, so
// its phases still share their work (and ReallyZero sees one pair, not a first picture per phase).
bool g_interpolate_uncommitted = false;
bool g_record_stale = false;
uint64_t g_pair_anonymous = 0;  // the recovery pair's A identity, 0 for an ordinary pair
uint64_t g_anonymous_count = 0;
constexpr uint64_t kAnonymousSequence = 1ull << 63;  // above any frame sequence the compositor hands out

// Pacing. The compositor presents a pair's generated frames and its real frame back to back in FIFO,
// so they reach the panel on consecutive refreshes right after the tick that drew them.
constexpr uint64_t kBreakNs = 250000000ull;
constexpr size_t kIntervalWindow = 8;
constexpr size_t kMinIntervals = 4;
constexpr double kSlotTolerance = 0.15;
uint32_t g_multiplier = 2;
float g_refresh_hz = 0.0f;
bool g_layer_timing = false;
// The phases the pacer chose for this pair (count 0: none, the timing above decides).
std::array<float, 4> g_external_phases{};
uint32_t g_external_count = 0;
uint64_t g_last_sequence = 0;
uint64_t g_last_issue_ns = 0;
uint64_t g_pair_interval_ns = 0;
uint32_t g_prev_count = 0, g_pair_count = 0;
std::array<uint64_t, kIntervalWindow> g_intervals{};
size_t g_interval_count = 0, g_interval_next = 0;

uint64_t now_ns() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count());
}

void reset_pacing() {
    g_last_issue_ns = 0;
    g_pair_interval_ns = 0;
    g_prev_count = g_pair_count = 0;
    g_interval_count = g_interval_next = 0;
}

uint64_t period_ns() {
    return g_refresh_hz > 1.0f ? static_cast<uint64_t>(1e9 / static_cast<double>(g_refresh_hz)) : 0;
}

uint64_t typical_interval_ns() {
    if (g_interval_count < kMinIntervals) return 0;
    std::array<uint64_t, kIntervalWindow> sorted = g_intervals;
    std::sort(sorted.begin(), sorted.begin() + g_interval_count);
    return sorted[g_interval_count / 2];
}

void note_sequence(uint64_t sequence) {
    if (sequence == g_last_sequence) return;
    const uint64_t now = now_ns();
    if (sequence < g_last_sequence) {
        // The frame counter changed source (game frames vs compositor scenes): no pair across it.
        g_history_valid = false;
        g_history_sequence = 0;
        reset_pacing();
    } else if (g_last_issue_ns && now > g_last_issue_ns) {
        const uint64_t interval = now - g_last_issue_ns;
        if (interval > kBreakNs) {
            reset_pacing();
        } else {
            g_pair_interval_ns = interval;
            g_intervals[g_interval_next] = interval;
            g_interval_next = (g_interval_next + 1) % kIntervalWindow;
            g_interval_count = std::min(g_interval_count + 1, kIntervalWindow);
        }
    }
    g_last_sequence = sequence;
    g_last_issue_ns = now;
}

// Generated frames a pair can show without its presents queueing past the next game frame:
// one refresh each, the real frame one more, all inside the game's typical frame interval.
uint32_t pair_capacity(uint32_t wanted) {
    const uint64_t period = period_ns();
    const uint64_t typical = typical_interval_ns();
    if (!period || !typical) return wanted;
    const double slots = std::floor(static_cast<double>(typical) / static_cast<double>(period) + kSlotTolerance);
    return slots < 2.0 ? 0u : std::min<uint32_t>(wanted, static_cast<uint32_t>(slots) - 1u);
}

// The scene layer (sc_layer.c) shows a group of [count] generated frames and then B, frame k of the group
// max(k, round(k * gap / (count + 1))) refreshes after the first, a group every game frame interval.
float layer_phase(uint32_t index, uint32_t count, uint64_t period) {
    const float even = static_cast<float>(index + 1) / static_cast<float>(count + 1);
    int64_t cadence_gap = 0;
    int cadence_frames = 0;
    sc_layer_cadence_info(&cadence_gap, &cadence_frames);
    const uint64_t gap = cadence_gap > 0 ? static_cast<uint64_t>(cadence_gap) : typical_interval_ns();
    const uint32_t group_frames = cadence_frames > static_cast<int>(count)
        ? static_cast<uint32_t>(cadence_frames) : count + 1;
    if (!gap) return even;
    const int64_t slots = static_cast<int64_t>((gap + period / 2) / period);
    if (slots < static_cast<int64_t>(group_frames)) return even;
    const auto step = [&](uint32_t k) {
        const int64_t s = static_cast<int64_t>((static_cast<uint64_t>(k) * gap / group_frames + period / 2) / period);
        return std::max<int64_t>(s, k);
    };
    const double phase = static_cast<double>(step(index) - step(count) + slots) / static_cast<double>(slots);
    return static_cast<float>(std::clamp(phase, 0.05, 0.95));
}

// FIFO presents the generated group and B back-to-back; phase uses the measured real-frame span.
float pair_phase(uint32_t index, uint32_t count) {
    if (g_external_count == count && index < count) return std::clamp(g_external_phases[index], 0.01f, 0.99f);
    const float even = static_cast<float>(index + 1) / static_cast<float>(count + 1);
    const uint64_t period = period_ns();
    if (!period) return even;
    if (g_layer_timing) return layer_phase(index, count, period);
    if (!g_pair_interval_ns) return even;
    const double span = static_cast<double>(g_pair_interval_ns) +
        (static_cast<double>(count) - static_cast<double>(g_prev_count)) * static_cast<double>(period);
    if (span <= static_cast<double>(period) * (count + 1)) return even;
    const double phase = 1.0 - static_cast<double>(count - index) * static_cast<double>(period) / span;
    return static_cast<float>(std::clamp(phase, 0.05, 0.95));
}

void load_device_functions() {
    if (g_gipa && g_instance) {
        g_GetPhysicalDeviceMemoryProperties =
            reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties>(
                g_gipa(g_instance, "vkGetPhysicalDeviceMemoryProperties"));
        g_GetPhysicalDeviceFormatProperties =
            reinterpret_cast<PFN_vkGetPhysicalDeviceFormatProperties>(
                g_gipa(g_instance, "vkGetPhysicalDeviceFormatProperties"));
    }
    if (!g_gdpa || !g_device) return;
#define LOAD(name) g_##name = reinterpret_cast<PFN_vk##name>(g_gdpa(g_device, "vk" #name))
    LOAD(CreateImage);
    LOAD(DestroyImage);
    LOAD(CreateImageView);
    LOAD(DestroyImageView);
    LOAD(GetImageMemoryRequirements);
    LOAD(AllocateMemory);
    LOAD(FreeMemory);
    LOAD(BindImageMemory);
    LOAD(CmdPipelineBarrier);
    LOAD(CmdCopyImage);
    LOAD(DeviceWaitIdle);
#undef LOAD
}

void clear_history_state() {
    g_history_valid = false;
    g_history_sequence = 0;
    g_pair_pending = false;
    g_current = VK_NULL_HANDLE;
    g_current_view = VK_NULL_HANDLE;
    g_current_sequence = 0;
}

void destroy_history() {
    if (g_device) {
        if (g_history_view && g_DestroyImageView) g_DestroyImageView(g_device, g_history_view, nullptr);
        if (g_history && g_DestroyImage) g_DestroyImage(g_device, g_history, nullptr);
        if (g_history_memory && g_FreeMemory) g_FreeMemory(g_device, g_history_memory, nullptr);
    }
    g_history = VK_NULL_HANDLE;
    g_history_view = VK_NULL_HANDLE;
    g_history_memory = VK_NULL_HANDLE;
    g_width = g_height = 0;
    g_format = VK_FORMAT_UNDEFINED;
    g_history_layout_defined = false;
    clear_history_state();
}

uint32_t find_memory_type(uint32_t bits) {
    uint32_t fallback = UINT32_MAX;
    for (uint32_t i = 0; i < g_memory_properties.memoryTypeCount; ++i) {
        if ((bits & (1u << i)) == 0) continue;
        const auto flags = g_memory_properties.memoryTypes[i].propertyFlags;
        if (flags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) return i;
        if (fallback == UINT32_MAX) fallback = i;
    }
    return fallback;
}

bool make_history(uint32_t width, uint32_t height, VkFormat format) {
    if (!g_CreateImage || !g_GetImageMemoryRequirements || !g_AllocateMemory ||
        !g_BindImageMemory || !g_CreateImageView || !g_GetPhysicalDeviceMemoryProperties) {
        std::snprintf(g_reason, sizeof(g_reason), "Vulkan image functions unavailable");
        return false;
    }
    VkImageCreateInfo image_info{};
    image_info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    image_info.imageType = VK_IMAGE_TYPE_2D;
    image_info.format = format;
    image_info.extent = {width, height, 1};
    image_info.mipLevels = 1;
    image_info.arrayLayers = 1;
    image_info.samples = VK_SAMPLE_COUNT_1_BIT;
    image_info.tiling = VK_IMAGE_TILING_OPTIMAL;
    image_info.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    image_info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    image_info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (g_CreateImage(g_device, &image_info, nullptr, &g_history) != VK_SUCCESS) {
        std::snprintf(g_reason, sizeof(g_reason), "could not create temporal history image");
        return false;
    }

    VkMemoryRequirements requirements{};
    g_GetImageMemoryRequirements(g_device, g_history, &requirements);
    const uint32_t memory_index = find_memory_type(requirements.memoryTypeBits);
    if (memory_index == UINT32_MAX) {
        std::snprintf(g_reason, sizeof(g_reason), "no compatible memory for temporal history");
        destroy_history();
        return false;
    }
    VkMemoryAllocateInfo allocation{};
    allocation.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    allocation.allocationSize = requirements.size;
    allocation.memoryTypeIndex = memory_index;
    if (g_AllocateMemory(g_device, &allocation, nullptr, &g_history_memory) != VK_SUCCESS ||
        g_BindImageMemory(g_device, g_history, g_history_memory, 0) != VK_SUCCESS) {
        std::snprintf(g_reason, sizeof(g_reason), "could not allocate temporal history memory");
        destroy_history();
        return false;
    }

    VkImageViewCreateInfo view_info{};
    view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    view_info.image = g_history;
    view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
    view_info.format = format;
    view_info.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (g_CreateImageView(g_device, &view_info, nullptr, &g_history_view) != VK_SUCCESS) {
        std::snprintf(g_reason, sizeof(g_reason), "could not create temporal history view");
        destroy_history();
        return false;
    }
    g_width = width;
    g_height = height;
    g_format = format;
    g_history_layout_defined = false;
    g_history_recorded_pending = false;
    g_history_recorded_sequence = 0;
    clear_history_state();
    return true;
}

void copy_current_to_history(VkCommandBuffer cmd, VkImage source,
                             uint32_t width, uint32_t height, uint64_t sequence) {
    if (!g_history || !source || !g_CmdPipelineBarrier || !g_CmdCopyImage) return;
    VkImageMemoryBarrier before{};
    before.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    const bool layout_defined = g_history_layout_defined || g_history_recorded_pending;
    before.srcAccessMask = layout_defined ? VK_ACCESS_SHADER_READ_BIT : 0;
    before.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    before.oldLayout = layout_defined ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED;
    before.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    before.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    before.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    before.image = g_history;
    before.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    g_CmdPipelineBarrier(cmd,
        layout_defined ? VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 1, &before);

    VkImageCopy region{};
    region.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.extent = {width, height, 1};
    g_CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_GENERAL, g_history, VK_IMAGE_LAYOUT_GENERAL, 1, &region);

    VkImageMemoryBarrier after{};
    after.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    after.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    after.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    after.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    after.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    after.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    after.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    after.image = g_history;
    after.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    g_CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &after);
    g_history_recorded_pending = true;
    g_history_recorded_sequence = sequence;
    g_pair_pending = false;
}

void copy_current_to_output(VkCommandBuffer cmd, VkImage output, uint32_t width, uint32_t height) {
    if (!g_current || !output || !g_CmdPipelineBarrier || !g_CmdCopyImage) return;
    VkImageMemoryBarrier before{};
    before.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    before.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    before.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    before.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    before.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    before.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    before.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    before.image = output;
    before.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    g_CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &before);
    VkImageCopy region{};
    region.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.extent = {width, height, 1};
    g_CmdCopyImage(cmd, g_current, VK_IMAGE_LAYOUT_GENERAL,
                   output, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
    VkImageMemoryBarrier after{};
    after.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    after.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    after.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT;
    after.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    after.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    after.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    after.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    after.image = output;
    after.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    g_CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                         0, 0, nullptr, 0, nullptr, 1, &after);
}
}  // namespace

extern "C" {
void zfg_device_ready(PFN_vkGetInstanceProcAddr gipa, VkInstance instance,
                      VkPhysicalDevice physical_device, VkDevice device,
                      uint32_t api_version, int synchronization2_enabled,
                      int extended_storage_formats_enabled) {
    g_gipa = gipa;
    g_instance = instance;
    g_physical = physical_device;
    g_device = device;
    g_api_version = api_version;
    g_synchronization2 = synchronization2_enabled != 0;
    g_extended_formats = extended_storage_formats_enabled != 0;
    g_gdpa = g_gipa && g_instance
        ? reinterpret_cast<PFN_vkGetDeviceProcAddr>(g_gipa(g_instance, "vkGetDeviceProcAddr"))
        : nullptr;
    load_device_functions();
    if (g_GetPhysicalDeviceMemoryProperties && g_physical)
        g_GetPhysicalDeviceMemoryProperties(g_physical, &g_memory_properties);
    g_ready = g_device != VK_NULL_HANDLE;
    g_supported = g_ready && g_api_version >= VK_API_VERSION_1_3 &&
                  g_synchronization2 && g_extended_formats;
    g_failed = false;
    std::snprintf(g_reason, sizeof(g_reason), "%s", g_supported ? "available" :
        "requires Vulkan 1.3, synchronization2 and shaderStorageImageExtendedFormats");
}

void zfg_device_lost(void) {
    g_interpolator.reset();
    destroy_history();
    g_gipa = nullptr; g_gdpa = nullptr;
    g_instance = VK_NULL_HANDLE; g_physical = VK_NULL_HANDLE; g_device = VK_NULL_HANDLE;
    g_ready = g_supported = g_failed = false;
    g_synchronization2 = g_extended_formats = false;
    g_api_version = VK_API_VERSION_1_0;
    g_GetPhysicalDeviceMemoryProperties = nullptr;
    g_GetPhysicalDeviceFormatProperties = nullptr;
    g_CreateImage = nullptr; g_DestroyImage = nullptr;
    g_CreateImageView = nullptr; g_DestroyImageView = nullptr;
    g_GetImageMemoryRequirements = nullptr; g_AllocateMemory = nullptr;
    g_FreeMemory = nullptr; g_BindImageMemory = nullptr;
    g_CmdPipelineBarrier = nullptr; g_CmdCopyImage = nullptr; g_DeviceWaitIdle = nullptr;
    g_memory_properties = {};
    std::snprintf(g_reason, sizeof(g_reason), "device lost");
}

int zfg_caps_ok(void) { return g_supported ? 1 : 0; }
const char *zfg_caps_reason(void) { return g_reason; }

int zfg_start(void) {
    if (!g_supported || !g_ready) return 0;
    if (g_interpolator) return 1;
    zerofg::CreateInfo info{};
    info.vulkan.instance = g_instance;
    info.vulkan.physical_device = g_physical;
    info.vulkan.device = g_device;
    info.vulkan.get_instance_proc_addr = g_gipa;
    info.mode = zerofg::Mode::kReallyZero;
    info.backend = zerofg::Backend::kAuto;
    info.frame_context_count = 4;
    info.capabilities.effective_api_version = g_api_version;
    info.capabilities.synchronization2_enabled = g_synchronization2;
    info.capabilities.shader_storage_image_extended_formats_enabled = g_extended_formats;
    /* Auto resolves to Modern, whose subgroup reductions need the device's subgroup facts (core since Vulkan 1.1/1.3). */
    auto properties2 = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties2>(
        g_gipa(g_instance, "vkGetPhysicalDeviceProperties2"));
    if (properties2) {
        VkPhysicalDeviceVulkan13Properties v13{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_PROPERTIES};
        VkPhysicalDeviceSubgroupProperties subgroup{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES};
        subgroup.pNext = &v13;
        VkPhysicalDeviceProperties2 props{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
        props.pNext = &subgroup;
        properties2(g_physical, &props);
        info.capabilities.subgroup_size = subgroup.subgroupSize;
        info.capabilities.subgroup_supported_stages = subgroup.supportedStages;
        info.capabilities.subgroup_supported_operations = subgroup.supportedOperations;
        info.capabilities.subgroup_min_size = v13.minSubgroupSize;
        info.capabilities.subgroup_max_size = v13.maxSubgroupSize;
    }
    zerofg::Status status = zerofg::Status::kSuccess;
    g_interpolator = zerofg::Interpolator::Create(info, &status);
    if (test_fail_auto("create")) {
        ZFG_ERR("TEST: Auto creation forced to fail (debug.droiddeck.zfg_fail_auto=create)");
        g_interpolator.reset();
        status = zerofg::Status::kUnsupported;
    }
    if (!g_interpolator) {
        /* ZeroFG's contract: if Auto fails, try once more on Compat, the portable form that uses no optional feature. */
        ZFG_ERR("interpolator creation on Auto failed (%d); retrying on Compat", (int)status);
        info.backend = zerofg::Backend::kCompat;
        g_interpolator = zerofg::Interpolator::Create(info, &status);
    }
    if (!g_interpolator) {
        std::snprintf(g_reason, sizeof(g_reason), "interpolator creation failed (%d)", (int)status);
        g_failed = true;
        ZFG_ERR("%s", g_reason);
        return 0;
    }
    g_create_info = info;
    g_failed = false;
    if (info.backend == zerofg::Backend::kCompat) {
        ZFG_LOG("ReallyZero engine ready: Compat (fallback after Auto failed)");
        return 1;
    }
    /* The pinned ZeroFG resolves Auto to Modern and picks ReallyZero's patch pass from these facts
     * (src/df/df_context.cc): quad shuffle (q8), else subgroup arithmetic (sg), else workgroup (wg, Compat's form). */
    const zerofg::Capabilities &caps = info.capabilities;
    const bool compute = (caps.subgroup_supported_stages & VK_SHADER_STAGE_COMPUTE_BIT) != 0;
    const bool quad = compute && caps.subgroup_size >= 8 && (caps.subgroup_min_size == 0 || caps.subgroup_min_size >= 8) &&
                      (caps.subgroup_supported_operations & VK_SUBGROUP_FEATURE_SHUFFLE_BIT) != 0;
    const bool sg = compute && caps.subgroup_size >= 64 && (caps.subgroup_min_size == 0 || caps.subgroup_min_size >= 64) &&
                    (caps.subgroup_supported_operations & VK_SUBGROUP_FEATURE_ARITHMETIC_BIT) != 0;
    ZFG_LOG("ReallyZero engine ready: Auto -> Modern, patch pass %s (subgroup %u, min %u, ops 0x%x, compute %s)",
            quad ? "q8 (quad shuffle)" : sg ? "sg (subgroup arithmetic)" : "wg (workgroup, as Compat)",
            caps.subgroup_size, caps.subgroup_min_size, (unsigned)caps.subgroup_supported_operations,
            compute ? "yes" : "no");
    return 1;
}

void zfg_stop(void) {
    g_interpolator.reset();
    destroy_history();
    reset_pacing();
    g_last_sequence = 0;
    g_failed = false;
}
int zfg_unavailable(void) { return g_failed || !g_interpolator ? 1 : 0; }

int zfg_format_ok(VkFormat format) {
    if (!g_supported || !g_GetPhysicalDeviceFormatProperties || format == VK_FORMAT_UNDEFINED) return 0;
    VkFormatProperties input{};
    g_GetPhysicalDeviceFormatProperties(g_physical, format, &input);
    const VkFormatFeatureFlags sampled =
        VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
    if ((input.optimalTilingFeatures & sampled) != sampled) return 0;
    if (format == VK_FORMAT_A2B10G10R10_UNORM_PACK32)
        return (input.optimalTilingFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
    VkFormatProperties internal{};
    g_GetPhysicalDeviceFormatProperties(g_physical, VK_FORMAT_A2B10G10R10_UNORM_PACK32, &internal);
    const VkFormatFeatureFlags needed = VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;
    return (input.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_DST_BIT) != 0 &&
           (internal.optimalTilingFeatures & needed) == needed;
}

int zfg_prepare(uint32_t width, uint32_t height, VkFormat format) {
    if (!g_interpolator || g_failed || !width || !height) return 0;
    if (!zfg_format_ok(format)) {
        std::snprintf(g_reason, sizeof(g_reason), "unsupported input/output format %d", (int)format);
        g_failed = true;
        ZFG_ERR("%s", g_reason);
        return 0;
    }
    if (g_width == width && g_height == height && g_format == format && g_history) return 1;
    // ReallyZero's Resize accepts 64..16384 per side: refuse this frame only, before touching the
    // engine's state, so a supported size later still generates.
    if (width < 64 || height < 64 || width > 16384 || height > 16384) return 0;
    if (g_DeviceWaitIdle) g_DeviceWaitIdle(g_device);
    destroy_history();
    zerofg::Status resized = g_interpolator->Resize(width, height, format, format);
    if (g_create_info.backend == zerofg::Backend::kAuto && test_fail_auto("resize")) {
        ZFG_ERR("TEST: Auto resize forced to fail (debug.droiddeck.zfg_fail_auto=resize)");
        resized = zerofg::Status::kVulkanError;
    }
    if (resized != zerofg::Status::kSuccess && g_create_info.backend == zerofg::Backend::kAuto) {
        /* Same contract as at creation: a Resize that fails on Auto gets one more try on a Compat engine. */
        ZFG_ERR("resize on Auto failed (%d); recreating the engine on Compat", (int)resized);
        g_interpolator.reset();
        g_create_info.backend = zerofg::Backend::kCompat;
        zerofg::Status status = zerofg::Status::kSuccess;
        g_interpolator = zerofg::Interpolator::Create(g_create_info, &status);
        resized = g_interpolator ? g_interpolator->Resize(width, height, format, format) : status;
        if (resized == zerofg::Status::kSuccess) ZFG_LOG("ReallyZero engine on Compat (fallback after Auto's resize failed)");
    }
    if (resized != zerofg::Status::kSuccess) {
        std::snprintf(g_reason, sizeof(g_reason), "resize failed (%d)", (int)resized);
        g_failed = true;
        ZFG_ERR("%s", g_reason);
        return 0;
    }
    if (!make_history(width, height, format)) {
        g_failed = true;
        ZFG_ERR("%s", g_reason);
        return 0;
    }
    ZFG_LOG("prepared %ux%u format %d", width, height, (int)format);
    return 1;
}

void zfg_configure(uint32_t multiplier, float refresh_hz) {
    g_multiplier = std::clamp<uint32_t>(multiplier, 2, 4);
    g_refresh_hz = refresh_hz > 1.0f ? refresh_hz : 0.0f;
}

void zfg_set_layer_timing(int layer) { g_layer_timing = layer != 0; }

void zfg_set_phases(const float *phases, uint32_t count) {
    g_external_count = phases ? std::min<uint32_t>(count, static_cast<uint32_t>(g_external_phases.size())) : 0;
    for (uint32_t i = 0; i < g_external_count; i++) g_external_phases[i] = phases[i];
}

float zfg_phase(uint32_t index, uint32_t count) { return pair_phase(index, count); }

uint32_t zfg_plan(uint32_t capacity, uint64_t sequence) {
    if (!g_interpolator || g_failed) return 0;
    note_sequence(sequence);
    if (!g_history_valid || sequence <= g_history_sequence || !g_pair_interval_ns) return 0;
    return pair_capacity(std::min<uint32_t>({capacity, 3u, g_multiplier - 1}));
}

void zfg_telemetry(float *generated, float *source_rate) {
    const uint64_t typical = typical_interval_ns();
    *generated = static_cast<float>(g_pair_count);
    *source_rate = typical ? static_cast<float>(1e9 / static_cast<double>(typical)) : 0.0f;
}

void zfg_process(VkCommandBuffer cmd, VkImage source, VkImageView source_view,
                 uint32_t width, uint32_t height, VkFormat format,
                 uint64_t sequence, uint32_t generations) {
    g_pair_pending = false;
    g_fallback_outputs.fill(false);
    if (!g_interpolator || g_failed || !source || !g_history ||
        format != g_format || width != g_width || height != g_height) return;
    if (sequence > g_history_sequence) {
        g_prev_count = g_pair_count;
        g_pair_count = generations;
    }
    if (generations == 0 || !g_history_valid || sequence <= g_history_sequence) {
        copy_current_to_history(cmd, source, width, height, sequence);
        return;
    }
    if (!source_view) return;
    g_current = source;
    g_current_view = source_view;
    g_current_sequence = sequence;
    g_pair_pending = true;
    g_pair_anonymous = g_record_stale ? (kAnonymousSequence | ++g_anonymous_count) : 0;
    g_record_stale = false;
}

void zfg_generate(VkCommandBuffer cmd, uint32_t index, uint32_t count,
                  VkImage output, VkImageView output_view, uint32_t width, uint32_t height) {
    if (!g_pair_pending || !g_interpolator || !g_history_valid || index >= count || !output || !output_view) return;
    const float phase = pair_phase(index, count);
    zerofg::Image previous{};
    previous.image = g_history; previous.view = g_history_view;
    previous.layout = VK_IMAGE_LAYOUT_GENERAL; previous.format = g_format;
    previous.width = g_width; previous.height = g_height;
    previous.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    previous.sequence = g_history_sequence;
    zerofg::Image current{};
    current.image = g_current; current.view = g_current_view;
    current.layout = VK_IMAGE_LAYOUT_GENERAL; current.format = g_format;
    current.width = g_width; current.height = g_height;
    current.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    current.sequence = g_current_sequence;
    zerofg::Image result{};
    result.image = output; result.view = output_view;
    result.layout = VK_IMAGE_LAYOUT_GENERAL; result.format = g_format;
    result.width = width; result.height = height;
    result.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                   VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    if (g_pair_anonymous) previous.sequence = g_pair_anonymous;
    g_interpolate_uncommitted = true;

    const zerofg::Status status =
        g_interpolator->Interpolate(cmd, index, previous, current, phase, result);
    if (status != zerofg::Status::kSuccess) {
        ZFG_ERR("interpolation status %d; copying the real frame as fallback", (int)status);
        g_fallback_outputs[index] = true;
        copy_current_to_output(cmd, output, width, height);
    }
    if (index + 1 >= count) {
        copy_current_to_history(cmd, g_current, width, height, g_current_sequence);
        g_pair_pending = false;
    }
}

void zfg_commit_history_update(void) {
    g_interpolate_uncommitted = false;
    if (!g_history_recorded_pending) return;
    g_history_layout_defined = true;
    g_history_valid = true;
    g_history_sequence = g_history_recorded_sequence;
    g_history_recorded_pending = false;
}

void zfg_discard_history_update(void) {
    g_history_recorded_pending = false;
    g_history_recorded_sequence = 0;
    if (g_interpolate_uncommitted) g_record_stale = true;
    g_interpolate_uncommitted = false;
    g_pair_pending = false;
}

void zfg_forget_targets(void) {
    g_pair_pending = false;
    if (g_interpolate_uncommitted) g_record_stale = true;
    g_interpolate_uncommitted = false;
    g_history_recorded_pending = false;
    g_history_recorded_sequence = 0;
    g_history_valid = false;
    g_history_sequence = 0;
    reset_pacing();
}
}  // extern "C"
