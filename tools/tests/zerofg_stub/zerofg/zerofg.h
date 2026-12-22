// Test double of ZeroFG's public header: only the part framegen_zerofg.cpp uses, with the same names and signatures as
// the pinned core (app/src/main/cpp/CMakeLists.txt). The harness that links against it decides what Create and Resize do.
#pragma once
#include <cstdint>
#include <memory>
#include <vulkan/vulkan.h>

namespace zerofg {

enum class Status { kSuccess = 0, kInvalidArgument, kUnsupported, kOutOfMemory, kVulkanError };
enum class Mode : uint8_t { kZero = 0, kReallyZero = 1 };
enum class Backend : uint8_t { kAuto = 0, kCompat, kModern, kQcom };

struct VulkanContext {
  VkInstance instance = VK_NULL_HANDLE;
  VkPhysicalDevice physical_device = VK_NULL_HANDLE;
  VkDevice device = VK_NULL_HANDLE;
  PFN_vkGetInstanceProcAddr get_instance_proc_addr = nullptr;
};

struct Capabilities {
  uint32_t effective_api_version = VK_API_VERSION_1_0;
  bool synchronization2_enabled = false;
  bool shader_storage_image_extended_formats_enabled = false;
  uint32_t subgroup_size = 0;
  VkShaderStageFlags subgroup_supported_stages = 0;
  VkSubgroupFeatureFlags subgroup_supported_operations = 0;
  uint32_t subgroup_min_size = 0;
  uint32_t subgroup_max_size = 0;
};

struct Image {
  VkImage image = VK_NULL_HANDLE;
  VkImageView view = VK_NULL_HANDLE;
  VkImageLayout layout = VK_IMAGE_LAYOUT_UNDEFINED;
  VkFormat format = VK_FORMAT_UNDEFINED;
  uint32_t width = 0;
  uint32_t height = 0;
  VkImageUsageFlags usage = 0;
  uint64_t sequence = 0;
};

struct CreateInfo {
  VulkanContext vulkan;
  Mode mode = Mode::kZero;
  Backend backend = Backend::kAuto;
  Capabilities capabilities;
  uint32_t frame_context_count = 3;
};

class Interpolator {
 public:
  static std::unique_ptr<Interpolator> Create(const CreateInfo& create_info, Status* status = nullptr);
  ~Interpolator();
  Interpolator(const Interpolator&) = delete;
  Interpolator& operator=(const Interpolator&) = delete;
  Status Resize(uint32_t width, uint32_t height, VkFormat input_format, VkFormat output_format);
  Status Interpolate(VkCommandBuffer command_buffer, uint32_t frame_context_index, const Image& previous,
                     const Image& current, float phase, const Image& output);

  explicit Interpolator(Backend backend) : backend_(backend) {}
  Backend backend_;
};

}  // namespace zerofg
