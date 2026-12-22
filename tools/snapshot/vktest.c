// A Vulkan program for checking the snapshot shim. Every frame a compute shader adds 1+i to element i of a
// device-local buffer and the result is copied to a mapped host buffer and checked: after a restore the
// device-local contents, the command buffer recorded once at startup, the descriptor set, the fence and the
// mapping must all still be there.
#define _GNU_SOURCE
#define VK_NO_PROTOTYPES
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

#include "vktest_spv.h"  // static const uint32_t vktest_spv[]

#define N 4096
static PFN_vkGetInstanceProcAddr gipa;
static PFN_vkGetDeviceProcAddr gdpa;
static VkInstance inst;
static VkDevice dev;
#define I(name) PFN_##name name = (PFN_##name)gipa(inst, #name)
#define D(name) PFN_##name name = (PFN_##name)gdpa(dev, #name)

int main(int argc, char **argv) {
  FILE *out = fopen(argc > 1 ? argv[1] : "/tmp/vktest.log", "a");
  setvbuf(out, NULL, _IOLBF, 0);
  void *lib = dlopen("libvulkan.so.1", RTLD_NOW);
  gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
  PFN_vkCreateInstance vkCreateInstance = (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance");
  VkApplicationInfo app = {VK_STRUCTURE_TYPE_APPLICATION_INFO, NULL, "vktest", 1, NULL, 0, VK_API_VERSION_1_1};
  VkInstanceCreateInfo ici = {VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, NULL, 0, &app, 0, NULL, 0, NULL};
  if (vkCreateInstance(&ici, NULL, &inst) != VK_SUCCESS) return fprintf(out, "no instance\n"), 1;
  I(vkEnumeratePhysicalDevices);
  I(vkGetPhysicalDeviceMemoryProperties);
  I(vkCreateDevice);
  gdpa = (PFN_vkGetDeviceProcAddr)gipa(inst, "vkGetDeviceProcAddr");
  uint32_t n = 1;
  VkPhysicalDevice pd;
  vkEnumeratePhysicalDevices(inst, &n, &pd);
  float prio = 1;
  VkDeviceQueueCreateInfo qci = {VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, NULL, 0, 0, 1, &prio};
  VkDeviceCreateInfo dci = {VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, NULL, 0, 1, &qci, 0, NULL, 0, NULL, NULL};
  if (vkCreateDevice(pd, &dci, NULL, &dev) != VK_SUCCESS) return fprintf(out, "no device\n"), 1;
  D(vkGetDeviceQueue);
  D(vkCreateBuffer);
  D(vkGetBufferMemoryRequirements);
  D(vkAllocateMemory);
  D(vkBindBufferMemory);
  D(vkMapMemory);
  D(vkCreateShaderModule);
  D(vkCreateDescriptorSetLayout);
  D(vkCreatePipelineLayout);
  D(vkCreateComputePipelines);
  D(vkCreateDescriptorPool);
  D(vkAllocateDescriptorSets);
  D(vkUpdateDescriptorSets);
  D(vkCreateCommandPool);
  D(vkAllocateCommandBuffers);
  D(vkBeginCommandBuffer);
  D(vkCmdBindPipeline);
  D(vkCmdBindDescriptorSets);
  D(vkCmdDispatch);
  D(vkCmdPipelineBarrier);
  D(vkCmdCopyBuffer);
  D(vkCmdFillBuffer);
  D(vkEndCommandBuffer);
  D(vkCreateFence);
  D(vkQueueSubmit);
  D(vkWaitForFences);
  D(vkResetFences);
  VkQueue q;
  vkGetDeviceQueue(dev, 0, 0, &q);
  VkPhysicalDeviceMemoryProperties mp;
  vkGetPhysicalDeviceMemoryProperties(pd, &mp);
  VkBuffer bufs[2];
  VkDeviceMemory mems[2];
  VkMemoryPropertyFlags want[2] = {VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                                   VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT};
  for (int b = 0; b < 2; b++) {
    VkBufferCreateInfo bi = {VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, NULL, 0, N * 4,
                             VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                             VK_SHARING_MODE_EXCLUSIVE, 0, NULL};
    vkCreateBuffer(dev, &bi, NULL, &bufs[b]);
    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(dev, bufs[b], &req);
    uint32_t type = 0;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
      if ((req.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want[b]) == want[b]) {
        type = i;
        break;
      }
    VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, req.size, type};
    vkAllocateMemory(dev, &ai, NULL, &mems[b]);
    vkBindBufferMemory(dev, bufs[b], mems[b], 0);
  }
  uint32_t *host = NULL;
  vkMapMemory(dev, mems[1], 0, VK_WHOLE_SIZE, 0, (void **)&host);
  VkShaderModuleCreateInfo smi = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0, sizeof(vktest_spv),
                                  (const uint32_t *)(const void *)vktest_spv};
  VkShaderModule sm;
  vkCreateShaderModule(dev, &smi, NULL, &sm);
  VkDescriptorSetLayoutBinding bind = {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, NULL};
  VkDescriptorSetLayoutCreateInfo dli = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, NULL, 0, 1, &bind};
  VkDescriptorSetLayout dsl;
  vkCreateDescriptorSetLayout(dev, &dli, NULL, &dsl);
  VkPipelineLayoutCreateInfo pli = {VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, NULL, 0, 1, &dsl, 0, NULL};
  VkPipelineLayout pl;
  vkCreatePipelineLayout(dev, &pli, NULL, &pl);
  VkComputePipelineCreateInfo cpi = {VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO, NULL, 0,
                                     {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, NULL, 0, VK_SHADER_STAGE_COMPUTE_BIT, sm, "main", NULL},
                                     pl, VK_NULL_HANDLE, 0};
  VkPipeline pipe;
  vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &cpi, NULL, &pipe);
  VkDescriptorPoolSize ps = {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1};
  VkDescriptorPoolCreateInfo dpi = {VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, NULL, 0, 1, 1, &ps};
  VkDescriptorPool dp;
  vkCreateDescriptorPool(dev, &dpi, NULL, &dp);
  VkDescriptorSetAllocateInfo dai = {VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, NULL, dp, 1, &dsl};
  VkDescriptorSet ds;
  vkAllocateDescriptorSets(dev, &dai, &ds);
  VkDescriptorBufferInfo dbi = {bufs[0], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet w = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, NULL, ds, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, NULL, &dbi, NULL};
  vkUpdateDescriptorSets(dev, 1, &w, 0, NULL);
  VkCommandPoolCreateInfo cpci = {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, NULL, 0, 0};
  VkCommandPool cp;
  vkCreateCommandPool(dev, &cpci, NULL, &cp);
  VkCommandBufferAllocateInfo cbai = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, NULL, cp, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
  VkCommandBuffer cb;
  vkAllocateCommandBuffers(dev, &cbai, &cb);
  VkCommandBufferBeginInfo cbbi = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, NULL, 0, NULL};
  vkBeginCommandBuffer(cb, &cbbi);
  vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
  vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pl, 0, 1, &ds, 0, NULL);
  vkCmdDispatch(cb, N / 64, 1, 1);
  VkMemoryBarrier mb = {VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT};
  vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, NULL, 0, NULL);
  VkBufferCopy region = {0, 0, N * 4};
  vkCmdCopyBuffer(cb, bufs[0], bufs[1], 1, &region);
  vkEndCommandBuffer(cb);
  VkFenceCreateInfo fci = {VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, NULL, 0};
  VkFence fence;
  vkCreateFence(dev, &fci, NULL, &fence);
  // The shader adds to what the buffer holds, and new memory holds anything: it starts at zero, once.
  VkCommandBuffer clear;
  vkAllocateCommandBuffers(dev, &cbai, &clear);
  vkBeginCommandBuffer(clear, &cbbi);
  vkCmdFillBuffer(clear, bufs[0], 0, VK_WHOLE_SIZE, 0);
  VkMemoryBarrier cleared = {VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL, VK_ACCESS_TRANSFER_WRITE_BIT,
                             VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT};
  vkCmdPipelineBarrier(clear, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &cleared, 0, NULL, 0, NULL);
  vkEndCommandBuffer(clear);
  VkSubmitInfo csi = {VK_STRUCTURE_TYPE_SUBMIT_INFO, NULL, 0, NULL, NULL, 1, &clear, 0, NULL};
  vkQueueSubmit(q, 1, &csi, fence);
  vkWaitForFences(dev, 1, &fence, VK_TRUE, UINT64_MAX);
  vkResetFences(dev, 1, &fence);
  for (long frame = 1;; frame++) {
    VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO, NULL, 0, NULL, NULL, 1, &cb, 0, NULL};
    vkQueueSubmit(q, 1, &si, fence);
    vkWaitForFences(dev, 1, &fence, VK_TRUE, UINT64_MAX);
    vkResetFences(dev, 1, &fence);
    int bad = 0;
    for (int i = 0; i < N; i++)
      if (host[i] != (uint32_t)(frame * (1 + i))) bad++;
    if (frame % 25 == 0 || bad) fprintf(out, "frame %ld pid %d host %p: %d wrong, v[5]=%u\n", frame, getpid(), (void *)host, bad, host[5]);
    if (bad) return 3;
    struct timespec t = {0, 20000000};
    nanosleep(&t, NULL);
  }
}
