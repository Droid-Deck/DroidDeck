// SPDX-License-Identifier: GPL-3.0-or-later

#include "lsfg_npu_host.hpp"

#include <fcntl.h>
#include <sys/eventfd.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <mutex>
#include <string>

#include "lsfg_chain.hpp"
#include "lsfg_shaders.hpp"
#include "lsfg_vkd.h"

extern "C" {
#include "npu/lsfg_npu_local.h"
void droiddeck_log(const char* tag, const char* fmt, ...) __attribute__((format(printf, 2, 3)));
// framegen_bridge.h, vk_present.h
void vkp_framegen_set_lsfg_game(unsigned generation);
unsigned vkp_framegen_applied_lsfg_game(void);
int vkp_queue_supported(void);
int vkp_pass_can_queue(void);
VkFence vkp_pass_queue(void);
void vkp_queue_settle(void);
int vkp_completion_unknown(void);
void vkp_effects_forget_image(VkImage img);
}
#define NLOG(...) droiddeck_log("framegen", __VA_ARGS__)

namespace lsfg {
namespace {

constexpr int kDeadlineMs = 150;
constexpr double kStaleMs = 250.0;
// How long the engine's worker waits for a queued frame's flow inputs: behind all of the game's work on a full GPU.
constexpr int kInputsMs = 500;
// Frames without a generated one that are still queued, to keep their place among the others.
constexpr int kQuietFrames = 120;
// The worker's statistics line for the overlapped order (npu/lsfg_npu_pipe.h).
constexpr int kOverlappedLog = 6;

// One worker for the process: its thread outlives every engine and chain.
lsfg_npu_pipe* g_pipe;
lsfg_npu_local_config g_config;
std::string g_dspDir, g_paramsDir, g_dll;
int g_answerFd = -1;
// The queued frames' fences (vkp_pass_queue), by their place in the queue's ring. The worker waits for the one it was given.
VkDevice g_device{VK_NULL_HANDLE};
VkFence g_inputsDone[NpuHost::kFlights]{};
VkFence g_t2InputsDone[NpuHost::kFlights]{};
// An engine of this process may be open. The gate keeps a probe and an engine's start from overlapping.
std::atomic<bool> g_engaged{false};
// The engine of this process has answered.
std::atomic<bool> g_open{false};
// Keep a refused preset through the retry delay, but never recommend a second reduction for the first failure.
struct Refusal { unsigned generation; int flow; };
std::atomic<Refusal> g_refusal{Refusal{}};
// A HELLO reply can arrive after focus moves to another game with the same flow preset.
std::atomic<unsigned> g_gameGeneration{0};
unsigned g_connectGeneration = 0;
// Since when an engaged engine has not been open (nowMs()), 0 while it is. The time it may take to open: the DSP
// process's start, the first decoding of Lossless.dll and a retry.
std::atomic<double> g_closedSince{0};
constexpr double kOpenMs = 10000.0;
std::mutex g_gate;

// The user's Lossless.dll is kept in the folder that holds the engine's own (files/lsfg, beside files/lsfg/npu).
std::string dllBeside(const std::string& paramsDir) {
    const size_t end = paramsDir.rfind('/');
    const size_t start = end == std::string::npos ? end : paramsDir.rfind('/', end - 1);
    return start == std::string::npos ? std::string() : paramsDir.substr(0, start) + "/Lossless.dll";
}

void logLine(void*, const char* line) { droiddeck_log("framegen", "%s", line); }

// `token` is 1..kFlights for Tier 1 fences, kFlights+1..2*kFlights for Tier 2 fences; 0 means ready already.
int waitInputs(void*, uint64_t token, int ms) {
    if (token == 0) return 1;
    const uint64_t ns = (uint64_t)(ms > 0 ? ms : 0) * 1000000ULL;
    if (token <= NpuHost::kFlights) {
        return vkd.WaitForFences(g_device, 1, &g_inputsDone[token - 1], VK_TRUE, ns) == VK_SUCCESS;
    }
    if (token <= 2 * NpuHost::kFlights) {
        const VkFence f = g_t2InputsDone[token - NpuHost::kFlights - 1];
        if (f == VK_NULL_HANDLE) return 1;
        return vkd.WaitForFences(g_device, 1, &f, VK_TRUE, ns) == VK_SUCCESS;
    }
    return 0;
}

void answered(void*) {
    const uint64_t one = 1;
    (void)!write(g_answerFd, &one, sizeof one);
}

// The file an fd names (each DMA-BUF is its own inode): false when the fd is closed.
bool fileOf(int fd, uint64_t* dev, uint64_t* ino) {
    struct stat st{};
    if (fd < 0 || fstat(fd, &st) != 0) return false;
    *dev = (uint64_t)st.st_dev;
    *ino = (uint64_t)st.st_ino;
    return true;
}

bool engage() {
    if (g_engaged.load()) return true;
    std::unique_lock<std::mutex> lock(g_gate, std::try_to_lock);
    if (!lock.owns_lock()) return false;
    g_engaged.store(true);
    return true;
}

lsfg_npu_pipe* pipe() {
    if (!g_pipe) {
        lsfg_npu_host host{};
        host.log = logLine;
        host.wait_inputs = waitInputs;
        host.answered = answered;
        // Without it the compositor would never hear of an answer.
        const int fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (fd < 0) return nullptr;
        g_pipe = lsfg_npu_pipe_new(&host);
        if (!g_pipe) {
            close(fd);
            return nullptr;
        }
        g_answerFd = fd;
        lsfg_npu_pipe_set_connect(g_pipe, [](void* ctx, uint32_t w, uint32_t h, uint32_t model) {
            g_connectGeneration = vkp_framegen_applied_lsfg_game();
            return lsfg_npu_local_open(ctx, w, h, model);
        }, &g_config);
    }
    return g_pipe;
}

double nowMs() {
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec * 1e3 + (double)t.tv_nsec / 1e6;
}

void setOpen(bool open) {
    g_open.store(open);
    if (open) g_closedSince.store(0);
    else if (g_closedSince.load() == 0) g_closedSince.store(nowMs());
}

VkDeviceSize align64(VkDeviceSize v) { return (v + 63) & ~(VkDeviceSize)63; }

VkImageMemoryBarrier bar(VkImage image, VkAccessFlags from, VkAccessFlags to, VkImageLayout oldLayout,
                         VkImageLayout newLayout) {
    VkImageMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    b.srcAccessMask = from;
    b.dstAccessMask = to;
    b.oldLayout = oldLayout;
    b.newLayout = newLayout;
    b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = image;
    b.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    b.subresourceRange.levelCount = 1;
    b.subresourceRange.layerCount = 1;
    return b;
}

VkBufferImageCopy whole(VkDeviceSize offset, VkExtent2D e, uint32_t rowLength = 0) {
    VkBufferImageCopy r{};
    r.bufferOffset = offset;
    r.bufferRowLength = rowLength;
    r.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    r.imageSubresource.layerCount = 1;
    r.imageExtent = {e.width, e.height, 1};
    return r;
}

constexpr VkAccessFlags kShader = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
constexpr VkPipelineStageFlags kAll = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;

}  // namespace

NpuHost::~NpuHost() { detach(); }

void NpuHost::gameChanged() {
    double since = g_closedSince.load();
    if (since != 0) g_closedSince.compare_exchange_strong(since, nowMs());
    vkp_framegen_set_lsfg_game(g_gameGeneration.fetch_add(1) + 1);
}

void NpuHost::setFlowPercent(int percent) {
    if (flowPercent_ != percent && g_refusal.load().flow) {
        g_closedSince.store(nowMs());
        g_refusal.store({});
    }
    flowPercent_ = percent;
}

int NpuHost::probe(const char* dspDir, const char* paramsDir, char* reason, size_t n, int liveFlow, bool lsfg4) {
    if (reason && n) reason[0] = 0;
    std::unique_lock<std::mutex> lock(g_gate, std::try_to_lock);
    if (!lock.owns_lock()) return kBusy;
    if (g_engaged.load()) {
        if (liveFlow == kCapabilityOnly) return kBusy;
        if (g_open.load()) return (int)LSFG_NPU_LOCAL_OK;
        const Refusal failed = g_refusal.load();
        if (failed.flow && liveFlow > 0 && failed.generation == g_gameGeneration.load()) {
            if (failed.flow != liveFlow) return kBusy;
            if (reason && n) std::snprintf(reason, n, "Frame pipeline allocation failed at %d%% flow (0x7f02).", failed.flow);
            return LSFG_NPU_FAIL_FLOW_MEMORY;
        }
        const double closed = g_closedSince.load();
        if (closed == 0 || nowMs() - closed < kOpenMs) return kBusy;
        if (reason && n) std::snprintf(reason, n, "The engine has not opened for %.0f s.", (nowMs() - closed) / 1e3);
        return (int)LSFG_NPU_LOCAL_FAILED;
    }
    if (liveFlow > 0) return kIdle;
    lsfg_npu_local_config config;
    lsfg_npu_local_config_init(&config);
    config.dsp_dir = dspDir;
    lsfg_npu_local_status status;
    lsfg_npu_local_probe(&config, &status);
    if (reason && n) std::snprintf(reason, n, "%s", status.reason);
    if (status.state == LSFG_NPU_LOCAL_FAILED && status.rc == EBUSY) return kBusy;
    if (status.state != LSFG_NPU_LOCAL_OK) return (int)status.state;
    const std::string dll = dllBeside(paramsDir ? paramsDir : "");
    // Without a Lossless.dll, LSFG's own row says that it is needed.
    if (access(dll.c_str(), F_OK) != 0) return (int)status.state;
    config.params_dir = paramsDir;
    config.dll_path = dll.c_str();
    const int readable = lsfg4 ? lsfg_npu_local_check_dll_l4(&config, reason, n) : lsfg_npu_local_check_dll(&config, reason, n);
    return readable ? (int)status.state : kDllRefused;
}

void NpuHost::configure(bool on, const char* dspDir, const char* paramsDir) {
    const std::string dsp = dspDir ? dspDir : "", params = paramsDir ? paramsDir : "";
    const bool want = on && !dsp.empty() && !params.empty() && pipe() != nullptr;
    if (dsp != g_dspDir || params != g_paramsDir || !want) release();
    g_dspDir = dsp;
    g_paramsDir = params;
    g_dll = dllBeside(params);
    // The connector reads this on the next connection, from this thread.
    lsfg_npu_local_config_init(&g_config);
    g_config.log = logLine;
    g_config.dsp_dir = g_dspDir.c_str();
    g_config.params_dir = g_paramsDir.c_str();
    g_config.dll_path = g_dll.empty() ? nullptr : g_dll.c_str();
    if (want != on_) NLOG("LSFG Native: motion estimation on the %s", want ? "compute DSP" : "GPU");
    on_ = want;
}

void NpuHost::configureBudget(uint32_t multiplier, uint32_t targetRate, float refreshHz) {
    budgetMult_ = multiplier;
    budgetTarget_ = targetRate;
    budgetRefreshHz_ = refreshHz;
}

bool NpuHost::enabled() const { return on_ && vkd.CmdCopyImageToBuffer && vkd.CmdCopyBufferToImage; }

void NpuHost::setHudHold(bool on) {
    if (hudHold_ != on) {
        hudHold_ = on;
        NLOG("LSFG Native: BacterIA HUD hold %s", on ? "on" : "off");
    }
    if (g_pipe) lsfg_npu_pipe_set_bacteria(g_pipe, on ? 1 : 0);
}

VkExtent2D NpuHost::fit(VkExtent2D extent, VkExtent2D asked) const {
    const bool same = fit_.width && fitFor_.width == extent.width && fitFor_.height == extent.height
        && ((fitAsked_.width == asked.width && fitAsked_.height == asked.height)
            || (fit_.width == asked.width && fit_.height == asked.height));
    return same ? fit_ : VkExtent2D{};
}

uint32_t NpuHost::genCap() { return g_pipe ? (uint32_t)lsfg_npu_pipe_gen_cap(g_pipe) : 1; }

bool NpuHost::makeMem(Mem& m, VkDeviceSize size, VkBufferUsageFlags usage) {
    const VkDevice dev = device_->Handle();
    VkBufferCreateInfo ci{};
    ci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    ci.size = size;
    ci.usage = usage;
    ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkd.CreateBuffer(dev, &ci, nullptr, &m.buffer) != VK_SUCCESS) {
        m.buffer = VK_NULL_HANDLE;
        return false;
    }
    VkMemoryRequirements req{};
    vkd.GetBufferMemoryRequirements(dev, m.buffer, &req);
    // The CPU reads this memory every frame: uncached (write-combined) memory reads back many times slower.
    const VkMemoryPropertyFlags base = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    uint32_t type = device_->FindMemoryType(req.memoryTypeBits, base | VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
    if (type == UINT32_MAX) type = device_->FindMemoryType(req.memoryTypeBits, base);
    VkMemoryAllocateInfo mai{};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = type;
    void* map = nullptr;
    if (type == UINT32_MAX || vkd.AllocateMemory(dev, &mai, nullptr, &m.memory) != VK_SUCCESS) {
        m.memory = VK_NULL_HANDLE;
        freeMem(m);
        return false;
    }
    if (vkd.BindBufferMemory(dev, m.buffer, m.memory, 0) != VK_SUCCESS
        || vkd.MapMemory(dev, m.memory, 0, VK_WHOLE_SIZE, 0, &map) != VK_SUCCESS) {
        freeMem(m);
        return false;
    }
    m.map = static_cast<uint8_t*>(map);
    m.size = size;
    std::memset(m.map, 0, (size_t)size);
    return true;
}

void NpuHost::freeMem(Mem& m) {
    if (!device_) return;
    const VkDevice dev = device_->Handle();
    if (m.map) vkd.UnmapMemory(dev, m.memory);
    if (m.buffer) vkd.DestroyBuffer(dev, m.buffer, nullptr);
    if (m.memory) vkd.FreeMemory(dev, m.memory, nullptr);
    m = Mem{};
}

bool NpuHost::tryImportRpcmem(int memFd, uint64_t connId, VkDeviceSize size) {
    if (rpcMem_.buffer || rpcMem_.memory) {
        vkp_queue_settle();
        if (vkp_completion_unknown()) {
            // Do not destroy Vulkan handles that may still be referenced by in-flight GPU work.
            rpcMem_ = RpcmemImport{};
            rpcMem_.srcFd = memFd;
            rpcMem_.connId = connId;
            rpcMem_.tried = true;
            return false;
        }
        freeRpcmem();
    } else {
        rpcMem_ = RpcmemImport{};
    }
    rpcMem_.srcFd = memFd;
    rpcMem_.connId = connId;
    rpcMem_.tried = true;
    if (!device_ || memFd < 0 || size == 0 || !vkd.GetMemoryFdPropertiesKHR) return false;
    const VkDevice dev = device_->Handle();
    VkExternalMemoryBufferCreateInfo extBuf{};
    extBuf.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO;
    extBuf.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    VkBufferCreateInfo bci{};
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.pNext = &extBuf;
    bci.size = size;
    bci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    VkBuffer buf = VK_NULL_HANDLE;
    if (vkd.CreateBuffer(dev, &bci, nullptr, &buf) != VK_SUCCESS) return false;

    VkMemoryRequirements req{};
    vkd.GetBufferMemoryRequirements(dev, buf, &req);
    VkMemoryFdPropertiesKHR fdProps{};
    fdProps.sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR;
    if (vkd.GetMemoryFdPropertiesKHR(dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, memFd, &fdProps) != VK_SUCCESS) {
        vkd.DestroyBuffer(dev, buf, nullptr);
        NLOG("LSFG Native: rpcmem DMA-BUF import unsupported by driver; using host-cached staging buffers");
        return false;
    }
    const uint32_t bits = req.memoryTypeBits & fdProps.memoryTypeBits;
    uint32_t memType = device_->FindMemoryType(bits, VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (memType == UINT32_MAX) memType = device_->FindMemoryType(bits, 0);
    if (memType == UINT32_MAX) {
        vkd.DestroyBuffer(dev, buf, nullptr);
        NLOG("LSFG Native: rpcmem DMA-BUF has no compatible Vulkan memory type; using staging buffers");
        return false;
    }
    const int dupFd = fcntl(memFd, F_DUPFD_CLOEXEC, 0);
    if (dupFd < 0) {
        vkd.DestroyBuffer(dev, buf, nullptr);
        return false;
    }
    VkImportMemoryFdInfoKHR imp{};
    imp.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR;
    imp.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    imp.fd = dupFd;
    VkMemoryAllocateInfo mai{};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.pNext = &imp;
    mai.allocationSize = std::max(req.size, size);
    mai.memoryTypeIndex = memType;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    if (vkd.AllocateMemory(dev, &mai, nullptr, &mem) != VK_SUCCESS) {
        close(dupFd);
        vkd.DestroyBuffer(dev, buf, nullptr);
        NLOG("LSFG Native: rpcmem DMA-BUF vkAllocateMemory refused; using staging buffers");
        return false;
    }
    if (vkd.BindBufferMemory(dev, buf, mem, 0) != VK_SUCCESS) {
        vkd.FreeMemory(dev, mem, nullptr);
        vkd.DestroyBuffer(dev, buf, nullptr);
        return false;
    }
    rpcMem_.buffer = buf;
    rpcMem_.memory = mem;
    rpcMem_.size = size;
    rpcMem_.ok = true;
    NLOG("LSFG Native: imported rpcmem DMA-BUF (%llu bytes) into Vulkan for zero-copy Tier 1",
         (unsigned long long)size);
    return true;
}

void NpuHost::freeRpcmem() {
    if (!device_) { rpcMem_ = RpcmemImport{}; return; }
    const VkDevice dev = device_->Handle();
    if (rpcMem_.buffer) vkd.DestroyBuffer(dev, rpcMem_.buffer, nullptr);
    if (rpcMem_.memory) vkd.FreeMemory(dev, rpcMem_.memory, nullptr);
    rpcMem_ = RpcmemImport{};
}

bool NpuHost::hasInputs() const {
    return chain_ && (chain_->HasLinearMips() || in_.map != nullptr);
}

void NpuHost::setMip(lsfg_npu_xfer& x, int level, const uint8_t* data, uint32_t stride) const {
    (lsfg4() ? x.l4_mip : x.mip)[level] = data;
    (lsfg4() ? x.l4_mip_stride : x.mip_stride)[level] = stride;
}

void NpuHost::setMotion(lsfg_npu_xfer& x, uint8_t* out) const {
    if (lsfg4()) {
        for (int i = 0; i < images_; i++) x.l4_out[i] = out + motOff_[0][i];   // rows as in the service's memory
        return;
    }
    for (int g = 0; g < LSFG_NPU_GENS; g++)
        for (int i = 0; i < images_; i++) x.mot[g][i] = reinterpret_cast<uint16_t*>(out + motOff_[g][i]);
}

uint32_t NpuHost::generated(const lsfg_npu_answer& a, int asked) const {
    return a.sets > 0 ? (uint32_t)(lsfg4() ? asked : a.sets) : 0;
}

bool NpuHost::attach(LsfgChain* chain, VkExtent2D extent) {
    detach();
    if (!device_ || !chain || !enabled()) return false;
    VkDeviceSize in = 0, out = 0;
    x_.model = chain->IsLsfg4() ? LSFG_NPU_MODEL_4 : LSFG_NPU_MODEL_3;
    const VkExtent2D flow = chain->FlowLevel(0).Extent();
    levels_ = lsfg4() ? lsfg_npu_l4_levels(flow.width, flow.height) : LSFG_NPU_LEVELS;
    images_ = (int)chain->MotionImages();
    bool shape = levels_ <= LSFG_NPU_LEVELS && images_ == (lsfg4() ? (int)LSFG_NPU_L4_OUTS : (int)LSFG_NPU_IMAGES);
    const uint32_t mipTexel = lsfg4() ? 4 : 1;
    for (int l = 0; l < LSFG_NPU_LEVELS; l++) {
        const VkExtent2D e = chain->FlowLevel((size_t)l).Extent();
        x_.w[l] = e.width;
        x_.h[l] = e.height;
        mipRow_[l] = lsfg4() ? lsfg_npu_l4_pitch(e.width, mipTexel) / mipTexel : (e.width + 63u) & ~63u;
        mipOff_[l] = in;
        if (l < levels_) in += align64((VkDeviceSize)mipRow_[l] * mipTexel * e.height);
        if (lsfg4()) shape = shape && e.width == lsfg_npu_l4_size(flow.width, l) && e.height == lsfg_npu_l4_size(flow.height, l);
    }
    inSize_ = in;
    // An image of another size than the engine's cannot be filled. LSFG 3.1's are ((w + 1) / 2 + 1) / 2 a side.
    x_.ow = ((x_.w[0] + 1) / 2 + 1) / 2;
    x_.oh = ((x_.h[0] + 1) / 2 + 1) / 2;
    for (int g = 0; shape && g < (lsfg4() ? 1 : LSFG_NPU_GENS); g++)
        for (int i = 0; i < images_; i++) {
            uint32_t w = x_.ow, h = x_.oh, texel = 8, row = w * texel;
            if (lsfg4()) {
                int level = 0;
                uint32_t ch = 0, bytes = 0;
                lsfg_npu_l4_form(i, &level, &ch, &bytes);
                w = lsfg_npu_l4_size(flow.width, level);
                h = lsfg_npu_l4_size(flow.height, level);
                texel = ch * bytes;
                row = lsfg_npu_l4_pitch(w, texel);
            }
            const VkExtent2D e = chain->Motion((size_t)i).Extent();
            shape = shape && e.width == w && e.height == h;
            motRow_[i] = row / texel;
            motOff_[g][i] = out;
            out += align64((VkDeviceSize)row * h);
        }
    const bool needIn = !chain->HasLinearMips();
    if (!shape || (needIn && !makeMem(in_, in, VK_BUFFER_USAGE_TRANSFER_DST_BIT))
        || !makeMem(out_, out, VK_BUFFER_USAGE_TRANSFER_SRC_BIT)) {
        NLOG("LSFG Native: no exchange buffers with the compute DSP for a %ux%u flow (%s)", x_.w[0], x_.h[0],
             shape ? "no memory" : "the motion images have another size");
        freeMem(in_);
        freeMem(out_);
        return false;
    }
    for (int l = 0; l < levels_; l++) {
        if (chain->HasLinearMips()) {
            const LsfgImage& img = chain->FlowLevel((size_t)l, 0);
            setMip(x_, l, img.LinearHostData(), img.LinearRowPitch());
        } else {
            setMip(x_, l, in_.map + mipOff_[l], mipRow_[l] * mipTexel);
        }
    }
    x_.mip_direct = 0;
    x_.mot_direct = 0;
    x_.bac_in = nullptr;
    x_.bac_out = nullptr;
    x_.bac_w = 0;
    x_.bac_h = 0;
    x_.bac_on = 0;
    x_.bac_reset = 0;
    bacTried_ = false;
    bacWasOn_ = false;
    bacSkipLogged_ = false;
    setMotion(x_, out_.map);
    chain_ = chain;
    extent_ = extent;
    if (g_pipe) lsfg_npu_pipe_set_bacteria(g_pipe, hudHold_ ? 1 : 0);
    return true;
}

bool NpuHost::bacFitsService() {
    if (!g_pipe || !lsfg_npu_pipe_bac_ok(g_pipe)) return false;
    const lsfg_npu_msg* L = lsfg_npu_pipe_layout(g_pipe);
    if (!L || L->t2[1] <= 0 || L->t2[2] <= 0 || L->t2[3] <= 0) return false;
    const uint64_t cap = (uint64_t)L->t2[3];
    if (LsfgBacteriaVk::formatSupported(extent_, format_, cap)) {
        const uint64_t inB = LsfgBacteriaVk::packedInputBytes(extent_);
        const uint64_t outB = (uint64_t)(extent_.width >> 2) * (uint64_t)(extent_.height >> 2);
        if ((uint64_t)L->t2[1] + inB <= L->mem_size && (uint64_t)L->t2[2] + outB <= L->mem_size)
            return true;
    }
    if (!bacSkipLogged_) {
        bacSkipLogged_ = true;
        const uint64_t need = (extent_.width >= 4 && extent_.height >= 4 &&
                               (extent_.width & 3u) == 0 && (extent_.height & 3u) == 0)
                              ? LsfgBacteriaVk::packedInputBytes(extent_) : 0;
        NLOG("LSFG Native: BacterIA HUD hold skipped for %ux%u (fmt %u, needs %llu B, service capacity %d B)",
             extent_.width, extent_.height, (unsigned)format_, (unsigned long long)need, L->t2[3]);
    }
    return false;
}

bool NpuHost::ensureBacNonQueued() {
    if (bacVk_.nonQueueReady()) return true;
    if (!device_ || !chain_) return false;
    const lsfg_npu_msg* L = g_pipe ? lsfg_npu_pipe_layout(g_pipe) : nullptr;
    const uint64_t cap = (L && L->t2[3] > 0) ? (uint64_t)L->t2[3] : 0;
    if (!bacVk_.ready()) {
        if (bacTried_) return false;
        bacTried_ = true;
        if (!bacVk_.init(*device_, extent_, format_, cap)) return false;
    }
    const VkDeviceSize bi = LsfgBacteriaVk::packBufferBytes(extent_);
    const VkDeviceSize bo = LsfgBacteriaVk::w4BufferBytes(extent_);
    if (!makeMem(bacIn_, bi, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) ||
        !makeMem(bacOut_, bo, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)) {
        freeMem(bacIn_);
        freeMem(bacOut_);
        return false;
    }
    bacVk_.bindNonQueued(*chain_, bacIn_.buffer, bacOut_.buffer);
    x_.bac_in = bacIn_.map;
    x_.bac_out = bacOut_.map;
    x_.bac_w = extent_.width;
    x_.bac_h = extent_.height;
    return bacVk_.nonQueueReady();
}

bool NpuHost::ensureBacQueued() {
    if (bacVk_.queueReady()) return true;
    if (!device_ || !chain_ || !queueMade_) return false;
    const lsfg_npu_msg* L = g_pipe ? lsfg_npu_pipe_layout(g_pipe) : nullptr;
    const uint64_t cap = (L && L->t2[3] > 0) ? (uint64_t)L->t2[3] : 0;
    if (!bacVk_.ready()) {
        if (bacTried_) return false;
        bacTried_ = true;
        if (!bacVk_.init(*device_, extent_, format_, cap)) return false;
    }
    const VkDeviceSize bi = LsfgBacteriaVk::packBufferBytes(extent_);
    const VkDeviceSize bo = LsfgBacteriaVk::w4BufferBytes(extent_);
    VkBuffer inBufs[kFlights]{}, outBufs[kFlights]{};
    bool ok = true;
    for (uint64_t k = 0; k < kFlights && ok; k++) {
        Flight& f = flight_[k];
        ok = makeMem(f.bacIn, bi, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) &&
             makeMem(f.bacOut, bo, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
        if (ok) {
            inBufs[k] = f.bacIn.buffer;
            outBufs[k] = f.bacOut.buffer;
            f.x.bac_in = f.bacIn.map;
            f.x.bac_out = f.bacOut.map;
            f.x.bac_w = extent_.width;
            f.x.bac_h = extent_.height;
        }
    }
    if (!ok) {
        for (Flight& f : flight_) {
            freeMem(f.bacIn);
            freeMem(f.bacOut);
            f.x.bac_in = nullptr;
            f.x.bac_out = nullptr;
        }
        return false;
    }
    bacVk_.bindQueued(*chain_, inBufs, outBufs);
    return bacVk_.queueReady();
}

// Asks for the engine of this chain's flow size. Only with no frame inside it.
bool NpuHost::engineReady() {
    if (!engage()) return false;
    uint32_t ow = 0, oh = 0;
    int hello = 0;
    const bool ready = lsfg_npu_pipe_service(g_pipe, &x_, 1, &ow, &oh, &hello) && lsfg_npu_pipe_motion_ok(g_pipe)
        && lsfg_npu_pipe_start(g_pipe);
    if (hello == LSFG_NPU_READY_FLOW_MEMORY) {
        g_refusal.store({g_connectGeneration, flowPercent_});
    } else if (hello && g_refusal.load().flow) g_refusal.store({});
    setOpen(ready);
    if (ready) {
        lsfg_npu_pipe_set_bacteria(g_pipe, hudHold_ ? 1 : 0);
        const int mfd = lsfg_npu_pipe_mem_fd(g_pipe);
        const uint64_t connId = lsfg_npu_pipe_conn_id(g_pipe);
        const lsfg_npu_msg* L = lsfg_npu_pipe_layout(g_pipe);
        // Only LSFG 3.1's frames that are not queued read and write the service's memory from the GPU.
        if (!lsfg4() && connId != 0 && (!rpcMem_.tried || rpcMem_.connId != connId || rpcMem_.srcFd != mfd)) {
            tryImportRpcmem(mfd, connId, L ? (VkDeviceSize)L->mem_size : 0);
        }
    }
    if (ow && oh) {
        fit_ = VkExtent2D{ow, oh};
        fitFor_ = extent_;
        fitAsked_ = VkExtent2D{x_.w[0], x_.h[0]};
    }
    return ready;
}

void NpuHost::quiesce() {
    if (inside_) {
        lsfg_npu_answer a{};
        lsfg_npu_pipe_join(g_pipe, &a);
        inside_ = false;
    }
    if (g_pipe) lsfg_npu_pipe_mot_release(g_pipe, 0);
    pending_ = false;
}

void NpuHost::release() {
    queueDrop(nullptr);
    t2Drop();
    if (!g_engaged.load()) return;
    quiesce();
    lsfg_npu_pipe_close(g_pipe);
    g_refusal.store({});
    g_open.store(false);
    g_closedSince.store(0);
    g_engaged.store(false);
}

bool NpuHost::detach() {
    release();
    // Frames that were not waited for may still use the chain's images and these buffers.
    vkp_queue_settle();
    const bool done = !vkp_completion_unknown();
    if (queueMade_ && chain_) {
        for (uint64_t k = 0; k < kFlights; k++) vkp_effects_forget_image(chain_->Queued((size_t)k).Handle());
    }
    if (!done) {
        // Left to the device's own teardown.
        in_ = out_ = bacIn_ = bacOut_ = Mem{};
        rpcMem_ = RpcmemImport{};
        for (Flight& f : flight_) f.in = f.out = f.bacIn = f.bacOut = Mem{};
        bacVk_.abandon();
    } else {
        bacVk_.destroy();
    }
    freeRpcmem();
    freeMem(in_);
    freeMem(out_);
    freeMem(bacIn_);
    freeMem(bacOut_);
    if (done && queueMade_ && chain_) chain_->DropQueue();
    if (queueMade_)
        for (Flight& f : flight_) {
            freeMem(f.in);
            freeMem(f.out);
            freeMem(f.bacIn);
            freeMem(f.bacOut);
        }
    bacTried_ = false;
    bacWasOn_ = false;
    bacSkipLogged_ = false;
    queueMade_ = queueRefused_ = false;
    chain_ = nullptr;
    refused_ = nullptr;
    return done;
}

void NpuHost::readMips(VkCommandBuffer cmd, int flight) {
    const bool linear = flight < 0 ? chain_->HasLinearMips() : chain_->HasLinearQueuedMips();
    if (linear) {
        VkMemoryBarrier host{};
        host.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        host.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        host.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                               0, 1, &host, 0, nullptr, 0, nullptr);
        return;
    }
    VkImageMemoryBarrier b[LSFG_NPU_LEVELS];
    const auto level = [&](int l) {
        return (flight < 0 ? chain_->FlowLevel((size_t)l) : chain_->QueuedLevel((size_t)flight, (size_t)l)).Handle();
    };
    const lsfg_npu_msg* L = (flight < 0 && rpcMem_.ok && g_pipe) ? lsfg_npu_pipe_layout(g_pipe) : nullptr;
    const bool directRpc = (L != nullptr);
    const VkBuffer to = flight < 0 ? (directRpc ? rpcMem_.buffer : in_.buffer) : flight_[flight].in.buffer;
    for (int l = 0; l < levels_; l++)
        b[l] = bar(level(l), VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_GENERAL,
                   VK_IMAGE_LAYOUT_GENERAL);
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr,
                           0, nullptr, (uint32_t)levels_, b);
    for (int l = 0; l < levels_; l++) {
        const VkDeviceSize off = directRpc ? (VkDeviceSize)L->mip[l].off : mipOff_[l];
        const uint32_t rowLen = directRpc ? 0u : mipRow_[l];
        const VkBufferImageCopy r = whole(off, VkExtent2D{x_.w[l], x_.h[l]}, rowLen);
        vkd.CmdCopyImageToBuffer(cmd, level(l), VK_IMAGE_LAYOUT_GENERAL, to, 1, &r);
    }
    for (int l = 0; l < levels_; l++) {
        b[l].srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        b[l].dstAccessMask = kShader;
    }
    VkMemoryBarrier host{};
    host.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    host.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    host.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &host, 0, nullptr,
                           (uint32_t)levels_, b);
}

void NpuHost::writeMotion(VkCommandBuffer cmd, uint32_t generation, VkBuffer from) {
    if (lsfg4() && generation > 0) return;   // the first generated frame's images serve the others
    VkImageMemoryBarrier b[LSFG_NPU_L4_OUTS];
    for (int i = 0; i < images_; i++) {
        LsfgImage& im = chain_->Motion((size_t)i);
        b[i] = bar(im.Handle(), im.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader, VK_ACCESS_TRANSFER_WRITE_BIT,
                   im.Layout(), VK_IMAGE_LAYOUT_GENERAL);
        im.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    vkd.CmdPipelineBarrier(cmd, kAll, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, (uint32_t)images_, b);
    for (int i = 0; i < images_; i++) {
        const LsfgImage& im = chain_->Motion((size_t)i);
        const VkBufferImageCopy r = whole(motOff_[generation][i], im.Extent(), motRow_[i]);
        vkd.CmdCopyBufferToImage(cmd, from, im.Handle(), VK_IMAGE_LAYOUT_GENERAL, 1, &r);
    }
    for (int i = 0; i < images_; i++) {
        b[i].srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        b[i].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        b[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    }
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr,
                           0, nullptr, (uint32_t)images_, b);
}

void NpuHost::writeMotionDirect(VkCommandBuffer cmd, VkBuffer from, const lsfg_npu_msg* layout) {
    VkDeviceSize offs[LSFG_NPU_IMAGES]{};
    bool have[LSFG_NPU_IMAGES]{};
    for (uint32_t k = 0; k < layout->nmotion; k++) {
        int img = -1, ch0 = -1;
        if (lsfg_npu_motion_place(layout->motion[k].name, layout->motion[k].ch, &img, &ch0) &&
            layout->motion[k].ch == 4 && ch0 == 0 && img >= 0 && img < LSFG_NPU_IMAGES) {
            offs[img] = (VkDeviceSize)layout->motion[k].off;
            have[img] = true;
        }
    }
    if (!have[0] || !have[1] || !have[2]) {
        writeMotion(cmd, 0, out_.buffer);
        return;
    }
    VkImageMemoryBarrier b[LSFG_NPU_IMAGES];
    for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
        LsfgImage& im = chain_->Motion((size_t)i);
        b[i] = bar(im.Handle(), im.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader, VK_ACCESS_TRANSFER_WRITE_BIT,
                   im.Layout(), VK_IMAGE_LAYOUT_GENERAL);
        im.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    vkd.CmdPipelineBarrier(cmd, kAll, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, LSFG_NPU_IMAGES, b);
    for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
        const VkBufferImageCopy r = whole(offs[i], VkExtent2D{x_.ow, x_.oh});
        vkd.CmdCopyBufferToImage(cmd, from, chain_->Motion((size_t)i).Handle(), VK_IMAGE_LAYOUT_GENERAL, 1, &r);
    }
    for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
        b[i].srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        b[i].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        b[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    }
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr,
                           0, nullptr, LSFG_NPU_IMAGES, b);
}

void NpuHost::copyFrame(VkCommandBuffer cmd, VkImage from, VkImageLayout fromOld, VkAccessFlags fromAccess,
                        VkImage to, VkImageLayout toOld, VkAccessFlags toAccess) {
    const VkImageMemoryBarrier before[] = {
        bar(from, fromAccess, VK_ACCESS_TRANSFER_READ_BIT, fromOld, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
        bar(to, toAccess, VK_ACCESS_TRANSFER_WRITE_BIT, toOld, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    };
    vkd.CmdPipelineBarrier(cmd, kAll, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, before);
    VkImageCopy region{};
    region.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.srcSubresource.layerCount = 1;
    region.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.dstSubresource.layerCount = 1;
    region.extent = {extent_.width, extent_.height, 1};
    vkd.CmdCopyImage(cmd, from, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, to, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1,
                     &region);
    const VkAccessFlags after = kShader | VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    const VkImageMemoryBarrier back[] = {
        bar(from, VK_ACCESS_TRANSFER_READ_BIT, after, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL),
        bar(to, VK_ACCESS_TRANSFER_WRITE_BIT, after, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL),
    };
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, kAll, 0, 0, nullptr, 0, nullptr, 2, back);
}

void NpuHost::idle(bool wanted, const char* why) {
    if (!wanted) {
        if (idleTold_) {
            NLOG("LSFG Native: the compute DSP is generating again");
            idleTold_ = 0;
            idle_ = 0;
        }
        return;
    }
    idle_++;
    if (!idleTold_ || idle_ >= 600) {
        NLOG("LSFG Native: %d game frame(s) without a generated one on the compute DSP: %s", idle_, why);
        idleTold_ = 1;
        idle_ = 0;
    }
}

int NpuHost::answerFd() { return g_answerFd; }

bool NpuHost::queues() const { return hasInputs() && !queueRefused_ && vkp_queue_supported(); }

VkImage NpuHost::queuedImage(VkExtent2D extent, VkFormat format) const {
    if (!queues() || !queueMade_ || queueFull() || failed_ || !chain_) return VK_NULL_HANDLE;
    if (extent_.width != extent.width || extent_.height != extent.height || format_ != format)
        return VK_NULL_HANDLE;
    if (owed_ == 0 && !(g_pipe && lsfg_npu_pipe_connected(g_pipe))) return VK_NULL_HANDLE;
    return chain_->Queued((size_t)(queueIn_ % kFlights)).Handle();
}

bool NpuHost::makeQueue() {
    if (queueMade_ || queueRefused_) return queueMade_;
    g_device = device_->Handle();
    bool ok = vkd.WaitForFences && chain_->MakeQueue(*device_, *shaders_, format_);
    const bool linearMips = ok && chain_->HasLinearQueuedMips();
    for (uint64_t k = 0; k < kFlights && ok; k++) {
        Flight& f = flight_[k];
        ok = (linearMips || makeMem(f.in, inSize_, VK_BUFFER_USAGE_TRANSFER_DST_BIT))
            && makeMem(f.out, out_.size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        if (!ok) break;
        f.x = x_;
        f.x.mip_direct = 0;
        f.x.mot_direct = 0;
        for (int l = 0; l < levels_; l++) {
            if (linearMips) {
                const LsfgImage& img = chain_->QueuedLevel((size_t)k, (size_t)l);
                setMip(f.x, l, img.LinearHostData(), img.LinearRowPitch());
            } else {
                setMip(f.x, l, f.in.map + mipOff_[l], mipRow_[l] * (lsfg4() ? 4u : 1u));
            }
        }
        setMotion(f.x, f.out.map);
        f.x.bac_in = nullptr;
        f.x.bac_out = nullptr;
        f.x.bac_w = 0;
        f.x.bac_h = 0;
        f.x.bac_on = 0;
        f.x.bac_reset = 0;
    }
    if (!ok) {
        chain_->DropQueue();
        for (Flight& f : flight_) {
            freeMem(f.in);
            freeMem(f.out);
            freeMem(f.bacIn);
            freeMem(f.bacOut);
        }
    }
    queueMade_ = ok;
    queueRefused_ = !ok;
    NLOG(ok ? (linearMips ? "LSFG Native: frames are queued on the GPU for the compute DSP (linear mipmaps)"
                          : "LSFG Native: frames are queued on the GPU for the compute DSP")
            : "LSFG Native: no memory to queue frames for the compute DSP: each one is waited for");
    return ok;
}

// A game faster than the refresh rate divided by the multiplier gets fewer generated frames, spread evenly. A little more
// is asked for than fits: the display keeps a short reserve.
uint32_t NpuHost::fitRefresh(uint32_t planned, float room) {
    if (planned == 0 || room <= 0.0f) return planned;
    room *= 1.03f;
    if (room >= (float)(planned + 1)) {
        room_ = 0.0f;
        return planned;
    }
    room_ = std::min(room_ + room, (float)(planned + 2));
    const uint32_t images = std::clamp((uint32_t)room_, 1u, planned + 1);
    room_ = std::max(room_ - (float)images, 0.0f);
    return images - 1;
}

void NpuHost::queueFeed() {
    for (; queuePosted_ < queueIn_; queuePosted_++) {
        const uint64_t k = queuePosted_ % kFlights;
        const Flight& f = flight_[k];
        if (f.bare) continue;
        if (!lsfg_npu_pipe_room(g_pipe)) return;
        lsfg_npu_pipe_post(g_pipe, k + 1, f.number, &f.x, kInputsMs, kDeadlineMs, 1, f.generations);
        owed_++;
    }
}

bool NpuHost::queueFrame(VkCommandBuffer cmd, VkImage source, uint64_t count, uint32_t planned, bool warm,
                         uint32_t capacity, uint32_t serial) {
    const bool going = queueOut_ != queueIn_;
    const bool follows = queuedLast_ && serial == lastSerial_ + 1;
    queuedLast_ = false;
    t2EndHistory("a Tier 1 frame came between");
    if (!queues() || !vkp_pass_can_queue() || queueFull()) return false;
    planned = std::min({planned, capacity, genCap(), (uint32_t)LSFG_NPU_GENS});
    const bool asked = planned >= 1 && warm;
    quiet_ = asked ? 0 : quiet_ + 1;
    if (!asked && !going && !(follows && quiet_ < kQuietFrames)) return false;
    if (!going) {
        if (t2Out_ != t2In_) t2Drop();
        if (inside_) skip_ += 2;
        quiesce();
    }
    const bool service = !failed_ && (owed_ > 0 || engineReady());
    if (!(service || queueMade_) || !makeQueue()) return false;
    // After a gap the pictures shown last are old: the engine starts its history again.
    if (!follows || (queueIn_ && nowMs() - flight_[(queueIn_ - 1) % kFlights].sentMs > kStaleMs)) skip_ += 2;
    lastSerial_ = serial;

    const uint64_t k = queueIn_ % kFlights;
    LsfgImage& picture = chain_->Queued(k);
    if (source != picture.Handle()) {
        copyFrame(cmd, source, VK_IMAGE_LAYOUT_GENERAL,
                  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | kShader, picture.Handle(),
                  picture.Layout(), picture.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader | VK_ACCESS_TRANSFER_READ_BIT);
    } else {
        const VkImageMemoryBarrier b = bar(picture.Handle(),
            VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | kShader,
            VK_ACCESS_SHADER_READ_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL);
        vkd.CmdPipelineBarrier(cmd,
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT |
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr, 0, nullptr, 1, &b);
    }
    picture.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    if (g_pipe) lsfg_npu_pipe_set_bacteria(g_pipe, hudHold_ ? 1 : 0);
    const bool bacOn = service && hudHold_ && bacFitsService() && ensureBacQueued();
    if (service) {
        chain_->DispatchQueued(cmd, k);
        readMips(cmd, (int)k);
        if (bacOn) bacVk_.dispatchPackQueued(cmd, (size_t)k, follows && queueIn_ > 0);
    }
    const VkFence done = vkp_pass_queue();
    if (done == VK_NULL_HANDLE) return true;   // the recording is closed: this frame is not shown
    g_inputsDone[k] = done;
    Flight& f = flight_[k];
    f.count = count;
    f.number = count + skip_;
    f.generations = (int)std::max(planned, 1u);
    f.asked = asked && service;
    f.bare = !service;
    f.sentMs = nowMs();
    f.x.bac_on = bacOn ? 1 : 0;
    f.x.bac_reset = (bacOn && (!bacWasOn_ || !follows)) ? 1 : 0;
    bacWasOn_ = bacOn;
    queueIn_++;
    queueFeed();
    queuedLast_ = true;
    idle(asked && !service, "the engine is not open (tried again every few seconds)");
    return true;
}

bool NpuHost::queueReady(bool makeRoom) {
    if (queueOut_ == queueIn_) return false;
    if (flight_[queueOut_ % kFlights].bare) return true;
    queueFeed();
    return queueOut_ < queuePosted_ && (lsfg_npu_pipe_answered(g_pipe) || (makeRoom && queueFull()));
}

bool NpuHost::queuePeek(bool makeRoom, VkExtent2D* extent, uint32_t* ngen) {
    if (!queueReady(makeRoom)) return false;
    const uint64_t k = queueOut_ % kFlights;
    const Flight& f = flight_[k];
    if (f.bare) {
        if (extent) *extent = extent_;
        if (ngen) *ngen = 0;
        return true;
    }
    lsfg_npu_answer a{};
    if (!lsfg_npu_pipe_peek(g_pipe, &a)) {
        if (!(makeRoom && queueFull())) return false;
        lsfg_npu_pipe_peek_wait(g_pipe, &a);
    }
    if (extent) *extent = extent_;
    if (ngen) *ngen = (a.ok && !failed_ && f.asked) ? generated(a, f.generations) : 0;
    return true;
}

uint32_t NpuHost::queueOut(VkCommandBuffer cmd, const VkImage* images, const VkImageView* views, uint32_t capacity,
                           VkImage* real, VkExtent2D* extent) {
    lsfg_npu_pipe* p = g_pipe;
    const uint64_t k = queueOut_ % kFlights;
    const Flight& f = flight_[k];
    const bool posted = !f.bare;
    lsfg_npu_answer a{};
    const double t0 = nowMs();
    const bool ok = posted && lsfg_npu_pipe_join(p, &a) != 0 && !failed_;
    const double joinMs = nowMs() - t0;
    if (posted) {
        // Every frame on its way has a motion area of its own.
        lsfg_npu_pipe_mot_release(p, 0);
        owed_--;
    }
    queueOut_++;
    if (posted && !ok) queueBare();
    letGo();
    queueFeed();
    LsfgImage& picture = chain_->Queued(k);
    picture.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    uint32_t gn = ok && f.asked ? generated(a, f.generations) : 0;
    if (gn > capacity) gn = 0;
    const bool bacBlend = a.bac_ok && hudHold_ && bacVk_.queueReady();
    for (uint32_t g = 0; g < gn; g++) {
        writeMotion(cmd, g, f.out.buffer);
        chain_->DispatchGenerateQueued(*device_, cmd, (size_t)k, gn, g, images[g], views[g], extent_);
        if (bacBlend) bacVk_.dispatchBlendQueued(cmd, (size_t)k, images[g], views[g]);
    }
    if (posted) {
        lsfg_npu_pipe_account(p, &a, (int)gn, joinMs);
        if (lsfg_npu_pipe_frames(p) >= 120) lsfg_npu_pipe_log(p, kOverlappedLog);
    }
    *real = picture.Handle();
    *extent = extent_;
    return gn;
}

void NpuHost::takeOwed() {
    for (; owed_ > 0; owed_--) {
        lsfg_npu_answer a{};
        lsfg_npu_pipe_join(g_pipe, &a);
        lsfg_npu_pipe_mot_release(g_pipe, 0);
    }
}

// After a late or failed answer the frames on their way are shown all the same, each in its turn and without a generated
// one. Those the worker has keep their turn until it is through with them: nothing waits for it here.
void NpuHost::queueBare() {
    failed_ = true;
    for (uint64_t i = queuePosted_; i < queueIn_; i++) flight_[i % kFlights].bare = true;
}

// The engine is let go with no frame inside, and asked for again later.
void NpuHost::letGo() {
    if (!failed_ || owed_ > 0) return;
    failed_ = false;
    setOpen(false);
    lsfg_npu_pipe_drop(g_pipe, "late or failed", 1);
}

void NpuHost::queueDrop(const char* why) {
    if (queueOut_ == queueIn_) return;
    const unsigned n = (unsigned)(queueIn_ - queueOut_);
    takeOwed();
    letGo();
    queuePosted_ = queueOut_ = queueIn_;
    queuedLast_ = false;
    skip_ += 2;
    if (why && breaks_++ % 60 == 0)
        NLOG("LSFG Native: %u frame(s) on their way to the compute DSP were given up: %s", n, why);
}

uint32_t NpuHost::frame(VkCommandBuffer cmd, VkImage source, uint64_t count, uint32_t planned, bool warm,
                        bool target, const VkImage* images, const VkImageView* views, uint32_t capacity,
                        uint32_t serial) {
    t2EndHistory("a Tier 1 frame came between");
    lsfg_npu_pipe* p = g_pipe;
    if (!p) return 0;
    queueDrop("a frame could not be queued");
    t2Drop();
    if (pending_) {
        pending_ = false;
        lsfg_npu_pipe_mot_release(p, 0);
    }
    // A late motion answer can leave a real picture behind. A skipped frame can already have shown a newer one.
    const bool consecutive = serial == lastSerial_ + 1 && pendingCount_ + 1 == count;
    const bool stale = inside_ && (!consecutive || nowMs() - postMs_ > kStaleMs);
    if (stale) {
        skip_ += 2;
        if (breaks_++ % 60 == 0)
            NLOG("LSFG Native: the frame with the compute DSP was left behind (%u compositor frame(s), %.0f ms): "
                 "started again", serial - lastSerial_, nowMs() - postMs_);
    }
    lastSerial_ = serial;
    const bool had = inside_;
    const bool buffers = hasInputs() && out_.map;
    const bool service = had || (buffers && engineReady());
    const uint32_t cap = std::min<uint32_t>(std::min<uint32_t>(capacity, genCap()), LSFG_NPU_GENS);
    if (planned > cap) planned = cap;
    // With a target rate the pacer asks for no generated frame on some warm frames; the engine is still fed through
    // them so that its history stays whole.
    const bool asked = planned >= 1 && warm;
    const bool stay = had && planned == 0 && warm && target;
    const bool keep = !stale && buffers && (stay || (asked && service));
    uint32_t shown = 0;
    bool late = false, ok = true;
    if (had) {
        lsfg_npu_answer a{};
        const double t0 = nowMs();
        ok = lsfg_npu_pipe_join(p, &a) != 0;
        const double joinMs = nowMs() - t0;
        inside_ = false;
        uint32_t gn = ok && keep && insideAsked_ ? generated(a, insideNg_) : 0;
        if (gn > capacity) gn = 0;
        const bool bacBlend = a.bac_ok && hudHold_ && bacVk_.nonQueueReady();
        for (uint32_t g = 0; g < gn; g++) {
            if (gn == 1 && a.mot_direct && rpcMem_.ok && lsfg_npu_pipe_layout(p)) {
                writeMotionDirect(cmd, rpcMem_.buffer, lsfg_npu_pipe_layout(p));
            } else {
                writeMotion(cmd, g, out_.buffer);
            }
            chain_->SetTarget(*device_, gn, g, g, views[g]);
            chain_->DispatchGenerate(cmd, count - 1, gn, g, g, images[g], extent_);
            if (bacBlend) bacVk_.dispatchBlendNonQueued(cmd, count - 1, images[g], views[g]);
        }
        lsfg_npu_pipe_account(p, &a, (int)gn, joinMs);
        if (lsfg_npu_pipe_frames(p) >= 120) lsfg_npu_pipe_log(p, kOverlappedLog);
        if (!ok) {
            setOpen(false);
            lsfg_npu_pipe_drop(p, "late or failed", 1);
        }
        if (ok && keep) {
            shown = gn;
            late = true;
        } else if (consecutive && capacity >= 1) {
            // The path is left: the frame that was with the worker is shown first, then this one as it is.
            LsfgImage& prev = chain_->Input(count - 1);
            copyFrame(cmd, prev.Handle(), prev.Layout(), kShader, images[0], VK_IMAGE_LAYOUT_GENERAL, kShader);
            prev.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
            shown = 1;
        }
    }
    const bool in = keep && ok;
    if (chain_) {
        LsfgImage& now = chain_->Input(count);
        copyFrame(cmd, source, VK_IMAGE_LAYOUT_GENERAL,
                  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | kShader, now.Handle(),
                  now.Layout(), now.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader);
        now.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    if (in) {
        chain_->DispatchMipmaps(cmd, count);
        readMips(cmd);
        const bool bacOn = hudHold_ && bacFitsService() && ensureBacNonQueued();
        if (bacOn) bacVk_.dispatchPackNonQueued(cmd, count, consecutive);
        x_.bac_on = bacOn ? 1 : 0;
        x_.bac_reset = (bacOn && (!bacWasOn_ || !consecutive)) ? 1 : 0;
        bacWasOn_ = bacOn;
        pending_ = true;
        pendingCount_ = count;
        pendingNg_ = planned >= 1 ? (int)planned : 1;
        pendingAsked_ = asked;
    }
    if (late) {
        LsfgImage& prev = chain_->Input(count - 1);
        copyFrame(cmd, prev.Handle(), prev.Layout(), kShader, source, VK_IMAGE_LAYOUT_GENERAL,
                  kShader | VK_ACCESS_TRANSFER_READ_BIT);
        prev.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    idle(!in && planned >= 1 && warm,
         !buffers ? "no exchange buffers"
                  : !lsfg_npu_pipe_connected(p) ? "the engine is not open (tried again every few seconds)"
                  : !lsfg_npu_pipe_motion_ok(p) ? "the engine does not give the three motion images" : "starting");
    return shown;
}

void NpuHost::frameDone() {
    if (!pending_) return;
    pending_ = false;
    lsfg_npu_pipe* p = g_pipe;
    if (chain_ && chain_->HasLinearMips()) {
        for (int l = 0; l < levels_; l++) {
            const LsfgImage& img = chain_->FlowLevel((size_t)l, (size_t)(pendingCount_ % 2));
            setMip(x_, l, img.LinearHostData(), img.LinearRowPitch());
        }
        x_.mip_direct = 0;
    } else {
        x_.mip_direct = (rpcMem_.ok && lsfg_npu_pipe_layout(p) != nullptr) ? 1 : 0;
    }
    x_.mot_direct = (rpcMem_.ok && lsfg_npu_pipe_out_f16(p) && pendingNg_ == 1) ? 1 : 0;
    lsfg_npu_pipe_mot_release(p, 0);
    lsfg_npu_pipe_post(p, 0, pendingCount_ + skip_, &x_, 0, kDeadlineMs, 0, pendingNg_);
    postMs_ = nowMs();
    inside_ = true;
    insideAsked_ = pendingAsked_;
    insideNg_ = pendingNg_;
}

// ---------- Tier 2: unified DSP mipmaps + flow + generate -> direct linear AHB ----------

void NpuHost::setT2Callbacks(const lsfg_npu_t2_cb* cb) {
    if (cb) t2Cb_ = *cb;
    else t2Cb_ = lsfg_npu_t2_cb{};
    if (lsfg_npu_pipe* p = pipe()) lsfg_npu_pipe_t2_set_cb(p, cb);
}

void NpuHost::setT2Rot(int rot) {
    t2OutRot_ = (rot == 1 || rot == 3) ? rot : 0;
    if (g_pipe) lsfg_npu_pipe_t2_set_rot(g_pipe, t2OutRot_);
}

bool NpuHost::t2Supported(VkExtent2D extent) {
    if (!enabled() || !chain_ || lsfg4() || !device_ || !vkd.WaitForFences) return false;
    if (extent_.width != extent.width || extent_.height != extent.height) return false;
    if (!t2Cb_.acquire_out || t2Failed_ || failed_) return false;
    if (t2CooldownUntilMs_ > 0.0 && nowMs() < t2CooldownUntilMs_) return false;
    if (!g_pipe) return false;
    // A refused AHB map turns Tier 2 off for a while, not for the process: a new READY (a new engine session,
    // or this host's first) starts clean, and inside one session Tier 2 is tried again once the cooldown runs out,
    // up to kT2MaxRefusals refusals.
    const uint64_t connId = lsfg_npu_pipe_conn_id(g_pipe);
    if (connId != 0 && connId != t2ConnId_) {
        t2ConnId_ = connId;
        t2Refused_ = false;
        t2MapRefusals_ = 0;
        t2RefusedUntilMs_ = 0.0;
        lsfg_npu_pipe_t2_clear_refused(g_pipe);
    }
    if (!t2Refused_ && lsfg_npu_pipe_t2_refused(g_pipe)) t2NoteRefusal();   // its answer was joined where none is read
    if (t2Refused_) {
        if (t2MapRefusals_ >= kT2MaxRefusals || nowMs() < t2RefusedUntilMs_) return false;
        t2Refused_ = false;
        lsfg_npu_pipe_t2_clear_refused(g_pipe);
        NLOG("LSFG Native: trying Tier 2 again after a refused AHB map");
    }
    if (!lsfg_npu_pipe_connected(g_pipe)) {
        if (inside_ || queueOut_ != queueIn_ || t2Out_ != t2In_) return false;
        if (!engineReady()) return false;
    }
    if (!lsfg_npu_pipe_t2_ok(g_pipe)) return false;
    lsfg_npu_pipe_t2_set_rot(g_pipe, t2OutRot_);
    lsfg_npu_pipe_set_bacteria(g_pipe, hudHold_ ? 1 : 0);
    // Gate Tier 2 on the estimated DSP time of one game frame. Per-stage costs on a 4-HVX Hexagon V73 at
    // 1920x1080 with flow at 100 %: mipmaps 1.5 ms (0.85 ms at 1:1, 1.34 ms scaled), flow 8.5 ms (about flow
    // pixels^0.8), 13.0 ms a generation (11.4-12.1 ms measured), 6.2 ms more a further generation, 0.75 ms per
    // output frame when pre-rotating for a portrait panel (ngen + 1 outputs: generated + rotated real), plus
    // 0.36 ms of cache work a frame call and 0.18 ms a further call. When BacterIA HUD hold is on (and supported
    // by the engine), add 5.3 ms for pool + micro-CNN + first fused blend and 1.2 ms per additional generated
    // frame (scaled by pixels and 4 / threads; measured +2.35 / +2.99 / +3.37 ms at 720p x2/x3/x4 on 4 HVX).
    //
    // A game frame is one frame call (mipmaps, flow, the first generation, the rotated real frame) and one further
    // call for each generation after the first, and below 1280x720 a call takes longer than its costs. Timed in
    // the app, a frame call takes 8.6 to 9.1 ms at 960x540 and a further call 7.6 to 8.0 ms, where the costs above
    // come to 6.3 and 5.2 ms; at 1280x720 they take 10.4 to 11.3 and 8.9 to 9.9 ms against 10.6 and 9.1, higher as
    // the DSP warms. So each call's estimate is the larger of its costs and a floor, fitted to that call's time at
    // the MAX corner at 960x540 and 1152x648 (the same weight each; 1152x648 is one launch). At 960x540 the frame
    // call's floor is up to 0.5 ms over the calls timed and the further call's up to 0.4 ms under them: a game
    // frame at x4 took 23.8 to 25.1 ms, against 24.2 estimated. Under 960x540 the calls take less than the floors
    // (5.4 to 5.5 and 4.2 ms at 768x432). The floors were measured with 4 HVX threads, on a portrait panel, with
    // flow at 80 % of the picture (768x432 at 960x540), the scale DroidDeck asks LSFG for: they are not scaled by
    // the thread count, are the same without the rotation and do not move with the flow's size. A floor can only
    // raise the estimate. Nothing above 1280x720 was timed in the app; the estimate there is the costs alone.
    // The HUD hold's time goes on top of a call's floor: at 960x540, where the floors hold, it added 1.2 to
    // 1.4 ms a game frame on the Thor.
    // At DroidDeck's 80 % flow scale this gives 20.8 ms (22.3 portrait) at 1080p x2 (fits 60 Hz, not 120 Hz),
    // 9.9 ms (10.6 portrait) at 720p x2, 18.6 ms (19.6 portrait) at 720p x3, and, both calls at their floors,
    // 9.1 / 16.7 / 24.2 ms at 540p x2/x3/x4 (landscape and portrait). With the HUD hold: 26.1 (27.6), 12.3 (12.9),
    // 21.5 (22.5), and 10.4 / 18.3 / 26.2 ms.
    const double kFrameCallFloorMs = 9.08, kFurtherCallFloorMs = 7.58;
    const int threads = std::max(lsfg_npu_pipe_threads(g_pipe), 1);
    const uint32_t ngen = budgetMult_ >= 2
        ? std::min<uint32_t>(budgetMult_ - 1, (uint32_t)LSFG_NPU_GENS)
        : 2u;
    const float hz = (budgetTarget_ > 0 && (budgetRefreshHz_ <= 0.0f || (float)budgetTarget_ < budgetRefreshHz_))
        ? (float)budgetTarget_
        : (budgetRefreshHz_ > 0.0f ? budgetRefreshHz_ : 60.0f);
    const double ref = 1920.0 * 1080.0;
    const double pxScale = ((double)extent.width * (double)extent.height) / ref;
    // The flow stage runs at the flow size this host asks the service for (the chain's finest flow level, set at
    // attach); the chain's own size, the high side, only if that is somehow unset.
    const double flowPx = x_.w[0] && x_.h[0] ? (double)x_.w[0] * (double)x_.h[0]
                                             : (double)extent.width * (double)extent.height;
    const double flowScale = flowPx / ref;
    const double thrScale = 4.0 / (double)threads;
    const int rotActive = t2OutRot_ ? 1 : 0;
    const double rotOutMs = rotActive ? 0.75 * pxScale * thrScale : 0.0;   // an output frame
    const bool bacActive = hudHold_ && lsfg_npu_pipe_bac_ok(g_pipe) &&
                           ((extent.width & 3u) == 0u) && ((extent.height & 3u) == 0u);
    const double bacFrameMs = bacActive ? 5.3 * pxScale * thrScale : 0.0;
    const double bacFurtherMs = bacActive ? 1.2 * pxScale * thrScale : 0.0;
    const double frameCallMs = std::max(
        (1.5 * pxScale + 8.5 * std::pow(flowScale, 0.8) + 13.0 * pxScale) * thrScale + 2.0 * rotOutMs + 0.36,
        kFrameCallFloorMs) + bacFrameMs;
    const double furtherCallMs = std::max((13.0 + 6.2) * pxScale * thrScale + rotOutMs + 0.18, kFurtherCallFloorMs)
                                 + bacFurtherMs;
    const double estMs = frameCallMs + (double)(ngen - 1) * furtherCallMs;
    const double budgetMs = (1000.0 * (double)(ngen + 1) / (double)hz) * 0.80;
    if (estMs > budgetMs) {
        const int hzInt = (int)(hz + 0.5f);
        const int bacFlag = bacActive ? 1 : 0;
        if (t2BudgetLoggedExt_.width != extent.width || t2BudgetLoggedExt_.height != extent.height ||
            t2BudgetLoggedNgen_ != ngen || t2BudgetLoggedHz_ != hzInt || t2BudgetLoggedThreads_ != threads ||
            t2BudgetLoggedRot_ != rotActive || t2BudgetLoggedHudHold_ != bacFlag) {
            t2BudgetLoggedExt_ = extent;
            t2BudgetLoggedNgen_ = ngen;
            t2BudgetLoggedHz_ = hzInt;
            t2BudgetLoggedThreads_ = threads;
            t2BudgetLoggedRot_ = rotActive;
            t2BudgetLoggedHudHold_ = bacFlag;
            NLOG("LSFG Native: Tier 2 DSP estimate %.1f ms exceeds %.1f ms frame budget (%ux%u x%u @ %d Hz, %d HVX%s%s); using Tier 1",
                 estMs, budgetMs, extent.width, extent.height, ngen + 1, hzInt, threads,
                 rotActive ? ", portrait rot" : "", bacActive ? ", HUD hold" : "");
        }
        return false;
    }
    return true;
}

void NpuHost::t2Feed() {
    for (; t2Posted_ < t2In_; t2Posted_++) {
        const uint64_t k = t2Posted_ % kFlights;
        T2Flight& f = t2Flight_[k];
        if (f.bare) continue;
        if (!lsfg_npu_pipe_room(g_pipe)) return;
        // Sent only while its fds still name the files they named when it was handed over.
        uint64_t dev = 0, ino = 0;
        if (!fileOf(f.in.fd, &dev, &ino) || dev != f.inFile.dev || ino != f.inFile.ino) {
            f.bare = true;
            continue;
        }
        if (f.hasPrev && (!fileOf(f.prev.fd, &dev, &ino) || dev != f.prevFile.dev || ino != f.prevFile.ino))
            f.hasPrev = false;
        const uint64_t tok = g_t2InputsDone[k] != VK_NULL_HANDLE ? (kFlights + k + 1) : 0;
        if (!lsfg_npu_pipe_t2_post(g_pipe, tok, f.number, f.hasPrev ? &f.prev : nullptr, &f.in,
                                   f.extent.width, f.extent.height, kInputsMs, kDeadlineMs, f.generations)) {
            t2Flight_[k].bare = true;
            continue;
        }
        t2Owed_++;
    }
}

void NpuHost::t2Bare() {
    for (uint64_t i = t2Posted_; i < t2In_; i++) t2Flight_[i % kFlights].bare = true;
}

bool NpuHost::t2Submit(const lsfg_npu_t2_buf* in, VkFence gpuFence, VkExtent2D extent, uint32_t planned,
                       uint32_t serial) {
    uint64_t inDev = 0, inIno = 0;
    if (!in || in->fd < 0 || in->stride < extent.width * 4u || (uint64_t)in->stride * extent.height > in->size ||
        !fileOf(in->fd, &inDev, &inIno))
        return false;
    if (!t2Supported(extent) || t2Full()) return false;
    if (g_pipe) lsfg_npu_pipe_set_bacteria(g_pipe, hudHold_ ? 1 : 0);
    bacWasOn_ = false;
    if (queueOut_ != queueIn_) queueDrop("switching to Tier 2");
    queuedLast_ = false;   // the next queued Tier 1 frame does not follow the last one
    if (inside_) { skip_ += 2; quiesce(); }
    g_device = device_->Handle();
    // The last Tier 2 frame is this one's previous frame only if it came just before it, not long ago, at this size,
    // and its buffer is still the file it was. Otherwise the engine's history starts again.
    const T2Flight* last = t2In_ ? &t2Flight_[(t2In_ - 1) % kFlights] : nullptr;
    const bool next = last && serial == lastSerial_ + 1;
    const char* why = t2Last_ ? nullptr : t2Break_;
    if (next && t2Last_) {
        uint64_t dev = 0, ino = 0;
        if (nowMs() - last->sentMs > kStaleMs)
            why = "the last one is more than 250 ms old";
        else if (last->extent.width != extent.width || last->extent.height != extent.height)
            why = "the size changed";
        else if (!fileOf(last->in.fd, &dev, &ino) || dev != last->inFile.dev || ino != last->inFile.ino)
            why = "its buffer was freed";
    }
    const bool hasPrev = next && t2Last_ && !why;
    if (next && why && (++t2Restarts_ <= 5 || t2Restarts_ % 100 == 0))
        NLOG("LSFG Native: a Tier 2 frame without its previous frame (%s): the engine's history starts again (%llu so far)",
             why, (unsigned long long)t2Restarts_);
    t2Break_ = nullptr;
    if (!hasPrev) skip_ += 2;
    lastSerial_ = serial;
    planned = std::min({planned, genCap(), (uint32_t)LSFG_NPU_GENS});
    const uint64_t k = t2In_ % kFlights;
    T2Flight& f = t2Flight_[k];
    f.in = *in;
    f.inFile = FileId{inDev, inIno};
    f.hasPrev = hasPrev;
    if (hasPrev) {
        f.prev = last->in;
        f.prevFile = last->inFile;
    }
    f.number = t2Count_++ + skip_;
    f.generations = (int)planned;
    f.bare = false;
    f.extent = extent;
    f.sentMs = nowMs();
    g_t2InputsDone[k] = gpuFence;
    t2In_++;
    t2Feed();
    t2Last_ = true;
    return true;
}

bool NpuHost::t2Take(bool makeRoom, T2Done* out) {
    if (t2Out_ == t2In_) return false;
    const uint64_t k = t2Out_ % kFlights;
    const T2Flight& f = t2Flight_[k];
    if (!f.bare) {
        t2Feed();
        if (t2Out_ >= t2Posted_ || (!lsfg_npu_pipe_t2_answered(g_pipe) && !(makeRoom && t2Full())))
            return false;
        lsfg_npu_t2_answer a{};
        const bool arrived = lsfg_npu_pipe_t2_join(g_pipe, &a) != 0;
        const bool ok = arrived && !t2Failed_;
        t2Owed_--;
        if (a.map_failed) {
            if (!t2Refused_) t2NoteRefusal();
            t2Bare();
        } else if (!ok) {
            if (a.map_timed_out) {
                t2MapTimeouts_++;
                if (t2MapTimeouts_ >= 2) {
                    const double waitMs = 30000.0 * (double)std::min(t2MapTimeouts_ - 1, 4);
                    t2CooldownUntilMs_ = nowMs() + waitMs;
                    NLOG("LSFG Native: repeated Tier 2 AHB map timeout (%d in a row); using Tier 1 for %.0f s",
                         t2MapTimeouts_, waitMs / 1000.0);
                }
            }
            t2Failed_ = true;
            t2Bare();
        } else {
            t2MapTimeouts_ = 0;
            t2CooldownUntilMs_ = 0.0;
        }
        const bool handGen = out != nullptr && ok && !a.map_failed && a.ngen > 0;
        const bool handRealRot = out != nullptr && ok && !a.map_failed && a.out_rot != 0 && a.real_rot.slot_id >= 0;
        if (out) {
            *out = T2Done{};
            out->extent = f.extent;
            out->real = f.in;
            out->realReady = a.input_ok != 0;
            out->outRot = handRealRot ? a.out_rot : 0;
            out->realRot = handRealRot ? a.real_rot : lsfg_npu_t2_buf{-1, 0, 0, -1, nullptr};
            out->ngen = handGen ? std::min(a.ngen, (int)LSFG_NPU_GENS) : 0;
            for (int g = 0; g < out->ngen; g++) out->gen[g] = a.gen[g];
        }
        if (!handGen && a.ngen > 0 && t2Cb_.abort_out) {
            t2Cb_.abort_out(t2Cb_.ctx, a.gen, a.ngen);
        }
        if (!handRealRot && a.real_rot.slot_id >= 0 && t2Cb_.abort_out) {
            t2Cb_.abort_out(t2Cb_.ctx, &a.real_rot, 1);
        }
    } else {
        bool ready = true;
        if (g_t2InputsDone[k] != VK_NULL_HANDLE && vkd.WaitForFences) {
            ready = vkd.WaitForFences(g_device, 1, &g_t2InputsDone[k], VK_TRUE,
                                      (uint64_t)kInputsMs * 1000000ULL) == VK_SUCCESS;
        }
        if (out) {
            *out = T2Done{};
            out->extent = f.extent;
            out->real = f.in;
            out->realReady = ready;
            out->ngen = 0;
        }
    }
    t2Out_++;
    if (t2Failed_ && t2Owed_ == 0) {
        t2Failed_ = false;
        setOpen(false);
        lsfg_npu_pipe_drop(g_pipe, "Tier 2 late or failed", 1);
    }
    t2Feed();
    return true;
}

void NpuHost::t2ForgetFd(int fd) {
    if (g_pipe && fd >= 0) lsfg_npu_pipe_t2_forget_fd(g_pipe, fd);
}

// The next Tier 2 frame has no previous frame: the last frame was not a Tier 2 one, or Tier 2 was let go. The flag goes
// even with nothing on its way, or a Tier 2 frame after Tier 1 frames would take a buffer from before them.
void NpuHost::t2EndHistory(const char* why) {
    if (!t2Last_) return;
    t2Last_ = false;
    t2Break_ = why;
}

void NpuHost::t2Drop() {
    t2EndHistory("Tier 2 was let go");
    if (t2Out_ == t2In_ && t2Owed_ == 0) return;
    for (; t2Owed_ > 0; t2Owed_--) {
        lsfg_npu_t2_answer a{};
        lsfg_npu_pipe_t2_join(g_pipe, &a);
        if (a.map_failed && !t2Refused_) t2NoteRefusal();
        if (a.ngen > 0 && t2Cb_.abort_out) t2Cb_.abort_out(t2Cb_.ctx, a.gen, a.ngen);
        if (a.real_rot.slot_id >= 0 && t2Cb_.abort_out) t2Cb_.abort_out(t2Cb_.ctx, &a.real_rot, 1);
    }
    if (t2Failed_) {
        t2Failed_ = false;
        setOpen(false);
        lsfg_npu_pipe_drop(g_pipe, "Tier 2 late or failed", 1);
    }
    t2Posted_ = t2Out_ = t2In_;
    skip_ += 2;
}

// A Tier 2 buffer map was refused: Tier 1 for 30 s, then 60, then 90, and after kT2MaxRefusals refusals in one engine
// session Tier 1 until the next READY (each retry is a tier switch that gives up the frames in flight).
void NpuHost::t2NoteRefusal() {
    t2Refused_ = true;
    t2MapRefusals_++;
    if (t2MapRefusals_ >= kT2MaxRefusals) {
        NLOG("LSFG Native: Tier 2 AHB DMA-BUF map refused %d times in this engine session; Tier 1 until the next one",
             t2MapRefusals_);
        return;
    }
    const double waitMs = 30000.0 * (double)t2MapRefusals_;
    t2RefusedUntilMs_ = nowMs() + waitMs;
    NLOG("LSFG Native: Tier 2 AHB DMA-BUF map refused by FastRPC/gralloc (%d in this engine session); "
         "using Tier 1 for %.0f s", t2MapRefusals_, waitMs / 1000.0);
}

}  // namespace lsfg
