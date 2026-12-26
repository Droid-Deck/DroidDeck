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
class Device {
public:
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
    'lsfg_shaders.hpp': '#pragma once\nnamespace lsfg { class LsfgShaders {}; }\n',
    'lsfg_vkd.h': '''#pragma once
#include <vulkan/vulkan.h>
namespace lsfg {
struct LsfgVkDispatch {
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
    LsfgImage flow[2][7], motion[11], input[2], queued[6], levels[6][7];
    bool lsfg4{};
    uint64_t shown{};
    uint32_t queueDrops{};
    bool linearMips{}, linearQueuedMips{};
    int queuedGenCalls{};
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
                uint32_t w = levels[i][l].extent.width * (lsfg4 ? 4 : 1), h = levels[i][l].extent.height;
                levels[i][l].linearHost = true;
                levels[i][l].rowPitch = (w + 63u) & ~63u;
                levels[i][l].linearBuf.assign((size_t)levels[i][l].rowPitch * h, (uint8_t)(0x40 + i));
            }
    }
    // LSFG 4's images for a flow of w x h: levels rounded up, and the 11 the generate pass reads.
    void UseLsfg4(uint32_t w, uint32_t h) {
        lsfg4 = true;
        const auto up = [](uint32_t v, int l) { return std::max(1u, (v + (1u << l) - 1) >> l); };
        for (int l = 0; l < 7; l++) {
            const VkExtent2D size{up(w, l), up(h, l)};
            for (int s = 0; s < 2; s++) flow[s][l].extent = size;
            flow[0][l].id = 1000 + l;
            for (int i = 0; i < 6; i++) {
                levels[i][l].extent = size;
                levels[i][l].id = 2000 + 10 * i + l;
            }
        }
        for (int i = 0; i < 11; i++) {
            motion[i].extent = {up(w, i < 10 ? 2 : 1), up(h, i < 10 ? 2 : 1)};
            motion[i].id = 3000 + i;
        }
    }
    bool IsLsfg4() const { return lsfg4; }
    size_t MotionImages() const { return lsfg4 ? 11 : 3; }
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
        for name, text in HEADERS.items():
            (tmp / name).write_text(text)
        (tmp / 'npu').mkdir()
        for file in (LSFG / 'npu').glob('*.h'):
            shutil.copy(file, tmp / 'npu')
        for file in ('lsfg_npu_host.hpp', 'lsfg_npu_host.cpp', 'lsfg_bacteria_vk.hpp', 'lsfg_bacteria_spv.hpp'):
            shutil.copy(LSFG / file, tmp)
        shutil.copy(Path(__file__).with_name('lsfg_npu_queue_harness.cpp'), tmp)
        include = ['-I', str(tmp), '-idirafter', str(headers)]
        cls.binary = tmp / 'queue'
        for command in ([cc, '-std=gnu11', '-g', '-c', str(LSFG / 'npu/lsfg_npu_pipe.c'), '-o', str(tmp / 'pipe.o')],
                        [cxx, '-std=c++17', '-g', '-Wall', '-Wextra', '-Wno-unused-parameter', '-UNDEBUG', '-Dclock_gettime=test_clock', *include,
                         str(tmp / 'lsfg_npu_host.cpp'), str(tmp / 'lsfg_npu_queue_harness.cpp'), str(tmp / 'pipe.o'),
                         '-pthread', '-o', str(cls.binary)]):
            built = subprocess.run(command, capture_output=True, text=True)
            if built.returncode:
                raise AssertionError(built.stdout + built.stderr)

    def check(self, case):
        ran = subprocess.run([str(self.binary), case], capture_output=True, text=True, timeout=30)
        self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)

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

    def test_lsfg4_images_reach_the_service_and_its_answer_every_generated_frame(self):
        self.check('lsfg4')

    def test_lsfg4_reads_linear_mipmaps_in_place(self):
        self.check('lsfg4_linear')

    def test_lsfg4_frames_that_are_not_queued(self):
        self.check('lsfg4_waited')

    def test_lsfg4_and_lsfg31_never_share_an_engine(self):
        self.check('lsfg4_switch')

    def test_lsfg4_does_not_inherit_a_refusal_of_lsfg31(self):
        self.check('lsfg4_refused')

    def test_lsfg4_has_no_tier2_and_no_hud_hold(self):
        self.check('lsfg4_tier1')

    def test_lsfg4_images_of_another_size_are_refused(self):
        self.check('lsfg4_shape')

    def test_the_dll_is_checked_for_the_model_in_use(self):
        self.check('lsfg4_dll')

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
