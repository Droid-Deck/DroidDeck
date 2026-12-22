import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
LAYER = ROOT / "tools/upscale/layer"

HARNESS = r'''
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static int64_t now_ns = 1000000000LL;
static void (*on_sleep)(void);

static int fake_gettime(clockid_t id, struct timespec *t) {
    (void)id;
    t->tv_sec = now_ns / 1000000000LL;
    t->tv_nsec = now_ns % 1000000000LL;
    return 0;
}

static int fake_nanosleep(clockid_t id, int flags, const struct timespec *t, struct timespec *left) {
    (void)id; (void)flags; (void)left;
    now_ns += t->tv_nsec;
    if (on_sleep) on_sleep();
    return 0;
}

#define clock_gettime fake_gettime
#define clock_nanosleep fake_nanosleep
#include "fsr_npu_guard.h"

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "line %d: %s\n", __LINE__, #x); exit(1); } } while (0)
#define MS 1000000LL

static uint32_t retired[3];
static int signalled[2];
static int sets[2];
static int status_reads;
static int fills, barriers;
static uint32_t fill_value;
static VkDeviceSize fill_offset, fill_size;
static const VkEvent events[2] = { (VkEvent)(uintptr_t)1, (VkEvent)(uintptr_t)2 };

static VkResult set_event(VkDevice d, VkEvent e) {
    (void)d;
    const int s = (int)(uintptr_t)e - 1;
    signalled[s] = 1;
    sets[s]++;
    return VK_SUCCESS;
}

static VkResult event_status(VkDevice d, VkEvent e) {
    (void)d;
    status_reads++;
    return signalled[(uintptr_t)e - 1] ? VK_EVENT_SET : VK_EVENT_RESET;
}

static void fill_buffer(VkCommandBuffer cb, VkBuffer buf, VkDeviceSize offset, VkDeviceSize size, uint32_t data) {
    (void)cb; (void)buf;
    fills++;
    fill_offset = offset;
    fill_size = size;
    fill_value = data;
}

static void pipeline_barrier(VkCommandBuffer cb, VkPipelineStageFlags src, VkPipelineStageFlags dst,
                             VkDependencyFlags flags, uint32_t mc, const VkMemoryBarrier *m, uint32_t bc,
                             const VkBufferMemoryBarrier *b, uint32_t ic, const VkImageMemoryBarrier *i) {
    (void)cb; (void)src; (void)dst; (void)flags; (void)mc; (void)m; (void)bc; (void)b; (void)ic; (void)i;
    barriers++;
}

static const WlVkDispatch vk = {
    .SetEvent = set_event,
    .GetEventStatus = event_status,
    .CmdFillBuffer = fill_buffer,
    .CmdPipelineBarrier = pipeline_barrier,
};

static WlNpuGuard late_job(int slot, uint32_t seq) {
    WlNpuGuard g = {0};
    wl_npu_guard_job_done(&g, slot, seq, 1, 0);
    signalled[slot] = 1;
    return g;
}

static void release(WlNpuGuard *g) {
    wl_npu_guard_release_late(g, &vk, retired, events);
}

static void late_slot_waits_for_its_reset(void) {
    for (int s = 0; s < 2; s++) {
        memset(retired, 0, sizeof retired);
        sets[0] = sets[1] = 0;
        WlNpuGuard g = late_job(s, 10);
        retired[s] = 8;
        retired[s ^ 1] = 7;
        release(&g);
        release(&g);
        CHECK(sets[s] == 0);
        CHECK(g.late[s]);
        retired[s] = 10;
        retired[s ^ 1] = 9;
        release(&g);
        CHECK(sets[s] == 0);
        CHECK(g.late[s] == 0);

        g = late_job(s, 10);
        release(&g);
        CHECK(sets[s] == 0);
        signalled[s] = 0;
        g.late[s] = 1;
        release(&g);
        release(&g);
        CHECK(sets[s] == 1);
        CHECK(sets[s ^ 1] == 0);
        CHECK(signalled[s]);
        CHECK(g.late[s] == 0);
    }
}

static void late_slot_used_by_a_newer_frame(void) {
    for (int s = 0; s < 2; s++) {
        memset(retired, 0, sizeof retired);
        sets[0] = sets[1] = 0;
        WlNpuGuard g = late_job(s, 10);
        signalled[s] = 0;
        retired[s] = 12;
        retired[s ^ 1] = 11;
        release(&g);
        CHECK(sets[0] == 0 && sets[1] == 0);
        CHECK(g.late[s] == 0);

        g = late_job(s, 10);
        signalled[s] = 0;
        retired[s] = 10;
        retired[s ^ 1] = 11;
        release(&g);
        CHECK(sets[0] == 0 && sets[1] == 0);
        CHECK(g.late[s] == 0);
    }
}

static void late_reset_runs(void) {
    if (retired[0] != 10) {
        retired[0] = 10;
        signalled[0] = 0;
    } else if (signalled[0]) {
        retired[1] = 11;
    }
}

static void prepass_wait_releases_the_late_slot(void) {
    WlNpuGuard g = late_job(0, 10);
    volatile int stop = 0;
    retired[0] = 8;
    retired[1] = 9;
    on_sleep = late_reset_runs;
    CHECK(wl_npu_guard_wait_prepass(&g, &vk, retired, events, 1, 11, 1, &stop) == 1);
    CHECK(sets[0] == 1 && sets[1] == 0);

    memset(retired, 0, sizeof retired);
    sets[0] = 0;
    g = late_job(0, 10);
    CHECK(wl_npu_guard_wait_prepass(&g, &vk, retired, events, 1, 11, 0, &stop) == 0);
    CHECK(sets[0] == 0);
}

static void pause_doubles_and_caps(void) {
    static const uint32_t holds[] = { 1000, 2000, 4000, 8000, 16000, 32000, 64000, 64000, 64000 };
    WlNpuGuard g = {0};
    for (size_t i = 0; i < sizeof holds / sizeof holds[0]; i++) {
        CHECK(wl_npu_guard_pause(&g) == 1);
        CHECK(wl_npu_guard_paused(&g));
        CHECK(g.hold_ms == holds[i]);
        CHECK(wl_npu_guard_pause(&g) == 0);
        CHECK(g.hold_ms == holds[i]);
        wl_npu_guard_resume(&g);
        CHECK(!wl_npu_guard_paused(&g));
        wl_npu_guard_job_done(&g, 0, 1, 0, 0);
        CHECK(g.hold_ms == holds[i]);
    }
}

static void mark(WlNpuGuard *g) {
    wl_npu_guard_mark(g, &vk, VK_NULL_HANDLE, VK_NULL_HANDLE);
}

static int marker_back_after(WlNpuGuard *g, int64_t ns) {
    mark(g);
    now_ns += ns;
    retired[WL_NPU_GUARD_MARK_SLOT] = fill_value;
    return wl_npu_guard_caught_up(g, retired);
}

static void resume_needs_hold_and_a_fast_marker(void) {
    WlNpuGuard g = {0};
    CHECK(wl_npu_guard_pause(&g));
    const int64_t paused_at = now_ns;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 0);

    mark(&g);
    CHECK(fills == 1 && barriers == 2);
    CHECK(fill_offset == WL_NPU_GUARD_MARK_SLOT * 4u && fill_size == 4u);
    mark(&g);
    CHECK(fills == 1);
    now_ns += 100 * MS;
    retired[WL_NPU_GUARD_MARK_SLOT] = fill_value;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 0);

    now_ns = paused_at + 1000 * MS - 100 * MS - 1;
    CHECK(marker_back_after(&g, 100 * MS) == 0);

    now_ns = paused_at + 5000 * MS;
    CHECK(marker_back_after(&g, 200 * MS + 1) == 0);

    mark(&g);
    const uint32_t lost = fill_value;
    now_ns += 3000 * MS;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 0);
    mark(&g);
    CHECK(fill_value == lost);
    now_ns += 1;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 0);
    mark(&g);
    CHECK(fill_value == lost + 1);
    retired[WL_NPU_GUARD_MARK_SLOT] = lost;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 0);
    retired[WL_NPU_GUARD_MARK_SLOT] = fill_value;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 1);
    CHECK(marker_back_after(&g, 200 * MS) == 1);

    wl_npu_guard_resume(&g);
    CHECK(wl_npu_guard_pause(&g));
    const int64_t again = now_ns;
    CHECK(wl_npu_guard_caught_up(&g, retired) == 0);
    now_ns = again + 2000 * MS - 200 * MS - 1;
    CHECK(marker_back_after(&g, 200 * MS) == 0);
    now_ns = again + 2000 * MS - 200 * MS;
    CHECK(marker_back_after(&g, 200 * MS) == 1);
}

static void successful_job_clears_the_hold(void) {
    WlNpuGuard g = {0};
    for (int i = 0; i < 3; i++) {
        CHECK(wl_npu_guard_pause(&g));
        wl_npu_guard_resume(&g);
    }
    CHECK(g.hold_ms == 4000);
    wl_npu_guard_job_done(&g, 1, 5, 0, 1);
    CHECK(g.hold_ms == 0);
    CHECK(wl_npu_guard_pause(&g));
    CHECK(g.hold_ms == 1000);
}

static void no_timeout_no_pause_and_no_event_writes(void) {
    WlNpuGuard g = {0};
    volatile int stop = 0;
    for (uint32_t seq = 1; seq <= 64; seq++) {
        const int slot = (int)(seq & 1u);
        retired[slot] = seq;
        CHECK(wl_npu_guard_wait_prepass(&g, &vk, retired, events, slot, seq, 1, &stop) == 1);
        wl_npu_guard_job_done(&g, slot, seq, 0, (seq % 5u) != 0u);
        signalled[slot] = (int)(seq & 2u) != 0;
        release(&g);
    }
    CHECK(!wl_npu_guard_paused(&g));
    CHECK(g.hold_ms == 0);
    CHECK(!g.late[0] && !g.late[1]);
    CHECK(sets[0] == 0 && sets[1] == 0 && status_reads == 0);
    CHECK(fills == 0 && barriers == 0);
}

int main(int argc, char **argv) {
    static const struct { const char *name; void (*run)(void); } cases[] = {
#define CASE(x) { #x, x }
        CASE(late_slot_waits_for_its_reset),
        CASE(late_slot_used_by_a_newer_frame),
        CASE(prepass_wait_releases_the_late_slot),
        CASE(pause_doubles_and_caps),
        CASE(resume_needs_hold_and_a_fast_marker),
        CASE(successful_job_clears_the_hold),
        CASE(no_timeout_no_pause_and_no_event_writes),
    };
    for (size_t i = 0; argc == 2 && i < sizeof cases / sizeof cases[0]; i++) {
        if (!strcmp(argv[1], cases[i].name)) {
            cases[i].run();
            return 0;
        }
    }
    return 2;
}
'''


class UpscaleNpuGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get("CC", "cc"))
        if compiler is None:
            raise unittest.SkipTest("A host C compiler is required")
        candidates = [Path("/usr/include/vulkan"), Path("/opt/homebrew/include/vulkan")]
        for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
            if os.environ.get(key):
                candidates.extend(Path(os.environ[key]).glob("toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
        for sdk in {Path(os.environ.get("ANDROID_HOME", "/nonexistent")),
                    Path(os.environ.get("ANDROID_SDK_ROOT", "/nonexistent")),
                    Path.home() / "Library/Android/sdk", Path.home() / "Android/Sdk"}:
            candidates.extend(sdk.glob("ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
        headers = next((p for p in candidates if (p / "vulkan_android.h").is_file()), None)
        if headers is None:
            raise unittest.SkipTest("Vulkan headers from the Android NDK or system SDK are required")
        cls.temp = tempfile.TemporaryDirectory(prefix="droiddeck-npu-guard-")
        cls.addClassCleanup(cls.temp.cleanup)
        work = Path(cls.temp.name)
        shutil.copytree(headers, work / "include/vulkan", ignore=shutil.ignore_patterns("*.hpp"))
        if (headers.parent / "vk_video").is_dir():
            shutil.copytree(headers.parent / "vk_video", work / "include/vk_video")
        (work / "harness.c").write_text(HARNESS)
        cls.binary = work / "npu-guard"
        build = subprocess.run([
            compiler, "-std=gnu11", "-O2", "-Wall", "-Wextra", "-Werror",
            "-I", str(work / "include"), "-I", str(LAYER),
            str(work / "harness.c"), "-o", str(cls.binary),
        ], capture_output=True, text=True, timeout=120)
        if build.returncode:
            raise RuntimeError(build.stdout + build.stderr)

    def run_case(self, name):
        result = subprocess.run([str(self.binary), name], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_a_late_slot_is_signalled_only_after_its_reset_ran(self):
        self.run_case("late_slot_waits_for_its_reset")

    def test_a_late_slot_a_newer_frame_uses_is_left_alone(self):
        self.run_case("late_slot_used_by_a_newer_frame")

    def test_the_gpu_wait_prepass_loop_releases_a_late_slot(self):
        self.run_case("prepass_wait_releases_the_late_slot")

    def test_the_pause_doubles_from_one_second_and_caps_at_64(self):
        self.run_case("pause_doubles_and_caps")

    def test_resume_needs_the_hold_time_and_a_marker_back_within_200_ms(self):
        self.run_case("resume_needs_hold_and_a_fast_marker")

    def test_a_successful_job_clears_the_hold(self):
        self.run_case("successful_job_clears_the_hold")

    def test_without_a_timeout_nothing_pauses_and_no_event_is_written(self):
        self.run_case("no_timeout_no_pause_and_no_event_writes")


if __name__ == "__main__":
    unittest.main()
