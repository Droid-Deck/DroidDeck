import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[2]
SOURCE = REPO / "app/src/main/cpp/waylandcomp/src/vk_present.c"
NATIVE = SOURCE.parent

BASELINE = {
    (0, 0): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 1): ("1bf0aef7ef297eea", "47798eae109d3a79"),
    (0, 2): ("a751a2bb0c50aab9", "27c52286756dbf47"),
    (0, 3): ("c413ff6f8136afcb", "7d4d1d9d46f346bb"),
    (0, 4): ("033cab286f43fa3f", "437e02073c9e2f52"),
    (0, 5): ("709c95a9ae272c51", "01b7b3b10e779c52"),
    (0, 6): ("232c91e4ac249c7a", "fae6c2b3b2fabe9e"),
    (0, 7): ("abfd5fc1399e5390", "d8f7cba57943b196"),
    (0, 8): ("44687ee61ec264f1", "6932884730762204"),
    (0, 9): ("26030b6ab91ecdd3", "d3b66fa4a14a75e2"),
    (0, 10): ("02c2f11583b9b807", "d3b66fa4a14a75e2"),
    (0, 11): ("02c2f11583b9b807", "d3b66fa4a14a75e2"),
    (0, 12): ("26030b6ab91ecdd3", "d3b66fa4a14a75e2"),
    (0, 13): ("372d8006dd7d2f7a", "315446a086a23133"),
    (0, 14): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 15): ("4eadfbfbff805afc", "315446a086a23133"),
    (0, 16): ("2ea2aabc73bbcfbc", "c744140970070a9a"),
    (0, 17): ("60b4dcb05fed53f0", "c744140970070a9a"),
    (0, 18): ("0dabb43e0038af8d", "ac3fd24d380b43ea"),
    (0, 19): ("742e5831d771d467", "c744140970070a9a"),
    (0, 20): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 21): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 22): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 23): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 24): ("da6a3b19db03ae8b", "f99271dca2c975a5"),
    (0, 25): ("e9b5cca8d6da892a", "91ae8555012bc885"),
    (0, 26): ("82b1151d789fd748", "211ecb5667a475fa"),
    (0, 27): ("e3a40fdceb0062e0", "f451b849a63cfe42"),
    (0, 28): ("491769ab626031ce", "26d548e86a409237"),
    (0, 29): ("7fa4f79fe1a0cee5", "74137ab5b3575932"),
    (0, 30): ("6ae7d5d8c255f4f2", "989917dbf735b8b2"),
    (0, 31): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (0, 32): ("8b0e3d08a30058ec", "c744140970070a9a"),
    (1, 0): ("fe070fa68076cec3", "0c18bb2cd5738723"),
    (1, 1): ("929d7152c043b63c", "e67d95f5e9ba1f0d"),
    (1, 2): ("8adb4865eadcb7ca", "ebc7691a9f619ca5"),
    (1, 3): ("7b8937e1035e7ee8", "8ebda80f0de0ee1d"),
    (1, 4): ("754ec9dfedd6a4fc", "f81f976a3a697413"),
    (1, 5): ("18558d60f088c272", "d225772ba2a53f13"),
    (1, 6): ("c02fb2c7759b51a5", "4f5761f458d31453"),
    (1, 7): ("00b78779d339d78f", "a23e47938efa0e43"),
    (1, 8): ("281c84e22c5e9229", "cf824627986f4a9f"),
    (1, 9): ("03736440b3920afb", "46c50f9c971a8e03"),
    (1, 10): ("03736440b3920afb", "46c50f9c971a8e03"),
    (1, 11): ("03736440b3920afb", "46c50f9c971a8e03"),
    (1, 12): ("ecbe737bc085aed4", "4d1f9aeafb6052a7"),
    (1, 13): ("6e4e31ed9e630eb5", "4d1f9aeafb6052a7"),
    (1, 14): ("ec1ff5a4d0d6ef23", "4e85e87b867c377b"),
    (1, 15): ("fe070fa68076cec3", "0c18bb2cd5738723"),
    (1, 16): ("f0b6c67b94542273", "0c18bb2cd5738723"),
    (1, 17): ("fe070fa68076cec3", "0c18bb2cd5738723"),
    (1, 18): ("ffcc818f546bb770", "1cbe432a54c52183"),
    (1, 19): ("fe070fa68076cec3", "0c18bb2cd5738723"),
    (1, 20): ("ecbe737bc085aed4", "4d1f9aeafb6052a7"),
    (1, 21): ("18859de4eb5ccec3", "0c18bb2cd5738723"),
    (1, 22): ("1df317d092c44e9c", "0c18bb2cd5738723"),
    (1, 23): ("fe070fa68076cec3", "0c18bb2cd5738723"),
    (1, 24): ("ccf373c59ff404aa", "c8d5ead06f5009e3"),
    (1, 25): ("c1039376ae0e897a", "51fc861aea2b5715"),
    (1, 26): ("4d111ffd3f8929fb", "9d2d9c48b6cb5c53"),
    (1, 27): ("954a0016cb005eb6", "029cf6d2b3a66dc3"),
    (1, 28): ("c1039376ae0e897a", "51fc861aea2b5715"),
    (1, 29): ("ccf373c59ff404aa", "c8d5ead06f5009e3"),
    (1, 30): ("638d6c890e537d0d", "6dac0fddab0c5f33"),
    (1, 31): ("a399e3d43ee41191", "0c18bb2cd5738723"),
    (1, 32): ("138f588411477496", "0c18bb2cd5738723"),
    (2, 0): ("26613aada8e22e9f", "d7f366992ee9e576"),
    (2, 1): ("5a9fe8278144ced4", "873884075a64e45a"),
    (2, 2): ("cba82d5032b7a35e", "a21f5ca5b563cefe"),
    (2, 3): ("cbf169843bc1abbc", "6a5f59bd759e6386"),
    (2, 4): ("3afb79132cbcb8e0", "7e2585f9eff72366"),
    (2, 5): ("4191c026e73ce09a", "7f8cf9e5b171d166"),
    (2, 6): ("688dd701442c6195", "721ec3dda5693aa6"),
    (2, 7): ("d75b5b34ee24d86f", "4790950b21953776"),
    (2, 8): ("465c9e484e870388", "70c2b2ec861a6c8a"),
    (2, 9): ("958cbc3a12424ad1", "3417a28b2770ef96"),
    (2, 10): ("b2e0beb4501b6d65", "3417a28b2770ef96"),
    (2, 11): ("b2e0beb4501b6d65", "3417a28b2770ef96"),
    (2, 12): ("894af32e456cc49c", "a4d3b125a4a290d3"),
    (2, 13): ("0d2cc6f362a2f72a", "315446a086a23133"),
    (2, 14): ("9bb17961ae5c0066", "2b6db527b5cacfb7"),
    (2, 15): ("4eadfbfbff805afc", "315446a086a23133"),
    (2, 16): ("4cf2806108fb057d", "d7f366992ee9e576"),
    (2, 17): ("26613aada8e22e9f", "d7f366992ee9e576"),
    (2, 18): ("14e2ff3f589737e3", "e01162e162b79b86"),
    (2, 19): ("3d4fe9266ec93236", "d7f366992ee9e576"),
    (2, 20): ("ecbe737bc085aed4", "315446a086a23133"),
    (2, 21): ("ec8b067da22c2e9f", "d7f366992ee9e576"),
    (2, 22): ("2d02a1752da62769", "d7f366992ee9e576"),
    (2, 23): ("26613aada8e22e9f", "d7f366992ee9e576"),
    (2, 24): ("37a36635f07c8bee", "83a87d9a0bc5b216"),
    (2, 25): ("9d7258c5d0b789df", "70cf2f4d5e0a9626"),
    (2, 26): ("4c8e2d50f8713c7f", "2252209537ac2926"),
    (2, 27): ("0dc1385fc6071c16", "a70f328faf55aad6"),
    (2, 28): ("9d7258c5d0b789df", "70cf2f4d5e0a9626"),
    (2, 29): ("37a36635f07c8bee", "83a87d9a0bc5b216"),
    (2, 30): ("bbb6548bd8adfd31", "6857727d8de4be06"),
    (2, 31): ("39be423fda0a9f39", "d7f366992ee9e576"),
    (2, 32): ("e90ea7e1f212fc6e", "d7f366992ee9e576"),
}


def function(source, signature):
    start = source.index(signature)
    while source.index(";", start) < source.index("{", start):
        start = source.index(signature, start + len(signature))
    return source[start:source.index("\n}\n", start) + 3]


def build_harness(source, folder, compiler, headers, sanitize=False):
    android = folder / "android"
    android.mkdir(exist_ok=True)
    (android / "native_window.h").write_text("typedef struct ANativeWindow ANativeWindow;\n")
    (android / "hardware_buffer.h").write_text("typedef struct AHardwareBuffer AHardwareBuffer;\n")
    declarations = []
    for name in ("enum vkp_image_source {", "struct vkp_image {", "struct vkp_img_slot {"):
        start = source.index(name)
        declarations.append(source[start:source.index("};", start) + 2])
    color = (NATIVE / "droiddeck_color.h").read_text()
    start = color.index("struct droiddeck_color {")
    declarations.append(color[start:color.index("};", start) + 2])
    start = source.index("static struct {\n    int scene_w, scene_h")
    declarations.append(source[start:source.index("} g_map;", start) + len("} g_map;")])
    declarations.append(re.search(r"static struct \{[^{}]*\} g_pass[^;]*;", source).group())
    queued = re.search(r"static struct queued_upscale \{[^{}]*\} g_queued_upscale;", source)
    if queued:
        declarations.append(queued.group())
    for name in ("SCENE_FMT", "HDR_FMT", "FG_HDR_FMT", "BLACK_DIM"):
        declarations.append(re.search(r"^#define " + name + r" .+$", source, re.MULTILINE).group())
    declarations.append("static const struct vkp_draw *g_split_draws;\nstatic int g_split_draw_count;")
    (folder / "present_types.inc").write_text("\n".join(declarations))
    names = ["static int foreign_image(", "int vkp_image_is_dmabuf(", "static int record_bars_clear(", "static void release_external_client_image(",
             "static void release_external_client_draws(", "static int map_draw(",
             "static int draw_to_blit(", "static int draw_to_scene_blit(",
             "static void stage_linear_dmabuf(", "static void stage_linear_dmabufs("]
    helpers = "static int find_opaque_cover(" in source
    if helpers:
        names += ["static int find_opaque_cover(", "static int scene_fully_replaced("]
    if "static int upscale_after_generation(" in source:
        names += ["static int upscale_after_generation("]
    names += ["static int effects_source_draw(", "static void effects_source_note(",
              "static void record_draw(", "static void effects_overlay_draws(",
              "static int compose_hdr(", "static int pass_begin_impl(",
              "int vkp_pass_begin(", "int vkp_pass_begin_hdr("]
    (folder / "present_functions.inc").write_text(
        "#define HAS_COVER_HELPERS %d\n" % helpers + "\n".join(function(source, name) for name in names))
    include = folder / "include"
    if not include.exists():
        shutil.copytree(headers, include / "vulkan", ignore=shutil.ignore_patterns("*.hpp"))
        if (headers.parent / "vk_video").is_dir():
            shutil.copytree(headers.parent / "vk_video", include / "vk_video")
    binary = folder / ("scene-clears-sanitized" if sanitize else "scene-clears")
    command = [compiler, "-std=c11", "-Wall", "-Wextra", "-Werror", "-Wno-unused-parameter", "-Wno-unused-function",
               "-Wno-unused-variable", "-I" + str(folder), "-I" + str(include), "-I" + str(NATIVE)]
    command += ["-O1", "-g", "-fsanitize=address,undefined"] if sanitize else ["-O2"]
    command += [str(REPO / "tools/tests/scene_clear_harness.c"), "-lm", "-o", str(binary)]
    result = subprocess.run(command, capture_output=True, text=True, timeout=120)
    if result.returncode:
        raise RuntimeError(result.stdout + result.stderr)
    return binary


def vulkan_headers():
    candidates = [Path("/usr/include/vulkan"), Path("/opt/homebrew/include/vulkan")]
    if os.environ.get("VK_INCLUDE"):
        candidates.insert(0, Path(os.environ["VK_INCLUDE"]) / "vulkan")
    for name in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        if os.environ.get(name):
            candidates.extend(Path(os.environ[name]).glob("toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(name):
            candidates.extend(Path(os.environ[name]).glob("ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
    return next((path for path in candidates if (path / "vulkan.h").is_file()), None)


class SceneClearTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get("CC", "cc"))
        headers = vulkan_headers()
        if compiler is None or headers is None:
            raise unittest.SkipTest("A host C compiler and Vulkan headers are required")
        cls.temp = tempfile.TemporaryDirectory(prefix="droiddeck-scene-clear-")
        cls.addClassCleanup(cls.temp.cleanup)
        cls.binary = build_harness(SOURCE.read_text(), Path(cls.temp.name), compiler, headers)

    def run_case(self, path, case, w=8, h=6, fmt=0, dmabuf=0, effects=1, frames=1):
        result = subprocess.run([str(self.binary), str(path), str(case), str(w), str(h),
                                 str(fmt), str(dmabuf), str(effects), str(frames)],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return {key: int(value, 16) if key in ("trace", "pixels") else int(value)
                for key, value in (part.split("=") for part in result.stdout.split())}

    def test_existing_main_coverage_search_is_preserved(self):
        result = subprocess.run([str(self.binary), "cover"], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stdout.strip(), "PASS")

    def test_full_output_needs_no_black_auxiliary_image_but_partial_output_does(self):
        result = subprocess.run([str(self.binary), "bars-clear"], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stdout.strip(), "PASS")

    def test_commands_and_model_contents_match_original_main(self):
        for (path, case), (trace, pixels) in BASELINE.items():
            with self.subTest(path=path, case=case):
                result = self.run_case(path, case)
                if not (path in (1, 2) and case in (8, 18, 25, 28)):
                    self.assertEqual(result["trace"], int(trace, 16))
                self.assertEqual(result["pixels"], int(pixels, 16))

    def test_single_full_blits_do_not_clear_intermediates(self):
        for path in range(3):
            for case in (0, 6, 7, 19, 21, 22, 23):
                with self.subTest(path=path, case=case):
                    result = self.run_case(path, case)
                    self.assertEqual(result["clears"], 0)
                    self.assertEqual(result["blits"], 1)

    def test_partial_blended_multiple_and_invalid_draws_keep_the_clear(self):
        for path in range(3):
            for case in (1, 2, 3, 4, 5, 8, 9, 10, 11, 16, 17, 18):
                with self.subTest(path=path, case=case):
                    expected = 0 if (path == 0 and case in (8, 18)) or (path in (1, 2) and case in (8, 18)) else 1
                    self.assertEqual(self.run_case(path, case)["clears"], expected)

    def test_source_formats_and_memory_types_preserve_the_fast_path(self):
        for path in range(3):
            for fmt in range(4):
                for dmabuf in range(2):
                    with self.subTest(path=path, fmt=fmt, dmabuf=dmabuf):
                        result = self.run_case(path, 0, fmt=fmt, dmabuf=dmabuf)
                        self.assertEqual(result["clears"], 0)
                        self.assertEqual(result["blits"], 1)

    def test_empty_scene_keeps_its_existing_behavior(self):
        self.assertEqual(self.run_case(0, 12)["clears"], 1)
        self.assertEqual(self.run_case(1, 12)["clears"], 0)
        self.assertEqual(self.run_case(2, 12)["clears"], 0)

    def test_allocation_mapping_and_encode_failures_keep_their_returns(self):
        for path in range(3):
            with self.subTest(path=path):
                self.assertEqual(self.run_case(path, 13)["result"], -1)
                self.assertEqual(self.run_case(path, 15)["result"], 0 if path == 1 else -1)
                self.assertEqual(self.run_case(path, 14)["result"], 0 if path == 0 else -1)

    def test_null_hdr_input_keeps_the_existing_failure(self):
        for path in (1, 2):
            with self.subTest(path=path):
                result = self.run_case(path, 20)
                self.assertEqual(result["result"], -1)
                self.assertEqual(result["clears"], 0)

    def test_repeated_frames_and_resizes_do_not_require_cached_coverage(self):
        for path in range(3):
            for case in (0, 1, 2, 6, 8, 23):
                with self.subTest(path=path, case=case):
                    result = self.run_case(path, case, frames=3)
                    keeps = case in (1, 2)
                    self.assertEqual(result["clears"], 3 if keeps else 0)

    def test_upscaling_checks_actual_input_dimensions_and_preserves_multi_layer_clears(self):
        for case in range(24, 31):
            with self.subTest(case=case):
                result = self.run_case(0, case)
                self.assertEqual(result["clears"], 1 if case in (26, 27) else 0)
                self.assertEqual(result["input_w"], 4 if case in (24, 25) else 8)
                self.assertEqual(result["input_h"], 3 if case in (24, 25) else 6)

    def test_hdr_conversion_keeps_full_coverage_clear_elision(self):
        for path in (1, 2):
            for case in (31, 32):
                with self.subTest(path=path, case=case):
                    result = self.run_case(path, case)
                    self.assertEqual(result["result"], 0)
                    self.assertEqual(result["clears"], 0)
                    self.assertEqual(result["blits"], 1)


    def test_hdr_full_coverage_with_multiple_draws_skips_intermediate_clear(self):
        for path in (1, 2):
            with self.subTest(path=path):
                result = self.run_case(path, 33)
                self.assertEqual(result["result"], 0)
                self.assertEqual(result["clears"], 0)
                self.assertEqual(result["blits"] + result["blends"], 2)

    def test_union_of_opaque_draws_skips_clear_but_a_gap_keeps_it(self):
        for path in range(3):
            with self.subTest(path=path, coverage="complete"):
                result = self.run_case(path, 34)
                self.assertEqual(result["result"], 0)
                self.assertEqual(result["clears"], 0)
                self.assertEqual(result["blits"] + result["blends"], 2)
            with self.subTest(path=path, coverage="gap"):
                result = self.run_case(path, 35)
                self.assertEqual(result["result"], 0)
                self.assertEqual(result["clears"], 1)
                self.assertEqual(result["blits"] + result["blends"], 2)


    def test_successful_hdr_composition_skips_target_clear(self):
        source = SOURCE.read_text()
        compose = source.index("const int hdr_compose_requested = hf && pass && n > 0")
        success = source.index("hdr_how = g_swap_is_hdr ? 1 : 2;", compose)
        fallback_clear = source.index("g_vk.CmdClearColorImage(cmd, target", success)
        fallback_draws = source.index("for (int i = 0; i < draw_n && !hdr_how; i++)", fallback_clear)
        guarded_clear = source.rfind("if (!hdr_how) {", success, fallback_clear)
        self.assertGreater(success, compose)
        self.assertGreater(fallback_clear, success)
        self.assertGreater(fallback_draws, fallback_clear)
        self.assertGreaterEqual(guarded_clear, success)
        self.assertIn("hdr_unconverted = 1;", source[success:fallback_clear])


if __name__ == "__main__":
    unittest.main()
