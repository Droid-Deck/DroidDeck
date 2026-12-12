from pathlib import Path
import re
import unittest

RUNTIME = Path(__file__).resolve().parents[1] / "bionic-runtime"
BUILD = RUNTIME / "build.sh"
PLUGINS = RUNTIME / "gst-plugins.txt"


def pin(text, name):
    match = re.search(rf"^{name}=(\S+)$", text, re.M)
    return match.group(1) if match else None


def plugin_names():
    return [line.strip() for line in PLUGINS.read_text().splitlines() if line.strip() and not line.startswith("#")]


class BionicGstLibavTest(unittest.TestCase):
    def setUp(self):
        self.build = BUILD.read_text()

    def test_gst_libav_is_a_1_26_release_with_the_padded_output_fix(self):
        version = pin(self.build, "GST_LIBAV_VERSION")
        self.assertIsNotNone(version)
        major, minor, micro = (int(part) for part in version.split("."))
        self.assertEqual((major, minor), (1, 26))
        self.assertGreaterEqual(micro, 10)
        self.assertRegex(pin(self.build, "GST_LIBAV_SHA256") or "", r"^[0-9a-f]{64}$")

    def test_every_header_package_is_pinned_by_sha256(self):
        debs = re.search(r'^GST_LIBAV_HEADER_DEBS="([^"]*)"', self.build, re.M)
        self.assertIsNotNone(debs)
        entries = debs.group(1).split()
        names = {entry.split("/")[-1].split("_")[0] for entry in entries}
        self.assertEqual(names, {"libgio-2.0-dev", "libgstreamer1.0-dev", "libgstreamer-plugins-base1.0-dev",
                                 "libavcodec-dev", "libavformat-dev", "libavfilter-dev", "libavutil-dev"})
        for entry in entries:
            self.assertRegex(entry, r"^[a-z0-9]/[^/:]+/[^/:]+_arm64\.deb:[0-9a-f]{64}$")
        self.assertRegex(pin(self.build, "GST_LIBAV_DEB_POOL") or "",
                         r"^https://snapshot\.debian\.org/archive/debian/\d{8}T\d{6}Z/pool/main$")

    def test_built_plugin_replaces_the_imagefs_copy_and_links_ffmpeg_7_1(self):
        self.assertNotIn("libav", plugin_names())
        out = '-o "$PACK/lib/gstreamer-1.0/libgstlibav.so"'
        self.assertIn(out, self.build)
        self.assertIn('-L"$IMG"', self.build)
        self.assertIn(r"NEEDED.*\[libavcodec\.so\.61\]", self.build)
        self.assertLess(self.build.index(out), self.build.index("--fill \"$IMG\" --prune lib/gstreamer-1.0"))

    def test_other_imagefs_plugins_stay_packed(self):
        names = plugin_names()
        for plugin in ("coreelements", "debug", "isomp4", "matroska", "playback", "videoconvertscale",
                       "videoparsersbad", "asf", "audioparsers"):
            self.assertIn(plugin, names)
        self.assertEqual(len(names), len(set(names)))


if __name__ == "__main__":
    unittest.main()
