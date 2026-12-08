// SPDX-License-Identifier: GPL-3.0-or-later

#include "lsfg_npu_host.hpp"

#include <sys/eventfd.h>
#include <unistd.h>

#include <algorithm>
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
int vkp_queue_supported(void);
int vkp_pass_can_queue(void);
VkFence vkp_pass_queue(void);
void vkp_queue_settle(void);
int vkp_completion_unknown(void);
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
// An engine of this process may be open. The gate keeps a probe and an engine's start from overlapping.
std::atomic<bool> g_engaged{false};
// The engine of this process has answered.
std::atomic<bool> g_open{false};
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

// `token` is the fence's place from 1; 0 means that the inputs are there already.
int waitInputs(void*, uint64_t token, int ms) {
    if (token == 0) return 1;
    return token <= NpuHost::kFlights
        && vkd.WaitForFences(g_device, 1, &g_inputsDone[token - 1], VK_TRUE, (uint64_t)(ms > 0 ? ms : 0) * 1000000ULL)
               == VK_SUCCESS;
}

void answered(void*) {
    const uint64_t one = 1;
    (void)!write(g_answerFd, &one, sizeof one);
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
        lsfg_npu_pipe_set_connect(g_pipe, lsfg_npu_local_open, &g_config);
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

VkBufferImageCopy whole(VkDeviceSize offset, VkExtent2D e) {
    VkBufferImageCopy r{};
    r.bufferOffset = offset;
    r.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    r.imageSubresource.layerCount = 1;
    r.imageExtent = {e.width, e.height, 1};
    return r;
}

constexpr VkAccessFlags kShader = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
constexpr VkPipelineStageFlags kAll = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;

}  // namespace

NpuHost::~NpuHost() { detach(); }

int NpuHost::probe(const char* dspDir, const char* paramsDir, char* reason, size_t n) {
    if (reason && n) reason[0] = 0;
    std::unique_lock<std::mutex> lock(g_gate, std::try_to_lock);
    if (!lock.owns_lock()) return kBusy;
    if (g_engaged.load()) {
        if (g_open.load()) return (int)LSFG_NPU_LOCAL_OK;
        const double closed = g_closedSince.load();
        if (closed == 0 || nowMs() - closed < kOpenMs) return kBusy;
        if (reason && n) std::snprintf(reason, n, "The engine has not opened for %.0f s.", (nowMs() - closed) / 1e3);
        return (int)LSFG_NPU_LOCAL_FAILED;
    }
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
    return lsfg_npu_local_check_dll(&config, reason, n) ? (int)status.state : kDllRefused;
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

bool NpuHost::enabled() const { return on_ && vkd.CmdCopyImageToBuffer && vkd.CmdCopyBufferToImage; }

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

bool NpuHost::attach(LsfgChain* chain, VkExtent2D extent) {
    detach();
    if (!device_ || !chain || !enabled()) return false;
    VkDeviceSize in = 0, out = 0;
    for (int l = 0; l < LSFG_NPU_LEVELS; l++) {
        const VkExtent2D e = chain->FlowLevel((size_t)l).Extent();
        x_.w[l] = e.width;
        x_.h[l] = e.height;
        mipOff_[l] = in;
        in += align64((VkDeviceSize)e.width * e.height);
    }
    const VkExtent2D m = chain->Motion(0).Extent();
    x_.ow = m.width;
    x_.oh = m.height;
    const VkDeviceSize image = align64((VkDeviceSize)m.width * m.height * 8);
    for (int g = 0; g < LSFG_NPU_GENS; g++)
        for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
            motOff_[g][i] = out;
            out += image;
        }
    // The engine's motion images are ((w + 1) / 2 + 1) / 2 a side; a chain whose images differ cannot be fed.
    const bool shape = m.width == ((x_.w[0] + 1) / 2 + 1) / 2 && m.height == ((x_.h[0] + 1) / 2 + 1) / 2;
    if (!shape || !makeMem(in_, in, VK_BUFFER_USAGE_TRANSFER_DST_BIT)
        || !makeMem(out_, out, VK_BUFFER_USAGE_TRANSFER_SRC_BIT)) {
        NLOG("LSFG Native: no exchange buffers with the compute DSP for a %ux%u flow (%s)", x_.w[0], x_.h[0],
             shape ? "no memory" : "the motion images have another size");
        freeMem(in_);
        freeMem(out_);
        return false;
    }
    for (int l = 0; l < LSFG_NPU_LEVELS; l++) x_.mip[l] = in_.map + mipOff_[l];
    for (int g = 0; g < LSFG_NPU_GENS; g++)
        for (int i = 0; i < LSFG_NPU_IMAGES; i++)
            x_.mot[g][i] = reinterpret_cast<uint16_t*>(out_.map + motOff_[g][i]);
    chain_ = chain;
    extent_ = extent;
    return true;
}

// Asks for the engine of this chain's flow size. Only with no frame inside it.
bool NpuHost::engineReady() {
    if (!engage()) return false;
    uint32_t ow = 0, oh = 0;
    const bool ready = lsfg_npu_pipe_service(g_pipe, &x_, 1, &ow, &oh) && lsfg_npu_pipe_motion_ok(g_pipe)
        && lsfg_npu_pipe_start(g_pipe);
    setOpen(ready);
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
    if (!g_engaged.load()) return;
    quiesce();
    lsfg_npu_pipe_close(g_pipe);
    g_open.store(false);
    g_closedSince.store(0);
    g_engaged.store(false);
}

bool NpuHost::detach() {
    release();
    // Frames that were not waited for may still use the chain's images and these buffers.
    vkp_queue_settle();
    const bool done = !vkp_completion_unknown();
    if (!done) {
        // Left to the device's own teardown.
        in_ = out_ = Mem{};
        for (Flight& f : flight_) f.in = f.out = Mem{};
    }
    freeMem(in_);
    freeMem(out_);
    if (done && queueMade_ && chain_) chain_->DropQueue();
    if (queueMade_)
        for (Flight& f : flight_) {
            freeMem(f.in);
            freeMem(f.out);
        }
    queueMade_ = queueRefused_ = false;
    chain_ = nullptr;
    refused_ = nullptr;
    return done;
}

void NpuHost::readMips(VkCommandBuffer cmd, int flight) {
    VkImageMemoryBarrier b[LSFG_NPU_LEVELS];
    const auto level = [&](int l) {
        return (flight < 0 ? chain_->FlowLevel((size_t)l) : chain_->QueuedLevel((size_t)flight, (size_t)l)).Handle();
    };
    const VkBuffer to = flight < 0 ? in_.buffer : flight_[flight].in.buffer;
    for (int l = 0; l < LSFG_NPU_LEVELS; l++)
        b[l] = bar(level(l), VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_GENERAL,
                   VK_IMAGE_LAYOUT_GENERAL);
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr,
                           0, nullptr, LSFG_NPU_LEVELS, b);
    for (int l = 0; l < LSFG_NPU_LEVELS; l++) {
        const VkBufferImageCopy r = whole(mipOff_[l], VkExtent2D{x_.w[l], x_.h[l]});
        vkd.CmdCopyImageToBuffer(cmd, level(l), VK_IMAGE_LAYOUT_GENERAL, to, 1, &r);
    }
    for (int l = 0; l < LSFG_NPU_LEVELS; l++) {
        b[l].srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
        b[l].dstAccessMask = kShader;
    }
    VkMemoryBarrier host{};
    host.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    host.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    host.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &host, 0, nullptr,
                           LSFG_NPU_LEVELS, b);
}

void NpuHost::writeMotion(VkCommandBuffer cmd, uint32_t generation, VkBuffer from) {
    VkImageMemoryBarrier b[LSFG_NPU_IMAGES];
    for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
        LsfgImage& im = chain_->Motion((size_t)i);
        b[i] = bar(im.Handle(), im.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader, VK_ACCESS_TRANSFER_WRITE_BIT,
                   im.Layout(), VK_IMAGE_LAYOUT_GENERAL);
        im.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    }
    vkd.CmdPipelineBarrier(cmd, kAll, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, LSFG_NPU_IMAGES, b);
    for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
        const VkBufferImageCopy r = whole(motOff_[generation][i], VkExtent2D{x_.ow, x_.oh});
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

bool NpuHost::queues() const { return chain_ && in_.map && !queueRefused_ && vkp_queue_supported(); }

bool NpuHost::makeQueue() {
    if (queueMade_ || queueRefused_) return queueMade_;
    g_device = device_->Handle();
    bool ok = vkd.WaitForFences && chain_->MakeQueue(*device_, *shaders_, format_);
    for (Flight& f : flight_) {
        ok = ok && makeMem(f.in, in_.size, VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            && makeMem(f.out, out_.size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        if (!ok) break;
        f.x = x_;
        for (int l = 0; l < LSFG_NPU_LEVELS; l++) f.x.mip[l] = f.in.map + mipOff_[l];
        for (int g = 0; g < LSFG_NPU_GENS; g++)
            for (int i = 0; i < LSFG_NPU_IMAGES; i++)
                f.x.mot[g][i] = reinterpret_cast<uint16_t*>(f.out.map + motOff_[g][i]);
    }
    if (!ok) {
        chain_->DropQueue();
        for (Flight& f : flight_) {
            freeMem(f.in);
            freeMem(f.out);
        }
    }
    queueMade_ = ok;
    queueRefused_ = !ok;
    NLOG(ok ? "LSFG Native: frames are queued on the GPU for the compute DSP"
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
    if (!queues() || !vkp_pass_can_queue() || queueFull()) return false;
    planned = std::min({planned, capacity, genCap(), (uint32_t)LSFG_NPU_GENS});
    const bool asked = planned >= 1 && warm;
    quiet_ = asked ? 0 : quiet_ + 1;
    if (!asked && !going && !(follows && quiet_ < kQuietFrames)) return false;
    if (!going) {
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
    copyFrame(cmd, source, VK_IMAGE_LAYOUT_GENERAL,
              VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | kShader, picture.Handle(),
              picture.Layout(), picture.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader | VK_ACCESS_TRANSFER_READ_BIT);
    picture.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    if (service) {
        chain_->DispatchQueued(cmd, k);
        readMips(cmd, (int)k);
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
    LsfgImage& now = chain_->Input(f.count);
    copyFrame(cmd, picture.Handle(), picture.Layout(), kShader | VK_ACCESS_TRANSFER_WRITE_BIT, now.Handle(), now.Layout(),
              now.Layout() == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : kShader);
    picture.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    now.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
    uint32_t gn = ok && f.asked && a.sets > 0 ? (uint32_t)a.sets : 0;
    if (gn > capacity) gn = 0;
    for (uint32_t g = 0; g < gn; g++) {
        writeMotion(cmd, g, f.out.buffer);
        chain_->SetTarget(*device_, gn, g, g, views[g]);
        chain_->DispatchGenerate(cmd, f.count, gn, g, g, images[g], extent_);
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
    lsfg_npu_pipe* p = g_pipe;
    if (!p) return 0;
    queueDrop("a frame could not be queued");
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
    const bool buffers = chain_ && in_.map && out_.map;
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
        uint32_t gn = ok && keep && insideAsked_ && a.sets > 0 ? (uint32_t)a.sets : 0;
        if (gn > capacity) gn = 0;
        for (uint32_t g = 0; g < gn; g++) {
            writeMotion(cmd, g, out_.buffer);
            chain_->SetTarget(*device_, gn, g, g, views[g]);
            chain_->DispatchGenerate(cmd, count - 1, gn, g, g, images[g], extent_);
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
    lsfg_npu_pipe_mot_release(p, 0);
    lsfg_npu_pipe_post(p, 0, pendingCount_ + skip_, &x_, 0, kDeadlineMs, 0, pendingNg_);
    postMs_ = nowMs();
    inside_ = true;
    insideAsked_ = pendingAsked_;
}

}  // namespace lsfg
