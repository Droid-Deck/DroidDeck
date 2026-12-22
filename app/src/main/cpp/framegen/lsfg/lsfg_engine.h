#pragma once

#include <cstdint>
#include <memory>
#include <string>

#include <vulkan/vulkan.h>

#include "lsfg_common.hpp"
#include "lsfg_dll.h"
#include "lsfg_governor.h"
#include "lsfg_npu_host.hpp"
#include "lsfg_pacer.hpp"

namespace lsfg {

class LsfgShaders;
class LsfgChain;
class Lsfg4Chain;

constexpr uint32_t kMaxGenerations = 3;
constexpr uint32_t kModelLsfg31 = 3;
constexpr uint32_t kModelLsfg4  = 4;

class Engine {
public:
    Engine();
    ~Engine();

    Engine(const Engine&) = delete;
    Engine& operator=(const Engine&) = delete;

    bool init(VkDevice device, VkPhysicalDevice physicalDevice, const std::string& cachePath,
              uint32_t spirvTarget = kSpirv16);

    bool valid() const { return shaders_ != nullptr && !unavailable_; }
    bool unavailable() const { return unavailable_; }

    void configure(uint32_t multiplier, uint32_t targetRate, float flowScale, float refreshRate,
                   uint32_t model = kModelLsfg31);
    void setRefreshRate(float refreshRate);
    void setGuestExtent(uint32_t width, uint32_t height);

    bool needsRebuild(uint32_t width, uint32_t height, VkFormat format) const;
    bool prepare(uint32_t width, uint32_t height, VkFormat format);

    uint32_t plan(uint32_t capacity, uint64_t sourceFrames);

    void process(VkCommandBuffer cmd, VkImage source, uint32_t width, uint32_t height,
                 uint32_t generations);
    // The commands process() recorded last never reached the GPU.
    void historyLost();

    bool generateInto(VkCommandBuffer cmd, uint32_t generation, uint32_t targetIndex,
                      VkImage targetImage, VkImageView targetView,
                      uint32_t width, uint32_t height);

    uint32_t acceptedGenerations() const { return governor_.accepted(); }
    int      thermalStatus() const { return governor_.thermalStatus(); }
    float    sourceRate() const;
    float    loopRate() const { return presentedRate_; }
    void     setPresentedRate(float fps) { presentedRate_ = fps; }

    void forgetTargets();
    void reset();

    // Motion estimation on the Hexagon compute DSP (lsfg_npu_host.hpp). npuActive is the option as prepare() last
    // read it; npuFrame then takes the place of process() and generateInto() for one compositor frame.
    void configureNpu(bool on, const char* dspDir, const char* paramsDir) {
        npu_.configure(on, dspDir, paramsDir);
    }
    bool npuActive() const { return npuOn_; }
    uint32_t npuFrame(VkCommandBuffer cmd, VkImage source, uint32_t planned, const VkImage* images,
                      const VkImageView* views, uint32_t capacity, uint32_t serial);
    bool npuT2Submit(const lsfg_npu_t2_buf* in, VkFence gpuFence, uint32_t w, uint32_t h,
                     uint32_t planned, uint32_t serial);
    void frameDone() { if (npuOn_) npu_.frameDone(); }
    void idle() { npu_.release(); }
    NpuHost& npu() { return npu_; }

private:
    float effectiveFlowScale(uint32_t width) const;

    // LSFG 4 runs when asked for and the imported DLL has it; LSFG 3.1 otherwise.
    bool wantLsfg4() const;
    bool built() const;

    bool historyFresh() const { return haveCopied_ && lastCopiedCount_ + 1 == frameCount_; }

    /* The display layer can leave out all of a frame's images; the next frame still needs this one. */
    bool followEveryFrame() const { return warm_ && (generating_ || pacer_.Config().target_rate != 0); }

    Device      device_{};
    std::string cachePath_;
    std::unique_ptr<LsfgShaders> shaders_;
    std::unique_ptr<LsfgChain>   chain_;
    std::unique_ptr<Lsfg4Chain>  chain4_;
    uint32_t       model_ = kModelLsfg31;
    bool           built4_{};
    bool           lsfg4Failed_{};
    bool           warnedNoLsfg4_{};
    LsfgPacer      pacer_;
    ProbeGovernor  governor_;
    bool           governorEnabled_ = false;
    LsfgPlan    plan_{};

    VkExtent2D builtExtent_{};
    VkExtent2D peakGuestExtent_{};
    VkFormat   builtFormat_{VK_FORMAT_UNDEFINED};
    float      builtFlowScale_{};
    float      flowScale_{1.0f};

    float    presentedRate_{};

    uint64_t frameCount_{};
    uint64_t lastCopiedCount_{};
    bool     haveCopied_{};
    bool     primeHistory_{};
    uint64_t primeLogCount_{};
    uint64_t lastCount_{};
    size_t   lastGenerations_{};
    uint64_t planCalls_{};
    uint32_t warmStreak_{};
    bool     warm_{};
    bool     generating_{};
    bool     unavailable_{};

    NpuHost    npu_;
    bool       npuOn_{};
    VkExtent2D fitNow_{};
    VkExtent2D builtFit_{};
    bool       builtNpu_{};
};

}
