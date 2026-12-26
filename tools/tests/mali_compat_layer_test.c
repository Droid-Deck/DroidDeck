#include "mali_compat.h"

#include <assert.h>
#include <spirv/unified1/spirv.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>

#define BCDEC_IMPLEMENTATION
#define BCDEC_STATIC
#define BCDEC_BC4BC5_PRECISE
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-function"
#include "bcdec.h"
#pragma GCC diagnostic pop

VKAPI_ATTR VkResult VKAPI_CALL vkNegotiateLoaderLayerInterfaceVersion(VkNegotiateLayerInterface *interface);

struct object { void *dispatch; };
static int instance_table, device_table;
static struct object mock_instance = {&instance_table};
static struct object mock_lacking = {&instance_table}, mock_capable = {&instance_table};
static struct object mock_device = {&device_table}, mock_command_buffer = {&device_table};

static VkBool32 driver_saw_dual_source;
static bool mock_maintenance4_enabled;
static uint32_t *driver_code;
static size_t driver_code_count;
static VkPipelineColorBlendAttachmentState driver_attachments[4];
static uint32_t driver_attachment_count;
static VkColorBlendEquationEXT driver_equations[4];
static uint32_t driver_equation_count;
static VkCompareOp driver_depth_op, driver_pipeline_depth_op;
static VkBool32 driver_depth_test;
static uint32_t driver_depth_op_calls, driver_next_pipeline = 0x2000;
static VkPipeline driver_destroyed_pipeline;

#define MAIN 1
#define VOID 2
#define FUNCTION 3
#define FLOAT 4
#define VEC4 5
#define OUTPUT_VEC4 6
#define COLOR 7
#define SECOND 8
#define ONE 9
#define ONES 10
#define OUTPUT_FLOAT 11
#define UINT 12
#define ZERO 13
#define LABEL 14
#define CHANNEL 15
#define BOUND 16

struct spirv { uint32_t w[256]; size_t n; };

static void op(struct spirv *s, SpvOp code, uint32_t count, const uint32_t *operands)
{
    s->w[s->n++] = (count + 1) << 16 | code;
    for (uint32_t i = 0; i < count; i++)
        s->w[s->n++] = operands[i];
}

#define OP(s, code, ...) \
    do { \
        const uint32_t operands_[] = {__VA_ARGS__}; \
        op(s, code, sizeof(operands_) / sizeof(operands_[0]), operands_); \
    } while (0)

static void fragment_shader(struct spirv *s, uint32_t version, bool dual_source)
{
    s->n = 0;
    const uint32_t header[5] = {SpvMagicNumber, version, 0, BOUND, 0};
    memcpy(s->w, header, sizeof(header));
    s->n = 5;
    OP(s, SpvOpCapability, SpvCapabilityShader);
    OP(s, SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450);
    OP(s, SpvOpEntryPoint, SpvExecutionModelFragment, MAIN, 0x6e69616d, 0, COLOR, SECOND);
    OP(s, SpvOpExecutionMode, MAIN, SpvExecutionModeOriginUpperLeft);
    OP(s, SpvOpDecorate, COLOR, SpvDecorationLocation, 0);
    if (dual_source) {
        OP(s, SpvOpDecorate, COLOR, SpvDecorationIndex, 0);
        OP(s, SpvOpDecorate, SECOND, SpvDecorationLocation, 0);
        OP(s, SpvOpDecorate, SECOND, SpvDecorationIndex, 1);
    } else {
        OP(s, SpvOpDecorate, SECOND, SpvDecorationLocation, 1);
    }
    OP(s, SpvOpTypeVoid, VOID);
    OP(s, SpvOpTypeFunction, FUNCTION, VOID);
    OP(s, SpvOpTypeFloat, FLOAT, 32);
    OP(s, SpvOpTypeVector, VEC4, FLOAT, 4);
    OP(s, SpvOpTypePointer, OUTPUT_VEC4, SpvStorageClassOutput, VEC4);
    OP(s, SpvOpTypePointer, OUTPUT_FLOAT, SpvStorageClassOutput, FLOAT);
    OP(s, SpvOpTypeInt, UINT, 32, 0);
    OP(s, SpvOpConstant, FLOAT, ONE, 0x3f800000);
    OP(s, SpvOpConstantComposite, VEC4, ONES, ONE, ONE, ONE, ONE);
    OP(s, SpvOpConstant, UINT, ZERO, 0);
    OP(s, SpvOpVariable, OUTPUT_VEC4, COLOR, SpvStorageClassOutput);
    OP(s, SpvOpVariable, OUTPUT_VEC4, SECOND, SpvStorageClassOutput);
    OP(s, SpvOpFunction, VOID, MAIN, SpvFunctionControlMaskNone, FUNCTION);
    OP(s, SpvOpLabel, LABEL);
    OP(s, SpvOpStore, COLOR, ONES);
    OP(s, SpvOpStore, SECOND, ONES);
    OP(s, SpvOpAccessChain, OUTPUT_FLOAT, CHANNEL, SECOND, ZERO);
    OP(s, SpvOpStore, CHANNEL, ONE);
    s->w[s->n++] = 1u << 16 | SpvOpReturn;
    s->w[s->n++] = 1u << 16 | SpvOpFunctionEnd;
}

static const uint32_t *find(const uint32_t *w, size_t count, SpvOp code, uint32_t position, uint32_t value)
{
    for (size_t i = 5; i < count; i += w[i] >> 16) {
        if ((w[i] & 0xffff) == code && (w[i] >> 16) > position && w[i + position] == value)
            return &w[i];
    }
    return NULL;
}

static uint32_t storage_of(const uint32_t *w, size_t count, uint32_t pointer_type)
{
    const uint32_t *type = find(w, count, SpvOpTypePointer, 1, pointer_type);
    assert(type);
    return type[2];
}

static bool in_interface(const uint32_t *w, size_t count, uint32_t id)
{
    const uint32_t *entry = find(w, count, SpvOpEntryPoint, 2, MAIN);
    assert(entry);
    for (uint32_t i = 5; i < entry[0] >> 16; i++) {
        if (entry[i] == id)
            return true;
    }
    return false;
}

static void save(const char *directory, const char *name, const uint32_t *words, size_t count)
{
    if (!directory)
        return;
    char path[512];
    snprintf(path, sizeof(path), "%s/%s", directory, name);
    FILE *file = fopen(path, "wb");
    assert(file);
    assert(fwrite(words, sizeof(uint32_t), count, file) == count);
    fclose(file);
}

static void check_stripped(const uint32_t *w, size_t count, bool second_listed)
{
    assert(!spirv_uses_dual_source(w, count));
    const uint32_t *second = find(w, count, SpvOpVariable, 2, SECOND);
    const uint32_t *color = find(w, count, SpvOpVariable, 2, COLOR);
    assert(second && second[3] == SpvStorageClassPrivate);
    assert(storage_of(w, count, second[1]) == SpvStorageClassPrivate);
    assert(color && color[3] == SpvStorageClassOutput && color[1] == OUTPUT_VEC4);
    assert(!find(w, count, SpvOpDecorate, 1, SECOND));
    const uint32_t *location = find(w, count, SpvOpDecorate, 1, COLOR);
    assert(location && location[2] == SpvDecorationLocation && location[3] == 0);
    const uint32_t *channel = find(w, count, SpvOpAccessChain, 2, CHANNEL);
    assert(channel && storage_of(w, count, channel[1]) == SpvStorageClassPrivate);
    assert(storage_of(w, count, OUTPUT_FLOAT) == SpvStorageClassOutput);
    assert(in_interface(w, count, COLOR));
    assert(in_interface(w, count, SECOND) == second_listed);
}

static void test_spirv(const char *directory)
{
    struct spirv dual, plain;
    struct spirv_code out;

    fragment_shader(&dual, 0x00010000, true);
    save(directory, "dual-1.0.spv", dual.w, dual.n);
    assert(spirv_uses_dual_source(dual.w, dual.n));
    assert(spirv_strip_dual_source(dual.w, dual.n, &out));
    check_stripped(out.words, out.count, false);
    save(directory, "stripped-1.0.spv", out.words, out.count);
    free(out.words);

    fragment_shader(&dual, 0x00010400, true);
    assert(spirv_strip_dual_source(dual.w, dual.n, &out));
    check_stripped(out.words, out.count, true);
    save(directory, "stripped-1.4.spv", out.words, out.count);
    free(out.words);

    fragment_shader(&plain, 0x00010000, false);
    save(directory, "plain-1.0.spv", plain.w, plain.n);
    assert(!spirv_uses_dual_source(plain.w, plain.n));
    assert(spirv_strip_dual_source(plain.w, plain.n, &out));
    assert(out.count == plain.n && !memcmp(out.words, plain.w, plain.n * sizeof(uint32_t)));
    free(out.words);

    uint32_t truncated[5] = {SpvMagicNumber, 0x00010000, 0, BOUND, 0};
    assert(!spirv_uses_dual_source(truncated, 5));
    assert(!spirv_strip_dual_source(truncated, 5, &out));
}

static void test_handle_map_null_key(void)
{
    struct handle_map map = {0};
    int first, second;
    map_put(&map, 0x1000, &first);
    map_put(&map, 0x2000, &second);
    for (int i = 0; i < 1000; i++)
        assert(!map_remove(&map, 0));
    map_put(&map, 0, &first);
    assert(map.count == 2 && !map_get(&map, 0));
    for (uint64_t key = 1; key <= 30; key++) {
        map_put(&map, 0x100000 + key, &first);
        assert(map_remove(&map, 0x100000 + key) == &first);
    }
    assert(map.count == 2 && map.capacity == 64);
    assert(map_get(&map, 0x1000) == &first && map_get(&map, 0x2000) == &second);
    map_free(&map);
}

static int zink_instance_table;
static struct object mock_zink_instance = {&zink_instance_table};
static struct object mock_arm = {&instance_table};
static struct object mock_zink_arm = {&zink_instance_table}, mock_zink_other = {&zink_instance_table};

static VkResult VKAPI_CALL mock_create_instance(const VkInstanceCreateInfo *info, const VkAllocationCallbacks *allocator,
                                                VkInstance *instance)
{
    const VkApplicationInfo *app = info->pApplicationInfo;
    bool zink = app && app->pEngineName && !strcmp(app->pEngineName, "mesa zink");
    *instance = (VkInstance)(zink ? &mock_zink_instance : &mock_instance);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_instance(VkInstance instance, const VkAllocationCallbacks *allocator) {}

static VkResult VKAPI_CALL mock_extensions(VkPhysicalDevice physical, const char *layer, uint32_t *count,
                                           VkExtensionProperties *properties)
{
    *count = 0;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_features(VkPhysicalDevice physical, VkPhysicalDeviceFeatures *features)
{
    memset(features, 0, sizeof(*features));
    features->dualSrcBlend = physical == (VkPhysicalDevice)&mock_capable;
    features->geometryShader = VK_TRUE;
}

static void VKAPI_CALL mock_features2(VkPhysicalDevice physical, VkPhysicalDeviceFeatures2 *features)
{
    mock_features(physical, &features->features);
}

static void VKAPI_CALL mock_properties(VkPhysicalDevice physical, VkPhysicalDeviceProperties *properties)
{
    memset(properties, 0, sizeof(*properties));
    strcpy(properties->deviceName, "mock");
    bool arm = physical == (VkPhysicalDevice)&mock_arm || physical == (VkPhysicalDevice)&mock_zink_arm;
    properties->vendorID = arm ? 0x13b5 : 0;
    properties->limits.maxFragmentDualSrcAttachments = physical == (VkPhysicalDevice)&mock_capable;
    properties->limits.maxBoundDescriptorSets = 15;
}

static void VKAPI_CALL mock_properties2(VkPhysicalDevice physical, VkPhysicalDeviceProperties2 *properties)
{
    mock_properties(physical, &properties->properties);
    for (VkBaseOutStructure *s = properties->pNext; s; s = s->pNext) {
        if (s->sType != VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRM_PROPERTIES_EXT)
            continue;
        VkPhysicalDeviceDrmPropertiesEXT *drm = (VkPhysicalDeviceDrmPropertiesEXT *)s;
        bool own = physical == (VkPhysicalDevice)&mock_capable;
        drm->hasPrimary = drm->hasRender = own;
        drm->primaryMajor = drm->renderMajor = own ? 226 : 0;
        drm->primaryMinor = 0;
        drm->renderMinor = own ? 128 : 0;
    }
}

static void VKAPI_CALL mock_memory_properties(VkPhysicalDevice physical, VkPhysicalDeviceMemoryProperties *properties)
{
    memset(properties, 0, sizeof(*properties));
    properties->memoryTypeCount = 1;
    properties->memoryTypes[0].propertyFlags =
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    properties->memoryHeapCount = 1;
    properties->memoryHeaps[0].size = 256u << 20;
}

static void VKAPI_CALL mock_format_properties2(VkPhysicalDevice physical, VkFormat format, VkFormatProperties2 *out)
{
    memset(&out->formatProperties, 0, sizeof(out->formatProperties));
}

static VkResult VKAPI_CALL mock_image_format_properties2(VkPhysicalDevice physical,
                                                         const VkPhysicalDeviceImageFormatInfo2 *info,
                                                         VkImageFormatProperties2 *properties)
{
    return VK_ERROR_FORMAT_NOT_SUPPORTED;
}

static VkResult VKAPI_CALL mock_create_device(VkPhysicalDevice physical, const VkDeviceCreateInfo *info,
                                              const VkAllocationCallbacks *allocator, VkDevice *device)
{
    driver_saw_dual_source = info->pEnabledFeatures && info->pEnabledFeatures->dualSrcBlend;
    mock_maintenance4_enabled = false;
    for (uint32_t i = 0; i < info->enabledExtensionCount; i++)
        if (!strcmp(info->ppEnabledExtensionNames[i], VK_KHR_MAINTENANCE_4_EXTENSION_NAME))
            mock_maintenance4_enabled = true;
    for (const VkBaseInStructure *p = info->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 &&
            ((const VkPhysicalDeviceFeatures2 *)p)->features.dualSrcBlend)
            driver_saw_dual_source = VK_TRUE;
    }
    VkPhysicalDeviceFeatures supported;
    mock_features(physical, &supported);
    if (driver_saw_dual_source && !supported.dualSrcBlend)
        return VK_ERROR_FEATURE_NOT_PRESENT;
    *device = (VkDevice)&mock_device;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_device(VkDevice device, const VkAllocationCallbacks *allocator) {}

static void capture_code(const uint32_t *words, size_t size)
{
    free(driver_code);
    driver_code_count = size / sizeof(uint32_t);
    driver_code = malloc(size);
    memcpy(driver_code, words, size);
}

static VkResult VKAPI_CALL mock_create_shader_module(VkDevice device, const VkShaderModuleCreateInfo *info,
                                                     const VkAllocationCallbacks *allocator, VkShaderModule *module)
{
    capture_code(info->pCode, info->codeSize);
    *module = (VkShaderModule)0x1000;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_shader_module(VkDevice device, VkShaderModule module,
                                                  const VkAllocationCallbacks *allocator) {}

static VkResult VKAPI_CALL mock_create_graphics_pipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                          const VkGraphicsPipelineCreateInfo *infos,
                                                          const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    const VkPipelineColorBlendStateCreateInfo *blend = infos[0].pColorBlendState;
    driver_attachment_count = blend->attachmentCount;
    memcpy(driver_attachments, blend->pAttachments, blend->attachmentCount * sizeof(*driver_attachments));
    const VkShaderModuleCreateInfo *module = infos[0].pStages[0].pNext;
    assert(module && module->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO);
    capture_code(module->pCode, module->codeSize);
    if (infos[0].pDepthStencilState)
        driver_pipeline_depth_op = infos[0].pDepthStencilState->depthCompareOp;
    pipelines[0] = (VkPipeline)(uintptr_t)driver_next_pipeline++;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_bind_pipeline(VkCommandBuffer cmd, VkPipelineBindPoint point, VkPipeline pipeline) {}

static void VKAPI_CALL mock_destroy_pipeline(VkDevice device, VkPipeline pipeline,
                                             const VkAllocationCallbacks *allocator)
{
    driver_destroyed_pipeline = pipeline;
}

static VkResult VKAPI_CALL mock_begin_command_buffer(VkCommandBuffer cmd, const VkCommandBufferBeginInfo *info)
{
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_set_depth_test(VkCommandBuffer cmd, VkBool32 enable)
{
    driver_depth_test = enable;
}

static void VKAPI_CALL mock_set_depth_op(VkCommandBuffer cmd, VkCompareOp op)
{
    driver_depth_op = op;
    driver_depth_op_calls++;
}

static void VKAPI_CALL mock_set_blend_equation(VkCommandBuffer cmd, uint32_t first, uint32_t count,
                                               const VkColorBlendEquationEXT *equations)
{
    for (uint32_t i = 0; i < count; i++)
        driver_equations[first + i] = equations[i];
    if (first + count > driver_equation_count)
        driver_equation_count = first + count;
}

static const VkRenderingInfo *caller_rendering_info;
static bool driver_got_caller_info;
static VkRenderingInfo driver_rendering;

static void VKAPI_CALL mock_begin_rendering(VkCommandBuffer cmd, const VkRenderingInfo *info)
{
    driver_got_caller_info = info == caller_rendering_info;
    driver_rendering = *info;
}

struct mock_mem {
    uint8_t *data;
    VkDeviceSize size;
    bool used;
};

struct mock_buf {
    VkDeviceSize size;
    struct mock_mem *mem;
    VkDeviceSize offset;
    bool used;
};

static struct mock_mem mock_mems[32];
static struct mock_buf mock_bufs[32];
static uint64_t mock_next_handle = 0x10000;
static const uint8_t *driver_copy_src;
static VkBufferImageCopy driver_copy_region;
static uint32_t driver_copy_count;
static VkFormat driver_image_format;

static VkResult VKAPI_CALL mock_create_image(VkDevice device, const VkImageCreateInfo *info,
                                             const VkAllocationCallbacks *allocator, VkImage *image)
{
    driver_image_format = info->format;
    *image = (VkImage)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_image(VkDevice device, VkImage image, const VkAllocationCallbacks *allocator) {}

static VkResult VKAPI_CALL mock_create_buffer(VkDevice device, const VkBufferCreateInfo *info,
                                              const VkAllocationCallbacks *allocator, VkBuffer *buffer)
{
    for (size_t i = 0; i < 32; i++) {
        if (!mock_bufs[i].used) {
            mock_bufs[i] = (struct mock_buf){.size = info->size, .used = true};
            *buffer = (VkBuffer)&mock_bufs[i];
            return VK_SUCCESS;
        }
    }
    return VK_ERROR_OUT_OF_HOST_MEMORY;
}

static void VKAPI_CALL mock_destroy_buffer(VkDevice device, VkBuffer buffer, const VkAllocationCallbacks *allocator)
{
    if (buffer)
        ((struct mock_buf *)buffer)->used = false;
}

static void VKAPI_CALL mock_get_buffer_memory_requirements(VkDevice device, VkBuffer buffer,
                                                           VkMemoryRequirements *req)
{
    memset(req, 0, sizeof(*req));
    req->size = ((struct mock_buf *)buffer)->size;
    req->alignment = 64;
    req->memoryTypeBits = 1;
}

static VkResult VKAPI_CALL mock_allocate_memory(VkDevice device, const VkMemoryAllocateInfo *info,
                                                const VkAllocationCallbacks *allocator, VkDeviceMemory *memory)
{
    for (size_t i = 0; i < 32; i++) {
        if (!mock_mems[i].used) {
            mock_mems[i].data = calloc(1, info->allocationSize);
            mock_mems[i].size = info->allocationSize;
            mock_mems[i].used = true;
            *memory = (VkDeviceMemory)&mock_mems[i];
            return VK_SUCCESS;
        }
    }
    return VK_ERROR_OUT_OF_HOST_MEMORY;
}

static void VKAPI_CALL mock_free_memory(VkDevice device, VkDeviceMemory memory, const VkAllocationCallbacks *allocator)
{
    if (memory) {
        struct mock_mem *m = (struct mock_mem *)memory;
        free(m->data);
        memset(m, 0, sizeof(*m));
    }
}

static VkResult VKAPI_CALL mock_bind_buffer_memory(VkDevice device, VkBuffer buffer, VkDeviceMemory memory,
                                                   VkDeviceSize offset)
{
    struct mock_buf *b = (struct mock_buf *)buffer;
    b->mem = (struct mock_mem *)memory;
    b->offset = offset;
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_map_memory(VkDevice device, VkDeviceMemory memory, VkDeviceSize offset,
                                           VkDeviceSize size, VkMemoryMapFlags flags, void **data)
{
    struct mock_mem *m = (struct mock_mem *)memory;
    *data = m->data + offset;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_unmap_memory(VkDevice device, VkDeviceMemory memory) {}

static VkResult VKAPI_CALL mock_allocate_command_buffers(VkDevice device, const VkCommandBufferAllocateInfo *info,
                                                         VkCommandBuffer *buffers)
{
    for (uint32_t i = 0; i < info->commandBufferCount; i++)
        buffers[i] = (VkCommandBuffer)&mock_command_buffer;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_free_command_buffers(VkDevice device, VkCommandPool pool, uint32_t count,
                                                 const VkCommandBuffer *buffers) {}

static VkResult VKAPI_CALL mock_reset_command_buffer(VkCommandBuffer cmd, VkCommandBufferResetFlags flags)
{
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_command_pool(VkDevice device, VkCommandPool pool,
                                                 const VkAllocationCallbacks *allocator) {}

static void VKAPI_CALL mock_cmd_copy_buffer_to_image(VkCommandBuffer cmd, VkBuffer buffer, VkImage image,
                                                     VkImageLayout layout, uint32_t count,
                                                     const VkBufferImageCopy *regions)
{
    struct mock_buf *b = (struct mock_buf *)buffer;
    driver_copy_src = b->mem->data + b->offset;
    driver_copy_region = regions[0];
    driver_copy_count = count;
}

static void VKAPI_CALL mock_cmd_copy_buffer_to_image2(VkCommandBuffer cmd, const VkCopyBufferToImageInfo2 *info) {}

#define MOCK(name, function) if (!strcmp(requested, name)) return (PFN_vkVoidFunction)function
static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL mock_gipa(VkInstance instance, const char *requested)
{
    MOCK("vkCreateInstance", mock_create_instance);
    MOCK("vkDestroyInstance", mock_destroy_instance);
    MOCK("vkCreateDevice", mock_create_device);
    MOCK("vkEnumerateDeviceExtensionProperties", mock_extensions);
    MOCK("vkGetPhysicalDeviceFeatures", mock_features);
    MOCK("vkGetPhysicalDeviceFeatures2", mock_features2);
    MOCK("vkGetPhysicalDeviceProperties", mock_properties);
    MOCK("vkGetPhysicalDeviceProperties2", mock_properties2);
    MOCK("vkGetPhysicalDeviceMemoryProperties", mock_memory_properties);
    MOCK("vkGetPhysicalDeviceFormatProperties2", mock_format_properties2);
    MOCK("vkGetPhysicalDeviceImageFormatProperties2", mock_image_format_properties2);
    return NULL;
}

static void VKAPI_CALL mock_buffer_requirements_khr(VkDevice device, const VkDeviceBufferMemoryRequirements *info,
                                                     VkMemoryRequirements2 *requirements);

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL mock_gdpa(VkDevice device, const char *requested)
{
    MOCK("vkDestroyDevice", mock_destroy_device);
    MOCK("vkCreateShaderModule", mock_create_shader_module);
    MOCK("vkDestroyShaderModule", mock_destroy_shader_module);
    MOCK("vkCreateGraphicsPipelines", mock_create_graphics_pipelines);
    MOCK("vkCmdBeginRendering", mock_begin_rendering);
    MOCK("vkCmdBeginRenderingKHR", mock_begin_rendering);
    MOCK("vkCmdSetColorBlendEquationEXT", mock_set_blend_equation);
    MOCK("vkBeginCommandBuffer", mock_begin_command_buffer);
    MOCK("vkCmdSetDepthTestEnable", mock_set_depth_test);
    MOCK("vkCmdSetDepthCompareOp", mock_set_depth_op);
    MOCK("vkCmdBindPipeline", mock_bind_pipeline);
    MOCK("vkDestroyPipeline", mock_destroy_pipeline);
    if (!strcmp(requested, "vkGetDeviceBufferMemoryRequirementsKHR"))
        return mock_maintenance4_enabled ? (PFN_vkVoidFunction)mock_buffer_requirements_khr : NULL;
    MOCK("vkNotARealCommandKHR", mock_begin_command_buffer);
    MOCK("vkCreateImage", mock_create_image);
    MOCK("vkDestroyImage", mock_destroy_image);
    MOCK("vkCreateBuffer", mock_create_buffer);
    MOCK("vkDestroyBuffer", mock_destroy_buffer);
    MOCK("vkGetBufferMemoryRequirements", mock_get_buffer_memory_requirements);
    MOCK("vkAllocateMemory", mock_allocate_memory);
    MOCK("vkFreeMemory", mock_free_memory);
    MOCK("vkBindBufferMemory", mock_bind_buffer_memory);
    MOCK("vkMapMemory", mock_map_memory);
    MOCK("vkUnmapMemory", mock_unmap_memory);
    MOCK("vkAllocateCommandBuffers", mock_allocate_command_buffers);
    MOCK("vkFreeCommandBuffers", mock_free_command_buffers);
    MOCK("vkResetCommandBuffer", mock_reset_command_buffer);
    MOCK("vkDestroyCommandPool", mock_destroy_command_pool);
    MOCK("vkCmdCopyBufferToImage", mock_cmd_copy_buffer_to_image);
    MOCK("vkCmdCopyBufferToImage2", mock_cmd_copy_buffer_to_image2);
    return NULL;
}

static void VKAPI_CALL mock_buffer_requirements_khr(VkDevice device, const VkDeviceBufferMemoryRequirements *info,
                                                     VkMemoryRequirements2 *requirements)
{
    requirements->memoryRequirements.memoryTypeBits = 1;
}

static PFN_vkGetInstanceProcAddr layer_gipa;
static PFN_vkGetDeviceProcAddr layer_gdpa;

static VkResult create_device_with_extensions(VkPhysicalDevice physical, const void *chain,
                                              const VkPhysicalDeviceFeatures *enabled,
                                              const char *const *extensions, uint32_t extension_count,
                                              VkDevice *device)
{
    VkLayerDeviceLink link = {NULL, mock_gipa, mock_gdpa};
    VkLayerDeviceCreateInfo loader = {VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO, chain, VK_LAYER_LINK_INFO, {&link}};
    VkDeviceCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .pNext = &loader,
        .enabledExtensionCount = extension_count, .ppEnabledExtensionNames = extensions,
        .pEnabledFeatures = enabled,
    };
    PFN_vkCreateDevice create = (PFN_vkCreateDevice)layer_gipa((VkInstance)&mock_instance, "vkCreateDevice");
    return create(physical, &info, NULL, device);
}

static VkResult create_device(VkPhysicalDevice physical, const void *chain, const VkPhysicalDeviceFeatures *enabled,
                              VkDevice *device)
{
    return create_device_with_extensions(physical, chain, enabled, NULL, 0, device);
}

static void destroy_device(VkDevice device)
{
    ((PFN_vkDestroyDevice)layer_gdpa(device, "vkDestroyDevice"))(device, NULL);
}

static void test_geometry_shader_hidden_from_zink(void)
{
    VkPhysicalDeviceFeatures features;
    PFN_vkGetPhysicalDeviceFeatures plain_features =
        (PFN_vkGetPhysicalDeviceFeatures)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceFeatures");
    PFN_vkGetPhysicalDeviceFeatures2 plain_features2 =
        (PFN_vkGetPhysicalDeviceFeatures2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceFeatures2");
    VkPhysicalDeviceFeatures2 queried = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    plain_features((VkPhysicalDevice)&mock_lacking, &features);
    assert(features.geometryShader);
    plain_features((VkPhysicalDevice)&mock_arm, &features);
    assert(features.geometryShader);
    plain_features2((VkPhysicalDevice)&mock_arm, &queried);
    assert(queried.features.geometryShader);

    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .pEngineName = "mesa zink"};
    VkLayerInstanceLink link = {NULL, mock_gipa, NULL};
    VkLayerInstanceCreateInfo loader = {VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO, NULL, VK_LAYER_LINK_INFO, {&link}};
    VkInstanceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pNext = &loader,
                                 .pApplicationInfo = &app};
    VkInstance zink;
    assert(((PFN_vkCreateInstance)layer_gipa(NULL, "vkCreateInstance"))(&info, NULL, &zink) == VK_SUCCESS);
    assert(zink == (VkInstance)&mock_zink_instance);
    PFN_vkGetPhysicalDeviceFeatures zink_features =
        (PFN_vkGetPhysicalDeviceFeatures)layer_gipa(zink, "vkGetPhysicalDeviceFeatures");
    PFN_vkGetPhysicalDeviceFeatures2 zink_features2 =
        (PFN_vkGetPhysicalDeviceFeatures2)layer_gipa(zink, "vkGetPhysicalDeviceFeatures2");
    zink_features((VkPhysicalDevice)&mock_zink_arm, &features);
    assert(!features.geometryShader && features.dualSrcBlend);
    zink_features2((VkPhysicalDevice)&mock_zink_arm, &queried);
    assert(!queried.features.geometryShader && queried.features.dualSrcBlend);
    zink_features((VkPhysicalDevice)&mock_zink_other, &features);
    assert(features.geometryShader);

    setenv("DROIDDECK_MALI_COMPAT_NO_GS", "0", 1);
    zink_features((VkPhysicalDevice)&mock_zink_arm, &features);
    assert(features.geometryShader);
    setenv("DROIDDECK_MALI_COMPAT_NO_GS", "1", 1);
    plain_features((VkPhysicalDevice)&mock_lacking, &features);
    assert(!features.geometryShader);
    unsetenv("DROIDDECK_MALI_COMPAT_NO_GS");
    ((PFN_vkDestroyInstance)layer_gipa(zink, "vkDestroyInstance"))(zink, NULL);
}

static const VkPipelineColorBlendAttachmentState dual_attachment = {
    VK_TRUE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR, VK_BLEND_OP_ADD,
    VK_BLEND_FACTOR_SRC1_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA, VK_BLEND_OP_ADD, 0xf,
};

static const VkPipelineColorBlendAttachmentState plain_attachment = {
    VK_TRUE, VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_CONSTANT_ALPHA, VK_BLEND_OP_ADD,
    VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA, VK_BLEND_OP_ADD, 0xf,
};

static void create_pipeline(VkDevice device, VkPipelineColorBlendAttachmentState *attachments,
                            VkShaderModuleCreateInfo *module)
{
    VkPipelineShaderStageCreateInfo stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, module, 0,
                                             VK_SHADER_STAGE_FRAGMENT_BIT, VK_NULL_HANDLE, "main", NULL};
    VkPipelineColorBlendStateCreateInfo blend = {VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, NULL, 0,
                                                 VK_FALSE, VK_LOGIC_OP_COPY, 2, attachments, {0}};
    VkGraphicsPipelineCreateInfo info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 1,
                                         .pStages = &stage, .pColorBlendState = &blend};
    VkPipeline pipeline;
    PFN_vkCreateGraphicsPipelines create =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    assert(create(device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline) == VK_SUCCESS);
    assert(stage.pNext == module && blend.pAttachments == attachments);
}

static bool same_attachment(const VkPipelineColorBlendAttachmentState *a, const VkPipelineColorBlendAttachmentState *b)
{
    return !memcmp(a, b, sizeof(*a));
}

static void begin_rendering(PFN_vkCmdBeginRendering begin, VkCommandBuffer cmd, const VkRenderingInfo *info)
{
    caller_rendering_info = info;
    begin(cmd, info);
}

static void test_empty_render_pass(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    PFN_vkCmdBeginRendering begin = (PFN_vkCmdBeginRendering)layer_gdpa(device, "vkCmdBeginRendering");
    PFN_vkCmdBeginRendering begin_khr = (PFN_vkCmdBeginRendering)layer_gdpa(device, "vkCmdBeginRenderingKHR");
    assert((PFN_vkVoidFunction)begin != (PFN_vkVoidFunction)mock_begin_rendering);
    assert((PFN_vkVoidFunction)begin_khr != (PFN_vkVoidFunction)mock_begin_rendering);
    VkCommandBuffer cmd = (VkCommandBuffer)&mock_command_buffer;

    VkRenderingInfo empty = {.sType = VK_STRUCTURE_TYPE_RENDERING_INFO, .renderArea = {{0, 0}, {32768, 32768}},
                             .layerCount = 256};
    begin_rendering(begin, cmd, &empty);
    assert(!driver_got_caller_info && driver_rendering.layerCount == 1);
    assert(driver_rendering.renderArea.extent.width == 4096 && driver_rendering.renderArea.extent.height == 4096);
    assert(empty.renderArea.extent.width == 32768 && empty.layerCount == 256);

    VkRenderingAttachmentInfo color = {.sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO,
                                       .imageView = (VkImageView)0x3000};
    VkRenderingInfo drawn = empty;
    drawn.colorAttachmentCount = 1;
    drawn.pColorAttachments = &color;
    begin_rendering(begin_khr, cmd, &drawn);
    assert(driver_got_caller_info);

    VkRenderingAttachmentInfo unused = {.sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO};
    drawn.pColorAttachments = &unused;
    drawn.pDepthAttachment = &unused;
    drawn.pStencilAttachment = &unused;
    begin_rendering(begin_khr, cmd, &drawn);
    assert(!driver_got_caller_info && driver_rendering.renderArea.extent.width == 4096);

    VkRenderingInfo screen = {.sType = VK_STRUCTURE_TYPE_RENDERING_INFO, .renderArea = {{0, 0}, {1602, 720}},
                              .layerCount = 1};
    begin_rendering(begin, cmd, &screen);
    assert(driver_got_caller_info);

    VkRenderingInfo multiview = empty;
    multiview.viewMask = 3;
    begin_rendering(begin, cmd, &multiview);
    assert(driver_rendering.renderArea.extent.height == 4096 && driver_rendering.viewMask == 3);
    assert(driver_rendering.layerCount == 256);
    multiview.renderArea.extent = screen.renderArea.extent;
    begin_rendering(begin, cmd, &multiview);
    assert(driver_got_caller_info);
    destroy_device(device);
}

static void test_lacking_device(void)
{
    VkPhysicalDevice physical = (VkPhysicalDevice)&mock_lacking;
    VkPhysicalDeviceFeatures features;
    ((PFN_vkGetPhysicalDeviceFeatures)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceFeatures"))(physical,
                                                                                                         &features);
    assert(features.dualSrcBlend);
    VkPhysicalDeviceFeatures2 queried = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    ((PFN_vkGetPhysicalDeviceFeatures2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceFeatures2"))(physical,
                                                                                                           &queried);
    assert(queried.features.dualSrcBlend);
    VkPhysicalDeviceProperties properties;
    ((PFN_vkGetPhysicalDeviceProperties)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties"))(
        physical, &properties);
    assert(properties.limits.maxFragmentDualSrcAttachments == 1);

    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    assert(create_device(physical, NULL, &enabled, &device) == VK_SUCCESS);
    assert(!driver_saw_dual_source && enabled.dualSrcBlend);
    destroy_device(device);

    VkPhysicalDeviceFeatures2 chained = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, NULL, {.dualSrcBlend = VK_TRUE}};
    assert(create_device(physical, &chained, NULL, &device) == VK_SUCCESS);
    assert(!driver_saw_dual_source && chained.features.dualSrcBlend);

    struct spirv dual;
    fragment_shader(&dual, 0x00010300, true);
    VkShaderModuleCreateInfo module = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0, dual.n * sizeof(uint32_t),
                                       dual.w};
    VkShaderModule handle;
    assert(((PFN_vkCreateShaderModule)layer_gdpa(device, "vkCreateShaderModule"))(device, &module, NULL, &handle) ==
           VK_SUCCESS);
    check_stripped(driver_code, driver_code_count, false);
    ((PFN_vkDestroyShaderModule)layer_gdpa(device, "vkDestroyShaderModule"))(device, handle, NULL);

    VkPipelineColorBlendAttachmentState attachments[2] = {dual_attachment, plain_attachment};
    create_pipeline(device, attachments, &module);
    check_stripped(driver_code, driver_code_count, false);
    assert(module.pCode == dual.w && spirv_uses_dual_source(module.pCode, module.codeSize / sizeof(uint32_t)));
    assert(driver_attachment_count == 2);
    assert(driver_attachments[0].srcColorBlendFactor == VK_BLEND_FACTOR_ONE);
    assert(driver_attachments[0].dstColorBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    assert(driver_attachments[0].srcAlphaBlendFactor == VK_BLEND_FACTOR_SRC_ALPHA);
    assert(driver_attachments[0].dstAlphaBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    assert(driver_attachments[0].colorWriteMask == 0xf && driver_attachments[0].blendEnable);
    assert(same_attachment(&driver_attachments[1], &plain_attachment));
    assert(same_attachment(&attachments[0], &dual_attachment));

    VkColorBlendEquationEXT equations[2] = {
        {VK_BLEND_FACTOR_SRC1_COLOR, VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE,
         VK_BLEND_FACTOR_ZERO, VK_BLEND_OP_ADD},
        {VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_SRC_COLOR, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
         VK_BLEND_FACTOR_CONSTANT_COLOR, VK_BLEND_OP_ADD},
    };
    VkCommandBuffer cmd = (VkCommandBuffer)&mock_command_buffer;
    PFN_vkCmdSetColorBlendEquationEXT set_equation =
        (PFN_vkCmdSetColorBlendEquationEXT)layer_gdpa(device, "vkCmdSetColorBlendEquationEXT");
    assert(set_equation != (PFN_vkCmdSetColorBlendEquationEXT)mock_set_blend_equation);
    set_equation(cmd, 1, 2, equations);
    assert(driver_equation_count == 3);
    assert(driver_equations[1].srcColorBlendFactor == VK_BLEND_FACTOR_SRC_ALPHA);
    assert(driver_equations[1].dstColorBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    assert(driver_equations[1].srcAlphaBlendFactor == VK_BLEND_FACTOR_ONE);
    assert(!memcmp(&driver_equations[2], &equations[1], sizeof(equations[1])));
    assert(equations[0].srcColorBlendFactor == VK_BLEND_FACTOR_SRC1_COLOR);
    destroy_device(device);
}

static void test_capable_device(void)
{
    VkPhysicalDevice physical = (VkPhysicalDevice)&mock_capable;
    VkPhysicalDeviceProperties properties;
    ((PFN_vkGetPhysicalDeviceProperties)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties"))(
        physical, &properties);
    assert(properties.limits.maxFragmentDualSrcAttachments == 1);

    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    assert(create_device(physical, NULL, &enabled, &device) == VK_SUCCESS && driver_saw_dual_source);
    assert(layer_gdpa(device, "vkCreateGraphicsPipelines") == (PFN_vkVoidFunction)mock_create_graphics_pipelines);
    assert(layer_gdpa(device, "vkCreateShaderModule") == (PFN_vkVoidFunction)mock_create_shader_module);
    assert(layer_gdpa(device, "vkCmdSetColorBlendEquationEXT") == (PFN_vkVoidFunction)mock_set_blend_equation);
    destroy_device(device);
}

static void test_descriptor_set_limit(void)
{
    VkPhysicalDevice arm = (VkPhysicalDevice)&mock_arm;
    VkPhysicalDeviceProperties properties;
    ((PFN_vkGetPhysicalDeviceProperties)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties"))(
        arm, &properties);
    assert(properties.limits.maxBoundDescriptorSets == 8);

    VkPhysicalDeviceProperties2 properties2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
    ((PFN_vkGetPhysicalDeviceProperties2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties2"))(
        arm, &properties2);
    assert(properties2.properties.limits.maxBoundDescriptorSets == 8);

    VkPhysicalDevice other = (VkPhysicalDevice)&mock_capable;
    ((PFN_vkGetPhysicalDeviceProperties)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties"))(
        other, &properties);
    assert(properties.limits.maxBoundDescriptorSets == 15);
    properties2 = (VkPhysicalDeviceProperties2){.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
    ((PFN_vkGetPhysicalDeviceProperties2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties2"))(
        other, &properties2);
    assert(properties2.properties.limits.maxBoundDescriptorSets == 15);
}

static VkPipelineCreateFlags depth_pipeline_flags;

static VkPipeline create_depth_pipeline(VkDevice device, const VkPipelineDepthStencilStateCreateInfo *depth,
                                  const VkDynamicState *dynamic, uint32_t dynamic_count)
{
    struct spirv plain;
    fragment_shader(&plain, 0x00010000, false);
    VkShaderModuleCreateInfo module = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0,
                                       plain.n * sizeof(uint32_t), plain.w};
    VkPipelineShaderStageCreateInfo stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, &module, 0,
                                             VK_SHADER_STAGE_FRAGMENT_BIT, VK_NULL_HANDLE, "main", NULL};
    VkPipelineColorBlendStateCreateInfo blend = {VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, NULL, 0,
                                                 VK_FALSE, VK_LOGIC_OP_COPY, 1, &plain_attachment, {0}};
    VkPipelineDynamicStateCreateInfo states = {VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO, NULL, 0,
                                               dynamic_count, dynamic};
    VkGraphicsPipelineCreateInfo info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 1,
                                         .flags = depth_pipeline_flags,
                                         .pStages = &stage, .pDepthStencilState = depth, .pColorBlendState = &blend,
                                         .pDynamicState = dynamic_count ? &states : NULL};
    VkPipeline pipeline;
    driver_pipeline_depth_op = VK_COMPARE_OP_MAX_ENUM;
    PFN_vkCreateGraphicsPipelines create =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    assert(create(device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline) == VK_SUCCESS);
    return pipeline;
}

static void test_promoted_command_aliases(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    const char *maintenance4[] = {VK_KHR_MAINTENANCE_4_EXTENSION_NAME};

    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, NULL, &enabled,
                                         maintenance4, 1, &device) == VK_SUCCESS);
    assert(layer_gdpa(device, "vkGetDeviceBufferMemoryRequirements") ==
           (PFN_vkVoidFunction)mock_buffer_requirements_khr);
    assert(layer_gdpa(device, "vkNotARealCommand") == NULL);
    destroy_device(device);

    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    assert(layer_gdpa(device, "vkGetDeviceBufferMemoryRequirements") == NULL);
    destroy_device(device);
}

static void test_depth_compare_op(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    PFN_vkBeginCommandBuffer begin = (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    PFN_vkCmdSetDepthTestEnable set_test =
        (PFN_vkCmdSetDepthTestEnable)layer_gdpa(device, "vkCmdSetDepthTestEnable");
    PFN_vkCmdSetDepthCompareOp set_op = (PFN_vkCmdSetDepthCompareOp)layer_gdpa(device, "vkCmdSetDepthCompareOp");
    PFN_vkCmdBindPipeline bind = (PFN_vkCmdBindPipeline)layer_gdpa(device, "vkCmdBindPipeline");
    PFN_vkDestroyPipeline destroy = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");
    assert((PFN_vkVoidFunction)set_test != (PFN_vkVoidFunction)mock_set_depth_test);
    assert((PFN_vkVoidFunction)set_op != (PFN_vkVoidFunction)mock_set_depth_op);
    assert((PFN_vkVoidFunction)bind != (PFN_vkVoidFunction)mock_bind_pipeline);
    assert((PFN_vkVoidFunction)destroy != (PFN_vkVoidFunction)mock_destroy_pipeline);

    VkCommandBuffer cmd = (VkCommandBuffer)&mock_command_buffer;
    VkCommandBufferBeginInfo begin_info = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VkPipelineDepthStencilStateCreateInfo depth = {.sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO,
                                                   .depthCompareOp = VK_COMPARE_OP_NEVER};
    const VkDynamicState both[] = {VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE, VK_DYNAMIC_STATE_DEPTH_COMPARE_OP};
    const VkDynamicState op_only[] = {VK_DYNAMIC_STATE_DEPTH_COMPARE_OP};
    const VkDynamicState test_only[] = {VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE};

    /* The test enable and the compare op are both dynamic: the layer follows the application. */
    VkPipeline dynamic_both = create_depth_pipeline(device, &depth, both, 2);
    assert(driver_pipeline_depth_op == VK_COMPARE_OP_NEVER);
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, dynamic_both);
    set_op(cmd, VK_COMPARE_OP_LESS);
    assert(driver_depth_op == VK_COMPARE_OP_LESS);
    set_test(cmd, VK_FALSE);
    assert(!driver_depth_test && driver_depth_op == VK_COMPARE_OP_ALWAYS);
    set_op(cmd, VK_COMPARE_OP_NEVER);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);
    set_test(cmd, VK_TRUE);
    assert(driver_depth_test && driver_depth_op == VK_COMPARE_OP_NEVER);
    set_test(cmd, VK_FALSE);
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    set_op(cmd, VK_COMPARE_OP_GREATER);
    assert(driver_depth_op == VK_COMPARE_OP_GREATER);

    /* A static compare op must never be set by the layer, whatever the application does with the test enable. */
    VkPipeline static_op = create_depth_pipeline(device, &depth, test_only, 1);
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, static_op);
    driver_depth_op_calls = 0;
    set_test(cmd, VK_FALSE);
    set_test(cmd, VK_TRUE);
    assert(driver_depth_op_calls == 0);
    /* Without any pipeline bound the compare op is not dynamic either. */
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    set_test(cmd, VK_FALSE);
    assert(driver_depth_op_calls == 0);
    /* Compute binds do not matter. */
    bind(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, dynamic_both);
    set_test(cmd, VK_FALSE);
    assert(driver_depth_op_calls == 0);

    /* A static test enable that is off: binding a pipeline with a dynamic compare op forwards ALWAYS, and a later
     * application op is kept off the driver until a pipeline with the test on binds. */
    VkPipeline off_static = create_depth_pipeline(device, &depth, op_only, 1);
    depth.depthTestEnable = VK_TRUE;
    VkPipeline on_static = create_depth_pipeline(device, &depth, op_only, 1);
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    driver_depth_op = VK_COMPARE_OP_LESS;
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, off_static);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);
    set_op(cmd, VK_COMPARE_OP_GREATER);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, on_static);
    assert(driver_depth_op == VK_COMPARE_OP_GREATER);
    set_op(cmd, VK_COMPARE_OP_LESS_OR_EQUAL);
    assert(driver_depth_op == VK_COMPARE_OP_LESS_OR_EQUAL);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, off_static);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);

    /* A pipeline with a dynamic test enable makes the enable a dynamic value again: unknown until the application
     * sets it, so an application op passes through. */
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, off_static);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, dynamic_both);
    set_op(cmd, VK_COMPARE_OP_GREATER);
    assert(driver_depth_op == VK_COMPARE_OP_GREATER);
    /* A test enable set through the dynamic command is not replaced by binding another dynamic pipeline. */
    set_test(cmd, VK_FALSE);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, dynamic_both);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);
    set_test(cmd, VK_TRUE);
    assert(driver_depth_op == VK_COMPARE_OP_GREATER);

    /* A pipeline without depth/stencil state leaves the enable alone; the enable set before it still applies. */
    VkPipeline no_depth_state = create_depth_pipeline(device, NULL, NULL, 0);
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, dynamic_both);
    set_test(cmd, VK_TRUE);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, no_depth_state);
    set_op(cmd, VK_COMPARE_OP_LESS);
    assert(driver_depth_op == VK_COMPARE_OP_LESS);
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, dynamic_both);
    assert(driver_depth_op == VK_COMPARE_OP_LESS);

    /* A pipeline library takes its depth state from elsewhere: the layer leaves such a pipeline alone. */
    depth_pipeline_flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR;
    VkPipeline library = create_depth_pipeline(device, &depth, op_only, 1);
    depth_pipeline_flags = 0;
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    driver_depth_op_calls = 0;
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, library);
    set_test(cmd, VK_FALSE);
    assert(driver_depth_op_calls == 0);

    /* A destroyed pipeline is forgotten and reaches the driver. */
    destroy(device, on_static, NULL);
    assert(driver_destroyed_pipeline == on_static);
    assert(begin(cmd, &begin_info) == VK_SUCCESS);
    driver_depth_op_calls = 0;
    bind(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, on_static);
    assert(driver_depth_op_calls == 0);

    /* Pipeline creation still rewrites a static compare op while the static test is off. */
    depth.depthTestEnable = VK_FALSE;
    depth.depthCompareOp = VK_COMPARE_OP_NEVER;
    create_depth_pipeline(device, &depth, NULL, 0);
    assert(driver_pipeline_depth_op == VK_COMPARE_OP_ALWAYS && depth.depthCompareOp == VK_COMPARE_OP_NEVER);
    create_depth_pipeline(device, &depth, op_only, 1);
    assert(driver_pipeline_depth_op == VK_COMPARE_OP_NEVER);
    depth.depthTestEnable = VK_TRUE;
    depth.depthCompareOp = VK_COMPARE_OP_LESS;
    create_depth_pipeline(device, &depth, NULL, 0);
    assert(driver_pipeline_depth_op == VK_COMPARE_OP_LESS);
    destroy_device(device);
}

static VkPhysicalDeviceDrmPropertiesEXT query_drm(VkPhysicalDevice physical)
{
    VkPhysicalDeviceDrmPropertiesEXT drm = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRM_PROPERTIES_EXT};
    VkPhysicalDeviceProperties2 properties = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &drm, {0}};
    ((PFN_vkGetPhysicalDeviceProperties2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties2"))(
        physical, &properties);
    return drm;
}

static void test_render_node(void)
{
    VkPhysicalDevice lacking = (VkPhysicalDevice)&mock_lacking, capable = (VkPhysicalDevice)&mock_capable;
    struct stat node;
    assert(stat("/dev/null", &node) == 0 && S_ISCHR(node.st_mode));

    unsetenv("DD_DRM_STANDIN");
    VkPhysicalDeviceDrmPropertiesEXT drm = query_drm(lacking);
    assert(!drm.hasRender && !drm.renderMajor && !drm.renderMinor);

    setenv("DD_DRM_STANDIN", "/dev/null", 1);
    drm = query_drm(lacking);
    assert(drm.hasRender && !drm.hasPrimary);
    assert(drm.renderMajor == (int64_t)major(node.st_rdev) && drm.renderMinor == (int64_t)minor(node.st_rdev));

    drm = query_drm(capable);
    assert(drm.hasRender && drm.hasPrimary && drm.renderMajor == 226 && drm.renderMinor == 128);

    VkPhysicalDeviceProperties2 plain = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, NULL, {0}};
    ((PFN_vkGetPhysicalDeviceProperties2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties2"))(
        lacking, &plain);

    const char *not_devices[] = {"", "/", "/nonexistent/renderD128"};
    for (size_t i = 0; i < sizeof(not_devices) / sizeof(not_devices[0]); i++) {
        setenv("DD_DRM_STANDIN", not_devices[i], 1);
        drm = query_drm(lacking);
        assert(!drm.hasRender && !drm.renderMajor && !drm.renderMinor);
    }
    unsetenv("DD_DRM_STANDIN");
}

static void ref_decode_block(VkFormat fmt, const uint8_t *block, uint8_t *texels)
{
    switch (fmt) {
    case VK_FORMAT_BC1_RGB_UNORM_BLOCK:
    case VK_FORMAT_BC1_RGB_SRGB_BLOCK:
        bcdec_bc1(block, texels, 16);
        for (int i = 0; i < 16; i++)
            texels[i * 4 + 3] = 0xff;
        break;
    case VK_FORMAT_BC1_RGBA_UNORM_BLOCK:
    case VK_FORMAT_BC1_RGBA_SRGB_BLOCK:
        bcdec_bc1(block, texels, 16);
        break;
    case VK_FORMAT_BC2_UNORM_BLOCK:
    case VK_FORMAT_BC2_SRGB_BLOCK:
        bcdec_bc2(block, texels, 16);
        break;
    case VK_FORMAT_BC3_UNORM_BLOCK:
    case VK_FORMAT_BC3_SRGB_BLOCK:
        bcdec_bc3(block, texels, 16);
        break;
    case VK_FORMAT_BC4_UNORM_BLOCK:
        bcdec_bc4(block, texels, 4, 0);
        break;
    case VK_FORMAT_BC4_SNORM_BLOCK:
        bcdec_bc4(block, texels, 4, 1);
        break;
    case VK_FORMAT_BC5_UNORM_BLOCK:
        bcdec_bc5(block, texels, 8, 0);
        break;
    case VK_FORMAT_BC5_SNORM_BLOCK:
        bcdec_bc5(block, texels, 8, 1);
        break;
    case VK_FORMAT_BC6H_UFLOAT_BLOCK:
    case VK_FORMAT_BC6H_SFLOAT_BLOCK: {
        uint16_t rgb[16 * 3];
        bcdec_bc6h_half(block, rgb, 12, fmt == VK_FORMAT_BC6H_SFLOAT_BLOCK);
        uint16_t *rgba = (uint16_t *)texels;
        for (int i = 0; i < 16; i++) {
            rgba[i * 4 + 0] = rgb[i * 3 + 0];
            rgba[i * 4 + 1] = rgb[i * 3 + 1];
            rgba[i * 4 + 2] = rgb[i * 3 + 2];
            rgba[i * 4 + 3] = 0x3c00;
        }
        break;
    }
    case VK_FORMAT_BC7_UNORM_BLOCK:
    case VK_FORMAT_BC7_SRGB_BLOCK:
        bcdec_bc7(block, texels, 16);
        break;
    default:
        assert(0);
    }
}

static void ref_decode_region(VkFormat fmt, uint32_t block_bytes, uint32_t texel_bytes, const uint8_t *in,
                              uint8_t *out, uint32_t width, uint32_t height, uint32_t slices,
                              uint32_t row_length, uint32_t image_height)
{
    uint32_t row_texels = row_length ? row_length : width;
    uint32_t height_texels = image_height ? image_height : height;
    size_t source_row = (size_t)((row_texels + 3) / 4) * block_bytes;
    size_t source_slice = (size_t)((height_texels + 3) / 4) * source_row;
    size_t row_bytes = (size_t)width * texel_bytes;
    uint8_t texels[16 * 8];
    for (uint32_t s = 0; s < slices; s++) {
        for (uint32_t by = 0; by < (height + 3) / 4; by++) {
            for (uint32_t bx = 0; bx < (width + 3) / 4; bx++) {
                ref_decode_block(fmt, in + (size_t)s * source_slice + (size_t)by * source_row +
                                      (size_t)bx * block_bytes, texels);
                for (uint32_t y = 0; y < 4 && by * 4 + y < height; y++) {
                    uint32_t cols = width - bx * 4 < 4 ? width - bx * 4 : 4;
                    memcpy(out + ((size_t)s * height + by * 4 + y) * row_bytes + (size_t)bx * 4 * texel_bytes,
                           texels + (size_t)y * 4 * texel_bytes, (size_t)cols * texel_bytes);
                }
            }
        }
    }
}

static const int ref_etc1_mods[8][4] = {
    {  2,   8,  -2,   -8 }, {  5,  17,  -5,  -17 }, {  9,  29,  -9,  -29 }, { 13,  42, -13,  -42 },
    { 18,  60, -18,  -60 }, { 24,  80, -24,  -80 }, { 33, 106, -33, -106 }, { 47, 183, -47, -183 },
};

static const int ref_eac_mods[16][8] = {
    { -3, -6,  -9, -15, 2, 5, 8, 14 }, { -3, -7, -10, -13, 2, 6, 9, 12 },
    { -2, -5,  -8, -13, 1, 4, 7, 12 }, { -2, -4,  -6, -13, 1, 3, 5, 12 },
    { -3, -6,  -8, -12, 2, 5, 7, 11 }, { -3, -7,  -9, -11, 2, 6, 8, 10 },
    { -4, -7,  -8, -11, 3, 6, 7, 10 }, { -3, -5,  -8, -11, 2, 4, 7, 10 },
    { -2, -6,  -8, -10, 1, 5, 7,  9 }, { -2, -5,  -8, -10, 1, 4, 7,  9 },
    { -2, -4,  -8, -10, 1, 3, 7,  9 }, { -2, -5,  -7, -10, 1, 4, 6,  9 },
    { -3, -4,  -7, -10, 2, 3, 6,  9 }, { -1, -2,  -3, -10, 0, 1, 2,  9 },
    { -4, -6,  -8,  -9, 3, 5, 7,  8 }, { -3, -5,  -7,  -9, 2, 4, 6,  8 },
};

static int ref_clamp8(int v)
{
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

static int ref_clamp11(int v)
{
    return v < 0 ? 0 : (v > 2047 ? 2047 : v);
}

static float ref_half_to_float(uint16_t h)
{
    uint32_t sign = (uint32_t)(h & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1fu;
    uint32_t mant = h & 0x3ffu;
    uint32_t bits;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            exp = 1;
            while (!(mant & 0x400u)) {
                mant <<= 1;
                exp--;
            }
            mant &= 0x3ffu;
            bits = sign | ((exp + 112u) << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7f800000u | (mant << 13);
    } else {
        bits = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float f;
    memcpy(&f, &bits, sizeof(f));
    return f;
}

static uint32_t ref_pack_ufloat(float f, int mantissa_bits)
{
    uint32_t bits;
    memcpy(&bits, &f, sizeof(bits));
    uint32_t exp_bits = (bits >> 23) & 0xffu;
    if (f <= 0.0f || exp_bits == 0)
        return 0;
    if (exp_bits == 0xffu)
        return (30u << mantissa_bits) | ((1u << mantissa_bits) - 1u);
    int exp = (int)exp_bits - 127;
    uint32_t mant = bits & 0x7fffffu;
    int e = exp + 15;
    if (e <= 0)
        return 0;
    int shift = 23 - mantissa_bits;
    uint32_t m = (mant + (1u << (shift - 1))) >> shift;
    if (m >= (1u << mantissa_bits)) {
        m = 0;
        e++;
    }
    if (e >= 31) {
        e = 30;
        m = (1u << mantissa_bits) - 1u;
    }
    return ((uint32_t)e << mantissa_bits) | m;
}

static uint32_t ref_pack_r11g11b10(uint16_t r, uint16_t g, uint16_t b)
{
    uint32_t rv = ref_pack_ufloat(ref_half_to_float(r), 6);
    uint32_t gv = ref_pack_ufloat(ref_half_to_float(g), 6);
    uint32_t bv = ref_pack_ufloat(ref_half_to_float(b), 5);
    return (rv & 0x7ffu) | ((gv & 0x7ffu) << 11) | ((bv & 0x3ffu) << 22);
}

/* Reference decoder for the ETC2 RGB/RGB8_A1 blocks this layer emits (differential/individual). */
static void ref_decode_etc_rgb_block(const uint8_t *src, bool punchthrough, uint8_t out[64])
{
    static const int lookup[8] = {0, 1, 2, 3, -4, -3, -2, -1};
    bool opaque = punchthrough ? (src[3] & 2) != 0 : true;
    bool nonopaque = punchthrough && !opaque;
    bool diff = punchthrough ? true : (src[3] & 2) != 0;
    int base[2][3];
    if (diff) {
        for (int c = 0; c < 3; c++) {
            int b0 = src[c] >> 3;
            int b1 = b0 + lookup[src[c] & 7];
            assert(b0 >= 0 && b0 <= 31 && b1 >= 0 && b1 <= 31);
            base[0][c] = (b0 << 3) | (b0 >> 2);
            base[1][c] = (b1 << 3) | (b1 >> 2);
        }
    } else {
        for (int c = 0; c < 3; c++) {
            int hi = src[c] >> 4, lo = src[c] & 15;
            base[0][c] = (hi << 4) | hi;
            base[1][c] = (lo << 4) | lo;
        }
    }
    int tcw[2] = {(src[3] >> 5) & 7, (src[3] >> 2) & 7};
    int flip = src[3] & 1;
    uint32_t pix = ((uint32_t)src[4] << 24) | ((uint32_t)src[5] << 16) |
                   ((uint32_t)src[6] << 8) | src[7];
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            int sub = flip ? (y >= 2) : (x >= 2);
            int bit = y + x * 4;
            int idx = (int)(((pix >> bit) & 1u) | (((pix >> (16 + bit)) & 1u) << 1));
            uint8_t *d = out + (y * 4 + x) * 4;
            if (nonopaque && idx == 2) {
                d[0] = d[1] = d[2] = d[3] = 0;
                continue;
            }
            int mod;
            if (nonopaque) {
                int m = ref_etc1_mods[tcw[sub]][1];
                mod = idx == 1 ? m : (idx == 3 ? -m : 0);
            } else {
                mod = ref_etc1_mods[tcw[sub]][idx];
            }
            for (int c = 0; c < 3; c++)
                d[c] = (uint8_t)ref_clamp8(base[sub][c] + mod);
            d[3] = 255;
        }
    }
}

/* Reference decoder for an EAC R11 block; out is row-major 4x4 bytes (two's complement when signed). */
static void ref_decode_eac_r11_block(const uint8_t *src, uint8_t out[16], bool is_signed)
{
    int base = src[0] * 8 + 4;
    int mul = (src[1] >> 4) & 15;
    int tbl = src[1] & 15;
    if (is_signed) {
        int b = (int)(int8_t)src[0];
        if (b == -128)
            b = -127;
        base = b * 8;
    }
    uint64_t idxbits = 0;
    for (int i = 2; i < 8; i++)
        idxbits = (idxbits << 8) | src[i];
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            int bit = 45 - 3 * (x * 4 + y);
            int idx = (int)((idxbits >> bit) & 7);
            int mod = ref_eac_mods[tbl][idx];
            int color = mul != 0 ? base + mod * mul * 8 : base + mod;
            if (is_signed) {
                if (color < -1023) color = -1023;
                if (color > 1023) color = 1023;
                int val = color >= 0 ? (color + 4) / 8 : -((-color + 4) / 8);
                if (val < -127) val = -127;
                if (val > 127) val = 127;
                out[y * 4 + x] = (uint8_t)(int8_t)val;
            } else {
                color = ref_clamp11(color);
                out[y * 4 + x] = (uint8_t)((color + 4) >> 3);
            }
        }
    }
}

static void check_average(const char *label, long sum, long count, long limit)
{
    long average = count ? sum / count : 0;
    if (average > limit) {
        fprintf(stderr, "%s average error %ld exceeds %ld\n", label, average, limit);
        assert(0);
    }
}

static void test_bc_decode(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.textureCompressionBC = VK_TRUE};
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);

    PFN_vkCreateImage create_image = (PFN_vkCreateImage)layer_gdpa(device, "vkCreateImage");
    PFN_vkDestroyImage destroy_image = (PFN_vkDestroyImage)layer_gdpa(device, "vkDestroyImage");
    PFN_vkCreateBuffer create_buffer = (PFN_vkCreateBuffer)layer_gdpa(device, "vkCreateBuffer");
    PFN_vkDestroyBuffer destroy_buffer = (PFN_vkDestroyBuffer)layer_gdpa(device, "vkDestroyBuffer");
    PFN_vkGetBufferMemoryRequirements get_buf_req =
        (PFN_vkGetBufferMemoryRequirements)layer_gdpa(device, "vkGetBufferMemoryRequirements");
    PFN_vkAllocateMemory alloc_mem = (PFN_vkAllocateMemory)layer_gdpa(device, "vkAllocateMemory");
    PFN_vkFreeMemory free_mem = (PFN_vkFreeMemory)layer_gdpa(device, "vkFreeMemory");
    PFN_vkBindBufferMemory bind_buf = (PFN_vkBindBufferMemory)layer_gdpa(device, "vkBindBufferMemory");
    PFN_vkMapMemory map_mem = (PFN_vkMapMemory)layer_gdpa(device, "vkMapMemory");
    PFN_vkUnmapMemory unmap_mem = (PFN_vkUnmapMemory)layer_gdpa(device, "vkUnmapMemory");
    PFN_vkAllocateCommandBuffers alloc_cmds =
        (PFN_vkAllocateCommandBuffers)layer_gdpa(device, "vkAllocateCommandBuffers");
    PFN_vkFreeCommandBuffers free_cmds =
        (PFN_vkFreeCommandBuffers)layer_gdpa(device, "vkFreeCommandBuffers");
    PFN_vkResetCommandBuffer reset_cmd =
        (PFN_vkResetCommandBuffer)layer_gdpa(device, "vkResetCommandBuffer");
    PFN_vkCmdCopyBufferToImage copy_b2i =
        (PFN_vkCmdCopyBufferToImage)layer_gdpa(device, "vkCmdCopyBufferToImage");
    PFN_vkCmdCopyBufferToImage2 copy_b2i2 =
        (PFN_vkCmdCopyBufferToImage2)layer_gdpa(device, "vkCmdCopyBufferToImage2");

    VkDeviceSize src_size = 512u << 10;
    VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = src_size};
    VkBuffer src_buf;
    assert(create_buffer(device, &bci, NULL, &src_buf) == VK_SUCCESS);
    VkMemoryRequirements req;
    get_buf_req(device, src_buf, &req);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = req.size};
    VkDeviceMemory src_mem;
    assert(alloc_mem(device, &mai, NULL, &src_mem) == VK_SUCCESS);
    assert(bind_buf(device, src_buf, src_mem, 0) == VK_SUCCESS);
    void *mapped = NULL;
    assert(map_mem(device, src_mem, 0, src_size, 0, &mapped) == VK_SUCCESS);
    uint8_t *src = mapped;
    uint32_t seed = 0x9e3779b9u;
    for (size_t i = 0; i < src_size; i++) {
        seed = seed * 1664525u + 1013904223u;
        src[i] = (uint8_t)(seed >> 24);
    }
    /* Force a BC1 block with c0 <= c1 and 1-bit transparent indices to test opaque RGB vs RGBA. */
    src[0] = 0x00; src[1] = 0x00; src[2] = 0xff; src[3] = 0xff;
    src[4] = 0xff; src[5] = 0xff; src[6] = 0xff; src[7] = 0xff;

    VkCommandBufferAllocateInfo cbai = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandBufferCount = 1};
    VkCommandBuffer cmd;
    assert(alloc_cmds(device, &cbai, &cmd) == VK_SUCCESS);

    static const struct {
        VkFormat fmt;
        uint32_t block_bytes;
        uint32_t texel_bytes;
        VkFormat substitute;
        uint32_t target_block_bytes; /* 0 keeps the legacy uncompressed path */
    } fmts[] = {
        {VK_FORMAT_BC1_RGB_UNORM_BLOCK, 8, 4, VK_FORMAT_ETC2_R8G8B8_UNORM_BLOCK, 8},
        {VK_FORMAT_BC1_RGB_SRGB_BLOCK, 8, 4, VK_FORMAT_ETC2_R8G8B8_SRGB_BLOCK, 8},
        {VK_FORMAT_BC1_RGBA_UNORM_BLOCK, 8, 4, VK_FORMAT_ETC2_R8G8B8A1_UNORM_BLOCK, 8},
        {VK_FORMAT_BC1_RGBA_SRGB_BLOCK, 8, 4, VK_FORMAT_ETC2_R8G8B8A1_SRGB_BLOCK, 8},
        {VK_FORMAT_BC2_UNORM_BLOCK, 16, 4, VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK, 16},
        {VK_FORMAT_BC2_SRGB_BLOCK, 16, 4, VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK, 16},
        {VK_FORMAT_BC3_UNORM_BLOCK, 16, 4, VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK, 16},
        {VK_FORMAT_BC3_SRGB_BLOCK, 16, 4, VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK, 16},
        {VK_FORMAT_BC4_UNORM_BLOCK, 8, 1, VK_FORMAT_EAC_R11_UNORM_BLOCK, 8},
        {VK_FORMAT_BC4_SNORM_BLOCK, 8, 1, VK_FORMAT_EAC_R11_SNORM_BLOCK, 8},
        {VK_FORMAT_BC5_UNORM_BLOCK, 16, 2, VK_FORMAT_EAC_R11G11_UNORM_BLOCK, 16},
        {VK_FORMAT_BC5_SNORM_BLOCK, 16, 2, VK_FORMAT_EAC_R11G11_SNORM_BLOCK, 16},
        {VK_FORMAT_BC6H_UFLOAT_BLOCK, 16, 8, VK_FORMAT_B10G11R11_UFLOAT_PACK32, 0},
        {VK_FORMAT_BC6H_SFLOAT_BLOCK, 16, 8, VK_FORMAT_R16G16B16A16_SFLOAT, 0},
        {VK_FORMAT_BC7_UNORM_BLOCK, 16, 4, VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK, 16},
        {VK_FORMAT_BC7_SRGB_BLOCK, 16, 4, VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK, 16},
    };
    static const struct {
        uint32_t w, h, layers, row_len, img_h;
        bool remaining_layers;
    } cases[] = {
        {1, 1, 1, 0, 0, false},
        {3, 5, 1, 0, 0, false},
        {7, 9, 2, 12, 16, true},
        {256, 256, 1, 0, 0, false},
    };

    uint8_t *ref = malloc(512u << 10);
    assert(ref);
    for (size_t fi = 0; fi < sizeof(fmts) / sizeof(fmts[0]); fi++) {
        assert(bc_substitute(fmts[fi].fmt) == fmts[fi].substitute);
        for (size_t ci = 0; ci < sizeof(cases) / sizeof(cases[0]); ci++) {
            if (cases[ci].w == 256 && fi != 0 && fi != 12 && fi != 14)
                continue;
            VkImageCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
                                     .format = fmts[fi].fmt, .extent = {cases[ci].w, cases[ci].h, 1},
                                     .mipLevels = 1, .arrayLayers = cases[ci].layers};
            VkImage img;
            assert(create_image(device, &ici, NULL, &img) == VK_SUCCESS);
            assert(driver_image_format == fmts[fi].substitute);

            VkBufferImageCopy r = {
                .bufferOffset = 0,
                .bufferRowLength = cases[ci].row_len,
                .bufferImageHeight = cases[ci].img_h,
                .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0,
                                     cases[ci].remaining_layers ? VK_REMAINING_ARRAY_LAYERS : cases[ci].layers},
                .imageExtent = {cases[ci].w, cases[ci].h, 1},
            };
            driver_copy_count = 0;
            if (ci == 1) {
                VkBufferImageCopy2 r2 = {.sType = VK_STRUCTURE_TYPE_BUFFER_IMAGE_COPY_2, .bufferOffset = r.bufferOffset,
                                         .bufferRowLength = r.bufferRowLength, .bufferImageHeight = r.bufferImageHeight,
                                         .imageSubresource = r.imageSubresource, .imageExtent = r.imageExtent};
                VkCopyBufferToImageInfo2 info2 = {.sType = VK_STRUCTURE_TYPE_COPY_BUFFER_TO_IMAGE_INFO_2,
                                                  .srcBuffer = src_buf, .dstImage = img, .regionCount = 1,
                                                  .pRegions = &r2};
                copy_b2i2(cmd, &info2);
            } else {
                copy_b2i(cmd, src_buf, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &r);
            }
            assert(driver_copy_count == 1);
            ref_decode_region(fmts[fi].fmt, fmts[fi].block_bytes, fmts[fi].texel_bytes, src, ref,
                              cases[ci].w, cases[ci].h, cases[ci].layers, cases[ci].row_len, cases[ci].img_h);
            const uint8_t *staging = driver_copy_src + driver_copy_region.bufferOffset;
            if (fmts[fi].substitute == VK_FORMAT_B10G11R11_UFLOAT_PACK32) {
                for (uint32_t layer = 0; layer < cases[ci].layers; layer++) {
                    for (uint32_t y = 0; y < cases[ci].h; y++) {
                        for (uint32_t x = 0; x < cases[ci].w; x++) {
                            size_t px = ((size_t)layer * cases[ci].h + y) * cases[ci].w + x;
                            const uint16_t *src_half = (const uint16_t *)(ref + px * 8);
                            uint32_t want = ref_pack_r11g11b10(src_half[0], src_half[1], src_half[2]);
                            uint32_t got;
                            memcpy(&got, staging + px * 4, 4);
                            assert(got == want);
                        }
                    }
                }
            } else if (fmts[fi].target_block_bytes == 0) {
                VkDeviceSize out_size = (VkDeviceSize)cases[ci].w * cases[ci].h * cases[ci].layers * fmts[fi].texel_bytes;
                assert(!memcmp(staging, ref, out_size));
            } else {
                uint32_t blocks_x = (cases[ci].w + 3) / 4;
                uint32_t blocks_y = (cases[ci].h + 3) / 4;
                long rgb_sum = 0, alpha_sum = 0, chan_sum = 0, count = 0;
                long alpha_count = 0;
                for (uint32_t layer = 0; layer < cases[ci].layers; layer++) {
                    for (uint32_t by = 0; by < blocks_y; by++) {
                        for (uint32_t bx = 0; bx < blocks_x; bx++) {
                            const uint8_t *blk = staging +
                                (((size_t)layer * blocks_y + by) * blocks_x + bx) * fmts[fi].target_block_bytes;
                            uint8_t dec[64], alpha[16], dec2[16];
                            VkFormat sub = fmts[fi].substitute;
                            if (sub == VK_FORMAT_ETC2_R8G8B8_UNORM_BLOCK || sub == VK_FORMAT_ETC2_R8G8B8_SRGB_BLOCK ||
                                sub == VK_FORMAT_ETC2_R8G8B8A1_UNORM_BLOCK || sub == VK_FORMAT_ETC2_R8G8B8A1_SRGB_BLOCK) {
                                ref_decode_etc_rgb_block(blk, sub == VK_FORMAT_ETC2_R8G8B8A1_UNORM_BLOCK ||
                                                         sub == VK_FORMAT_ETC2_R8G8B8A1_SRGB_BLOCK, dec);
                                for (uint32_t y = 0; y < 4 && by * 4 + y < cases[ci].h; y++) {
                                    for (uint32_t x = 0; x < 4 && bx * 4 + x < cases[ci].w; x++) {
                                        size_t px = ((size_t)layer * cases[ci].h + by * 4 + y) * cases[ci].w + bx * 4 + x;
                                        const uint8_t *want = ref + px * 4;
                                        const uint8_t *got = dec + (y * 4 + x) * 4;
                                        for (int c = 0; c < 3; c++)
                                            rgb_sum += abs((int)want[c] - (int)got[c]);
                                        if (sub == VK_FORMAT_ETC2_R8G8B8A1_UNORM_BLOCK || sub == VK_FORMAT_ETC2_R8G8B8A1_SRGB_BLOCK) {
                                            assert((want[3] < 128) == (got[3] < 128));
                                            alpha_sum += abs((int)want[3] - (int)got[3]);
                                            alpha_count++;
                                        }
                                        count++;
                                    }
                                }
                            } else if (sub == VK_FORMAT_ETC2_R8G8B8A8_UNORM_BLOCK ||
                                       sub == VK_FORMAT_ETC2_R8G8B8A8_SRGB_BLOCK) {
                                ref_decode_etc_rgb_block(blk + 8, false, dec);
                                ref_decode_eac_r11_block(blk, alpha, false);
                                for (uint32_t y = 0; y < 4 && by * 4 + y < cases[ci].h; y++) {
                                    for (uint32_t x = 0; x < 4 && bx * 4 + x < cases[ci].w; x++) {
                                        size_t px = ((size_t)layer * cases[ci].h + by * 4 + y) * cases[ci].w + bx * 4 + x;
                                        const uint8_t *want = ref + px * 4;
                                        const uint8_t *got = dec + (y * 4 + x) * 4;
                                        for (int c = 0; c < 3; c++)
                                            rgb_sum += abs((int)want[c] - (int)got[c]);
                                        alpha_sum += abs((int)want[3] - (int)alpha[y * 4 + x]);
                                        count++;
                                        alpha_count++;
                                    }
                                }
                            } else if (sub == VK_FORMAT_EAC_R11_UNORM_BLOCK || sub == VK_FORMAT_EAC_R11_SNORM_BLOCK) {
                                bool sgn = sub == VK_FORMAT_EAC_R11_SNORM_BLOCK;
                                ref_decode_eac_r11_block(blk, dec2, sgn);
                                for (uint32_t y = 0; y < 4 && by * 4 + y < cases[ci].h; y++) {
                                    for (uint32_t x = 0; x < 4 && bx * 4 + x < cases[ci].w; x++) {
                                        size_t px = ((size_t)layer * cases[ci].h + by * 4 + y) * cases[ci].w + bx * 4 + x;
                                        int want = sgn ? (int)(int8_t)ref[px] : (int)ref[px];
                                        int got = sgn ? (int)(int8_t)dec2[y * 4 + x] : (int)dec2[y * 4 + x];
                                        chan_sum += abs(want - got);
                                        count++;
                                    }
                                }
                            } else if (sub == VK_FORMAT_EAC_R11G11_UNORM_BLOCK || sub == VK_FORMAT_EAC_R11G11_SNORM_BLOCK) {
                                bool sgn = sub == VK_FORMAT_EAC_R11G11_SNORM_BLOCK;
                                ref_decode_eac_r11_block(blk, dec2, sgn);
                                ref_decode_eac_r11_block(blk + 8, alpha, sgn);
                                for (uint32_t y = 0; y < 4 && by * 4 + y < cases[ci].h; y++) {
                                    for (uint32_t x = 0; x < 4 && bx * 4 + x < cases[ci].w; x++) {
                                        size_t px = ((size_t)layer * cases[ci].h + by * 4 + y) * cases[ci].w + bx * 4 + x;
                                        int want_r = sgn ? (int)(int8_t)ref[px * 2] : (int)ref[px * 2];
                                        int want_g = sgn ? (int)(int8_t)ref[px * 2 + 1] : (int)ref[px * 2 + 1];
                                        int got_r = sgn ? (int)(int8_t)dec2[y * 4 + x] : (int)dec2[y * 4 + x];
                                        int got_g = sgn ? (int)(int8_t)alpha[y * 4 + x] : (int)alpha[y * 4 + x];
                                        chan_sum += abs(want_r - got_r);
                                        chan_sum += abs(want_g - got_g);
                                        count++;
                                    }
                                }
                            } else {
                                assert(0);
                            }
                        }
                    }
                }
                if (fmts[fi].texel_bytes == 1 || fmts[fi].texel_bytes == 2) {
                    check_average("EAC R11/RG11", chan_sum, count, 25);
                } else {
                    check_average("ETC2 RGB", rgb_sum, count * 3, 45);
                    if (alpha_count)
                        check_average("ETC2 alpha", alpha_sum, alpha_count, 25);
                }
            }
            assert(reset_cmd(cmd, 0) == VK_SUCCESS);
            destroy_image(device, img, NULL);
        }
    }

    free(ref);
    free_cmds(device, VK_NULL_HANDLE, 1, &cmd);
    unmap_mem(device, src_mem);
    destroy_buffer(device, src_buf, NULL);
    free_mem(device, src_mem, NULL);
    destroy_device(device);
}
int main(int argc, char **argv)
{
    test_spirv(argc > 1 ? argv[1] : NULL);
    test_handle_map_null_key();

    setenv("WINEPREFIX", "/nonexistent", 1);
    unsetenv("DROIDDECK_MALI_COMPAT");
    unsetenv("DROIDDECK_MALI_COMPAT_TRACE");
    unsetenv("DROIDDECK_MALI_COMPAT_NO_GS");
    VkNegotiateLayerInterface negotiate = {LAYER_NEGOTIATE_INTERFACE_STRUCT, NULL, 2, NULL, NULL, NULL};
    assert(vkNegotiateLoaderLayerInterfaceVersion(&negotiate) == VK_SUCCESS);
    layer_gipa = negotiate.pfnGetInstanceProcAddr;
    layer_gdpa = negotiate.pfnGetDeviceProcAddr;

    VkLayerInstanceLink link = {NULL, mock_gipa, NULL};
    VkLayerInstanceCreateInfo loader = {VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO, NULL, VK_LAYER_LINK_INFO, {&link}};
    VkInstanceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pNext = &loader};
    VkInstance instance;
    PFN_vkCreateInstance create_instance = (PFN_vkCreateInstance)layer_gipa(NULL, "vkCreateInstance");
    assert(create_instance(&info, NULL, &instance) == VK_SUCCESS);

    test_geometry_shader_hidden_from_zink();
    test_lacking_device();
    test_empty_render_pass();
    test_capable_device();
    test_descriptor_set_limit();
    test_depth_compare_op();
    test_render_node();
    test_promoted_command_aliases();
    test_bc_decode();

    ((PFN_vkDestroyInstance)layer_gipa(instance, "vkDestroyInstance"))(instance, NULL);
    free(driver_code);
    printf("mali compat layer ok\n");
    return 0;
}
