import re
import struct
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RELR_TAGS = {36, 0x6FFFE000}
RELR_MIN_SDK = 28


def packed_relocations(data):
    if data[:6] != b"\x7fELF\x02\x01":
        return False
    phoff = struct.unpack_from("<Q", data, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54)
    for index in range(phnum):
        kind, _, offset, _, _, size = struct.unpack_from("<IIQQQQ", data, phoff + index * phentsize)
        if kind == 2:
            tags = (struct.unpack_from("<Q", data, offset + at)[0] for at in range(0, size, 16))
            return any(tag in RELR_TAGS for tag in tags)
    return False


def elf(tag):
    header = bytearray(64)
    header[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<Q", header, 32, 64)
    struct.pack_into("<HH", header, 54, 56, 1)
    dynamic = struct.pack("<QQQQ", tag, 0, 0, 0)
    return bytes(header) + struct.pack("<IIQQQQQQ", 2, 0, 120, 0, 0, len(dynamic), 0, 0) + dynamic


class NativeRelocations(unittest.TestCase):
    def test_detects_both_relr_tags_only(self):
        self.assertTrue(packed_relocations(elf(36)))
        self.assertTrue(packed_relocations(elf(0x6FFFE000)))
        self.assertFalse(packed_relocations(elf(7)))

    def test_tracked_libraries_load_on_the_minimum_android_version(self):
        minimum = int(re.search(r"minSdkVersion\s+(\d+)", (ROOT / "app/build.gradle").read_text()).group(1))
        if minimum >= RELR_MIN_SDK:
            self.skipTest("the minimum Android version applies RELR")
        inventory = (ROOT / "tools/provenance/prebuilt.json").read_text()
        libraries = re.findall(r'"path": "(app/src/main/jniLibs/[^"]+\.so)"', inventory)
        self.assertTrue(libraries)
        self.assertEqual([], [name for name in libraries if packed_relocations((ROOT / name).read_bytes())])

    def test_the_wayland_server_is_linked_without_relr(self):
        text = (ROOT / "app/src/main/cpp/waylandcomp/wayland-server/CMakeLists.txt").read_text()
        self.assertIn("-Wl,--pack-dyn-relocs=none", text)

    def test_the_audio_helpers_are_built_for_the_minimum_android_version(self):
        minimum = re.search(r"minSdkVersion\s+(\d+)", (ROOT / "app/build.gradle").read_text()).group(1)
        relay = (ROOT / "tools/directaudio/build-relay.sh").read_text()
        sinks = (ROOT / "tools/aaudio-sink/build.sh").read_text().replace("${API}", re.search(
            r"^API=(\d+)$", (ROOT / "tools/aaudio-sink/build.sh").read_text(), re.M).group(1))
        for script in (relay, sinks):
            self.assertEqual({minimum}, set(re.findall(r"aarch64-linux-android(\d+)-clang", script)))
            self.assertIn("-Werror=unguarded-availability", script)


if __name__ == "__main__":
    unittest.main()
