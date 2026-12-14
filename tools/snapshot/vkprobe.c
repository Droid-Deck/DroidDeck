// Checks what a Vulkan snapshot layer needs from the driver: a second instance and device in the same
// process after the first is destroyed, and memory mapped again at the address it had before.
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <vulkan/vulkan.h>

static PFN_vkGetInstanceProcAddr gipa;
#define MARKER "old contents"
static int marked;  // the marker was written to the reserved address
#define IFN(i, name) PFN_##name name = (PFN_##name)gipa(i, #name)

static int round_trip(int round, void *want, size_t size, int *placed_ok) {
  IFN(NULL, vkCreateInstance);
  VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1};
  VkInstanceCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
  VkInstance inst;
  if (vkCreateInstance(&ici, NULL, &inst) != VK_SUCCESS) return printf("round %d: instance failed\n", round), 1;
  IFN(inst, vkEnumeratePhysicalDevices);
  IFN(inst, vkEnumerateDeviceExtensionProperties);
  IFN(inst, vkGetPhysicalDeviceProperties);
  IFN(inst, vkGetPhysicalDeviceMemoryProperties);
  IFN(inst, vkGetPhysicalDeviceFeatures2);
  IFN(inst, vkCreateDevice);
  IFN(inst, vkDestroyInstance);
  IFN(inst, vkGetDeviceProcAddr);
  uint32_t n = 1;
  VkPhysicalDevice pd;
  vkEnumeratePhysicalDevices(inst, &n, &pd);
  VkPhysicalDeviceProperties props;
  vkGetPhysicalDeviceProperties(pd, &props);
  uint32_t ne = 0;
  vkEnumerateDeviceExtensionProperties(pd, NULL, &ne, NULL);
  VkExtensionProperties *exts = calloc(ne, sizeof(*exts));
  vkEnumerateDeviceExtensionProperties(pd, NULL, &ne, exts);
  int has_placed = 0, has_map2 = 0;
  for (uint32_t i = 0; i < ne; i++) {
    if (!strcmp(exts[i].extensionName, "VK_EXT_map_memory_placed")) has_placed = 1;
    if (!strcmp(exts[i].extensionName, "VK_KHR_map_memory2")) has_map2 = 1;
  }
  VkPhysicalDeviceMapMemoryPlacedFeaturesEXT placed = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAP_MEMORY_PLACED_FEATURES_EXT};
  VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = has_placed ? &placed : NULL};
  vkGetPhysicalDeviceFeatures2(pd, &f2);
  printf("round %d: %s, %u extensions, map_memory_placed=%d (map=%d range=%d reserve=%d) map_memory2=%d\n", round,
         props.deviceName, ne, has_placed, placed.memoryMapPlaced, placed.memoryMapRangePlaced, placed.memoryUnmapReserve,
         has_map2);
  float prio = 1;
  VkDeviceQueueCreateInfo qci = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueCount = 1, .pQueuePriorities = &prio};
  const char *want_exts[] = {"VK_KHR_map_memory2", "VK_EXT_map_memory_placed"};
  VkPhysicalDeviceMapMemoryPlacedFeaturesEXT enable = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAP_MEMORY_PLACED_FEATURES_EXT,
                                                        .memoryMapPlaced = placed.memoryMapPlaced};
  VkDeviceCreateInfo dci = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .pNext = has_placed ? &enable : NULL,
                            .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
                            .enabledExtensionCount = has_placed && has_map2 ? 2 : 0, .ppEnabledExtensionNames = want_exts};
  VkDevice dev;
  VkResult r = vkCreateDevice(pd, &dci, NULL, &dev);
  if (r != VK_SUCCESS) return printf("round %d: device failed %d\n", round, r), 1;
  PFN_vkGetDeviceProcAddr gdpa = vkGetDeviceProcAddr;
#define DFN(name) PFN_##name name = (PFN_##name)gdpa(dev, #name)
  DFN(vkAllocateMemory);
  DFN(vkMapMemory);
  DFN(vkMapMemory2KHR);
  DFN(vkUnmapMemory);
  DFN(vkFreeMemory);
  DFN(vkDestroyDevice);
  VkPhysicalDeviceMemoryProperties mp;
  vkGetPhysicalDeviceMemoryProperties(pd, &mp);
  uint32_t type = 0;
  for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
    if (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) {
      type = i;
      break;
    }
  VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = size, .memoryTypeIndex = type};
  VkDeviceMemory mem;
  r = vkAllocateMemory(dev, &mai, NULL, &mem);
  if (r != VK_SUCCESS) {
    printf("round %d: allocation failed %d\n", round, r);
    vkDestroyDevice(dev, NULL);
    vkDestroyInstance(inst, NULL);
    return 1;
  }
  void *ptr = NULL;
  if (want && has_placed && vkMapMemory2KHR) {
    VkMemoryMapPlacedInfoEXT pi = {.sType = VK_STRUCTURE_TYPE_MEMORY_MAP_PLACED_INFO_EXT, .pPlacedAddress = want};
    VkMemoryMapInfoKHR mi = {.sType = VK_STRUCTURE_TYPE_MEMORY_MAP_INFO_KHR, .pNext = &pi, .flags = VK_MEMORY_MAP_PLACED_BIT_EXT,
                             .memory = mem, .offset = 0, .size = VK_WHOLE_SIZE};
    r = vkMapMemory2KHR(dev, &mi, &ptr);
    *placed_ok = r == VK_SUCCESS && ptr == want;
    printf("round %d: placed map at %p -> %p (%d)\n", round, want, ptr, r);
    if (*placed_ok && marked)
      printf("round %d: the reserved bytes %s\n", round, memcmp(ptr, MARKER, sizeof(MARKER)) ? "were replaced" : "survived");
  } else {
    r = vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, &ptr);
    printf("round %d: mapped at %p (%d)\n", round, ptr, r);
  }
  if (r != VK_SUCCESS || !ptr) {
    printf("round %d: mapping failed\n", round);
    vkFreeMemory(dev, mem, NULL);
    vkDestroyDevice(dev, NULL);
    vkDestroyInstance(inst, NULL);
    return 1;
  }
  strcpy(ptr, "written in round 1");
  if (!want) {
    // keep the address for the next round
    *(void **)placed_ok = ptr;
  }
  vkUnmapMemory(dev, mem);
  vkFreeMemory(dev, mem, NULL);
  vkDestroyDevice(dev, NULL);
  vkDestroyInstance(inst, NULL);
  return 0;
}

int main(void) {
  void *lib = dlopen("libvulkan.so.1", RTLD_NOW);
  if (!lib) return printf("no loader\n"), 1;
  gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
  size_t size = 1 << 20;
  void *first = NULL;
  int ok = 0;
  if (round_trip(1, NULL, size, (int *)&first)) return 1;
  // reserve the old address, as a restored process would have it
  void *hold = mmap(first, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
  if (hold == first) {
    memcpy(hold, MARKER, sizeof(MARKER));
    marked = 1;
  }
  printf("reserved %p: %s\n", first, hold == first ? "yes" : "no");
  if (round_trip(2, first, size, &ok)) return 1;
  printf("result: second instance and device %s, placed mapping %s\n", "worked", ok ? "landed at the old address" : "FAILED");
  return ok ? 0 : 2;
}
