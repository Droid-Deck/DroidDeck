#include "framegen_engine.h"

#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <android/log.h>

#include "VkDispatchTable.h"
#include "lsfg/lsfg_engine.h"
#include "lsfg/lsfg_probe.h"
#include "lsfg/lsfg_vkd.h"
#include "ddfg/ddfg_engine.h"
#include "framegen_zerofg.h"
#include "npu/npu_fg_engine.h"

#include <zerofg/inline_pacer.h>
extern "C" {
#include "framegen_bridge.h"
}
static_assert(lsfg::NpuHost::kFlights == VKP_QUEUE_FRAMES, "a queued frame's fence serves the frame VKP_QUEUE_FRAMES later");

#define ELOG(...) __android_log_print(ANDROID_LOG_INFO, "DroidDeckWayland", "framegen: " __VA_ARGS__)
#define ELOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DroidDeckWayland", "framegen: " __VA_ARGS__)

namespace {

VkTable g_table{};
lsfg::Caps g_caps{};
VkPhysicalDeviceVulkan12Features g_v12{};
VkPhysicalDeviceVulkan13Features g_v13{};
VkPhysicalDeviceFeatures2 g_f2{};
VkPhysicalDevice g_pd = VK_NULL_HANDLE;
VkDevice g_dev = VK_NULL_HANDLE;
VkQueue g_queue = VK_NULL_HANDLE;
uint32_t g_qfam = 0;
bool g_probed = false, g_ready = false;
bool g_zero_supported = false, g_zero_enabled = false;
zerofg::InlinePacer g_pacer;
zerofg::InlineReadiness g_readiness;
std::mutex g_pacer_mutex;
uint32_t g_pacer_last_skipped;
int g_pacer_last_held;

std::unique_ptr<lsfg::Engine> g_lsfg;
std::unique_ptr<ddfg::Engine> g_ddfg;
std::vector<std::unique_ptr<ddfg::Engine>> g_retained_ddfg;
int g_kind = -1;
char g_build[96] = "";
fge_t2_callbacks g_t2_cb{};
bool g_has_t2_cb = false;

lsfg_npu_t2_buf toNpuT2Buf(const fge_t2_buf &b) {
    lsfg_npu_t2_buf out{};
    out.fd = b.fd;
    out.stride = b.stride;
    out.size = b.size;
    out.slot_id = b.slot_id;
    out.handle = b.handle;
    return out;
}

fge_t2_buf toFgeT2Buf(const lsfg_npu_t2_buf &b) {
    fge_t2_buf out{};
    out.fd = b.fd;
    out.stride = b.stride;
    out.size = b.size;
    out.slot_id = b.slot_id;
    out.handle = b.handle;
    return out;
}

int t2AcquireTrampoline(void *, uint32_t w, uint32_t h, int want, lsfg_npu_t2_buf *out) {
    if (!g_has_t2_cb || !g_t2_cb.acquire_out || want <= 0) return 0;
    if (want > LSFG_NPU_GENS + 1) want = LSFG_NPU_GENS + 1;
    fge_t2_buf tmp[LSFG_NPU_GENS + 1]{};
    int got = g_t2_cb.acquire_out(g_t2_cb.ctx, w, h, want, tmp);
    if (got < 0) got = 0;
    if (got > want) got = want;
    for (int i = 0; i < got; i++) out[i] = toNpuT2Buf(tmp[i]);
    return got;
}

void t2AbortTrampoline(void *, const lsfg_npu_t2_buf *out, int n) {
    if (!g_has_t2_cb || !g_t2_cb.abort_out || !out || n <= 0) return;
    if (n > LSFG_NPU_GENS + 1) n = LSFG_NPU_GENS + 1;
    fge_t2_buf tmp[LSFG_NPU_GENS + 1]{};
    for (int i = 0; i < n; i++) tmp[i] = toFgeT2Buf(out[i]);
    g_t2_cb.abort_out(g_t2_cb.ctx, tmp, n);
}

void applyT2CallbacksToLsfg() {
    if (!g_lsfg) return;
    if (g_has_t2_cb && g_t2_cb.acquire_out) {
        lsfg_npu_t2_cb cb{};
        cb.ctx = nullptr;
        cb.acquire_out = t2AcquireTrampoline;
        cb.abort_out = t2AbortTrampoline;
        g_lsfg->npu().setT2Callbacks(&cb);
    } else {
        g_lsfg->npu().setT2Callbacks(nullptr);
    }
}

#define FGE_INSTANCE_FUNCS(X)                                                              \
    X(GetPhysicalDeviceProperties) X(GetPhysicalDeviceMemoryProperties)                    \
    X(GetPhysicalDeviceFeatures2) X(GetPhysicalDeviceFormatProperties)                     \
    X(GetPhysicalDeviceImageFormatProperties)                                              \
    X(GetPhysicalDeviceQueueFamilyProperties) X(GetDeviceProcAddr)
#define FGE_DEVICE_FUNCS(X)                                                                \
    X(AllocateDescriptorSets) X(AllocateMemory) X(BindBufferMemory) X(BindImageMemory)     \
    X(CmdBindDescriptorSets) X(CmdBindPipeline) X(CmdCopyImage) X(CmdDispatch)             \
    X(CmdPipelineBarrier) X(CreateBuffer) X(CreateComputePipelines) X(CreateDescriptorPool)  \
    X(CreateDescriptorSetLayout) X(CreateImage) X(CreateImageView) X(CreatePipelineLayout)  \
    X(CreateSampler) X(CreateShaderModule) X(DestroyBuffer) X(DestroyDescriptorPool)        \
    X(DestroyDescriptorSetLayout) X(DestroyImage) X(DestroyImageView) X(DestroyPipeline)    \
    X(DestroyPipelineLayout) X(DestroySampler) X(DestroyShaderModule) X(FreeMemory)         \
    X(GetBufferMemoryRequirements) X(GetImageMemoryRequirements) X(GetImageSubresourceLayout) \
    X(GetMemoryFdPropertiesKHR) X(MapMemory) X(UnmapMemory)                                 \
    X(UpdateDescriptorSets) X(CmdClearColorImage) X(DeviceWaitIdle) X(ResetDescriptorPool)  \
    X(QueueSubmit) X(CreateFence) X(DestroyFence) X(WaitForFences)        \
    X(ResetFences) X(GetFenceStatus) X(CreateSemaphore) X(DestroySemaphore)                 \
    X(CreateCommandPool) X(DestroyCommandPool) X(AllocateCommandBuffers)                    \
    X(FreeCommandBuffers) X(BeginCommandBuffer) X(EndCommandBuffer) X(ResetCommandBuffer)   \
    X(CmdBlitImage) X(CmdCopyBufferToImage) X(CmdCopyImageToBuffer) X(FreeDescriptorSets)   \
    X(FlushMappedMemoryRanges) X(CmdPushConstants) X(GetAndroidHardwareBufferPropertiesANDROID) \
    X(GetDeviceQueue) X(CreateQueryPool) X(DestroyQueryPool) X(CmdResetQueryPool)           \
    X(CmdWriteTimestamp) X(GetQueryPoolResults)

void fill_instance(PFN_vkGetInstanceProcAddr gipa, VkInstance inst) {
#define X(n) g_table.n = reinterpret_cast<PFN_vk##n>(gipa(inst, "vk" #n));
    FGE_INSTANCE_FUNCS(X)
#undef X
}

void fill_device(VkDevice dev) {
    if (!g_table.GetDeviceProcAddr) return;
#define X(n) g_table.n = reinterpret_cast<PFN_vk##n>(g_table.GetDeviceProcAddr(dev, "vk" #n));
    FGE_DEVICE_FUNCS(X)
#undef X
}

}

extern "C" {

const void *fge_probe(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkFormat ring_fmt) {
    g_pd = pd;
    fill_instance(gipa, inst);
    std::vector<VkExtensionProperties> exts;
    auto enumExts = reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(
        gipa(inst, "vkEnumerateDeviceExtensionProperties"));
    if (enumExts) {
        uint32_t n = 0;
        enumExts(pd, nullptr, &n, nullptr);
        exts.resize(n);
        if (n) enumExts(pd, nullptr, &n, exts.data());
    }
    g_caps = lsfg::Caps{};
    g_caps.features = lsfg::queryFeatures(g_table, pd, exts, false);
    g_caps.probedFormat = ring_fmt;
    g_caps.storageOnSwapchainFormat = g_table.GetPhysicalDeviceFormatProperties
        ? lsfg::probeStorageFormat(g_table, pd, ring_fmt) : false;
    g_caps.linearBlitOnSwapchainFormat = g_table.GetPhysicalDeviceFormatProperties
        ? lsfg::probeLinearBlit(g_table, pd, ring_fmt) : false;
    g_probed = true;

    VkPhysicalDeviceProperties props{};
    if (g_table.GetPhysicalDeviceProperties) g_table.GetPhysicalDeviceProperties(pd, &props);
    VkPhysicalDeviceVulkan13Features supported13{};
    supported13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
    VkPhysicalDeviceFeatures2 supported2{};
    supported2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    if (props.apiVersion >= VK_API_VERSION_1_3) supported2.pNext = &supported13;
    if (g_table.GetPhysicalDeviceFeatures2) g_table.GetPhysicalDeviceFeatures2(pd, &supported2);
    g_zero_supported = props.apiVersion >= VK_API_VERSION_1_3 &&
        supported13.synchronization2 == VK_TRUE &&
        supported2.features.shaderStorageImageExtendedFormats == VK_TRUE;
    g_zero_enabled = false;

    const bool lsfg_supported = g_caps.features.deviceGatesPass();
    if (!lsfg_supported) {
        lsfg::explain(g_caps);
        ELOG("device gates for the LSFG chain fail: %s", g_caps.reason);
    }
    if (!lsfg_supported && !g_zero_supported) {
        g_v12 = {};
        g_v13 = {};
        g_f2 = {};
        return nullptr;
    }

    g_v12 = VkPhysicalDeviceVulkan12Features{};
    g_v12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
    g_v12.vulkanMemoryModel =
        g_caps.features.vulkanMemoryModel ? VK_TRUE : VK_FALSE;
    g_v12.vulkanMemoryModelDeviceScope =
        g_caps.features.vulkanMemoryModelDeviceScope ? VK_TRUE : VK_FALSE;
    g_v13 = VkPhysicalDeviceVulkan13Features{};
    g_v13.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES;
    g_v13.synchronization2 = g_zero_supported ? VK_TRUE : VK_FALSE;
    if (g_zero_supported) g_v12.pNext = &g_v13;

    g_f2 = VkPhysicalDeviceFeatures2{};
    g_f2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    g_f2.pNext = &g_v12;
    g_f2.features.shaderStorageImageWriteWithoutFormat =
        supported2.features.shaderStorageImageWriteWithoutFormat ? VK_TRUE : VK_FALSE;
    g_f2.features.shaderStorageImageExtendedFormats =
        supported2.features.shaderStorageImageExtendedFormats ? VK_TRUE : VK_FALSE;
    return &g_f2;
}

void fge_device_ready(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice pd,
                      VkDevice dev, VkQueue queue, uint32_t qfam, int features_enabled) {
    if (!g_probed) fill_instance(gipa, inst);
    g_pd = pd; g_dev = dev; g_queue = queue; g_qfam = qfam;
    fill_device(dev);
    g_caps.featuresEnabled = features_enabled != 0;
    lsfg::explain(g_caps);
    VkPhysicalDeviceProperties props{};
    if (g_table.GetPhysicalDeviceProperties) g_table.GetPhysicalDeviceProperties(pd, &props);
    g_zero_enabled = g_zero_supported && features_enabled != 0;
    zfg_device_ready(gipa, inst, pd, dev,
                     props.apiVersion > VK_API_VERSION_1_3 ? VK_API_VERSION_1_3 : props.apiVersion,
                     g_zero_enabled,
                     g_zero_enabled && g_f2.features.shaderStorageImageExtendedFormats == VK_TRUE);
    g_ready = true;
    ELOG("device ready: lsfg caps '%s', storage on ring format %d, ZeroFG %s",
         g_caps.reason, (int)g_caps.storageOnSwapchainFormat,
         g_zero_enabled ? "available" : "unavailable");
}

void fge_device_lost(void) {
    npufg::deviceLost();
    g_lsfg.reset();
    if (g_ddfg) {
        if (g_ddfg->destroy()) g_ddfg.reset();
        else g_retained_ddfg.push_back(std::move(g_ddfg));
    }
    // The device is being torn down. Unknown-completion resources must not be
    // passed to Vulkan destruction calls; the VkDevice teardown reclaims them.
    for (auto& engine : g_retained_ddfg) engine->abandon();
    g_retained_ddfg.clear();
    g_kind = -1;
    g_dev = VK_NULL_HANDLE;
    g_queue = VK_NULL_HANDLE;
    g_pd = VK_NULL_HANDLE;
    g_qfam = 0;
    g_ready = false;
    g_probed = false;
    g_table = {};
    g_caps = {};
    g_v12 = {};
    g_f2 = {};
    g_build[0] = 0;
    g_zero_supported = g_zero_enabled = false;
    zfg_device_lost();
}

int fge_caps_ok(int kind) {
    if (!g_ready) return 0;
    if (kind == 3) return npufg::capsOk() ? 1 : 0;
    if (kind == 2) return g_zero_enabled && zfg_caps_ok();
    if (kind == 1) return g_caps.storageOnSwapchainFormat ? 1 : 0;
    return g_caps.supported() ? 1 : 0;
}

int fge_engine_available(int kind) { return fge_caps_ok(kind); }

const char *fge_caps_reason(int kind) {
    if (kind == 3) return npufg::capsReason();
    if (kind == 2 && !g_zero_enabled)
        return "ZeroFG requires Vulkan 1.3, synchronization2 and extended storage-image formats";
    if (kind == 2) return zfg_caps_reason();
    return g_caps.reason;
}

int fge_format_ok(int kind, VkFormat fmt) {
    if (kind == 3) return npufg::formatOk(fmt) ? 1 : 0;
    if (kind == 2) return zfg_format_ok(fmt);
    if (!g_ready || !g_table.GetPhysicalDeviceFormatProperties || fmt == VK_FORMAT_UNDEFINED) return 0;
    return lsfg::probeStorageFormat(g_table, g_pd, fmt) && lsfg::probeLinearBlit(g_table, g_pd, fmt) ? 1 : 0;
}

int fge_start(int kind, const char *cache_path) {
    fge_stop();
    fge_pacer_reset();
    if (!g_ready) return -1;
    if (kind == 3) {
        if (!npufg::start(&g_table, g_dev, g_pd, g_queue, g_qfam)) return -1;
        g_kind = 3;
        std::snprintf(g_build, sizeof(g_build), "RIFE 4.15-lite 288x160 on Hexagon");
        return 0;
    }
    if (kind == 2) {
        if (!g_zero_enabled || !zfg_start()) {
            ELOGE("ZeroFG engine init failed");
            return -1;
        }
        g_kind = 2;
        std::snprintf(g_build, sizeof(g_build), "ZeroFG ReallyZero, Vulkan 1.3 %s", zfg_backend_name());
        return 0;
    }
    if (kind == 1) {
        auto e = std::make_unique<ddfg::Engine>();
        if (!e->init(g_table, g_pd, g_dev, g_qfam, g_queue)) {
            ELOGE("ddfg-native: engine init failed");
            return -1;
        }
        g_ddfg = std::move(e);
        g_kind = 1;
#if defined(DDFG_UPSTREAM) && defined(DDFG_CHAIN_HASH)
        std::snprintf(g_build, sizeof(g_build), "chain %s, src %s", DDFG_UPSTREAM, DDFG_CHAIN_HASH);
#else
        std::snprintf(g_build, sizeof(g_build), "embedded chain");
#endif
        return 0;
    }
    if (!cache_path || !*cache_path) return -1;
    if (!lsfgVkdInit(g_table)) {
        ELOGE("lsfg-native: dispatch incomplete");
        return -1;
    }
    auto e = std::make_unique<lsfg::Engine>();
    if (!e->init(g_dev, g_pd, cache_path, g_caps.features.spirvTarget)) {
        ELOGE("lsfg-native: engine init failed (cache %s, spirv target 0x%x)", cache_path,
              g_caps.features.spirvTarget);
        return -1;
    }
    g_lsfg = std::move(e);
    applyT2CallbacksToLsfg();
    g_kind = 0;
    std::snprintf(g_build, sizeof(g_build), "spirv target 0x%x, cache %s",
                  g_caps.features.spirvTarget, cache_path);
    return 0;
}

void fge_stop(void) {
    if (g_kind == 3) npufg::stop();
    if ((g_kind == 0 || g_kind == 2) && g_table.DeviceWaitIdle && g_dev)
        g_table.DeviceWaitIdle(g_dev);

    g_lsfg.reset();

    for (auto it = g_retained_ddfg.begin(); it != g_retained_ddfg.end();) {
        if ((*it)->destroy()) it = g_retained_ddfg.erase(it);
        else ++it;
    }

    if (g_ddfg) {
        if (g_ddfg->destroy()) g_ddfg.reset();
        else {
            ELOGE("ddfg-native: retaining engine until GPU completion is known or device teardown");
            g_retained_ddfg.push_back(std::move(g_ddfg));
        }
    }

    zfg_stop();
    g_kind = -1;
}

int fge_unavailable(void) {
    if (g_kind == 3) return npufg::unavailable() ? 1 : 0;
    if (g_kind == 2) return zfg_unavailable();
    if (g_kind == 1) return g_ddfg && g_ddfg->unavailable() ? 1 : 0;
    return g_lsfg && g_lsfg->unavailable() ? 1 : 0;
}

int fge_configure(uint32_t multiplier, uint32_t target_fps, float flow_scale, float refresh_hz,
                  int model, int perf_preset) {
    if (multiplier < 2) multiplier = 2;
    if (g_kind == 3) return npufg::configure(multiplier, target_fps, refresh_hz) ? 1 : 0;
    if (g_kind == 2) { zfg_configure(multiplier, refresh_hz); return 1; }
    if (g_kind == 1) return g_ddfg && g_ddfg->configure(multiplier, target_fps, refresh_hz, model, perf_preset, flow_scale) ? 1 : 0;
    if (!g_lsfg) return 0;
    g_lsfg->configure(multiplier, target_fps, flow_scale, refresh_hz,
                      model == 4 ? lsfg::kModelLsfg4 : lsfg::kModelLsfg31);
    return 1;
}

int fge_prepare(uint32_t w, uint32_t h, VkFormat fmt) {
    if (g_kind == 3) return npufg::prepare(w, h, fmt) ? 1 : 0;
    if (g_kind == 2) return zfg_prepare(w, h, fmt);
    if (g_kind == 1) return g_ddfg && g_ddfg->prepare(w, h, fmt) ? 1 : 0;
    if (!g_lsfg) return 0;
    g_lsfg->setGuestExtent(w, h);
    return g_lsfg->prepare(w, h, fmt) ? 1 : 0;
}

uint32_t fge_plan(uint32_t capacity, uint64_t source_frames, float presented_rate) {
    if (g_kind == 3) return npufg::plan(capacity);
    if (g_kind == 2) return zfg_plan(capacity, source_frames);
    if (g_kind == 1) return g_ddfg ? g_ddfg->plan(capacity) : 0;
    if (!g_lsfg) return 0;
    g_lsfg->setPresentedRate(presented_rate);
    return g_lsfg->plan(capacity, source_frames);
}

int fge_process(VkCommandBuffer cmd, VkImage source, VkImageView source_view,
                uint32_t w, uint32_t h, VkFormat fmt, uint64_t sequence, uint32_t gens) {
    if (g_kind == 3) return npufg::process(cmd, source, source_view, w, h, fmt, sequence, gens);
    if (g_kind == 2) {
        zfg_process(cmd, source, source_view, w, h, fmt, sequence, gens);
        return 0;
    }
    if (g_kind == 1) { if (g_ddfg) g_ddfg->process(cmd, source, w, h, gens); return 0; }
    if (g_lsfg) g_lsfg->process(cmd, source, w, h, gens);
    return 0;
}

int fge_generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
                 uint32_t w, uint32_t h) {
    if (g_kind == 3) return npufg::generate(cmd, g, count, img, view, w, h);
    // ZeroFG copies the real frame into the target itself when it cannot interpolate.
    if (g_kind == 2) { zfg_generate(cmd, g, count, img, view, w, h); return 1; }
    if (g_kind == 1) return g_ddfg && g_ddfg->generateInto(cmd, g, count, img, view, w, h);
    return g_lsfg && g_lsfg->generateInto(cmd, g, g, img, view, w, h);
}

void fge_set_layer_timing(int layer) { zfg_set_layer_timing(layer); }

void fge_set_phases(const float *phases, uint32_t count) { zfg_set_phases(phases, count); }

float fge_phase(uint32_t index, uint32_t count) {
    if (g_kind == 2) return zfg_phase(index, count);
    return static_cast<float>(index + 1) / static_cast<float>(count + 1);
}

uint32_t fge_pacer_plan(uint32_t multiplier, int64_t period_ns, int64_t vsync_ns, int64_t issue_ns, uint32_t max_generated,
                        int64_t *present_ns, float *phases) {
    if (period_ns <= 0 || issue_ns <= 0) return 0;
    std::lock_guard<std::mutex> lock(g_pacer_mutex);
    g_pacer.SetMultiplier(multiplier);
    g_pacer.ObserveVsync(static_cast<uint64_t>(period_ns), static_cast<uint64_t>(vsync_ns > 0 ? vsync_ns : 0));
    const uint64_t issue = static_cast<uint64_t>(issue_ns);
    const zerofg::InlinePacer::Plan plan =
        g_pacer.PlanPair(issue, issue + g_readiness.MarginNs(static_cast<uint64_t>(period_ns)), max_generated + 1);
    for (uint32_t i = 0; i < plan.count; i++) {
        present_ns[i] = static_cast<int64_t>(plan.outputs[i].present_ns);
        phases[i] = plan.outputs[i].phase;
    }
    g_pacer_last_skipped = plan.skipped;
    g_pacer_last_held = plan.held ? 1 : 0;
    return plan.count;
}

void fge_pacer_last(uint32_t *skipped, int *held) {
    std::lock_guard<std::mutex> lock(g_pacer_mutex);
    *skipped = g_pacer_last_skipped;
    *held = g_pacer_last_held;
}

void fge_pacer_completed(int64_t issue_ns, int64_t done_ns) {
    std::lock_guard<std::mutex> lock(g_pacer_mutex);
    if (issue_ns > 0 && done_ns > issue_ns)
        g_readiness.ObserveCompleted(static_cast<uint64_t>(issue_ns), static_cast<uint64_t>(done_ns));
}

void fge_pacer_shown(int64_t planned_ns, int64_t shown_ns) {
    std::lock_guard<std::mutex> lock(g_pacer_mutex);
    if (planned_ns > 0 && shown_ns > 0)
        g_pacer.ObserveRealShown(static_cast<uint64_t>(planned_ns), static_cast<uint64_t>(shown_ns));
}

void fge_pacer_reset(void) {
    std::lock_guard<std::mutex> lock(g_pacer_mutex);
    g_pacer.Reset();
}

void fge_forget_targets(void) {
    if (g_kind == 2) { zfg_forget_targets(); return; }
    if (g_lsfg) g_lsfg->forgetTargets();
}

void fge_timing_submitted(void) {
    if (g_kind == 1 && g_ddfg) g_ddfg->timingSubmitted();
}

void fge_timing_completed(void) {
    if (g_kind == 1 && g_ddfg) g_ddfg->timingCompleted();
}

void fge_timing_aborted(void) {
    if (g_kind == 1 && g_ddfg) g_ddfg->timingAborted();
    else if (g_kind == 3) npufg::timingAborted();
}

void fge_telemetry(float *accepted, float *source_rate, float *thermal) {
    *accepted = 0.0f; *source_rate = 0.0f; *thermal = -1.0f;
    if (g_kind == 3) { npufg::telemetry(accepted, source_rate, thermal); return; }
    if (g_kind == 0 && g_lsfg) {
        *accepted = (float)g_lsfg->acceptedGenerations();
        *source_rate = g_lsfg->sourceRate();
        *thermal = (float)g_lsfg->thermalStatus();
    } else if (g_kind == 2) {
        zfg_telemetry(accepted, source_rate);
    }
}

void fge_configure_lsfg_npu(int on, const char *dsp_dir, const char *params_dir) {
    if (g_kind == 0 && g_lsfg) g_lsfg->configureNpu(on != 0, dsp_dir, params_dir);
}

void fge_configure_npu_fg(const char *data_dir, const char *graph_path, const char *arch, int system_runtime) {
    npufg::configure(data_dir, graph_path, arch, system_runtime != 0);
}

int fge_lsfg_npu_active(void) { return g_kind == 0 && g_lsfg && g_lsfg->npuActive() ? 1 : 0; }

uint32_t fge_lsfg_npu_frame(VkCommandBuffer cmd, VkImage source, uint32_t planned, const VkImage *images,
                            const VkImageView *views, uint32_t capacity, uint32_t serial) {
    return g_kind == 0 && g_lsfg ? g_lsfg->npuFrame(cmd, source, planned, images, views, capacity, serial) : 0;
}

int fge_lsfg_npu_queues(void) { return fge_lsfg_npu_active() && g_lsfg->npu().queues() ? 1 : 0; }

VkImage fge_lsfg_npu_queued_image(uint32_t w, uint32_t h, VkFormat fmt) {
    return fge_lsfg_npu_active() ? g_lsfg->npu().queuedImage(VkExtent2D{w, h}, fmt) : VK_NULL_HANDLE;
}

int fge_lsfg_npu_queue_ready(int make_room) {
    return fge_lsfg_npu_active() && g_lsfg->npu().queueReady(make_room != 0) ? 1 : 0;
}

int fge_lsfg_npu_queue_peek(int make_room, uint32_t *w, uint32_t *h, uint32_t *ngen) {
    if (!fge_lsfg_npu_active()) return 0;
    VkExtent2D e{};
    uint32_t n = 0;
    if (!g_lsfg->npu().queuePeek(make_room != 0, &e, &n)) return 0;
    if (w) *w = e.width;
    if (h) *h = e.height;
    if (ngen) *ngen = n;
    return 1;
}

uint32_t fge_lsfg_npu_queue_out(VkCommandBuffer cmd, const VkImage *images, const VkImageView *views, uint32_t capacity,
                                VkImage *real, uint32_t *w, uint32_t *h) {
    VkExtent2D e{};
    const uint32_t n = g_lsfg->npu().queueOut(cmd, images, views, capacity, real, &e);
    *w = e.width;
    *h = e.height;
    return n;
}

void fge_lsfg_npu_queue_drop(void) {
    if (g_kind == 0 && g_lsfg) {
        g_lsfg->npu().queueDrop("the game is shown another way now");
        g_lsfg->npu().t2Drop();
    }
}

int fge_lsfg_npu_answer_fd(void) { return lsfg::NpuHost::answerFd(); }

void fge_lsfg_npu_set_t2_callbacks(const fge_t2_callbacks *cb) {
    if (cb) { g_t2_cb = *cb; g_has_t2_cb = true; }
    else { g_t2_cb = fge_t2_callbacks{}; g_has_t2_cb = false; }
    applyT2CallbacksToLsfg();
}

void fge_lsfg_npu_set_hud_hold(int on) {
    if (g_kind == 0 && g_lsfg) g_lsfg->npu().setHudHold(on != 0);
}

void fge_lsfg_npu_t2_set_rot(int rot) {
    if (g_kind == 0 && g_lsfg) g_lsfg->npu().setT2Rot(rot);
}

int fge_lsfg_npu_t2_supported(uint32_t w, uint32_t h) {
    return fge_lsfg_npu_active() && g_lsfg->npu().t2Supported(VkExtent2D{w, h}) ? 1 : 0;
}

int fge_lsfg_npu_t2_submit(const fge_t2_buf *in, VkFence gpu_fence, uint32_t w, uint32_t h,
                           uint32_t planned, uint32_t serial) {
    if (!fge_lsfg_npu_active() || !in) return 0;
    const lsfg_npu_t2_buf nb = toNpuT2Buf(*in);
    return g_lsfg->npuT2Submit(&nb, gpu_fence, w, h, planned, serial) ? 1 : 0;
}

int fge_lsfg_npu_t2_take(int make_room, fge_t2_done *out) {
    if (!fge_lsfg_npu_active()) return 0;
    lsfg::NpuHost::T2Done done{};
    if (!g_lsfg->npu().t2Take(make_room != 0, &done)) return 0;
    if (out) {
        std::memset(out, 0, sizeof *out);
        out->w = done.extent.width;
        out->h = done.extent.height;
        out->ngen = done.ngen;
        out->out_rot = done.outRot;
        out->real_ready = done.realReady ? 1 : 0;
        out->real = toFgeT2Buf(done.real);
        out->real_rot = toFgeT2Buf(done.realRot);
        for (int g = 0; g < done.ngen && g < 3; g++) out->gen[g] = toFgeT2Buf(done.gen[g]);
    }
    return 1;
}

void fge_lsfg_npu_t2_forget_fd(int fd) {
    if (g_kind == 0 && g_lsfg) g_lsfg->npu().t2ForgetFd(fd);
}

void fge_frame_done(void) { if (g_kind == 0 && g_lsfg) g_lsfg->frameDone(); }

void fge_idle(void) { if (g_kind == 0 && g_lsfg) g_lsfg->idle(); }

const char *fge_engine_name(int kind) {
    return kind == 3 ? "NPU FrameGen" : kind == 2 ? "ZeroFG" : kind == 1 ? "DD-FG Native" : "LSFG Native";
}
const char *fge_build_info(void) {
    /* ZeroFG can move from Auto to Compat after start (a failed Resize), so its label is read when shown. */
    if (g_kind == 2) std::snprintf(g_build, sizeof(g_build), "ZeroFG ReallyZero, Vulkan 1.3 %s", zfg_backend_name());
    return g_build;
}

}
