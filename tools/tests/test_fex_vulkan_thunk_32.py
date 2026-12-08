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
static PFN_vkDestroyCommandPool Host32_vkDestroyCommandPool;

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

// Like another thread allocating from ReusingPool and getting the address the driver just freed
static void Reuse(VkCommandBuffer buffer) {
  Reused = HostObjectToGuest(buffer);
  const VkCommandBuffer allocated[] = {buffer};
  TrackCommandBuffers32(Device, ReusingPool, allocated);
}

static void DriverFreeCommandBuffers(VkDevice, VkCommandPool, uint32_t count, const VkCommandBuffer* buffers) {
  for (uint32_t i = 0; i < count; ++i) {
    Reuse(buffers[i]);
  }
}

static void DriverDestroyCommandPool(VkDevice, VkCommandPool, const VkAllocationCallbacks*) {
  for (auto buffer : PoolBuffers) {
    Reuse(buffer);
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
  FreeCommandBuffers(Device, pool, 1, handles);
  const bool freed = GuestToHostObject(Reused) == first;

  ReusingPool = reinterpret_cast<VkCommandPool>(0x30);
  PoolBuffers = {second};
  fexfn_impl_libvulkan_vkDestroyCommandPool(Device, pool, nullptr);
  const bool destroyed = GuestToHostObject(Reused) == second;
  printf("%d %d\n", freed, destroyed);
}
"""

RELEASE_HARNESS = r"""
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <sys/mman.h>

struct VkBaseInStructure {
  int sType;
  const VkBaseInStructure* pNext;
};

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
        host32 = host_code("static Fn Host32(Fn& resolved, Fn exported) {",
                           "static Fn Host32(Fn& resolved, Fn exported, VkDevice device, const char* name) {")
        pools = host_code("static std::mutex CommandPools32Mutex;",
                          "void fexfn_impl_libvulkan_vkDestroyCommandPool(VkDevice device, VkCommandPool pool, const VkAllocationCallbacks*) {")
        free_body = "  auto HostBuffers = RepackStructArray<false>(num_buffers, buffers);"
        source = (COMMAND_POOL_HARNESS.replace("HANDLE_TABLE", table).replace("HOST32", host32)
                  .replace("COMMAND_POOLS", pools).replace("FREE_BODY", host_code(free_body, free_body)))
        self.assertEqual(["1", "1"], self.run_harness("command_pools", source))

    def test_released_inputs_leave_read_only_guest_structs_alone_and_free_the_host_chain(self):
        release = host_code("static void FreeHostChain(const void* next) {", "static void ReleaseRepackedInput(Guest guest, HostT host) {")
        delete = "void DeleteRepackedStructArray(uint32_t Count, T* HostData, guest_layout<T*>& GuestData) {"
        source = RELEASE_HARNESS.replace("RELEASE_INPUT", release).replace("DELETE_ARRAY", host_code(delete, delete))
        self.assertEqual(["4", "2", "1", "7", "9", "20", "21"], self.run_harness("release", source))


if __name__ == "__main__":
    unittest.main()
