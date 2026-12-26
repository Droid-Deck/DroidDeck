#include "ddfg_engine.h"
#include "ddfg_vkd.h"
#include "log.hpp"
#include <algorithm>
#include <cmath>
#include <cstring>

namespace ddfg {
namespace {

float alphaFor(uint32_t k, uint32_t n) {
    if (n <= 1) return 0.5f;
    return (float)(k + 1) / (float)(n + 1);
}

VkImageMemoryBarrier bar(VkImage img, VkImageLayout from, VkImageLayout to,
                         VkAccessFlags src, VkAccessFlags dst) {
    VkImageMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    b.oldLayout = from; b.newLayout = to;
    b.srcAccessMask = src; b.dstAccessMask = dst;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = img;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    return b;
}

}

Engine::Engine() = default;
Engine::~Engine() { (void)destroy(); }

bool Engine::destroy() {
    if (!fg_.destroy()) {
        DDFG_LOGE("native: retaining the input ring because GPU completion is unknown");
        return false;
    }
    if (!destroyRing(true)) {
        DDFG_LOGE("native: could not release the input ring during teardown");
        return false;
    }
    if (timingPool_ && dd_.DestroyQueryPool) dd_.DestroyQueryPool(dev_, timingPool_, nullptr);
    timingPool_ = VK_NULL_HANDLE;
    dev_ = VK_NULL_HANDLE;
    unavailable_ = true;
    return true;
}

void Engine::abandon() {
    fg_.abandon();
    ring_[0] = Slot{};
    ring_[1] = Slot{};
    processPending_ = false;
    recordPendingSubmit_ = false;
    recordAwaitingCompletion_ = false;
    timingPool_ = VK_NULL_HANDLE;
    timingActive_ = false;
    timingPendingSubmit_ = false;
    timingAwaitingCompletion_ = false;
    dev_ = VK_NULL_HANDLE;
    queue_ = VK_NULL_HANDLE;
    phys_ = VK_NULL_HANDLE;
    unavailable_ = true;
}

bool Engine::init(const VkTable& table, VkPhysicalDevice phys, VkDevice dev,
                  uint32_t queueFamily, VkQueue queue) {
    if (!ddfgVkdInit(table, dd_, id_)) {
        DDFG_LOGE("native: dispatch incomplete; frame generation unavailable");
        return false;
    }
    phys_ = phys; dev_ = dev; qf_ = queueFamily; queue_ = queue;
    id_.GetPhysicalDeviceMemoryProperties(phys_, &memProps_);
    if (!fg_.init(&dd_, &id_, phys_, dev_, qf_, queue_)) {
        DDFG_LOGE("native: FrameGen::init failed");
        unavailable_ = true;
        return false;
    }
    VkPhysicalDeviceProperties props{};
    if (id_.GetPhysicalDeviceProperties &&
        id_.GetPhysicalDeviceQueueFamilyProperties &&
        dd_.CreateQueryPool && dd_.DestroyQueryPool && dd_.CmdResetQueryPool &&
        dd_.CmdWriteTimestamp && dd_.GetQueryPoolResults) {
        id_.GetPhysicalDeviceProperties(phys_, &props);
        uint32_t familyCount = 0;
        id_.GetPhysicalDeviceQueueFamilyProperties(phys_, &familyCount, nullptr);
        std::vector<VkQueueFamilyProperties> families(familyCount);
        if (familyCount) id_.GetPhysicalDeviceQueueFamilyProperties(phys_, &familyCount, families.data());
        if (qf_ < familyCount && families[qf_].timestampValidBits > 0 &&
            props.limits.timestampComputeAndGraphics && props.limits.timestampPeriod > 0.0f) {
            VkQueryPoolCreateInfo queryInfo{};
            queryInfo.sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO;
            queryInfo.queryType = VK_QUERY_TYPE_TIMESTAMP;
            queryInfo.queryCount = kTimingSlots * 2;
            if (dd_.CreateQueryPool(dev_, &queryInfo, nullptr, &timingPool_) == VK_SUCCESS) {
                timestampPeriodNs_ = props.limits.timestampPeriod;
                timestampValidBits_ = families[qf_].timestampValidBits;
                DDFG_LOGI("native: GPU timing enabled (timestamp period %.3f ns)", timestampPeriodNs_);
            }
        }
    }
    if (!timingPool_) DDFG_LOGI("native: GPU timing unavailable; using fixed preset");
    DDFG_LOGI("native: chain ready (10 pipelines, embedded shaders)");
    return true;
}

bool Engine::configure(uint32_t multiplier, uint32_t targetFps, float refreshHz, int model, int perfPreset, float flowScale) {
    Config requested = cfg_;
    requested.enabled = true;
    requested.multiplier = (int)std::max<uint32_t>(2, multiplier);
    requested.model = (model == 3) ? 3 : 4;
    requested.perfPreset = std::clamp(perfPreset, 0, 3);
    requested.flowScale = std::clamp(flowScale, 0.25f, 1.0f);

    const int previousRequestedPreset = cfg_.perfPreset;
    const int candidatePreset = requested.perfPreset == 3
        ? (previousRequestedPreset == 3 ? activePreset_ : std::clamp(previousRequestedPreset, 0, 2))
        : requested.perfPreset;
    Config effective = requested;
    effective.perfPreset = candidatePreset;

    const float budgetFps = targetFps ? (float)targetFps : (refreshHz > 1.0f ? refreshHz : 60.0f);
    const float candidateBudgetMs = std::clamp(1000.0f / budgetFps, 4.0f, 50.0f);
    const int previousActivePreset = activePreset_;
    if (!fg_.configure(effective) || (!fg_.valid() && builtW_ != 0 && builtH_ != 0)) {
        if (fg_.terminalFailure()) {
            unavailable_ = true;
            configPending_ = false;
            DDFG_LOGE("configure failed terminally; frame generation unavailable");
            return false;
        }
        pendingRequested_ = requested;
        pendingEffectivePreset_ = candidatePreset;
        pendingFrameBudgetMs_ = candidateBudgetMs;
        configPending_ = true;
        DDFG_LOGE("configure failed; retaining requested configuration for retry (active preset=%d)", previousActivePreset);
        return false;
    }

    cfg_ = requested;
    activePreset_ = candidatePreset;
    if (requested.perfPreset == 3) frameBudgetMs_ = candidateBudgetMs;
    configPending_ = false;
    DDFG_LOGI("configured preset=%d (requested=%d)", activePreset_, requested.perfPreset);
    return true;
}

bool Engine::prepare(uint32_t w, uint32_t h, VkFormat fmt) {
    if (unavailable_ || w == 0 || h == 0 || fmt == VK_FORMAT_UNDEFINED) return false;
    if (configPending_) {
        Config effective = pendingRequested_;
        effective.perfPreset = pendingEffectivePreset_;
        if (!fg_.configure(effective)) {
            if (fg_.terminalFailure()) {
                unavailable_ = true;
                configPending_ = false;
                DDFG_LOGE("configuration retry failed terminally; frame generation unavailable");
            }
            return false;
        }
        cfg_ = pendingRequested_;
        activePreset_ = pendingEffectivePreset_;
        if (cfg_.perfPreset == 3) frameBudgetMs_ = pendingFrameBudgetMs_;
        configPending_ = false;
        DDFG_LOGI("configuration retry succeeded (active preset=%d, requested=%d)",
                  activePreset_, cfg_.perfPreset);
    }
    updateGpuTiming();
    if (configPending_) return false;
    if (builtW_ == w && builtH_ == h && builtFmt_ == fmt && fg_.valid()) return true;

    const bool formatChanged = fmt != builtFmt_;
    if (!fg_.onResize(VkExtent2D{w, h}, fmt, formatChanged)) {
        if (fg_.terminalFailure()) unavailable_ = true;
        DDFG_LOGE("native: onResize %ux%u failed; will retry on the next frame", w, h);
        return false;
    }
    bool deviceLost = false;
    if (!destroyRing(false, &deviceLost)) {
        DDFG_LOGE("native: could not safely release the previous input ring");
        unavailable_ = true;
        return false;
    }
    if (deviceLost) {
        DDFG_LOGE("native: device lost while releasing the input ring");
        unavailable_ = true;
        return false;
    }
    builtW_ = builtH_ = 0;
    builtFmt_ = VK_FORMAT_UNDEFINED;
    buildTerminalFailure_ = false;
    for (Slot& s : ring_) {
        if (!makeSlot(s, w, h, fmt)) {
            destroyRing(true);
            unavailable_ = buildTerminalFailure_;
            return false;
        }
    }
    builtW_ = w; builtH_ = h; builtFmt_ = fmt;
    history_ = 0; curr_ = 0; frames_ = 0;
    processPending_ = false;
    recordPendingSubmit_ = false;
    recordAwaitingCompletion_ = false;
    timingActive_ = false;
    timingPendingSubmit_ = false;
    timingAwaitingCompletion_ = false;
    for (bool& expected : timingExpected_) expected = false;
    DDFG_LOGI("native: built %ux%u fmt=%d model=%d preset=%d flow=%.2f",
             w, h, (int)fmt, cfg_.model, cfg_.perfPreset, (double)cfg_.flowScale);
    return true;
}

static_assert(kMaxGenerations <= (uint32_t)FrameGen::kSynthSlots, "each generation needs its own synth slot");

uint32_t Engine::plan(uint32_t capacity) const {
    if (!valid() || history_ < 2) return 0;
    const uint32_t want = (uint32_t)std::max(cfg_.multiplier - 1, 0);
    return std::min({want, capacity, kMaxGenerations});
}

void Engine::process(VkCommandBuffer cmd, VkImage source, uint32_t w, uint32_t h,
                     uint32_t generations) {
    if (!valid()) return;
    if (processPending_ || recordPendingSubmit_ || recordAwaitingCompletion_) {
        processPending_ = false;
        recordPendingSubmit_ = false;
        recordAwaitingCompletion_ = false;
        fg_.invalidatePyramids();
    }
    timingActive_ = false;
    if (timingPool_ && dd_.CmdResetQueryPool && dd_.CmdWriteTimestamp) {
        activeTimingSlot_ = (uint32_t)(frames_ % kTimingSlots);
        timingExpected_[activeTimingSlot_] = false;
        dd_.CmdResetQueryPool(cmd, timingPool_, activeTimingSlot_ * 2, 2);
        dd_.CmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timingPool_, activeTimingSlot_ * 2);
        timingActive_ = true;
    }
    savedCurr_ = curr_;
    savedHistory_ = history_;
    curr_ = 1 - curr_;
    Slot& dst = ring_[curr_];
    savedSlotValid_ = dst.valid;
    savedSlotFrameId_ = dst.frameId;
    processPending_ = true;
    recordPendingSubmit_ = true;
    recordAwaitingCompletion_ = false;

    VkImageMemoryBarrier pre[2] = {
        bar(source, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT),
        bar(dst.img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            0, VK_ACCESS_TRANSFER_WRITE_BIT),
    };
    dd_.CmdPipelineBarrier(cmd,
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, pre);

    VkImageCopy region{};
    region.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.extent = {w, h, 1};
    dd_.CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                     dst.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

    VkImageMemoryBarrier post[2] = {
        bar(source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
            VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT),
        bar(dst.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
    };
    dd_.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
        0, 0, nullptr, 0, nullptr, 2, post);
    dst.valid = true;
    dst.frameId = ++nextFrameId_;
    if (history_ < 2) history_++;
    if (generations == 0) writeTimingEnd(cmd);
    frames_++;
}

void Engine::setPhases(const float* phases, uint32_t count) {
    phaseCount_ = phases ? std::min<uint32_t>(count, kMaxGenerations) : 0;
    for (uint32_t i = 0; i < phaseCount_; ++i) phases_[i] = phases[i];
}

bool Engine::generateInto(VkCommandBuffer cmd, uint32_t generation, uint32_t count,
                          VkImage targetImage, VkImageView targetView, uint32_t w, uint32_t h) {
    const Slot& curr = ring_[curr_];
    auto fallbackCopy = [&]() {
        if (!curr.valid || curr.img == VK_NULL_HANDLE || targetImage == VK_NULL_HANDLE) return false;
        VkImageMemoryBarrier before[2] = {
            bar(curr.img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_READ_BIT),
            bar(targetImage, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT |
                    VK_ACCESS_TRANSFER_READ_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT),
        };
        dd_.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, before);

        VkImageCopy copy{};
        copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.extent = {w, h, 1};
        dd_.CmdCopyImage(cmd, curr.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         targetImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);

        VkImageMemoryBarrier after[2] = {
            bar(curr.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_READ_BIT),
            bar(targetImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT),
        };
        dd_.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 2, after);
        return true;
    };
    auto finishGeneration = [&]() {
        if (count != 0 && generation + 1 == count) {
            writeTimingEnd(cmd);
            gmSlot_ = (gmSlot_ + 1) % (uint32_t)FrameGen::kGmSlots;
        }
    };

    if (!valid() || history_ < 2) {
        const bool copied = fallbackCopy();
        finishGeneration();
        return copied;
    }
    const Slot& prev = ring_[1 - curr_];
    if (!prev.valid || !curr.valid) {
        const bool copied = fallbackCopy();
        finishGeneration();
        return copied;
    }

    VkImageMemoryBarrier toWrite = bar(targetImage, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
        VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_WRITE_BIT);
    dd_.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr, 0, nullptr, 1, &toWrite);

    const float alpha = phaseCount_ == count && generation < phaseCount_
        ? std::clamp(phases_[generation], 0.01f, 0.99f) : alphaFor(generation, count);
    if (!fg_.record(cmd, prev.view, curr.view, targetView, alpha, gmSlot_,
                    generation, generation > 0, prev.frameId, curr.frameId)) {
        const bool copied = fallbackCopy();
        finishGeneration();
        return copied;
    }
    finishGeneration();
    return true;
}

void Engine::commitRecorded() {
    processPending_ = false;
    recordPendingSubmit_ = false;
    recordAwaitingCompletion_ = false;
    fg_.commitRecorded();
}

void Engine::discardRecorded() {
    if (processPending_) {
        Slot& aborted = ring_[curr_];
        aborted.valid = savedSlotValid_;
        aborted.frameId = savedSlotFrameId_;
        curr_ = savedCurr_;
        history_ = savedHistory_;
        processPending_ = false;
    }
    recordPendingSubmit_ = false;
    recordAwaitingCompletion_ = false;
    fg_.invalidatePyramids();
}

void Engine::writeTimingEnd(VkCommandBuffer cmd) {
    if (!timingActive_ || !timingPool_ || !dd_.CmdWriteTimestamp) return;
    dd_.CmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timingPool_, activeTimingSlot_ * 2 + 1);
    timingPendingSubmit_ = true;
    timingActive_ = false;
}

void Engine::timingSubmitted() {
    if (timingPendingSubmit_) {
        timingPendingSubmit_ = false;
        timingAwaitingCompletion_ = true;
    }
    if (recordPendingSubmit_) {
        recordPendingSubmit_ = false;
        recordAwaitingCompletion_ = true;
        processPending_ = false;
    }
}

void Engine::timingCompleted() {
    if (timingAwaitingCompletion_) {
        timingExpected_[activeTimingSlot_] = true;
        timingAwaitingCompletion_ = false;
    }
    if (recordAwaitingCompletion_) {
        recordAwaitingCompletion_ = false;
        commitRecorded();
    }
}

void Engine::timingAborted() {
    if (timingActive_ || timingPendingSubmit_ || timingAwaitingCompletion_)
        timingExpected_[activeTimingSlot_] = false;
    timingActive_ = false;
    timingPendingSubmit_ = false;
    timingAwaitingCompletion_ = false;
    if (recordPendingSubmit_ || recordAwaitingCompletion_ || processPending_) {
        discardRecorded();
    }
}

void Engine::updateGpuTiming() {
    if (cfg_.perfPreset != 3 || !timingPool_ || frames_ < 2 || !dd_.GetQueryPoolResults) return;
    const uint64_t first = frames_ > kTimingSlots ? frames_ - kTimingSlots : 0;
    const uint64_t last = frames_ - 2;
    for (uint64_t frame = first; frame <= last; ++frame) {
        const uint32_t slot = (uint32_t)(frame % kTimingSlots);
        if (!timingExpected_[slot]) continue;
        uint64_t values[4]{};
        const VkResult result = dd_.GetQueryPoolResults(
            dev_, timingPool_, slot * 2, 2, sizeof(values), values, 2 * sizeof(uint64_t),
            VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
        if (result != VK_SUCCESS || !values[1] || !values[3]) continue;
        timingExpected_[slot] = false;
        const uint64_t mask = timestampValidBits_ >= 64 ? UINT64_MAX : ((uint64_t{1} << timestampValidBits_) - 1);
        const uint64_t ticks = (values[2] - values[0]) & mask;
        const float gpuMs = (float)((double)ticks * timestampPeriodNs_ / 1000000.0);
        if (!(gpuMs > 0.0f) || !std::isfinite(gpuMs)) continue;
        gpuMsAverage_ = gpuTimingHaveAverage_ ? gpuMsAverage_ * 0.85f + gpuMs * 0.15f : gpuMs;
        gpuTimingHaveAverage_ = true;

        if (gpuMs > frameBudgetMs_ * 0.80f || gpuMsAverage_ > frameBudgetMs_ * 0.80f) {
            ++overBudgetSamples_;
            underBudgetSamples_ = 0;
        } else if (gpuMsAverage_ < frameBudgetMs_ * 0.58f) {
            ++underBudgetSamples_;
            overBudgetSamples_ = 0;
        } else {
            overBudgetSamples_ = underBudgetSamples_ = 0;
        }

        int nextPreset = activePreset_;
        if (overBudgetSamples_ >= 12) {
            if (activePreset_ < 2) nextPreset = activePreset_ + 1;
            else overBudgetSamples_ = 0;
        } else if (underBudgetSamples_ >= 90) {
            if (activePreset_ > 0) nextPreset = activePreset_ - 1;
            else underBudgetSamples_ = 0;
        }

        if (nextPreset != activePreset_) {
            Config effective = cfg_;
            effective.perfPreset = nextPreset;
            if (fg_.configure(effective) && fg_.valid()) {
                activePreset_ = nextPreset;
                overBudgetSamples_ = underBudgetSamples_ = 0;
                DDFG_LOGI("auto preset: gpu=%.2fms avg budget=%.2fms -> preset=%d",
                          gpuMsAverage_, frameBudgetMs_, activePreset_);
            } else if (fg_.terminalFailure()) {
                unavailable_ = true;
                configPending_ = false;
                overBudgetSamples_ = underBudgetSamples_ = 0;
                DDFG_LOGE("auto preset: terminal rebuild failure; frame generation unavailable");
            } else {
                pendingRequested_ = cfg_;
                pendingEffectivePreset_ = nextPreset;
                pendingFrameBudgetMs_ = frameBudgetMs_;
                configPending_ = true;
                overBudgetSamples_ = underBudgetSamples_ = 0;
                DDFG_LOGE("auto preset: rebuild to preset=%d failed; retaining preset=%d; retrying configuration",
                          nextPreset, activePreset_);
            }
        }
        return;
    }
}

void Engine::reset() {
    history_ = 0;
    frames_ = 0;
    processPending_ = false;
    recordPendingSubmit_ = false;
    recordAwaitingCompletion_ = false;
    ring_[0].valid = false;
    ring_[0].frameId = 0;
    ring_[1].valid = false;
    ring_[1].frameId = 0;
    fg_.invalidatePyramids();
    timingActive_ = false;
    timingPendingSubmit_ = false;
    timingAwaitingCompletion_ = false;
    for (bool& expected : timingExpected_) expected = false;
}


uint32_t Engine::memType(uint32_t bits, VkMemoryPropertyFlags props) const {
    for (uint32_t i = 0; i < memProps_.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (memProps_.memoryTypes[i].propertyFlags & props) == props) return i;
    return ~uint32_t{0};
}

bool Engine::makeSlot(Slot& s, uint32_t w, uint32_t h, VkFormat fmt) {
    auto terminalResult = [&](VkResult result) {
        if (result == VK_ERROR_DEVICE_LOST) buildTerminalFailure_ = true;
        return result == VK_SUCCESS;
    };
    VkImageCreateInfo ii{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ii.imageType = VK_IMAGE_TYPE_2D; ii.extent = {w, h, 1};
    ii.mipLevels = 1; ii.arrayLayers = 1; ii.format = fmt;
    ii.tiling = VK_IMAGE_TILING_OPTIMAL; ii.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    ii.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ii.samples = VK_SAMPLE_COUNT_1_BIT; ii.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    const VkResult createResult = dd_.CreateImage(dev_, &ii, nullptr, &s.img);
    if (!terminalResult(createResult)) return false;

    VkMemoryRequirements req{};
    dd_.GetImageMemoryRequirements(dev_, s.img, &req);
    const uint32_t type = memType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (type == ~uint32_t{0}) {
        DDFG_LOGE("native: no compatible device-local memory type for input image");
        destroySlot(s);
        return false;
    }

    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size;
    ai.memoryTypeIndex = type;
    const VkResult allocateResult = dd_.AllocateMemory(dev_, &ai, nullptr, &s.mem);
    if (!terminalResult(allocateResult)) {
        destroySlot(s);
        return false;
    }
    const VkResult bindResult = dd_.BindImageMemory(dev_, s.img, s.mem, 0);
    if (!terminalResult(bindResult)) {
        DDFG_LOGE("native: BindImageMemory for input image failed (%d)", (int)bindResult);
        destroySlot(s);
        return false;
    }

    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vi.image = s.img; vi.viewType = VK_IMAGE_VIEW_TYPE_2D; vi.format = fmt;
    vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    const VkResult viewResult = dd_.CreateImageView(dev_, &vi, nullptr, &s.view);
    if (!terminalResult(viewResult)) {
        destroySlot(s);
        return false;
    }
    s.valid = false;
    return true;
}

void Engine::destroySlot(Slot& s) {
    if (s.view) dd_.DestroyImageView(dev_, s.view, nullptr);
    if (s.img)  dd_.DestroyImage(dev_, s.img, nullptr);
    if (s.mem)  dd_.FreeMemory(dev_, s.mem, nullptr);
    s = Slot{};
}

bool Engine::destroyRing(bool deviceIdleConfirmed, bool* deviceLost) {
    if (deviceLost) *deviceLost = false;
    const bool hasResources = ring_[0].img || ring_[0].mem || ring_[0].view ||
                              ring_[1].img || ring_[1].mem || ring_[1].view;
    if (!hasResources) {
        history_ = 0;
        return true;
    }
    if (dev_ == VK_NULL_HANDLE) {
        DDFG_LOGE("native: cannot release the input ring without a valid device");
        return false;
    }
    if (!deviceIdleConfirmed) {
        if (!dd_.DeviceWaitIdle) {
            DDFG_LOGE("native: cannot release the input ring without vkDeviceWaitIdle");
            return false;
        }
        const VkResult result = dd_.DeviceWaitIdle(dev_);
        if (result == VK_ERROR_DEVICE_LOST) {
            if (deviceLost) *deviceLost = true;
            unavailable_ = true;
        } else if (result != VK_SUCCESS) {
            DDFG_LOGE("native: DeviceWaitIdle failed (%d); retaining the input ring", (int)result);
            unavailable_ = true;
            return false;
        }
    }
    destroySlot(ring_[0]);
    destroySlot(ring_[1]);
    history_ = 0;
    return true;
}

}
