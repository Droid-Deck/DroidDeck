
namespace ddfg {
FrameGen::FrameGen() : scratch_(std::make_unique<ScratchState>()) {}
FrameGen::~FrameGen() { (void)destroy(); }
}

static bool makeUbo(const ddfg::DeviceDispatch* dd, VkDevice dev,
                    const VkPhysicalDeviceMemoryProperties& mp,
                    VkDeviceSize size, VkBuffer& buf, VkDeviceMemory& mem, void*& ptr) {
    buf = VK_NULL_HANDLE;
    mem = VK_NULL_HANDLE;
    ptr = nullptr;
    VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bi.size = size; bi.usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT; bi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (dd->CreateBuffer(dev, &bi, nullptr, &buf) != VK_SUCCESS) {
        buf = VK_NULL_HANDLE;
        return false;
    }
    VkMemoryRequirements mr{};
    dd->GetBufferMemoryRequirements(dev, buf, &mr);
    uint32_t idx = mp.memoryTypeCount;
    const VkMemoryPropertyFlags want = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
        if ((mr.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) {
            idx = i;
            break;
        }
    }
    if (idx == mp.memoryTypeCount) {
        dd->DestroyBuffer(dev, buf, nullptr);
        buf = VK_NULL_HANDLE;
        return false;
    }
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = mr.size; ai.memoryTypeIndex = idx;
    if (dd->AllocateMemory(dev, &ai, nullptr, &mem) != VK_SUCCESS) {
        dd->DestroyBuffer(dev, buf, nullptr);
        buf = VK_NULL_HANDLE;
        mem = VK_NULL_HANDLE;
        return false;
    }
    if (dd->BindBufferMemory(dev, buf, mem, 0) != VK_SUCCESS) {
        dd->FreeMemory(dev, mem, nullptr);
        dd->DestroyBuffer(dev, buf, nullptr);
        buf = VK_NULL_HANDLE;
        mem = VK_NULL_HANDLE;
        return false;
    }
    if (dd->MapMemory(dev, mem, 0, size, 0, &ptr) != VK_SUCCESS) {
        dd->FreeMemory(dev, mem, nullptr);
        dd->DestroyBuffer(dev, buf, nullptr);
        buf = VK_NULL_HANDLE;
        mem = VK_NULL_HANDLE;
        ptr = nullptr;
        return false;
    }
    return true;
}

static VkDescriptorSet allocSet(const ddfg::DeviceDispatch* dd, VkDevice dev,
                                VkDescriptorPool pool, VkDescriptorSetLayout layout) {
    VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    ai.descriptorPool = pool; ai.descriptorSetCount = 1; ai.pSetLayouts = &layout;
    VkDescriptorSet s = VK_NULL_HANDLE;
    if (dd->AllocateDescriptorSets(dev, &ai, &s) != VK_SUCCESS) return VK_NULL_HANDLE;
    return s;
}

static void wImg(const ddfg::DeviceDispatch* dd, VkDevice dev, VkDescriptorSet set, uint32_t binding,
                 VkDescriptorType type, VkImageView view, VkSampler samp, VkImageLayout layout) {
    VkDescriptorImageInfo ii{}; ii.imageView = view; ii.sampler = samp; ii.imageLayout = layout;
    VkWriteDescriptorSet w{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
    w.dstSet = set; w.dstBinding = binding; w.descriptorCount = 1; w.descriptorType = type; w.pImageInfo = &ii;
    dd->UpdateDescriptorSets(dev, 1, &w, 0, nullptr);
}
static void wImgBatch(const ddfg::DeviceDispatch* dd, VkDevice dev,
                        const VkDescriptorSet* sets, const uint32_t* bindings,
                        const VkDescriptorType* types, const VkImageView* views,
                        const VkSampler* samplers, const VkImageLayout* layouts,
                        uint32_t count) {
    VkDescriptorImageInfo infos[3]{};
    VkWriteDescriptorSet writes[3]{};
    for (uint32_t i = 0; i < count; ++i) {
        infos[i].imageView = views[i];
        infos[i].sampler = samplers[i];
        infos[i].imageLayout = layouts[i];
        writes[i] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        writes[i].dstSet = sets[i];
        writes[i].dstBinding = bindings[i];
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = types[i];
        writes[i].pImageInfo = &infos[i];
    }
    dd->UpdateDescriptorSets(dev, count, writes, 0, nullptr);
}
static void wUbo(const ddfg::DeviceDispatch* dd, VkDevice dev, VkDescriptorSet set, uint32_t binding,
                 VkBuffer buf, VkDeviceSize range) {
    VkDescriptorBufferInfo bi{}; bi.buffer = buf; bi.range = range;
    VkWriteDescriptorSet w{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
    w.dstSet = set; w.dstBinding = binding; w.descriptorCount = 1;
    w.descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER; w.pBufferInfo = &bi;
    dd->UpdateDescriptorSets(dev, 1, &w, 0, nullptr);
}
static void wSsbo(const ddfg::DeviceDispatch* dd, VkDevice dev, VkDescriptorSet set, uint32_t binding,
                  VkBuffer buf, VkDeviceSize range) {
    VkDescriptorBufferInfo bi{}; bi.buffer = buf; bi.range = range;
    VkWriteDescriptorSet w{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
    w.dstSet = set; w.dstBinding = binding; w.descriptorCount = 1;
    w.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; w.pBufferInfo = &bi;
    dd->UpdateDescriptorSets(dev, 1, &w, 0, nullptr);
}

static bool cholSolve6(double A[6][6], const double b[6], double x[6]) {
    double L[6][6] = {{0}};
    for (int i = 0; i < 6; ++i) {
        for (int j = 0; j <= i; ++j) {
            double s = A[i][j];
            for (int k = 0; k < j; ++k) s -= L[i][k] * L[j][k];
            if (i == j) {
                if (s <= 1e-20) return false;
                L[i][j] = std::sqrt(s);
            } else {
                L[i][j] = s / L[j][j];
            }
        }
    }
    double y[6];
    for (int i = 0; i < 6; ++i) { double s = b[i]; for (int k = 0; k < i; ++k) s -= L[i][k]*y[k]; y[i] = s / L[i][i]; }
    for (int i = 5; i >= 0; --i) { double s = y[i]; for (int k = i+1; k < 6; ++k) s -= L[k][i]*x[k]; x[i] = s / L[i][i]; }
    return true;
}
static void affFromParams(const double p[6], double M[3][3]) {
    M[0][0]=1.0+p[0]; M[0][1]=p[2];     M[0][2]=p[4];
    M[1][0]=p[1];     M[1][1]=1.0+p[3]; M[1][2]=p[5];
    M[2][0]=0.0;      M[2][1]=0.0;      M[2][2]=1.0;
}
static void paramsFromAff(const double M[3][3], double p[6]) {
    p[0]=M[0][0]-1.0; p[2]=M[0][1]; p[4]=M[0][2];
    p[1]=M[1][0];     p[3]=M[1][1]-1.0; p[5]=M[1][2];
}
static bool invAff(const double M[3][3], double out[3][3]) {
    double a=M[0][0], b=M[0][1], tx=M[0][2], c=M[1][0], d=M[1][1], ty=M[1][2];
    double det = a*d - b*c;
    if (std::fabs(det) < 1e-12) return false;
    double id = 1.0/det;
    out[0][0]= d*id;  out[0][1]= -b*id; out[0][2]= (b*ty - d*tx)*id;
    out[1][0]= -c*id; out[1][1]= a*id;  out[1][2]= (c*tx - a*ty)*id;
    out[2][0]=0.0; out[2][1]=0.0; out[2][2]=1.0;
    return true;
}
static void mulAff(const double A[3][3], const double B[3][3], double out[3][3]) {
    for (int i = 0; i < 2; ++i)
        for (int j = 0; j < 3; ++j)
            out[i][j] = A[i][0]*B[0][j] + A[i][1]*B[1][j] + A[i][2]*B[2][j];
    out[2][0]=0.0; out[2][1]=0.0; out[2][2]=1.0;
}

namespace ddfg {

static bool ensureScratch(ScratchState& S, FrameGen* fg, const DeviceDispatch* dd, VkDevice dev,
                          const VkPhysicalDeviceMemoryProperties& mp, VkDescriptorPool pool,
                          VkSampler samp, VkExtent2D ext,
                          std::vector<FrameGen::Img>& pyrA, std::vector<FrameGen::Img>& pyrB,
                          std::vector<FrameGen::Img>& pyrAs,
                          std::vector<FrameGen::Img>& flowLvl, FrameGen::Img& expA, FrameGen::Img& expB,
                          const FrameGen::Pipe& pLuma, const FrameGen::Pipe& pDown,
                          const FrameGen::Pipe& pFlow, const FrameGen::Pipe& pExpand,
                          const FrameGen::Pipe& pSynth, const FrameGen::Pipe& pGmReduce,
                          const FrameGen::Pipe& pGmPrewarp, const FrameGen::Pipe& pFlowReg,
                          FrameGen::Img& flowRegA, FrameGen::Img& flowRegB, VkBuffer* gmSsbo,
                          int kLevels, const Config& cfg, uint64_t imageGeneration);

bool FrameGen::waitIdle(const char* operation) {
    if (completionUnknown_ || deviceLost_ || !device_) return false;
    if (!dd_ || !dd_->DeviceWaitIdle) {
        completionUnknown_ = true;
        ready_ = false;
        DDFG_LOGE("framegen: %s cannot confirm GPU completion; this instance is stopped and its resources are retained",
                  operation);
        return false;
    }
    const VkResult result = dd_->DeviceWaitIdle(device_);
    if (result == VK_SUCCESS) return true;
    ready_ = false;
    if (result == VK_ERROR_DEVICE_LOST) {
        deviceLost_ = true;
        DDFG_LOGE("framegen: %s reported device loss; cleanup will skip further waits", operation);
    } else {
        completionUnknown_ = true;
        DDFG_LOGE("framegen: %s vkDeviceWaitIdle failed (%d); this instance is stopped and its GPU resources retained",
                  operation, (int)result);
    }
    return false;
}

bool FrameGen::destroyScratchResources(bool resetPool) {
    if (!scratch_) return true;
    if (resetPool && descPool_ && !deviceLost_) {
        if (!dd_ || !dd_->ResetDescriptorPool) {
            ready_ = false;
            DDFG_LOGE("framegen: descriptor-pool reset is unavailable; retaining scratch resources");
            return false;
        }
        const VkResult result = dd_->ResetDescriptorPool(device_, descPool_, 0);
        if (result != VK_SUCCESS) {
            ready_ = false;
            if (result == VK_ERROR_DEVICE_LOST) deviceLost_ = true;
            DDFG_LOGE("framegen: descriptor-pool reset failed (%d); retaining scratch resources",
                      (int)result);
            return false;
        }
    }
    releaseScratch();
    return true;
}

void FrameGen::releaseScratch() {
    if (!scratch_) return;
    auto& S = *scratch_;
    auto freeUbo = [&](VkBuffer& b, VkDeviceMemory& m, void*& p) {
        if (p && m) dd_->UnmapMemory(device_, m);
        if (b) dd_->DestroyBuffer(device_, b, nullptr);
        if (m) dd_->FreeMemory(device_, m, nullptr);
        b = VK_NULL_HANDLE;
        m = VK_NULL_HANDLE;
        p = nullptr;
    };
    for (int s = 0; s < FrameGen::kSynthSlots; ++s) freeUbo(S.synthUbo[s], S.synthUboMem[s], S.synthUboPtr[s]);
    freeUbo(S.expandUbo, S.expandUboMem, S.expandUboPtr);
    freeUbo(S.flowRegUbo, S.flowRegUboMem, S.flowRegUboPtr);
    for (size_t i = 0; i < S.flowUbo.size(); ++i) freeUbo(S.flowUbo[i], S.flowUboMem[i], S.flowUboPtr[i]);
    for (int s = 0; s < FrameGen::kGmSlots; ++s) freeUbo(S.gmUbo[s], S.gmUboMem[s], S.gmUboPtr[s]);
    S = ScratchState{};
}


bool FrameGen::configure(const Config& c) {
    if (completionUnknown_ || deviceLost_) return false;
    Config nextCfg = c;
    nextCfg.sanitize();
    int want = flowFinestForPreset(nextCfg.perfPreset);
    const int maxFinest = kLevels - 2;
    if (want > maxFinest) {
        DDFG_LOGE("perf-preset=%d wants kFlowFinest=%d but only %d pyramid levels exist "
                 "(need >=2 solved) - clamping to %d", nextCfg.perfPreset, want, kLevels, maxFinest);
        want = maxFinest;
    }
    if (want < 1) want = 1;

    const Config prevCfg = cfg_;
    const int prevFinest = flowFinest_;
    const bool live = (want != prevFinest) && ready_;
    DDFG_LOGI("perf-preset=%d -> kFlowFinest=%d (was %d) live-rebuild=%d ready=%d",
             nextCfg.perfPreset, want, prevFinest, live ? 1 : 0, ready_ ? 1 : 0);

    if (!live) {
        cfg_ = nextCfg;
        flowFinest_ = want;
        return true;
    }

    if (!waitIdle("live preset rebuild")) return false;
    if (scratch_ && scratch_->ownerDevice != VK_NULL_HANDLE && !destroyScratchResources()) {
        DDFG_LOGE("perf-preset live rebuild: scratch cleanup failed; keeping the previous configuration");
        return false;
    }

    for (int i = 0; i < 6; ++i) gmRun_[i] = 0.0;
    for (int s = 0; s < kGmSlots; ++s) {
        gmSlotValid_[s] = false;
        for (int i = 0; i < 6; ++i) gmLinAt_[s][i] = 0.0;
    }
    gmHaveEst_ = false;
    gmEngaged_ = false;
    gmStableCount_ = 0;
    gmLastTransPx_ = 0.0f;

    cfg_ = nextCfg;
    flowFinest_ = want;
    ready_ = false;
    if (!onResize(extent_, VK_FORMAT_UNDEFINED, true)) {
        ready_ = false;
        cfg_ = prevCfg;
        flowFinest_ = prevFinest;
        DDFG_LOGE("perf-preset live rebuild: onResize FAILED at %ux%u - previous configuration restored for retry",
                  extent_.width, extent_.height);
        return false;
    }
    DDFG_LOGI("perf-preset live rebuild DONE (kFlowFinest=%d, flow predictor reset)", flowFinest_);
    return true;
}
bool FrameGen::updateGlobalMotion(uint32_t gmSlot, VkExtent2D fullExtent) {
    ++gmFrames_;
    if (!gmBuffersReady_ || cfg_.gmMode == 2  ) {

        gmEngaged_ = false; gmStableCount_ = 0;
        for (int i = 0; i < 6; ++i) gmRun_[i] = 0.0;
        for (int i = 0; i < 6; ++i) gmLinAt_[gmSlot][i] = gmRun_[i];
        gmLastTransPx_ = 0.0f;
        return false;
    }

    bool good = false;
    if (gmSlotValid_[gmSlot]) {
        const float* pt = (const float*)gmSsboPtr_[gmSlot];
        double sums[28]{};
        for (int t = 0; t < kGmThreads; ++t) {
            const float* row = pt + (size_t)t * kGmStride;
            for (int k = 0; k < 28; ++k) sums[k] += (double)row[k];
        }
        double coverage = sums[27];
        double lvlpx = double((fullExtent.width >> kGmLevel) * (fullExtent.height >> kGmLevel));
        double minCov = 0.03 * (lvlpx > 0 ? lvlpx : 1.0);
        if (coverage > minCov && coverage > 64.0) {
            double H[6][6]; int idx = 0;
            for (int r = 0; r < 6; ++r) for (int c = r; c < 6; ++c) { H[r][c] = H[c][r] = sums[idx]; ++idx; }
            double b[6]; for (int i = 0; i < 6; ++i) b[i] = sums[21 + i];
            for (int i = 0; i < 6; ++i) H[i][i] += 1e-3 * H[i][i] + 1e-9;
            double dp[6];
            if (cholSolve6(H, b, dp)) {
                bool bounded = std::fabs(dp[0]) < 0.5 && std::fabs(dp[1]) < 0.5 &&
                               std::fabs(dp[2]) < 0.5 && std::fabs(dp[3]) < 0.5 &&
                               std::fabs(dp[4]) < 0.25 && std::fabs(dp[5]) < 0.25;
                if (bounded) {
                    double Mlin[3][3], Md[3][3], Mdi[3][3], Mnew[3][3];
                    affFromParams(gmLinAt_[gmSlot], Mlin);
                    affFromParams(dp, Md);
                    if (invAff(Md, Mdi)) {
                        mulAff(Mlin, Mdi, Mnew);
                        double pnew[6]; paramsFromAff(Mnew, pnew);
                        bool sane = std::fabs(pnew[0]) < 0.6 && std::fabs(pnew[1]) < 0.6 &&
                                    std::fabs(pnew[2]) < 0.6 && std::fabs(pnew[3]) < 0.6 &&
                                    std::fabs(pnew[4]) < 0.5 && std::fabs(pnew[5]) < 0.5;
                        if (sane) { for (int i = 0; i < 6; ++i) gmRun_[i] = pnew[i]; good = true; gmHaveEst_ = true; }
                    }
                }
            }
        }
    }

    if (good) ++gmStableCount_; else gmStableCount_ = 0;

    switch (cfg_.gmMode) {
        case 1: gmEngaged_ = gmHaveEst_; break;
        case 2: gmEngaged_ = false; break;
        default: gmEngaged_ = (gmStableCount_ >= 3); break;
    }

    for (int i = 0; i < 6; ++i) gmLinAt_[gmSlot][i] = gmRun_[i];
    gmSlotValid_[gmSlot] = true;

    gmLastTransPx_ = (float)std::sqrt(
        (gmRun_[4]*fullExtent.width) * (gmRun_[4]*fullExtent.width) +
        (gmRun_[5]*fullExtent.height) * (gmRun_[5]*fullExtent.height));
    return gmEngaged_;
}

void FrameGen::commitRecorded() {
    if (!pyrPending_) return;
    pyrFrameId_[pyrPendingCurrBank_] = pyrPendingCurrId_;
    pyrFrameId_[1 - pyrPendingCurrBank_] = pyrPendingPrevId_;
    pyrPending_ = false;
}

void FrameGen::discardRecorded() {
    if (!pyrPending_) return;
    invalidatePyramids();
}

void FrameGen::invalidatePyramids() {
    pyrFrameId_[0] = 0;
    pyrFrameId_[1] = 0;
    pyrPending_ = false;
    pyrPendingCurrBank_ = 0;
    pyrPendingCurrId_ = 0;
    pyrPendingPrevId_ = 0;
}

bool FrameGen::record(VkCommandBuffer cmd, VkImageView prevView, VkImageView currView,
                      VkImageView outView, float alpha, uint32_t gmSlot, uint32_t synthSlot,
                      bool reuseFlow, uint64_t prevFrameId, uint64_t currFrameId) {
    if (!valid()) return false;
    auto& S = *scratch_;
    if (gmSlot >= (uint32_t)kGmSlots) gmSlot = 0;
    if (synthSlot >= (uint32_t)kSynthSlots) synthSlot = 0;
    const bool m4 = (cfg_.model == 4);
    const Pipe& flowP   = m4 ? pFlowM4_   : pFlow_;
    const Pipe& expandP = m4 ? pExpandM4_ : pExpand_;

    if (!S.built || S.builtFor.width != extent_.width ||
        S.builtFor.height != extent_.height ||
        S.builtGeneration != imageGeneration_) {
        if (S.built && !waitIdle("scratch rebuild")) return false;
        if (S.ownerDevice != VK_NULL_HANDLE && !destroyScratchResources()) {
            DDFG_LOGE("framegen record: scratch cleanup failed; skipping this frame");
            return false;
        }
        invalidatePyramids();
        if (!ensureScratch(S, this, dd_, device_, memProps_, descPool_, linear_, extent_,
                           pyrA_, pyrB_, pyrAs_, flowLvl_, flowExpA_, flowExpB_,
                           pLuma_, pDown_, flowP, expandP, pSynth_, pGmReduce_, pGmPrewarp_,
                           pFlowReg_, flowRegA_, flowRegB_, gmSsbo_, kLevels, cfg_, imageGeneration_)) {
            DDFG_LOGE("framegen record: scratch allocation or descriptor setup failed");
            if (S.ownerDevice != VK_NULL_HANDLE) (void)destroyScratchResources();
            return false;
        }
    }

    if (S.ownerDevice != device_) return false;
    if (reuseFlow && !S.flowReady) return false;
    int currBank = 0;
    bool reusePrev = false;
    if (!reuseFlow) {
        if (pyrPending_) {
            // Uncommitted prior recording (e.g. aborted command buffer): rebuild both pyramids.
            invalidatePyramids();
        }
        if (prevFrameId != 0 && prevFrameId != currFrameId) {
            if (pyrFrameId_[0] == prevFrameId) {
                currBank = 1;
                reusePrev = true;
            } else if (pyrFrameId_[1] == prevFrameId) {
                currBank = 0;
                reusePrev = true;
            }
        }
        const int prevBank = 1 - currBank;

        bool gmEngaged = updateGlobalMotion(gmSlot, extent_);
        if (S.gmUboPtr[gmSlot]) {
            GMUBO g{};
            g.lin[0]=(float)gmRun_[0]; g.lin[1]=(float)gmRun_[1]; g.lin[2]=(float)gmRun_[2]; g.lin[3]=(float)gmRun_[3];
            g.linT[0]=(float)gmRun_[4]; g.linT[1]=(float)gmRun_[5]; g.linT[2]=gmEngaged?1.0f:0.0f; g.linT[3]=0.0f;
            if (gmEngaged) {
                g.app[0]=(float)gmRun_[0]; g.app[1]=(float)gmRun_[1]; g.app[2]=(float)gmRun_[2]; g.app[3]=(float)gmRun_[3];
                g.appT[0]=(float)gmRun_[4]; g.appT[1]=(float)gmRun_[5];
            }
            std::memcpy(S.gmUboPtr[gmSlot], &g, sizeof(g));
        }
        {
            static int lastEng = -1;
            if (gmEngaged != (lastEng == 1) || (gmFrames_ % 300ull) == 0) {
                DDFG_LOGI("C1 global-motion: engaged=%d mode=%d stable=%d transPx=%.1f (model=%d)",
                         gmEngaged ? 1 : 0, cfg_.gmMode, gmStableCount_, gmLastTransPx_, cfg_.model);
                lastEng = gmEngaged ? 1 : 0;
            }
        }

        if (reusePrev) {
            wImg(dd_, device_, S.sLuma[currBank], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                 currView, linear_, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        } else {
            const VkDescriptorSet lumaSets[] = {S.sLuma[currBank], S.sLuma[prevBank]};
            const uint32_t lumaBindings[] = {32, 32};
            const VkDescriptorType lumaTypes[] = {
                VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER};
            const VkImageView lumaViews[] = {currView, prevView};
            const VkSampler lumaSamplers[] = {linear_, linear_};
            const VkImageLayout lumaLayouts[] = {
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            wImgBatch(dd_, device_, lumaSets, lumaBindings, lumaTypes, lumaViews,
                      lumaSamplers, lumaLayouts, 2);
        }
    }

    SynthUBO su{cfg_.flowScale, alpha, cfg_.beta, cfg_.lambda, cfg_.epsilon, cfg_.photoScale, 0, 0,
                cfg_.hudX0, cfg_.hudY0, cfg_.hudX1, cfg_.hudY1};
    if (S.synthUboPtr[synthSlot]) std::memcpy(S.synthUboPtr[synthSlot], &su, sizeof(su));

    const VkDescriptorSet synthSet = S.sSynth[synthSlot];
    const VkDescriptorSet synthSets[] = {synthSet, synthSet, synthSet};
    const uint32_t synthBindings[] = {32, 33, 48};
    const VkDescriptorType synthTypes[] = {
        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE};
    const VkImageView synthViews[] = {prevView, currView, outView};
    const VkSampler synthSamplers[] = {linear_, linear_, VK_NULL_HANDLE};
    const VkImageLayout synthLayouts[] = {
        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        VK_IMAGE_LAYOUT_GENERAL};
    wImgBatch(dd_, device_, synthSets, synthBindings, synthTypes, synthViews,
              synthSamplers, synthLayouts, 3);

    auto disp = [&](const Pipe& p, VkDescriptorSet set, VkExtent2D e) {
        dd_->CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p.pipeline);
        dd_->CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, p.layout, 0, 1, &set, 0, nullptr);
        dd_->CmdDispatch(cmd, (e.width + 15) / 16, (e.height + 15) / 16, 1);
    };
    auto bar = [&](FrameGen::Img& i){ barrier(cmd, i.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL); };
    auto barPair = [&](FrameGen::Img& a, FrameGen::Img& b) {
        VkImageMemoryBarrier barriers[2]{};
        FrameGen::Img* images[] = {&a, &b};
        for (uint32_t i = 0; i < 2; ++i) {
            barriers[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            barriers[i].srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            barriers[i].dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
            barriers[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
            barriers[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
            barriers[i].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            barriers[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            barriers[i].image = images[i]->image;
            barriers[i].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        }
        dd_->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr,
            0, nullptr, 2, barriers);
    };
    const bool frEngaged = (cfg_.frMode != 2) && (cfg_.frIters > 0);

    if (!reuseFlow) {
        const int prevBank = 1 - currBank;
        auto& currPyr = (currBank == 0) ? pyrA_ : pyrB_;
        auto& prevPyr = (currBank == 0) ? pyrB_ : pyrA_;

        // Batch fresh-image transitions that share the same stage and access masks.
        std::array<VkImageMemoryBarrier, 4 * kLevels + 1> initBarriers{};
        size_t initBarrierCount = 0;
        auto addInitBarrier = [&](VkImage image) {
            VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
            b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
            b.srcAccessMask = 0;
            b.dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            b.image = image;
            b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            initBarriers[initBarrierCount++] = b;
        };
        for (auto& i : currPyr) addInitBarrier(i.image);
        if (!reusePrev) {
            for (auto& i : prevPyr) addInitBarrier(i.image);
        }
        for (int l = flowFinest_; l < kLevels; ++l) addInitBarrier(pyrAs_[l].image);
        addInitBarrier(flowExpA_.image);
        addInitBarrier(flowExpB_.image);
        if (frEngaged) {
            addInitBarrier(flowRegA_.image);
            addInitBarrier(flowRegB_.image);
        }
        // The final flow level is cleared through TRANSFER_DST_OPTIMAL below;
        // the other levels can use the common initialization barrier.
        for (int l = flowFinest_; l < kLevels - 1; ++l) addInitBarrier(flowLvl_[l].image);
        if (initBarrierCount != 0) {
            dd_->CmdPipelineBarrier(cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr,
                0, nullptr, static_cast<uint32_t>(initBarrierCount), initBarriers.data());
        }
        {
            VkClearColorValue zero{};
            VkImageSubresourceRange rng{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
            b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            b.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            b.srcAccessMask = 0;
            b.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
            b.image = flowLvl_[kLevels - 1].image;
            b.subresourceRange = rng;
            b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            dd_->CmdPipelineBarrier(cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 1, &b);
            dd_->CmdClearColorImage(cmd, flowLvl_[kLevels - 1].image,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zero, 1, &rng);
            b.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
            b.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
            b.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
            dd_->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr, 0, nullptr, 1, &b);
        }

        if (!reusePrev) {
            disp(pLuma_, S.sLuma[currBank], levelExtent(extent_, 0));
            disp(pLuma_, S.sLuma[prevBank], levelExtent(extent_, 0));
            barPair(currPyr[0], prevPyr[0]);
            for (int l = 1; l < kLevels; ++l) {
                disp(pDown_, S.sDown[currBank][l - 1], levelExtent(extent_, l));
                disp(pDown_, S.sDown[prevBank][l - 1], levelExtent(extent_, l));
                barPair(currPyr[l], prevPyr[l]);
            }
        } else {
            disp(pLuma_, S.sLuma[currBank], levelExtent(extent_, 0));
            bar(currPyr[0]);
            for (int l = 1; l < kLevels; ++l) {
                disp(pDown_, S.sDown[currBank][l - 1], levelExtent(extent_, l));
                bar(currPyr[l]);
            }
        }
        if (gmBuffersReady_ && cfg_.gmMode != 2 && S.sGmReduce[currBank][gmSlot]) {
            dd_->CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pGmReduce_.pipeline);
            dd_->CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pGmReduce_.layout, 0, 1, &S.sGmReduce[currBank][gmSlot], 0, nullptr);
            dd_->CmdDispatch(cmd, (uint32_t)(kGmThreads / 64), 1, 1);
            VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
            mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT; mb.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
            dd_->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                                    0, 1, &mb, 0, nullptr, 0, nullptr);
        }
        if (gmEngaged_) {
            for (int l = flowFinest_; l < kLevels; ++l) {
                disp(pGmPrewarp_, S.sGmPrewarp[currBank][gmSlot][l], levelExtent(extent_, l));
                bar(pyrAs_[l]);
            }
        }
        for (int l = kLevels - 1; l >= flowFinest_; --l) {
            disp(flowP, gmEngaged_ ? S.sFlow[currBank][l] : S.sFlowRaw[currBank][l], levelExtent(extent_, l));
            bar(flowLvl_[l]);
        }

        if (frEngaged) {
            const int F = flowFinest_;
            const VkExtent2D fe = levelExtent(extent_, F);
            if (S.flowRegUboPtr) {
                FlowRegUBO fu{cfg_.frDt, cfg_.frLambda, cfg_.frEdge, cfg_.frEps};
                std::memcpy(S.flowRegUboPtr, &fu, sizeof(fu));
            }
            FrameGen::Img* last = nullptr;
            for (int it = 0; it < cfg_.frIters; ++it) {
                VkDescriptorSet set; FrameGen::Img* outImg;
                if      (it == 0)      { set = S.sFlowReg0[currBank];  outImg = &flowRegA_; }
                else if (it % 2 == 1)  { set = S.sFlowRegAB[currBank]; outImg = &flowRegB_; }
                else                   { set = S.sFlowRegBA[currBank]; outImg = &flowRegA_; }
                dd_->CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pFlowReg_.pipeline);
                dd_->CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pFlowReg_.layout, 0, 1, &set, 0, nullptr);
                dd_->CmdDispatch(cmd, (fe.width + 15) / 16, (fe.height + 15) / 16, 1);
                if (it + 1 < cfg_.frIters) bar(*outImg);
                last = outImg;
            }
            // Make the final regularization write visible to the expansion pass.
            bar(*last);
            // Expansion reads the final regularization image directly through
            // a descriptor set selected for the final ping-pong target.
            // Avoid the intermediate image copy into flowLvl_[F].
        }
        {
            static int lastFr = -1;
            int fe = frEngaged ? 1 : 0;
            if (fe != lastFr || (gmFrames_ % 300ull) == 0) {
                DDFG_LOGI("C2 flow-reg: engaged=%d mode=%d iters=%d lambda=%.2f dt=%.2f edge=%.1f eps=%.3f (model=%d)",
                         fe, cfg_.frMode, cfg_.frIters, cfg_.frLambda, cfg_.frDt, cfg_.frEdge, cfg_.frEps, cfg_.model);
                lastFr = fe;
            }
        }

        VkDescriptorSet expandSet = S.sExpand[gmSlot];
        if (frEngaged) {
            expandSet = (cfg_.frIters % 2 == 1)
                ? S.sExpandRegA[gmSlot] : S.sExpandRegB[gmSlot];
        }
        disp(expandP, expandSet, levelExtent(extent_, 0));
        barPair(flowExpA_, flowExpB_);
        S.flowReady = true;
        if (currFrameId != 0 || prevFrameId != 0) {
            pyrPending_ = true;
            pyrPendingCurrBank_ = currBank;
            pyrPendingCurrId_ = currFrameId;
            pyrPendingPrevId_ = (prevFrameId != currFrameId) ? prevFrameId : 0;
        }
    }
    disp(pSynth_, synthSet, levelExtent(extent_, 0));
    return true;
}

static bool ensureScratch(ScratchState& S, FrameGen* fg, const DeviceDispatch* dd, VkDevice dev,
                          const VkPhysicalDeviceMemoryProperties& mp, VkDescriptorPool pool,
                          VkSampler samp, VkExtent2D ext,
                          std::vector<FrameGen::Img>& pyrA, std::vector<FrameGen::Img>& pyrB,
                          std::vector<FrameGen::Img>& pyrAs,
                          std::vector<FrameGen::Img>& flowLvl, FrameGen::Img& expA, FrameGen::Img& expB,
                          const FrameGen::Pipe& pLuma, const FrameGen::Pipe& pDown,
                          const FrameGen::Pipe& pFlow, const FrameGen::Pipe& pExpand,
                          const FrameGen::Pipe& pSynth, const FrameGen::Pipe& pGmReduce,
                          const FrameGen::Pipe& pGmPrewarp, const FrameGen::Pipe& pFlowReg,
                          FrameGen::Img& flowRegA, FrameGen::Img& flowRegB, VkBuffer* gmSsbo,
                          int kLevels, const Config& cfg, uint64_t imageGeneration) {
    if (S.ownerDevice != VK_NULL_HANDLE && S.ownerDevice != dev) return false;
    S = ScratchState{};
    S.ownerDevice = dev;
    const auto GEN = VK_IMAGE_LAYOUT_GENERAL;

    for (int s = 0; s < FrameGen::kSynthSlots; ++s)
        makeUbo(dd, dev, mp, sizeof(SynthUBO), S.synthUbo[s], S.synthUboMem[s], S.synthUboPtr[s]);
    makeUbo(dd, dev, mp, sizeof(FlowUBO), S.expandUbo, S.expandUboMem, S.expandUboPtr);
    if (S.expandUboPtr) { FlowUBO u{cfg.flowScale, 0, 0.6f, 1.6f}; std::memcpy(S.expandUboPtr, &u, sizeof(u)); }
    makeUbo(dd, dev, mp, sizeof(FlowRegUBO), S.flowRegUbo, S.flowRegUboMem, S.flowRegUboPtr);
    if (S.flowRegUboPtr) { FlowRegUBO fu{cfg.frDt, cfg.frLambda, cfg.frEdge, cfg.frEps}; std::memcpy(S.flowRegUboPtr, &fu, sizeof(fu)); }
    S.flowUbo.resize(kLevels); S.flowUboMem.resize(kLevels); S.flowUboPtr.resize(kLevels);
    for (int l = fg->flowFinest(); l < kLevels; ++l) {
        makeUbo(dd, dev, mp, sizeof(FlowUBO), S.flowUbo[l], S.flowUboMem[l], S.flowUboPtr[l]);
        if (S.flowUboPtr[l]) { FlowUBO u{cfg.flowScale, (uint32_t)l, 0.6f, 1.6f}; std::memcpy(S.flowUboPtr[l], &u, sizeof(u)); }
    }
    for (int s = 0; s < FrameGen::kGmSlots; ++s) {
        makeUbo(dd, dev, mp, sizeof(GMUBO), S.gmUbo[s], S.gmUboMem[s], S.gmUboPtr[s]);
        if (S.gmUboPtr[s]) { GMUBO g{}; std::memcpy(S.gmUboPtr[s], &g, sizeof(g)); }
    }
    for (int s = 0; s < FrameGen::kSynthSlots; ++s)
        if (!S.synthUboPtr[s]) return false;
    if (!S.expandUboPtr || !S.flowRegUboPtr) return false;
    for (int l = fg->flowFinest(); l < kLevels; ++l)
        if (!S.flowUboPtr[l]) return false;
    for (int s = 0; s < FrameGen::kGmSlots; ++s)
        if (!S.gmUboPtr[s]) return false;

    std::vector<FrameGen::Img>* pyr[2] = {&pyrA, &pyrB};
    for (int bank = 0; bank < 2; ++bank) {
        S.sLuma[bank] = allocSet(dd, dev, pool, pLuma.setLayout);
        if (!S.sLuma[bank]) return false;
        wImg(dd, dev, S.sLuma[bank], 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, (*pyr[bank])[0].view, VK_NULL_HANDLE, GEN);

        S.sDown[bank].resize(kLevels - 1);
        for (int l = 1; l < kLevels; ++l) {
            S.sDown[bank][l - 1] = allocSet(dd, dev, pool, pDown.setLayout);
            if (!S.sDown[bank][l - 1]) return false;
            wImg(dd, dev, S.sDown[bank][l - 1], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, (*pyr[bank])[l - 1].view, samp, GEN);
            wImg(dd, dev, S.sDown[bank][l - 1], 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, (*pyr[bank])[l].view, VK_NULL_HANDLE, GEN);
        }
    }

    for (int currBank = 0; currBank < 2; ++currBank) {
        const auto& currPyr = *pyr[currBank];
        const auto& prevPyr = *pyr[1 - currBank];

        S.sFlow[currBank].resize(kLevels);
        S.sFlowRaw[currBank].resize(kLevels);
        for (int l = fg->flowFinest(); l < kLevels; ++l) {
            int pred = (l + 1 < kLevels) ? l + 1 : l;
            S.sFlow[currBank][l] = allocSet(dd, dev, pool, pFlow.setLayout);
            S.sFlowRaw[currBank][l] = allocSet(dd, dev, pool, pFlow.setLayout);
            if (!S.sFlow[currBank][l] || !S.sFlowRaw[currBank][l]) return false;
            for (VkDescriptorSet set : {S.sFlow[currBank][l], S.sFlowRaw[currBank][l]}) {
                wUbo(dd, dev, set, 0, S.flowUbo[l], sizeof(FlowUBO));
                wImg(dd, dev, set, 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, prevPyr[l].view, samp, GEN);
                wImg(dd, dev, set, 34, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, flowLvl[pred].view, samp, GEN);
                wImg(dd, dev, set, 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, flowLvl[l].view, VK_NULL_HANDLE, GEN);
            }
            wImg(dd, dev, S.sFlow[currBank][l], 33, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, pyrAs[l].view, samp, GEN);
            wImg(dd, dev, S.sFlowRaw[currBank][l], 33, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, currPyr[l].view, samp, GEN);
        }

        if (gmSsbo) {
            for (int s = 0; s < FrameGen::kGmSlots; ++s) {
                if (!gmSsbo[s]) continue;
                S.sGmReduce[currBank][s] = allocSet(dd, dev, pool, pGmReduce.setLayout);
                if (!S.sGmReduce[currBank][s]) return false;
                wUbo (dd, dev, S.sGmReduce[currBank][s], 1,  S.gmUbo[s], sizeof(GMUBO));
                wSsbo(dd, dev, S.sGmReduce[currBank][s], 16, gmSsbo[s], VK_WHOLE_SIZE);
                wImg (dd, dev, S.sGmReduce[currBank][s], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, prevPyr[FrameGen::kGmLevel].view, samp, GEN);
                wImg (dd, dev, S.sGmReduce[currBank][s], 33, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, currPyr[FrameGen::kGmLevel].view, samp, GEN);
            }
        }

        for (int s = 0; s < FrameGen::kGmSlots; ++s) {
            S.sGmPrewarp[currBank][s].assign(kLevels, VK_NULL_HANDLE);
            for (int l = fg->flowFinest(); l < kLevels; ++l) {
                S.sGmPrewarp[currBank][s][l] = allocSet(dd, dev, pool, pGmPrewarp.setLayout);
                if (!S.sGmPrewarp[currBank][s][l]) return false;
                wUbo(dd, dev, S.sGmPrewarp[currBank][s][l], 1,  S.gmUbo[s], sizeof(GMUBO));
                wImg(dd, dev, S.sGmPrewarp[currBank][s][l], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, currPyr[l].view, samp, GEN);
                wImg(dd, dev, S.sGmPrewarp[currBank][s][l], 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, pyrAs[l].view, VK_NULL_HANDLE, GEN);
            }
        }

        {
            const int F = fg->flowFinest();
            S.sFlowReg0[currBank]  = allocSet(dd, dev, pool, pFlowReg.setLayout);
            S.sFlowRegAB[currBank] = allocSet(dd, dev, pool, pFlowReg.setLayout);
            S.sFlowRegBA[currBank] = allocSet(dd, dev, pool, pFlowReg.setLayout);
            if (!S.sFlowReg0[currBank] || !S.sFlowRegAB[currBank] || !S.sFlowRegBA[currBank]) return false;
            VkDescriptorSet all3[3] = {S.sFlowReg0[currBank], S.sFlowRegAB[currBank], S.sFlowRegBA[currBank]};
            for (VkDescriptorSet s : all3) {
                wUbo(dd, dev, s, 0,  S.flowRegUbo, sizeof(FlowRegUBO));
                wImg(dd, dev, s, 33, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, flowLvl[F].view, samp, GEN);
                wImg(dd, dev, s, 34, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, prevPyr[F].view, samp, GEN);
            }
            wImg(dd, dev, S.sFlowReg0[currBank],  32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, flowLvl[F].view, samp, GEN);
            wImg(dd, dev, S.sFlowReg0[currBank],  48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          flowRegA.view,   VK_NULL_HANDLE, GEN);
            wImg(dd, dev, S.sFlowRegAB[currBank], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, flowRegA.view,   samp, GEN);
            wImg(dd, dev, S.sFlowRegAB[currBank], 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          flowRegB.view,   VK_NULL_HANDLE, GEN);
            wImg(dd, dev, S.sFlowRegBA[currBank], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, flowRegB.view,   samp, GEN);
            wImg(dd, dev, S.sFlowRegBA[currBank], 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,          flowRegA.view,   VK_NULL_HANDLE, GEN);
        }
    }

    for (int s = 0; s < FrameGen::kGmSlots; ++s) {
        const VkDescriptorSet expandSets[] = {
            S.sExpand[s] = allocSet(dd, dev, pool, pExpand.setLayout),
            S.sExpandRegA[s] = allocSet(dd, dev, pool, pExpand.setLayout),
            S.sExpandRegB[s] = allocSet(dd, dev, pool, pExpand.setLayout),
        };
        if (!expandSets[0] || !expandSets[1] || !expandSets[2]) return false;
        const VkImageView flowSources[] = {
            flowLvl[fg->flowFinest()].view, flowRegA.view, flowRegB.view
        };
        for (int i = 0; i < 3; ++i) {
            wUbo(dd, dev, expandSets[i], 0, S.expandUbo, sizeof(FlowUBO));
            wUbo(dd, dev, expandSets[i], 1, S.gmUbo[s], sizeof(GMUBO));
            wImg(dd, dev, expandSets[i], 32, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, flowSources[i], samp, GEN);
            wImg(dd, dev, expandSets[i], 48, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, expA.view, VK_NULL_HANDLE, GEN);
            wImg(dd, dev, expandSets[i], 49, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, expB.view, VK_NULL_HANDLE, GEN);
        }
    }
    for (int s = 0; s < FrameGen::kSynthSlots; ++s) {
        S.sSynth[s] = allocSet(dd, dev, pool, pSynth.setLayout);
        if (!S.sSynth[s]) return false;
        wUbo(dd, dev, S.sSynth[s], 0, S.synthUbo[s], sizeof(SynthUBO));
        wImg(dd, dev, S.sSynth[s], 34, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, expA.view, samp, GEN);
        wImg(dd, dev, S.sSynth[s], 35, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, expB.view, samp, GEN);
    }

    S.builtFor = ext; S.builtGeneration = imageGeneration; S.ownerDevice = dev; S.built = true;
    return true;
}

}
