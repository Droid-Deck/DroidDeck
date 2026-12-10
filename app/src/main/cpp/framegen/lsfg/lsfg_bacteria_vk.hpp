// SPDX-License-Identifier: MIT
// BacterIA V2.1 Tier 1 Vulkan compute helper (4x4 GPU pack + post-generate HUD-hold blend).
// Attribution: BacterIA architecture & formulation Copyright (c) 2026 hy300leosquizz-ctrl (ZeroFG) [MIT].
#pragma once

#include <array>
#include <cstdint>
#include <cstring>

#include "lsfg_bacteria_spv.hpp"
#include "lsfg_chain.hpp"
#include "lsfg_common.hpp"
#include "lsfg_vkd.h"

namespace lsfg {

class LsfgBacteriaVk {
public:
    static constexpr size_t kFlights = 6;
    static constexpr size_t kTargets = 12;

    LsfgBacteriaVk() = default;
    ~LsfgBacteriaVk() { destroy(); }
    LsfgBacteriaVk(const LsfgBacteriaVk&) = delete;
    LsfgBacteriaVk& operator=(const LsfgBacteriaVk&) = delete;

    static uint64_t packedInputBytes(VkExtent2D ext) {
        const uint64_t q = (uint64_t)(ext.width >> 2) * (uint64_t)(ext.height >> 2);
        return q * 5u;
    }

    static bool formatSupported(VkExtent2D ext, VkFormat fmt, uint64_t maxPackedInputBytes = 0) {
        if (fmt != VK_FORMAT_R8G8B8A8_UNORM ||
            ext.width < 4 || ext.height < 4 ||
            (ext.width & 3u) != 0 || (ext.height & 3u) != 0) {
            return false;
        }
        if (maxPackedInputBytes != 0 && packedInputBytes(ext) > maxPackedInputBytes) {
            return false;
        }
        return true;
    }

    static VkDeviceSize packBufferBytes(VkExtent2D ext) {
        const VkDeviceSize q = (VkDeviceSize)(ext.width >> 2) * (VkDeviceSize)(ext.height >> 2);
        return q * 4u + ((q + 3u) & ~(VkDeviceSize)3u);
    }

    static VkDeviceSize w4BufferBytes(VkExtent2D ext) {
        const VkDeviceSize q = (VkDeviceSize)(ext.width >> 2) * (VkDeviceSize)(ext.height >> 2);
        return (q + 3u) & ~(VkDeviceSize)3u;
    }

    bool init(const Device& device, VkExtent2D ext, VkFormat fmt, uint64_t maxPackedInputBytes = 0) {
        destroy();
        if (!formatSupported(ext, fmt, maxPackedInputBytes)) return false;
        if (!vkd.CreateShaderModule || !vkd.CreateDescriptorSetLayout || !vkd.CreatePipelineLayout ||
            !vkd.CreateComputePipelines || !vkd.CreateDescriptorPool || !vkd.AllocateDescriptorSets ||
            !vkd.UpdateDescriptorSets || !vkd.CreateSampler || !vkd.CreateBuffer ||
            !vkd.GetBufferMemoryRequirements || !vkd.AllocateMemory || !vkd.BindBufferMemory ||
            !vkd.MapMemory || !vkd.UnmapMemory) {
            return false;
        }
        dev_ = device.Handle();
        w_ = ext.width;
        h_ = ext.height;
        qw_ = ext.width >> 2;
        qh_ = ext.height >> 2;

        struct Params { uint32_t w, h, qw, qh; } params{w_, h_, qw_, qh_};
        VkBufferCreateInfo bci{};
        bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bci.size = sizeof(Params);
        bci.usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (vkd.CreateBuffer(dev_, &bci, nullptr, &paramsBuf_) != VK_SUCCESS) { destroy(); return false; }
        VkMemoryRequirements req{};
        vkd.GetBufferMemoryRequirements(dev_, paramsBuf_, &req);
        const uint32_t mt = device.FindMemoryType(req.memoryTypeBits,
                                                  VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (mt == UINT32_MAX) { destroy(); return false; }
        VkMemoryAllocateInfo mai{};
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = mt;
        if (vkd.AllocateMemory(dev_, &mai, nullptr, &paramsMem_) != VK_SUCCESS ||
            vkd.BindBufferMemory(dev_, paramsBuf_, paramsMem_, 0) != VK_SUCCESS) {
            destroy();
            return false;
        }
        void* mapped = nullptr;
        if (vkd.MapMemory(dev_, paramsMem_, 0, sizeof(Params), 0, &mapped) != VK_SUCCESS || !mapped) {
            destroy();
            return false;
        }
        std::memcpy(mapped, &params, sizeof(Params));
        vkd.UnmapMemory(dev_, paramsMem_);

        VkSamplerCreateInfo sci{};
        sci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        sci.magFilter = VK_FILTER_NEAREST;
        sci.minFilter = VK_FILTER_NEAREST;
        sci.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
        sci.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.maxLod = VK_LOD_CLAMP_NONE;
        if (vkd.CreateSampler(dev_, &sci, nullptr, &sampler_) != VK_SUCCESS || !sampler_) {
            destroy();
            return false;
        }

        if (!createModule(kBacPackSpv, sizeof(kBacPackSpv), &packMod_) ||
            !createModule(kBacBlendSpv, sizeof(kBacBlendSpv), &blendMod_)) {
            destroy();
            return false;
        }

        // Pack layout: UBO, sampler, prev(sampled), cur(sampled), out(ssbo)
        {
            const VkDescriptorSetLayoutBinding b[5] = {
                {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {1, VK_DESCRIPTOR_TYPE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {2, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {3, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {4, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            };
            if (!createPipe(packMod_, b, 5, &packDsl_, &packPl_, &packPipe_)) { destroy(); return false; }
        }

        // Blend layout: UBO, sampler, prev(sampled), cur(sampled), w4(ssbo), gen(storage image)
        {
            const VkDescriptorSetLayoutBinding b[6] = {
                {0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {1, VK_DESCRIPTOR_TYPE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {2, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {3, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {4, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
                {5, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            };
            if (!createPipe(blendMod_, b, 6, &blendDsl_, &blendPl_, &blendPipe_)) { destroy(); return false; }
        }

        // Pool sized for queued (12 pack + 72 blend) + non-queued (4 pack + 24 blend) = 112 sets.
        const VkDescriptorPoolSize sizes[5] = {
            {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 128},
            {VK_DESCRIPTOR_TYPE_SAMPLER, 128},
            {VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, 256},
            {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 128},
            {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 128},
        };
        VkDescriptorPoolCreateInfo pci{};
        pci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        pci.maxSets = 128;
        pci.poolSizeCount = 5;
        pci.pPoolSizes = sizes;
        if (vkd.CreateDescriptorPool(dev_, &pci, nullptr, &pool_) != VK_SUCCESS) {
            destroy();
            return false;
        }

        // Allocate all descriptor sets up front so runtime never allocates.
        for (size_t k = 0; k < kFlights; ++k) {
            if (!allocSet(packDsl_, &qPack_[k][0]) || !allocSet(packDsl_, &qPack_[k][1])) {
                destroy();
                return false;
            }
            for (size_t t = 0; t < kTargets; ++t) {
                if (!allocSet(blendDsl_, &qBlend_[k][t].set)) { destroy(); return false; }
            }
        }
        for (size_t s = 0; s < 2; ++s) {
            if (!allocSet(packDsl_, &nqPack_[s][0]) || !allocSet(packDsl_, &nqPack_[s][1])) {
                destroy();
                return false;
            }
            for (size_t t = 0; t < kTargets; ++t) {
                if (!allocSet(blendDsl_, &nqBlend_[s][t].set)) { destroy(); return false; }
            }
        }

        ready_ = true;
        return true;
    }

    void bindNonQueued(LsfgChain& chain, VkBuffer bacInBuf, VkBuffer bacOutBuf) {
        if (!ready_ || !bacInBuf || !bacOutBuf) return;
        const VkDeviceSize inBytes = packBufferBytes({w_, h_});
        const VkDeviceSize outBytes = w4BufferBytes({w_, h_});
        for (size_t s = 0; s < 2; ++s) {
            const VkImageView curV = chain.Input(s).View();
            const VkImageView prevV = chain.Input(s ^ 1u).View();
            writePackSet(nqPack_[s][0], curV, curV, bacInBuf, inBytes);
            writePackSet(nqPack_[s][1], prevV, curV, bacInBuf, inBytes);
            nqPrevView_[s] = prevV;
            nqCurView_[s] = curV;
            nqW4Buf_ = bacOutBuf;
            nqW4Bytes_ = outBytes;
            for (auto& slot : nqBlend_[s]) { slot.view = VK_NULL_HANDLE; slot.tick = 0; }
        }
        nqReady_ = true;
    }

    void bindQueued(LsfgChain& chain, const VkBuffer bacInBufs[kFlights], const VkBuffer bacOutBufs[kFlights]) {
        if (!ready_) return;
        const VkDeviceSize inBytes = packBufferBytes({w_, h_});
        const VkDeviceSize outBytes = w4BufferBytes({w_, h_});
        for (size_t k = 0; k < kFlights; ++k) {
            if (!bacInBufs[k] || !bacOutBufs[k]) { qReady_ = false; return; }
            const VkImageView curV = chain.Queued(k).View();
            const VkImageView prevV = chain.Queued((k + kFlights - 1u) % kFlights).View();
            writePackSet(qPack_[k][0], curV, curV, bacInBufs[k], inBytes);
            writePackSet(qPack_[k][1], prevV, curV, bacInBufs[k], inBytes);
            qPrevView_[k] = prevV;
            qCurView_[k] = curV;
            qW4Buf_[k] = bacOutBufs[k];
            qW4Bytes_ = outBytes;
            for (auto& slot : qBlend_[k]) { slot.view = VK_NULL_HANDLE; slot.tick = 0; }
        }
        qReady_ = true;
    }

    void forgetTargets() {
        for (auto& arr : qBlend_) for (auto& s : arr) { s.view = VK_NULL_HANDLE; s.tick = 0; }
        for (auto& arr : nqBlend_) for (auto& s : arr) { s.view = VK_NULL_HANDLE; s.tick = 0; }
    }

    void abandon() {
        dev_ = VK_NULL_HANDLE;
        pool_ = VK_NULL_HANDLE;
        paramsBuf_ = VK_NULL_HANDLE;
        paramsMem_ = VK_NULL_HANDLE;
        packPipe_ = blendPipe_ = VK_NULL_HANDLE;
        packPl_ = blendPl_ = VK_NULL_HANDLE;
        packDsl_ = blendDsl_ = VK_NULL_HANDLE;
        packMod_ = blendMod_ = VK_NULL_HANDLE;
        sampler_ = VK_NULL_HANDLE;
        ready_ = qReady_ = nqReady_ = false;
        w_ = h_ = qw_ = qh_ = 0;
        qPack_ = {};
        nqPack_ = {};
        qBlend_ = {};
        nqBlend_ = {};
    }

    void destroy() {
        if (dev_) {
            if (pool_) vkd.DestroyDescriptorPool(dev_, pool_, nullptr);
            if (packPipe_) vkd.DestroyPipeline(dev_, packPipe_, nullptr);
            if (blendPipe_) vkd.DestroyPipeline(dev_, blendPipe_, nullptr);
            if (packPl_) vkd.DestroyPipelineLayout(dev_, packPl_, nullptr);
            if (blendPl_) vkd.DestroyPipelineLayout(dev_, blendPl_, nullptr);
            if (packDsl_) vkd.DestroyDescriptorSetLayout(dev_, packDsl_, nullptr);
            if (blendDsl_) vkd.DestroyDescriptorSetLayout(dev_, blendDsl_, nullptr);
            if (packMod_) vkd.DestroyShaderModule(dev_, packMod_, nullptr);
            if (blendMod_) vkd.DestroyShaderModule(dev_, blendMod_, nullptr);
            if (sampler_) vkd.DestroySampler(dev_, sampler_, nullptr);
            if (paramsBuf_) vkd.DestroyBuffer(dev_, paramsBuf_, nullptr);
            if (paramsMem_) vkd.FreeMemory(dev_, paramsMem_, nullptr);
        }
        abandon();
    }

    bool ready() const { return ready_; }
    bool queueReady() const { return ready_ && qReady_; }
    bool nonQueueReady() const { return ready_ && nqReady_; }

    void dispatchPackQueued(VkCommandBuffer cmd, size_t k, bool hasPrev) const {
        if (!qReady_ || k >= kFlights) return;
        dispatchPackSet(cmd, qPack_[k][hasPrev ? 1 : 0]);
    }

    void dispatchPackNonQueued(VkCommandBuffer cmd, uint64_t count, bool hasPrev) const {
        if (!nqReady_) return;
        dispatchPackSet(cmd, nqPack_[count & 1u][hasPrev ? 1 : 0]);
    }

    void dispatchBlendQueued(VkCommandBuffer cmd, size_t k, VkImage targetImg, VkImageView targetView) {
        if (!qReady_ || k >= kFlights || !targetImg || !targetView) return;
        VkDescriptorSet set = getBlendSet(qBlend_[k], qPrevView_[k], qCurView_[k], qW4Buf_[k], qW4Bytes_, targetView);
        dispatchBlendSet(cmd, set, targetImg);
    }

    void dispatchBlendNonQueued(VkCommandBuffer cmd, uint64_t genCount, VkImage targetImg, VkImageView targetView) {
        if (!nqReady_ || !targetImg || !targetView) return;
        const size_t s = (size_t)(genCount & 1u);
        VkDescriptorSet set = getBlendSet(nqBlend_[s], nqPrevView_[s], nqCurView_[s], nqW4Buf_, nqW4Bytes_, targetView);
        dispatchBlendSet(cmd, set, targetImg);
    }

private:
    struct BlendSlot {
        VkDescriptorSet set{VK_NULL_HANDLE};
        VkImageView view{VK_NULL_HANDLE};
        uint64_t tick{};
    };

    bool createModule(const uint32_t* code, size_t bytes, VkShaderModule* out) {
        VkShaderModuleCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        ci.codeSize = bytes;
        ci.pCode = code;
        return vkd.CreateShaderModule(dev_, &ci, nullptr, out) == VK_SUCCESS;
    }

    bool createPipe(VkShaderModule mod, const VkDescriptorSetLayoutBinding* bindings, uint32_t n,
                    VkDescriptorSetLayout* dsl, VkPipelineLayout* pl, VkPipeline* pipe) {
        VkDescriptorSetLayoutCreateInfo dci{};
        dci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dci.bindingCount = n;
        dci.pBindings = bindings;
        if (vkd.CreateDescriptorSetLayout(dev_, &dci, nullptr, dsl) != VK_SUCCESS) return false;

        VkPipelineLayoutCreateInfo pci{};
        pci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        pci.setLayoutCount = 1;
        pci.pSetLayouts = dsl;
        if (vkd.CreatePipelineLayout(dev_, &pci, nullptr, pl) != VK_SUCCESS) return false;

        VkComputePipelineCreateInfo cci{};
        cci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cci.stage.module = mod;
        cci.stage.pName = "main";
        cci.layout = *pl;
        return vkd.CreateComputePipelines(dev_, VK_NULL_HANDLE, 1, &cci, nullptr, pipe) == VK_SUCCESS;
    }

    bool allocSet(VkDescriptorSetLayout dsl, VkDescriptorSet* out) {
        VkDescriptorSetAllocateInfo ai{};
        ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        ai.descriptorPool = pool_;
        ai.descriptorSetCount = 1;
        ai.pSetLayouts = &dsl;
        return vkd.AllocateDescriptorSets(dev_, &ai, out) == VK_SUCCESS;
    }

    void writePackSet(VkDescriptorSet set, VkImageView prevV, VkImageView curV, VkBuffer outBuf, VkDeviceSize outBytes) {
        VkDescriptorBufferInfo ubo{paramsBuf_, 0, 16};
        VkDescriptorImageInfo samp{sampler_, VK_NULL_HANDLE, VK_IMAGE_LAYOUT_UNDEFINED};
        VkDescriptorImageInfo prev{VK_NULL_HANDLE, prevV, VK_IMAGE_LAYOUT_GENERAL};
        VkDescriptorImageInfo cur{VK_NULL_HANDLE, curV, VK_IMAGE_LAYOUT_GENERAL};
        VkDescriptorBufferInfo ssbo{outBuf, 0, outBytes};

        VkWriteDescriptorSet w[5]{};
        w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, set, 0, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &ubo, nullptr};
        w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, set, 1, 0, 1, VK_DESCRIPTOR_TYPE_SAMPLER, &samp, nullptr, nullptr};
        w[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, set, 2, 0, 1, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, &prev, nullptr, nullptr};
        w[3] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, set, 3, 0, 1, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, &cur, nullptr, nullptr};
        w[4] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, set, 4, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &ssbo, nullptr};
        vkd.UpdateDescriptorSets(dev_, 5, w, 0, nullptr);
    }

    VkDescriptorSet getBlendSet(std::array<BlendSlot, kTargets>& slots, VkImageView prevV, VkImageView curV,
                                VkBuffer w4Buf, VkDeviceSize w4Bytes, VkImageView targetView) {
        ++tick_;
        size_t lru = 0;
        for (size_t i = 0; i < kTargets; ++i) {
            if (slots[i].view == targetView) {
                slots[i].tick = tick_;
                return slots[i].set;
            }
            if (slots[i].tick < slots[lru].tick) lru = i;
        }
        BlendSlot& s = slots[lru];
        s.view = targetView;
        s.tick = tick_;

        VkDescriptorBufferInfo ubo{paramsBuf_, 0, 16};
        VkDescriptorImageInfo samp{sampler_, VK_NULL_HANDLE, VK_IMAGE_LAYOUT_UNDEFINED};
        VkDescriptorImageInfo prev{VK_NULL_HANDLE, prevV, VK_IMAGE_LAYOUT_GENERAL};
        VkDescriptorImageInfo cur{VK_NULL_HANDLE, curV, VK_IMAGE_LAYOUT_GENERAL};
        VkDescriptorBufferInfo ssbo{w4Buf, 0, w4Bytes};
        VkDescriptorImageInfo gen{VK_NULL_HANDLE, targetView, VK_IMAGE_LAYOUT_GENERAL};

        VkWriteDescriptorSet w[6]{};
        w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, s.set, 0, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &ubo, nullptr};
        w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, s.set, 1, 0, 1, VK_DESCRIPTOR_TYPE_SAMPLER, &samp, nullptr, nullptr};
        w[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, s.set, 2, 0, 1, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, &prev, nullptr, nullptr};
        w[3] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, s.set, 3, 0, 1, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, &cur, nullptr, nullptr};
        w[4] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, s.set, 4, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &ssbo, nullptr};
        w[5] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, s.set, 5, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &gen, nullptr, nullptr};
        vkd.UpdateDescriptorSets(dev_, 6, w, 0, nullptr);
        return s.set;
    }

    void dispatchPackSet(VkCommandBuffer cmd, VkDescriptorSet set) const {
        vkd.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, packPipe_);
        vkd.CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, packPl_, 0, 1, &set, 0, nullptr);
        const uint32_t words = (qw_ * qh_ + 3u) >> 2;
        const uint32_t groups = (words + 63u) >> 6;
        vkd.CmdDispatch(cmd, groups, 1, 1);

        VkMemoryBarrier mb{};
        mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        mb.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                               0, 1, &mb, 0, nullptr, 0, nullptr);
    }

    void dispatchBlendSet(VkCommandBuffer cmd, VkDescriptorSet set, VkImage targetImg) const {
        VkMemoryBarrier mb{};
        mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        mb.srcAccessMask = VK_ACCESS_HOST_WRITE_BIT;
        mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;

        VkImageMemoryBarrier ib{};
        ib.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        ib.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        ib.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
        ib.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        ib.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        ib.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        ib.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        ib.image = targetImg;
        ib.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

        vkd.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                               VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                               0, 1, &mb, 0, nullptr, 1, &ib);

        vkd.CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, blendPipe_);
        vkd.CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, blendPl_, 0, 1, &set, 0, nullptr);
        vkd.CmdDispatch(cmd, (w_ + 15u) >> 4, (h_ + 15u) >> 4, 1);
    }

    VkDevice dev_{VK_NULL_HANDLE};
    VkDescriptorPool pool_{VK_NULL_HANDLE};
    VkSampler sampler_{VK_NULL_HANDLE};
    VkBuffer paramsBuf_{VK_NULL_HANDLE};
    VkDeviceMemory paramsMem_{VK_NULL_HANDLE};
    VkShaderModule packMod_{VK_NULL_HANDLE}, blendMod_{VK_NULL_HANDLE};
    VkDescriptorSetLayout packDsl_{VK_NULL_HANDLE}, blendDsl_{VK_NULL_HANDLE};
    VkPipelineLayout packPl_{VK_NULL_HANDLE}, blendPl_{VK_NULL_HANDLE};
    VkPipeline packPipe_{VK_NULL_HANDLE}, blendPipe_{VK_NULL_HANDLE};

    uint32_t w_{}, h_{}, qw_{}, qh_{};
    bool ready_{}, qReady_{}, nqReady_{};
    uint64_t tick_{};

    std::array<std::array<VkDescriptorSet, 2>, kFlights> qPack_{};
    std::array<std::array<BlendSlot, kTargets>, kFlights> qBlend_{};
    std::array<VkImageView, kFlights> qPrevView_{}, qCurView_{};
    std::array<VkBuffer, kFlights> qW4Buf_{};
    VkDeviceSize qW4Bytes_{};

    std::array<std::array<VkDescriptorSet, 2>, 2> nqPack_{};
    std::array<std::array<BlendSlot, kTargets>, 2> nqBlend_{};
    std::array<VkImageView, 2> nqPrevView_{}, nqCurView_{};
    VkBuffer nqW4Buf_{VK_NULL_HANDLE};
    VkDeviceSize nqW4Bytes_{};
};

}  // namespace lsfg
