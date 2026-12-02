import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_vk_terminal_callers import vulkan_include

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / 'app/src/main/cpp/waylandcomp/src'

VK_LOADER = r'''
#include <vulkan/vulkan.h>
struct vk_api {
    PFN_vkGetDeviceProcAddr GetDeviceProcAddr;
    PFN_vkGetPhysicalDeviceMemoryProperties GetPhysicalDeviceMemoryProperties;
};
extern struct vk_api g_vk;
'''

EFFECTS = r'''
#include <vulkan/vulkan.h>
void vkp_effects_forget_image(VkImage img);
'''

ANDROID_LOG = r'''
#define ANDROID_LOG_DEBUG 3
#define __android_log_print(...) ((void)0)
'''

HARNESS = r'''
#include <assert.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include "framegen_bridge.h"
#include "framegen_engine.h"
#include "vk_loader.h"

static uintptr_t handles;
static int starts, stops, generated, losses_logged;

void droiddeck_log(const char *tag, const char *fmt, ...) {
    char line[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    if (strstr(line, "was generating when the display GPU was lost")) losses_logged++;
}
uint64_t droiddeck_game_frames(void) { return 0; }
void vkp_effects_forget_image(VkImage img) { (void)img; }

const void *fge_probe(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd, VkFormat f) { return &handles; }
void fge_device_lost(void) {}
void fge_device_ready(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkDevice dev, VkQueue queue, uint32_t qfam, int features_enabled) {}
int fge_caps_ok(int kind) { return 1; }
const char *fge_caps_reason(void) { return "ok"; }
int fge_format_ok(VkFormat fmt) { return 1; }
int fge_start(int kind, const char *cache_path) { starts++; return 0; }
void fge_stop(void) { stops++; }
int fge_unavailable(void) { return 0; }
void fge_configure(uint32_t m, uint32_t t, float f, float hz, int model, int preset) {}
int fge_prepare(uint32_t w, uint32_t h, VkFormat fmt) { return 1; }
uint32_t fge_plan(uint32_t capacity, uint64_t source_frames, float rate) { return capacity; }
void fge_process(VkCommandBuffer cmd, VkImage source, uint32_t w, uint32_t h, uint32_t gens) {}
void fge_generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
                  uint32_t w, uint32_t h) { generated++; }
void fge_forget_targets(void) {}
void fge_telemetry(float *a, float *s, float *t) {}
const char *fge_engine_name(int kind) { return kind == VKP_FG_ENGINE_DDFG ? "DD-FG Native" : "LSFG Native"; }
const char *fge_build_info(void) { return "test"; }

static VkResult create_image(VkDevice d, const VkImageCreateInfo *ci, const VkAllocationCallbacks *a, VkImage *out) {
    *out = (VkImage)++handles; return VK_SUCCESS;
}
static void destroy_image(VkDevice d, VkImage i, const VkAllocationCallbacks *a) {}
static VkResult create_view(VkDevice d, const VkImageViewCreateInfo *ci, const VkAllocationCallbacks *a, VkImageView *out) {
    *out = (VkImageView)++handles; return VK_SUCCESS;
}
static void destroy_view(VkDevice d, VkImageView v, const VkAllocationCallbacks *a) {}
static void requirements(VkDevice d, VkImage i, VkMemoryRequirements *r) {
    memset(r, 0, sizeof(*r)); r->size = 64; r->memoryTypeBits = 1;
}
static VkResult allocate(VkDevice d, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *out) {
    *out = (VkDeviceMemory)++handles; return VK_SUCCESS;
}
static void free_memory(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) {}
static VkResult bind(VkDevice d, VkImage i, VkDeviceMemory m, VkDeviceSize o) { return VK_SUCCESS; }
static void barrier(VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags d, VkDependencyFlags f,
                    uint32_t mc, const VkMemoryBarrier *m, uint32_t bc, const VkBufferMemoryBarrier *b,
                    uint32_t ic, const VkImageMemoryBarrier *i) {}
static VkResult wait_idle(VkDevice d) { return VK_SUCCESS; }

static PFN_vkVoidFunction device_proc(VkDevice d, const char *name) {
    if (!strcmp(name, "vkCreateImage")) return (PFN_vkVoidFunction)create_image;
    if (!strcmp(name, "vkDestroyImage")) return (PFN_vkVoidFunction)destroy_image;
    if (!strcmp(name, "vkCreateImageView")) return (PFN_vkVoidFunction)create_view;
    if (!strcmp(name, "vkDestroyImageView")) return (PFN_vkVoidFunction)destroy_view;
    if (!strcmp(name, "vkGetImageMemoryRequirements")) return (PFN_vkVoidFunction)requirements;
    if (!strcmp(name, "vkAllocateMemory")) return (PFN_vkVoidFunction)allocate;
    if (!strcmp(name, "vkFreeMemory")) return (PFN_vkVoidFunction)free_memory;
    if (!strcmp(name, "vkBindImageMemory")) return (PFN_vkVoidFunction)bind;
    if (!strcmp(name, "vkCmdPipelineBarrier")) return (PFN_vkVoidFunction)barrier;
    if (!strcmp(name, "vkDeviceWaitIdle")) return (PFN_vkVoidFunction)wait_idle;
    return NULL;
}
static void memory_properties(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *p) {
    memset(p, 0, sizeof(*p));
    p->memoryTypeCount = 1;
    p->memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
}
struct vk_api g_vk = {device_proc, memory_properties};

static VkCommandBuffer cmd;
static VkImage gens[VKP_FG_MAX_GENERATIONS];

static void device_up(void) {
    VkDevice dev = (VkDevice)++handles;
    VkQueue queue = (VkQueue)++handles;
    vkp_framegen_device_ready(dev, queue, 0, 1);
}

static int frame(void) {
    return vkp_framegen_run(cmd, (VkImage)1, VK_NULL_HANDLE, 1280, 720, VK_FORMAT_R8G8B8A8_UNORM, gens);
}

static void generating(int kind) {
    int before = starts;
    assert(vkp_framegen_active());
    assert(frame() == 0);
    assert(starts == before + 1);
    assert(frame() == 1);
}

static void recover(void) {
    vkp_framegen_device_lost();
    vkp_framegen_device_lost();
    device_up();
}

int main(void) {
    vkp_framegen_set_lsfg_cache_path("lossless.cache");
    device_up();
    vkp_framegen_set_engine(VKP_FG_ENGINE_DDFG);
    vkp_framegen_set_armed(1, 2, 0);
    generating(VKP_FG_ENGINE_DDFG);

    recover();
    assert(losses_logged == 1);
    vkp_framegen_set_engine(VKP_FG_ENGINE_DDFG);
    vkp_framegen_set_armed(1, 2, 0);
    assert(!vkp_framegen_active());
    assert(vkp_framegen_problem() == 2);
    int before = starts, made = generated;
    assert(frame() == 0);
    assert(frame() == 0);
    assert(starts == before && generated == made);

    vkp_framegen_set_engine(VKP_FG_ENGINE_LSFG);
    vkp_framegen_set_armed(1, 2, 0);
    assert(vkp_framegen_problem() == 0);
    generating(VKP_FG_ENGINE_LSFG);
    vkp_framegen_presented(1);

    vkp_framegen_set_engine(VKP_FG_ENGINE_DDFG);
    vkp_framegen_set_armed(1, 2, 0);
    assert(!vkp_framegen_active());
    vkp_framegen_set_armed(0, 0, 0);
    vkp_framegen_set_armed(1, 2, 0);
    assert(vkp_framegen_problem() == 0);
    generating(VKP_FG_ENGINE_DDFG);
    vkp_framegen_presented(1);

    recover();
    assert(losses_logged == 1);
    vkp_framegen_set_armed(1, 2, 0);
    assert(vkp_framegen_problem() == 0);
    generating(VKP_FG_ENGINE_DDFG);
    return 0;
}
'''


class FramegenDeviceLossTest(unittest.TestCase):
    def test_engine_that_lost_the_device_stays_off_until_turned_on_again(self):
        headers = vulkan_include()
        if headers is None:
            self.skipTest('NDK or host Vulkan-Headers required')
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for name in ('framegen_bridge.c', 'framegen_bridge.h', 'framegen_engine.h'):
                shutil.copy(SRC / name, folder / name)
            (folder / 'vk_loader.h').write_text(VK_LOADER)
            (folder / 'effects_chain.h').write_text(EFFECTS)
            (folder / 'android').mkdir()
            (folder / 'android/log.h').write_text(ANDROID_LOG)
            (folder / 'harness.c').write_text(HARNESS)
            binary = folder / 'harness'
            subprocess.run([compiler, '-std=c11', '-I', str(folder),
                            '-idirafter', str(headers), str(folder / 'framegen_bridge.c'),
                            str(folder / 'harness.c'), '-o', str(binary), '-lpthread'],
                           check=True, capture_output=True, text=True)
            subprocess.run([str(binary)], check=True, capture_output=True, timeout=10)


if __name__ == '__main__':
    unittest.main()
