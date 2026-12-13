import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PATCH = REPO / "tools/fex/patches/0030-vulkan-thunk-for-32-bit-guests.patch"

HANDLES_HARNESS = r"""
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <unordered_map>
#include <vector>

HANDLE_TABLE

int main() {
  int a, b, c;
  const uint32_t ha = HostObjectToGuest(&a), hb = HostObjectToGuest(&b), again = HostObjectToGuest(&a);
  ForgetHostObject(&a);
  const bool gone = GuestToHostObject(ha) == nullptr;
  const uint32_t hc = HostObjectToGuest(&c);
  printf("%u %u %u %d %u %d %d\n", ha, hb, again, gone, hc, GuestToHostObject(hc) == &c, GuestToHostObject(hb) == &b);
}
"""

COMMAND_POOL_HARNESS = r"""
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <map>
#include <mutex>
#include <span>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

struct VkDevice_T;
struct VkCommandPool_T;
struct VkCommandBuffer_T;
struct VkAllocationCallbacks;
using VkDevice = VkDevice_T*;
using VkCommandPool = VkCommandPool_T*;
using VkCommandBuffer = VkCommandBuffer_T*;
using PFN_vkVoidFunction = void (*)();
using PFN_vkFreeCommandBuffers = void (*)(VkDevice, VkCommandPool, uint32_t, const VkCommandBuffer*);
using PFN_vkDestroyCommandPool = void (*)(VkDevice, VkCommandPool, const VkAllocationCallbacks*);

HANDLE_TABLE

#define LDR_PTR(name) fexldr_ptr_libvulkan_##name
static void DriverFreeCommandBuffers(VkDevice, VkCommandPool, uint32_t, const VkCommandBuffer*);
static void DriverDestroyCommandPool(VkDevice, VkCommandPool, const VkAllocationCallbacks*);
static PFN_vkVoidFunction fexldr_ptr_libvulkan_vkGetDeviceProcAddr(VkDevice, const char*) {
  return reinterpret_cast<PFN_vkVoidFunction>(DriverFreeCommandBuffers);
}
static PFN_vkDestroyCommandPool fexldr_ptr_libvulkan_vkDestroyCommandPool = DriverDestroyCommandPool;

template<typename Fn>
HOST32

template<bool NeedsRepack>
static std::span<VkCommandBuffer> RepackStructArray(uint32_t count, const uint32_t* guest) {
  auto host = new VkCommandBuffer[count];
  for (uint32_t i = 0; i < count; ++i) {
    host[i] = static_cast<VkCommandBuffer>(GuestToHostObject(guest[i]));
  }
  return {host, count};
}

COMMAND_POOLS

static void FreeCommandBuffers(VkDevice device, VkCommandPool pool, uint32_t num_buffers, const uint32_t* buffers) {
FREE_BODY

static VkDevice Device = reinterpret_cast<VkDevice>(0x1000);
static VkCommandPool ReusingPool;
static uint32_t Reused;
static std::vector<VkCommandBuffer> PoolBuffers;
static std::vector<uint32_t> OldHandles;
static bool Forgotten;

// Like another thread allocating from ReusingPool and getting the address the driver just freed
static void Reuse(VkCommandBuffer buffer, uint32_t old) {
  Forgotten = !GuestToHostObject(old);
  Reused = HostObjectToGuest(buffer);
  const VkCommandBuffer allocated[] = {buffer};
  TrackCommandBuffers32(Device, ReusingPool, allocated);
}

static void DriverFreeCommandBuffers(VkDevice, VkCommandPool, uint32_t count, const VkCommandBuffer* buffers) {
  for (uint32_t i = 0; i < count; ++i) {
    Reuse(buffers[i], OldHandles[i]);
  }
}

static void DriverDestroyCommandPool(VkDevice, VkCommandPool, const VkAllocationCallbacks*) {
  for (size_t i = 0; i < PoolBuffers.size(); ++i) {
    Reuse(PoolBuffers[i], OldHandles[i]);
  }
}

int main() {
  static char objects[2];
  auto first = reinterpret_cast<VkCommandBuffer>(&objects[0]);
  auto second = reinterpret_cast<VkCommandBuffer>(&objects[1]);
  auto pool = reinterpret_cast<VkCommandPool>(0x10);
  const VkCommandBuffer allocated[] = {first, second};
  const uint32_t handles[] = {HostObjectToGuest(first), HostObjectToGuest(second)};
  TrackCommandBuffers32(Device, pool, allocated);

  ReusingPool = reinterpret_cast<VkCommandPool>(0x20);
  OldHandles = {handles[0]};
  FreeCommandBuffers(Device, pool, 1, handles);
  const bool forgotten_by_free = Forgotten;
  const bool freed = GuestToHostObject(Reused) == first;

  ReusingPool = reinterpret_cast<VkCommandPool>(0x30);
  PoolBuffers = {second};
  OldHandles = {handles[1]};
  fexfn_impl_libvulkan_vkDestroyCommandPool(Device, pool, nullptr);
  const bool forgotten_by_destroy = Forgotten;
  const bool destroyed = GuestToHostObject(Reused) == second;
  printf("%d %d %d %d\n", forgotten_by_free, freed, forgotten_by_destroy, destroyed);
}
"""

ALLOCATE_HARNESS = r"""
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <map>
#include <mutex>
#include <span>
#include <unordered_map>
#include <utility>

using VkDeviceSize = uint64_t;
constexpr VkDeviceSize VK_WHOLE_SIZE = ~0ull;
using VkResult = int;
constexpr VkResult VK_SUCCESS = 0;
struct VkDevice_T;
using VkDevice = VkDevice_T*;
using VkDeviceMemory = uint64_t;
using PFN_vkMapMemory2KHR = void (*)();
using PFN_vkUnmapMemory2KHR = void (*)();
struct VkAllocationCallbacks;
enum VkStructureType {
  VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO = 1000060000,
  VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO = 1000127001,
  VK_STRUCTURE_TYPE_IMPORT_MEMORY_HOST_POINTER_INFO_EXT = 1000178000,
  VK_STRUCTURE_TYPE_MEMORY_PRIORITY_ALLOCATE_INFO_EXT = 1000238001,
};
struct VkBaseInStructure {
  VkStructureType sType;
  const VkBaseInStructure* pNext;
};
struct VkMemoryAllocateInfo {
  int sType;
  const void* pNext;
  VkDeviceSize allocationSize;
  uint32_t memoryTypeIndex;
};
struct VkMappedMemoryRange {
  int sType;
  const void* pNext;
  VkDeviceMemory memory;
  VkDeviceSize offset;
  VkDeviceSize size;
};
using PFN_vkAllocateMemory = VkResult (*)(VkDevice, const VkMemoryAllocateInfo*, const VkAllocationCallbacks*, VkDeviceMemory*);

static VkDeviceSize DriverSize;
static VkDeviceMemory NextMemory = 1;
static VkResult DriverAllocateMemory(VkDevice, const VkMemoryAllocateInfo* info, const VkAllocationCallbacks*, VkDeviceMemory* memory) {
  DriverSize = info->allocationSize;
  *memory = NextMemory++;
  return VK_SUCCESS;
}

PLACED_MEMORY

static VkDeviceMemory Allocate(VkDevice device, VkDeviceSize size, int chained) {
  VkBaseInStructure next {static_cast<VkStructureType>(chained), nullptr};
  VkMemoryAllocateInfo info {0, chained ? &next : nullptr, size, 0};
  VkDeviceMemory memory;
  AllocateMemory32(DriverAllocateMemory, device, &info, &memory);
  const auto& tracked = DeviceMemories32.at({device, memory});
  printf("%llu/%llu/%d ", static_cast<unsigned long long>(DriverSize), static_cast<unsigned long long>(tracked.size), tracked.placeable);
  return memory;
}

static void Flush(VkDevice device, VkDeviceMemory memory, VkDeviceSize offset, VkDeviceSize size) {
  VkMappedMemoryRange range {0, nullptr, memory, offset, size};
  ExtendPaddedRanges32(device, std::span(&range, 1));
  printf(range.size == VK_WHOLE_SIZE ? "whole " : "%llu ", static_cast<unsigned long long>(range.size));
}

int main(int argc, char**) {
  if (argc > 1) {
    auto placed = reinterpret_cast<VkDevice>(0x10);
    auto plain = reinterpret_cast<VkDevice>(0x20);
    PlacedDevices32[placed] = {};
    const auto padded = Allocate(placed, 6000, 0);
    const auto exact = Allocate(placed, 8192, 0);
    const auto unpadded = Allocate(plain, 6000, 0);
    printf("\n");
    Flush(placed, padded, 5952, 48);
    Flush(placed, padded, 0, 4096);
    Flush(placed, padded, 4096, VK_WHOLE_SIZE);
    Flush(placed, exact, 4096, 4096);
    Flush(plain, unpadded, 5952, 48);
    printf("\n");
    return 0;
  }
  auto placed = reinterpret_cast<VkDevice>(0x10);
  auto plain = reinterpret_cast<VkDevice>(0x20);
  PlacedDevices32[placed] = {};
  Allocate(placed, 6144, 0);
  Allocate(placed, 6144, VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO);
  Allocate(placed, 6144, VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO);
  Allocate(placed, 8192, VK_STRUCTURE_TYPE_IMPORT_MEMORY_HOST_POINTER_INFO_EXT);
  Allocate(plain, 6144, 0);
  printf("\n");
}
"""

OBJECT_HANDLE_HARNESS = r"""
#include <cstdint>
#include <cstdio>

enum VkObjectType {
  VK_OBJECT_TYPE_INSTANCE = 1,
  VK_OBJECT_TYPE_PHYSICAL_DEVICE = 2,
  VK_OBJECT_TYPE_DEVICE = 3,
  VK_OBJECT_TYPE_QUEUE = 4,
  VK_OBJECT_TYPE_SEMAPHORE = 5,
  VK_OBJECT_TYPE_COMMAND_BUFFER = 6,
  VK_OBJECT_TYPE_EXTERNAL_COMPUTE_QUEUE_NV = 1000556000,
};

static int Objects[8];
void* GuestToHostObject(uint32_t guest) {
  return &Objects[guest / 16];
}

HANDLE32

int main() {
  const auto host = [](int i) { return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(&Objects[i])); };
  printf("%d %d %d %d %d %d %d\n", HostObjectHandle32(VK_OBJECT_TYPE_INSTANCE, 16) == host(1),
         HostObjectHandle32(VK_OBJECT_TYPE_PHYSICAL_DEVICE, 32) == host(2), HostObjectHandle32(VK_OBJECT_TYPE_DEVICE, 48) == host(3),
         HostObjectHandle32(VK_OBJECT_TYPE_QUEUE, 64) == host(4), HostObjectHandle32(VK_OBJECT_TYPE_COMMAND_BUFFER, 80) == host(5),
         HostObjectHandle32(VK_OBJECT_TYPE_EXTERNAL_COMPUTE_QUEUE_NV, 96) == host(6),
         HostObjectHandle32(VK_OBJECT_TYPE_SEMAPHORE, 0x123456789) == 0x123456789);
}
"""

DEVICE_GROUPS_HARNESS = r"""
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <vector>

using VkResult = int;
constexpr VkResult VK_SUCCESS = 0;
constexpr VkResult VK_INCOMPLETE = 5;
using VkBool32 = uint32_t;
enum VkStructureType { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES = 1000070000 };
constexpr uint32_t VK_MAX_DEVICE_GROUP_SIZE = 32;
struct VkInstance_T;
using VkInstance = VkInstance_T*;
struct VkPhysicalDevice_T;
using VkPhysicalDevice = VkPhysicalDevice_T*;
struct VkPhysicalDeviceGroupProperties {
  VkStructureType sType;
  void* pNext;
  uint32_t physicalDeviceCount;
  VkPhysicalDevice physicalDevices[VK_MAX_DEVICE_GROUP_SIZE];
  VkBool32 subsetAllocation;
};
using PFN_vkEnumeratePhysicalDeviceGroups = VkResult (*)(VkInstance, uint32_t*, VkPhysicalDeviceGroupProperties*);

template<typename T>
struct guest_layout;
template<typename T>
struct guest_layout<T*> {
  uintptr_t data;
};

static int Devices[3];
uint32_t HostObjectToGuest(void* host) {
  return static_cast<uint32_t>((static_cast<int*>(host) - Devices + 1) * 16);
}

static bool SawWrongType;
static VkResult DriverEnumerate(VkInstance, uint32_t* count, VkPhysicalDeviceGroupProperties* props) {
  if (!props) {
    *count = 2;
    return VK_SUCCESS;
  }
  const VkPhysicalDeviceGroupProperties groups[] = {
    {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES, nullptr, 1, {reinterpret_cast<VkPhysicalDevice>(&Devices[0])}, 0},
    {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES, nullptr, 2,
     {reinterpret_cast<VkPhysicalDevice>(&Devices[1]), reinterpret_cast<VkPhysicalDevice>(&Devices[2])}, 1},
  };
  const uint32_t written = std::min(*count, 2u);
  for (uint32_t i = 0; i < written; ++i) {
    SawWrongType |= props[i].sType != VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES;
    props[i] = groups[i];
  }
  *count = written;
  return written < 2 ? VK_INCOMPLETE : VK_SUCCESS;
}

GROUPS

static VkResult Enumerate(uint32_t* count, PhysicalDeviceGroupProperties32* guest) {
  return EnumeratePhysicalDeviceGroups(DriverEnumerate, nullptr, count, guest_layout<VkPhysicalDeviceGroupProperties*> {reinterpret_cast<uintptr_t>(guest)});
}

int main() {
  uint32_t count = 0;
  const VkResult query = Enumerate(&count, nullptr);
  printf("%d/%u ", query, count);

  PhysicalDeviceGroupProperties32 guest[3] {};
  for (auto& group : guest) {
    group = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES, 0x1234, 99, {}, 7};
    std::fill(std::begin(group.physicalDevices), std::end(group.physicalDevices), 0xdead);
  }
  count = 0;
  const VkResult none = Enumerate(&count, guest);
  printf("%d/%u/%u ", none, count, guest[0].physicalDeviceCount);

  count = 1;
  const VkResult partial = Enumerate(&count, guest);
  printf("%d/%u/%u/%u/%u/%u ", partial, count, guest[0].physicalDeviceCount, guest[0].physicalDevices[0], guest[0].physicalDevices[1],
         guest[1].physicalDeviceCount);

  count = 3;
  const VkResult all = Enumerate(&count, guest);
  printf("%d/%u/%u/%u/%u/%u/%u/%u/%d\n", all, count, guest[1].physicalDeviceCount, guest[1].physicalDevices[0], guest[1].physicalDevices[1],
         guest[1].subsetAllocation, guest[1].pNext, guest[2].physicalDeviceCount, SawWrongType);
}
"""

INPUT_REPACK_HARNESS = r"""
#include <cstdio>
#include <new>
#include <sys/mman.h>

struct VkBaseOutStructure {
  int sType;
  VkBaseOutStructure* pNext;
};
struct VkFenceCreateInfo {
  int sType;
  const void* pNext;
  unsigned flags;
};

template<typename T>
struct host_layout {
  T data;
};
template<typename T>
struct guest_layout {
  T data;
};

static const void* Freed;
static void FreeHostChain(const void* next) {
  Freed = next;
}
static void default_fex_custom_repack_entry(VkBaseOutStructure& into, const guest_layout<VkBaseOutStructure>*) {
  into.pNext = nullptr;
}

INPUT_MACRO

VULKAN_INPUT_CUSTOM_REPACK(VkFenceCreateInfo)

int main() {
  void* page = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (page == MAP_FAILED) {
    perror("mmap");
    return 2;
  }
  auto guest = new (page) guest_layout<VkFenceCreateInfo> {{8, nullptr, 1}};
  if (mprotect(page, 4096, PROT_READ) != 0) {
    perror("mprotect");
    return 2;
  }
  int chain;
  host_layout<VkFenceCreateInfo> host {{8, &chain, 0}};
  const bool done = fex_custom_repack_exit(*guest, host);
  printf("%d %d %u\n", done, Freed == &chain, guest->data.flags);
}
"""

DEVICE_LOOKUP_HARNESS = r"""
#include <atomic>
#include <cstdio>

struct VkDevice_T;
using VkDevice = VkDevice_T*;
using PFN_vkVoidFunction = void (*)();
using PFN_vkSetEvent = int (*)(VkDevice, int);

static int First(VkDevice, int) {
  return 1;
}
static int Second(VkDevice, int) {
  return 2;
}
static int Exported(VkDevice, int) {
  return 3;
}

static const auto DeviceA = reinterpret_cast<VkDevice>(0x10);
static const auto DeviceB = reinterpret_cast<VkDevice>(0x20);
#define LDR_PTR(name) fexldr_ptr_libvulkan_##name
static PFN_vkVoidFunction fexldr_ptr_libvulkan_vkGetDeviceProcAddr(VkDevice device, const char*) {
  return reinterpret_cast<PFN_vkVoidFunction>(device == DeviceA ? First : Second);
}

template<typename Fn>
HOST32

int main() {
  const PFN_vkSetEvent unexported = nullptr;
  const int b = Host32(unexported, DeviceB, "vkSetEvent")(DeviceB, 0);
  const int a = Host32(unexported, DeviceA, "vkSetEvent")(DeviceA, 0);
  const int exported = Host32(PFN_vkSetEvent {Exported}, DeviceA, "vkSetEvent")(DeviceA, 0);
  printf("%d %d %d\n", b, a, exported);
}
"""

REMEMBER_HARNESS = r"""
#include <cstdio>
#include <mutex>

using PFN_vkVoidFunction = void (*)();
using PFN_vkCmdDraw = void (*)(int);

REMEMBER

static void First(int) {}
static void Second(int) {}

int main() {
  PFN_vkCmdDraw slot = nullptr;
  RememberOnce(slot, nullptr);
  const bool empty = !slot;
  RememberOnce(slot, reinterpret_cast<PFN_vkVoidFunction>(First));
  RememberOnce(slot, reinterpret_cast<PFN_vkVoidFunction>(Second));
  printf("%d %d\n", empty, slot == First);
}
"""

RELEASE_HARNESS = r"""
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <sys/mman.h>

struct VkBaseInStructure {
  int sType;
  const VkBaseInStructure* pNext;
};

enum { VK_STRUCTURE_TYPE_DEVICE_GROUP_DEVICE_CREATE_INFO = 1000070001 };
struct VkPhysicalDevice_T;
using VkPhysicalDevice = VkPhysicalDevice_T*;
struct VkDeviceGroupDeviceCreateInfo {
  int sType;
  const void* pNext;
  uint32_t physicalDeviceCount;
  const VkPhysicalDevice* pPhysicalDevices;
};

static const void* DeletedArray;
void* operator new[](std::size_t size) {
  if (void* p = malloc(size ? size : 1)) {
    return p;
  }
  abort();
}
void operator delete[](void* p) noexcept {
  DeletedArray = p;
  free(p);
}
void operator delete[](void* p, std::size_t) noexcept {
  DeletedArray = p;
  free(p);
}

template<typename T>
struct host_layout {
  T data;
};

template<typename T>
struct guest_layout {
  T data;
};

template<typename T>
struct guest_layout<T*> {
  guest_layout<T>* data;
  guest_layout<T>* get_pointer() {
    return data;
  }
};

template<typename T>
host_layout<T>& to_host_layout(T& from) {
  return reinterpret_cast<host_layout<T>&>(from);
}

struct Chained {
  int sType;
  const void* pNext;
  int value;
};

struct Plain {
  int value;
};

static int Exits;
static const void* ExitNext = &Exits;

// Like the exit of VULKAN_DEFAULT_CUSTOM_REPACK, which copies the host struct over the guest's
template<typename T>
bool fex_apply_custom_repacking_exit(guest_layout<T>& into, const host_layout<T>& from) {
  ++Exits;
  if constexpr (requires { from.data.pNext; }) {
    ExitNext = from.data.pNext;
  }
  into.data = from.data;
  return true;
}

static int Freed;
static void CountedFree(void* p) {
  ++Freed;
  free(p);
}
#define free CountedFree
RELEASE_INPUT
template<typename T>
DELETE_ARRAY
#undef free

int main() {
  void* mapping = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (mapping == MAP_FAILED) {
    perror("mmap");
    return 2;
  }
  auto page = static_cast<char*>(mapping);
  auto guest_chained = reinterpret_cast<guest_layout<Chained>*>(page);
  auto guest_plain = reinterpret_cast<guest_layout<Plain>*>(page + 256);
  auto guest_array = reinterpret_cast<guest_layout<Plain>*>(page + 512);
  guest_chained->data = {1, nullptr, 7};
  guest_plain->data = {9};
  guest_array[0].data = {20};
  guest_array[1].data = {21};
  if (mprotect(page, 4096, PROT_READ)) {
    perror("mprotect");
    return 2;
  }

  auto second = static_cast<VkBaseInStructure*>(malloc(sizeof(VkBaseInStructure)));
  *second = {3, nullptr};
  auto first = static_cast<VkBaseInStructure*>(malloc(sizeof(VkBaseInStructure)));
  *first = {2, second};
  ReleaseRepackedInput(*guest_chained, Chained {1, first, 8});
  ReleaseRepackedInput(*guest_plain, Plain {10});
  guest_layout<Plain*> present {guest_array}, absent {nullptr};
  DeleteRepackedStructArray(2, new Plain[2] {{30}, {31}}, present);
  DeleteRepackedStructArray(3, static_cast<Plain*>(nullptr), absent);
  printf("%d %d %d %d %d %d %d\n", Exits, Freed, ExitNext == nullptr, guest_chained->data.value, guest_plain->data.value,
         guest_array[0].data.value, guest_array[1].data.value);

  auto devices = new VkPhysicalDevice[1] {};
  auto group = static_cast<VkDeviceGroupDeviceCreateInfo*>(malloc(sizeof(VkDeviceGroupDeviceCreateInfo)));
  *group = {VK_STRUCTURE_TYPE_DEVICE_GROUP_DEVICE_CREATE_INFO, nullptr, 1, devices};
  DeletedArray = nullptr;
  FreeHostChain(group);
  printf("%d %d\n", Freed, DeletedArray == devices);
}
"""


def blocks():
    return {re.match(r"a/(\S+) ", block).group(1): block
            for block in re.split(r"^diff --git ", PATCH.read_text(), flags=re.M)[1:]}


def hunks(name):
    return re.split(r"^@@ [^\n]*\n", blocks()[name], flags=re.M)[1:]


def view(hunk, side):
    skip = "+" if side == "old" else "-"
    return [line[1:] for line in hunk.splitlines() if line[:1] in (" ", "-", "+") and line[:1] != skip]


def as_64_bit(lines):
    out, stack = [], []
    for line in lines:
        text = line.strip()
        if text in ("#ifdef IS_32BIT_THUNK", "#ifndef IS_32BIT_THUNK"):
            stack.append(("ours", text.startswith("#ifndef")))
            continue
        if text.startswith("#if"):
            stack.append(("other", True))
        elif text.startswith("#else") and stack and stack[-1][0] == "ours":
            stack[-1] = ("ours", not stack[-1][1])
            continue
        elif text.startswith("#endif") and stack:
            if stack.pop()[0] == "ours":
                continue
        if text and all(active for kind, active in stack if kind == "ours"):
            out.append(line)
    return out


class VulkanThunk32Test(unittest.TestCase):
    def test_the_vulkan_guest_library_is_built_for_both_bitnesses(self):
        block = blocks()["ThunkLibs/GuestLibs/CMakeLists.txt"]
        header = re.search(r"^@@ .*$", block, re.M).group(0)
        self.assertIn("if (BITNESS EQUAL 64)", header)
        gated, depth, placed = True, 0, None
        for line in hunks("ThunkLibs/GuestLibs/CMakeLists.txt")[0].splitlines():
            if line[:1] == "-":
                continue
            text = line[1:].strip()
            if text.startswith("if ("):
                depth += 1
            elif text == "endif()":
                if depth:
                    depth -= 1
                else:
                    gated = False
            if text.startswith('add_guest_lib(vulkan "libvulkan.so.1")'):
                placed = (gated, depth)
        self.assertEqual((False, 0), placed)
        self.assertIn('-  add_guest_lib(vulkan "libvulkan.so.1")', block)

    def test_64_bit_interface_and_guest_code_are_unchanged(self):
        for name in ("ThunkLibs/libvulkan/libvulkan_interface.cpp", "ThunkLibs/libvulkan/Guest.cpp"):
            for hunk in hunks(name):
                with self.subTest(name=name):
                    self.assertEqual(as_64_bit(view(hunk, "old")), as_64_bit(view(hunk, "new")))

    def test_32_bit_guests_never_get_host_function_pointers(self):
        guest = blocks()["ThunkLibs/libvulkan/Guest.cpp"]
        self.assertIn("+#define PAIR(name, unused) Ret[#name] = reinterpret_cast<uintptr_t>(&fexfn_pack_##name);", guest)
        self.assertIn("+  return reinterpret_cast<PFN_vkVoidFunction>(It->second);", guest)

    def test_host_thunks_find_the_guest_memory_exports_by_name(self):
        exports = set(re.findall(r"^\+FEX_DEFAULT_VISIBILITY \w+\*? (\w+)\(", blocks()["Source/Tools/LinuxEmulation/Thunks.cpp"], re.M))
        weak = set(re.findall(r"^\+__attribute__\(\(weak\)\) \w+\*? (\w+)\(", blocks()["ThunkLibs/include/common/Host.h"], re.M))
        self.assertEqual({"MapGuestMemory", "UnmapGuestMemory"}, exports)
        self.assertEqual(exports, weak)

    def test_placed_maps_fall_back_when_fex_lacks_the_exports(self):
        host = blocks()["ThunkLibs/libvulkan/Host.cpp"]
        self.assertIn("+  const bool has_placed = FEX::HLE::MapGuestMemory && ", host)

    def test_nested_input_attachments_are_released_like_top_level_inputs(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        for name in ("pDepthStencilAttachment", "pDepthAttachment", "pStencilAttachment"):
            release = f"    ReleaseRepackedInput(*into.data.{name}.get_pointer(), *from.data.{name});"
            self.assertTrue(release in new, release)
        self.assertEqual([], [line for line in new if "fex_apply_custom_repacking_exit(*into." in line])

    def test_device_creation_fills_the_submit_slots_only_while_empty(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        for name in ("vkCmdSetVertexInputEXT", "vkQueueSubmit"):
            self.assertIn(f'  RememberOnce(LDR_PTR({name}), LDR_PTR(vkGetDeviceProcAddr)(out, "{name}"));', new)
            self.assertEqual([], [line for line in new if f"fexldr_ptr_libvulkan_{name} = " in line])

    def test_chained_device_groups_get_host_physical_devices(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        self.assertIn("  converters<VkStructureType::VK_STRUCTURE_TYPE_DEVICE_GROUP_DEVICE_CREATE_INFO, VkDeviceGroupDeviceCreateInfo>,", new)
        self.assertIn("  into.data.pPhysicalDevices = RepackStructArray<false>(from.data.physicalDeviceCount.data, from.data.pPhysicalDevices).data();",
                      new)

    def test_32_bit_guests_can_enumerate_device_groups(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/libvulkan_interface.cpp") for line in view(hunk, "new")]
        for name in ("vkEnumeratePhysicalDeviceGroups", "vkEnumeratePhysicalDeviceGroupsKHR"):
            self.assertIn(f"struct fex_gen_config<{name}> : fexgen::custom_host_impl {{}};", new)
            self.assertIn(f"struct fex_gen_param<{name}, 2, VkPhysicalDeviceGroupProperties*> : fexgen::ptr_passthrough {{}};", new)

    def test_object_handles_in_names_and_private_data_reach_the_driver_as_host_handles(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        self.assertIn("  into.data.objectHandle = HostObjectHandle32(into.data.objectType, into.data.objectHandle);", new)
        self.assertIn("  return fn(device, type, HostObjectHandle32(type, handle), slot, data);", new)
        self.assertIn("  fn(device, type, HostObjectHandle32(type, handle), slot, data);", new)
        interface = [line for hunk in hunks("ThunkLibs/libvulkan/libvulkan_interface.cpp") for line in view(hunk, "new")]
        for name in ("vkSetPrivateData", "vkGetPrivateData"):
            self.assertIn(f"struct fex_gen_config<{name}> : fexgen::custom_host_impl {{}};", interface)

    def test_only_structs_the_driver_never_writes_skip_the_copy_back(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        for name in ("VkMemoryAllocateInfo", "VkFenceCreateInfo", "VkBufferCreateInfo", "VkMemoryDedicatedAllocateInfo"):
            self.assertIn(f"VULKAN_INPUT_CUSTOM_REPACK({name})", new)
        host = blocks()["ThunkLibs/libvulkan/Host.cpp"]
        for name in ("VkPhysicalDeviceFeatures2", "VkPhysicalDeviceVulkan11Features", "VkMemoryRequirements2", "VkMemoryDedicatedRequirements",
                     "VkDescriptorSetLayoutSupport"):
            self.assertNotIn(f"VULKAN_INPUT_CUSTOM_REPACK({name})", host)

    def test_wrappers_keep_the_driver_function_they_look_up_in_a_local(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        for name in ("vkCreateShaderModule", "vkAllocateMemory", "vkFreeMemory", "vkCreateDebugReportCallbackEXT",
                     "vkDestroyDebugReportCallbackEXT", "vkCreateDebugUtilsMessengerEXT"):
            self.assertEqual([], [line for line in new if f"(void*&)LDR_PTR({name}) = " in line])
        self.assertIn("  return AllocateMemory32(fn, a_0, a_1, a_3);", new)
        self.assertIn("  FreeMemory32(fn, a_0, a_1);", new)

    def test_the_debug_report_node_unlinked_from_instance_creation_is_freed(self):
        new = [line for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in view(hunk, "new")]
        start = new.index("      auto removed = vk_struct->pNext;")
        self.assertEqual(["      const_cast<VkBaseInStructure*>(vk_struct)->pNext = removed->pNext;",
                          "      free(const_cast<VkBaseInStructure*>(removed));"], new[start + 1:start + 3])


def host_macro(first):
    lines = [line[1:] for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in hunk.splitlines() if line[:1] in (" ", "+")]
    start = next(i for i, line in enumerate(lines) if line.startswith(first))
    end = start
    while lines[end].endswith("\\"):
        end += 1
    return "\n".join(lines[start:end + 1])


def host_code(first, last_function):
    lines = [line[1:] for hunk in hunks("ThunkLibs/libvulkan/Host.cpp") for line in hunk.splitlines() if line[:1] in (" ", "+")]
    start = lines.index(first)
    end = lines.index("}", lines.index(last_function, start)) + 1
    return "\n".join(lines[start:end])


@unittest.skipUnless(sys.platform.startswith("linux"), "needs Linux mmap")
class VulkanThunk32HostCodeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.compiler = shutil.which("g++") or shutil.which("clang++")
        if not cls.compiler:
            raise unittest.SkipTest("no C++ compiler")
        cls.tmp = tempfile.TemporaryDirectory()

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_harness(self, name, source):
        path = Path(self.tmp.name) / f"{name}.cpp"
        path.write_text(source)
        binary = Path(self.tmp.name) / name
        subprocess.run([self.compiler, "-std=c++20", "-O1", "-o", str(binary), str(path)], check=True)
        return subprocess.run([str(binary)], capture_output=True, text=True, check=True, timeout=30).stdout.split()

    def test_a_forgotten_handle_slot_is_reused_and_live_handles_stay(self):
        table = host_code("static constexpr uint32_t MaxHostObjects = 1 << 20;", "void* GuestToHostObject(uint32_t guest) {")
        out = self.run_harness("handles", HANDLES_HARNESS.replace("HANDLE_TABLE", table))
        self.assertEqual(["16", "32", "16", "1", "16", "1", "1"], out)

    def test_a_command_buffer_address_the_driver_reuses_while_freeing_keeps_its_new_handle(self):
        table = host_code("static constexpr uint32_t MaxHostObjects = 1 << 20;", "void* GuestToHostObject(uint32_t guest) {")
        host32 = self.host32_code()
        pools = host_code("static std::mutex CommandPools32Mutex;",
                          "void fexfn_impl_libvulkan_vkDestroyCommandPool(VkDevice device, VkCommandPool pool, const VkAllocationCallbacks*) {")
        free_body = "  auto HostBuffers = RepackStructArray<false>(num_buffers, buffers);"
        source = (COMMAND_POOL_HARNESS.replace("HANDLE_TABLE", table).replace("HOST32", host32)
                  .replace("COMMAND_POOLS", pools).replace("FREE_BODY", host_code(free_body, free_body)))
        self.assertEqual(["1", "1", "1", "1"], self.run_harness("command_pools", source))

    def host32_code(self):
        return host_code("static Fn Host32(Fn& resolved, Fn exported) {", "static Fn Host32(Fn exported, VkDevice device, const char* name) {")

    def test_device_commands_use_the_function_of_their_own_device(self):
        out = self.run_harness("device_lookup", DEVICE_LOOKUP_HARNESS.replace("HOST32", self.host32_code()))
        self.assertEqual(["2", "1", "3"], out)

    def test_released_inputs_leave_read_only_guest_structs_alone_and_free_the_host_chain(self):
        release = host_code("static void FreeHostChain(const void* next) {", "static void ReleaseRepackedInput(Guest guest, HostT host) {")
        delete = "void DeleteRepackedStructArray(uint32_t Count, T* HostData, guest_layout<T*>& GuestData) {"
        source = RELEASE_HARNESS.replace("RELEASE_INPUT", release).replace("DELETE_ARRAY", host_code(delete, delete))
        self.assertEqual(["4", "2", "1", "7", "9", "20", "21", "3", "1"], self.run_harness("release", source))

    def test_only_allocations_aligned_for_whole_placed_maps_are_placed(self):
        out = self.run_harness("allocate", ALLOCATE_HARNESS.replace("PLACED_MEMORY", self.memory_code()))
        self.assertEqual(["8192/8192/1", "8192/8192/1", "6144/6144/0", "8192/8192/0", "6144/6144/0"], out)

    def test_a_range_ending_at_a_padded_allocation_end_reaches_the_host_end(self):
        source = ALLOCATE_HARNESS.replace("PLACED_MEMORY", self.memory_code())
        path = Path(self.tmp.name) / "ranges.cpp"
        path.write_text(source)
        binary = Path(self.tmp.name) / "ranges"
        subprocess.run([self.compiler, "-std=c++20", "-O1", "-o", str(binary), str(path)], check=True)
        out = subprocess.run([str(binary), "ranges"], capture_output=True, text=True, check=True, timeout=30).stdout.splitlines()
        self.assertEqual(["8192/8192/1", "8192/8192/1", "6000/6000/0"], out[0].split())
        self.assertEqual(["whole", "4096", "whole", "4096", "48"], out[1].split())

    def memory_code(self):
        return host_code("struct PlacedDevice32 {", "static void ExtendPaddedRanges32(VkDevice device, std::span<VkMappedMemoryRange> ranges) {")

    def test_object_handles_of_dispatchable_types_are_translated(self):
        handle = "static uint64_t HostObjectHandle32(VkObjectType type, uint64_t handle) {"
        out = self.run_harness("object_handle", OBJECT_HANDLE_HARNESS.replace("HANDLE32", host_code(handle, handle)))
        self.assertEqual(["1"] * 7, out)

    def test_device_groups_reach_the_guest_with_guest_handles(self):
        groups = host_code("struct PhysicalDeviceGroupProperties32 {",
                           "static VkResult EnumeratePhysicalDeviceGroups(PFN_vkEnumeratePhysicalDeviceGroups fn, VkInstance instance, uint32_t* count,")
        out = self.run_harness("device_groups", DEVICE_GROUPS_HARNESS.replace("GROUPS", groups))
        self.assertEqual(["0/2", "5/0/99", "5/1/1/16/0/99", "0/2/2/32/48/1/4660/99/0"], out)

    def test_input_structs_are_released_without_writing_the_guest_struct(self):
        macro = host_macro("#define VULKAN_INPUT_CUSTOM_REPACK(name) ")
        self.assertEqual(["1", "1", "1"], self.run_harness("input_repack", INPUT_REPACK_HARNESS.replace("INPUT_MACRO", macro)))

    def test_a_remembered_slot_keeps_its_first_function(self):
        remember = host_code("static std::mutex RememberMutex;", "static void RememberOnce(Fn*& slot, PFN_vkVoidFunction fn) {")
        self.assertEqual(["1", "1"], self.run_harness("remember", REMEMBER_HARNESS.replace("REMEMBER", remember)))


if __name__ == "__main__":
    unittest.main()
