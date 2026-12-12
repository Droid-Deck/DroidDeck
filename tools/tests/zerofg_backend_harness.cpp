// Drives framegen_zerofg.cpp's engine creation against a test double of ZeroFG (tools/tests/zerofg_stub) and a fake
// Vulkan device, so the Auto -> Compat contract can be checked without a GPU: which backends were asked for, in which
// order, what the host logged, and whether frame generation stays available.
#include "framegen_zerofg.h"
#include "sc_layer.h"

#include <zerofg/zerofg.h>

#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {

struct Plan {
  bool auto_create_fails = false;
  bool compat_create_fails = false;
  bool auto_resize_fails = false;
  bool compat_resize_fails = false;
};
Plan plan;
std::vector<std::string> events;  // "create:auto:ok", "resize:compat:fail", ...
std::vector<std::string> logs;
int live_engines = 0;
uintptr_t serial = 0x1000;

const char *name(zerofg::Backend backend) {
  switch (backend) {
    case zerofg::Backend::kAuto: return "auto";
    case zerofg::Backend::kCompat: return "compat";
    case zerofg::Backend::kModern: return "modern";
    default: return "qcom";
  }
}

template <class T> T handle() { return reinterpret_cast<T>(++serial); }

VKAPI_ATTR void VKAPI_CALL memory_properties(VkPhysicalDevice, VkPhysicalDeviceMemoryProperties *p) {
  *p = {};
  p->memoryTypeCount = 1;
  p->memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
  p->memoryHeapCount = 1;
  p->memoryHeaps[0].size = 1ull << 30;
}
VKAPI_ATTR void VKAPI_CALL format_properties(VkPhysicalDevice, VkFormat, VkFormatProperties *p) {
  *p = {};
  p->optimalTilingFeatures = ~0u;
}
// Adreno-like subgroup facts (64 wide, shuffle and arithmetic in compute): the host's log names the q8 patch pass.
VKAPI_ATTR void VKAPI_CALL properties2(VkPhysicalDevice, VkPhysicalDeviceProperties2 *p) {
  for (auto *s = reinterpret_cast<VkBaseOutStructure *>(p->pNext); s; s = s->pNext) {
    if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES) {
      auto *sub = reinterpret_cast<VkPhysicalDeviceSubgroupProperties *>(s);
      sub->subgroupSize = 64;
      sub->supportedStages = VK_SHADER_STAGE_COMPUTE_BIT;
      sub->supportedOperations = VK_SUBGROUP_FEATURE_SHUFFLE_BIT | VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
    } else if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_PROPERTIES) {
      auto *v13 = reinterpret_cast<VkPhysicalDeviceVulkan13Properties *>(s);
      v13->minSubgroupSize = 64;
      v13->maxSubgroupSize = 128;
    }
  }
}
VKAPI_ATTR VkResult VKAPI_CALL create_image(VkDevice, const VkImageCreateInfo *, const VkAllocationCallbacks *, VkImage *out) {
  *out = handle<VkImage>();
  return VK_SUCCESS;
}
VKAPI_ATTR void VKAPI_CALL destroy_image(VkDevice, VkImage, const VkAllocationCallbacks *) {}
VKAPI_ATTR VkResult VKAPI_CALL create_view(VkDevice, const VkImageViewCreateInfo *, const VkAllocationCallbacks *, VkImageView *out) {
  *out = handle<VkImageView>();
  return VK_SUCCESS;
}
VKAPI_ATTR void VKAPI_CALL destroy_view(VkDevice, VkImageView, const VkAllocationCallbacks *) {}
VKAPI_ATTR void VKAPI_CALL requirements(VkDevice, VkImage, VkMemoryRequirements *r) {
  r->size = 1 << 20;
  r->alignment = 256;
  r->memoryTypeBits = 1;
}
VKAPI_ATTR VkResult VKAPI_CALL allocate(VkDevice, const VkMemoryAllocateInfo *, const VkAllocationCallbacks *, VkDeviceMemory *out) {
  *out = handle<VkDeviceMemory>();
  return VK_SUCCESS;
}
VKAPI_ATTR void VKAPI_CALL free_memory(VkDevice, VkDeviceMemory, const VkAllocationCallbacks *) {}
VKAPI_ATTR VkResult VKAPI_CALL bind(VkDevice, VkImage, VkDeviceMemory, VkDeviceSize) { return VK_SUCCESS; }
VKAPI_ATTR void VKAPI_CALL barrier(VkCommandBuffer, VkPipelineStageFlags, VkPipelineStageFlags, VkDependencyFlags, uint32_t,
                                   const VkMemoryBarrier *, uint32_t, const VkBufferMemoryBarrier *, uint32_t,
                                   const VkImageMemoryBarrier *) {}
VKAPI_ATTR void VKAPI_CALL copy(VkCommandBuffer, VkImage, VkImageLayout, VkImage, VkImageLayout, uint32_t, const VkImageCopy *) {}
VKAPI_ATTR VkResult VKAPI_CALL wait_idle(VkDevice) { return VK_SUCCESS; }

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gdpa(VkDevice, const char *n) {
#define FN(vk, fn) if (!std::strcmp(n, vk)) return reinterpret_cast<PFN_vkVoidFunction>(fn)
  FN("vkCreateImage", create_image); FN("vkDestroyImage", destroy_image);
  FN("vkCreateImageView", create_view); FN("vkDestroyImageView", destroy_view);
  FN("vkGetImageMemoryRequirements", requirements); FN("vkAllocateMemory", allocate);
  FN("vkFreeMemory", free_memory); FN("vkBindImageMemory", bind);
  FN("vkCmdPipelineBarrier", barrier); FN("vkCmdCopyImage", copy); FN("vkDeviceWaitIdle", wait_idle);
  return nullptr;
}
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL gipa(VkInstance, const char *n) {
  FN("vkGetDeviceProcAddr", gdpa);
  FN("vkGetPhysicalDeviceMemoryProperties", memory_properties);
  FN("vkGetPhysicalDeviceFormatProperties", format_properties);
  FN("vkGetPhysicalDeviceProperties2", properties2);
#undef FN
  return nullptr;
}

}  // namespace

extern "C" int __android_log_print(int, const char *, const char *fmt, ...) {
  char line[512];
  va_list args;
  va_start(args, fmt);
  std::vsnprintf(line, sizeof(line), fmt, args);
  va_end(args);
  logs.emplace_back(line);
  return 0;
}

extern "C" void sc_layer_cadence_info(int64_t *gap_ns, int *group_frames) {
  *gap_ns = 0;
  *group_frames = 0;
}

namespace zerofg {
std::unique_ptr<Interpolator> Interpolator::Create(const CreateInfo &info, Status *status) {
  const bool fails = info.backend == Backend::kCompat ? plan.compat_create_fails : plan.auto_create_fails;
  events.push_back(std::string("create:") + name(info.backend) + (fails ? ":fail" : ":ok"));
  if (status) *status = fails ? Status::kUnsupported : Status::kSuccess;
  if (fails) return nullptr;
  ++live_engines;
  return std::make_unique<Interpolator>(info.backend);
}
Interpolator::~Interpolator() { --live_engines; }
Status Interpolator::Resize(uint32_t, uint32_t, VkFormat, VkFormat) {
  const bool fails = backend_ == Backend::kCompat ? plan.compat_resize_fails : plan.auto_resize_fails;
  events.push_back(std::string("resize:") + name(backend_) + (fails ? ":fail" : ":ok"));
  return fails ? Status::kVulkanError : Status::kSuccess;
}
Status Interpolator::Interpolate(VkCommandBuffer, uint32_t, const Image &, const Image &, float, const Image &) {
  return Status::kSuccess;
}
}  // namespace zerofg

int main(int argc, char **argv) {
  const std::string mode = argc > 1 ? argv[1] : "";
  plan.auto_create_fails = mode == "auto-create-fails" || mode == "both-create-fail";
  plan.compat_create_fails = mode == "both-create-fail";
  plan.auto_resize_fails = mode == "auto-resize-fails" || mode == "both-resize-fail" || mode == "restart";
  plan.compat_resize_fails = mode == "both-resize-fail";

  zfg_device_ready(gipa, handle<VkInstance>(), handle<VkPhysicalDevice>(), handle<VkDevice>(), VK_API_VERSION_1_3, 1, 1);
  const int caps = zfg_caps_ok();
  const int started = zfg_start();
  const int prepared = started ? zfg_prepare(1280, 720, VK_FORMAT_R8G8B8A8_UNORM) : 0;
  int restarted = -1;
  if (mode == "restart") {
    // A new session (stop, start) asks for Auto again: one bad resize does not pin the device to Compat for good.
    zfg_stop();
    plan.auto_resize_fails = false;
    restarted = zfg_start() && zfg_prepare(1280, 720, VK_FORMAT_R8G8B8A8_UNORM);
  }
  // A later size change on the engine the host ended up with must not reopen the fallback.
  const int resized_again = prepared ? zfg_prepare(1920, 1080, VK_FORMAT_R8G8B8A8_UNORM) : 0;

  std::string joined;
  for (const auto &e : events) joined += (joined.empty() ? "" : ",") + e;
  std::printf("PASS caps=%d started=%d prepared=%d resized_again=%d restarted=%d unavailable=%d live=%d\n", caps,
              started, prepared, resized_again, restarted, zfg_unavailable(), live_engines);
  std::printf("events=%s\n", joined.c_str());
  std::printf("reason=%s\n", zfg_caps_reason());
  std::printf("backend=%s\n", zfg_backend_name());
  for (const auto &line : logs) std::printf("log=%s\n", line.c_str());
  zfg_device_lost();
  if (live_engines != 0) {
    std::printf("FAIL engines still alive after device loss: %d\n", live_engines);
    return 1;
  }
  return 0;
}
