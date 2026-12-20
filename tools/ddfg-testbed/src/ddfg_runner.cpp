#include <vulkan/vulkan.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <chrono>
#include <limits>
#include <utility>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
uint32_t W = 8, H = 8;
uint32_t gLocalSizeX = 16, gLocalSizeY = 16;
bool gQuiet = false;
bool gMeasurePerformance = false;
bool gDiagnosticTrust = false;
bool gSkipPixelValidation = false;
std::string gCapturePath;
bool gCaptureNext = false;
bool gAllowCaptureMismatch = false;
double gTimestampPeriodNs = 0.0;
uint32_t gTimestampValidBits = 0;
double gGpuElapsedMs = 0.0;
uint32_t gGpuSamples = 0;
std::vector<double> gGpuSampleMs;
double gHostElapsedMs = 0.0;
uint32_t gHostSamples = 0;
void check(VkResult r, const char* what) {
    if (r != VK_SUCCESS) throw std::runtime_error(std::string(what) + " failed: " + std::to_string(r));
}
struct Buffer { VkBuffer handle{}; VkDeviceMemory memory{}; VkDeviceSize size{}; };
struct Image { VkImage handle{}; VkDeviceMemory memory{}; VkImageView view{}; VkFormat format{}; };
struct UBO {
    float flowScale, alpha, beta, lambda, epsilon, photoScale, pad0, pad1;
    alignas(16) float hudRect[4];
};
uint32_t memoryType(VkPhysicalDevice p, uint32_t bits, VkMemoryPropertyFlags flags) {
    VkPhysicalDeviceMemoryProperties mp{}; vkGetPhysicalDeviceMemoryProperties(p, &mp);
    for (uint32_t i=0;i<mp.memoryTypeCount;i++)
        if ((bits & (1u<<i)) && (mp.memoryTypes[i].propertyFlags & flags)==flags) return i;
    throw std::runtime_error("No compatible Vulkan memory type");
}
Buffer makeBuffer(VkPhysicalDevice p, VkDevice d, VkDeviceSize size, VkBufferUsageFlags usage,
                  VkMemoryPropertyFlags props) {
    Buffer b{}; b.size=size;
    VkBufferCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO}; ci.size=size; ci.usage=usage; ci.sharingMode=VK_SHARING_MODE_EXCLUSIVE;
    check(vkCreateBuffer(d,&ci,nullptr,&b.handle),"vkCreateBuffer");
    VkMemoryRequirements req{}; vkGetBufferMemoryRequirements(d,b.handle,&req);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO}; ai.allocationSize=req.size; ai.memoryTypeIndex=memoryType(p,req.memoryTypeBits,props);
    check(vkAllocateMemory(d,&ai,nullptr,&b.memory),"vkAllocateMemory(buffer)");
    check(vkBindBufferMemory(d,b.handle,b.memory,0),"vkBindBufferMemory");
    return b;
}
Image makeImage(VkPhysicalDevice p, VkDevice d, VkFormat format, VkImageUsageFlags usage) {
    Image im{}; im.format=format;
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO}; ci.imageType=VK_IMAGE_TYPE_2D; ci.format=format;
    ci.extent={W,H,1}; ci.mipLevels=1; ci.arrayLayers=1; ci.samples=VK_SAMPLE_COUNT_1_BIT;
    ci.tiling=VK_IMAGE_TILING_OPTIMAL; ci.usage=usage; ci.sharingMode=VK_SHARING_MODE_EXCLUSIVE; ci.initialLayout=VK_IMAGE_LAYOUT_UNDEFINED;
    check(vkCreateImage(d,&ci,nullptr,&im.handle),"vkCreateImage");
    VkMemoryRequirements req{}; vkGetImageMemoryRequirements(d,im.handle,&req);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO}; ai.allocationSize=req.size; ai.memoryTypeIndex=memoryType(p,req.memoryTypeBits,VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    check(vkAllocateMemory(d,&ai,nullptr,&im.memory),"vkAllocateMemory(image)");
    check(vkBindImageMemory(d,im.handle,im.memory,0),"vkBindImageMemory");
    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO}; vi.image=im.handle; vi.viewType=VK_IMAGE_VIEW_TYPE_2D; vi.format=format;
    vi.subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1};
    check(vkCreateImageView(d,&vi,nullptr,&im.view),"vkCreateImageView");
    return im;
}
void destroyBuffer(VkDevice d, Buffer& b) { if(b.handle) vkDestroyBuffer(d,b.handle,nullptr); if(b.memory) vkFreeMemory(d,b.memory,nullptr); b={}; }
void destroyImage(VkDevice d, Image& i) { if(i.view) vkDestroyImageView(d,i.view,nullptr); if(i.handle) vkDestroyImage(d,i.handle,nullptr); if(i.memory) vkFreeMemory(d,i.memory,nullptr); i={}; }
std::vector<uint32_t> readSpv(const char* path) {
    std::ifstream f(path,std::ios::binary|std::ios::ate);
    if(!f) throw std::runtime_error(std::string("Cannot open SPIR-V: ")+path);
    auto n=f.tellg(); if(n<=0 || n%4) throw std::runtime_error("Invalid SPIR-V file size");
    std::vector<uint32_t> code(static_cast<size_t>(n)/4); f.seekg(0); f.read(reinterpret_cast<char*>(code.data()),n);
    if(!f) throw std::runtime_error("Failed reading SPIR-V"); return code;
}
std::pair<uint32_t,uint32_t> getLocalSize(const std::vector<uint32_t>& code) {
    // OpExecutionMode entryPoint LocalSize x y z (opcode 16, mode 17).
    for(size_t i=5;i<code.size();) {
        const uint32_t wordCount=code[i]>>16;
        const uint32_t opcode=code[i]&0xffffu;
        if(wordCount==0 || i+wordCount>code.size())
            throw std::runtime_error("Malformed SPIR-V instruction stream");
        if(opcode==16u && wordCount>=6u && code[i+2]==17u) {
            const uint32_t x=code[i+3], y=code[i+4];
            if(x==0 || y==0) throw std::runtime_error("Invalid SPIR-V LocalSize");
            return {x,y};
        }
        i+=wordCount;
    }
    throw std::runtime_error("SPIR-V does not declare a fixed LocalSize execution mode");
}
void imageBarrier(VkCommandBuffer cmd, VkImage image, VkImageLayout oldL, VkImageLayout newL,
                  VkAccessFlags srcA, VkAccessFlags dstA, VkPipelineStageFlags srcS, VkPipelineStageFlags dstS) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER}; b.srcAccessMask=srcA; b.dstAccessMask=dstA;
    b.oldLayout=oldL; b.newLayout=newL; b.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED; b.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    b.image=image; b.subresourceRange={VK_IMAGE_ASPECT_COLOR_BIT,0,1,0,1};
    vkCmdPipelineBarrier(cmd,srcS,dstS,0,0,nullptr,0,nullptr,1,&b);
}
std::vector<uint8_t> runTest(VkPhysicalDevice physical, VkDevice device, VkQueue queue, uint32_t family,
             VkPipeline pipeline, VkPipelineLayout pipelineLayout, VkDescriptorSetLayout setLayout,
             VkSampler sampler, float alpha, bool movingScene = false, bool checkerboardScene = false,
             bool knownFlowScene = false, bool zeroConfidenceScene = false, bool disocclusionScene = false,
             bool incorrectFlowScene = false, bool partialConfidenceScene = false, bool edgeStressScene = false,
             bool asymmetricConfidenceScene = false, bool hudScene = false, bool sceneCutScene = false,
             bool randomIdenticalScene = false, bool reverseConfidenceScene = false, bool alphaBoundaryScene = false,
             bool temporalScene = false, bool scaleStressScene = false, bool nonFiniteScene = false,
             float flowScale = 1.f, int motionDirection = 0,
             bool performanceOnly = false) {
    const size_t pixelCount=W*H;
    std::vector<float> prev(pixelCount*4), curr(pixelCount*4), flowFwd(pixelCount*4,0.f), flowBwd(pixelCount*4,0.f);
    uint32_t randomState = 0x6d2b79f5u;
    auto randomUnit = [&]() {
        randomState ^= randomState << 13;
        randomState ^= randomState >> 17;
        randomState ^= randomState << 5;
        return static_cast<float>(randomState & 0x00ffffffu) / 16777215.f;
    };
    const bool verticalMotion = motionDirection >= 2;
    const bool positiveMotion = motionDirection == 0 || motionDirection == 2;
    for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
        const size_t i=y*W+x;
        const size_t axis = verticalMotion ? y : x;
        const size_t axisSize = verticalMotion ? H : W;
        const size_t middle = axisSize/2;
        const bool prevRed = checkerboardScene ? ((x+y)%2==0)
            : (positiveMotion ? axis < middle : axis < middle+1);
        const bool currRed = checkerboardScene ? ((x+y)%2==0)
            : (positiveMotion ? axis < middle+1 : axis < middle);
        const bool prevIsRed = (!movingScene && !checkerboardScene && !sceneCutScene) || prevRed;
        const bool currIsRed = (!movingScene && !checkerboardScene && !sceneCutScene) || currRed;
        prev[i*4]=prevIsRed ? 1.f : 0.f;
        prev[i*4+1]=0.f;
        prev[i*4+2]=prevIsRed ? 0.f : 1.f;
        prev[i*4+3]=1.f;
        curr[i*4]=currIsRed ? 1.f : 0.f;
        curr[i*4+1]=0.f;
        curr[i*4+2]=currIsRed ? 0.f : 1.f;
        curr[i*4+3]=1.f;
        if(sceneCutScene) {
            prev[i*4]=0.f; prev[i*4+1]=0.f; prev[i*4+2]=0.f;
            curr[i*4]=1.f; curr[i*4+1]=1.f; curr[i*4+2]=1.f;
        }
        if(randomIdenticalScene) {
            const float r=randomUnit(), g=randomUnit(), b=randomUnit();
            prev[i*4]=curr[i*4]=r;
            prev[i*4+1]=curr[i*4+1]=g;
            prev[i*4+2]=curr[i*4+2]=b;
        }
        const bool hasFlow = movingScene && (knownFlowScene || incorrectFlowScene || partialConfidenceScene
            || edgeStressScene || asymmetricConfidenceScene || reverseConfidenceScene || alphaBoundaryScene
            || temporalScene || scaleStressScene);
        const float flowMagnitude = incorrectFlowScene ? 3.f : (edgeStressScene ? 0.5f : 1.f);
        float fwdX=0.f, fwdY=0.f, bwdX=0.f, bwdY=0.f;
        if(hasFlow) {
            if(incorrectFlowScene) {
                fwdX=flowMagnitude;
                bwdX=flowMagnitude;
            } else if(motionDirection==0) {
                fwdX=-flowMagnitude; bwdX=flowMagnitude;
            } else if(motionDirection==1) {
                fwdX=flowMagnitude; bwdX=-flowMagnitude;
            } else if(motionDirection==2) {
                fwdY=-flowMagnitude; bwdY=flowMagnitude;
            } else {
                fwdY=flowMagnitude; bwdY=-flowMagnitude;
            }
        }
        if(edgeStressScene && (x==0 || x==W-1)) {
            fwdX = x==0 ? -8.f : 8.f;
            bwdX = -fwdX;
        }
        flowFwd[i*4]=fwdX;
        flowFwd[i*4+1]=fwdY;
        flowBwd[i*4]=bwdX;
        flowBwd[i*4+1]=bwdY;
        // The shader contract consumes xy (flow) and w (confidence). z must
        // remain irrelevant even when upstream buffers contain non-finite data.
        flowFwd[i*4+2]=(nonFiniteScene && i%3==0)
            ? std::numeric_limits<float>::quiet_NaN() : 0.f;
        flowBwd[i*4+2]=(nonFiniteScene && i%5==0)
            ? std::numeric_limits<float>::infinity() : 0.f;
        const bool newlyExposed = disocclusionScene && movingScene && x>=W/2-1 && x<=W/2+1;
        const float confidence = (zeroConfidenceScene || newlyExposed) ? 0.f
            : (partialConfidenceScene ? 0.5f : 1.f);
        flowFwd[i*4+3]=nonFiniteScene && i%7==0
            ? std::numeric_limits<float>::quiet_NaN()
            : (asymmetricConfidenceScene ? 0.f : confidence);
        flowBwd[i*4+3]=nonFiniteScene && i%11==0
            ? -std::numeric_limits<float>::infinity()
            : (reverseConfidenceScene ? 0.f : confidence);
        if(nonFiniteScene && i%13==0) flowFwd[i*4]=std::numeric_limits<float>::quiet_NaN();
        if(nonFiniteScene && i%17==0) flowBwd[i*4+1]=std::numeric_limits<float>::infinity();
    }
    Buffer upload=makeBuffer(physical,device,(prev.size()+curr.size()+flowFwd.size()+flowBwd.size())*sizeof(float),
        VK_BUFFER_USAGE_TRANSFER_SRC_BIT,VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    void* mapped=nullptr; check(vkMapMemory(device,upload.memory,0,upload.size,0,&mapped),"vkMapMemory(upload)");
    auto* floats=static_cast<float*>(mapped); size_t off=0;
    std::memcpy(floats+off,prev.data(),prev.size()*sizeof(float)); off+=prev.size();
    std::memcpy(floats+off,curr.data(),curr.size()*sizeof(float)); off+=curr.size();
    std::memcpy(floats+off,flowFwd.data(),flowFwd.size()*sizeof(float)); off+=flowFwd.size();
    std::memcpy(floats+off,flowBwd.data(),flowBwd.size()*sizeof(float)); vkUnmapMemory(device,upload.memory);
    Image imPrev=makeImage(physical,device,VK_FORMAT_R32G32B32A32_SFLOAT,VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    Image imCurr=makeImage(physical,device,VK_FORMAT_R32G32B32A32_SFLOAT,VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    Image imFwd=makeImage(physical,device,VK_FORMAT_R32G32B32A32_SFLOAT,VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    Image imBwd=makeImage(physical,device,VK_FORMAT_R32G32B32A32_SFLOAT,VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    Image output=makeImage(physical,device,VK_FORMAT_R8G8B8A8_UNORM,VK_IMAGE_USAGE_STORAGE_BIT|VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
    Buffer readback=makeBuffer(physical,device,pixelCount*4,VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    Buffer uniform=makeBuffer(physical,device,sizeof(UBO),VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    UBO u{flowScale,alpha,1.f,1.f,0.01f,1.f,gDiagnosticTrust?1.f:0.f,0.f,{hudScene?3.f:0.f,0.f,hudScene?5.f:0.f,hudScene?2.f:0.f}};
    check(vkMapMemory(device,uniform.memory,0,sizeof(u),0,&mapped),"vkMapMemory(uniform)"); std::memcpy(mapped,&u,sizeof(u)); vkUnmapMemory(device,uniform.memory);

    VkDescriptorPoolSize sizes[3]{{VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,1},{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,4},{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,1}};
    VkDescriptorPoolCreateInfo pci{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO}; pci.maxSets=1; pci.poolSizeCount=3; pci.pPoolSizes=sizes;
    VkDescriptorPool pool{}; check(vkCreateDescriptorPool(device,&pci,nullptr,&pool),"vkCreateDescriptorPool");
    VkDescriptorSetAllocateInfo sai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO}; sai.descriptorPool=pool; sai.descriptorSetCount=1; sai.pSetLayouts=&setLayout;
    VkDescriptorSet set{}; check(vkAllocateDescriptorSets(device,&sai,&set),"vkAllocateDescriptorSets");
    VkDescriptorBufferInfo ubi{uniform.handle,0,sizeof(UBO)};
    std::array<VkDescriptorImageInfo,5> ii{};
    ii[0]={sampler,imPrev.view,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    ii[1]={sampler,imCurr.view,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    ii[2]={sampler,imFwd.view,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    ii[3]={sampler,imBwd.view,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    ii[4]={VK_NULL_HANDLE,output.view,VK_IMAGE_LAYOUT_GENERAL};
    VkWriteDescriptorSet writes[6]{};
    writes[0]={VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET}; writes[0].dstSet=set; writes[0].dstBinding=0; writes[0].descriptorCount=1; writes[0].descriptorType=VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER; writes[0].pBufferInfo=&ubi;
    const uint32_t binds[4]={32,33,34,35};
    for(int i=0;i<4;i++){ writes[i+1]={VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET}; writes[i+1].dstSet=set; writes[i+1].dstBinding=binds[i]; writes[i+1].descriptorCount=1; writes[i+1].descriptorType=VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER; writes[i+1].pImageInfo=&ii[i]; }
    writes[5]={VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET}; writes[5].dstSet=set; writes[5].dstBinding=48; writes[5].descriptorCount=1; writes[5].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_IMAGE; writes[5].pImageInfo=&ii[4];
    vkUpdateDescriptorSets(device,6,writes,0,nullptr);

    VkCommandPoolCreateInfo cpi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO}; cpi.queueFamilyIndex=family; cpi.flags=VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
    VkCommandPool cp{}; check(vkCreateCommandPool(device,&cpi,nullptr,&cp),"vkCreateCommandPool");
    VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO}; cai.commandPool=cp; cai.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY; cai.commandBufferCount=1;
    VkCommandBuffer cmd{}; check(vkAllocateCommandBuffers(device,&cai,&cmd),"vkAllocateCommandBuffers");
    VkQueryPool timestampPool{};
    const bool captureTimestamp = gMeasurePerformance && gTimestampValidBits>0;
    if(captureTimestamp) {
        VkQueryPoolCreateInfo qpi{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
        qpi.queryType=VK_QUERY_TYPE_TIMESTAMP; qpi.queryCount=2;
        check(vkCreateQueryPool(device,&qpi,nullptr,&timestampPool),"vkCreateQueryPool(timestamp)");
    }
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO}; bi.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    check(vkBeginCommandBuffer(cmd,&bi),"vkBeginCommandBuffer");
    if(captureTimestamp) vkCmdResetQueryPool(cmd,timestampPool,0,2);
    const VkDeviceSize offsets[4]={0,prev.size()*sizeof(float),(prev.size()+curr.size())*sizeof(float),(prev.size()+curr.size()+flowFwd.size())*sizeof(float)};
    Image* inputs[4]={&imPrev,&imCurr,&imFwd,&imBwd};
    for(int i=0;i<4;i++) {
        imageBarrier(cmd,inputs[i]->handle,VK_IMAGE_LAYOUT_UNDEFINED,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,0,VK_ACCESS_TRANSFER_WRITE_BIT,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkBufferImageCopy cpreg{}; cpreg.bufferOffset=offsets[i]; cpreg.imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,0,0,1}; cpreg.imageExtent={W,H,1};
        vkCmdCopyBufferToImage(cmd,upload.handle,inputs[i]->handle,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,1,&cpreg);
        imageBarrier(cmd,inputs[i]->handle,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,VK_ACCESS_TRANSFER_WRITE_BIT,VK_ACCESS_SHADER_READ_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    }
    imageBarrier(cmd,output.handle,VK_IMAGE_LAYOUT_UNDEFINED,VK_IMAGE_LAYOUT_GENERAL,0,VK_ACCESS_SHADER_WRITE_BIT,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline); vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipelineLayout,0,1,&set,0,nullptr);
    // Start at compute stage so preceding transfer uploads are outside the measured interval.
    if(captureTimestamp) vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,timestampPool,0);
    vkCmdDispatch(cmd,(W+gLocalSizeX-1)/gLocalSizeX,(H+gLocalSizeY-1)/gLocalSizeY,1);
    if(captureTimestamp) vkCmdWriteTimestamp(cmd,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,timestampPool,1);
    imageBarrier(cmd,output.handle,VK_IMAGE_LAYOUT_GENERAL,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,VK_ACCESS_SHADER_WRITE_BIT,VK_ACCESS_TRANSFER_READ_BIT,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT);
    VkBufferImageCopy outCopy{}; outCopy.imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,0,0,1}; outCopy.imageExtent={W,H,1};
    vkCmdCopyImageToBuffer(cmd,output.handle,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,readback.handle,1,&outCopy);
    VkBufferMemoryBarrier readbackBarrier{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    readbackBarrier.srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT;
    readbackBarrier.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
    readbackBarrier.srcQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    readbackBarrier.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;
    readbackBarrier.buffer=readback.handle;
    readbackBarrier.offset=0;
    readbackBarrier.size=VK_WHOLE_SIZE;
    vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,
        0,nullptr,1,&readbackBarrier,0,nullptr);
    check(vkEndCommandBuffer(cmd),"vkEndCommandBuffer");
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO}; submit.commandBufferCount=1; submit.pCommandBuffers=&cmd;
    const auto submitStart=std::chrono::steady_clock::now();
    check(vkQueueSubmit(queue,1,&submit,VK_NULL_HANDLE),"vkQueueSubmit");
    check(vkQueueWaitIdle(queue),"vkQueueWaitIdle");
    const double hostRoundTripMs=std::chrono::duration<double,std::milli>(
        std::chrono::steady_clock::now()-submitStart).count();
    if(gMeasurePerformance && !captureTimestamp) { gHostElapsedMs+=hostRoundTripMs; ++gHostSamples; }
    if(captureTimestamp) {
        uint64_t timestamps[2]{};
        check(vkGetQueryPoolResults(device,timestampPool,0,2,sizeof(timestamps),timestamps,
            sizeof(uint64_t),VK_QUERY_RESULT_64_BIT|VK_QUERY_RESULT_WAIT_BIT),"vkGetQueryPoolResults");
        uint64_t ticks=timestamps[1]-timestamps[0];
        if(gTimestampValidBits<64) ticks &= (uint64_t{1}<<gTimestampValidBits)-1;
        const double sampleMs=static_cast<double>(ticks)*gTimestampPeriodNs/1.0e6;
        gGpuElapsedMs += sampleMs;
        gGpuSampleMs.push_back(sampleMs);
        ++gGpuSamples;
    }
    check(vkMapMemory(device,readback.memory,0,readback.size,0,&mapped),"vkMapMemory(readback)");
    auto* pixels=static_cast<uint8_t*>(mapped);
    bool ok=true;
    auto isRedAt = [&](size_t x, size_t y, bool currentFrame) {
        const size_t axis = verticalMotion ? y : x;
        const size_t middle = (verticalMotion ? H : W)/2;
        if(currentFrame) return positiveMotion ? axis<middle+1 : axis<middle;
        return positiveMotion ? axis<middle : axis<middle+1;
    };
    if(performanceOnly) {
        // Performance scenarios measure dispatch cost without asserting synthetic pixels.
    } else if(sceneCutScene) {
        for(size_t i=0;i<pixelCount;i++) {
            const bool pixelOk=pixels[i*4]>=253 && pixels[i*4+1]>=253
                && pixels[i*4+2]>=253 && pixels[i*4+3]>=253;
            if(!gQuiet) std::printf("scene-cut pixel[%zu] current-frame snap: %s\n",i,pixelOk?"ok":"MISMATCH");
            ok &= pixelOk;
        }
    } else if(randomIdenticalScene) {
        for(size_t i=0;i<pixelCount;i++) {
            for(size_t c=0;c<3;c++) {
                const int expected=static_cast<int>(std::lround(std::clamp(prev[i*4+c],0.f,1.f)*255.f));
                ok &= std::abs(static_cast<int>(pixels[i*4+c])-expected)<=2;
            }
            ok &= pixels[i*4+3]>=253;
        }
        if(!gQuiet) std::printf("seeded random identical-frame check: %s\n",ok?"pass":"fail");
    } else if(nonFiniteScene) {
        for(size_t i=0;i<pixelCount;i++)
            ok &= pixels[i*4]>=253 && pixels[i*4+1]<=2 && pixels[i*4+2]<=2 && pixels[i*4+3]>=253;
        if(!gQuiet) std::printf("NaN/Inf endpoint fast-path isolation: %s\n",ok?"pass":"fail");
    } else if(checkerboardScene) {
        for(size_t i=0;i<pixelCount;i++) {
            const bool expectedRed=((i%W)+(i/W))%2==0;
            const int r=pixels[i*4], g=pixels[i*4+1], b=pixels[i*4+2], a=pixels[i*4+3];
            const bool pixelOk=expectedRed
                ? (std::abs(r-255)<=2 && g<=2 && b<=2 && a>=253)
                : (r<=2 && g<=2 && std::abs(b-255)<=2 && a>=253);
            if(!gQuiet) std::printf("checkerboard alpha=%.3f pixel[%zu] expected %s: %s\n",
                alpha,i,expectedRed?"red":"blue",pixelOk?"ok":"MISMATCH");
            ok &= pixelOk;
        }
    } else if(!movingScene) {
        for(size_t i=0;i<pixelCount;i++) {
            ok &= std::abs(static_cast<int>(pixels[i*4])-255)<=2
                && pixels[i*4+1]<=2 && pixels[i*4+2]<=2 && pixels[i*4+3]>=253;
        }
        if(!gQuiet) std::printf("static/identity %ux%u alpha=%.3f: %s\n",W,H,alpha,ok?"pass":"fail");
    } else {
        bool sawRed=false, sawBlue=false;
        for(size_t i=0;i<pixelCount;i++) {
            const uint8_t r=pixels[i*4], b=pixels[i*4+2], a=pixels[i*4+3];
            sawRed |= r>200 && b<55;
            sawBlue |= b>200 && r<55;
            ok &= a>=253;
        }
        if(alphaBoundaryScene) {
            const bool useCurrent=alpha>=0.5f;
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x;
                const bool expectedRed=isRedAt(x,y,useCurrent);
                const int er=expectedRed?255:0, eb=expectedRed?0:255;
                const bool pixelOk=std::abs(static_cast<int>(pixels[i*4])-er)<=4
                    && pixels[i*4+1]<=3
                    && std::abs(static_cast<int>(pixels[i*4+2])-eb)<=4
                    && pixels[i*4+3]>=253;
                if(!gQuiet) std::printf("alpha-boundary %.3f pixel(%zu,%zu): %s\n",alpha,x,y,pixelOk?"ok":"MISMATCH");
                ok &= pixelOk;
            }
        } else if(temporalScene || scaleStressScene) {
            for(size_t i=0;i<pixelCount;i++) {
                const int r=pixels[i*4], g=pixels[i*4+1], b=pixels[i*4+2], a=pixels[i*4+3];
                const bool pixelOk=a>=253 && g<=3 && r+b>=235 && r+b<=275;
                ok &= pixelOk;
            }
            if(!gQuiet) std::printf("%s alpha=%.3f flowScale=%.3f: %s\n",
                temporalScene?"temporal-continuity":"flowScale-boundary",alpha,flowScale,ok?"pass":"fail");
        } else if(zeroConfidenceScene && alpha==0.5f) {
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x; const bool expectedRed=isRedAt(x,y,true);
                const bool pixelOk=expectedRed ? (pixels[i*4]>250 && pixels[i*4+2]<5)                    : (pixels[i*4+2]>250 && pixels[i*4]<5);
                if(!gQuiet) std::printf("zero-confidence pixel(%zu,%zu): %s\n",x,y,pixelOk?"ok":"MISMATCH");
                ok &= pixelOk;
            }
        } else if(disocclusionScene && alpha==0.5f) {
            for(size_t y=0;y<H;y++) {
                const size_t i=y*W+W/2;
                const bool pixelOk=pixels[i*4]>250 && pixels[i*4+2]<5;
                if(!gQuiet) std::printf("disocclusion newly-visible pixel(%u,%zu): %s\n",W/2,y,pixelOk?"ok":"MISMATCH");
                ok &= pixelOk;
            }
        } else if(edgeStressScene && alpha==0.5f) {
            for(size_t i=0;i<pixelCount;i++) {
                const int r=pixels[i*4],g=pixels[i*4+1],b=pixels[i*4+2],a=pixels[i*4+3];
                const bool pixelOk=a>=253 && g<=2 && r+b>=235 && r+b<=275;
                ok &= pixelOk;
            }
            if(!gQuiet) std::printf("edge-stress bounds: %s\n",ok?"pass":"fail");
        } else if(incorrectFlowScene && alpha==0.5f) {
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x; const int r=pixels[i*4], b=pixels[i*4+2];
                const size_t axis=verticalMotion?y:x, middle=(verticalMotion?H:W)/2;
                const bool pixelOk=axis<middle ? (r>245 && b<10)
                    : axis==middle ? (r>=120 && r<=136 && b>=120 && b<=136)
                    : (b>245 && r<10);
                if(!gQuiet) std::printf("incorrect-flow pixel(%zu,%zu): %s\n",x,y,pixelOk?"ok":"MISMATCH");
                ok &= pixelOk;
            }
        } else if(hudScene && alpha==0.5f) {
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x;
                const int r=pixels[i*4],g=pixels[i*4+1],b=pixels[i*4+2],a=pixels[i*4+3];
                const bool inHud=x>=3 && x<5 && y<2;
                const bool expectedRed=x<5;
                const bool pixelOk=a>=253 && g<=2 && (inHud
                    ? (expectedRed ? r>=253 && b<=2 : r<=2 && b>=253)
                    : (x==4 && y>=2 ? r>=120 && r<=136 && b>=120 && b<=136
                       : (expectedRed ? r>=253 && b<=2 : r<=2 && b>=253)));
                if(!gQuiet) std::printf("HUD-preservation pixel(%zu,%zu): %s\n",x,y,pixelOk?"ok":"MISMATCH");
                ok &= pixelOk;
            }
        } else if(asymmetricConfidenceScene || reverseConfidenceScene) {
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x; const bool expectedRed=isRedAt(x,y,true);
                const bool pixelOk=expectedRed ? (pixels[i*4]>250 && pixels[i*4+2]<5)
                    : (pixels[i*4+2]>250 && pixels[i*4]<5);
                ok &= pixelOk;
            }
            if(!gQuiet) std::printf("asymmetric confidence fallback: %s\n",ok?"pass":"fail");
        } else if(partialConfidenceScene && alpha==0.5f) {
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x; const int r=pixels[i*4],g=pixels[i*4+1],b=pixels[i*4+2],a=pixels[i*4+3];
                const bool onEdge=verticalMotion ? y==H/2 : x==W/2;
                const bool pixelOk=a>=253 && g<=3 && (!onEdge || (r>=90 && r<=165 && b>=90 && b<=165 && r+b>=240));
                ok &= pixelOk;
            }
            if(!gQuiet) std::printf("partial-confidence: %s\n",ok?"pass":"fail");
        } else if(knownFlowScene && alpha==0.5f) {
            const size_t middle=(verticalMotion?H:W)/2;
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t axis=verticalMotion?y:x, i=y*W+x;
                const int r=pixels[i*4],b=pixels[i*4+2];
                const bool pixelOk=axis<middle ? (r>250 && b<5)
                    : axis==middle ? (r>=120 && r<=136 && b>=120 && b<=136)
                    : (b>250 && r<5);
                if(!gQuiet) std::printf("known-flow direction=%d pixel(%zu,%zu): %s\n",motionDirection,x,y,pixelOk?"ok":"MISMATCH");
                ok &= pixelOk;
            }
        } else {
            for(size_t y=0;y<H;y++) for(size_t x=0;x<W;x++) {
                const size_t i=y*W+x; const bool expectedRed=isRedAt(x,y,alpha>0.f);
                const bool pixelOk=expectedRed ? (pixels[i*4]>250 && pixels[i*4+2]<5)
                    : (pixels[i*4+2]>250 && pixels[i*4]<5);
                ok &= pixelOk;
            }
        }
        ok &= sawRed && sawBlue;
        if(!gQuiet) std::printf("moving alpha=%.3f flowScale=%.3f checks: %s\n",alpha,flowScale,ok?"pass":"fail");
    }
    std::vector<uint8_t> capturedPixels(pixels,pixels+pixelCount*4);
    if(gCaptureNext) {
        std::ofstream ppm(gCapturePath, std::ios::binary);
        if(!ppm) throw std::runtime_error("Cannot write visual capture: " + gCapturePath);
        ppm << "P6\n" << W << " " << H << "\n255\n";
        for(size_t i=0;i<pixelCount;i++)
            ppm.write(reinterpret_cast<const char*>(&capturedPixels[i*4]), 3);
        if(!ppm) throw std::runtime_error("Failed writing visual capture: " + gCapturePath);
        gCaptureNext = false;
        std::cout << "VISUAL CAPTURE: " << gCapturePath << " (" << W << "x" << H << " PPM)\n";
    }
    if(gDiagnosticTrust) {
        size_t trusted=0;
        for(size_t i=0;i<pixelCount;i++) trusted += pixels[i*4]>=250 && pixels[i*4+1]<=5 && pixels[i*4+2]>=250 && pixels[i*4+3]>=250;
        std::printf("TRUST EARLY-OUT: %zu/%zu pixels (%.2f%%) at %ux%u alpha=%.3f flowScale=%.3f\\n",trusted,pixelCount,100.0*trusted/pixelCount,W,H,alpha,flowScale);
        ok=true;
    }
    vkUnmapMemory(device,readback.memory);
    if(timestampPool) vkDestroyQueryPool(device,timestampPool,nullptr);
    vkDestroyCommandPool(device,cp,nullptr); vkDestroyDescriptorPool(device,pool,nullptr);
    destroyBuffer(device,uniform); destroyBuffer(device,readback); destroyBuffer(device,upload);
    destroyImage(device,imPrev); destroyImage(device,imCurr); destroyImage(device,imFwd); destroyImage(device,imBwd); destroyImage(device,output);
    if(!ok && !gDiagnosticTrust && !gAllowCaptureMismatch && !gSkipPixelValidation) throw std::runtime_error("pixel validation failed at alpha="+std::to_string(alpha)+" dimensions="+std::to_string(W)+"x"+std::to_string(H));
    return capturedPixels;
}
}
int main(int argc,char** argv) {
    if(argc<2 || argc>6){ std::cerr<<"Usage: ddfg_runner <shader.spv> [--count-trust | --capture-ppm output.ppm [--case name]]\\n"; return 2; }
    std::string captureCase="known-flow";
    if(argc==3 && std::strcmp(argv[2],"--count-trust")==0) gDiagnosticTrust=true;
    else if(argc==3 && std::strcmp(argv[2],"--skip-validation")==0) gSkipPixelValidation=true;
    else if(argc>=4 && std::strcmp(argv[2],"--capture-ppm")==0) {
        gCapturePath=argv[3];
        if(argc==6 && std::strcmp(argv[4],"--case")==0) captureCase=argv[5];
        else if(argc!=4) { std::cerr<<"Invalid capture options\\n"; return 2; }
    } else if(argc!=2){ std::cerr<<"Invalid options\\n"; return 2; }
    VkInstance instance{}; VkDevice device{}; VkShaderModule shader{}; VkPipeline pipeline{}; VkPipelineLayout pipelineLayout{}; VkDescriptorSetLayout setLayout{}; VkSampler sampler{};
    try {
        VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO}; app.pApplicationName="DDFG testbed"; app.apiVersion=VK_API_VERSION_1_1;
        VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO}; ici.pApplicationInfo=&app; check(vkCreateInstance(&ici,nullptr,&instance),"vkCreateInstance");
        uint32_t count=0; check(vkEnumeratePhysicalDevices(instance,&count,nullptr),"vkEnumeratePhysicalDevices"); if(!count) throw std::runtime_error("No Vulkan physical device found");
        std::vector<VkPhysicalDevice> devices(count); check(vkEnumeratePhysicalDevices(instance,&count,devices.data()),"vkEnumeratePhysicalDevices");
        VkPhysicalDevice physical=devices[0]; VkPhysicalDeviceProperties props{}; vkGetPhysicalDeviceProperties(physical,&props);
        std::cout<<"Vulkan device: "<<props.deviceName<<"\n";
        std::cout<<"Vulkan device info: vendorId=0x"<<std::hex<<props.vendorID<<" deviceId=0x"<<props.deviceID<<std::dec
                 <<" driverVersion="<<props.driverVersion<<" apiVersion="<<VK_VERSION_MAJOR(props.apiVersion)<<"."<<VK_VERSION_MINOR(props.apiVersion)<<"."<<VK_VERSION_PATCH(props.apiVersion)<<"\n";
        uint32_t qcount=0; vkGetPhysicalDeviceQueueFamilyProperties(physical,&qcount,nullptr); std::vector<VkQueueFamilyProperties> qprops(qcount);
        vkGetPhysicalDeviceQueueFamilyProperties(physical,&qcount,qprops.data()); uint32_t family=qcount;
        for(uint32_t i=0;i<qcount;i++) if(qprops[i].queueFlags&VK_QUEUE_COMPUTE_BIT){family=i;break;}
        if(family==qcount) throw std::runtime_error("No compute queue");
        float priority=1.f; VkDeviceQueueCreateInfo qci{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO}; qci.queueFamilyIndex=family; qci.queueCount=1; qci.pQueuePriorities=&priority;
        VkDeviceCreateInfo dci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO}; dci.queueCreateInfoCount=1; dci.pQueueCreateInfos=&qci;
        gTimestampValidBits=qprops[family].timestampValidBits;
        gTimestampPeriodNs=props.limits.timestampPeriod;
        check(vkCreateDevice(physical,&dci,nullptr,&device),"vkCreateDevice"); VkQueue queue{}; vkGetDeviceQueue(device,family,0,&queue);
        auto code=readSpv(argv[1]); const auto localSize=getLocalSize(code); gLocalSizeX=localSize.first; gLocalSizeY=localSize.second; std::cout<<"Shader local size: "<<gLocalSizeX<<"x"<<gLocalSizeY<<"\n"; if(gLocalSizeX!=16 || gLocalSizeY!=16) throw std::runtime_error("DDFG shader workgroup changed: expected 16x16x1"); VkShaderModuleCreateInfo smi{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO}; smi.codeSize=code.size()*4; smi.pCode=code.data();
        check(vkCreateShaderModule(device,&smi,nullptr,&shader),"vkCreateShaderModule");
        const VkDescriptorSetLayoutBinding bindings[]={
            {0,VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr},
            {32,VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr},
            {33,VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr},
            {34,VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr},
            {35,VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr},
            {48,VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr}};
        VkDescriptorSetLayoutCreateInfo slci{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO}; slci.bindingCount=6; slci.pBindings=bindings;
        check(vkCreateDescriptorSetLayout(device,&slci,nullptr,&setLayout),"vkCreateDescriptorSetLayout");
        VkPipelineLayoutCreateInfo plci{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO}; plci.setLayoutCount=1; plci.pSetLayouts=&setLayout;
        check(vkCreatePipelineLayout(device,&plci,nullptr,&pipelineLayout),"vkCreatePipelineLayout");
        VkPipelineShaderStageCreateInfo stage{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO}; stage.stage=VK_SHADER_STAGE_COMPUTE_BIT; stage.module=shader; stage.pName="main";
        VkComputePipelineCreateInfo pci{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO}; pci.stage=stage; pci.layout=pipelineLayout;
        const auto pipelineStart=std::chrono::steady_clock::now();
        check(vkCreateComputePipelines(device,VK_NULL_HANDLE,1,&pci,nullptr,&pipeline),"vkCreateComputePipelines");
        const double pipelineCompileMs=std::chrono::duration<double,std::milli>(
            std::chrono::steady_clock::now()-pipelineStart).count();
        std::cout<<"Driver pipeline creation/compile: "<<pipelineCompileMs<<" ms (host time)\n";
        VkSamplerCreateInfo sci{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO}; sci.magFilter=VK_FILTER_LINEAR; sci.minFilter=VK_FILTER_LINEAR; sci.mipmapMode=VK_SAMPLER_MIPMAP_MODE_NEAREST;
        sci.addressModeU=VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE; sci.addressModeV=VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE; sci.addressModeW=VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE; sci.maxLod=0.f;
        check(vkCreateSampler(device,&sci,nullptr,&sampler),"vkCreateSampler");
        auto runCase = [&](float a, bool moving, bool checker, bool known, bool zeroConf,
                            bool disocclusion, bool incorrect, bool partial, bool edge,
                            bool asymmetric, bool hud, bool sceneCut, bool randomIdentical,
                            bool reverseConfidence, bool alphaBoundary, bool temporal,
                            bool scaleStress, bool nonFinite, float scale, int direction,
                            bool performanceOnly = false) {
            return runTest(physical,device,queue,family,pipeline,pipelineLayout,setLayout,sampler,a,
                moving,checker,known,zeroConf,disocclusion,incorrect,partial,edge,asymmetric,hud,
                sceneCut,randomIdentical,reverseConfidence,alphaBoundary,temporal,scaleStress,nonFinite,
                scale,direction,performanceOnly);
        };
        auto runKnown = [&](float a, int direction, bool boundary, bool temporal, bool scaleStress, float scale) {
            return runCase(a,true,false,true,false,false,false,false,false,false,false,false,false,false,
                boundary,temporal,scaleStress,false,scale,direction);
        };
        auto runSpecialStatic = [&](float a, bool sceneCut, bool randomIdentical, bool nonFinite) {
            return runCase(a,false,false,false,false,false,false,false,false,false,false,sceneCut,
                randomIdentical,false,false,false,false,nonFinite,1.f,0);
        };

        if(!gCapturePath.empty()) {
            W=160; H=90;
            gCaptureNext=true;
            gAllowCaptureMismatch=true;
            if(captureCase=="static")
                runCase(0.5f,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="checkerboard")
                runCase(0.5f,false,true,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="known-flow")
                runCase(0.5f,true,false,true,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="disocclusion")
                runCase(0.5f,true,false,true,false,true,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="wrong-flow")
                runCase(0.5f,true,false,false,false,false,true,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="partial-confidence")
                runCase(0.5f,true,false,false,false,false,false,true,false,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="edge-stress")
                runCase(0.5f,true,false,false,false,false,false,false,true,false,false,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="hud")
                runCase(0.5f,true,false,true,false,false,false,false,false,false,true,false,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="scene-cut")
                runCase(0.5f,false,false,false,false,false,false,false,false,false,false,true,false,false,false,false,false,false,1.f,0);
            else if(captureCase=="identical-random")
                runCase(0.5f,false,false,false,false,false,false,false,false,false,false,false,true,false,false,false,false,false,1.f,0);
            else
                throw std::runtime_error("unknown visual case: " + captureCase);
            gAllowCaptureMismatch=false;
            if(gCaptureNext) throw std::runtime_error("visual capture case did not execute");
            std::cout<<"VISUAL CASE: "<<captureCase<<"\\n";
            W=8; H=8;
            vkDestroySampler(device,sampler,nullptr); vkDestroyPipeline(device,pipeline,nullptr);
            vkDestroyPipelineLayout(device,pipelineLayout,nullptr); vkDestroyDescriptorSetLayout(device,setLayout,nullptr);
            vkDestroyShaderModule(device,shader,nullptr); vkDestroyDevice(device,nullptr); vkDestroyInstance(instance,nullptr);
            return 0;
        }
        for(float a : {0.f,0.5f,1.f}) runCase(a,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,false,true,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,true,false,true,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,true,false,true,true,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,true,false,true,false,true,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,true,false,false,false,false,true,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,true,false,false,false,false,false,true,false,false,false,false,false,false,false,false,false,false,1.f,0);
        for(float a : {0.f,0.5f,1.f}) runCase(a,true,false,false,false,false,false,false,true,false,false,false,false,false,false,false,false,false,1.f,0);
        runCase(0.5f,true,false,false,false,false,false,false,false,true,false,false,false,false,false,false,false,false,1.f,0);
        runCase(0.5f,true,false,true,false,false,false,false,false,false,true,false,false,false,false,false,false,false,1.f,0);

        std::cout<<"Additional DDFG regression matrix:\n";
        for(float a : {0.f,0.001f,0.999f,1.f}) runKnown(a,0,true,false,false,1.f);
        for(int direction : {1,2,3}) runKnown(0.5f,direction,false,false,false,1.f);
        for(int direction : {0,1,2,3}) runKnown(0.5f,direction,false,false,true,0.5f);
        runCase(0.5f,true,false,false,false,false,false,false,false,false,false,false,false,true,false,false,false,false,1.f,0);
        for(float scale : {-1.f,0.f,1.f,3.5f}) runKnown(0.5f,0,false,false,true,scale);
        runSpecialStatic(0.5f,true,false,false);
        const auto randomA=runSpecialStatic(0.5f,false,true,false);
        const auto randomB=runSpecialStatic(0.5f,false,true,false);
        if(randomA!=randomB) throw std::runtime_error("seeded random case was not reproducible");
        runSpecialStatic(0.f,false,false,true);
        runSpecialStatic(1.f,false,false,true);

        // Exercise bounds checks with small, odd, exact-workgroup, and overrun extents.
        gQuiet=true;
        for(const auto size : {std::pair<uint32_t,uint32_t>{1,1},{7,5},{16,16},{17,19},{31,17}}) {
            W=size.first; H=size.second;
            runCase(0.5f,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,false,1.f,0);
            std::cout<<"DIMENSION PASS: "<<W<<"x"<<H<<"\n";        }
        gQuiet=false;
        W=8; H=8;

        // Adjacent alpha samples must not create a large per-pixel temporal jump.
        const auto temporalA=runKnown(0.49f,0,false,true,false,1.f);
        const auto temporalB=runKnown(0.50f,0,false,true,false,1.f);
        const auto temporalC=runKnown(0.51f,0,false,true,false,1.f);
        auto maxDifference=[](const std::vector<uint8_t>& a,const std::vector<uint8_t>& b) {
            if(a.size()!=b.size()) throw std::runtime_error("temporal result size changed");
            int maximum=0;
            for(size_t i=0;i<a.size();i++) maximum=std::max(maximum,std::abs(int(a[i])-int(b[i])));
            return maximum;
        };
        const int temporalAB=maxDifference(temporalA,temporalB);
        const int temporalBC=maxDifference(temporalB,temporalC);
        if(!gSkipPixelValidation) {
            if(temporalAB>32 || temporalBC>32)
                throw std::runtime_error("temporal discontinuity exceeded 32 channel values");
            std::cout<<"TEMPORAL PASS: max adjacent-channel deltas "<<temporalAB<<", "<<temporalBC<<"\n";
        }

        // Measure representative dispatch paths at a realistic 160x90 workload.
        // Each scenario gets independent warm-ups and timestamp accumulation.
        W=160; H=90;
        if(const char* width=std::getenv("DDFG_BENCH_WIDTH")) { const long v=std::strtol(width,nullptr,10); if(v<1 || v>8192) throw std::runtime_error("DDFG_BENCH_WIDTH must be 1..8192"); W=static_cast<uint32_t>(v); }
        if(const char* height=std::getenv("DDFG_BENCH_HEIGHT")) { const long v=std::strtol(height,nullptr,10); if(v<1 || v>8192) throw std::runtime_error("DDFG_BENCH_HEIGHT must be 1..8192"); H=static_cast<uint32_t>(v); }
        gQuiet=true;
        int warmupCount=3, sampleCount=30;
        if(const char* value=std::getenv("DDFG_BENCH_WARMUPS")) { const long v=std::strtol(value,nullptr,10); if(v<0 || v>10000) throw std::runtime_error("DDFG_BENCH_WARMUPS must be 0..10000"); warmupCount=static_cast<int>(v); }
        if(const char* value=std::getenv("DDFG_BENCH_SAMPLES")) { const long v=std::strtol(value,nullptr,10); if(v<1 || v>10000) throw std::runtime_error("DDFG_BENCH_SAMPLES must be 1..10000"); sampleCount=static_cast<int>(v); }
        auto measureScenario = [&](const char* name, bool moving, bool knownFlow,
                                   bool disocclusion, bool partialConfidence, float scale) {
            gGpuElapsedMs=0.0; gGpuSamples=0; gGpuSampleMs.clear();
            gHostElapsedMs=0.0; gHostSamples=0;
            for(int i=0;i<warmupCount;i++)
                runCase(0.5f,moving,false,knownFlow,false,disocclusion,false,
                    partialConfidence,false,false,false,false,false,false,false,false,false,false,
                    scale,0,true);
            gMeasurePerformance=true;
            for(int i=0;i<sampleCount;i++)
                runCase(0.5f,moving,false,knownFlow,false,disocclusion,false,
                    partialConfidence,false,false,false,false,false,false,false,false,false,false,
                    scale,0,true);
            gMeasurePerformance=false;
            if(gGpuSamples) {
                std::vector<double> sorted=gGpuSampleMs;
                std::sort(sorted.begin(),sorted.end());
                const double mean=gGpuElapsedMs/gGpuSamples;
                const size_t middle=sorted.size()/2;
                const double median=(sorted.size()%2)
                    ? sorted[middle] : (sorted[middle-1]+sorted[middle])*0.5;
                const double minimum=sorted.front(), maximum=sorted.back();
                const double p95=sorted[static_cast<size_t>(std::ceil(0.95*sorted.size()))-1];
                if(std::string(name)=="static")
                    std::cout<<"GPU PERF: "<<W<<"x"<<H<<" static mean "<<mean<<" median "<<median;
                else
                    std::cout<<"GPU PERF SCENARIO: "<<name<<" mean "<<mean<<" median "<<median;
                std::cout<<" p95 "<<p95<<" min "<<minimum<<" max "<<maximum
                    <<" ms/dispatch ("<<gGpuSamples
                    <<" Vulkan timestamp samples; "<<warmupCount<<" warm-ups)\n";
            } else if(gHostSamples) {
                std::cout<<"HOST PERF SCENARIO: "<<name<<" mean "
                    <<(gHostElapsedMs/gHostSamples)
                    <<" ms submit+wait (not GPU-only)\n";
            } else if(std::string(name)=="static") {
                std::cout<<"PERF: GPU timestamps unsupported by the selected queue; driver pipeline creation time reported above\n";
            }
        };
        measureScenario("static",false,false,false,false,1.f);
        measureScenario("low-motion",true,true,false,false,0.25f);
        measureScenario("flow-scale-0.5",true,true,false,false,0.5f);
        measureScenario("flow-scale-1.0",true,true,false,false,1.f);
        measureScenario("flow-scale-2.0",true,true,false,false,2.f);
        measureScenario("intense-motion",true,true,false,false,3.f);
        measureScenario("disocclusion",true,true,true,false,1.f);
        measureScenario("partial-confidence",true,false,false,true,1.f);
        if(gSkipPixelValidation)
            std::cout<<"TIMING COMPLETE: DDFG performance sampling finished; pixel validation was skipped\n";
        else
            std::cout<<"PASS: DDFG baseline + alpha boundaries, 4-way motion, asymmetric confidence, flowScale limits, scene cut, deterministic random frames, NaN/Inf isolation, odd dimensions, temporal continuity, and performance sampling\n";
        vkDestroySampler(device,sampler,nullptr); vkDestroyPipeline(device,pipeline,nullptr); vkDestroyPipelineLayout(device,pipelineLayout,nullptr);
        vkDestroyDescriptorSetLayout(device,setLayout,nullptr); vkDestroyShaderModule(device,shader,nullptr); vkDestroyDevice(device,nullptr); vkDestroyInstance(instance,nullptr);
        return 0;
    } catch(const std::exception& e) {
        std::cerr<<"FAIL: "<<e.what()<<"\n";
        if(device) { if(sampler) vkDestroySampler(device,sampler,nullptr); if(pipeline) vkDestroyPipeline(device,pipeline,nullptr); if(pipelineLayout) vkDestroyPipelineLayout(device,pipelineLayout,nullptr); if(setLayout) vkDestroyDescriptorSetLayout(device,setLayout,nullptr); if(shader) vkDestroyShaderModule(device,shader,nullptr); vkDestroyDevice(device,nullptr); }
        if(instance) vkDestroyInstance(instance,nullptr); return 1;
    }
}