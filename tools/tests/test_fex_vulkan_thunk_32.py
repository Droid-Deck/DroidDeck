import re
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PATCH = REPO / "tools/fex/patches/0030-vulkan-thunk-for-32-bit-guests.patch"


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


if __name__ == "__main__":
    unittest.main()
