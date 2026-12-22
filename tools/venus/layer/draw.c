/*
 * The Mali compatibility layer's draw and descriptor emulation (added to David Cimo's layer):
 *
 * - multiDrawIndirect: an indirect draw with drawCount > 1 is recorded as drawCount single draws
 *   at offset + i * stride. Mali-G57 (Bifrost/Valhall v9) has none, and DXVK refuses the device.
 * - robustness2's nullDescriptor: VK_NULL_HANDLE buffers, image views and vertex buffers in
 *   descriptor writes (plain, template and push) and vertex-buffer binds are replaced with small
 *   stand-ins the layer owns. robustBufferAccess2 itself maps to robustBufferAccess (layer.c).
 *   A null texel-buffer view gets an RGBA8 (uniform) or R32_UINT (storage) view of the stand-in
 *   buffer: its format is not known here, but Zink leaves them unbound and never reads them.
 * - depthCompareOp with the depth test off (GAP_DEPTH_OP): the driver is given ALWAYS while a
 *   command buffer has the test off, and the application's op again once it turns the test on.
 */
#include <sched.h>
#include <stdlib.h>
#include <string.h>

#include "mali_compat.h"

#define HANDLE(h) ((uint64_t)(uintptr_t)(h))

/* --- multiDrawIndirect --- */

VKAPI_ATTR void VKAPI_CALL CmdDrawIndirect(VkCommandBuffer cmd, VkBuffer buffer, VkDeviceSize offset,
                                           uint32_t draw_count, uint32_t stride)
{
    struct device *dev = device_from_handle(cmd);
    if (draw_count <= 1) {
        dev->CmdDrawIndirect(cmd, buffer, offset, draw_count, stride);
        return;
    }
    for (uint32_t i = 0; i < draw_count; i++)
        dev->CmdDrawIndirect(cmd, buffer, offset + (VkDeviceSize)i * stride, 1, stride);
}

VKAPI_ATTR void VKAPI_CALL CmdDrawIndexedIndirect(VkCommandBuffer cmd, VkBuffer buffer, VkDeviceSize offset,
                                                  uint32_t draw_count, uint32_t stride)
{
    struct device *dev = device_from_handle(cmd);
    if (draw_count <= 1) {
        dev->CmdDrawIndexedIndirect(cmd, buffer, offset, draw_count, stride);
        return;
    }
    for (uint32_t i = 0; i < draw_count; i++)
        dev->CmdDrawIndexedIndirect(cmd, buffer, offset + (VkDeviceSize)i * stride, 1, stride);
}

#define EMPTY_PASS_SIZE 4096u

static bool has_attachments(const VkRenderingInfo *info)
{
    for (uint32_t i = 0; i < info->colorAttachmentCount; i++) {
        if (info->pColorAttachments[i].imageView != VK_NULL_HANDLE)
            return true;
    }
    return (info->pDepthAttachment && info->pDepthAttachment->imageView != VK_NULL_HANDLE) ||
           (info->pStencilAttachment && info->pStencilAttachment->imageView != VK_NULL_HANDLE);
}

VKAPI_ATTR void VKAPI_CALL CmdBeginRendering(VkCommandBuffer cmd, const VkRenderingInfo *info)
{
    struct device *dev = device_from_handle(cmd);
    const VkExtent2D *extent = &info->renderArea.extent;
    bool large = extent->width > EMPTY_PASS_SIZE || extent->height > EMPTY_PASS_SIZE ||
                 (!info->viewMask && info->layerCount > 1);
    if (!large || has_attachments(info)) {
        dev->CmdBeginRendering(cmd, info);
        return;
    }
    static bool told;
    if (!__atomic_exchange_n(&told, true, __ATOMIC_RELAXED))
        layer_log("a render pass without attachments of %ux%u with %u layers becomes at most %ux%u with one",
                  extent->width, extent->height, info->layerCount, EMPTY_PASS_SIZE, EMPTY_PASS_SIZE);
    VkRenderingInfo smaller = *info;
    if (smaller.renderArea.extent.width > EMPTY_PASS_SIZE)
        smaller.renderArea.extent.width = EMPTY_PASS_SIZE;
    if (smaller.renderArea.extent.height > EMPTY_PASS_SIZE)
        smaller.renderArea.extent.height = EMPTY_PASS_SIZE;
    if (!smaller.viewMask)
        smaller.layerCount = 1;
    dev->CmdBeginRendering(cmd, &smaller);
}

/* --- nullDescriptor stand-ins --- */

struct desc_binding_info {
    uint32_t binding;
    uint32_t count;
    bool variable_count;
};

struct desc_layout_info {
    uint32_t refcount;
    uint32_t binding_count;
    struct desc_binding_info *bindings;
};

struct desc_set_info {
    VkDescriptorPool pool;
    struct desc_layout_info *layout;
    uint32_t variable_count;
    bool has_variable_count;
};

/* A template's entries, to find the null handles in the data it is given. */
struct template_info {
    uint32_t count;
    VkDescriptorUpdateTemplateEntry *entries;
    size_t size; /* bytes the data spans */
    struct desc_layout_info *layout;
};

static void desc_layout_unref(struct desc_layout_info *layout)
{
    if (!layout || --layout->refcount > 0)
        return;
    free(layout->bindings);
    free(layout);
}

#define NULL_BUFFER_SIZE 65536

static uint32_t memory_type(const struct device *dev, uint32_t bits, VkMemoryPropertyFlags want)
{
    for (uint32_t i = 0; i < dev->memory_properties.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (dev->memory_properties.memoryTypes[i].propertyFlags & want) == want)
            return i;
    for (uint32_t i = 0; i < dev->memory_properties.memoryTypeCount; i++)
        if (bits & (1u << i))
            return i;
    return 0;
}

static bool get_null_queue(struct device *dev, const struct null_queue *nq, VkQueue *out)
{
    VkQueue queue = VK_NULL_HANDLE;
    if (nq->flags == 0) {
        if (!dev->GetDeviceQueue)
            return false;
        dev->GetDeviceQueue(dev->handle, nq->family, nq->index, &queue);
    } else {
        if (!dev->GetDeviceQueue2)
            return false;
        VkDeviceQueueInfo2 qinfo = {
            .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_INFO_2,
            .flags = nq->flags,
            .queueFamilyIndex = nq->family,
            .queueIndex = nq->index,
        };
        dev->GetDeviceQueue2(dev->handle, &qinfo, &queue);
    }
    if (queue == VK_NULL_HANDLE)
        return false;
    if (dev->set_device_loader_data && dev->set_device_loader_data(dev->handle, queue) != VK_SUCCESS)
        return false;
    *out = queue;
    return true;
}

static VkResult init_null_image(struct device *dev, const struct null_queue *null_queues, uint32_t null_queue_count,
                                bool *submitted_pending)
{
    *submitted_pending = false;
    if (!null_queue_count || !null_queues || !dev->CreateCommandPool || !dev->DestroyCommandPool ||
        !dev->AllocateCommandBuffers || !dev->BeginCommandBuffer || !dev->EndCommandBuffer ||
        !dev->CmdPipelineBarrier || !dev->CmdClearColorImage || !dev->CreateFence || !dev->DestroyFence ||
        !dev->QueueSubmit || !dev->WaitForFences)
        return VK_ERROR_INITIALIZATION_FAILED;

    uint32_t qcount = null_queue_count;
    uint32_t extra = qcount - 1;
    if (extra && (!dev->CreateSemaphore || !dev->DestroySemaphore))
        return VK_ERROR_INITIALIZATION_FAILED;

    VkQueue *queues = calloc(qcount, sizeof(*queues));
    VkFence *fences = calloc(qcount, sizeof(*fences));
    VkSemaphore *sems = extra ? calloc(extra, sizeof(*sems)) : NULL;
    bool *submitted = calloc(qcount, sizeof(*submitted));
    bool *confirmed = calloc(qcount, sizeof(*confirmed));
    VkFence *pending_fences = calloc(qcount, sizeof(*pending_fences));
    VkQueue *pending_queues = calloc(qcount, sizeof(*pending_queues));
    VkSemaphore *pending_sems = extra ? calloc(extra, sizeof(*pending_sems)) : NULL;
    if (!queues || !fences || (extra && !sems) || !submitted || !confirmed ||
        !pending_fences || !pending_queues || (extra && !pending_sems)) {
        free(queues);
        free(fences);
        free(sems);
        free(submitted);
        free(confirmed);
        free(pending_fences);
        free(pending_queues);
        free(pending_sems);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    VkCommandPool pool = VK_NULL_HANDLE;
    bool all_handoffs_ok = true;
    VkResult first_handoff_err = VK_SUCCESS;
    VkResult res = VK_ERROR_INITIALIZATION_FAILED;

    for (uint32_t i = 0; i < qcount; i++) {
        if (!get_null_queue(dev, &null_queues[i], &queues[i])) {
            res = VK_ERROR_INITIALIZATION_FAILED;
            goto out;
        }
    }

    VkCommandPoolCreateInfo pinfo = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT,
        .queueFamilyIndex = null_queues[0].family,
    };
    res = dev->CreateCommandPool(dev->handle, &pinfo, NULL, &pool);
    if (res != VK_SUCCESS)
        goto out;

    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo ainfo = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    res = dev->AllocateCommandBuffers(dev->handle, &ainfo, &cmd);
    if (res != VK_SUCCESS)
        goto out;
    if (dev->set_device_loader_data) {
        res = dev->set_device_loader_data(dev->handle, cmd);
        if (res != VK_SUCCESS)
            goto out;
    }

    VkCommandBufferBeginInfo binfo = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    res = dev->BeginCommandBuffer(cmd, &binfo);
    if (res != VK_SUCCESS)
        goto out;

    VkImageSubresourceRange range = {
        .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT,
        .baseMipLevel = 0,
        .levelCount = 1,
        .baseArrayLayer = 0,
        .layerCount = 1,
    };
    VkImageMemoryBarrier to_dst = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = 0,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = dev->null_image,
        .subresourceRange = range,
    };
    dev->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                            0, NULL, 0, NULL, 1, &to_dst);
    VkClearColorValue zero = {.float32 = {0.0f, 0.0f, 0.0f, 0.0f}};
    dev->CmdClearColorImage(cmd, dev->null_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zero, 1, &range);

    VkPipelineStageFlags dst_stage = 0;
    if (null_queues[0].caps & VK_QUEUE_GRAPHICS_BIT)
        dst_stage |= VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT;
    if (null_queues[0].caps & VK_QUEUE_COMPUTE_BIT)
        dst_stage |= VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
    VkImageMemoryBarrier to_use = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = dev->null_image,
        .subresourceRange = range,
    };
    dev->CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, dst_stage, 0,
                            0, NULL, 0, NULL, 1, &to_use);
    res = dev->EndCommandBuffer(cmd);
    if (res != VK_SUCCESS)
        goto out;

    VkFenceCreateInfo finfo = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    for (uint32_t i = 0; i < qcount; i++) {
        res = dev->CreateFence(dev->handle, &finfo, NULL, &fences[i]);
        if (res != VK_SUCCESS)
            goto out;
    }
    VkSemaphoreCreateInfo sinfo = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (uint32_t i = 0; i < extra; i++) {
        res = dev->CreateSemaphore(dev->handle, &sinfo, NULL, &sems[i]);
        if (res != VK_SUCCESS)
            goto out;
    }

    VkSubmitInfo submit = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cmd,
        .signalSemaphoreCount = extra,
        .pSignalSemaphores = extra ? sems : NULL,
    };
    res = dev->QueueSubmit(queues[0], 1, &submit, fences[0]);
    if (res != VK_SUCCESS)
        goto out;
    submitted[0] = true;

    /* Establish a device-side semaphore memory dependency on every other graphics/compute queue so
     * the cleared GENERAL image is visible regardless of which queue consumes it first. */
    for (uint32_t i = 1; i < qcount; i++) {
        VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        VkSubmitInfo handoff = {
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .waitSemaphoreCount = 1,
            .pWaitSemaphores = &sems[i - 1],
            .pWaitDstStageMask = &wait_stage,
        };
        VkResult hr = dev->QueueSubmit(queues[i], 1, &handoff, fences[i]);
        if (hr == VK_SUCCESS) {
            submitted[i] = true;
        } else {
            all_handoffs_ok = false;
            if (first_handoff_err == VK_SUCCESS)
                first_handoff_err = hr;
        }
    }

    bool all_confirmed = true;
    bool all_completed = true;
    bool saw_device_lost = false;
    VkResult first_wait_err = VK_SUCCESS;
    for (uint32_t i = 0; i < qcount; i++) {
        if (!submitted[i]) {
            confirmed[i] = true;
            continue;
        }
        VkResult wr = dev->WaitForFences(dev->handle, 1, &fences[i], VK_TRUE, UINT64_MAX);
        if (wr != VK_SUCCESS && wr != VK_ERROR_DEVICE_LOST && dev->QueueWaitIdle)
            wr = dev->QueueWaitIdle(queues[i]);
        if (wr == VK_SUCCESS || wr == VK_ERROR_DEVICE_LOST) {
            confirmed[i] = true;
            if (wr != VK_SUCCESS) {
                all_completed = false;
                if (wr == VK_ERROR_DEVICE_LOST)
                    saw_device_lost = true;
            }
        } else {
            all_completed = false;
            all_confirmed = false;
            if (first_wait_err == VK_SUCCESS)
                first_wait_err = wr;
        }
    }

    if (!all_confirmed) {
        /* Submission may still be in flight: retain unconfirmed GPU objects until DestroyDevice
         * re-confirms completion or device loss. */
        *submitted_pending = true;
        dev->null_pending = true;
        dev->null_pending_pool = pool;
        dev->null_pending_fences = pending_fences;
        dev->null_pending_queues = pending_queues;
        dev->null_pending_sems = pending_sems;
        for (uint32_t i = 0; i < qcount; i++) {
            if (fences[i] == VK_NULL_HANDLE)
                continue;
            if (confirmed[i]) {
                dev->DestroyFence(dev->handle, fences[i], NULL);
            } else {
                uint32_t slot = dev->null_pending_fence_count++;
                dev->null_pending_fences[slot] = fences[i];
                dev->null_pending_queues[slot] = queues[i];
            }
        }
        for (uint32_t i = 0; i < extra; i++) {
            if (sems[i] == VK_NULL_HANDLE)
                continue;
            if (confirmed[0] && confirmed[i + 1])
                dev->DestroySemaphore(dev->handle, sems[i], NULL);
            else
                dev->null_pending_sems[dev->null_pending_sem_count++] = sems[i];
        }
        free(queues);
        free(fences);
        free(sems);
        free(submitted);
        free(confirmed);
        return first_wait_err != VK_SUCCESS ? first_wait_err : VK_ERROR_INITIALIZATION_FAILED;
    }

    if (!all_completed || !all_handoffs_ok) {
        VkResult first_err = first_handoff_err != VK_SUCCESS ? first_handoff_err : first_wait_err;
        res = saw_device_lost ? VK_ERROR_DEVICE_LOST
                              : (first_err != VK_SUCCESS ? first_err : VK_ERROR_INITIALIZATION_FAILED);
    } else {
        res = VK_SUCCESS;
    }

out:
    for (uint32_t i = 0; i < extra; i++) {
        if (sems[i] != VK_NULL_HANDLE)
            dev->DestroySemaphore(dev->handle, sems[i], NULL);
    }
    for (uint32_t i = 0; i < qcount; i++) {
        if (fences[i] != VK_NULL_HANDLE)
            dev->DestroyFence(dev->handle, fences[i], NULL);
    }
    if (pool != VK_NULL_HANDLE)
        dev->DestroyCommandPool(dev->handle, pool, NULL);
    free(queues);
    free(fences);
    free(sems);
    free(submitted);
    free(confirmed);
    free(pending_fences);
    free(pending_queues);
    free(pending_sems);
    return res;
}

/* Made once per device (eagerly in CreateDevice so the stand-in image init submit happens before
 * any application thread can use a queue or consume a stand-in descriptor). */
static VkResult null_resources_create(struct device *dev, const uint32_t *families, uint32_t family_count,
                                      const struct null_queue *null_queues, uint32_t null_queue_count,
                                      bool image_required)
{
    if (dev->null_ready)
        return dev->null_ready > 0 ? VK_SUCCESS : VK_ERROR_INITIALIZATION_FAILED;
    dev->null_ready = -1;

    if (!dev->CreateBuffer || !dev->GetBufferMemoryRequirements || !dev->AllocateMemory ||
        !dev->BindBufferMemory)
        return VK_ERROR_INITIALIZATION_FAILED;

    bool concurrent = family_count > 1 && families != NULL;
    VkBufferCreateInfo binfo = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = NULL_BUFFER_SIZE,
        .usage = VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                 VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT |
                 VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT | VK_BUFFER_USAGE_STORAGE_TEXEL_BUFFER_BIT,
        .sharingMode = concurrent ? VK_SHARING_MODE_CONCURRENT : VK_SHARING_MODE_EXCLUSIVE,
        .queueFamilyIndexCount = concurrent ? family_count : 0,
        .pQueueFamilyIndices = concurrent ? families : NULL,
    };
    VkResult err = dev->CreateBuffer(dev->handle, &binfo, NULL, &dev->null_buffer);
    if (err != VK_SUCCESS) {
        dev->null_buffer = VK_NULL_HANDLE;
        return err;
    }
    VkMemoryRequirements breq;
    dev->GetBufferMemoryRequirements(dev->handle, dev->null_buffer, &breq);
    VkMemoryAllocateInfo balloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = breq.size,
        .memoryTypeIndex = memory_type(dev, breq.memoryTypeBits,
                                       VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT),
    };
    err = dev->AllocateMemory(dev->handle, &balloc, NULL, &dev->null_buffer_memory);
    if (err != VK_SUCCESS) {
        dev->null_buffer_memory = VK_NULL_HANDLE;
        return err;
    }
    err = dev->BindBufferMemory(dev->handle, dev->null_buffer, dev->null_buffer_memory, 0);
    if (err != VK_SUCCESS)
        return err;
    /* A null buffer reads as zeros. */
    void *data = NULL;
    if ((dev->memory_properties.memoryTypes[balloc.memoryTypeIndex].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) &&
        dev->MapMemory && dev->UnmapMemory &&
        dev->MapMemory(dev->handle, dev->null_buffer_memory, 0, VK_WHOLE_SIZE, 0, &data) == VK_SUCCESS) {
        memset(data, 0, (size_t)breq.size);
        dev->UnmapMemory(dev->handle, dev->null_buffer_memory);
    }

    if (image_required && !null_queue_count) {
        layer_log("nullDescriptor: could not initialize 1x1 stand-in image");
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    if (null_queue_count) {
        if (!dev->CreateImage || !dev->GetImageMemoryRequirements || !dev->BindImageMemory ||
            !dev->CreateImageView) {
            layer_log("nullDescriptor: could not initialize 1x1 stand-in image");
            return VK_ERROR_INITIALIZATION_FAILED;
        }
        VkImageCreateInfo iinfo = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
            .imageType = VK_IMAGE_TYPE_2D,
            .format = VK_FORMAT_R8G8B8A8_UNORM,
            .extent = {1, 1, 1},
            .mipLevels = 1,
            .arrayLayers = 1,
            .samples = VK_SAMPLE_COUNT_1_BIT,
            .tiling = VK_IMAGE_TILING_OPTIMAL,
            .usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            .sharingMode = concurrent ? VK_SHARING_MODE_CONCURRENT : VK_SHARING_MODE_EXCLUSIVE,
            .queueFamilyIndexCount = concurrent ? family_count : 0,
            .pQueueFamilyIndices = concurrent ? families : NULL,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        };
        err = dev->CreateImage(dev->handle, &iinfo, NULL, &dev->null_image);
        if (err != VK_SUCCESS) {
            dev->null_image = VK_NULL_HANDLE;
            layer_log("nullDescriptor: could not initialize 1x1 stand-in image");
            return err;
        }
        VkMemoryRequirements ireq;
        dev->GetImageMemoryRequirements(dev->handle, dev->null_image, &ireq);
        VkMemoryAllocateInfo ialloc = {
            .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
            .allocationSize = ireq.size,
            .memoryTypeIndex = memory_type(dev, ireq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT),
        };
        bool submitted_pending = false;
        err = dev->AllocateMemory(dev->handle, &ialloc, NULL, &dev->null_image_memory);
        if (err != VK_SUCCESS)
            dev->null_image_memory = VK_NULL_HANDLE;
        if (err == VK_SUCCESS)
            err = dev->BindImageMemory(dev->handle, dev->null_image, dev->null_image_memory, 0);
        if (err == VK_SUCCESS)
            err = init_null_image(dev, null_queues, null_queue_count, &submitted_pending);
        if (err == VK_SUCCESS) {
            VkImageViewCreateInfo vinfo = {
                .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
                .image = dev->null_image,
                .viewType = VK_IMAGE_VIEW_TYPE_2D,
                .format = VK_FORMAT_R8G8B8A8_UNORM,
                .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
            };
            err = dev->CreateImageView(dev->handle, &vinfo, NULL, &dev->null_view);
            if (err != VK_SUCCESS)
                dev->null_view = VK_NULL_HANDLE;
        }
        if (err != VK_SUCCESS) {
            if (!submitted_pending) {
                if (dev->null_image) {
                    if (dev->DestroyImage)
                        dev->DestroyImage(dev->handle, dev->null_image, NULL);
                    dev->null_image = VK_NULL_HANDLE;
                }
                if (dev->null_image_memory) {
                    if (dev->FreeMemory)
                        dev->FreeMemory(dev->handle, dev->null_image_memory, NULL);
                    dev->null_image_memory = VK_NULL_HANDLE;
                }
            }
            layer_log("nullDescriptor: could not initialize 1x1 stand-in image");
            return err;
        }
    }
    /* Texel views are optional: a write that needs one and has none keeps its null. */
    VkBufferViewCreateInfo tinfo = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO,
        .buffer = dev->null_buffer,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .range = VK_WHOLE_SIZE,
    };
    if (dev->CreateBufferView &&
        dev->CreateBufferView(dev->handle, &tinfo, NULL, &dev->null_uniform_texel) != VK_SUCCESS)
        dev->null_uniform_texel = VK_NULL_HANDLE;
    tinfo.format = VK_FORMAT_R32_UINT;
    if (dev->CreateBufferView &&
        dev->CreateBufferView(dev->handle, &tinfo, NULL, &dev->null_storage_texel) != VK_SUCCESS)
        dev->null_storage_texel = VK_NULL_HANDLE;
    dev->null_ready = 1;
    layer_log("nullDescriptor: stand-in buffer%s ready",
              dev->null_view != VK_NULL_HANDLE ? " and cleared 1x1 image" : "");
    return VK_SUCCESS;
}

static bool null_resources(const struct device *dev)
{
    return dev->null_ready > 0;
}

VkResult null_resources_init(struct device *dev, const uint32_t *families, uint32_t family_count,
                             const struct null_queue *null_queues, uint32_t null_queue_count, bool image_required)
{
    pthread_mutex_lock(&dev->lock);
    VkResult err = null_resources_create(dev, families, family_count, null_queues, null_queue_count, image_required);
    pthread_mutex_unlock(&dev->lock);
    return err;
}

static bool confirm_null_pending(struct device *dev)
{
    if (!dev->null_pending)
        return true;
    bool all_confirmed = true;
    for (uint32_t i = 0; i < dev->null_pending_fence_count; i++) {
        VkResult wr = dev->WaitForFences ? dev->WaitForFences(dev->handle, 1, &dev->null_pending_fences[i],
                                                              VK_TRUE, UINT64_MAX)
                                         : VK_ERROR_UNKNOWN;
        if (wr != VK_SUCCESS && wr != VK_ERROR_DEVICE_LOST && dev->QueueWaitIdle &&
            dev->null_pending_queues[i] != VK_NULL_HANDLE)
            wr = dev->QueueWaitIdle(dev->null_pending_queues[i]);
        if (wr != VK_SUCCESS && wr != VK_ERROR_DEVICE_LOST)
            all_confirmed = false;
    }
    if (!all_confirmed && dev->DeviceWaitIdle) {
        VkResult dr = dev->DeviceWaitIdle(dev->handle);
        if (dr == VK_SUCCESS || dr == VK_ERROR_DEVICE_LOST)
            all_confirmed = true;
    }
    if (!all_confirmed && dev->GetFenceStatus) {
        for (uint32_t attempt = 0; attempt < 64; attempt++) {
            bool polled_all = true;
            for (uint32_t i = 0; i < dev->null_pending_fence_count; i++) {
                if (dev->null_pending_fences[i] == VK_NULL_HANDLE)
                    continue;
                VkResult fr = dev->GetFenceStatus(dev->handle, dev->null_pending_fences[i]);
                if (fr != VK_SUCCESS && fr != VK_ERROR_DEVICE_LOST) {
                    polled_all = false;
                    break;
                }
            }
            if (polled_all) {
                all_confirmed = true;
                break;
            }
            sched_yield();
        }
    }
    return all_confirmed;
}

bool null_resources_destroy(struct device *dev)
{
    for (uint32_t i = 0; i < dev->templates.capacity; i++) {
        struct template_info *t = dev->templates.values ? dev->templates.values[i] : NULL;
        if (t) {
            desc_layout_unref(t->layout);
            free(t->entries);
            free(t);
        }
    }
    map_free(&dev->templates);
    for (uint32_t i = 0; i < dev->descriptor_sets.capacity; i++) {
        struct desc_set_info *s = dev->descriptor_sets.values ? dev->descriptor_sets.values[i] : NULL;
        if (s) {
            desc_layout_unref(s->layout);
            free(s);
        }
    }
    map_free(&dev->descriptor_sets);
    for (uint32_t i = 0; i < dev->descriptor_set_layouts.capacity; i++) {
        struct desc_layout_info *l = dev->descriptor_set_layouts.values ? dev->descriptor_set_layouts.values[i] : NULL;
        if (l)
            desc_layout_unref(l);
    }
    map_free(&dev->descriptor_set_layouts);
    if (dev->null_uniform_texel) {
        if (dev->DestroyBufferView)
            dev->DestroyBufferView(dev->handle, dev->null_uniform_texel, NULL);
        dev->null_uniform_texel = VK_NULL_HANDLE;
    }
    if (dev->null_storage_texel) {
        if (dev->DestroyBufferView)
            dev->DestroyBufferView(dev->handle, dev->null_storage_texel, NULL);
        dev->null_storage_texel = VK_NULL_HANDLE;
    }
    if (dev->null_view) {
        if (dev->DestroyImageView)
            dev->DestroyImageView(dev->handle, dev->null_view, NULL);
        dev->null_view = VK_NULL_HANDLE;
    }
    if (dev->null_buffer) {
        if (dev->DestroyBuffer)
            dev->DestroyBuffer(dev->handle, dev->null_buffer, NULL);
        dev->null_buffer = VK_NULL_HANDLE;
    }
    if (dev->null_buffer_memory) {
        if (dev->FreeMemory)
            dev->FreeMemory(dev->handle, dev->null_buffer_memory, NULL);
        dev->null_buffer_memory = VK_NULL_HANDLE;
    }
    bool destroy_pending = confirm_null_pending(dev);
    if (destroy_pending) {
        if (dev->DestroySemaphore) {
            for (uint32_t i = 0; i < dev->null_pending_sem_count; i++) {
                if (dev->null_pending_sems[i] != VK_NULL_HANDLE)
                    dev->DestroySemaphore(dev->handle, dev->null_pending_sems[i], NULL);
            }
        }
        if (dev->DestroyFence) {
            for (uint32_t i = 0; i < dev->null_pending_fence_count; i++) {
                if (dev->null_pending_fences[i] != VK_NULL_HANDLE)
                    dev->DestroyFence(dev->handle, dev->null_pending_fences[i], NULL);
            }
        }
        if (dev->null_pending_pool) {
            if (dev->DestroyCommandPool)
                dev->DestroyCommandPool(dev->handle, dev->null_pending_pool, NULL);
            dev->null_pending_pool = VK_NULL_HANDLE;
        }
        if (dev->null_image) {
            if (dev->DestroyImage)
                dev->DestroyImage(dev->handle, dev->null_image, NULL);
            dev->null_image = VK_NULL_HANDLE;
        }
        if (dev->null_image_memory) {
            if (dev->FreeMemory)
                dev->FreeMemory(dev->handle, dev->null_image_memory, NULL);
            dev->null_image_memory = VK_NULL_HANDLE;
        }
    } else {
        layer_log("nullDescriptor: leaving unconfirmed in-flight init GPU resources alive; skipping premature destruction");
    }
    free(dev->null_pending_sems);
    free(dev->null_pending_fences);
    free(dev->null_pending_queues);
    dev->null_pending_sems = NULL;
    dev->null_pending_fences = NULL;
    dev->null_pending_queues = NULL;
    dev->null_pending_sem_count = 0;
    dev->null_pending_fence_count = 0;
    dev->null_pending = false;
    return destroy_pending;
}

static bool is_buffer_type(VkDescriptorType t)
{
    return t == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER || t == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ||
           t == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC || t == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC;
}

static bool is_image_type(VkDescriptorType t)
{
    return t == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE || t == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE ||
           t == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER || t == VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
}

static bool is_texel_type(VkDescriptorType t)
{
    return t == VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER || t == VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER;
}

static void fix_texel(struct device *dev, VkDescriptorType t, VkBufferView *view)
{
    if (*view != VK_NULL_HANDLE || !null_resources(dev))
        return;
    *view = t == VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER ? dev->null_storage_texel : dev->null_uniform_texel;
}

static void fix_buffer(struct device *dev, VkDescriptorBufferInfo *info)
{
    if (info->buffer != VK_NULL_HANDLE || !null_resources(dev))
        return;
    info->buffer = dev->null_buffer;
    info->offset = 0;
    info->range = VK_WHOLE_SIZE;
}

static void fix_image(struct device *dev, VkDescriptorType type, VkDescriptorImageInfo *info)
{
    if (info->imageView != VK_NULL_HANDLE || !null_resources(dev) || dev->null_view == VK_NULL_HANDLE)
        return;
    info->imageView = dev->null_view;
    if (type == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE || type == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE ||
        type == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
        info->imageLayout = VK_IMAGE_LAYOUT_GENERAL;
}

static void free_scratch(void **scratch, uint32_t count)
{
    for (uint32_t i = 0; i < count; i++)
        free(scratch[i]);
    free(scratch);
}

#define WRITE_STACK_MAX 256

static bool write_has_null(const VkWriteDescriptorSet *w)
{
    for (uint32_t j = 0; j < w->descriptorCount; j++) {
        if (is_buffer_type(w->descriptorType) && w->pBufferInfo && w->pBufferInfo[j].buffer == VK_NULL_HANDLE)
            return true;
        if (is_image_type(w->descriptorType) && w->pImageInfo && w->pImageInfo[j].imageView == VK_NULL_HANDLE)
            return true;
        if (is_texel_type(w->descriptorType) && w->pTexelBufferView && w->pTexelBufferView[j] == VK_NULL_HANDLE)
            return true;
    }
    return false;
}

/* Copies of the writes with stand-ins for null handles; NULL when nothing needed changing or on OOM. */
static VkWriteDescriptorSet *fix_writes(struct device *dev, uint32_t count, const VkWriteDescriptorSet *writes,
                                        void ***scratch, uint32_t *scratch_count, bool *oom)
{
    *oom = false;
    VkWriteDescriptorSet *copies = NULL;
    for (uint32_t i = 0; i < count; i++) {
        const VkWriteDescriptorSet *w = &writes[i];
        if (!write_has_null(w))
            continue;
        if (!copies) {
            copies = calloc(count, sizeof(*copies));
            *scratch = calloc(count, sizeof(void *));
            if (!copies || !*scratch) {
                free(copies);
                free(*scratch);
                *scratch = NULL;
                *oom = true;
                return NULL;
            }
            memcpy(copies, writes, count * sizeof(*copies));
        }
        if (is_buffer_type(w->descriptorType)) {
            VkDescriptorBufferInfo *b = calloc(w->descriptorCount, sizeof(*b));
            if (!b)
                goto fail;
            memcpy(b, w->pBufferInfo, w->descriptorCount * sizeof(*b));
            for (uint32_t j = 0; j < w->descriptorCount; j++)
                fix_buffer(dev, &b[j]);
            copies[i].pBufferInfo = b;
            (*scratch)[(*scratch_count)++] = b;
        } else if (is_texel_type(w->descriptorType)) {
            VkBufferView *v = calloc(w->descriptorCount, sizeof(*v));
            if (!v)
                goto fail;
            memcpy(v, w->pTexelBufferView, w->descriptorCount * sizeof(*v));
            for (uint32_t j = 0; j < w->descriptorCount; j++)
                fix_texel(dev, w->descriptorType, &v[j]);
            copies[i].pTexelBufferView = v;
            (*scratch)[(*scratch_count)++] = v;
        } else {
            VkDescriptorImageInfo *im = calloc(w->descriptorCount, sizeof(*im));
            if (!im)
                goto fail;
            memcpy(im, w->pImageInfo, w->descriptorCount * sizeof(*im));
            for (uint32_t j = 0; j < w->descriptorCount; j++)
                fix_image(dev, w->descriptorType, &im[j]);
            copies[i].pImageInfo = im;
            (*scratch)[(*scratch_count)++] = im;
        }
    }
    return copies;

fail:
    free(copies);
    free_scratch(*scratch, *scratch_count);
    *scratch = NULL;
    *scratch_count = 0;
    *oom = true;
    return NULL;
}

VKAPI_ATTR VkResult VKAPI_CALL CreateDescriptorSetLayout(VkDevice device,
                                                         const VkDescriptorSetLayoutCreateInfo *info,
                                                         const VkAllocationCallbacks *allocator,
                                                         VkDescriptorSetLayout *layout)
{
    struct device *dev = device_from_handle(device);
    const VkDescriptorSetLayoutBindingFlagsCreateInfo *binding_flags = NULL;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO) {
            binding_flags = (const VkDescriptorSetLayoutBindingFlagsCreateInfo *)s;
            break;
        }
    }
    struct desc_layout_info *layout_info = calloc(1, sizeof(*layout_info));
    if (!layout_info) {
        *layout = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    layout_info->refcount = 1;
    if (info->bindingCount && info->pBindings) {
        layout_info->binding_count = info->bindingCount;
        layout_info->bindings = calloc(info->bindingCount, sizeof(*layout_info->bindings));
        if (!layout_info->bindings) {
            free(layout_info);
            *layout = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        for (uint32_t i = 0; i < info->bindingCount; i++) {
            bool var_count = false;
            if (binding_flags && binding_flags->pBindingFlags && i < binding_flags->bindingCount) {
                var_count =
                    (binding_flags->pBindingFlags[i] & VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT) != 0;
            }
            layout_info->bindings[i] = (struct desc_binding_info){
                .binding = info->pBindings[i].binding,
                .count = info->pBindings[i].descriptorCount,
                .variable_count = var_count,
            };
        }
        for (uint32_t i = 1; i < layout_info->binding_count; i++) {
            struct desc_binding_info key = layout_info->bindings[i];
            uint32_t j = i;
            while (j > 0 && layout_info->bindings[j - 1].binding > key.binding) {
                layout_info->bindings[j] = layout_info->bindings[j - 1];
                j--;
            }
            layout_info->bindings[j] = key;
        }
    }
    pthread_mutex_lock(&dev->lock);
    if (!map_reserve(&dev->descriptor_set_layouts, 1)) {
        pthread_mutex_unlock(&dev->lock);
        free(layout_info->bindings);
        free(layout_info);
        *layout = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    pthread_mutex_unlock(&dev->lock);

    VkResult result = dev->CreateDescriptorSetLayout(device, info, allocator, layout);
    pthread_mutex_lock(&dev->lock);
    if (result == VK_SUCCESS) {
        map_put_reserved(&dev->descriptor_set_layouts, HANDLE(*layout), layout_info);
    } else {
        map_unreserve(&dev->descriptor_set_layouts, 1);
        desc_layout_unref(layout_info);
    }
    pthread_mutex_unlock(&dev->lock);
    return result;
}

VKAPI_ATTR void VKAPI_CALL DestroyDescriptorSetLayout(VkDevice device, VkDescriptorSetLayout layout,
                                                      const VkAllocationCallbacks *allocator)
{
    struct device *dev = device_from_handle(device);
    if (layout != VK_NULL_HANDLE) {
        pthread_mutex_lock(&dev->lock);
        struct desc_layout_info *info = map_remove(&dev->descriptor_set_layouts, HANDLE(layout));
        desc_layout_unref(info);
        pthread_mutex_unlock(&dev->lock);
    }
    dev->DestroyDescriptorSetLayout(device, layout, allocator);
}

VKAPI_ATTR VkResult VKAPI_CALL AllocateDescriptorSets(VkDevice device, const VkDescriptorSetAllocateInfo *info,
                                                      VkDescriptorSet *sets)
{
    struct device *dev = device_from_handle(device);
    uint32_t count = info->descriptorSetCount;
    if (!count)
        return dev->AllocateDescriptorSets(device, info, sets);

    const VkDescriptorSetVariableDescriptorCountAllocateInfo *var_info = NULL;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO) {
            var_info = (const VkDescriptorSetVariableDescriptorCountAllocateInfo *)s;
            break;
        }
    }

    struct desc_set_info *stack_infos[16];
    struct desc_set_info **set_infos = stack_infos;
    if (count > 16) {
        set_infos = calloc(count, sizeof(*set_infos));
        if (!set_infos) {
            for (uint32_t i = 0; i < count; i++)
                sets[i] = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
    }
    for (uint32_t i = 0; i < count; i++) {
        set_infos[i] = calloc(1, sizeof(*set_infos[i]));
        if (!set_infos[i]) {
            for (uint32_t j = 0; j < i; j++)
                free(set_infos[j]);
            if (set_infos != stack_infos)
                free(set_infos);
            for (uint32_t j = 0; j < count; j++)
                sets[j] = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        set_infos[i]->pool = info->descriptorPool;
        if (var_info && var_info->pDescriptorCounts && i < var_info->descriptorSetCount) {
            set_infos[i]->has_variable_count = true;
            set_infos[i]->variable_count = var_info->pDescriptorCounts[i];
        }
    }

    pthread_mutex_lock(&dev->lock);
    for (uint32_t i = 0; i < count; i++) {
        if (info->pSetLayouts && info->pSetLayouts[i] != VK_NULL_HANDLE) {
            struct desc_layout_info *layout = map_get(&dev->descriptor_set_layouts, HANDLE(info->pSetLayouts[i]));
            if (layout) {
                layout->refcount++;
                set_infos[i]->layout = layout;
            }
        }
    }
    if (!map_reserve(&dev->descriptor_sets, count)) {
        for (uint32_t i = 0; i < count; i++)
            desc_layout_unref(set_infos[i]->layout);
        pthread_mutex_unlock(&dev->lock);
        for (uint32_t i = 0; i < count; i++)
            free(set_infos[i]);
        if (set_infos != stack_infos)
            free(set_infos);
        for (uint32_t i = 0; i < count; i++)
            sets[i] = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    pthread_mutex_unlock(&dev->lock);

    VkResult result = dev->AllocateDescriptorSets(device, info, sets);
    pthread_mutex_lock(&dev->lock);
    if (result == VK_SUCCESS) {
        for (uint32_t i = 0; i < count; i++) {
            struct desc_set_info *prev = map_get(&dev->descriptor_sets, HANDLE(sets[i]));
            if (prev) {
                desc_layout_unref(prev->layout);
                free(prev);
            }
            map_put_reserved(&dev->descriptor_sets, HANDLE(sets[i]), set_infos[i]);
        }
        pthread_mutex_unlock(&dev->lock);
    } else {
        map_unreserve(&dev->descriptor_sets, count);
        for (uint32_t i = 0; i < count; i++)
            desc_layout_unref(set_infos[i]->layout);
        pthread_mutex_unlock(&dev->lock);
        for (uint32_t i = 0; i < count; i++)
            free(set_infos[i]);
    }
    if (set_infos != stack_infos)
        free(set_infos);
    return result;
}

VKAPI_ATTR VkResult VKAPI_CALL FreeDescriptorSets(VkDevice device, VkDescriptorPool pool, uint32_t count,
                                                  const VkDescriptorSet *sets)
{
    struct device *dev = device_from_handle(device);
    pthread_mutex_lock(&dev->lock);
    for (uint32_t i = 0; i < count; i++) {
        if (!sets || sets[i] == VK_NULL_HANDLE)
            continue;
        struct desc_set_info *s = map_remove(&dev->descriptor_sets, HANDLE(sets[i]));
        if (s) {
            desc_layout_unref(s->layout);
            free(s);
        }
    }
    pthread_mutex_unlock(&dev->lock);
    return dev->FreeDescriptorSets(device, pool, count, sets);
}

static void forget_descriptor_pool(struct device *dev, VkDescriptorPool pool)
{
    pthread_mutex_lock(&dev->lock);
    struct handle_map *map = &dev->descriptor_sets;
    for (uint32_t i = 0; i < map->capacity;) {
        struct desc_set_info *s = map->values[i];
        if (!map->keys[i] || s->pool != pool) {
            i++;
            continue;
        }
        desc_layout_unref(s->layout);
        /* Removal shifts a later entry into this slot, so look at it again. */
        free(map_remove(map, map->keys[i]));
    }
    pthread_mutex_unlock(&dev->lock);
}

VKAPI_ATTR VkResult VKAPI_CALL ResetDescriptorPool(VkDevice device, VkDescriptorPool pool,
                                                   VkDescriptorPoolResetFlags flags)
{
    struct device *dev = device_from_handle(device);
    forget_descriptor_pool(dev, pool);
    return dev->ResetDescriptorPool(device, pool, flags);
}

VKAPI_ATTR void VKAPI_CALL DestroyDescriptorPool(VkDevice device, VkDescriptorPool pool,
                                                 const VkAllocationCallbacks *allocator)
{
    struct device *dev = device_from_handle(device);
    if (pool != VK_NULL_HANDLE)
        forget_descriptor_pool(dev, pool);
    dev->DestroyDescriptorPool(device, pool, allocator);
}

static uint32_t next_binding_chunk(const struct desc_layout_info *layout, bool set_known, bool has_var,
                                   uint32_t var_count, uint32_t *binding, uint32_t *array_elem,
                                   uint32_t remaining, uint32_t *next_binding_out, uint32_t *next_elem_out)
{
    if (!remaining)
        return 0;
    if (!layout) {
        uint32_t n = remaining > WRITE_STACK_MAX ? WRITE_STACK_MAX : remaining;
        *next_binding_out = *binding;
        *next_elem_out = *array_elem + n;
        return n;
    }
    uint32_t b_cur = *binding;
    uint32_t elem = *array_elem;
    uint32_t idx = 0;
    while (idx < layout->binding_count && layout->bindings[idx].binding < b_cur)
        idx++;
    while (idx < layout->binding_count) {
        const struct desc_binding_info *b = &layout->bindings[idx];
        if (b->binding > b_cur) {
            b_cur = b->binding;
            elem = 0;
        }
        uint32_t eff_count = b->variable_count ? (has_var ? var_count : (set_known ? 0 : b->count)) : b->count;
        if (elem < eff_count) {
            uint32_t avail = eff_count - elem;
            uint32_t n = remaining;
            if (n > WRITE_STACK_MAX)
                n = WRITE_STACK_MAX;
            if (n > avail)
                n = avail;
            *binding = b_cur;
            *array_elem = elem;
            uint32_t next_elem = elem + n;
            uint32_t next_binding = b_cur;
            if (next_elem >= eff_count && idx + 1 < layout->binding_count) {
                next_binding = layout->bindings[idx + 1].binding;
                next_elem = 0;
            }
            *next_binding_out = next_binding;
            *next_elem_out = next_elem;
            return n;
        }
        idx++;
        elem = 0;
    }
    return 0;
}

/* Zero-allocation fallback when fix_writes hits host OOM so raw VK_NULL_HANDLEs never reach the driver. */
static void flush_writes_chunked(struct device *dev, VkDevice device, VkCommandBuffer cmd,
                                 VkPipelineBindPoint bind_point, VkPipelineLayout layout, uint32_t set,
                                 uint32_t write_count, const VkWriteDescriptorSet *writes,
                                 uint32_t copy_count, const VkCopyDescriptorSet *copies)
{
    for (uint32_t i = 0; i < write_count; i++) {
        const VkWriteDescriptorSet *w = &writes[i];
        if (!write_has_null(w)) {
            if (cmd)
                dev->CmdPushDescriptorSet(cmd, bind_point, layout, set, 1, w);
            else
                dev->UpdateDescriptorSets(device, 1, w, 0, NULL);
            continue;
        }
        struct desc_layout_info *set_layout = NULL;
        bool set_known = false;
        bool has_var = false;
        uint32_t var_count = 0;
        if (!cmd && w->dstSet != VK_NULL_HANDLE) {
            pthread_mutex_lock(&dev->lock);
            struct desc_set_info *si = map_get(&dev->descriptor_sets, HANDLE(w->dstSet));
            if (si) {
                set_known = true;
                has_var = si->has_variable_count;
                var_count = si->variable_count;
                if (si->layout) {
                    si->layout->refcount++;
                    set_layout = si->layout;
                }
            }
            pthread_mutex_unlock(&dev->lock);
        }
        uint32_t binding = w->dstBinding;
        uint32_t elem = w->dstArrayElement;
        uint32_t offset = 0;
        uint32_t remaining = w->descriptorCount;
        while (remaining > 0) {
            uint32_t next_binding = binding;
            uint32_t next_elem = elem;
            uint32_t n = next_binding_chunk(set_layout, set_known, has_var, var_count, &binding, &elem,
                                            remaining, &next_binding, &next_elem);
            if (!n) {
                layer_log("UpdateDescriptorSets: out of host memory; skipping out-of-bounds write (%u descriptors)",
                          remaining);
                break;
            }
            VkWriteDescriptorSet single = *w;
            single.dstBinding = binding;
            single.dstArrayElement = elem;
            single.descriptorCount = n;
            union {
                VkDescriptorBufferInfo b[WRITE_STACK_MAX];
                VkBufferView v[WRITE_STACK_MAX];
                VkDescriptorImageInfo im[WRITE_STACK_MAX];
            } buf;
            if (is_buffer_type(w->descriptorType)) {
                memcpy(buf.b, w->pBufferInfo + offset, n * sizeof(*buf.b));
                for (uint32_t j = 0; j < n; j++)
                    fix_buffer(dev, &buf.b[j]);
                single.pBufferInfo = buf.b;
            } else if (is_texel_type(w->descriptorType)) {
                memcpy(buf.v, w->pTexelBufferView + offset, n * sizeof(*buf.v));
                for (uint32_t j = 0; j < n; j++)
                    fix_texel(dev, w->descriptorType, &buf.v[j]);
                single.pTexelBufferView = buf.v;
            } else {
                memcpy(buf.im, w->pImageInfo + offset, n * sizeof(*buf.im));
                for (uint32_t j = 0; j < n; j++)
                    fix_image(dev, w->descriptorType, &buf.im[j]);
                single.pImageInfo = buf.im;
            }
            if (cmd)
                dev->CmdPushDescriptorSet(cmd, bind_point, layout, set, 1, &single);
            else
                dev->UpdateDescriptorSets(device, 1, &single, 0, NULL);
            offset += n;
            remaining -= n;
            binding = next_binding;
            elem = next_elem;
        }
        if (set_layout) {
            pthread_mutex_lock(&dev->lock);
            desc_layout_unref(set_layout);
            pthread_mutex_unlock(&dev->lock);
        }
    }
    if (!cmd && copy_count)
        dev->UpdateDescriptorSets(device, 0, NULL, copy_count, copies);
}

VKAPI_ATTR void VKAPI_CALL UpdateDescriptorSets(VkDevice device, uint32_t write_count, const VkWriteDescriptorSet *writes,
                                                uint32_t copy_count, const VkCopyDescriptorSet *copies)
{
    struct device *dev = device_from_handle(device);
    pthread_mutex_lock(&dev->lock);
    void **scratch = NULL;
    uint32_t scratch_count = 0;
    bool oom = false;
    VkWriteDescriptorSet *fixed = fix_writes(dev, write_count, writes, &scratch, &scratch_count, &oom);
    pthread_mutex_unlock(&dev->lock);
    if (oom) {
        flush_writes_chunked(dev, device, VK_NULL_HANDLE, 0, VK_NULL_HANDLE, 0,
                             write_count, writes, copy_count, copies);
        return;
    }
    dev->UpdateDescriptorSets(device, write_count, fixed ? fixed : writes, copy_count, copies);
    free(fixed);
    free_scratch(scratch, scratch_count);
}

VKAPI_ATTR void VKAPI_CALL CmdPushDescriptorSet(VkCommandBuffer cmd, VkPipelineBindPoint bind_point,
                                                VkPipelineLayout layout, uint32_t set, uint32_t write_count,
                                                const VkWriteDescriptorSet *writes)
{
    struct device *dev = device_from_handle(cmd);
    pthread_mutex_lock(&dev->lock);
    void **scratch = NULL;
    uint32_t scratch_count = 0;
    bool oom = false;
    VkWriteDescriptorSet *fixed = fix_writes(dev, write_count, writes, &scratch, &scratch_count, &oom);
    pthread_mutex_unlock(&dev->lock);
    if (oom) {
        for (uint32_t i = 0; i < write_count; i++) {
            if (write_has_null(&writes[i]) && writes[i].descriptorCount > WRITE_STACK_MAX) {
                layer_log("CmdPushDescriptorSet: out of host memory; recording failure for EndCommandBuffer");
                cmd_recording_oom_mark(dev, cmd);
                return;
            }
        }
        flush_writes_chunked(dev, VK_NULL_HANDLE, cmd, bind_point, layout, set,
                             write_count, writes, 0, NULL);
        return;
    }
    dev->CmdPushDescriptorSet(cmd, bind_point, layout, set, write_count, fixed ? fixed : writes);
    free(fixed);
    free_scratch(scratch, scratch_count);
}

static size_t entry_size(VkDescriptorType t)
{
    if (is_buffer_type(t))
        return sizeof(VkDescriptorBufferInfo);
    if (is_image_type(t) || t == VK_DESCRIPTOR_TYPE_SAMPLER)
        return sizeof(VkDescriptorImageInfo);
    if (t == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK)
        return 1;
    return sizeof(uint64_t);
}

VKAPI_ATTR VkResult VKAPI_CALL CreateDescriptorUpdateTemplate(VkDevice device,
                                                              const VkDescriptorUpdateTemplateCreateInfo *info,
                                                              const VkAllocationCallbacks *allocator,
                                                              VkDescriptorUpdateTemplate *tmpl)
{
    struct device *dev = device_from_handle(device);
    struct template_info *t = calloc(1, sizeof(*t));
    if (!t) {
        *tmpl = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    t->count = info->descriptorUpdateEntryCount;
    if (t->count) {
        t->entries = calloc(t->count, sizeof(*t->entries));
        if (!t->entries) {
            free(t);
            *tmpl = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        memcpy(t->entries, info->pDescriptorUpdateEntries, t->count * sizeof(*t->entries));
    }
    for (uint32_t i = 0; i < t->count; i++) {
        const VkDescriptorUpdateTemplateEntry *e = &t->entries[i];
        size_t end = e->descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK
            ? e->offset + e->descriptorCount
            : e->offset + (e->descriptorCount ? (e->descriptorCount - 1) * e->stride : 0) + entry_size(e->descriptorType);
        if (end > t->size)
            t->size = end;
    }
    pthread_mutex_lock(&dev->lock);
    if (info->templateType == VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET &&
        info->descriptorSetLayout != VK_NULL_HANDLE) {
        struct desc_layout_info *layout = map_get(&dev->descriptor_set_layouts, HANDLE(info->descriptorSetLayout));
        if (layout) {
            layout->refcount++;
            t->layout = layout;
        }
    }
    if (!map_reserve(&dev->templates, 1)) {
        desc_layout_unref(t->layout);
        pthread_mutex_unlock(&dev->lock);
        free(t->entries);
        free(t);
        *tmpl = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    pthread_mutex_unlock(&dev->lock);

    VkResult result = dev->CreateDescriptorUpdateTemplate(device, info, allocator, tmpl);
    pthread_mutex_lock(&dev->lock);
    if (result == VK_SUCCESS) {
        map_put_reserved(&dev->templates, HANDLE(*tmpl), t);
        pthread_mutex_unlock(&dev->lock);
        return VK_SUCCESS;
    }
    map_unreserve(&dev->templates, 1);
    desc_layout_unref(t->layout);
    pthread_mutex_unlock(&dev->lock);
    free(t->entries);
    free(t);
    return result;
}

VKAPI_ATTR void VKAPI_CALL DestroyDescriptorUpdateTemplate(VkDevice device, VkDescriptorUpdateTemplate tmpl,
                                                           const VkAllocationCallbacks *allocator)
{
    struct device *dev = device_from_handle(device);
    pthread_mutex_lock(&dev->lock);
    struct template_info *t = map_remove(&dev->templates, HANDLE(tmpl));
    if (t)
        desc_layout_unref(t->layout);
    pthread_mutex_unlock(&dev->lock);
    if (t) {
        free(t->entries);
        free(t);
    }
    dev->DestroyDescriptorUpdateTemplate(device, tmpl, allocator);
}

#define TEMPLATE_STACK_SIZE 1024

/* A copy of the template's data with stand-ins for null handles; NULL when nothing changed or on OOM. */
static void *fix_template_data(struct device *dev, VkDescriptorUpdateTemplate tmpl, const void *data,
                               void *stack_buf, size_t stack_size, bool *oom)
{
    *oom = false;
    pthread_mutex_lock(&dev->lock);
    struct template_info *t = map_get(&dev->templates, (uint64_t)tmpl);
    void *copy = NULL;
    if (t && data) {
        for (uint32_t i = 0; i < t->count; i++) {
            const VkDescriptorUpdateTemplateEntry *e = &t->entries[i];
            bool buffer = is_buffer_type(e->descriptorType);
            bool image = is_image_type(e->descriptorType);
            bool texel = is_texel_type(e->descriptorType);
            if (!buffer && !image && !texel)
                continue;
            for (uint32_t j = 0; j < e->descriptorCount; j++) {
                size_t at = e->offset + (size_t)j * e->stride;
                const char *src = (const char *)(copy ? copy : data) + at;
                bool null_handle = buffer  ? ((const VkDescriptorBufferInfo *)src)->buffer == VK_NULL_HANDLE
                                   : texel ? *(const VkBufferView *)src == VK_NULL_HANDLE
                                           : ((const VkDescriptorImageInfo *)src)->imageView == VK_NULL_HANDLE;
                if (!null_handle)
                    continue;
                if (!copy) {
                    if (t->size <= stack_size) {
                        copy = stack_buf;
                    } else {
                        copy = calloc(1, t->size);
                        if (!copy) {
                            *oom = true;
                            pthread_mutex_unlock(&dev->lock);
                            return NULL;
                        }
                    }
                    memcpy(copy, data, t->size);
                }
                if (buffer)
                    fix_buffer(dev, (VkDescriptorBufferInfo *)((char *)copy + at));
                else if (texel)
                    fix_texel(dev, e->descriptorType, (VkBufferView *)((char *)copy + at));
                else
                    fix_image(dev, e->descriptorType, (VkDescriptorImageInfo *)((char *)copy + at));
            }
        }
    }
    pthread_mutex_unlock(&dev->lock);
    return copy;
}

/* Zero-allocation fallback when UpdateDescriptorSetWithTemplate hits host OOM on a large template. */
static void flush_template_chunked(struct device *dev, VkDevice device, VkDescriptorSet set,
                                   VkDescriptorUpdateTemplate tmpl, const void *data)
{
    if (!data)
        return;
    pthread_mutex_lock(&dev->lock);
    struct template_info *t = map_get(&dev->templates, HANDLE(tmpl));
    uint32_t count = t ? t->count : 0;
    struct desc_layout_info *set_layout = NULL;
    bool set_known = false;
    bool has_var = false;
    uint32_t var_count = 0;
    if (count) {
        struct desc_set_info *si = set != VK_NULL_HANDLE ? map_get(&dev->descriptor_sets, HANDLE(set)) : NULL;
        if (si) {
            set_known = true;
            has_var = si->has_variable_count;
            var_count = si->variable_count;
            set_layout = si->layout;
        }
        if (!set_layout && t)
            set_layout = t->layout;
        if (set_layout)
            set_layout->refcount++;
    }
    pthread_mutex_unlock(&dev->lock);

    for (uint32_t i = 0; i < count; i++) {
        VkDescriptorUpdateTemplateEntry e;
        pthread_mutex_lock(&dev->lock);
        t = map_get(&dev->templates, HANDLE(tmpl));
        if (!t || i >= t->count) {
            pthread_mutex_unlock(&dev->lock);
            break;
        }
        e = t->entries[i];
        pthread_mutex_unlock(&dev->lock);

        if (!e.descriptorCount)
            continue;
        if (e.descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) {
            VkWriteDescriptorSetInlineUniformBlock iub = {
                .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_INLINE_UNIFORM_BLOCK,
                .dataSize = e.descriptorCount,
                .pData = (const uint8_t *)data + e.offset,
            };
            VkWriteDescriptorSet w = {
                .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                .pNext = &iub,
                .dstSet = set,
                .dstBinding = e.dstBinding,
                .dstArrayElement = e.dstArrayElement,
                .descriptorCount = e.descriptorCount,
                .descriptorType = e.descriptorType,
            };
            dev->UpdateDescriptorSets(device, 1, &w, 0, NULL);
            continue;
        }
        uint32_t binding = e.dstBinding;
        uint32_t elem = e.dstArrayElement;
        uint32_t offset = 0;
        uint32_t remaining = e.descriptorCount;
        while (remaining > 0) {
            uint32_t next_binding = binding;
            uint32_t next_elem = elem;
            uint32_t n = next_binding_chunk(set_layout, set_known, has_var, var_count, &binding, &elem,
                                            remaining, &next_binding, &next_elem);
            if (!n) {
                layer_log("UpdateDescriptorSetWithTemplate: out of host memory; skipping out-of-bounds entry (%u descriptors)",
                          remaining);
                break;
            }
            VkWriteDescriptorSet w = {
                .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                .dstSet = set,
                .dstBinding = binding,
                .dstArrayElement = elem,
                .descriptorCount = n,
                .descriptorType = e.descriptorType,
            };
            union {
                VkDescriptorBufferInfo buf[WRITE_STACK_MAX];
                VkDescriptorImageInfo img[WRITE_STACK_MAX];
                VkBufferView views[WRITE_STACK_MAX];
#ifdef VK_KHR_acceleration_structure
                VkAccelerationStructureKHR accel[WRITE_STACK_MAX];
#endif
            } u;
#ifdef VK_KHR_acceleration_structure
            VkWriteDescriptorSetAccelerationStructureKHR as_write = {
                .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR,
                .accelerationStructureCount = n,
                .pAccelerationStructures = u.accel,
            };
#endif
            if (is_buffer_type(e.descriptorType)) {
                for (uint32_t j = 0; j < n; j++) {
                    memcpy(&u.buf[j], (const uint8_t *)data + e.offset + (size_t)(offset + j) * e.stride,
                           sizeof(u.buf[j]));
                    fix_buffer(dev, &u.buf[j]);
                }
                w.pBufferInfo = u.buf;
            } else if (is_image_type(e.descriptorType) || e.descriptorType == VK_DESCRIPTOR_TYPE_SAMPLER) {
                for (uint32_t j = 0; j < n; j++) {
                    memcpy(&u.img[j], (const uint8_t *)data + e.offset + (size_t)(offset + j) * e.stride,
                           sizeof(u.img[j]));
                    if (is_image_type(e.descriptorType))
                        fix_image(dev, e.descriptorType, &u.img[j]);
                }
                w.pImageInfo = u.img;
            } else if (is_texel_type(e.descriptorType)) {
                for (uint32_t j = 0; j < n; j++) {
                    memcpy(&u.views[j], (const uint8_t *)data + e.offset + (size_t)(offset + j) * e.stride,
                           sizeof(u.views[j]));
                    fix_texel(dev, e.descriptorType, &u.views[j]);
                }
                w.pTexelBufferView = u.views;
#ifdef VK_KHR_acceleration_structure
            } else if (e.descriptorType == VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR) {
                for (uint32_t j = 0; j < n; j++) {
                    memcpy(&u.accel[j], (const uint8_t *)data + e.offset + (size_t)(offset + j) * e.stride,
                           sizeof(u.accel[j]));
                }
                w.pNext = &as_write;
#endif
            } else {
                layer_log("UpdateDescriptorSetWithTemplate: unsupported descriptor type %d in OOM fallback",
                          (int)e.descriptorType);
                break;
            }
            dev->UpdateDescriptorSets(device, 1, &w, 0, NULL);
            offset += n;
            remaining -= n;
            binding = next_binding;
            elem = next_elem;
        }
    }
    if (set_layout) {
        pthread_mutex_lock(&dev->lock);
        desc_layout_unref(set_layout);
        pthread_mutex_unlock(&dev->lock);
    }
}

VKAPI_ATTR void VKAPI_CALL UpdateDescriptorSetWithTemplate(VkDevice device, VkDescriptorSet set,
                                                           VkDescriptorUpdateTemplate tmpl, const void *data)
{
    struct device *dev = device_from_handle(device);
    uint64_t stack_buf[TEMPLATE_STACK_SIZE / sizeof(uint64_t)];
    bool oom = false;
    void *fixed = fix_template_data(dev, tmpl, data, stack_buf, sizeof(stack_buf), &oom);
    if (oom) {
        flush_template_chunked(dev, device, set, tmpl, data);
        return;
    }
    dev->UpdateDescriptorSetWithTemplate(device, set, tmpl, fixed ? fixed : data);
    if (fixed != stack_buf)
        free(fixed);
}

VKAPI_ATTR void VKAPI_CALL CmdPushDescriptorSetWithTemplate(VkCommandBuffer cmd, VkDescriptorUpdateTemplate tmpl,
                                                            VkPipelineLayout layout, uint32_t set, const void *data)
{
    struct device *dev = device_from_handle(cmd);
    uint64_t stack_buf[TEMPLATE_STACK_SIZE / sizeof(uint64_t)];
    bool oom = false;
    void *fixed = fix_template_data(dev, tmpl, data, stack_buf, sizeof(stack_buf), &oom);
    if (oom) {
        layer_log("CmdPushDescriptorSetWithTemplate: out of host memory; recording failure for EndCommandBuffer");
        cmd_recording_oom_mark(dev, cmd);
        return;
    }
    dev->CmdPushDescriptorSetWithTemplate(cmd, tmpl, layout, set, fixed ? fixed : data);
    if (fixed != stack_buf)
        free(fixed);
}

/* Null vertex buffers read as zeros: bound to the stand-in at offset 0. */
VKAPI_ATTR void VKAPI_CALL CmdBindVertexBuffers(VkCommandBuffer cmd, uint32_t first, uint32_t count,
                                                const VkBuffer *buffers, const VkDeviceSize *offsets)
{
    struct device *dev = device_from_handle(cmd);
    VkBuffer fixed[64];
    VkDeviceSize fixed_offsets[64];
    bool any = false;
    for (uint32_t i = 0; i < count && i < 64; i++) any |= buffers[i] == VK_NULL_HANDLE;
    if (!any || count > 64) {
        dev->CmdBindVertexBuffers(cmd, first, count, buffers, offsets);
        return;
    }
    pthread_mutex_lock(&dev->lock);
    bool ready = null_resources(dev);
    pthread_mutex_unlock(&dev->lock);
    for (uint32_t i = 0; i < count; i++) {
        fixed[i] = buffers[i] == VK_NULL_HANDLE && ready ? dev->null_buffer : buffers[i];
        fixed_offsets[i] = buffers[i] == VK_NULL_HANDLE ? 0 : offsets[i];
    }
    dev->CmdBindVertexBuffers(cmd, first, count, fixed, fixed_offsets);
}

VKAPI_ATTR void VKAPI_CALL CmdBindVertexBuffers2(VkCommandBuffer cmd, uint32_t first, uint32_t count,
                                                 const VkBuffer *buffers, const VkDeviceSize *offsets,
                                                 const VkDeviceSize *sizes, const VkDeviceSize *strides)
{
    struct device *dev = device_from_handle(cmd);
    VkBuffer fixed[64];
    VkDeviceSize fixed_offsets[64], fixed_sizes[64];
    bool any = false;
    for (uint32_t i = 0; i < count && i < 64; i++) any |= buffers[i] == VK_NULL_HANDLE;
    if (!any || count > 64) {
        dev->CmdBindVertexBuffers2(cmd, first, count, buffers, offsets, sizes, strides);
        return;
    }
    pthread_mutex_lock(&dev->lock);
    bool ready = null_resources(dev);
    pthread_mutex_unlock(&dev->lock);
    for (uint32_t i = 0; i < count; i++) {
        bool null_buffer = buffers[i] == VK_NULL_HANDLE;
        fixed[i] = null_buffer && ready ? dev->null_buffer : buffers[i];
        fixed_offsets[i] = null_buffer ? 0 : offsets[i];
        fixed_sizes[i] = sizes ? (null_buffer ? NULL_BUFFER_SIZE : sizes[i]) : 0;
    }
    dev->CmdBindVertexBuffers2(cmd, first, count, fixed, fixed_offsets, sizes ? fixed_sizes : NULL, strides);
}

/* --- depthCompareOp while the depth test is off --- */

/* Per command buffer, packed into the map's value pointer so it is never NULL: bit 0 always set,
 * bit 1 the test enable is known, bit 2 the test is on, bit 3 an op was set, bit 4 the bound
 * pipeline has the compare op dynamic, bit 5 the known enable came from a pipeline's static state,
 * bits 8 and up the op. The layer only issues compare-op commands while the bound pipeline has it
 * dynamic: on a static one they would be invalid. */
enum {
    DEPTH_VALID = 1,
    DEPTH_KNOWN = 2,
    DEPTH_ON = 4,
    DEPTH_OP = 8,
    DEPTH_OP_DYNAMIC = 16,
    DEPTH_FROM_PIPELINE = 32,
    DEPTH_OP_SHIFT = 8,
};

/* Per pipeline, same packing: bit 0 always set. */
enum { PIPE_VALID = 1, PIPE_TEST_DYNAMIC = 2, PIPE_OP_DYNAMIC = 4, PIPE_TEST_ON = 8, PIPE_DEPTH_STATE = 16 };

static uintptr_t depth_state(struct device *dev, VkCommandBuffer cmd)
{
    uintptr_t state = (uintptr_t)map_get(&dev->depth_states, (uint64_t)(uintptr_t)cmd);
    return state ? state : DEPTH_VALID;
}

void depth_state_forget(struct device *dev, VkCommandBuffer cmd)
{
    pthread_mutex_lock(&dev->lock);
    map_remove(&dev->depth_states, (uint64_t)(uintptr_t)cmd);
    pthread_mutex_unlock(&dev->lock);
}

bool depth_pipeline_record(struct device *dev, VkPipeline pipeline, const VkGraphicsPipelineCreateInfo *info)
{
    /* A pipeline library, or an executable linked from libraries, takes its depth state from the libraries. Leave it
     * unrecorded: the layer then neither tracks nor sets anything for it, as for a pipeline it never saw. */
    if (pipeline_create_flags(info) & VK_PIPELINE_CREATE_LIBRARY_BIT_KHR)
        return true;
    for (const VkBaseInStructure *link = info->pNext; link; link = link->pNext) {
        if (link->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR &&
            ((const VkPipelineLibraryCreateInfoKHR *)link)->libraryCount)
            return true;
    }
    uintptr_t flags = PIPE_VALID;
    for (uint32_t i = 0; info->pDynamicState && i < info->pDynamicState->dynamicStateCount; i++) {
        VkDynamicState state = info->pDynamicState->pDynamicStates[i];
        if (state == VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE)
            flags |= PIPE_TEST_DYNAMIC;
        else if (state == VK_DYNAMIC_STATE_DEPTH_COMPARE_OP)
            flags |= PIPE_OP_DYNAMIC;
    }
    /* Without depth/stencil state (rasterizer discard, no depth attachment) the pipeline specifies no static enable. */
    if (info->pDepthStencilState) {
        flags |= PIPE_DEPTH_STATE;
        if (info->pDepthStencilState->depthTestEnable)
            flags |= PIPE_TEST_ON;
    }
    pthread_mutex_lock(&dev->lock);
    bool stored = map_put(&dev->depth_pipelines, (uint64_t)(uintptr_t)pipeline, (void *)flags);
    pthread_mutex_unlock(&dev->lock);
    return stored;
}

VKAPI_ATTR void VKAPI_CALL DestroyPipeline(VkDevice device, VkPipeline pipeline, const VkAllocationCallbacks *allocator)
{
    struct device *dev = device_from_handle(device);
    struct detached_pipeline detached;
    bool defer_destroy = pipeline_detach(dev, pipeline, &detached);
    if (!defer_destroy)
        dev->DestroyPipeline(device, pipeline, detached.use_null_alloc ? NULL : allocator);
    pipeline_release_detached(dev, &detached);
}

VKAPI_ATTR void VKAPI_CALL CmdBindPipeline(VkCommandBuffer cmd, VkPipelineBindPoint point, VkPipeline pipeline)
{
    struct device *dev = device_from_handle(cmd);
    dev->CmdBindPipeline(cmd, point, pipeline);
    if (point != VK_PIPELINE_BIND_POINT_GRAPHICS)
        return;

    pthread_mutex_lock(&dev->lock);
    uintptr_t flags = (uintptr_t)map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)pipeline);
    uintptr_t state = depth_state(dev, cmd);
    uintptr_t next = state & ~(uintptr_t)DEPTH_OP_DYNAMIC;
    if (flags & PIPE_OP_DYNAMIC)
        next |= DEPTH_OP_DYNAMIC;
    if ((flags & PIPE_DEPTH_STATE) && !(flags & PIPE_TEST_DYNAMIC)) {
        next = (next & ~(uintptr_t)DEPTH_ON) | DEPTH_KNOWN | DEPTH_FROM_PIPELINE | ((flags & PIPE_TEST_ON) ? DEPTH_ON : 0);
    } else if ((flags & PIPE_TEST_DYNAMIC) && (next & DEPTH_FROM_PIPELINE)) {
        /* A static enable made the dynamic value undefined until the application sets it again. */
        next &= ~(uintptr_t)(DEPTH_KNOWN | DEPTH_ON | DEPTH_FROM_PIPELINE);
    }
    bool stored = map_put(&dev->depth_states, (uint64_t)(uintptr_t)cmd, (void *)next);
    pthread_mutex_unlock(&dev->lock);
    if (!stored)
        cmd_recording_oom_mark(dev, cmd);

    if (!(flags & PIPE_OP_DYNAMIC) || !(next & DEPTH_KNOWN))
        return;
    if (!(next & DEPTH_ON))
        dev->CmdSetDepthCompareOp(cmd, VK_COMPARE_OP_ALWAYS);
    else if (next & DEPTH_OP)
        dev->CmdSetDepthCompareOp(cmd, (VkCompareOp)(next >> DEPTH_OP_SHIFT));
}

VKAPI_ATTR void VKAPI_CALL CmdSetDepthTestEnable(VkCommandBuffer cmd, VkBool32 enable)
{
    struct device *dev = device_from_handle(cmd);
    dev->CmdSetDepthTestEnable(cmd, enable);
    pthread_mutex_lock(&dev->lock);
    uintptr_t state = depth_state(dev, cmd);
    uintptr_t next = (state & ~(uintptr_t)(DEPTH_ON | DEPTH_FROM_PIPELINE)) | DEPTH_KNOWN | (enable ? DEPTH_ON : 0);
    bool stored = map_put(&dev->depth_states, (uint64_t)(uintptr_t)cmd, (void *)next);
    pthread_mutex_unlock(&dev->lock);
    if (!stored)
        cmd_recording_oom_mark(dev, cmd);
    if (!(state & DEPTH_OP_DYNAMIC))
        return;
    if (!enable)
        dev->CmdSetDepthCompareOp(cmd, VK_COMPARE_OP_ALWAYS);
    else if (state & DEPTH_OP)
        dev->CmdSetDepthCompareOp(cmd, (VkCompareOp)(state >> DEPTH_OP_SHIFT));
}

VKAPI_ATTR void VKAPI_CALL CmdSetDepthCompareOp(VkCommandBuffer cmd, VkCompareOp op)
{
    struct device *dev = device_from_handle(cmd);
    pthread_mutex_lock(&dev->lock);
    uintptr_t state = depth_state(dev, cmd);
    uintptr_t next = (state & ~((uintptr_t)-1 << DEPTH_OP_SHIFT)) | DEPTH_OP | ((uintptr_t)op << DEPTH_OP_SHIFT);
    bool stored = map_put(&dev->depth_states, (uint64_t)(uintptr_t)cmd, (void *)next);
    pthread_mutex_unlock(&dev->lock);
    if (!stored)
        cmd_recording_oom_mark(dev, cmd);
    bool off = (state & DEPTH_KNOWN) && !(state & DEPTH_ON);
    dev->CmdSetDepthCompareOp(cmd, off ? VK_COMPARE_OP_ALWAYS : op);
}
