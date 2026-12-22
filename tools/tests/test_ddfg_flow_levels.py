import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
CHAIN = ROOT / "app/src/main/cpp/framegen/ddfg"


class DdfgFlowLevelsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get("CXX", "c++"))
        if compiler is None:
            raise unittest.SkipTest("A host C++ compiler is required")
        candidates = [Path("/usr/include/vulkan"), Path("/opt/homebrew/include/vulkan")]
        for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
            if os.environ.get(key):
                candidates.extend(Path(os.environ[key]).glob("toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
        for sdk in {Path(os.environ.get("ANDROID_HOME", "/nonexistent")),
                    Path(os.environ.get("ANDROID_SDK_ROOT", "/nonexistent")),
                    Path.home() / "Library/Android/sdk", Path.home() / "Android/Sdk"}:
            candidates.extend(sdk.glob("ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
        headers = next((p for p in candidates if (p / "vulkan.h").is_file()), None)
        if headers is None:
            raise unittest.SkipTest("Vulkan headers from the Android NDK or system SDK are required")
        cls.temp = tempfile.TemporaryDirectory(prefix="droiddeck-ddfg-levels-")
        cls.addClassCleanup(cls.temp.cleanup)
        work = Path(cls.temp.name)
        shutil.copytree(headers, work / "include/vulkan", ignore=shutil.ignore_patterns("*.hpp"))
        if (headers.parent / "vk_video").is_dir():
            shutil.copytree(headers.parent / "vk_video", work / "include/vk_video")
        cls.binary = work / "ddfg-flow-levels"
        build = subprocess.run([
            compiler, "-std=c++17", "-O2", "-Wall", "-Wextra",
            "-Wno-missing-field-initializers", "-Wno-misleading-indentation",
            "-I" + str(work / "include"), "-I" + str(CHAIN),
            str(ROOT / "tools/tests/ddfg_flow_levels_harness.cpp"), str(CHAIN / "framegen.cpp"),
            str(CHAIN / "ddfg_engine.cpp"),
            "-o", str(cls.binary),
        ], capture_output=True, text=True, timeout=120)
        if build.returncode:
            raise RuntimeError(build.stdout + build.stderr)

    def run_case(self, mode="resources", model=4, preset=2, width=1280, height=720, generations=1, repeats=1):
        result = subprocess.run([
            str(self.binary), mode, str(model), str(preset), str(width), str(height),
            str(generations), str(repeats),
        ], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(result.stdout.startswith("PASS "), result.stdout)
        return dict(re.findall(r"(\w+)=(\w+)", result.stdout))

    def test_each_model_and_preset_allocates_only_solved_flow_levels(self):
        for model in (3, 4):
            for preset, finest in enumerate((1, 2, 3)):
                with self.subTest(model=model, preset=preset):
                    values = self.run_case(model=model, preset=preset)
                    self.assertEqual(int(values["images"]), 32 - 2 * finest)
                    self.assertEqual(int(values["buffers"]), 18 - finest)
                    self.assertEqual(int(values["sets"]), 108 - 10 * finest)

    def test_default_preset_saves_the_exact_high_resolution_flow_payload(self):
        for width, height in ((1280, 720), (1920, 1080), (2560, 1440)):
            with self.subTest(width=width, height=height):
                values = self.run_case(width=width, height=height)
                pixels = lambda level: max(width >> level, 1) * max(height >> level, 1)
                luma_bytes = 4 * (2 * sum(pixels(l) for l in range(7)) +
                                  sum(pixels(l) for l in range(3, 7)))
                flow_bytes = 8 * (sum(pixels(l) for l in range(3, 7)) +
                                  2 * width * height + 2 * pixels(3))
                self.assertEqual(int(values["bytes"]), luma_bytes + flow_bytes)

    def test_small_and_odd_extents_keep_valid_bindings_and_dispatch_sizes(self):
        for width, height in ((1, 1), (17, 9), (135, 73)):
            for preset in range(3):
                with self.subTest(width=width, height=height, preset=preset):
                    self.run_case(width=width, height=height, preset=preset)

    def test_two_three_and_four_times_generation_keep_the_same_dispatch_schedule(self):
        for model in (3, 4):
            for preset in range(3):
                for generations in (1, 2, 3):
                    with self.subTest(model=model, preset=preset, generations=generations):
                        self.run_case("record", model=model, preset=preset, generations=generations, repeats=3)

    def test_resize_rebuilds_every_solved_level(self):
        for preset in range(3):
            with self.subTest(preset=preset):
                self.run_case("resize", preset=preset, generations=3, repeats=3)

    def test_live_preset_changes_rebuild_the_level_range(self):
        for model in (3, 4):
            with self.subTest(model=model):
                self.run_case("preset", model=model, generations=3, repeats=4)

    def test_many_resizes_do_not_accumulate_scratch_resources(self):
        for model in (3, 4):
            for preset in range(3):
                with self.subTest(model=model, preset=preset):
                    self.run_case("resize", model=model, preset=preset, generations=3, repeats=16)

    def test_same_size_engine_restarts_use_fresh_scratch(self):
        self.run_case("restart", generations=3, repeats=8)

    def test_instances_do_not_share_or_destroy_each_others_scratch(self):
        self.run_case("instances", generations=3, repeats=3)

    def test_engine_teardown_waits_before_destroying_its_input_ring(self):
        self.run_case("engine", generations=3)

    def test_failed_gpu_wait_stops_recording_and_retains_resources(self):
        for mode in ("idle-failure", "destroy-failure", "engine-failure"):
            with self.subTest(mode=mode):
                self.run_case(mode, generations=3)

    def test_descriptor_pool_reset_failure_does_not_free_live_scratch(self):
        self.run_case("reset-failure", generations=3)

    def test_partial_resize_allocation_is_cleaned_up(self):
        self.run_case("partial", generations=3)

    def test_steady_frames_and_same_size_prepare_add_no_gpu_waits(self):
        self.run_case("steady", generations=3, repeats=10)

    def test_scope_exit_releases_resources_without_an_explicit_destroy(self):
        self.run_case("automatic", generations=3, repeats=3)

    def test_steady_engine_frames_reuse_previous_luminance_pyramid(self):
        for model in (3, 4):
            for preset, finest in enumerate((1, 2, 3)):
                for generations in (1, 2, 3):
                    with self.subTest(model=model, preset=preset, generations=generations):
                        values = self.run_case("reuse", model=model, preset=preset,
                                               generations=generations, repeats=4)
                        expected_cold = 27 - finest + generations
                        self.assertEqual(int(values["cold"]), expected_cold)
                        self.assertEqual(int(values["steady"]), expected_cold - 7)
                        self.assertEqual(int(values["steady_barriers"]),
                                         int(values["cold_barriers"]) - 7)

    def test_reused_pyramid_feeds_global_motion_prewarp_on_both_banks(self):
        for model in (3, 4):
            for preset in range(3):
                for generations in (1, 3):
                    with self.subTest(model=model, preset=preset, generations=generations):
                        self.run_case("reuse-prewarp", model=model, preset=preset,
                                      generations=generations, repeats=5)

    def test_pyramid_reuse_recovers_from_aborts_skips_resets_preset_and_resize(self):
        for model in (3, 4):
            for preset in range(3):
                for generations in (1, 3):
                    with self.subTest(model=model, preset=preset, generations=generations):
                        self.run_case("reuse-edge-cases", model=model, preset=preset,
                                      generations=generations, repeats=3)

    def test_bridge_aborted_recording_is_not_committed_after_ring_rebuild(self):
        compiler = shutil.which(os.environ.get("CC", "cc"))
        if compiler is None:
            self.skipTest("A host C compiler is required")
        src = ROOT / "app/src/main/cpp/waylandcomp/src"
        harness = r'''
#include <assert.h>
#include <stdarg.h>
#include <stdint.h>
#include <string.h>
#include "framegen_bridge.h"
#include "framegen_fit.h"
#include "framegen_engine.h"
#include "vk_loader.h"
#include "vk_present.h"

static uintptr_t next_handle = 1;
static int timing_submits, timing_completes, timing_aborts, generated_calls;
static uint32_t plan_count, unwritten = UINT32_MAX;
static int plans, inputs, failed_wait, wait_calls, stops, destroys, reject_format;

void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
uint64_t droiddeck_game_frames(void) { return 0; }
int vkp_completion_unknown(void) { return 0; }
int vkp_framegen_wait_idle(void) { wait_calls++; return !failed_wait; }
int vkp_queue_supported(void) { return 1; }
void vkp_effects_forget_image(VkImage img) { (void)img; }
VkImageView vkp_effects_framegen_image_view(VkImage img, int w, int h, VkFormat fmt) {
    (void)img; (void)w; (void)h; (void)fmt; return VK_NULL_HANDLE;
}
void sc_layer_timeline(int64_t *vsync, int64_t *period) { *vsync = 0; *period = 0; }

const void *fge_probe(PFN_vkGetInstanceProcAddr g, VkInstance i, VkPhysicalDevice p, VkFormat f) {
    (void)g; (void)i; (void)p; (void)f; return &next_handle;
}
void fge_device_lost(void) {}
void fge_device_ready(PFN_vkGetInstanceProcAddr g, VkInstance i, VkPhysicalDevice p,
                      VkDevice d, VkQueue q, uint32_t qf, int fe) {
    (void)g; (void)i; (void)p; (void)d; (void)q; (void)qf; (void)fe;
}
int fge_caps_ok(int kind) { (void)kind; return 1; }
const char *fge_caps_reason(int kind) { (void)kind; return "ok"; }
int fge_format_ok(int kind, VkFormat fmt) { (void)kind; (void)fmt; return 1; }
int fge_engine_available(int kind) { (void)kind; return 1; }
int fge_start(int kind, const char *cache) { (void)kind; (void)cache; return 0; }
void fge_stop(void) { stops++; }
int fge_unavailable(void) { return reject_format; }
int fge_configure(uint32_t m, uint32_t t, float f, float hz, int model, int preset) {
    (void)m; (void)t; (void)f; (void)hz; (void)model; (void)preset; return 1;
}
int fge_prepare(uint32_t w, uint32_t h, VkFormat fmt) { (void)w; (void)h; (void)fmt; return !reject_format; }
uint32_t fge_plan(uint32_t cap, uint64_t seq, float rate) {
    plans++;
    (void)seq; (void)rate; return plan_count < cap ? plan_count : cap;
}
void fge_process(VkCommandBuffer cmd, VkImage s, VkImageView sv, uint32_t w, uint32_t h,
                 VkFormat fmt, uint64_t seq, uint32_t gens) {
    inputs++;
    (void)cmd; (void)s; (void)sv; (void)w; (void)h; (void)fmt; (void)seq; (void)gens;
}
int fge_generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
                 uint32_t w, uint32_t h) {
    (void)cmd; (void)count; (void)img; (void)view; (void)w; (void)h;
    generated_calls++;
    return g != unwritten;
}
void fge_timing_submitted(void) { timing_submits++; }
void fge_timing_completed(void) { timing_completes++; }
void fge_timing_aborted(void) { timing_aborts++; }
void fge_forget_targets(void) {}
void fge_history_lost(void) {}
void fge_set_layer_timing(int layer) { (void)layer; }
void fge_set_phases(const float *phases, uint32_t count) { (void)phases; (void)count; }
float fge_phase(uint32_t index, uint32_t count) { return (float)(index + 1) / (float)(count + 1); }
uint32_t fge_pacer_plan(uint32_t m, int64_t p, int64_t v, int64_t i, uint32_t max_g,
                        int64_t *pn, float *ph) {
    (void)m; (void)p; (void)v; (void)i; (void)max_g; (void)pn; (void)ph; return 0;
}
void fge_pacer_completed(int64_t issue, int64_t done) { (void)issue; (void)done; }
void fge_pacer_shown(int64_t planned, int64_t shown) { (void)planned; (void)shown; }
void fge_pacer_reset(void) {}
void fge_pacer_last(uint32_t *skipped, int *held) { *skipped = 0; *held = 0; }
void fge_telemetry(float *a, float *s, float *t) { *a = 0; *s = 0; *t = -1; }
void fge_configure_lsfg_npu(int on, const char *dsp, const char *params) { (void)on; (void)dsp; (void)params; }
int fge_lsfg_npu_active(void) { return 0; }
uint32_t fge_lsfg_npu_frame(VkCommandBuffer c, VkImage s, uint32_t p, const VkImage *i,
                            const VkImageView *v, uint32_t cap, uint32_t ser) {
    (void)c; (void)s; (void)p; (void)i; (void)v; (void)cap; (void)ser; return 0;
}
int fge_lsfg_npu_queues(void) { return 0; }
VkImage fge_lsfg_npu_queued_image(uint32_t w, uint32_t h, VkFormat fmt) {
    (void)w; (void)h; (void)fmt; return VK_NULL_HANDLE;
}
int fge_lsfg_npu_queue_ready(int make_room) { (void)make_room; return 0; }
int fge_lsfg_npu_queue_peek(int make_room, uint32_t *w, uint32_t *h, uint32_t *ngen) {
    (void)make_room; (void)w; (void)h; (void)ngen; return 0;
}
uint32_t fge_lsfg_npu_queue_out(VkCommandBuffer c, const VkImage *i, const VkImageView *v,
                                uint32_t cap, VkImage *r, uint32_t *w, uint32_t *h) {
    (void)c; (void)i; (void)v; (void)cap; (void)r; (void)w; (void)h; return 0;
}
void fge_lsfg_npu_queue_drop(void) {}
int fge_lsfg_npu_answer_fd(void) { return -1; }
void fge_lsfg_npu_set_t2_callbacks(const fge_t2_callbacks *cb) { (void)cb; }
void fge_lsfg_npu_set_hud_hold(int on) { (void)on; }
void fge_lsfg_npu_t2_set_rot(int rot) { (void)rot; }
int fge_lsfg_npu_t2_supported(uint32_t w, uint32_t h) { (void)w; (void)h; return 0; }
int fge_lsfg_npu_t2_submit(const fge_t2_buf *in, VkFence f, uint32_t w, uint32_t h,
                           uint32_t planned, uint32_t serial) {
    (void)in; (void)f; (void)w; (void)h; (void)planned; (void)serial; return -1;
}
int fge_lsfg_npu_t2_take(int make_room, fge_t2_done *out) { (void)make_room; (void)out; return 0; }
void fge_lsfg_npu_t2_forget_fd(int fd) { (void)fd; }
void fge_frame_done(void) {}
void fge_idle(void) {}
const char *fge_engine_name(int kind) { (void)kind; return "DD-FG Native"; }
const char *fge_build_info(void) { return "test"; }

static VkResult create_image(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out) {
    (void)d; (void)ci; (void)a; *out = (VkImage)++next_handle; return VK_SUCCESS;
}
static void destroy_image(VkDevice d, VkImage i, const VkAllocationCallbacks *a) { destroys++; (void)d; (void)i; (void)a; }
static VkResult create_view(VkDevice d, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *a, VkImageView *out) {
    (void)d; (void)ci; (void)a; *out = (VkImageView)++next_handle; return VK_SUCCESS;
}
static void destroy_view(VkDevice d, VkImageView v, const VkAllocationCallbacks *a) { (void)d; (void)v; (void)a; }
static void image_reqs(VkDevice d, VkImage i, VkMemoryRequirements *r) {
    (void)d; (void)i; memset(r, 0, sizeof(*r)); r->size = 64; r->memoryTypeBits = 1;
}
static VkResult alloc_mem(VkDevice d, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *out) {
    (void)d; (void)ai; (void)a; *out = (VkDeviceMemory)++next_handle; return VK_SUCCESS;
}
static void free_mem(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) { (void)d; (void)m; (void)a; }
static VkResult bind_img(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o) {
    (void)d; (void)i; (void)m; (void)o; return VK_SUCCESS;
}
static void barrier(VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags d, VkDependencyFlags f,
                    uint32_t mc, const VkMemoryBarrier *m, uint32_t bc, const VkBufferMemoryBarrier *b,
                    uint32_t ic, const VkImageMemoryBarrier *i) {
    (void)c; (void)s; (void)d; (void)f; (void)mc; (void)m; (void)bc; (void)b; (void)ic; (void)i;
}

static PFN_vkVoidFunction device_proc(VkDevice d, const char *name) {
    (void)d;
    if (!strcmp(name, "vkCreateImage")) return (PFN_vkVoidFunction)create_image;
    if (!strcmp(name, "vkDestroyImage")) return (PFN_vkVoidFunction)destroy_image;
    if (!strcmp(name, "vkCreateImageView")) return (PFN_vkVoidFunction)create_view;
    if (!strcmp(name, "vkDestroyImageView")) return (PFN_vkVoidFunction)destroy_view;
    if (!strcmp(name, "vkGetImageMemoryRequirements")) return (PFN_vkVoidFunction)image_reqs;
    if (!strcmp(name, "vkAllocateMemory")) return (PFN_vkVoidFunction)alloc_mem;
    if (!strcmp(name, "vkFreeMemory")) return (PFN_vkVoidFunction)free_mem;
    if (!strcmp(name, "vkBindImageMemory")) return (PFN_vkVoidFunction)bind_img;
    if (!strcmp(name, "vkCmdPipelineBarrier")) return (PFN_vkVoidFunction)barrier;
    return NULL;
}
static void mem_props(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *p) {
    (void)pd; memset(p, 0, sizeof(*p));
    p->memoryTypeCount = 1;
    p->memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
}
struct vk_api g_vk = {device_proc, mem_props};

int main(void) {
    VkImage gens[VKP_FG_MAX_GENERATIONS];
    VkDevice dev = (VkDevice)++next_handle;
    VkQueue queue = (VkQueue)++next_handle;
    vkp_framegen_device_ready(dev, queue, 0, 1);
    vkp_framegen_set_engine(VKP_FG_ENGINE_DDFG);
    vkp_framegen_set_armed(1, 2, 0);
    vkp_framegen_set_layer_timing(1);

    plan_count = 1;
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 0);
    assert(timing_aborts == 0);

    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 1);
    vkp_framegen_timing_aborted();
    assert(timing_aborts == 1);
    vkp_framegen_set_armed(1, 3, 0);
    plan_count = 2;
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 0);
    assert(timing_aborts == 1);

    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 2);
    vkp_framegen_set_armed(1, 4, 0);
    plan_count = 3;
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 0);
    assert(timing_aborts == 2);

    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 3);
    vkp_framegen_timing_submitted();
    vkp_framegen_timing_completed();
    assert(timing_submits == 1 && timing_completes == 1 && timing_aborts == 2);
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 3);
    assert(timing_aborts == 2);

    /* A target the engine could not write is not shown, nor any after it; the engine still sees every call. */
    unwritten = 1;
    const int before = generated_calls;
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 1);
    assert(generated_calls - before == 3);
    unwritten = 0;
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 0);
    unwritten = UINT32_MAX;
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 3);

    vkp_framegen_timing_completed();
    vkp_framegen_set_engine(VKP_FG_ENGINE_LSFG);
    vkp_framegen_set_lsfg_cache_path("test");
    vkp_framegen_set_armed(1, 2, 0);
    assert(vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens) == 0);
    struct framegen_cadence game = {0};
    plans = inputs = generated_calls = 0;
    for (int i = 0; i < 60; i++) {
        vkp_framegen_set_room(framegen_room(&game, i + 1, i / 2, i * 1000000000LL / 60, 60000));
        int n = vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens);
        assert(n == !(i % 2));
        vkp_framegen_timing_completed();
    }
    assert(plans == 30 && inputs == 30 && generated_calls == 30);

    failed_wait = 1;
    wait_calls = stops = destroys = 0;
    vkp_framegen_set_room(0);
    assert(!vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 640, 360, VK_FORMAT_R8G8B8A8_UNORM, gens));
    assert(wait_calls == 1 && !stops && !destroys && plans == 30);
    vkp_framegen_set_engine(VKP_FG_ENGINE_LSFG);
    reject_format = 1;
    assert(!vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 640, 360, VK_FORMAT_R16G16B16A16_SFLOAT, gens));
    assert(wait_calls == 2 && !stops && !destroys);
    vkp_framegen_set_engine(VKP_FG_ENGINE_DDFG);
    assert(!vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 640, 360, VK_FORMAT_R8G8B8A8_UNORM, gens));
    assert(wait_calls == 3 && !stops && !destroys);
    failed_wait = reject_format = 0;
    assert(!vkp_framegen_run((VkCommandBuffer)1, (VkImage)1, VK_NULL_HANDLE, 640, 360, VK_FORMAT_R8G8B8A8_UNORM, gens));
    assert(wait_calls == 4 && stops == 1 && destroys == 1);
    vkp_framegen_device_lost();
    return 0;
}
'''
        with tempfile.TemporaryDirectory(prefix="droiddeck-ddfg-bridge-") as tmp:
            folder = Path(tmp)
            for name in ("framegen_bridge.c", "framegen_bridge.h", "framegen_engine.h", "framegen_fit.h"):
                shutil.copy(src / name, folder / name)
            (folder / "vk_loader.h").write_text(
                "#include <vulkan/vulkan.h>\n"
                "struct vk_api {\n"
                "    PFN_vkGetDeviceProcAddr GetDeviceProcAddr;\n"
                "    PFN_vkGetPhysicalDeviceMemoryProperties GetPhysicalDeviceMemoryProperties;\n"
                "};\n"
                "extern struct vk_api g_vk;\n"
            )
            (folder / "vk_present.h").write_text(
                "int vkp_completion_unknown(void);\n"
                "int vkp_framegen_wait_idle(void);\n"
                "int vkp_queue_supported(void);\n"
            )
            (folder / "effects_chain.h").write_text(
                "#include <vulkan/vulkan.h>\n"
                "void vkp_effects_forget_image(VkImage img);\n"
                "VkImageView vkp_effects_framegen_image_view(VkImage img, int w, int h, VkFormat fmt);\n"
            )
            (folder / "sc_layer.h").write_text(
                "#include <stdint.h>\n"
                "void sc_layer_timeline(int64_t *vsync, int64_t *period);\n"
            )
            (folder / "android").mkdir()
            (folder / "android/log.h").write_text(
                "#define ANDROID_LOG_DEBUG 3\n#define __android_log_print(...) ((void)0)\n"
            )
            (folder / "android/native_window.h").write_text("typedef struct ANativeWindow ANativeWindow;\n")
            (folder / "android/hardware_buffer.h").write_text("typedef struct AHardwareBuffer AHardwareBuffer;\n")
            (folder / "sys").mkdir()
            (folder / "sys/system_properties.h").write_text(
                "#define PROP_VALUE_MAX 92\n"
                "static inline int __system_property_get(const char *name, char *value) { (void)name; value[0] = 0; return 0; }\n"
            )
            (folder / "harness.c").write_text(harness)
            binary = folder / "bridge_test"
            build = subprocess.run([
                compiler, "-std=c11", "-Wall", "-Wextra", "-Werror",
                "-Wno-unused-parameter", "-Wno-missing-field-initializers",
                "-I", str(folder), "-I", str(Path(self.temp.name) / "include"),
                str(folder / "framegen_bridge.c"), str(folder / "harness.c"),
                "-o", str(binary), "-lpthread",
            ], capture_output=True, text=True, timeout=120)
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)


if __name__ == "__main__":
    unittest.main()
