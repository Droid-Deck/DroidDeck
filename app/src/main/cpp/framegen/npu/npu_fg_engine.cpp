// SPDX-License-Identifier: GPL-3.0-or-later
// Frame interpolation on the Hexagon NPU with RIFE 4.15-lite (QNN HTP graph), running beside the compositor.
// The model and the flow/mask encoding follow Vela's NPU FrameGen (GPL-3.0); the shaders are adapted for DroidDeck.
#include "npu_fg_engine.h"

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <cerrno>
#include <ctime>
#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <unistd.h>

#include <atomic>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "VkDispatchTable.h"
#include "fsr4_qnn.h"
#include "npu_fg_spv.hpp"

extern "C" {
int vkp_submit_recorded(VkCommandBuffer cmd);
int vkp_can_split_frame(void);
VkImageView vkp_effects_framegen_image_view(VkImage img, int w, int h, VkFormat fmt);
void droiddeck_log(const char *tag, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
}

namespace npufg {
namespace {

constexpr uint32_t kGridW = 288;
constexpr uint32_t kGridH = 160;
constexpr uint32_t kGridInBytes = kGridW * kGridH * 7;
constexpr uint32_t kGridFlowBytes = kGridW * kGridH * 4 * 2;
constexpr uint32_t kGridMaskBytes = kGridW * kGridH;
constexpr uint32_t kMaxGens = 3;
constexpr int kExecTimeoutMs = 250;

void logf(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    droiddeck_log("framegen", "NPU FG: %s", buf);
}

VkImageMemoryBarrier imageBarrier(VkImage image, VkImageLayout oldLayout, VkImageLayout newLayout,
                                  VkAccessFlags srcAccess, VkAccessFlags dstAccess) {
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

VkBufferMemoryBarrier bufferBarrier(VkBuffer buffer, VkAccessFlags srcAccess, VkAccessFlags dstAccess) {
    VkBufferMemoryBarrier b{};
    b.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
    b.srcAccessMask = srcAccess;
    b.dstAccessMask = dstAccess;
    b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.buffer = buffer;
    b.offset = 0;
    b.size = VK_WHOLE_SIZE;
    return b;
}

struct ImageRes {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    VkImageLayout layout = VK_IMAGE_LAYOUT_UNDEFINED;
    uint32_t w = 0, h = 0;
    VkFormat fmt = VK_FORMAT_UNDEFINED;
};

struct BufferRes {
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkDeviceSize size = 0;
};

struct Config {
    char dir[512] = "";
    char graph[512] = "";
    char arch[16] = "";
    bool systemRuntime = false;
};
Config g_config;
std::mutex g_config_mu;

struct Engine;
Engine *g_engine = nullptr;
std::atomic<bool> g_execHungAny{false};

struct Engine {
    const VkTable *t = nullptr;
    VkDevice dev = VK_NULL_HANDLE;
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t qfam = 0;
    VkPhysicalDeviceMemoryProperties mp{};
    uint32_t width = 0, height = 0;
    VkFormat fmt = VK_FORMAT_UNDEFINED;
    uint32_t multiplier = 2;
    float refresh = 60.0f;
    bool prepared = false;
    std::atomic<bool> unavailable{false};
    std::atomic<bool> started{false};

    VkSampler sampler = VK_NULL_HANDLE;
    VkDescriptorSetLayout dslPack = VK_NULL_HANDLE, dslDecode = VK_NULL_HANDLE, dslWarp = VK_NULL_HANDLE;
    VkPipelineLayout plPack = VK_NULL_HANDLE, plDecode = VK_NULL_HANDLE, plWarp = VK_NULL_HANDLE;
    VkPipeline pPack = VK_NULL_HANDLE, pDecode = VK_NULL_HANDLE, pWarp = VK_NULL_HANDLE;
    VkDescriptorPool dpool = VK_NULL_HANDLE;
    VkDescriptorSet packDs = VK_NULL_HANDLE, decodeDs = VK_NULL_HANDLE;
    VkDescriptorSet warpDs[kMaxGens]{};
    bool decodeDsValid = false;
    VkShaderModule smPack = VK_NULL_HANDLE, smDecode = VK_NULL_HANDLE, smWarp = VK_NULL_HANDLE;

    ImageRes hist[2];
    int prevSlot = 0;
    bool havePrev = false;
    ImageRes flowImg, weightsImg;
    BufferRes npuBuf;
    bool npuBufReady = false;

    wl_fsr4_qnn_multi *qnn = nullptr;
    wl_fsr4_qnn_multi_layout layout{};
    int flowIdx = -1, maskIdx = -1;
    std::atomic<bool> graphReady{false};
    uint32_t failRuns = 0;

    pthread_t worker{};
    bool workerStarted = false;
    pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
    bool stopRequested = false, wantLoad = false, loadBusy = false, loaded = false;
    wl_fsr4_qnn_multi *pendingHandle = nullptr;
    wl_fsr4_qnn_multi_layout pendingLayout{};
    char loadError[160] = "";

    pthread_t execThread{};
    bool execStarted = false;
    pthread_mutex_t execMu = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t execCv = PTHREAD_COND_INITIALIZER;
    bool execQuit = false, execRequest = false, execDone = false, execOk = false, execHung = false;
    double execMs = 0;

    bool pairReady = false;
    int pairPrevSlot = 0;
    VkImage pairSource = VK_NULL_HANDLE;
    VkImageView pairSourceView = VK_NULL_HANDLE;
    uint32_t pairW = 0, pairH = 0;
    double npuMs = 0;
    double npuMsSum = 0;
    uint32_t npuRuns = 0;

    int findMemory(uint32_t bits, VkMemoryPropertyFlags want) const {
        for (uint32_t i = 0; i < mp.memoryTypeCount; i++) {
            if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return (int)i;
        }
        return -1;
    }

    bool createImage(ImageRes &im, uint32_t w, uint32_t h, VkFormat format, VkImageUsageFlags usage) {
        VkImageCreateInfo ici{};
        ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        ici.imageType = VK_IMAGE_TYPE_2D;
        ici.format = format;
        ici.extent = {w, h, 1};
        ici.mipLevels = 1;
        ici.arrayLayers = 1;
        ici.samples = VK_SAMPLE_COUNT_1_BIT;
        ici.tiling = VK_IMAGE_TILING_OPTIMAL;
        ici.usage = usage;
        ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        if (t->CreateImage(dev, &ici, nullptr, &im.image) != VK_SUCCESS) return false;
        VkMemoryRequirements req{};
        t->GetImageMemoryRequirements(dev, im.image, &req);
        int idx = findMemory(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (idx < 0) idx = findMemory(req.memoryTypeBits, 0);
        if (idx < 0) { t->DestroyImage(dev, im.image, nullptr); im.image = VK_NULL_HANDLE; return false; }
        VkMemoryAllocateInfo mai{};
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = (uint32_t)idx;
        if (t->AllocateMemory(dev, &mai, nullptr, &im.mem) != VK_SUCCESS) {
            t->DestroyImage(dev, im.image, nullptr); im.image = VK_NULL_HANDLE; return false;
        }
        if (t->BindImageMemory(dev, im.image, im.mem, 0) != VK_SUCCESS) {
            t->FreeMemory(dev, im.mem, nullptr); t->DestroyImage(dev, im.image, nullptr);
            im.mem = VK_NULL_HANDLE; im.image = VK_NULL_HANDLE; return false;
        }
        VkImageViewCreateInfo vci{};
        vci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        vci.image = im.image;
        vci.viewType = VK_IMAGE_VIEW_TYPE_2D;
        vci.format = format;
        vci.components.r = VK_COMPONENT_SWIZZLE_IDENTITY;
        vci.components.g = VK_COMPONENT_SWIZZLE_IDENTITY;
        vci.components.b = VK_COMPONENT_SWIZZLE_IDENTITY;
        vci.components.a = VK_COMPONENT_SWIZZLE_IDENTITY;
        vci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        if (t->CreateImageView(dev, &vci, nullptr, &im.view) != VK_SUCCESS) {
            t->FreeMemory(dev, im.mem, nullptr); t->DestroyImage(dev, im.image, nullptr);
            im.mem = VK_NULL_HANDLE; im.image = VK_NULL_HANDLE; return false;
        }
        im.w = w; im.h = h; im.fmt = format; im.layout = VK_IMAGE_LAYOUT_UNDEFINED;
        return true;
    }

    void destroyImage(ImageRes &im) {
        if (im.view && t && t->DestroyImageView) t->DestroyImageView(dev, im.view, nullptr);
        if (im.image && t && t->DestroyImage) t->DestroyImage(dev, im.image, nullptr);
        if (im.mem && t && t->FreeMemory) t->FreeMemory(dev, im.mem, nullptr);
        im = ImageRes{};
    }

    void destroyBuffer(BufferRes &b) {
        if (b.buffer && t && t->DestroyBuffer) t->DestroyBuffer(dev, b.buffer, nullptr);
        if (b.mem && t && t->FreeMemory) t->FreeMemory(dev, b.mem, nullptr);
        b = BufferRes{};
    }

    VkShaderModule makeShader(const uint32_t *code, size_t words) {
        VkShaderModule m = VK_NULL_HANDLE;
        VkShaderModuleCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        ci.codeSize = words * sizeof(uint32_t);
        ci.pCode = code;
        return t->CreateShaderModule(dev, &ci, nullptr, &m) == VK_SUCCESS ? m : VK_NULL_HANDLE;
    }

    VkDescriptorSetLayout makeLayout(const VkDescriptorSetLayoutBinding *b, uint32_t n) {
        VkDescriptorSetLayoutCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        ci.bindingCount = n;
        ci.pBindings = b;
        VkDescriptorSetLayout l = VK_NULL_HANDLE;
        return t->CreateDescriptorSetLayout(dev, &ci, nullptr, &l) == VK_SUCCESS ? l : VK_NULL_HANDLE;
    }

    bool makePipeline(VkShaderModule sm, VkDescriptorSetLayout dsl, VkPipelineLayout *pl, VkPipeline *pipe) {
        VkPushConstantRange pc{};
        pc.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        pc.offset = 0;
        pc.size = 16;
        VkPipelineLayoutCreateInfo plci{};
        plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        plci.setLayoutCount = 1;
        plci.pSetLayouts = &dsl;
        plci.pushConstantRangeCount = 1;
        plci.pPushConstantRanges = &pc;
        if (t->CreatePipelineLayout(dev, &plci, nullptr, pl) != VK_SUCCESS || !*pl) return false;
        VkComputePipelineCreateInfo cpi{};
        cpi.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpi.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpi.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpi.stage.module = sm;
        cpi.stage.pName = "main";
        cpi.layout = *pl;
        return t->CreateComputePipelines(dev, VK_NULL_HANDLE, 1, &cpi, nullptr, pipe) == VK_SUCCESS && *pipe;
    }

    bool initVulkan() {
        VkSamplerCreateInfo sci{};
        sci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        sci.magFilter = VK_FILTER_LINEAR;
        sci.minFilter = VK_FILTER_LINEAR;
        sci.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
        sci.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sci.anisotropyEnable = VK_FALSE;
        sci.maxAnisotropy = 1.0f;
        sci.minLod = 0.0f;
        sci.maxLod = 0.0f;
        if (t->CreateSampler(dev, &sci, nullptr, &sampler) != VK_SUCCESS) return false;

        const VkDescriptorSetLayoutBinding packBindings[] = {
            {0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {2, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
        };
        const VkDescriptorSetLayoutBinding decodeBindings[] = {
            {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {2, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {3, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
        };
        const VkDescriptorSetLayoutBinding warpBindings[] = {
            {0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {3, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
            {4, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr},
        };
        dslPack = makeLayout(packBindings, 3);
        dslDecode = makeLayout(decodeBindings, 4);
        dslWarp = makeLayout(warpBindings, 5);
        if (!dslPack || !dslDecode || !dslWarp) return false;

        smPack = makeShader(kPackSpv, sizeof(kPackSpv) / sizeof(kPackSpv[0]));
        smDecode = makeShader(kDecodeSpv, sizeof(kDecodeSpv) / sizeof(kDecodeSpv[0]));
        smWarp = makeShader(kWarpSpv, sizeof(kWarpSpv) / sizeof(kWarpSpv[0]));
        if (!smPack || !smDecode || !smWarp) return false;

        if (!makePipeline(smPack, dslPack, &plPack, &pPack) ||
            !makePipeline(smDecode, dslDecode, &plDecode, &pDecode) ||
            !makePipeline(smWarp, dslWarp, &plWarp, &pWarp)) return false;

        const VkDescriptorPoolSize sizes[] = {
            {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 16},
            {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 8},
            {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 16},
        };
        VkDescriptorPoolCreateInfo dpci{};
        dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        dpci.maxSets = 16;
        dpci.poolSizeCount = 3;
        dpci.pPoolSizes = sizes;
        if (t->CreateDescriptorPool(dev, &dpci, nullptr, &dpool) != VK_SUCCESS) return false;
        const VkDescriptorSetLayout layouts[2 + kMaxGens] = {dslPack, dslDecode, dslWarp, dslWarp, dslWarp};
        VkDescriptorSet sets[2 + kMaxGens]{};
        VkDescriptorSetAllocateInfo dsai{};
        dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsai.descriptorPool = dpool;
        dsai.descriptorSetCount = 2 + kMaxGens;
        dsai.pSetLayouts = layouts;
        if (t->AllocateDescriptorSets(dev, &dsai, sets) != VK_SUCCESS) return false;
        packDs = sets[0];
        decodeDs = sets[1];
        for (uint32_t i = 0; i < kMaxGens; i++) warpDs[i] = sets[2 + i];
        return true;
    }

    bool importNpuBuffer() {
        if (npuBufReady) return true;
        if (!qnn) return false;
        VkDeviceSize size = layout.total_bytes;
        if (!size) return false;
        AHardwareBuffer *ahb = (AHardwareBuffer *)wl_fsr4_qnn_multi_ahb(qnn);
        int fd = wl_fsr4_qnn_multi_dmabuf_fd(qnn);
        if (ahb && t->GetAndroidHardwareBufferPropertiesANDROID) {
            VkAndroidHardwareBufferPropertiesANDROID props{};
            props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
            if (t->GetAndroidHardwareBufferPropertiesANDROID(dev, ahb, &props) == VK_SUCCESS &&
                props.allocationSize >= size) {
                VkExternalMemoryBufferCreateInfo ext{};
                ext.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO;
                ext.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
                VkBufferCreateInfo bci{};
                bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
                bci.pNext = &ext;
                bci.size = size;
                bci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT |
                            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
                bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
                if (t->CreateBuffer(dev, &bci, nullptr, &npuBuf.buffer) == VK_SUCCESS) {
                    VkMemoryRequirements req{};
                    t->GetBufferMemoryRequirements(dev, npuBuf.buffer, &req);
                    uint32_t bits = req.memoryTypeBits & props.memoryTypeBits;
                    int idx = findMemory(bits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
                    if (idx < 0) idx = findMemory(bits, 0);
                    VkImportAndroidHardwareBufferInfoANDROID imp{};
                    imp.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
                    imp.buffer = ahb;
                    VkMemoryAllocateInfo mai{};
                    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
                    mai.pNext = &imp;
                    mai.allocationSize = props.allocationSize;
                    mai.memoryTypeIndex = (uint32_t)idx;
                    if (idx >= 0 && t->AllocateMemory(dev, &mai, nullptr, &npuBuf.mem) == VK_SUCCESS &&
                        t->BindBufferMemory(dev, npuBuf.buffer, npuBuf.mem, 0) == VK_SUCCESS) {
                        npuBuf.size = size;
                        npuBufReady = true;
                        decodeDsValid = false;
                        return true;
                    }
                    if (npuBuf.mem) { t->FreeMemory(dev, npuBuf.mem, nullptr); npuBuf.mem = VK_NULL_HANDLE; }
                    t->DestroyBuffer(dev, npuBuf.buffer, nullptr);
                    npuBuf.buffer = VK_NULL_HANDLE;
                }
            }
        }
        if (fd >= 0 && t->GetMemoryFdPropertiesKHR) {
            VkMemoryFdPropertiesKHR fdp{};
            fdp.sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR;
            if (t->GetMemoryFdPropertiesKHR(dev, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd, &fdp) == VK_SUCCESS) {
                VkExternalMemoryBufferCreateInfo ext{};
                ext.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO;
                ext.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
                VkBufferCreateInfo bci{};
                bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
                bci.pNext = &ext;
                bci.size = size;
                bci.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT |
                            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
                bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
                if (t->CreateBuffer(dev, &bci, nullptr, &npuBuf.buffer) == VK_SUCCESS) {
                    VkMemoryRequirements req{};
                    t->GetBufferMemoryRequirements(dev, npuBuf.buffer, &req);
                    uint32_t bits = req.memoryTypeBits & fdp.memoryTypeBits;
                    int idx = findMemory(bits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
                    if (idx < 0) idx = findMemory(bits, 0);
                    int dupfd = idx >= 0 ? dup(fd) : -1;
                    VkImportMemoryFdInfoKHR imp{};
                    imp.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR;
                    imp.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
                    imp.fd = dupfd;
                    VkMemoryAllocateInfo mai{};
                    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
                    mai.pNext = &imp;
                    mai.allocationSize = size;
                    mai.memoryTypeIndex = (uint32_t)idx;
                    const VkResult ar = dupfd >= 0
                        ? t->AllocateMemory(dev, &mai, nullptr, &npuBuf.mem)
                        : VK_ERROR_OUT_OF_HOST_MEMORY;
                    if (ar != VK_SUCCESS && dupfd >= 0) close(dupfd);
                    if (ar == VK_SUCCESS &&
                        t->BindBufferMemory(dev, npuBuf.buffer, npuBuf.mem, 0) == VK_SUCCESS) {
                        npuBuf.size = size;
                        npuBufReady = true;
                        decodeDsValid = false;
                        return true;
                    }
                    if (npuBuf.mem) { t->FreeMemory(dev, npuBuf.mem, nullptr); npuBuf.mem = VK_NULL_HANDLE; }
                    t->DestroyBuffer(dev, npuBuf.buffer, nullptr);
                    npuBuf.buffer = VK_NULL_HANDLE;
                }
            }
        }
        unavailable.store(true);
        logf("cannot import the NPU's shared buffer into the GPU; frame generation stays off");
        return false;
    }

    void takeGraph() {
        pthread_mutex_lock(&mu);
        bool have = loaded;
        wl_fsr4_qnn_multi *h = pendingHandle;
        wl_fsr4_qnn_multi_layout l = pendingLayout;
        if (have) { pendingHandle = nullptr; loaded = false; }
        pthread_mutex_unlock(&mu);
        if (!have || !h) return;
        int fi = -1, mi = -1;
        for (uint32_t k = 0; k < l.num_out && k < 8; k++) {
            if (l.out_bytes[k] == kGridFlowBytes) fi = (int)k;
            else if (l.out_bytes[k] == kGridMaskBytes) mi = (int)k;
        }
        if (l.in_bytes != kGridInBytes || fi < 0 || mi < 0) {
            logf("graph '%s' is not the RIFE 288x160 model (in %u, out %u)", g_config.graph, l.in_bytes, l.num_out);
            wl_fsr4_qnn_multi_free(h);
            unavailable.store(true);
            return;
        }
        if (qnn) wl_fsr4_qnn_multi_free(qnn);
        qnn = h;
        layout = l;
        flowIdx = fi;
        maskIdx = mi;
        graphReady.store(true);
        npuBufReady = false;
        decodeDsValid = false;
        logf("RIFE graph ready (%ux%u, flow %u B, mask %u B)", kGridW, kGridH, l.out_bytes[fi], l.out_bytes[mi]);
    }

    void loadLoop() {
        for (;;) {
            char dir[512], graph[512], arch[16];
            bool system_runtime;
            pthread_mutex_lock(&mu);
            while (!stopRequested && !wantLoad) pthread_cond_wait(&cv, &mu);
            if (stopRequested) { pthread_mutex_unlock(&mu); break; }
            wantLoad = false;
            loadBusy = true;
            pthread_mutex_unlock(&mu);
            {
                std::lock_guard<std::mutex> lock(g_config_mu);
                snprintf(dir, sizeof dir, "%s", g_config.dir);
                snprintf(graph, sizeof graph, "%s", g_config.graph);
                snprintf(arch, sizeof arch, "%s", g_config.arch);
                system_runtime = g_config.systemRuntime;
            }

            setenv("DROIDDECK_UPSCALE_HTP_ARCH", arch, 1);
            char nld[600];
            snprintf(nld, sizeof nld, "%s/jni", dir);
            setenv("DROIDDECK_UPSCALE_NATIVELIB_DIR", nld, 1);
            setenv("DROIDDECK_UPSCALE_POWER", "balanced", 1);

            char qnn_dir[600];
            snprintf(qnn_dir, sizeof qnn_dir, "%s/fsr4", dir);
            wl_fsr4_qnn_multi_layout l{};
            wl_fsr4_qnn_multi *h = nullptr;
            char err[160] = "";
            for (int attempt = 0; attempt < 3 && !h; attempt++) {
                if (attempt) usleep(300000);
                const bool use_system = (attempt % 2 == 0) == system_runtime;
                setenv("DROIDDECK_UPSCALE_QNN_SYSTEM", use_system ? "1" : "0", 1);
                l = wl_fsr4_qnn_multi_layout{};
                h = wl_fsr4_qnn_multi_load(qnn_dir, graph, "balanced", &l);
                if (!h) snprintf(err, sizeof err, "%s", wl_fsr4_qnn_last_error());
            }

            pthread_mutex_lock(&mu);
            loadBusy = false;
            if (h) {
                pendingHandle = h;
                pendingLayout = l;
                loaded = true;
                loadError[0] = 0;
            } else {
                snprintf(loadError, sizeof loadError, "%s", err);
                logf("RIFE graph load failed (%s): %s", graph, loadError);
                unavailable.store(true);
            }
            pthread_cond_broadcast(&cv);
            if (stopRequested) {
                wl_fsr4_qnn_multi *free_me = pendingHandle == h ? h : nullptr;
                if (free_me) pendingHandle = nullptr;
                pthread_mutex_unlock(&mu);
                if (free_me) wl_fsr4_qnn_multi_free(free_me);
                break;
            }
            pthread_mutex_unlock(&mu);
        }
    }

    static void *workerEntry(void *arg) {
        ((Engine *)arg)->loadLoop();
        return nullptr;
    }

    bool startWorker() {
        wantLoad = true;
        loadBusy = false;
        loaded = false;
        stopRequested = false;
        if (pthread_create(&worker, nullptr, workerEntry, this) != 0) {
            wantLoad = false;
            return false;
        }
        workerStarted = true;
        pthread_cond_signal(&cv);
        return true;
    }

    void joinWorker() {
        if (!workerStarted) return;
        pthread_mutex_lock(&mu);
        stopRequested = true;
        pthread_cond_broadcast(&cv);
        wl_fsr4_qnn_multi *pending = pendingHandle;
        pendingHandle = nullptr;
        pthread_mutex_unlock(&mu);
        pthread_join(worker, nullptr);
        workerStarted = false;
        if (pending) wl_fsr4_qnn_multi_free(pending);
    }

    void execLoop() {
        for (;;) {
            pthread_mutex_lock(&execMu);
            while (!execRequest && !execQuit) pthread_cond_wait(&execCv, &execMu);
            if (execQuit && !execRequest) {
                pthread_mutex_unlock(&execMu);
                return;
            }
            execRequest = false;
            wl_fsr4_qnn_multi *h = qnn;
            pthread_mutex_unlock(&execMu);
            double ms = 0;
            const bool ok = h && wl_fsr4_qnn_multi_exec(h, &ms);
            pthread_mutex_lock(&execMu);
            execOk = ok;
            execMs = ms;
            execDone = true;
            pthread_cond_broadcast(&execCv);
            pthread_mutex_unlock(&execMu);
        }
    }

    static void *execEntry(void *arg) {
        ((Engine *)arg)->execLoop();
        return nullptr;
    }

    bool startExecWorker() {
        if (pthread_create(&execThread, nullptr, execEntry, this) != 0) return false;
        execStarted = true;
        return true;
    }

    bool stopExecWorker() {
        pthread_mutex_lock(&execMu);
        execQuit = true;
        const bool hung = execHung;
        const bool started = execStarted;
        pthread_cond_broadcast(&execCv);
        pthread_mutex_unlock(&execMu);
        if (started) {
            if (hung) pthread_detach(execThread);
            else pthread_join(execThread, nullptr);
            execStarted = false;
        }
        return hung;
    }

    int runExec(double *ms) {
        pthread_mutex_lock(&execMu);
        if (!execStarted || execHung) {
            pthread_mutex_unlock(&execMu);
            return 0;
        }
        execRequest = true;
        execDone = false;
        pthread_cond_broadcast(&execCv);
        struct timespec ts{};
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_nsec += (long)kExecTimeoutMs * 1000000L;
        if (ts.tv_nsec >= 1000000000L) {
            ts.tv_sec += ts.tv_nsec / 1000000000L;
            ts.tv_nsec %= 1000000000L;
        }
        while (!execDone) {
            if (pthread_cond_timedwait(&execCv, &execMu, &ts) == ETIMEDOUT) break;
        }
        const bool done = execDone;
        const bool ok = execOk;
        const double elapsed = execMs;
        if (!done) {
            execHung = true;
            execQuit = true;
            const bool started = execStarted;
            execStarted = false;
            pthread_cond_broadcast(&execCv);
            pthread_mutex_unlock(&execMu);
            if (started) pthread_detach(execThread);
            g_execHungAny.store(true);
            unavailable.store(true);
            logf("NPU execution exceeded %d ms; frame generation off", kExecTimeoutMs);
            return -1;
        }
        pthread_mutex_unlock(&execMu);
        if (ms) *ms = elapsed;
        return ok ? 1 : 0;
    }

    bool releaseImages(bool idle) {
        if (!t || !dev) return true;
        if (idle && t->DeviceWaitIdle && t->DeviceWaitIdle(dev) != VK_SUCCESS) return false;
        destroyImage(hist[0]); destroyImage(hist[1]);
        destroyImage(flowImg); destroyImage(weightsImg);
        decodeDsValid = false;
        prepared = false;
        return true;
    }

    bool releaseVulkan(bool idle) {
        if (!t || !dev) return true;
        if (!releaseImages(idle)) return false;
        destroyBuffer(npuBuf);
        npuBufReady = false;
        packDs = decodeDs = VK_NULL_HANDLE;
        for (auto &ds : warpDs) ds = VK_NULL_HANDLE;
        if (pPack) { t->DestroyPipeline(dev, pPack, nullptr); pPack = VK_NULL_HANDLE; }
        if (pDecode) { t->DestroyPipeline(dev, pDecode, nullptr); pDecode = VK_NULL_HANDLE; }
        if (pWarp) { t->DestroyPipeline(dev, pWarp, nullptr); pWarp = VK_NULL_HANDLE; }
        if (plPack) { t->DestroyPipelineLayout(dev, plPack, nullptr); plPack = VK_NULL_HANDLE; }
        if (plDecode) { t->DestroyPipelineLayout(dev, plDecode, nullptr); plDecode = VK_NULL_HANDLE; }
        if (plWarp) { t->DestroyPipelineLayout(dev, plWarp, nullptr); plWarp = VK_NULL_HANDLE; }
        if (dpool) { t->DestroyDescriptorPool(dev, dpool, nullptr); dpool = VK_NULL_HANDLE; }
        if (dslPack) { t->DestroyDescriptorSetLayout(dev, dslPack, nullptr); dslPack = VK_NULL_HANDLE; }
        if (dslDecode) { t->DestroyDescriptorSetLayout(dev, dslDecode, nullptr); dslDecode = VK_NULL_HANDLE; }
        if (dslWarp) { t->DestroyDescriptorSetLayout(dev, dslWarp, nullptr); dslWarp = VK_NULL_HANDLE; }
        if (smPack) { t->DestroyShaderModule(dev, smPack, nullptr); smPack = VK_NULL_HANDLE; }
        if (smDecode) { t->DestroyShaderModule(dev, smDecode, nullptr); smDecode = VK_NULL_HANDLE; }
        if (smWarp) { t->DestroyShaderModule(dev, smWarp, nullptr); smWarp = VK_NULL_HANDLE; }
        if (sampler) { t->DestroySampler(dev, sampler, nullptr); sampler = VK_NULL_HANDLE; }
        return true;
    }

    bool prepare(uint32_t w, uint32_t h, VkFormat format) {
        if (!started.load() || format != VK_FORMAT_R8G8B8A8_UNORM || w == 0 || h == 0) return false;
        if (prepared && width == w && height == h && fmt == format && hist[0].image) return true;
        if (prepared && !releaseImages(true)) return false;
        width = w; height = h; fmt = format;
        if (!createImage(flowImg, kGridW, kGridH, VK_FORMAT_R16G16B16A16_SFLOAT,
                         VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)) {
            unavailable.store(true); return false;
        }
        if (!createImage(weightsImg, kGridW, kGridH, VK_FORMAT_R8G8B8A8_UNORM,
                         VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)) {
            unavailable.store(true); return false;
        }
        for (int i = 0; i < 2; i++) {
            if (!createImage(hist[i], w, h, VK_FORMAT_R8G8B8A8_UNORM,
                             VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                             VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
                unavailable.store(true); return false;
            }
        }
        prevSlot = 0; havePrev = false; pairReady = false; pairSource = VK_NULL_HANDLE;
        decodeDsValid = false;
        prepared = true;
        return true;
    }

    void copyHistory(VkCommandBuffer cmd, VkImage source, int dstSlot) {
        ImageRes &dst = hist[dstSlot];
        VkImageMemoryBarrier pre[2] = {
            imageBarrier(source, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT),
            imageBarrier(dst.image, dst.layout, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                         dst.layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_SHADER_READ_BIT,
                         VK_ACCESS_TRANSFER_WRITE_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                              0, 0, nullptr, 0, nullptr, 2, pre);
        VkImageCopy copy{};
        copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.extent = {width, height, 1};
        t->CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        VkImageMemoryBarrier post[2] = {
            imageBarrier(source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_READ_BIT),
            imageBarrier(dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              0, 0, nullptr, 0, nullptr, 2, post);
        dst.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    }

    void restoreSourceGeneral(VkCommandBuffer cmd, VkImage source, VkImageLayout oldLayout) {
        if (oldLayout == VK_IMAGE_LAYOUT_GENERAL) return;
        VkImageMemoryBarrier b = imageBarrier(source, oldLayout, VK_IMAGE_LAYOUT_GENERAL,
                                              VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              0, 0, nullptr, 0, nullptr, 1, &b);
    }

    void copyHistoryOnly(VkCommandBuffer cmd, VkImage source, int dstSlot) {
        ImageRes &dst = hist[dstSlot];
        VkImageMemoryBarrier pre[2] = {
            imageBarrier(source, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT),
            imageBarrier(dst.image, dst.layout, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                         dst.layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_SHADER_READ_BIT,
                         VK_ACCESS_TRANSFER_WRITE_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                              0, 0, nullptr, 0, nullptr, 2, pre);
        VkImageCopy copy{};
        copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.extent = {width, height, 1};
        t->CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        VkImageMemoryBarrier post[2] = {
            imageBarrier(source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                         VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT),
            imageBarrier(dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              0, 0, nullptr, 0, nullptr, 2, post);
        dst.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    }

    int process(VkCommandBuffer cmd, VkImage source, VkImageView source_view, uint32_t w, uint32_t h,
                VkFormat format, uint32_t gens) {
        if (!prepared || w != width || h != height || format != fmt) return 0;
        pairReady = false;
        if (!graphReady.load()) {
            if (!unavailable.load()) takeGraph();
            if (!graphReady.load()) {
                havePrev = false;
                return 0;
            }
        }
        if (unavailable.load() || !vkp_can_split_frame()) {
            havePrev = false;
            return 0;
        }
        if (gens == 0) {
            int dst = havePrev ? (prevSlot ^ 1) : 0;
            copyHistoryOnly(cmd, source, dst);
            prevSlot = dst;
            havePrev = true;
            return 0;
        }
        VkImageView curView = source_view;
        if (!curView) curView = vkp_effects_framegen_image_view(source, (int)w, (int)h, format);
        if (!havePrev || !curView || !importNpuBuffer()) {
            int dst = havePrev ? (prevSlot ^ 1) : 0;
            copyHistoryOnly(cmd, source, dst);
            prevSlot = dst;
            havePrev = true;
            return 0;
        }
        int dstSlot = prevSlot ^ 1;
        ImageRes &prev = hist[prevSlot];
        ImageRes &dst = hist[dstSlot];

        // Pack waits on the GPU, then its result goes to the NPU.
        VkImageMemoryBarrier pre[2] = {
            imageBarrier(source, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
            imageBarrier(dst.image, dst.layout, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                         dst.layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_SHADER_READ_BIT,
                         VK_ACCESS_TRANSFER_WRITE_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                              VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                              0, 0, nullptr, 0, nullptr, 2, pre);
        dst.layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;

        VkDescriptorImageInfo prevIi{sampler, prev.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkDescriptorImageInfo curIi{sampler, curView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkDescriptorBufferInfo inBi{npuBuf.buffer, layout.in_off, layout.in_bytes};
        VkWriteDescriptorSet pw[3]{};
        for (int i = 0; i < 3; i++) {
            pw[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            pw[i].dstSet = packDs;
            pw[i].dstBinding = (uint32_t)i;
            pw[i].descriptorCount = 1;
        }
        pw[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        pw[0].pImageInfo = &prevIi;
        pw[1].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        pw[1].pImageInfo = &curIi;
        pw[2].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        pw[2].pBufferInfo = &inBi;
        t->UpdateDescriptorSets(dev, 3, pw, 0, nullptr);
        t->CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pPack);
        t->CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, plPack, 0, 1, &packDs, 0, nullptr);
        struct { int inW, inH; float t; int pad; } packPc{(int)kGridW, (int)kGridH, 0.5f, 0};
        t->CmdPushConstants(cmd, plPack, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof packPc, &packPc);
        t->CmdDispatch(cmd, (kGridW / 4 + 15) / 16, (kGridH + 7) / 8, 1);

        VkImageMemoryBarrier between = imageBarrier(
            source, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                              0, 0, nullptr, 0, nullptr, 1, &between);
        VkImageCopy copy{};
        copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.extent = {w, h, 1};
        t->CmdCopyImage(cmd, source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        VkImageMemoryBarrier post[2] = {
            imageBarrier(source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                         VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT),
            imageBarrier(dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              0, 0, nullptr, 0, nullptr, 2, post);
        VkBufferMemoryBarrier inBar = bufferBarrier(npuBuf.buffer, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                              0, 0, nullptr, 1, &inBar, 0, nullptr);
        dst.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

        pairReady = false;
        if (vkp_submit_recorded(cmd) != 0) return -1;
        prevSlot = dstSlot;
        havePrev = true;
        double ms = 0;
        const int exec = runExec(&ms);
        if (exec != 1) {
            if (exec == 0) {
                failRuns++;
                if (failRuns >= 3) {
                    logf("NPU execution failed %u times; frame generation off", failRuns);
                    unavailable.store(true);
                }
            }
            return 0;
        }
        failRuns = 0;
        npuMs = ms;
        npuMsSum += ms;
        if (++npuRuns == 600) {
            logf("NPU %.2f ms average over %u frames", npuMsSum / 600.0, 600u);
            npuMsSum = 0; npuRuns = 0;
        }

        // The NPU wrote the flow and mask into the same shared buffer; decode into sampled textures.
        VkBufferMemoryBarrier outBar = bufferBarrier(npuBuf.buffer, VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
        VkImageMemoryBarrier decPre[2] = {
            imageBarrier(flowImg.image, flowImg.layout, VK_IMAGE_LAYOUT_GENERAL,
                         flowImg.layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_SHADER_READ_BIT,
                         VK_ACCESS_SHADER_WRITE_BIT),
            imageBarrier(weightsImg.image, weightsImg.layout, VK_IMAGE_LAYOUT_GENERAL,
                         weightsImg.layout == VK_IMAGE_LAYOUT_UNDEFINED ? 0 : VK_ACCESS_SHADER_READ_BIT,
                         VK_ACCESS_SHADER_WRITE_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              0, 0, nullptr, 1, &outBar, 2, decPre);
        flowImg.layout = VK_IMAGE_LAYOUT_GENERAL;
        weightsImg.layout = VK_IMAGE_LAYOUT_GENERAL;

        if (!decodeDsValid) {
            VkDescriptorBufferInfo flowBi{npuBuf.buffer, layout.out_offs[flowIdx], layout.out_bytes[flowIdx]};
            VkDescriptorBufferInfo maskBi{npuBuf.buffer, layout.out_offs[maskIdx], layout.out_bytes[maskIdx]};
            VkDescriptorImageInfo flowIi{VK_NULL_HANDLE, flowImg.view, VK_IMAGE_LAYOUT_GENERAL};
            VkDescriptorImageInfo wtIi{VK_NULL_HANDLE, weightsImg.view, VK_IMAGE_LAYOUT_GENERAL};
            VkWriteDescriptorSet dw[4]{};
            for (int i = 0; i < 4; i++) {
                dw[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
                dw[i].dstSet = decodeDs;
                dw[i].dstBinding = (uint32_t)i;
                dw[i].descriptorCount = 1;
            }
            dw[0].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; dw[0].pBufferInfo = &flowBi;
            dw[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; dw[1].pBufferInfo = &maskBi;
            dw[2].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE; dw[2].pImageInfo = &flowIi;
            dw[3].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE; dw[3].pImageInfo = &wtIi;
            t->UpdateDescriptorSets(dev, 4, dw, 0, nullptr);
            decodeDsValid = true;
        }
        t->CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pDecode);
        t->CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, plDecode, 0, 1, &decodeDs, 0, nullptr);
        struct { int w, h; float maskK; int pad; } decPc{(int)kGridW, (int)kGridH, 1.733f, 0};
        t->CmdPushConstants(cmd, plDecode, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof decPc, &decPc);
        t->CmdDispatch(cmd, (kGridW / 4 + 15) / 16, (kGridH + 7) / 8, 1);
        VkImageMemoryBarrier decPost[3] = {
            imageBarrier(flowImg.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
            imageBarrier(weightsImg.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
            imageBarrier(source, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                         VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT),
        };
        t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              0, 0, nullptr, 0, nullptr, 3, decPost);
        flowImg.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        weightsImg.layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        pairReady = true;
        pairPrevSlot = prevSlot ^ 1;
        pairSource = source;
        pairSourceView = curView;
        pairW = w; pairH = h;
        return 0;
    }

    int generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage target, VkImageView targetView,
                 uint32_t w, uint32_t h) {
        (void)target;
        if (!pairReady || w != pairW || h != pairH || count == 0 || g >= kMaxGens) return 0;
        if (!targetView) {
            restoreSourceGeneral(cmd, pairSource, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            pairReady = false;
            return 0;
        }
        VkDescriptorSet ds = warpDs[g];
        VkDescriptorImageInfo i0{sampler, hist[pairPrevSlot].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkDescriptorImageInfo i1{sampler, pairSourceView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkDescriptorImageInfo fl{sampler, flowImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkDescriptorImageInfo wt{sampler, weightsImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        VkDescriptorImageInfo out{VK_NULL_HANDLE, targetView, VK_IMAGE_LAYOUT_GENERAL};
        VkWriteDescriptorSet dw[5]{};
        for (int i = 0; i < 5; i++) {
            dw[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            dw[i].dstSet = ds;
            dw[i].dstBinding = (uint32_t)i;
            dw[i].descriptorCount = 1;
            dw[i].descriptorType = i < 4 ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        }
        dw[0].pImageInfo = &i0;
        dw[1].pImageInfo = &i1;
        dw[2].pImageInfo = &fl;
        dw[3].pImageInfo = &wt;
        dw[4].pImageInfo = &out;
        t->UpdateDescriptorSets(dev, 5, dw, 0, nullptr);
        t->CmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pWarp);
        t->CmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, plWarp, 0, 1, &ds, 0, nullptr);
        float phase = (float)(g + 1) / (float)(count + 1);
        struct { int outW, outH; float t; int pad; } pc{(int)w, (int)h, phase, 0};
        t->CmdPushConstants(cmd, plWarp, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof pc, &pc);
        t->CmdDispatch(cmd, (w + 15) / 16, (h + 7) / 8, 1);
        if (g + 1 >= count) {
            VkImageMemoryBarrier back = imageBarrier(pairSource, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                                     VK_IMAGE_LAYOUT_GENERAL, VK_ACCESS_SHADER_READ_BIT,
                                                     VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            t->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                  0, 0, nullptr, 0, nullptr, 1, &back);
            pairReady = false;
        }
        return 1;
    }
};

uint32_t planFor(Engine *e, uint32_t capacity) {
    if (!e || !e->prepared || !e->graphReady.load() || e->unavailable.load() || !e->havePrev ||
        !vkp_can_split_frame()) return 0;
    return capacity > kMaxGens ? kMaxGens : capacity;
}

}  // namespace

void timingAborted() {
    Engine *e = g_engine;
    if (!e) return;
    e->havePrev = false;
    e->pairReady = false;
    e->pairSource = VK_NULL_HANDLE;
    e->pairSourceView = VK_NULL_HANDLE;
    for (auto &h : e->hist) h.layout = VK_IMAGE_LAYOUT_UNDEFINED;
    e->flowImg.layout = VK_IMAGE_LAYOUT_UNDEFINED;
    e->weightsImg.layout = VK_IMAGE_LAYOUT_UNDEFINED;
}

void configure(const char *data_dir, const char *graph_path, const char *arch, bool system_runtime) {
    std::lock_guard<std::mutex> lock(g_config_mu);
    snprintf(g_config.dir, sizeof g_config.dir, "%s", data_dir ? data_dir : "");
    snprintf(g_config.graph, sizeof g_config.graph, "%s", graph_path ? graph_path : "");
    snprintf(g_config.arch, sizeof g_config.arch, "%s", arch ? arch : "");
    g_config.systemRuntime = system_runtime;
}

bool start(const VkTable *table, VkDevice dev, VkPhysicalDevice pd, VkQueue queue, uint32_t qfam) {
    stop();
    if (!table || !dev || !pd || !queue) return false;
    if (g_execHungAny.load()) {
        logf("a previous NPU execution stalled; restart DroidDeck to use it again");
        return false;
    }
    {
        std::lock_guard<std::mutex> lock(g_config_mu);
        if (!g_config.dir[0] || !g_config.graph[0]) {
            logf("no RIFE graph configured");
            return false;
        }
        if (access(g_config.graph, R_OK) != 0) {
            logf("RIFE graph is missing: %s", g_config.graph);
            return false;
        }
    }
    Engine *e = new Engine();
    e->t = table; e->dev = dev; e->pd = pd; e->queue = queue; e->qfam = qfam;
    table->GetPhysicalDeviceMemoryProperties(pd, &e->mp);
    if (!e->initVulkan()) {
        logf("Vulkan setup failed");
        e->releaseVulkan(false);
        delete e;
        return false;
    }
    e->started.store(true);
    if (!e->startExecWorker()) {
        logf("cannot start the NPU executor");
        e->releaseVulkan(false);
        delete e;
        return false;
    }
    if (!e->startWorker()) {
        logf("cannot start the RIFE loader");
        e->stopExecWorker();
        e->releaseVulkan(false);
        delete e;
        return false;
    }
    g_engine = e;
    return true;
}

void stop() {
    Engine *e = g_engine;
    if (!e) return;
    g_engine = nullptr;
    e->started.store(false);
    e->joinWorker();
    if (e->stopExecWorker()) {
        logf("NPU execution did not return; keeping its runtime until the app exits");
        return;
    }
    if (e->qnn) { wl_fsr4_qnn_multi_free(e->qnn); e->qnn = nullptr; }
    if (!e->releaseVulkan(true)) {
        logf("device wait failed; leaving NPU frame generation resources until device teardown");
        delete e;
        return;
    }
    delete e;
}

void deviceLost() {
    Engine *e = g_engine;
    if (!e) return;
    g_engine = nullptr;
    e->started.store(false);
    e->joinWorker();
    if (e->stopExecWorker()) {
        logf("NPU execution did not return; keeping its runtime until the app exits");
        return;
    }
    if (e->qnn) { wl_fsr4_qnn_multi_free(e->qnn); e->qnn = nullptr; }
    // Vulkan resources belong to the lost device; leave them for the device teardown.
    delete e;
}

bool capsOk() { return true; }
const char *capsReason() { return "NPU frame generation needs the RIFE model"; }
bool formatOk(VkFormat fmt) { return fmt == VK_FORMAT_R8G8B8A8_UNORM; }
bool unavailable() { return !g_engine || g_engine->unavailable.load(); }

bool configure(uint32_t multiplier, uint32_t target_fps, float refresh_hz) {
    (void)target_fps;
    if (!g_engine) return false;
    g_engine->multiplier = multiplier < 2 ? 2 : multiplier > kMaxGens + 1 ? kMaxGens + 1 : multiplier;
    g_engine->refresh = refresh_hz > 1.0f ? refresh_hz : 60.0f;
    return true;
}

bool prepare(uint32_t w, uint32_t h, VkFormat fmt) {
    return g_engine && g_engine->prepare(w, h, fmt);
}

uint32_t plan(uint32_t capacity) { return planFor(g_engine, capacity); }

int process(VkCommandBuffer cmd, VkImage source, VkImageView source_view, uint32_t w, uint32_t h,
            VkFormat fmt, uint64_t sequence, uint32_t gens) {
    (void)sequence;
    return g_engine ? g_engine->process(cmd, source, source_view, w, h, fmt, gens) : 0;
}

int generate(VkCommandBuffer cmd, uint32_t g, uint32_t count, VkImage img, VkImageView view,
             uint32_t w, uint32_t h) {
    return g_engine ? g_engine->generate(cmd, g, count, img, view, w, h) : 0;
}

void telemetry(float *accepted, float *source_rate, float *thermal) {
    *accepted = 0.0f; *source_rate = 0.0f; *thermal = -1.0f;
}

}  // namespace npufg
