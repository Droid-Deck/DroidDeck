"""The queue of frames for the compute DSP: lsfg_npu_host.cpp and the engine's worker as they are, without a GPU or a DSP."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

if __package__:
    from .test_vk_terminal_callers import vulkan_include
else:
    from test_vk_terminal_callers import vulkan_include

LSFG = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/framegen/lsfg'

HEADERS = {
    'lsfg_common.hpp': '''#pragma once
#include <cstdint>
#include <vector>
#include <vulkan/vulkan.h>
namespace lsfg {
constexpr size_t LSFG_MAX_TARGETS = 7;
class Device {
public:
    Device() = default;
    Device(VkDevice, VkPhysicalDevice) {}
    VkDevice Handle() const { return (VkDevice)(uintptr_t)1; }
    VkPhysicalDevice PhysicalHandle() const { return (VkPhysicalDevice)(uintptr_t)1; }
    uint32_t FindMemoryType(uint32_t, VkMemoryPropertyFlags) const { return 0; }
};
class LsfgImage {
public:
    VkExtent2D extent{};
    uintptr_t id{};
    VkImageLayout layout{};
    bool linearHost{};
    uint32_t rowPitch{};
    std::vector<uint8_t> linearBuf;
    VkImage Handle() const { return (VkImage)id; }
    VkImageView View() const { return (VkImageView)(id ? id : 1); }
    VkExtent2D Extent() const { return extent; }
    VkImageLayout Layout() const { return layout; }
    bool IsLinearHost() const { return linearHost; }
    const uint8_t* LinearHostData() const { return linearBuf.empty() ? nullptr : linearBuf.data(); }
    uint32_t LinearRowPitch() const { return rowPitch; }
    void SetLayout(VkImageLayout l) { layout = l; }
};
}
''',
    'lsfg_shaders.hpp': '''#pragma once
#include "lsfg_common.hpp"
#include <string>
namespace lsfg {
class LsfgShaders {
public:
    LsfgShaders() = default;
    LsfgShaders(const Device&, const std::string&, uint32_t) {}
    bool IsValid() const { return true; }
    bool HasLsfg4() const { return true; }
};
}
''',
    'lsfg4_chain.hpp': '''#pragma once
#include "lsfg_common.hpp"
namespace lsfg {
class LsfgShaders;
class Lsfg4Chain {
public:
    LsfgImage input[2];
    inline static int built, destroyed, restarts;
    Lsfg4Chain(const Device&, const LsfgShaders&, VkExtent2D, VkFormat, float) { ++built; }
    ~Lsfg4Chain() { ++destroyed; }
    bool Valid() const { return true; }
    LsfgImage& Input(uint64_t n) { return input[n % 2]; }
    VkExtent2D FlowExtent() const { return {16, 8}; }
    void ForgetTargets() {}
    void Restart() { ++restarts; }
    void DispatchShared(VkCommandBuffer, uint64_t) {}
    bool SetTarget(const Device&, size_t, size_t, uint32_t, VkImageView) { return true; }
    bool DispatchGeneration(VkCommandBuffer, uint64_t, size_t, size_t, uint32_t, VkImage, VkExtent2D) { return true; }
};
}
''',
    'android/log.h': '#pragma once\n#define __android_log_print(...) ((void)0)\n',
    'lsfg_vkd.h': '''#pragma once
#include <vulkan/vulkan.h>
namespace lsfg {
inline bool lsfgVkdReady() { return true; }
struct LsfgVkDispatch {
    PFN_vkDeviceWaitIdle DeviceWaitIdle;
    PFN_vkWaitForFences WaitForFences; PFN_vkCreateBuffer CreateBuffer; PFN_vkDestroyBuffer DestroyBuffer;
    PFN_vkGetBufferMemoryRequirements GetBufferMemoryRequirements; PFN_vkAllocateMemory AllocateMemory;
    PFN_vkFreeMemory FreeMemory; PFN_vkBindBufferMemory BindBufferMemory; PFN_vkMapMemory MapMemory;
    PFN_vkUnmapMemory UnmapMemory; PFN_vkCmdPipelineBarrier CmdPipelineBarrier; PFN_vkCmdCopyImage CmdCopyImage;
    PFN_vkCmdCopyImageToBuffer CmdCopyImageToBuffer; PFN_vkCmdCopyBufferToImage CmdCopyBufferToImage;
    PFN_vkGetPhysicalDeviceFormatProperties GetPhysicalDeviceFormatProperties;
    PFN_vkGetPhysicalDeviceImageFormatProperties GetPhysicalDeviceImageFormatProperties;
    PFN_vkGetImageSubresourceLayout GetImageSubresourceLayout;
    PFN_vkGetMemoryFdPropertiesKHR GetMemoryFdPropertiesKHR;
    PFN_vkCreateShaderModule CreateShaderModule; PFN_vkDestroyShaderModule DestroyShaderModule;
    PFN_vkCreateDescriptorSetLayout CreateDescriptorSetLayout; PFN_vkDestroyDescriptorSetLayout DestroyDescriptorSetLayout;
    PFN_vkCreatePipelineLayout CreatePipelineLayout; PFN_vkDestroyPipelineLayout DestroyPipelineLayout;
    PFN_vkCreateComputePipelines CreateComputePipelines; PFN_vkDestroyPipeline DestroyPipeline;
    PFN_vkCreateDescriptorPool CreateDescriptorPool; PFN_vkDestroyDescriptorPool DestroyDescriptorPool;
    PFN_vkAllocateDescriptorSets AllocateDescriptorSets; PFN_vkUpdateDescriptorSets UpdateDescriptorSets;
    PFN_vkCreateSampler CreateSampler; PFN_vkDestroySampler DestroySampler;
    PFN_vkCmdBindPipeline CmdBindPipeline; PFN_vkCmdBindDescriptorSets CmdBindDescriptorSets;
    PFN_vkCmdDispatch CmdDispatch;
};
extern LsfgVkDispatch vkd;
}
''',
    'lsfg_chain.hpp': '''#pragma once
#include <algorithm>
#include "lsfg_common.hpp"
namespace lsfg {
class LsfgShaders;
class LsfgChain {
public:
    LsfgImage flow[2][7], motion[3], input[2], queued[6], levels[6][7];
    uint64_t shown{};
    uint32_t queueDrops{};
    bool linearMips{}, linearQueuedMips{};
    int queuedGenCalls{};
    inline static int sharedCalls;
    inline static uint64_t sharedFrame;
    LsfgChain(const Device&, const LsfgShaders&, VkExtent2D, VkFormat, float, VkExtent2D, bool) : LsfgChain() {}
    bool Valid() const { return true; }
    void ForgetTargets() {}
    void DispatchShared(VkCommandBuffer, uint64_t frame) { ++sharedCalls; sharedFrame = frame; }
    void DispatchGeneration(VkCommandBuffer, uint64_t, size_t, size_t, uint32_t, VkImage, VkExtent2D) {}
    LsfgChain() {
        for (int s = 0; s < 2; s++)
            for (int i = 0; i < 7; i++) flow[s][i].extent = {std::max(1u, 64u >> i), std::max(1u, 32u >> i)};
        for (auto& m : motion) m.extent = {16, 8};
        for (int i = 0; i < 6; i++) {
            queued[i].id = 100 + i;
            for (int l = 0; l < 7; l++) levels[i][l].extent = {std::max(1u, 64u >> l), std::max(1u, 32u >> l)};
        }
    }
    void EnableLinearQueued() {
        linearQueuedMips = true;
        for (int i = 0; i < 6; i++)
            for (int l = 0; l < 7; l++) {
                uint32_t w = levels[i][l].extent.width, h = levels[i][l].extent.height;
                levels[i][l].linearHost = true;
                levels[i][l].rowPitch = (w + 63u) & ~63u;
                levels[i][l].linearBuf.assign((size_t)levels[i][l].rowPitch * h, (uint8_t)(0x40 + i));
            }
    }
    LsfgImage& FlowLevel(size_t l, size_t s = 0) { return flow[linearMips ? (s % 2) : 0][l]; }
    bool HasLinearMips() const { return linearMips; }
    bool HasLinearQueuedMips() const { return linearQueuedMips; }
    LsfgImage& Motion(size_t i) { return motion[i]; }
    LsfgImage& Input(uint64_t n) { return input[n % 2]; }
    LsfgImage& Queued(size_t s) { return queued[s]; }
    LsfgImage& QueuedLevel(size_t s, size_t l) { return levels[s][l]; }
    bool MakeQueue(const Device&, const LsfgShaders&, VkFormat) { return true; }
    void DropQueue() { ++queueDrops; }
    void DispatchQueued(VkCommandBuffer, size_t) {}
    void DispatchMipmaps(VkCommandBuffer, uint64_t) {}
    void SetTarget(const Device&, size_t, size_t, uint32_t, VkImageView) {}
    void DispatchGenerate(VkCommandBuffer, uint64_t, size_t, size_t, uint32_t, VkImage, VkExtent2D) {}
    void DispatchGenerateQueued(const Device&, VkCommandBuffer, size_t, size_t, size_t, VkImage, VkImageView, VkExtent2D) {
        queuedGenCalls++;
    }
};
}
''',
}


class LsfgNpuQueueTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        headers = vulkan_include()
        cc, cxx = shutil.which(os.environ.get('CC', 'cc')), shutil.which(os.environ.get('CXX', 'c++'))
        if headers is None or not cc or not cxx:
            raise unittest.SkipTest('Host C and C++ compilers and Vulkan headers (NDK or system) are required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-queue-')
        cls.addClassCleanup(cls.tmp.cleanup)
        tmp = Path(cls.tmp.name)
        (tmp / 'android').mkdir()
        for name, text in HEADERS.items():
            (tmp / name).write_text(text)
        (tmp / 'npu').mkdir()
        for file in (LSFG / 'npu').glob('*.h'):
            shutil.copy(file, tmp / 'npu')
        for file in ('lsfg_npu_host.hpp', 'lsfg_npu_host.cpp', 'lsfg_bacteria_vk.hpp', 'lsfg_bacteria_spv.hpp',
                     'lsfg_engine.h', 'lsfg_engine.cpp', 'lsfg_dll.h', 'lsfg_governor.h', 'lsfg_governor.cpp',
                     'lsfg_pacer.hpp', 'lsfg_pacer.cpp'):
            shutil.copy(LSFG / file, tmp)
        shutil.copy(Path(__file__).with_name('lsfg_npu_queue_harness.cpp'), tmp)
        include = ['-I', str(tmp), '-idirafter', str(headers)]
        cls.binary = tmp / 'queue'
        for command in ([cc, '-std=gnu11', '-g', '-c', str(LSFG / 'npu/lsfg_npu_pipe.c'), '-o', str(tmp / 'pipe.o')],
                        [cxx, '-std=c++17', '-g', '-Wall', '-Wextra', '-Wno-unused-parameter', '-UNDEBUG', '-Dclock_gettime=test_clock', *include,
                         str(tmp / 'lsfg_npu_host.cpp'), str(tmp / 'lsfg_npu_queue_harness.cpp'), str(tmp / 'pipe.o'),
                         str(tmp / 'lsfg_engine.cpp'), str(tmp / 'lsfg_pacer.cpp'), str(tmp / 'lsfg_governor.cpp'),
                         '-pthread', '-ldl', '-o', str(cls.binary)]):
            built = subprocess.run(command, capture_output=True, text=True)
            if built.returncode:
                raise AssertionError(built.stdout + built.stderr)

    def check(self, case):
        ran = subprocess.run([str(self.binary), case], capture_output=True, text=True, timeout=30)
        self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)

    def test_gpu_history_survives_a_positive_plan_fitted_to_zero(self):
        self.check('gpu-history')

    def test_an_lsfg4_chain_is_kept_until_the_gpu_is_done_with_it(self):
        self.check('lsfg4-rebuild')

    def test_five_frames_are_on_their_way_and_leave_in_order(self):
        self.check('order')

    def test_no_game_frame_is_lost_to_a_failed_answer(self):
        self.check('late')

    def test_a_failed_answer_is_not_followed_by_a_wait_for_the_next(self):
        self.check('stuck')

    def test_every_frame_gets_its_own_motion(self):
        self.check('motion')

    def test_history_begins_anew_after_a_pause(self):
        self.check('pause')

    def test_frames_are_given_up_when_frame_generation_goes_off(self):
        self.check('off')

    def test_an_empty_host_does_not_wait_for_the_gpu_each_frame(self):
        self.check('off_each_frame')

    def test_a_frame_that_cannot_be_queued_leaves_the_queue_usable(self):
        self.check('between')

    def test_no_more_images_are_asked_for_than_the_panel_has_refreshes(self):
        self.check('fit')

    def test_an_engine_that_does_not_open_is_reported(self):
        self.check('unopened')

    def test_a_missing_lossless_dll_is_left_to_lsfgs_own_row(self):
        self.check('nodll')

    def test_nothing_of_the_queue_runs_with_the_option_off(self):
        self.check('disabled')

    def test_tier1_f16_direct_compose_direct_ring_and_peek(self):
        self.check('t1_direct')

    def test_tier1_linear_r8_mipmaps_skip_copy_to_buffer(self):
        self.check('linear_mips')

    def test_tier2_submit_take_and_forget_fd(self):
        self.check('tier2')

    def test_tier2_portrait_prerotation_and_drop_cleanup(self):
        self.check('tier2_rot')

    def test_tier2_refused_map_falls_back_cleanly_to_tier1(self):
        self.check('tier2_fallback')

    def test_tier2_dsp_frame_budget_gates_by_resolution_and_threads(self):
        self.check('tier2_budget')

    def test_tier2_takes_its_previous_frame_only_from_the_frame_just_before(self):
        self.check('tier2_history')

    def test_tier2_map_refusals_count_per_engine_session(self):
        self.check('tier2_refusals')

    def test_hud_hold_tier1_lazy_init_and_live_toggle(self):
        self.check('hud_hold_t1')

    def test_hud_hold_tier2_flag_and_budget_gate(self):
        self.check('hud_hold_t2')

    def test_hud_hold_tier2_unoffered_asks_no_bacteria_work(self):
        self.check('hud_hold_t2_unoffered')


if __name__ == '__main__':
    unittest.main()
