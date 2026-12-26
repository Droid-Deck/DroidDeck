
#include "lsfg_engine.h"

#include "lsfg4_chain.hpp"
#include "lsfg_chain.hpp"
#include "lsfg_shaders.hpp"
#include "lsfg_vkd.h"

#include <algorithm>
#include <cmath>

#include <android/log.h>

#define LSFG_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "LsfgEngine", __VA_ARGS__)
#define LSFG_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "LsfgEngine", __VA_ARGS__)

namespace lsfg {
namespace {

constexpr uint64_t kRequiredFrames    = 2;
constexpr uint32_t kRecurrenceFrames  = 2;
constexpr uint64_t kTelemetryInterval = 120;

constexpr float kFlowScaleMin   = 0.25f;
constexpr float kFlowScaleMax   = 1.0f;
constexpr float kFlowScaleSteps = 20.0f;
// On an Adreno 740 at 348 MHz LSFG 4's analysis takes 15.2 ms per real frame at 60% motion and
// 6.7 ms at 30% with the coarsest level dropped.
constexpr float kLsfg4FlowScaleMax = 0.30f;
// On the NPU its working memory is the limit: 8 MB hold LSFG 4 up to a flow of 1280 across and 1280x720 pixels.
constexpr float kLsfg4NpuFlowWidth  = 1280.0f;
constexpr float kLsfg4NpuFlowPixels = 1280.0f * 720.0f;

VkImageMemoryBarrier makeTransition(VkImage image, VkAccessFlags srcAccess,
                                    VkAccessFlags dstAccess, VkImageLayout oldLayout,
                                    VkImageLayout newLayout) {
    VkImageMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    b.srcAccessMask = srcAccess;
    b.dstAccessMask = dstAccess;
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

void copyPresentedFrame(VkCommandBuffer cmd, VkImage source, LsfgImage& destination,
                        VkExtent2D extent) {
    const VkImageMemoryBarrier before[] = {
        makeTransition(source, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                       VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
        makeTransition(destination.Handle(), VK_ACCESS_SHADER_READ_BIT,
                       VK_ACCESS_TRANSFER_WRITE_BIT, destination.Layout(),
                       VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    };
    vkd.CmdPipelineBarrier(cmd,
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 2, before);

    VkImageCopy region{};
    region.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.srcSubresource.layerCount = 1;
    region.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.dstSubresource.layerCount = 1;
    region.extent = {extent.width, extent.height, 1};
    vkd.CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, destination.Handle(),
                     VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);

    const VkImageMemoryBarrier after[] = {
        makeTransition(source, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                       VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL),
        makeTransition(destination.Handle(), VK_ACCESS_TRANSFER_WRITE_BIT,
                       VK_ACCESS_SHADER_READ_BIT, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                       VK_IMAGE_LAYOUT_GENERAL),
    };
    vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0, 0, nullptr, 0, nullptr, 2, after);

    destination.SetLayout(VK_IMAGE_LAYOUT_GENERAL);
}

}

Engine::Engine() = default;

Engine::~Engine() {
    if (!npu_.detach()) {
        (void)chain_.release();
        (void)shaders_.release();
    }
    chain_.reset();
    chain4_.reset();
    shaders_.reset();
}

bool Engine::wantLsfg4() const {
    return model_ == kModelLsfg4 && !lsfg4Failed_ && shaders_ && shaders_->HasLsfg4();
}

bool Engine::built() const {
    return chain_ || chain4_;
}

bool Engine::init(VkDevice device, VkPhysicalDevice physicalDevice, const std::string& cachePath,
                  uint32_t spirvTarget) {
    if (device == VK_NULL_HANDLE || physicalDevice == VK_NULL_HANDLE || cachePath.empty())
        return false;
    if (!lsfgVkdReady()) {
        LSFG_LOGW("dispatch not initialised; frame generation unavailable");
        return false;
    }

    device_ = Device(device, physicalDevice);
    cachePath_ = cachePath;
    npu_.init(device_);

    shaders_ = std::make_unique<LsfgShaders>(device_, cachePath_, spirvTarget);
    if (!shaders_->IsValid()) {
        LSFG_LOGW("shader cache at %s did not yield all modules", cachePath.c_str());
        shaders_.reset();
        return false;
    }
    LSFG_LOGI("frame generation shaders ready");
    return true;
}

void Engine::configure(uint32_t multiplier, uint32_t targetRate, float flowScale,
                       float refreshRate, uint32_t model) {
    model = model == kModelLsfg4 ? kModelLsfg4 : kModelLsfg31;
    if (model != model_) {
        model_ = model;
        unavailable_ = false;
        lsfg4Failed_ = false;
        if (model_ == kModelLsfg4 && shaders_ && !shaders_->HasLsfg4() && !warnedNoLsfg4_) {
            warnedNoLsfg4_ = true;
            LSFG_LOGW("LSFG 4 needs Lossless Scaling 3.3 or later; running LSFG 3.1");
        }
    }
    LsfgPacerConfig config = pacer_.Config();
    config.multiplier   = multiplier;
    config.target_rate  = targetRate;
    config.refresh_rate = refreshRate;
    pacer_.SetConfig(config);
    const float clamped = std::clamp(flowScale, kFlowScaleMin, kFlowScaleMax);
    if (clamped != flowScale_) {
        flowScale_ = clamped;
        npu_.setFlowPercent((int)std::lround(clamped * 100));
        unavailable_ = false;
    }
    npu_.configureBudget(multiplier, targetRate, refreshRate);
}

void Engine::setRefreshRate(float refreshRate) {
    LsfgPacerConfig config = pacer_.Config();
    if (config.refresh_rate == refreshRate) return;
    config.refresh_rate = refreshRate;
    pacer_.SetConfig(config);
    npu_.configureBudget(config.multiplier, config.target_rate, refreshRate);
}

void Engine::setGuestExtent(uint32_t width, uint32_t height) {
    if (width == 0 || height == 0) return;
    peakGuestExtent_.width  = std::max(peakGuestExtent_.width, width);
    peakGuestExtent_.height = std::max(peakGuestExtent_.height, height);
}

float Engine::effectiveFlowScale(uint32_t width, uint32_t height) const {
    float preset = flowScale_;
    if (wantLsfg4() && !npuOn_) {
        preset = std::min(preset, kLsfg4FlowScaleMax);
    } else if (wantLsfg4() && width && height) {
        preset = std::min({preset, kLsfg4NpuFlowWidth / (float)width,
                           std::sqrt(kLsfg4NpuFlowPixels / ((float)width * (float)height))});
    }
    if (width == 0 || peakGuestExtent_.width == 0) return preset;
    const float ratio = (float)peakGuestExtent_.width / (float)width;
    const float stepped = std::ceil(ratio * kFlowScaleSteps) / kFlowScaleSteps;
    // What the NPU's memory holds comes before the least scale.
    return std::clamp(std::min(stepped, preset), std::min(preset, kFlowScaleMin), kFlowScaleMax);
}

bool Engine::needsRebuild(uint32_t width, uint32_t height, VkFormat format) const {
    if (unavailable_) return false;
    return !built()
        || built4_ != wantLsfg4()
        || builtExtent_.width != width || builtExtent_.height != height
        || builtFormat_ != format
        || builtFlowScale_ != effectiveFlowScale(width, height)
        || builtNpu_ != npuOn_
        || builtFit_.width != fitNow_.width || builtFit_.height != fitNow_.height;
}

bool Engine::prepare(uint32_t width, uint32_t height, VkFormat format) {
    if (unavailable_ || !shaders_) return false;
    if (width == 0 || height == 0 || format == VK_FORMAT_UNDEFINED) return false;
    const bool lsfg4 = wantLsfg4();
    npuOn_ = npu_.enabled();
    fitNow_ = VkExtent2D{};
    if (npuOn_) {
        // The engine may have offered another flow size than the one this chain would ask for.
        const float asked = effectiveFlowScale(width, height);
        fitNow_ = npu_.fit(VkExtent2D{width, height},
                           VkExtent2D{std::max(1u, (uint32_t)((float)width * asked)),
                                      std::max(1u, (uint32_t)((float)height * asked))});
    } else if (!npu_.detach()) {
        (void)chain_.release();
        unavailable_ = true;
        return false;
    }
    if (!needsRebuild(width, height, format)) {
        if (chain4_) return chain4_->Valid();
        if (npuOn_ && chain_ && chain_->Valid()) npu_.ensure(chain_.get(), builtExtent_, *shaders_, builtFormat_);
        return chain_ && chain_->Valid();
    }

    float scale = effectiveFlowScale(width, height);

    if (!npu_.detach()) {
        (void)chain_.release();
        unavailable_ = true;
        return false;
    }
    chain_.reset();
    chain4_.reset();
    built4_ = false;
    const auto makeChain = [&](bool model4) {
        chain_ = std::make_unique<LsfgChain>(device_, *shaders_, VkExtent2D{width, height}, format,
                                             fitNow_.width ? (float)fitNow_.width / (float)width : scale,
                                             fitNow_, npuOn_, model4);
        return chain_->Valid();
    };
    if (lsfg4) {
        if (npuOn_) {
            built4_ = makeChain(true);
        } else {
            chain4_ = std::make_unique<Lsfg4Chain>(device_, *shaders_, VkExtent2D{width, height}, format,
                                                   scale);
            built4_ = chain4_->Valid();
        }
        if (!built4_) {
            LSFG_LOGW("LSFG 4 chain build failed at %ux%u; running LSFG 3.1", width, height);
            chain_.reset();
            chain4_.reset();
            lsfg4Failed_ = true;
            scale = effectiveFlowScale(width, height);
        }
    }
    if (!built4_ && !makeChain(false)) {
        LSFG_LOGW("chain build failed at %ux%u; frame generation unavailable", width, height);
        chain_.reset();
        unavailable_ = true;
        return false;
    }

    builtExtent_    = VkExtent2D{width, height};
    builtFormat_    = format;
    builtFlowScale_ = scale;
    builtFit_       = fitNow_;
    builtNpu_       = npuOn_;
    if (npuOn_) npu_.ensure(chain_.get(), builtExtent_, *shaders_, builtFormat_);
    frameCount_ = 0;
    lastCopiedCount_ = 0;
    haveCopied_ = false;
    primeHistory_ = false;
    planCalls_  = 0;
    warmStreak_ = 0;
    warm_ = false;
    generating_ = false;
    pacer_.Reset();
    governor_.reset();
    const VkExtent2D flow = chain4_ ? chain4_->FlowExtent() : chain_->FlowLevel(0).Extent();
    LSFG_LOGI("%s chain built at %ux%u, flow %ux%u scale %.2f (preset %.2f, guest %ux%u)",
              built4_ ? "LSFG 4" : "LSFG 3.1", width, height, flow.width, flow.height,
              (double)scale, (double)flowScale_,
              peakGuestExtent_.width, peakGuestExtent_.height);
    return true;
}

uint32_t Engine::plan(uint32_t capacity, uint64_t sourceFrames) {
    if (unavailable_ || !built()) return 0;
    if (npuOn_) capacity = std::min<uint32_t>(capacity, npu_.genCap());

    plan_ = pacer_.Plan(std::min<size_t>(capacity, kMaxGenerations), sourceFrames);

    if (governorEnabled_) {
        const LsfgPacerStats s = pacer_.Stats();
        governor_.configure((uint32_t)std::min<size_t>(pacer_.MaxGenerations(), kMaxGenerations));
        plan_.generations = governor_.cap((uint32_t)plan_.generations, s.source_rate,
                                          presentedRate_);
    }

    warm_ = plan_.warm && frameCount_ + 1 >= kRequiredFrames;
    warmStreak_ = warm_ ? warmStreak_ + 1 : 0;
    generating_ = warm_ && warmStreak_ >= kRecurrenceFrames && plan_.generations > 0;

    primeHistory_ = false;
    if (generating_ && !historyFresh()) {
        primeHistory_ = true;
        generating_ = false;
        if ((primeLogCount_++ % 60) == 0)
            LSFG_LOGI("priming the input ring (last copied frame %llu, now at %llu)",
                      (unsigned long long)(haveCopied_ ? lastCopiedCount_ : 0),
                      (unsigned long long)frameCount_);
    }

    if ((planCalls_++ % kTelemetryInterval) == 0) {
        const LsfgPacerStats stats = pacer_.Stats();
        const float wanted = stats.source_rate * (float)(plan_.generations + 1);
        LSFG_LOGI("presented=%.1f fps (measured at the swapchain)", (double)presentedRate_);
        LSFG_LOGI("pace gen=%zu max=%zu cap=%u guest=%.1f loop=%.1f refresh=%.1f target=%.0f "
                  "slots=%.2f drawn=%llu needs=%.1fHz%s%s",
                  plan_.generations, pacer_.MaxGenerations(), capacity,
                  (double)stats.source_rate, (double)stats.loop_rate, (double)stats.refresh_rate,
                  (double)stats.target_rate, (double)stats.slots,
                  (unsigned long long)stats.last_drawn, (double)wanted,
                  (stats.refresh_rate > 0.0f && wanted > stats.refresh_rate + 1.0f)
                      ? " PANEL-BOUND" : "",
                  stats.rates_settled ? (warm_ ? "" : " cold") : " sampling");
    }

    return generating_ ? (uint32_t)plan_.generations : 0;
}

void Engine::process(VkCommandBuffer cmd, VkImage source, uint32_t width, uint32_t height,
                     uint32_t generations) {
    if (!(chain4_ && chain4_->Valid()) && !(chain_ && chain_->Valid())) return;

    const uint64_t count = frameCount_++;
    lastCount_ = count;
    lastGenerations_ = generations;

    const bool needHistory = generations > 0 || primeHistory_ || followEveryFrame()
        || (governorEnabled_ && governor_.wantsHistory());
    if (chain4_) {
        // Each analysis compares against the previous frame's features, so it runs for every
        // frame that is copied.
        if (!needHistory) return;
        copyPresentedFrame(cmd, source, chain4_->Input(count), VkExtent2D{width, height});
        lastCopiedCount_ = count;
        haveCopied_ = true;
        chain4_->DispatchShared(cmd, count);
        return;
    }
    if (needHistory) {
        copyPresentedFrame(cmd, source, chain_->Input(count), VkExtent2D{width, height});
        lastCopiedCount_ = count;
        haveCopied_ = true;
    }

    if (warm_ && (generations > 0 || followEveryFrame())) chain_->DispatchShared(cmd, count);
}

bool Engine::generateInto(VkCommandBuffer cmd, uint32_t generation, uint32_t targetIndex,
                          VkImage targetImage, VkImageView targetView,
                          uint32_t width, uint32_t height) {
    if (targetIndex >= LSFG_MAX_TARGETS) return false;
    if (chain4_) {
        return chain4_->SetTarget(device_, lastGenerations_, generation, targetIndex, targetView)
            && chain4_->DispatchGeneration(cmd, lastCount_, lastGenerations_, generation, targetIndex,
                                           targetImage, VkExtent2D{width, height});
    }
    if (!chain_ || !chain_->Valid()) return false;

    chain_->SetTarget(device_, lastGenerations_, generation, targetIndex, targetView);
    chain_->DispatchGeneration(cmd, lastCount_, lastGenerations_, generation, targetIndex,
                               targetImage, VkExtent2D{width, height});
    return true;
}

uint32_t Engine::npuFrame(VkCommandBuffer cmd, VkImage source, uint32_t planned, const VkImage* images,
                          const VkImageView* views, uint32_t capacity, uint32_t serial) {
    if (!chain_ || !chain_->Valid()) return 0;
    const LsfgPacerStats rates = pacer_.Stats();
    if (npu_.queues() && rates.source_rate >= 1.0f)
        planned = npu_.fitRefresh(planned, rates.refresh_rate / rates.source_rate);
    const uint64_t count = frameCount_++;
    lastCount_ = count;
    lastGenerations_ = planned;
    lastCopiedCount_ = count;
    haveCopied_ = true;
    if (npu_.queueFrame(cmd, source, count, planned, warm_, capacity, serial)) return 0;
    return npu_.frame(cmd, source, count, planned, warm_, pacer_.Config().target_rate != 0, images,
                      views, capacity, serial);
}

bool Engine::npuT2Submit(const lsfg_npu_t2_buf* in, VkFence gpuFence, uint32_t w, uint32_t h,
                         uint32_t planned, uint32_t serial) {
    if (!chain_ || !chain_->Valid() || !npuOn_) return false;
    const LsfgPacerStats rates = pacer_.Stats();
    if (rates.source_rate >= 1.0f)
        planned = npu_.fitRefresh(planned, rates.refresh_rate / rates.source_rate);
    const uint32_t want = warm_ ? planned : 0u;
    if (!npu_.t2Submit(in, gpuFence, VkExtent2D{w, h}, want, serial)) return false;
    const uint64_t count = frameCount_++;
    lastCount_ = count;
    lastGenerations_ = want;
    lastCopiedCount_ = count;
    haveCopied_ = true;
    return true;
}

float Engine::sourceRate() const { return pacer_.Stats().source_rate; }

void Engine::forgetTargets() {
    if (chain_) chain_->ForgetTargets();
    if (chain4_) chain4_->ForgetTargets();
    npu_.forgetTargets();
}

void Engine::reset() {
    pacer_.Reset();
    governor_.reset();
    peakGuestExtent_ = VkExtent2D{};
    lastCopiedCount_ = 0;
    haveCopied_ = false;
    primeHistory_ = false;
    warmStreak_ = 0;
    warm_ = false;
    generating_ = false;
    plan_ = {};
}

}
