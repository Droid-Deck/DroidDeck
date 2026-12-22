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

static int failed_allocations;
static int fail_after_allocations = -1;
static bool fail_allocations;
static size_t failed_alloc_nmemb;
static size_t failed_alloc_size;
static const struct device *oom_witness_dev;
static uint32_t oom_witness_pipeline_libraries_count;

void *test_calloc(size_t count, size_t size)
{
    if (fail_allocations || (fail_after_allocations >= 0 && fail_after_allocations-- == 0)) {
        failed_allocations++;
        failed_alloc_nmemb = count;
        failed_alloc_size = size;
        if (oom_witness_dev)
            oom_witness_pipeline_libraries_count = oom_witness_dev->pipeline_libraries.count;
        return NULL;
    }
    if (size && count > SIZE_MAX / size)
        return NULL;
    size_t bytes = count * size;
    void *memory = malloc(bytes > 0 ? bytes : 1);
    if (memory)
        memset(memory, 0, bytes);
    return memory;
}

struct object { void *dispatch; };
static int instance_table, device_table;
static struct object mock_instance = {&instance_table};
static struct object mock_lacking = {&instance_table}, mock_capable = {&instance_table};
static struct object mock_capable_khr = {&instance_table}, mock_oom_phys = {&instance_table};
static struct object mock_device = {&device_table}, mock_command_buffer = {&device_table};
static struct object mock_cmd_pool_objs[256];
static uint32_t mock_cmd_pool_next;

static VkBool32 driver_saw_dual_source;
static bool mock_maintenance4_enabled;
static bool driver_saw_divisor_features, driver_saw_divisor_props_ext, driver_saw_divisor_props_khr;
static bool driver_saw_divisor_ext, driver_saw_pipeline_divisor;
static uint32_t driver_enabled_ext_count;
static uint32_t driver_create_device_calls;
static uint32_t driver_destroy_device_calls;
static uint32_t driver_destroy_instance_calls;
static const VkAllocationCallbacks *driver_last_create_device_allocator;
static const VkAllocationCallbacks *driver_last_destroy_device_allocator;
static uint32_t driver_set_vertex_input_calls;
static uint32_t *driver_code;
static size_t driver_code_count;
static VkPipelineColorBlendAttachmentState driver_attachments[4];
static uint32_t driver_attachment_count;
static VkVertexInputAttributeDescription driver_pipeline_attribs[4];
static uint32_t driver_pipeline_attrib_count;
static VkVertexInputBindingDescription2EXT driver_dyn_bindings[4];
static uint32_t driver_dyn_binding_count;
static const VkVertexInputBindingDescription2EXT *driver_dyn_bindings_ptr;
static VkVertexInputAttributeDescription2EXT driver_dyn_attribs[4];
static uint32_t driver_dyn_attrib_count;
static const VkVertexInputAttributeDescription2EXT *driver_dyn_attribs_ptr;
static VkColorBlendEquationEXT driver_equations[4];
static uint32_t driver_equation_count;
static VkCompareOp driver_depth_op, driver_pipeline_depth_op;
static VkBool32 driver_depth_test;
static uint32_t driver_depth_op_calls, driver_next_pipeline = 0x2000;
static uint32_t driver_create_graphics_pipelines_calls;
static const void *driver_pipeline_vi_pnext;
static VkPipeline driver_destroyed_pipeline;
static VkPipeline driver_destroyed_pipelines[16];
static uint32_t driver_destroyed_pipeline_count;
static VkPipeline driver_linked_libraries[8];
static uint32_t driver_linked_library_count;
static const VkPipeline *driver_linked_libraries_ptr;
static uint32_t driver_create_shader_module_calls;
static uint32_t driver_destroy_shader_module_calls;
static VkShaderModule driver_pipeline_stage_module;
static VkPipelineCreateFlags driver_pipeline_create_flags[4];
static VkPipelineCreateFlags2 driver_pipeline_flags2[4];
static VkGraphicsPipelineLibraryFlagsEXT driver_pipeline_gpl_flags[4];
static uint32_t driver_pipeline_stage_count[4];
static VkShaderStageFlagBits driver_pipeline_stage_flags[4][8];
static VkShaderModule driver_pipeline_stage_modules[4][8];
static uint32_t driver_pipeline_view_mask[4];
static VkFormat driver_pipeline_depth_fmt[4];
static VkFormat driver_pipeline_stencil_fmt[4];
static uint32_t driver_pipeline_color_att_count[4];
static VkFormat driver_pipeline_color_formats[4][8];
static bool driver_pipeline_has_ms[4];
static VkSampleCountFlagBits driver_pipeline_ms_samples[4];
static bool driver_pipeline_ms_has_mask[4];
static VkSampleMask driver_pipeline_ms_mask[4][2];
static bool driver_pipeline_has_ds[4];
static VkBool32 driver_pipeline_ds_test[4];
static VkCompareOp driver_pipeline_ds_op[4];
static bool driver_pipeline_has_cb[4];
static bool driver_pipeline_vp_null[4];
static bool driver_pipeline_sc_null[4];
static VkPipelineLayout driver_pipeline_layouts[4];
#define MOCK_MOD_HIST 16
static VkShaderModule driver_mod_handles[MOCK_MOD_HIST];
static uint32_t driver_mod_words[MOCK_MOD_HIST][512];
static size_t driver_mod_counts[MOCK_MOD_HIST];
static uint32_t driver_mod_hist_next;
static uint32_t driver_create_pipeline_layout_calls;
static uint32_t driver_destroy_pipeline_layout_calls;
static VkPipelineLayout driver_last_destroyed_pipeline_layout;
static VkRenderPass driver_pipeline_render_passes[4];
static uint32_t driver_create_render_pass_calls;
static uint32_t driver_destroy_render_pass_calls;
static VkRenderPass driver_last_destroyed_render_pass;
static VkPipelineCache driver_last_pipeline_cache;
static const VkAllocationCallbacks *driver_last_create_pipeline_allocator;
static const VkAllocationCallbacks *driver_last_create_compute_pipeline_allocator;
static const VkAllocationCallbacks *driver_last_destroy_pipeline_allocator;
static uint32_t driver_create_compute_pipelines_calls;
static const void *driver_compute_stage_pnext[4];
static uint32_t driver_compute_inline_spirv_version[4];
static bool driver_destroy_saw_attached_state;
static uint32_t driver_batch_count;
static VkPipelineCreateFlags driver_batch_flags[32];
static VkPipelineCreateFlags2 driver_batch_flags2[32];
static int32_t driver_batch_base_idx[32];
static bool mock_fail_on_compile_returns_required;
static int mock_fail_on_compile_skip_calls;
static int mock_arm_oom_on_call = -1;
enum mock_destroy_event {
    EVT_DESTROY_PIPELINE = 1,
    EVT_DESTROY_PIPELINE_LAYOUT = 2,
    EVT_DESTROY_RENDER_PASS = 3,
    EVT_DESTROY_DEVICE = 4,
};
static enum mock_destroy_event driver_destroy_events[32];
static uint32_t driver_destroy_event_count;
static uint64_t mock_next_handle = 0x10000;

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

    /* OOM during map_grow preserves existing entries and leaves updates to existing keys working. */
    struct handle_map oom_map = {0};
    int vals[64];
    for (uint32_t i = 0; i < 48; i++)
        assert(map_put(&oom_map, 0x10000 + i, &vals[i]));
    assert(oom_map.capacity == 64 && oom_map.count == 48);

    fail_allocations = true;
    assert(!map_put(&oom_map, 0x90001, &first));
    assert(oom_map.capacity == 64 && oom_map.count == 48);
    assert(map_put(&oom_map, 0x10000, &second));
    assert(map_get(&oom_map, 0x10000) == &second);
    fail_allocations = false;

    /* Fail the second calloc (values array) inside map_grow: keys must be freed and map intact. */
    fail_after_allocations = 1;
    assert(!map_put(&oom_map, 0x90002, &first));
    fail_after_allocations = -1;
    assert(oom_map.capacity == 64 && oom_map.count == 48);
    assert(map_get(&oom_map, 0x10000) == &second);
    for (uint32_t i = 1; i < 48; i++)
        assert(map_get(&oom_map, 0x10000 + i) == &vals[i]);

    assert(map_put(&oom_map, 0x90003, &first));
    assert(oom_map.capacity == 128 && oom_map.count == 49);
    assert(map_get(&oom_map, 0x90003) == &first && map_get(&oom_map, 0x10000) == &second);
    map_free(&oom_map);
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

static void VKAPI_CALL mock_destroy_instance(VkInstance instance, const VkAllocationCallbacks *allocator)
{
    driver_destroy_instance_calls++;
}

static VkResult VKAPI_CALL mock_extensions(VkPhysicalDevice physical, const char *layer, uint32_t *count,
                                           VkExtensionProperties *properties)
{
    VkExtensionProperties ext = {0};
    uint32_t avail = 0;
    if (physical == (VkPhysicalDevice)&mock_capable || physical == (VkPhysicalDevice)&mock_oom_phys) {
        ext = (VkExtensionProperties){VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME, 3};
        avail = 1;
    } else if (physical == (VkPhysicalDevice)&mock_capable_khr) {
        ext = (VkExtensionProperties){VK_KHR_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME, 1};
        avail = 1;
    }
    if (!properties) {
        *count = avail;
        return VK_SUCCESS;
    }
    uint32_t n = *count < avail ? *count : avail;
    if (n)
        properties[0] = ext;
    *count = n;
    return n < avail ? VK_INCOMPLETE : VK_SUCCESS;
}

static void VKAPI_CALL mock_features(VkPhysicalDevice physical, VkPhysicalDeviceFeatures *features)
{
    memset(features, 0, sizeof(*features));
    features->dualSrcBlend =
        physical == (VkPhysicalDevice)&mock_capable || physical == (VkPhysicalDevice)&mock_capable_khr;
    features->geometryShader = VK_TRUE;
}

static void VKAPI_CALL mock_features2(VkPhysicalDevice physical, VkPhysicalDeviceFeatures2 *features)
{
    mock_features(physical, &features->features);
    driver_saw_divisor_features = false;
    for (VkBaseOutStructure *s = features->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT) {
            driver_saw_divisor_features = true;
            ((VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT *)s)->vertexAttributeInstanceRateDivisor = VK_TRUE;
            ((VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT *)s)->vertexAttributeInstanceRateZeroDivisor = VK_TRUE;
        }
    }
}

static void VKAPI_CALL mock_properties(VkPhysicalDevice physical, VkPhysicalDeviceProperties *properties)
{
    memset(properties, 0, sizeof(*properties));
    strcpy(properties->deviceName, "mock");
    bool arm = physical == (VkPhysicalDevice)&mock_arm || physical == (VkPhysicalDevice)&mock_zink_arm;
    properties->vendorID = arm ? 0x13b5 : 0;
    properties->limits.maxFragmentDualSrcAttachments =
        physical == (VkPhysicalDevice)&mock_capable || physical == (VkPhysicalDevice)&mock_capable_khr;
    properties->limits.maxBoundDescriptorSets = 15;
    properties->limits.maxVertexOutputComponents = 64;
    properties->limits.maxFragmentInputComponents = 64;
}

static void VKAPI_CALL mock_properties2(VkPhysicalDevice physical, VkPhysicalDeviceProperties2 *properties)
{
    mock_properties(physical, &properties->properties);
    driver_saw_divisor_props_ext = false;
    driver_saw_divisor_props_khr = false;
    for (VkBaseOutStructure *s = properties->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_EXT) {
            driver_saw_divisor_props_ext = true;
            ((VkPhysicalDeviceVertexAttributeDivisorPropertiesEXT *)s)->maxVertexAttribDivisor = 256;
        } else if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_KHR) {
            driver_saw_divisor_props_khr = true;
            ((VkPhysicalDeviceVertexAttributeDivisorPropertiesKHR *)s)->maxVertexAttribDivisor = 256;
            ((VkPhysicalDeviceVertexAttributeDivisorPropertiesKHR *)s)->supportsNonZeroFirstInstance = VK_TRUE;
        } else if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRM_PROPERTIES_EXT) {
            VkPhysicalDeviceDrmPropertiesEXT *drm = (VkPhysicalDeviceDrmPropertiesEXT *)s;
            bool own = physical == (VkPhysicalDevice)&mock_capable;
            drm->hasPrimary = drm->hasRender = own;
            drm->primaryMajor = drm->renderMajor = own ? 226 : 0;
            drm->primaryMinor = 0;
            drm->renderMinor = own ? 128 : 0;
        }
    }
}

static void VKAPI_CALL mock_queue_family_properties(VkPhysicalDevice physical, uint32_t *count,
                                                    VkQueueFamilyProperties *properties)
{
    static const VkQueueFamilyProperties families[3] = {
        {.queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT, .queueCount = 16},
        {.queueFlags = VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT, .queueCount = 16},
        {.queueFlags = VK_QUEUE_TRANSFER_BIT, .queueCount = 1},
    };
    if (!properties) {
        *count = 3;
        return;
    }
    uint32_t n = *count < 3 ? *count : 3;
    memcpy(properties, families, n * sizeof(families[0]));
    *count = n;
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

static void VKAPI_CALL mock_format_properties(VkPhysicalDevice physical, VkFormat format, VkFormatProperties *out)
{
    memset(out, 0, sizeof(*out));
    if (physical == (VkPhysicalDevice)&mock_capable) {
        if (format == VK_FORMAT_A2R10G10B10_SNORM_PACK32 || format == VK_FORMAT_A2B10G10R10_SNORM_PACK32)
            out->bufferFeatures = VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT;
    } else if (physical != (VkPhysicalDevice)&mock_capable_khr) {
        if (format == VK_FORMAT_A2B10G10R10_SNORM_PACK32)
            out->bufferFeatures = VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT;
    }
}

static void VKAPI_CALL mock_format_properties2(VkPhysicalDevice physical, VkFormat format, VkFormatProperties2 *out)
{
    mock_format_properties(physical, format, &out->formatProperties);
    for (VkBaseOutStructure *s = out->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3) {
            VkFormatProperties3 *p3 = (VkFormatProperties3 *)s;
            p3->linearTilingFeatures = out->formatProperties.linearTilingFeatures;
            p3->optimalTilingFeatures = out->formatProperties.optimalTilingFeatures;
            p3->bufferFeatures = out->formatProperties.bufferFeatures;
        }
    }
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
    driver_create_device_calls++;
    driver_last_create_device_allocator = allocator;
    driver_saw_dual_source = info->pEnabledFeatures && info->pEnabledFeatures->dualSrcBlend;
    mock_maintenance4_enabled = false;
    driver_saw_divisor_features = false;
    driver_saw_divisor_ext = false;
    driver_enabled_ext_count = info->enabledExtensionCount;
    for (uint32_t i = 0; i < info->enabledExtensionCount; i++) {
        if (!strcmp(info->ppEnabledExtensionNames[i], VK_KHR_MAINTENANCE_4_EXTENSION_NAME))
            mock_maintenance4_enabled = true;
        if (!strcmp(info->ppEnabledExtensionNames[i], VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME))
            driver_saw_divisor_ext = true;
    }
    for (const VkBaseInStructure *p = info->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 &&
            ((const VkPhysicalDeviceFeatures2 *)p)->features.dualSrcBlend)
            driver_saw_dual_source = VK_TRUE;
        if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT)
            driver_saw_divisor_features = true;
    }
    VkPhysicalDeviceFeatures supported;
    mock_features(physical, &supported);
    if (driver_saw_dual_source && !supported.dualSrcBlend)
        return VK_ERROR_FEATURE_NOT_PRESENT;
    if (driver_saw_divisor_ext && physical != (VkPhysicalDevice)&mock_capable)
        return VK_ERROR_EXTENSION_NOT_PRESENT;
    *device = (VkDevice)&mock_device;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_device(VkDevice device, const VkAllocationCallbacks *allocator)
{
    driver_destroy_device_calls++;
    driver_last_destroy_device_allocator = allocator;
    if (driver_destroy_event_count < 32)
        driver_destroy_events[driver_destroy_event_count++] = EVT_DESTROY_DEVICE;
}

static void capture_code(const uint32_t *words, size_t size)
{
    free(driver_code);
    driver_code_count = size / sizeof(uint32_t);
    driver_code = malloc(size);
    memcpy(driver_code, words, size);
}

static const uint32_t *find_driver_mod_code(VkShaderModule mod, size_t *out_count)
{
    for (uint32_t i = 0; i < MOCK_MOD_HIST; i++) {
        uint32_t idx = (driver_mod_hist_next - 1u - i) % MOCK_MOD_HIST;
        if (driver_mod_handles[idx] == mod && driver_mod_counts[idx] > 0) {
            *out_count = driver_mod_counts[idx];
            return driver_mod_words[idx];
        }
    }
    *out_count = 0;
    return NULL;
}

static VkResult VKAPI_CALL mock_create_shader_module(VkDevice device, const VkShaderModuleCreateInfo *info,
                                                     const VkAllocationCallbacks *allocator, VkShaderModule *module)
{
    driver_create_shader_module_calls++;
    capture_code(info->pCode, info->codeSize);
    *module = (VkShaderModule)(uintptr_t)(mock_next_handle++);
    uint32_t slot = driver_mod_hist_next++ % MOCK_MOD_HIST;
    driver_mod_handles[slot] = *module;
    size_t wc = info->codeSize / sizeof(uint32_t);
    driver_mod_counts[slot] = wc <= 512 ? wc : 0;
    if (driver_mod_counts[slot])
        memcpy(driver_mod_words[slot], info->pCode, info->codeSize);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_shader_module(VkDevice device, VkShaderModule module,
                                                  const VkAllocationCallbacks *allocator)
{
    driver_destroy_shader_module_calls++;
}

struct mock_rp_entry {
    VkRenderPass rp;
    uint32_t subpass_count;
    uint8_t subpass_flags[4];
};
static struct mock_rp_entry mock_rps[64];
static uint32_t mock_rp_next;

static void mock_rp_lookup(VkRenderPass rp, uint32_t subpass, bool *has_color, bool *has_ds)
{
    *has_color = false;
    *has_ds = false;
    for (uint32_t i = 0; i < 64; i++) {
        uint32_t idx = (mock_rp_next - 1u - i) % 64;
        if (mock_rps[idx].rp == rp) {
            if (subpass < mock_rps[idx].subpass_count) {
                *has_color = (mock_rps[idx].subpass_flags[subpass] & 1u) != 0;
                *has_ds = (mock_rps[idx].subpass_flags[subpass] & 2u) != 0;
            }
            return;
        }
    }
}

static VkResult VKAPI_CALL mock_create_graphics_pipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                          const VkGraphicsPipelineCreateInfo *infos,
                                                          const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    uint32_t call_idx = driver_create_graphics_pipelines_calls++;
    driver_last_pipeline_cache = cache;
    driver_last_create_pipeline_allocator = allocator;
    driver_batch_count = count;
    if ((int)call_idx == mock_arm_oom_on_call) {
        fail_after_allocations = 0;
        mock_arm_oom_on_call = -1;
    }
    VkGraphicsPipelineLibraryFlagsEXT info0_gpl = 0;
    const VkPipelineRenderingCreateInfo *info0_rend = NULL;
    if (count > 0) {
        for (const VkBaseInStructure *s = infos[0].pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT)
                info0_gpl = ((const VkGraphicsPipelineLibraryCreateInfoEXT *)s)->flags;
            else if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO &&
                     infos[0].renderPass == VK_NULL_HANDLE)
                info0_rend = (const VkPipelineRenderingCreateInfo *)s;
        }
    }
    bool info0_has_pre_rast =
        (info0_gpl == 0) || (info0_gpl & VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT);
    bool info0_has_fs = (info0_gpl == 0) || (info0_gpl & VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT);
    bool info0_has_foi =
        (info0_gpl == 0) || (info0_gpl & VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT);

    bool dyn_raster_discard = false;
    bool dyn_sample_mask = false;
    bool dyn_blend_enable = false;
    bool dyn_blend_eq = false;
    bool dyn_color_write_mask = false;
    if (count > 0 && infos[0].pDynamicState && infos[0].pDynamicState->pDynamicStates) {
        for (uint32_t i = 0; i < infos[0].pDynamicState->dynamicStateCount; i++) {
            VkDynamicState st = infos[0].pDynamicState->pDynamicStates[i];
            if (st == VK_DYNAMIC_STATE_RASTERIZER_DISCARD_ENABLE)
                dyn_raster_discard = true;
            else if (st == VK_DYNAMIC_STATE_SAMPLE_MASK_EXT)
                dyn_sample_mask = true;
            else if (st == VK_DYNAMIC_STATE_COLOR_BLEND_ENABLE_EXT)
                dyn_blend_enable = true;
            else if (st == VK_DYNAMIC_STATE_COLOR_BLEND_EQUATION_EXT)
                dyn_blend_eq = true;
            else if (st == VK_DYNAMIC_STATE_COLOR_WRITE_MASK_EXT)
                dyn_color_write_mask = true;
        }
    }
    bool dyn_blend_attachments = dyn_blend_enable && dyn_blend_eq && dyn_color_write_mask;
    bool active_raster = count > 0 &&
                         (!(info0_has_pre_rast && infos[0].pRasterizationState &&
                            infos[0].pRasterizationState->rasterizerDiscardEnable) ||
                          dyn_raster_discard);
    bool rp_has_ds = false;
    bool rp_has_color = false;
    if (count > 0) {
        if (infos[0].renderPass != VK_NULL_HANDLE) {
            mock_rp_lookup(infos[0].renderPass, infos[0].subpass, &rp_has_color, &rp_has_ds);
        } else if (info0_rend) {
            rp_has_ds = info0_rend->depthAttachmentFormat != VK_FORMAT_UNDEFINED ||
                        info0_rend->stencilAttachmentFormat != VK_FORMAT_UNDEFINED;
            rp_has_color = info0_rend->colorAttachmentCount != 0;
        } else {
            rp_has_ds = (info0_gpl == 0);
            rp_has_color = (info0_gpl == 0);
        }
    }
    bool use_ms = count > 0 && (info0_has_fs || info0_has_foi) && active_raster && infos[0].pMultisampleState != NULL;
    bool use_ds = count > 0 && info0_has_fs && active_raster && rp_has_ds && infos[0].pDepthStencilState != NULL;
    bool use_cb =
        count > 0 && info0_has_foi && active_raster && rp_has_color && infos[0].pColorBlendState != NULL;

    if (count > 0 && call_idx < 4) {
        driver_pipeline_create_flags[call_idx] = infos[0].flags;
        driver_pipeline_flags2[call_idx] = 0;
        driver_pipeline_gpl_flags[call_idx] = info0_gpl;
        driver_pipeline_stage_count[call_idx] = infos[0].stageCount;
        uint32_t sc = infos[0].stageCount < 8 ? infos[0].stageCount : 8;
        for (uint32_t s = 0; s < sc && infos[0].pStages; s++) {
            driver_pipeline_stage_flags[call_idx][s] = infos[0].pStages[s].stage;
            driver_pipeline_stage_modules[call_idx][s] = infos[0].pStages[s].module;
        }
        driver_pipeline_view_mask[call_idx] = 0;
        driver_pipeline_depth_fmt[call_idx] = VK_FORMAT_UNDEFINED;
        driver_pipeline_stencil_fmt[call_idx] = VK_FORMAT_UNDEFINED;
        driver_pipeline_color_att_count[call_idx] = 0;
        memset(driver_pipeline_color_formats[call_idx], 0, sizeof(driver_pipeline_color_formats[call_idx]));
        driver_pipeline_layouts[call_idx] = infos[0].layout;
        driver_pipeline_render_passes[call_idx] = infos[0].renderPass;
        driver_pipeline_vp_null[call_idx] =
            infos[0].pViewportState ? (infos[0].pViewportState->pViewports == NULL) : false;
        driver_pipeline_sc_null[call_idx] =
            infos[0].pViewportState ? (infos[0].pViewportState->pScissors == NULL) : false;
        for (const VkBaseInStructure *s = infos[0].pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO)
                driver_pipeline_flags2[call_idx] = ((const VkPipelineCreateFlags2CreateInfo *)s)->flags;
            else if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO &&
                     infos[0].renderPass == VK_NULL_HANDLE) {
                const VkPipelineRenderingCreateInfo *r = (const VkPipelineRenderingCreateInfo *)s;
                driver_pipeline_view_mask[call_idx] = r->viewMask;
                if (info0_has_fs || info0_has_foi) {
                    driver_pipeline_depth_fmt[call_idx] = r->depthAttachmentFormat;
                    driver_pipeline_stencil_fmt[call_idx] = r->stencilAttachmentFormat;
                }
                if (info0_has_foi) {
                    driver_pipeline_color_att_count[call_idx] = r->colorAttachmentCount;
                    uint32_t cn = r->colorAttachmentCount < 8 ? r->colorAttachmentCount : 8;
                    if (cn && r->pColorAttachmentFormats) {
                        memcpy(driver_pipeline_color_formats[call_idx], r->pColorAttachmentFormats,
                               cn * sizeof(VkFormat));
                    }
                }
            }
        }
        driver_pipeline_has_ms[call_idx] = use_ms;
        driver_pipeline_ms_samples[call_idx] = 0;
        driver_pipeline_ms_has_mask[call_idx] = false;
        memset(driver_pipeline_ms_mask[call_idx], 0, sizeof(driver_pipeline_ms_mask[call_idx]));
        if (use_ms) {
            driver_pipeline_ms_samples[call_idx] = infos[0].pMultisampleState->rasterizationSamples;
            if (!dyn_sample_mask && infos[0].pMultisampleState->pSampleMask) {
                uint32_t samples = (uint32_t)infos[0].pMultisampleState->rasterizationSamples;
                if (samples && samples <= 64 && (samples & (samples - 1)) == 0) {
                    uint32_t words = (samples + 31u) / 32u;
                    driver_pipeline_ms_has_mask[call_idx] = true;
                    memcpy(driver_pipeline_ms_mask[call_idx], infos[0].pMultisampleState->pSampleMask,
                           words * sizeof(VkSampleMask));
                }
            }
        }
        driver_pipeline_has_ds[call_idx] = use_ds;
        driver_pipeline_ds_test[call_idx] = VK_FALSE;
        driver_pipeline_ds_op[call_idx] = VK_COMPARE_OP_NEVER;
        if (use_ds) {
            driver_pipeline_ds_test[call_idx] = infos[0].pDepthStencilState->depthTestEnable;
            driver_pipeline_ds_op[call_idx] = infos[0].pDepthStencilState->depthCompareOp;
        }
        driver_pipeline_has_cb[call_idx] = use_cb;
    }
    bool check_fail_on_compile = mock_fail_on_compile_returns_required;
    if (check_fail_on_compile && mock_fail_on_compile_skip_calls > 0) {
        mock_fail_on_compile_skip_calls--;
        check_fail_on_compile = false;
    }
    if (count > 0) {
        const VkPipelineColorBlendStateCreateInfo *blend = infos[0].pColorBlendState;
        if (use_cb && !dyn_blend_attachments && blend->pAttachments) {
            driver_attachment_count = blend->attachmentCount;
            memcpy(driver_attachments, blend->pAttachments, blend->attachmentCount * sizeof(*driver_attachments));
        }
        driver_pipeline_stage_module =
            (infos[0].stageCount && infos[0].pStages) ? infos[0].pStages[0].module : VK_NULL_HANDLE;
        if (infos[0].stageCount && infos[0].pStages) {
            const VkShaderModuleCreateInfo *module = infos[0].pStages[0].pNext;
            if (module && module->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                capture_code(module->pCode, module->codeSize);
        }
        driver_linked_library_count = 0;
        driver_linked_libraries_ptr = NULL;
        for (const VkBaseInStructure *s = infos[0].pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR) {
                const VkPipelineLibraryCreateInfoKHR *libs = (const VkPipelineLibraryCreateInfoKHR *)s;
                driver_linked_libraries_ptr = libs->pLibraries;
                driver_linked_library_count = libs->libraryCount > 8 ? 8 : libs->libraryCount;
                if (driver_linked_library_count && libs->pLibraries) {
                    memcpy(driver_linked_libraries, libs->pLibraries,
                           driver_linked_library_count * sizeof(*driver_linked_libraries));
                }
            }
        }
        if (use_ds)
            driver_pipeline_depth_op = infos[0].pDepthStencilState->depthCompareOp;
        driver_saw_pipeline_divisor = false;
        driver_pipeline_vi_pnext = infos[0].pVertexInputState ? infos[0].pVertexInputState->pNext : NULL;
        driver_pipeline_attrib_count = 0;
        if (infos[0].pVertexInputState) {
            for (const VkBaseInStructure *s = infos[0].pVertexInputState->pNext; s; s = s->pNext) {
                if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT)
                    driver_saw_pipeline_divisor = true;
            }
            driver_pipeline_attrib_count = infos[0].pVertexInputState->vertexAttributeDescriptionCount;
            if (driver_pipeline_attrib_count > 4)
                driver_pipeline_attrib_count = 4;
            if (driver_pipeline_attrib_count && infos[0].pVertexInputState->pVertexAttributeDescriptions) {
                memcpy(driver_pipeline_attribs, infos[0].pVertexInputState->pVertexAttributeDescriptions,
                       driver_pipeline_attrib_count * sizeof(*driver_pipeline_attribs));
            }
        }
    }
    bool any_missed = false;
    bool stop = false;
    for (uint32_t i = 0; i < count; i++) {
        if (stop) {
            pipelines[i] = VK_NULL_HANDLE;
            continue;
        }
        driver_batch_flags[i] = infos[i].flags;
        driver_batch_base_idx[i] = infos[i].basePipelineIndex;
        driver_batch_flags2[i] = 0;
        VkPipelineCreateFlags2 ef = infos[i].flags;
        for (const VkBaseInStructure *s = infos[i].pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO) {
                ef = ((const VkPipelineCreateFlags2CreateInfo *)s)->flags;
                if (i < 32)
                    driver_batch_flags2[i] = ef;
                break;
            }
        }
        if (check_fail_on_compile && (ef & VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT)) {
            pipelines[i] = VK_NULL_HANDLE;
            any_missed = true;
            if (ef & VK_PIPELINE_CREATE_2_EARLY_RETURN_ON_FAILURE_BIT)
                stop = true;
        } else {
            pipelines[i] = (VkPipeline)(uintptr_t)driver_next_pipeline++;
        }
    }
    return any_missed ? VK_PIPELINE_COMPILE_REQUIRED : VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_create_compute_pipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                         const VkComputePipelineCreateInfo *infos,
                                                         const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    driver_create_compute_pipelines_calls++;
    driver_last_create_compute_pipeline_allocator = allocator;
    for (uint32_t i = 0; i < count; i++) {
        if (i < 4) {
            driver_compute_stage_pnext[i] = infos[i].stage.pNext;
            driver_compute_inline_spirv_version[i] = 0;
            for (const VkBaseInStructure *s = infos[i].stage.pNext; s; s = s->pNext) {
                if (s->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO) {
                    const VkShaderModuleCreateInfo *m = (const VkShaderModuleCreateInfo *)s;
                    if (m->pCode && m->codeSize >= 2 * sizeof(uint32_t))
                        driver_compute_inline_spirv_version[i] = m->pCode[1];
                    break;
                }
            }
        }
        pipelines[i] = (VkPipeline)(uintptr_t)driver_next_pipeline++;
    }
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_create_pipeline_layout(VkDevice device, const VkPipelineLayoutCreateInfo *info,
                                                       const VkAllocationCallbacks *allocator,
                                                       VkPipelineLayout *layout)
{
    driver_create_pipeline_layout_calls++;
    *layout = (VkPipelineLayout)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_pipeline_layout(VkDevice device, VkPipelineLayout layout,
                                                    const VkAllocationCallbacks *allocator)
{
    driver_destroy_pipeline_layout_calls++;
    driver_last_destroyed_pipeline_layout = layout;
    if (driver_destroy_event_count < 32)
        driver_destroy_events[driver_destroy_event_count++] = EVT_DESTROY_PIPELINE_LAYOUT;
}

static VkResult VKAPI_CALL mock_create_render_pass(VkDevice device, const VkRenderPassCreateInfo *info,
                                                    const VkAllocationCallbacks *allocator,
                                                    VkRenderPass *render_pass)
{
    driver_create_render_pass_calls++;
    *render_pass = (VkRenderPass)(uintptr_t)(mock_next_handle++);
    struct mock_rp_entry *e = &mock_rps[mock_rp_next++ % 64];
    memset(e, 0, sizeof(*e));
    e->rp = *render_pass;
    if (info && info->subpassCount && info->pSubpasses) {
        e->subpass_count = info->subpassCount < 4 ? info->subpassCount : 4;
        for (uint32_t s = 0; s < e->subpass_count; s++) {
            const VkSubpassDescription *sub = &info->pSubpasses[s];
            if (sub->pColorAttachments) {
                for (uint32_t a = 0; a < sub->colorAttachmentCount; a++) {
                    if (sub->pColorAttachments[a].attachment != VK_ATTACHMENT_UNUSED) {
                        e->subpass_flags[s] |= 1u;
                        break;
                    }
                }
            }
            if (sub->pDepthStencilAttachment && sub->pDepthStencilAttachment->attachment != VK_ATTACHMENT_UNUSED)
                e->subpass_flags[s] |= 2u;
        }
    }
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_create_render_pass2(VkDevice device, const VkRenderPassCreateInfo2 *info,
                                                     const VkAllocationCallbacks *allocator,
                                                     VkRenderPass *render_pass)
{
    driver_create_render_pass_calls++;
    *render_pass = (VkRenderPass)(uintptr_t)(mock_next_handle++);
    struct mock_rp_entry *e = &mock_rps[mock_rp_next++ % 64];
    memset(e, 0, sizeof(*e));
    e->rp = *render_pass;
    if (info && info->subpassCount && info->pSubpasses) {
        e->subpass_count = info->subpassCount < 4 ? info->subpassCount : 4;
        for (uint32_t s = 0; s < e->subpass_count; s++) {
            const VkSubpassDescription2 *sub = &info->pSubpasses[s];
            if (sub->pColorAttachments) {
                for (uint32_t a = 0; a < sub->colorAttachmentCount; a++) {
                    if (sub->pColorAttachments[a].attachment != VK_ATTACHMENT_UNUSED) {
                        e->subpass_flags[s] |= 1u;
                        break;
                    }
                }
            }
            if (sub->pDepthStencilAttachment && sub->pDepthStencilAttachment->attachment != VK_ATTACHMENT_UNUSED)
                e->subpass_flags[s] |= 2u;
        }
    }
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_render_pass(VkDevice device, VkRenderPass render_pass,
                                                const VkAllocationCallbacks *allocator)
{
    driver_destroy_render_pass_calls++;
    driver_last_destroyed_render_pass = render_pass;
    if (driver_destroy_event_count < 32)
        driver_destroy_events[driver_destroy_event_count++] = EVT_DESTROY_RENDER_PASS;
}

static void VKAPI_CALL mock_bind_pipeline(VkCommandBuffer cmd, VkPipelineBindPoint point, VkPipeline pipeline) {}

static void VKAPI_CALL mock_destroy_pipeline(VkDevice device, VkPipeline pipeline,
                                             const VkAllocationCallbacks *allocator)
{
    driver_last_destroy_pipeline_allocator = allocator;
    struct device *dev = device_from_handle(device);
    if (dev && pipeline != VK_NULL_HANDLE) {
        uint64_t key = (uint64_t)(uintptr_t)pipeline;
        if (map_get(&dev->pipeline_libraries, key) || map_get(&dev->depth_pipelines, key) ||
            map_get(&dev->owned_temp_libs, key) || map_get(&dev->held_pipelines, key) ||
            map_get(&dev->null_alloc_pipelines, key))
            driver_destroy_saw_attached_state = true;
    }
    driver_destroyed_pipeline = pipeline;
    if (driver_destroyed_pipeline_count < 16)
        driver_destroyed_pipelines[driver_destroyed_pipeline_count++] = pipeline;
    if (driver_destroy_event_count < 32)
        driver_destroy_events[driver_destroy_event_count++] = EVT_DESTROY_PIPELINE;
}

static void VKAPI_CALL mock_set_vertex_input(VkCommandBuffer cmd, uint32_t binding_count,
                                             const VkVertexInputBindingDescription2EXT *bindings,
                                             uint32_t attribute_count,
                                             const VkVertexInputAttributeDescription2EXT *attributes)
{
    driver_set_vertex_input_calls++;
    driver_dyn_bindings_ptr = bindings;
    driver_dyn_binding_count = binding_count > 4 ? 4 : binding_count;
    if (driver_dyn_binding_count && bindings)
        memcpy(driver_dyn_bindings, bindings, driver_dyn_binding_count * sizeof(*driver_dyn_bindings));
    driver_dyn_attribs_ptr = attributes;
    driver_dyn_attrib_count = attribute_count > 4 ? 4 : attribute_count;
    if (driver_dyn_attrib_count && attributes)
        memcpy(driver_dyn_attribs, attributes, driver_dyn_attrib_count * sizeof(*driver_dyn_attribs));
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

static struct mock_mem mock_mems[128];
static struct mock_buf mock_bufs[128];
static VkResult mock_bind_buffer_result = VK_SUCCESS;
static VkResult mock_map_memory_result = VK_SUCCESS;
static uint32_t driver_bind_buffer_calls;
static uint32_t driver_bind_buffer2_calls;
static uint32_t driver_map_memory_calls;
static uint32_t driver_map_memory2_calls;
static uint32_t driver_unmap_memory_calls;
static uint32_t driver_unmap_memory2_calls;
static const uint8_t *driver_copy_src;
static VkBufferImageCopy driver_copy_region;
static uint32_t driver_copy_count;

static struct object mock_queues[4][16];
struct submit_trace {
    VkQueue queue;
    uint32_t signal_count;
    VkSemaphore signal_sems[16];
    uint32_t wait_count;
    VkSemaphore wait_sems[16];
};
static struct submit_trace driver_submit_traces[16];
static uint32_t driver_submit_trace_count;
static uint32_t driver_init_pool_family;
static uint32_t driver_clear_calls;
static uint32_t driver_barrier_calls;
static uint32_t driver_queue_submit_calls;
static uint32_t driver_queue_wait_idle_calls;
static uint32_t driver_device_wait_idle_calls;
static uint32_t driver_fence_wait_calls;
static uint32_t driver_get_fence_status_calls;
static uint32_t driver_sem_create_calls;
static uint32_t driver_sem_destroy_calls;
static uint32_t driver_fence_destroy_calls;
static uint32_t driver_pool_destroy_calls;
static uint32_t driver_pool_reset_calls;
static uint32_t driver_image_destroy_calls;
static uint32_t driver_buffer_destroy_calls;
static uint32_t driver_free_memory_calls;
static uint32_t driver_free_cmd_calls;
static uint32_t driver_free_cmd_total;
static uint32_t driver_submit_signal_sems;
static uint32_t driver_submit_wait_sems;
static VkPipelineStageFlags driver_submit_wait_stage;
static VkResult mock_queue_submit_result = VK_SUCCESS;
static VkResult mock_wait_fences_result = VK_SUCCESS;
static VkResult mock_queue_wait_idle_result = VK_SUCCESS;
static VkResult mock_device_wait_idle_result = VK_SUCCESS;
static VkResult mock_get_fence_status_result = VK_SUCCESS;
static VkPipelineStageFlags driver_last_barrier_dst_stage;
static VkImageLayout driver_last_barrier_new_layout;
static VkImageUsageFlags driver_last_image_usage;
static VkDescriptorImageInfo driver_desc_images[8];
static uint32_t driver_desc_image_count;
static VkImageView driver_created_image_view;

static VkResult VKAPI_CALL mock_create_image(VkDevice device, const VkImageCreateInfo *info,
                                             const VkAllocationCallbacks *allocator, VkImage *image)
{
    driver_last_image_usage = info->usage;
    *image = (VkImage)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_image(VkDevice device, VkImage image, const VkAllocationCallbacks *allocator)
{
    driver_image_destroy_calls++;
}

static void VKAPI_CALL mock_get_image_memory_requirements(VkDevice device, VkImage image, VkMemoryRequirements *req)
{
    memset(req, 0, sizeof(*req));
    req->size = 256;
    req->alignment = 64;
    req->memoryTypeBits = 1;
}

static VkResult VKAPI_CALL mock_bind_image_memory(VkDevice device, VkImage image, VkDeviceMemory memory,
                                                  VkDeviceSize offset)
{
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_create_image_view(VkDevice device, const VkImageViewCreateInfo *info,
                                                  const VkAllocationCallbacks *allocator, VkImageView *view)
{
    driver_created_image_view = (VkImageView)(uintptr_t)(mock_next_handle++);
    *view = driver_created_image_view;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_image_view(VkDevice device, VkImageView view,
                                               const VkAllocationCallbacks *allocator) {}

static VkResult VKAPI_CALL mock_create_buffer_view(VkDevice device, const VkBufferViewCreateInfo *info,
                                                   const VkAllocationCallbacks *allocator, VkBufferView *view)
{
    *view = (VkBufferView)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_buffer_view(VkDevice device, VkBufferView view,
                                                const VkAllocationCallbacks *allocator) {}

static void VKAPI_CALL mock_get_device_queue(VkDevice device, uint32_t family, uint32_t index, VkQueue *queue)
{
    struct object *q = &mock_queues[family % 4][index % 16];
    q->dispatch = &device_table;
    *queue = (VkQueue)q;
}

static void VKAPI_CALL mock_get_device_queue2(VkDevice device, const VkDeviceQueueInfo2 *info, VkQueue *queue)
{
    struct object *q = &mock_queues[info->queueFamilyIndex % 4][info->queueIndex % 16];
    q->dispatch = &device_table;
    *queue = (VkQueue)q;
}

static VkResult VKAPI_CALL mock_create_command_pool(VkDevice device, const VkCommandPoolCreateInfo *info,
                                                    const VkAllocationCallbacks *allocator, VkCommandPool *pool)
{
    driver_init_pool_family = info->queueFamilyIndex;
    *pool = (VkCommandPool)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_end_command_buffer(VkCommandBuffer cmd)
{
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_cmd_pipeline_barrier(
    VkCommandBuffer cmd, VkPipelineStageFlags src_stage, VkPipelineStageFlags dst_stage, VkDependencyFlags dep,
    uint32_t mem_count, const VkMemoryBarrier *mem, uint32_t buf_count, const VkBufferMemoryBarrier *buf,
    uint32_t img_count, const VkImageMemoryBarrier *img)
{
    driver_barrier_calls++;
    driver_last_barrier_dst_stage = dst_stage;
    if (img_count && img)
        driver_last_barrier_new_layout = img[0].newLayout;
}

static void VKAPI_CALL mock_cmd_clear_color_image(VkCommandBuffer cmd, VkImage image, VkImageLayout layout,
                                                  const VkClearColorValue *color, uint32_t range_count,
                                                  const VkImageSubresourceRange *ranges)
{
    driver_clear_calls++;
}

static VkResult VKAPI_CALL mock_create_fence(VkDevice device, const VkFenceCreateInfo *info,
                                             const VkAllocationCallbacks *allocator, VkFence *fence)
{
    *fence = (VkFence)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_wait_for_fences(VkDevice device, uint32_t count, const VkFence *fences,
                                                VkBool32 wait_all, uint64_t timeout)
{
    driver_fence_wait_calls++;
    return mock_wait_fences_result;
}

static VkResult VKAPI_CALL mock_get_fence_status(VkDevice device, VkFence fence)
{
    driver_get_fence_status_calls++;
    return mock_get_fence_status_result;
}

static void VKAPI_CALL mock_destroy_fence(VkDevice device, VkFence fence, const VkAllocationCallbacks *allocator)
{
    driver_fence_destroy_calls++;
}

static VkResult VKAPI_CALL mock_create_semaphore(VkDevice device, const VkSemaphoreCreateInfo *info,
                                                 const VkAllocationCallbacks *allocator, VkSemaphore *sem)
{
    driver_sem_create_calls++;
    *sem = (VkSemaphore)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_semaphore(VkDevice device, VkSemaphore sem, const VkAllocationCallbacks *allocator)
{
    driver_sem_destroy_calls++;
}

static VkResult VKAPI_CALL mock_queue_submit(VkQueue queue, uint32_t count, const VkSubmitInfo *submits, VkFence fence)
{
    driver_queue_submit_calls++;
    if (mock_queue_submit_result != VK_SUCCESS)
        return mock_queue_submit_result;
    for (uint32_t i = 0; i < count; i++) {
        if (driver_submit_trace_count < 16) {
            struct submit_trace *t = &driver_submit_traces[driver_submit_trace_count++];
            memset(t, 0, sizeof(*t));
            t->queue = queue;
            t->signal_count = submits[i].signalSemaphoreCount;
            for (uint32_t j = 0; j < submits[i].signalSemaphoreCount && j < 16 && submits[i].pSignalSemaphores; j++)
                t->signal_sems[j] = submits[i].pSignalSemaphores[j];
            t->wait_count = submits[i].waitSemaphoreCount;
            for (uint32_t j = 0; j < submits[i].waitSemaphoreCount && j < 16 && submits[i].pWaitSemaphores; j++)
                t->wait_sems[j] = submits[i].pWaitSemaphores[j];
        }
        driver_submit_signal_sems += submits[i].signalSemaphoreCount;
        driver_submit_wait_sems += submits[i].waitSemaphoreCount;
        if (submits[i].waitSemaphoreCount && submits[i].pWaitDstStageMask)
            driver_submit_wait_stage = submits[i].pWaitDstStageMask[0];
    }
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_queue_wait_idle(VkQueue queue)
{
    driver_queue_wait_idle_calls++;
    return mock_queue_wait_idle_result;
}

static VkResult VKAPI_CALL mock_device_wait_idle(VkDevice device)
{
    driver_device_wait_idle_calls++;
    return mock_device_wait_idle_result;
}

static uint32_t driver_desc_null_buffers;
static uint32_t driver_desc_null_images;
static uint32_t driver_desc_null_texels;
static uint32_t driver_desc_total_buffers;
static uint32_t driver_desc_total_images;
static uint32_t driver_desc_total_texels;
static uint32_t driver_desc_non_general_images;
static uint32_t driver_desc_copy_count;
static uint32_t driver_desc_inline_ub_bytes;
static uint32_t driver_update_descriptor_sets_calls;
static uint32_t driver_cmd_push_descriptor_set_calls;
static uint32_t driver_create_ds_layout_calls;
static uint32_t driver_destroy_ds_layout_calls;
static uint32_t driver_alloc_ds_calls;
static uint32_t driver_free_ds_calls;
static uint32_t driver_reset_ds_pool_calls;
static uint32_t driver_destroy_ds_pool_calls;
static VkResult mock_alloc_ds_result = VK_SUCCESS;
struct driver_write_trace {
    uint32_t dst_binding;
    uint32_t dst_array_element;
    uint32_t descriptor_count;
};
static struct driver_write_trace driver_write_traces[16];
static uint32_t driver_write_trace_count;
static uint32_t driver_template_update_calls;
static uint32_t driver_template_push_calls;
static VkBuffer driver_template_last_buffer;
static VkImageView driver_template_last_image;
static VkImageLayout driver_template_last_layout;
static VkSharingMode driver_last_buf_sharing_mode;
static uint32_t driver_last_buf_family_count;

static void reset_desc_counters(void)
{
    driver_desc_null_buffers = driver_desc_null_images = driver_desc_null_texels = 0;
    driver_desc_total_buffers = driver_desc_total_images = driver_desc_total_texels = 0;
    driver_desc_non_general_images = driver_desc_copy_count = driver_desc_inline_ub_bytes = 0;
    driver_write_trace_count = 0;
}

static void capture_desc_writes(uint32_t count, const VkWriteDescriptorSet *writes)
{
    driver_desc_image_count = 0;
    for (uint32_t i = 0; i < count; i++) {
        if (writes[i].descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) {
            for (const VkBaseInStructure *p = writes[i].pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_INLINE_UNIFORM_BLOCK) {
                    const VkWriteDescriptorSetInlineUniformBlock *iub =
                        (const VkWriteDescriptorSetInlineUniformBlock *)p;
                    if (iub->pData)
                        driver_desc_inline_ub_bytes += iub->dataSize;
                }
            }
        }
        if (writes[i].pBufferInfo) {
            for (uint32_t j = 0; j < writes[i].descriptorCount; j++) {
                driver_desc_total_buffers++;
                if (writes[i].pBufferInfo[j].buffer == VK_NULL_HANDLE)
                    driver_desc_null_buffers++;
            }
        }
        if (writes[i].pImageInfo) {
            for (uint32_t j = 0; j < writes[i].descriptorCount; j++) {
                if (driver_desc_image_count < 8)
                    driver_desc_images[driver_desc_image_count++] = writes[i].pImageInfo[j];
                driver_desc_total_images++;
                if (writes[i].pImageInfo[j].imageView == VK_NULL_HANDLE)
                    driver_desc_null_images++;
                if (writes[i].pImageInfo[j].imageLayout != VK_IMAGE_LAYOUT_GENERAL)
                    driver_desc_non_general_images++;
            }
        }
        if (writes[i].pTexelBufferView) {
            for (uint32_t j = 0; j < writes[i].descriptorCount; j++) {
                driver_desc_total_texels++;
                if (writes[i].pTexelBufferView[j] == VK_NULL_HANDLE)
                    driver_desc_null_texels++;
            }
        }
    }
}

static void VKAPI_CALL mock_update_descriptor_sets(VkDevice device, uint32_t write_count,
                                                   const VkWriteDescriptorSet *writes, uint32_t copy_count,
                                                   const VkCopyDescriptorSet *copies)
{
    driver_update_descriptor_sets_calls++;
    for (uint32_t i = 0; i < write_count; i++) {
        if (driver_write_trace_count < 16) {
            driver_write_traces[driver_write_trace_count++] = (struct driver_write_trace){
                .dst_binding = writes[i].dstBinding,
                .dst_array_element = writes[i].dstArrayElement,
                .descriptor_count = writes[i].descriptorCount,
            };
        }
    }
    capture_desc_writes(write_count, writes);
    driver_desc_copy_count += copy_count;
}

static VkResult VKAPI_CALL mock_create_descriptor_set_layout(VkDevice device,
                                                             const VkDescriptorSetLayoutCreateInfo *info,
                                                             const VkAllocationCallbacks *allocator,
                                                             VkDescriptorSetLayout *layout)
{
    driver_create_ds_layout_calls++;
    *layout = (VkDescriptorSetLayout)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_descriptor_set_layout(VkDevice device, VkDescriptorSetLayout layout,
                                                          const VkAllocationCallbacks *allocator)
{
    driver_destroy_ds_layout_calls++;
}

static VkResult VKAPI_CALL mock_allocate_descriptor_sets(VkDevice device, const VkDescriptorSetAllocateInfo *info,
                                                         VkDescriptorSet *sets)
{
    driver_alloc_ds_calls++;
    if (mock_alloc_ds_result != VK_SUCCESS)
        return mock_alloc_ds_result;
    for (uint32_t i = 0; i < info->descriptorSetCount; i++)
        sets[i] = (VkDescriptorSet)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_free_descriptor_sets(VkDevice device, VkDescriptorPool pool, uint32_t count,
                                                     const VkDescriptorSet *sets)
{
    driver_free_ds_calls++;
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_reset_descriptor_pool(VkDevice device, VkDescriptorPool pool,
                                                      VkDescriptorPoolResetFlags flags)
{
    driver_reset_ds_pool_calls++;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_descriptor_pool(VkDevice device, VkDescriptorPool pool,
                                                    const VkAllocationCallbacks *allocator)
{
    driver_destroy_ds_pool_calls++;
}

static void VKAPI_CALL mock_cmd_push_descriptor_set(VkCommandBuffer cmd, VkPipelineBindPoint bind_point,
                                                    VkPipelineLayout layout, uint32_t set, uint32_t write_count,
                                                    const VkWriteDescriptorSet *writes)
{
    driver_cmd_push_descriptor_set_calls++;
    capture_desc_writes(write_count, writes);
}

static VkResult VKAPI_CALL mock_create_descriptor_update_template(VkDevice device,
                                                                  const VkDescriptorUpdateTemplateCreateInfo *info,
                                                                  const VkAllocationCallbacks *allocator,
                                                                  VkDescriptorUpdateTemplate *tmpl)
{
    *tmpl = (VkDescriptorUpdateTemplate)(uintptr_t)(mock_next_handle++);
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_descriptor_update_template(VkDevice device, VkDescriptorUpdateTemplate tmpl,
                                                               const VkAllocationCallbacks *allocator) {}

struct small_template_data {
    VkDescriptorBufferInfo buf;
    VkDescriptorImageInfo img;
};

static void VKAPI_CALL mock_update_descriptor_set_with_template(VkDevice device, VkDescriptorSet set,
                                                                VkDescriptorUpdateTemplate tmpl, const void *data)
{
    driver_template_update_calls++;
    if (data) {
        const struct small_template_data *d = data;
        driver_template_last_buffer = d->buf.buffer;
        driver_template_last_image = d->img.imageView;
        driver_template_last_layout = d->img.imageLayout;
    }
}

static void VKAPI_CALL mock_cmd_push_descriptor_set_with_template(VkCommandBuffer cmd, VkDescriptorUpdateTemplate tmpl,
                                                                  VkPipelineLayout layout, uint32_t set,
                                                                  const void *data)
{
    driver_template_push_calls++;
    if (data) {
        const struct small_template_data *d = data;
        driver_template_last_buffer = d->buf.buffer;
        driver_template_last_image = d->img.imageView;
        driver_template_last_layout = d->img.imageLayout;
    }
}

static VkResult VKAPI_CALL mock_create_buffer(VkDevice device, const VkBufferCreateInfo *info,
                                              const VkAllocationCallbacks *allocator, VkBuffer *buffer)
{
    driver_last_buf_sharing_mode = info->sharingMode;
    driver_last_buf_family_count = info->queueFamilyIndexCount;
    for (size_t i = 0; i < sizeof(mock_bufs) / sizeof(mock_bufs[0]); i++) {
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
    driver_buffer_destroy_calls++;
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
    for (size_t i = 0; i < sizeof(mock_mems) / sizeof(mock_mems[0]); i++) {
        if (!mock_mems[i].used) {
            size_t bytes = info->allocationSize ? (size_t)info->allocationSize : 1;
            mock_mems[i].data = malloc(bytes);
            if (!mock_mems[i].data)
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            memset(mock_mems[i].data, 0, bytes);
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
    driver_free_memory_calls++;
    if (memory) {
        struct mock_mem *m = (struct mock_mem *)memory;
        free(m->data);
        memset(m, 0, sizeof(*m));
    }
}

static VkResult VKAPI_CALL mock_bind_buffer_memory(VkDevice device, VkBuffer buffer, VkDeviceMemory memory,
                                                   VkDeviceSize offset)
{
    driver_bind_buffer_calls++;
    if (mock_bind_buffer_result != VK_SUCCESS)
        return mock_bind_buffer_result;
    struct mock_buf *b = (struct mock_buf *)buffer;
    b->mem = (struct mock_mem *)memory;
    b->offset = offset;
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_bind_buffer_memory2(VkDevice device, uint32_t count,
                                                    const VkBindBufferMemoryInfo *infos)
{
    driver_bind_buffer2_calls++;
    if (mock_bind_buffer_result != VK_SUCCESS)
        return mock_bind_buffer_result;
    for (uint32_t i = 0; i < count; i++) {
        struct mock_buf *b = (struct mock_buf *)infos[i].buffer;
        b->mem = (struct mock_mem *)infos[i].memory;
        b->offset = infos[i].memoryOffset;
    }
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_map_memory(VkDevice device, VkDeviceMemory memory, VkDeviceSize offset,
                                           VkDeviceSize size, VkMemoryMapFlags flags, void **data)
{
    driver_map_memory_calls++;
    if (mock_map_memory_result != VK_SUCCESS)
        return mock_map_memory_result;
    struct mock_mem *m = (struct mock_mem *)memory;
    *data = m->data + offset;
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_map_memory2(VkDevice device, const VkMemoryMapInfo *info, void **data)
{
    driver_map_memory2_calls++;
    if (mock_map_memory_result != VK_SUCCESS)
        return mock_map_memory_result;
    struct mock_mem *m = (struct mock_mem *)info->memory;
    *data = m->data + info->offset;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_unmap_memory(VkDevice device, VkDeviceMemory memory)
{
    driver_unmap_memory_calls++;
}

static VkResult VKAPI_CALL mock_unmap_memory2(VkDevice device, const VkMemoryUnmapInfo *info)
{
    driver_unmap_memory2_calls++;
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_allocate_command_buffers(VkDevice device, const VkCommandBufferAllocateInfo *info,
                                                         VkCommandBuffer *buffers)
{
    for (uint32_t i = 0; i < info->commandBufferCount; i++) {
        struct object *obj = &mock_cmd_pool_objs[mock_cmd_pool_next++ % 256];
        obj->dispatch = &device_table;
        buffers[i] = (VkCommandBuffer)obj;
    }
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_free_command_buffers(VkDevice device, VkCommandPool pool, uint32_t count,
                                                 const VkCommandBuffer *buffers)
{
    driver_free_cmd_calls++;
    driver_free_cmd_total += count;
}

static VkResult VKAPI_CALL mock_reset_command_buffer(VkCommandBuffer cmd, VkCommandBufferResetFlags flags)
{
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL mock_reset_command_pool(VkDevice device, VkCommandPool pool, VkCommandPoolResetFlags flags)
{
    driver_pool_reset_calls++;
    return VK_SUCCESS;
}

static void VKAPI_CALL mock_destroy_command_pool(VkDevice device, VkCommandPool pool,
                                                 const VkAllocationCallbacks *allocator)
{
    driver_pool_destroy_calls++;
}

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
    MOCK("vkGetPhysicalDeviceQueueFamilyProperties", mock_queue_family_properties);
    MOCK("vkGetPhysicalDeviceFormatProperties", mock_format_properties);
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
    MOCK("vkCreateComputePipelines", mock_create_compute_pipelines);
    MOCK("vkCmdBeginRendering", mock_begin_rendering);
    MOCK("vkCmdBeginRenderingKHR", mock_begin_rendering);
    MOCK("vkCmdSetColorBlendEquationEXT", mock_set_blend_equation);
    MOCK("vkCmdSetVertexInputEXT", mock_set_vertex_input);
    MOCK("vkBeginCommandBuffer", mock_begin_command_buffer);
    MOCK("vkCmdSetDepthTestEnable", mock_set_depth_test);
    MOCK("vkCmdSetDepthCompareOp", mock_set_depth_op);
    MOCK("vkCmdBindPipeline", mock_bind_pipeline);
    MOCK("vkDestroyPipeline", mock_destroy_pipeline);
    MOCK("vkCreatePipelineLayout", mock_create_pipeline_layout);
    MOCK("vkDestroyPipelineLayout", mock_destroy_pipeline_layout);
    MOCK("vkCreateRenderPass", mock_create_render_pass);
    MOCK("vkCreateRenderPass2", mock_create_render_pass2);
    MOCK("vkDestroyRenderPass", mock_destroy_render_pass);
    if (!strcmp(requested, "vkGetDeviceBufferMemoryRequirementsKHR"))
        return mock_maintenance4_enabled ? (PFN_vkVoidFunction)mock_buffer_requirements_khr : NULL;
    MOCK("vkNotARealCommandKHR", mock_begin_command_buffer);
    MOCK("vkCreateImage", mock_create_image);
    MOCK("vkDestroyImage", mock_destroy_image);
    MOCK("vkGetImageMemoryRequirements", mock_get_image_memory_requirements);
    MOCK("vkBindImageMemory", mock_bind_image_memory);
    MOCK("vkCreateImageView", mock_create_image_view);
    MOCK("vkDestroyImageView", mock_destroy_image_view);
    MOCK("vkCreateBufferView", mock_create_buffer_view);
    MOCK("vkDestroyBufferView", mock_destroy_buffer_view);
    MOCK("vkGetDeviceQueue", mock_get_device_queue);
    MOCK("vkGetDeviceQueue2", mock_get_device_queue2);
    MOCK("vkCreateCommandPool", mock_create_command_pool);
    MOCK("vkEndCommandBuffer", mock_end_command_buffer);
    MOCK("vkCmdPipelineBarrier", mock_cmd_pipeline_barrier);
    MOCK("vkCmdClearColorImage", mock_cmd_clear_color_image);
    MOCK("vkCreateFence", mock_create_fence);
    MOCK("vkWaitForFences", mock_wait_for_fences);
    MOCK("vkGetFenceStatus", mock_get_fence_status);
    MOCK("vkDestroyFence", mock_destroy_fence);
    MOCK("vkCreateSemaphore", mock_create_semaphore);
    MOCK("vkDestroySemaphore", mock_destroy_semaphore);
    MOCK("vkQueueSubmit", mock_queue_submit);
    MOCK("vkQueueWaitIdle", mock_queue_wait_idle);
    MOCK("vkDeviceWaitIdle", mock_device_wait_idle);
    MOCK("vkCreateDescriptorSetLayout", mock_create_descriptor_set_layout);
    MOCK("vkDestroyDescriptorSetLayout", mock_destroy_descriptor_set_layout);
    MOCK("vkAllocateDescriptorSets", mock_allocate_descriptor_sets);
    MOCK("vkFreeDescriptorSets", mock_free_descriptor_sets);
    MOCK("vkResetDescriptorPool", mock_reset_descriptor_pool);
    MOCK("vkDestroyDescriptorPool", mock_destroy_descriptor_pool);
    MOCK("vkUpdateDescriptorSets", mock_update_descriptor_sets);
    MOCK("vkCmdPushDescriptorSet", mock_cmd_push_descriptor_set);
    MOCK("vkCreateDescriptorUpdateTemplate", mock_create_descriptor_update_template);
    MOCK("vkDestroyDescriptorUpdateTemplate", mock_destroy_descriptor_update_template);
    MOCK("vkUpdateDescriptorSetWithTemplate", mock_update_descriptor_set_with_template);
    MOCK("vkCmdPushDescriptorSetWithTemplate", mock_cmd_push_descriptor_set_with_template);
    MOCK("vkCreateBuffer", mock_create_buffer);
    MOCK("vkDestroyBuffer", mock_destroy_buffer);
    MOCK("vkGetBufferMemoryRequirements", mock_get_buffer_memory_requirements);
    MOCK("vkAllocateMemory", mock_allocate_memory);
    MOCK("vkFreeMemory", mock_free_memory);
    MOCK("vkBindBufferMemory", mock_bind_buffer_memory);
    MOCK("vkBindBufferMemory2", mock_bind_buffer_memory2);
    MOCK("vkMapMemory", mock_map_memory);
    MOCK("vkMapMemory2", mock_map_memory2);
    MOCK("vkUnmapMemory", mock_unmap_memory);
    MOCK("vkUnmapMemory2", mock_unmap_memory2);
    MOCK("vkAllocateCommandBuffers", mock_allocate_command_buffers);
    MOCK("vkFreeCommandBuffers", mock_free_command_buffers);
    MOCK("vkResetCommandBuffer", mock_reset_command_buffer);
    MOCK("vkResetCommandPool", mock_reset_command_pool);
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
    assert(layer_gdpa(device, "vkCmdSetVertexInputEXT") == (PFN_vkVoidFunction)mock_set_vertex_input);
    destroy_device(device);
}

static bool has_ext_in_list(const VkExtensionProperties *exts, uint32_t count, const char *name)
{
    for (uint32_t i = 0; i < count; i++) {
        if (!strcmp(exts[i].extensionName, name))
            return true;
    }
    return false;
}

static const uint32_t vert_loc01_words[] = {
    SpvMagicNumber, 0x00010300, 0, 14, 0,
    (2u << 16) | SpvOpCapability, SpvCapabilityShader,
    (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
    (8u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7, 8,
    (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
    (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 1,
    (4u << 16) | SpvOpDecorate, 8, SpvDecorationLocation, 0,
    (2u << 16) | SpvOpTypeVoid, 2,
    (3u << 16) | SpvOpTypeFloat, 3, 32,
    (4u << 16) | SpvOpTypeVector, 4, 3, 4,
    (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
    (4u << 16) | SpvOpTypePointer, 9, SpvStorageClassOutput, 4,
    (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
    (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassInput,
    (4u << 16) | SpvOpVariable, 9, 8, SpvStorageClassOutput,
    (3u << 16) | SpvOpTypeFunction, 10, 2,
    (5u << 16) | SpvOpFunction, 2, 1, 0, 10,
    (2u << 16) | SpvOpLabel, 11,
    (4u << 16) | SpvOpLoad, 4, 12, 6,
    (4u << 16) | SpvOpLoad, 4, 13, 7,
    (3u << 16) | SpvOpStore, 8, 12,
    (1u << 16) | SpvOpReturn,
    (1u << 16) | SpvOpFunctionEnd,
};

static void create_vertex_pipeline(VkDevice device, const VkPipelineVertexInputStateCreateInfo *vi)
{
    VkShaderModuleCreateInfo module = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0,
                                       sizeof(vert_loc01_words), vert_loc01_words};
    VkPipelineShaderStageCreateInfo stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, &module, 0,
                                             VK_SHADER_STAGE_VERTEX_BIT, VK_NULL_HANDLE, "main", NULL};
    VkPipelineColorBlendStateCreateInfo blend = {VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, NULL, 0,
                                                 VK_FALSE, VK_LOGIC_OP_COPY, 1, &plain_attachment, {0}};
    VkGraphicsPipelineCreateInfo info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 1,
                                         .pStages = &stage, .pVertexInputState = vi, .pColorBlendState = &blend};
    VkPipeline pipeline;
    PFN_vkCreateGraphicsPipelines create =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    assert(create(device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline) == VK_SUCCESS);
    ((PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline"))(device, pipeline, NULL);
}

static void test_vertex_divisor_and_a2r_snorm(void)
{
    PFN_vkEnumerateDeviceExtensionProperties enum_exts = (PFN_vkEnumerateDeviceExtensionProperties)layer_gipa(
        (VkInstance)&mock_instance, "vkEnumerateDeviceExtensionProperties");
    PFN_vkGetPhysicalDeviceFeatures2 get_feats2 =
        (PFN_vkGetPhysicalDeviceFeatures2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceFeatures2");
    PFN_vkGetPhysicalDeviceProperties2 get_props2 =
        (PFN_vkGetPhysicalDeviceProperties2)layer_gipa((VkInstance)&mock_instance, "vkGetPhysicalDeviceProperties2");
    PFN_vkGetPhysicalDeviceFormatProperties get_fmt = (PFN_vkGetPhysicalDeviceFormatProperties)layer_gipa(
        (VkInstance)&mock_instance, "vkGetPhysicalDeviceFormatProperties");
    PFN_vkGetPhysicalDeviceFormatProperties2 get_fmt2 = (PFN_vkGetPhysicalDeviceFormatProperties2)layer_gipa(
        (VkInstance)&mock_instance, "vkGetPhysicalDeviceFormatProperties2");

    /* 1. Extension enumeration: injected on lacking, not duplicated on capable EXT or KHR. */
    VkExtensionProperties exts[8];
    uint32_t n = 8;
    assert(enum_exts((VkPhysicalDevice)&mock_lacking, NULL, &n, exts) == VK_SUCCESS);
    assert(has_ext_in_list(exts, n, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME));

    n = 8;
    assert(enum_exts((VkPhysicalDevice)&mock_capable, NULL, &n, exts) == VK_SUCCESS);
    uint32_t ext_hits = 0;
    for (uint32_t i = 0; i < n; i++)
        ext_hits += !strcmp(exts[i].extensionName, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME);
    assert(ext_hits == 1);

    n = 8;
    assert(enum_exts((VkPhysicalDevice)&mock_capable_khr, NULL, &n, exts) == VK_SUCCESS);
    assert(!has_ext_in_list(exts, n, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME));
    assert(has_ext_in_list(exts, n, VK_KHR_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME));

    /* 2. Features2 & Properties2: unlinked before driver and relinked on lacking; passed through on capable. */
    VkPhysicalDeviceVulkan11Features sentinel_tail = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
    VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT vdiv_feat = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT,
        .pNext = &sentinel_tail,
    };
    VkPhysicalDeviceVulkan12Features sentinel_head = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES,
        .pNext = &vdiv_feat,
    };
    VkPhysicalDeviceFeatures2 f2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &sentinel_head};
    get_feats2((VkPhysicalDevice)&mock_lacking, &f2);
    assert(!driver_saw_divisor_features);
    assert(f2.pNext == &sentinel_head && sentinel_head.pNext == &vdiv_feat && vdiv_feat.pNext == &sentinel_tail);
    assert(vdiv_feat.vertexAttributeInstanceRateDivisor == VK_TRUE);
    assert(vdiv_feat.vertexAttributeInstanceRateZeroDivisor == VK_FALSE);

    VkPhysicalDeviceVertexAttributeDivisorPropertiesKHR vdiv_khr = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_KHR,
    };
    VkPhysicalDeviceVulkan11Properties prop_sentinel = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_PROPERTIES,
        .pNext = &vdiv_khr,
    };
    VkPhysicalDeviceVertexAttributeDivisorPropertiesEXT vdiv_ext = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_EXT,
        .pNext = &prop_sentinel,
    };
    VkPhysicalDeviceProperties2 p2 = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &vdiv_ext};
    get_props2((VkPhysicalDevice)&mock_lacking, &p2);
    assert(!driver_saw_divisor_props_ext && !driver_saw_divisor_props_khr);
    assert(p2.pNext == &vdiv_ext && vdiv_ext.pNext == &prop_sentinel && prop_sentinel.pNext == &vdiv_khr);
    assert(vdiv_ext.maxVertexAttribDivisor == 1 && vdiv_khr.maxVertexAttribDivisor == 1 &&
           vdiv_khr.supportsNonZeroFirstInstance == VK_TRUE);

    /* Capable EXT & KHR pass through directly to driver without clobbering. */
    vdiv_ext.maxVertexAttribDivisor = 0;
    vdiv_khr.maxVertexAttribDivisor = 0;
    get_props2((VkPhysicalDevice)&mock_capable, &p2);
    assert(driver_saw_divisor_props_ext && vdiv_ext.maxVertexAttribDivisor == 256);
    vdiv_khr.maxVertexAttribDivisor = 0;
    get_props2((VkPhysicalDevice)&mock_capable_khr, &p2);
    assert(driver_saw_divisor_props_khr && vdiv_khr.maxVertexAttribDivisor == 256);

    /* 3. FormatProperties & FormatProperties2 (including VkFormatProperties3) for A2R10G10B10_SNORM. */
    VkFormatProperties fp = {0};
    get_fmt((VkPhysicalDevice)&mock_lacking, VK_FORMAT_A2R10G10B10_SNORM_PACK32, &fp);
    assert(fp.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT);
    VkFormatProperties3 fp3 = {.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3};
    VkFormatProperties2 fp2 = {.sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &fp3};
    get_fmt2((VkPhysicalDevice)&mock_lacking, VK_FORMAT_A2R10G10B10_SNORM_PACK32, &fp2);
    assert(fp2.formatProperties.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT);
    assert(fp3.bufferFeatures & VK_FORMAT_FEATURE_2_VERTEX_BUFFER_BIT);
    get_fmt((VkPhysicalDevice)&mock_lacking, VK_FORMAT_R8G8B8A8_UNORM, &fp);
    assert(fp.bufferFeatures == 0);
    /* When neither A2R nor A2B supports VERTEX_BUFFER_BIT, do not advertise it. */
    get_fmt((VkPhysicalDevice)&mock_capable_khr, VK_FORMAT_A2R10G10B10_SNORM_PACK32, &fp);
    assert((fp.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT) == 0);
    fp3.bufferFeatures = 0;
    get_fmt2((VkPhysicalDevice)&mock_capable_khr, VK_FORMAT_A2R10G10B10_SNORM_PACK32, &fp2);
    assert((fp2.formatProperties.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT) == 0);
    assert((fp3.bufferFeatures & VK_FORMAT_FEATURE_2_VERTEX_BUFFER_BIT) == 0);

    /* 4. CreateDevice with requested == 0 still activates CreateGraphicsPipelines for GAP_A2R10G10B10_SNORM. */
    VkDevice dev_fmt_only;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &dev_fmt_only) == VK_SUCCESS);
    assert(layer_gdpa(dev_fmt_only, "vkCreateGraphicsPipelines") != (PFN_vkVoidFunction)mock_create_graphics_pipelines);
    VkVertexInputAttributeDescription fmt_only_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
    VkPipelineVertexInputStateCreateInfo vi_fmt_only = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = &fmt_only_attr,
    };
    create_vertex_pipeline(dev_fmt_only, &vi_fmt_only);
    assert(driver_pipeline_attrib_count == 1 && driver_pipeline_attribs[0].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);
    assert(fmt_only_attr.format == VK_FORMAT_A2R10G10B10_SNORM_PACK32);
    destroy_device(dev_fmt_only);

    /* 5. CreateDevice with VK_EXT_vertex_attribute_divisor strips ext & feature struct and restores pNext. */
    const char *req_exts[] = {VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME, "VK_KHR_swapchain"};
    VkDevice device;
    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, &sentinel_head, NULL, req_exts, 2, &device) ==
           VK_SUCCESS);
    assert(!driver_saw_divisor_ext && !driver_saw_divisor_features && driver_enabled_ext_count == 1);
    assert(sentinel_head.pNext == &vdiv_feat && vdiv_feat.pNext == &sentinel_tail);
    PFN_vkCmdSetVertexInputEXT set_vi = (PFN_vkCmdSetVertexInputEXT)layer_gdpa(device, "vkCmdSetVertexInputEXT");
    assert((PFN_vkVoidFunction)set_vi != (PFN_vkVoidFunction)mock_set_vertex_input);

    /* 6. CreateGraphicsPipelines: divisor at head preserves tail_s; unknown struct before divisor fails without calling driver. */
    VkVertexInputBindingDivisorDescriptionEXT div_desc = {.binding = 0, .divisor = 4};
    VkBaseOutStructure tail_s = {.sType = VK_STRUCTURE_TYPE_MAX_ENUM};
    VkPipelineVertexInputDivisorStateCreateInfoEXT div_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT,
        .pNext = &tail_s,
        .vertexBindingDivisorCount = 1,
        .pVertexBindingDivisors = &div_desc,
    };
    VkVertexInputAttributeDescription attrs[2] = {
        {0, 0, VK_FORMAT_R32G32_SFLOAT, 0},
        {1, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 8},
    };
    VkPipelineVertexInputStateCreateInfo vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = attrs,
    };
    driver_create_graphics_pipelines_calls = 0;
    driver_pipeline_vi_pnext = NULL;
    create_vertex_pipeline(device, &vi);
    assert(driver_create_graphics_pipelines_calls == 1);
    assert(!driver_saw_pipeline_divisor && driver_pipeline_vi_pnext == &tail_s);
    assert(vi.pNext == &div_state && div_state.pNext == &tail_s);

    vi.vertexAttributeDescriptionCount = 2;
    driver_create_graphics_pipelines_calls = 0;
    driver_pipeline_vi_pnext = NULL;
    create_vertex_pipeline(device, &vi);
    assert(driver_create_graphics_pipelines_calls == 1);
    assert(!driver_saw_pipeline_divisor && driver_pipeline_vi_pnext == &tail_s);
    assert(vi.pNext == &div_state && div_state.pNext == &tail_s);
    assert(driver_pipeline_attrib_count == 2);
    assert(driver_pipeline_attribs[0].format == VK_FORMAT_R32G32_SFLOAT);
    assert(driver_pipeline_attribs[1].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);
    assert(attrs[1].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32);

    {
        PFN_vkCreateGraphicsPipelines create_gfx_bad =
            (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
        struct spirv bad_plain;
        fragment_shader(&bad_plain, 0x00010000, false);
        VkShaderModuleCreateInfo bad_mod = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0,
                                            bad_plain.n * sizeof(uint32_t), bad_plain.w};
        VkPipelineShaderStageCreateInfo bad_stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, &bad_mod, 0,
                                                     VK_SHADER_STAGE_FRAGMENT_BIT, VK_NULL_HANDLE, "main", NULL};
        VkPipelineColorBlendStateCreateInfo bad_blend = {VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, NULL,
                                                         0, VK_FALSE, VK_LOGIC_OP_COPY, 1, &plain_attachment, {0}};
        VkBaseOutStructure head_s = {.sType = VK_STRUCTURE_TYPE_MAX_ENUM, .pNext = (VkBaseOutStructure *)&div_state};
        vi.pNext = &head_s;
        VkGraphicsPipelineCreateInfo bad_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .stageCount = 1,
            .pStages = &bad_stage,
            .pVertexInputState = &vi,
            .pColorBlendState = &bad_blend,
        };
        VkPipeline bad_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_bad(device, VK_NULL_HANDLE, 1, &bad_info, NULL, &bad_pipe) == VK_ERROR_UNKNOWN);
        assert(driver_create_graphics_pipelines_calls == 0);
        assert(bad_pipe == VK_NULL_HANDLE);
        assert(vi.pNext == &head_s &&
               (const VkBaseInStructure *)head_s.pNext == (const VkBaseInStructure *)&div_state &&
               div_state.pNext == &tail_s);
    }

    {
        /* A2R10G10B10_SNORM remapping rewrites Vertex VkShaderModule with SpvOpVectorShuffle (2, 1, 0, 3). */
        static const uint32_t vert_rb_words[] = {
            SpvMagicNumber, 0x00010300, 0, 13, 0,
            (2u << 16) | SpvOpCapability, SpvCapabilityShader,
            (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
            (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
            (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
            (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
            (2u << 16) | SpvOpTypeVoid, 2,
            (3u << 16) | SpvOpTypeFloat, 3, 32,
            (4u << 16) | SpvOpTypeVector, 4, 3, 4,
            (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
            (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
            (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
            (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
            (3u << 16) | SpvOpTypeFunction, 9, 2,
            (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
            (2u << 16) | SpvOpLabel, 10,
            (4u << 16) | SpvOpLoad, 4, 11, 6,
            (3u << 16) | SpvOpStore, 7, 11,
            (1u << 16) | SpvOpReturn,
            (1u << 16) | SpvOpFunctionEnd,
        };
        PFN_vkCreateShaderModule create_sm = (PFN_vkCreateShaderModule)layer_gdpa(device, "vkCreateShaderModule");
        PFN_vkDestroyShaderModule destroy_sm = (PFN_vkDestroyShaderModule)layer_gdpa(device, "vkDestroyShaderModule");
        PFN_vkCreateGraphicsPipelines create_gfx_rb =
            (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
        PFN_vkDestroyPipeline destroy_pipe_rb = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

        driver_create_shader_module_calls = driver_destroy_shader_module_calls = 0;
        VkShaderModuleCreateInfo sm_ci = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = sizeof(vert_rb_words),
            .pCode = vert_rb_words,
        };
        VkShaderModule vert_mod = VK_NULL_HANDLE;
        assert(create_sm(device, &sm_ci, NULL, &vert_mod) == VK_SUCCESS);
        assert(driver_create_shader_module_calls == 1);

        VkVertexInputAttributeDescription rb_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
        VkPipelineVertexInputStateCreateInfo rb_vi = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
            .vertexAttributeDescriptionCount = 1,
            .pVertexAttributeDescriptions = &rb_attr,
        };
        VkPipelineShaderStageCreateInfo rb_stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_VERTEX_BIT,
            .module = vert_mod,
            .pName = "main",
        };
        VkGraphicsPipelineCreateInfo rb_gfx = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .stageCount = 1,
            .pStages = &rb_stage,
            .pVertexInputState = &rb_vi,
        };
        VkPipeline rb_pipe = VK_NULL_HANDLE;
        driver_pipeline_stage_module = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &rb_gfx, NULL, &rb_pipe) == VK_SUCCESS);
        assert(driver_create_shader_module_calls == 2 && driver_destroy_shader_module_calls == 1);
        assert(driver_pipeline_stage_module != VK_NULL_HANDLE && driver_pipeline_stage_module != vert_mod);

        bool saw_rb_shuffle = false;
        for (size_t i = 5; i < driver_code_count;) {
            uint32_t wc = driver_code[i] >> 16;
            uint32_t op = driver_code[i] & 0xffffu;
            assert(wc > 0 && i + wc <= driver_code_count);
            if (op == SpvOpVectorShuffle && wc == 9 &&
                driver_code[i + 5] == 2 && driver_code[i + 6] == 1 &&
                driver_code[i + 7] == 0 && driver_code[i + 8] == 3)
                saw_rb_shuffle = true;
            i += wc;
        }
        assert(saw_rb_shuffle);

        destroy_pipe_rb(device, rb_pipe, NULL);

        /* 6b. Negative A2R checks returning VK_ERROR_UNKNOWN without calling driver:
         *     no vertex stage, location >= 64, missing SPIR-V, and OpAccessChain vertex input. */
        struct spirv frag_plain;
        fragment_shader(&frag_plain, 0x00010000, false);
        VkShaderModuleCreateInfo frag_mod_ci = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0,
                                                frag_plain.n * sizeof(uint32_t), frag_plain.w};
        VkPipelineShaderStageCreateInfo frag_only_stage = {
            VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, &frag_mod_ci, 0,
            VK_SHADER_STAGE_FRAGMENT_BIT, VK_NULL_HANDLE, "main", NULL,
        };
        VkGraphicsPipelineCreateInfo neg_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .stageCount = 1,
            .pStages = &frag_only_stage,
            .pVertexInputState = &rb_vi,
        };
        VkPipeline neg_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &neg_info, NULL, &neg_pipe) == VK_ERROR_UNKNOWN);
        assert(driver_create_graphics_pipelines_calls == 0 && neg_pipe == VK_NULL_HANDLE);

        VkVertexInputAttributeDescription loc64_attr = {64, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
        VkPipelineVertexInputStateCreateInfo loc64_vi = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
            .vertexAttributeDescriptionCount = 1,
            .pVertexAttributeDescriptions = &loc64_attr,
        };
        neg_info.pStages = &rb_stage;
        neg_info.pVertexInputState = &loc64_vi;
        neg_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &neg_info, NULL, &neg_pipe) == VK_ERROR_UNKNOWN);
        assert(driver_create_graphics_pipelines_calls == 0 && neg_pipe == VK_NULL_HANDLE);

        VkPipelineShaderStageCreateInfo missing_spv_stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_VERTEX_BIT,
            .module = VK_NULL_HANDLE,
            .pName = "main",
        };
        neg_info.pStages = &missing_spv_stage;
        neg_info.pVertexInputState = &rb_vi;
        neg_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &neg_info, NULL, &neg_pipe) == VK_ERROR_UNKNOWN);
        assert(driver_create_graphics_pipelines_calls == 0 && neg_pipe == VK_NULL_HANDLE);

        static const uint32_t vert_ac_words[] = {
            SpvMagicNumber, 0x00010300, 0, 17, 0,
            (2u << 16) | SpvOpCapability, SpvCapabilityShader,
            (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
            (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
            (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
            (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
            (2u << 16) | SpvOpTypeVoid, 2,
            (3u << 16) | SpvOpTypeFloat, 3, 32,
            (4u << 16) | SpvOpTypeVector, 4, 3, 4,
            (4u << 16) | SpvOpTypeInt, 12, 32, 0,
            (4u << 16) | SpvOpConstant, 12, 13, 0,
            (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
            (4u << 16) | SpvOpTypePointer, 14, SpvStorageClassInput, 3,
            (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 3,
            (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
            (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
            (3u << 16) | SpvOpTypeFunction, 9, 2,
            (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
            (2u << 16) | SpvOpLabel, 10,
            (5u << 16) | SpvOpAccessChain, 14, 15, 6, 13,
            (4u << 16) | SpvOpLoad, 3, 16, 15,
            (3u << 16) | SpvOpStore, 7, 16,
            (1u << 16) | SpvOpReturn,
            (1u << 16) | SpvOpFunctionEnd,
        };
        VkShaderModuleCreateInfo ac_mod_ci = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = sizeof(vert_ac_words),
            .pCode = vert_ac_words,
        };
        VkPipelineShaderStageCreateInfo ac_stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .pNext = &ac_mod_ci,
            .stage = VK_SHADER_STAGE_VERTEX_BIT,
            .pName = "main",
        };
        neg_info.pStages = &ac_stage;
        neg_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &neg_info, NULL, &neg_pipe) == VK_ERROR_UNKNOWN);
        assert(driver_create_graphics_pipelines_calls == 0 && neg_pipe == VK_NULL_HANDLE);

        /* 6c. GPL VERTEX_INPUT_INTERFACE library records a2r_mask and rewrites linked executable vertex shader. */
        VkGraphicsPipelineLibraryCreateInfoEXT vi_a2r_gpl = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
            .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
        };
        VkGraphicsPipelineCreateInfo vi_a2r_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &vi_a2r_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .pVertexInputState = &rb_vi,
        };
        VkPipeline vi_a2r_lib = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &vi_a2r_info, NULL, &vi_a2r_lib) == VK_SUCCESS);
        assert(driver_pipeline_attrib_count == 1 &&
               driver_pipeline_attribs[0].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);

        VkPipelineLibraryCreateInfoKHR link_a2r = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 1,
            .pLibraries = &vi_a2r_lib,
        };
        VkGraphicsPipelineCreateInfo linked_a2r_exec = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &link_a2r,
            .stageCount = 1,
            .pStages = &rb_stage,
        };
        VkPipeline linked_a2r_pipe = VK_NULL_HANDLE;
        driver_create_shader_module_calls = driver_destroy_shader_module_calls = 0;
        driver_pipeline_stage_module = VK_NULL_HANDLE;
        free(driver_code);
        driver_code = NULL;
        driver_code_count = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &linked_a2r_exec, NULL, &linked_a2r_pipe) == VK_SUCCESS);
        assert(driver_create_shader_module_calls == 1 && driver_destroy_shader_module_calls == 1);
        assert(driver_pipeline_stage_module != VK_NULL_HANDLE && driver_pipeline_stage_module != vert_mod);
        bool saw_linked_shuffle = false;
        for (size_t i = 5; i < driver_code_count;) {
            uint32_t wc = driver_code[i] >> 16;
            uint32_t op = driver_code[i] & 0xffffu;
            assert(wc > 0 && i + wc <= driver_code_count);
            if (op == SpvOpVectorShuffle && wc == 9 &&
                driver_code[i + 5] == 2 && driver_code[i + 6] == 1 &&
                driver_code[i + 7] == 0 && driver_code[i + 8] == 3)
                saw_linked_shuffle = true;
            i += wc;
        }
        assert(saw_linked_shuffle);

        destroy_pipe_rb(device, linked_a2r_pipe, NULL);

        /* 6d. Combined VERTEX_INPUT_INTERFACE | PRE_RASTERIZATION_SHADERS library swaps vertex shader
         *     and clears pending a2r_mask so a stage-less executable pipeline succeeds. */
        VkGraphicsPipelineLibraryCreateInfoEXT comb_gpl = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
            .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT |
                     VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
        };
        VkGraphicsPipelineCreateInfo comb_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &comb_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 1,
            .pStages = &rb_stage,
            .pVertexInputState = &rb_vi,
        };
        VkPipeline comb_lib = VK_NULL_HANDLE;
        driver_create_shader_module_calls = driver_destroy_shader_module_calls = 0;
        driver_pipeline_stage_module = VK_NULL_HANDLE;
        free(driver_code);
        driver_code = NULL;
        driver_code_count = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &comb_info, NULL, &comb_lib) == VK_SUCCESS);
        assert(driver_create_shader_module_calls == 1 && driver_destroy_shader_module_calls == 1);
        assert(driver_pipeline_stage_module != VK_NULL_HANDLE && driver_pipeline_stage_module != vert_mod);
        assert(driver_pipeline_attrib_count == 1 &&
               driver_pipeline_attribs[0].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);
        bool saw_comb_shuffle = false;
        for (size_t i = 5; i < driver_code_count;) {
            uint32_t wc = driver_code[i] >> 16;
            uint32_t op = driver_code[i] & 0xffffu;
            assert(wc > 0 && i + wc <= driver_code_count);
            if (op == SpvOpVectorShuffle && wc == 9 &&
                driver_code[i + 5] == 2 && driver_code[i + 6] == 1 &&
                driver_code[i + 7] == 0 && driver_code[i + 8] == 3)
                saw_comb_shuffle = true;
            i += wc;
        }
        assert(saw_comb_shuffle);

        VkPipelineLibraryCreateInfoKHR link_comb = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 1,
            .pLibraries = &comb_lib,
        };
        VkGraphicsPipelineCreateInfo comb_exec_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &link_comb,
        };
        VkPipeline comb_exec = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &comb_exec_info, NULL, &comb_exec) == VK_SUCCESS);
        destroy_pipe_rb(device, comb_exec, NULL);
        destroy_pipe_rb(device, comb_lib, NULL);

        /* 6e. VI-only library linked into PRE_RASTERIZATION_SHADERS library swaps vertex shader and clears
         *     pending a2r_mask so linking into a stage-less executable pipeline succeeds. */
        VkGraphicsPipelineLibraryCreateInfoEXT prerast_a2r_gpl = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
            .pNext = &link_a2r,
            .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
        };
        VkGraphicsPipelineCreateInfo prerast_a2r_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &prerast_a2r_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 1,
            .pStages = &rb_stage,
        };
        VkPipeline prerast_a2r_lib = VK_NULL_HANDLE;
        driver_create_shader_module_calls = driver_destroy_shader_module_calls = 0;
        driver_pipeline_stage_module = VK_NULL_HANDLE;
        free(driver_code);
        driver_code = NULL;
        driver_code_count = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &prerast_a2r_info, NULL, &prerast_a2r_lib) == VK_SUCCESS);
        assert(driver_create_shader_module_calls == 1 && driver_destroy_shader_module_calls == 1);
        assert(driver_pipeline_stage_module != VK_NULL_HANDLE && driver_pipeline_stage_module != vert_mod);
        bool saw_prerast_shuffle = false;
        for (size_t i = 5; i < driver_code_count;) {
            uint32_t wc = driver_code[i] >> 16;
            uint32_t op = driver_code[i] & 0xffffu;
            assert(wc > 0 && i + wc <= driver_code_count);
            if (op == SpvOpVectorShuffle && wc == 9 &&
                driver_code[i + 5] == 2 && driver_code[i + 6] == 1 &&
                driver_code[i + 7] == 0 && driver_code[i + 8] == 3)
                saw_prerast_shuffle = true;
            i += wc;
        }
        assert(saw_prerast_shuffle);

        VkPipelineLibraryCreateInfoKHR link_prerast_a2r = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 1,
            .pLibraries = &prerast_a2r_lib,
        };
        VkGraphicsPipelineCreateInfo prerast_exec_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &link_prerast_a2r,
        };
        VkPipeline prerast_exec = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &prerast_exec_info, NULL, &prerast_exec) == VK_SUCCESS);
        destroy_pipe_rb(device, prerast_exec, NULL);
        destroy_pipe_rb(device, prerast_a2r_lib, NULL);

        /* 6f. Independently compiled GPL VI + PRE_RASTERIZATION_SHADERS libraries:
         *     - hold layout/renderPass alive after caller DestroyPipelineLayout/DestroyRenderPass;
         *     - retain swapped temp library across executable and dependent-library lifetimes and destroy
         *       outer pipeline first, temp library second;
         *     - forward FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT and VkPipelineCache to variant creation;
         *     - release held layout/renderPass when the PRE_RAST library is destroyed;
         *     - handle CreatePipelineLayout/CreateRenderPass OOM before calling driver. */
        PFN_vkCreatePipelineLayout create_pl =
            (PFN_vkCreatePipelineLayout)layer_gdpa(device, "vkCreatePipelineLayout");
        PFN_vkDestroyPipelineLayout destroy_pl =
            (PFN_vkDestroyPipelineLayout)layer_gdpa(device, "vkDestroyPipelineLayout");
        PFN_vkCreateRenderPass create_rp = (PFN_vkCreateRenderPass)layer_gdpa(device, "vkCreateRenderPass");
        PFN_vkCreateRenderPass2 create_rp2 = (PFN_vkCreateRenderPass2)layer_gdpa(device, "vkCreateRenderPass2");
        PFN_vkDestroyRenderPass destroy_rp = (PFN_vkDestroyRenderPass)layer_gdpa(device, "vkDestroyRenderPass");

        struct device *rb_dev = device_from_handle(device);
        VkPipelineLayoutCreateInfo pl_ci = {.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        VkRenderPassCreateInfo rp_ci = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
        VkRenderPassCreateInfo2 rp2_ci = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO_2};
        driver_create_pipeline_layout_calls = driver_create_render_pass_calls = 0;
        VkPipelineLayout oom_pl = (VkPipelineLayout)(uintptr_t)0xdead;
        fail_allocations = true;
        assert(create_pl(device, &pl_ci, NULL, &oom_pl) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_allocations = false;
        assert(oom_pl == VK_NULL_HANDLE && driver_create_pipeline_layout_calls == 0);

        oom_pl = (VkPipelineLayout)(uintptr_t)0xdead;
        fail_after_allocations = 1; /* 0: dep, 1: map_reserve(&dev->pipeline_layouts) */
        assert(create_pl(device, &pl_ci, NULL, &oom_pl) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_after_allocations = -1;
        assert(oom_pl == VK_NULL_HANDLE && driver_create_pipeline_layout_calls == 0 &&
               rb_dev->pipeline_layouts.reserved == 0);

        VkRenderPass oom_rp = (VkRenderPass)(uintptr_t)0xdead;
        fail_allocations = true;
        assert(create_rp(device, &rp_ci, NULL, &oom_rp) == VK_ERROR_OUT_OF_HOST_MEMORY);
        assert(oom_rp == VK_NULL_HANDLE);
        oom_rp = (VkRenderPass)(uintptr_t)0xdead;
        assert(create_rp2(device, &rp2_ci, NULL, &oom_rp) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_allocations = false;
        assert(oom_rp == VK_NULL_HANDLE && driver_create_render_pass_calls == 0);

        oom_rp = (VkRenderPass)(uintptr_t)0xdead;
        fail_after_allocations = 1; /* 0: dep, 1: map_reserve(&dev->render_passes) */
        assert(create_rp(device, &rp_ci, NULL, &oom_rp) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_after_allocations = -1;
        assert(oom_rp == VK_NULL_HANDLE && driver_create_render_pass_calls == 0 &&
               rb_dev->render_passes.reserved == 0);

        oom_rp = (VkRenderPass)(uintptr_t)0xdead;
        fail_after_allocations = 1; /* 0: dep, 1: map_reserve(&dev->render_passes) */
        assert(create_rp2(device, &rp2_ci, NULL, &oom_rp) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_after_allocations = -1;
        assert(oom_rp == VK_NULL_HANDLE && driver_create_render_pass_calls == 0 &&
               rb_dev->render_passes.reserved == 0);

        VkSubpassDescription subpass_desc = {.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS};
        VkSubpassDescription2 subpass2_desc = {
            .sType = VK_STRUCTURE_TYPE_SUBPASS_DESCRIPTION_2,
            .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
        };
        rp_ci.subpassCount = 1;
        rp_ci.pSubpasses = &subpass_desc;
        rp2_ci.subpassCount = 1;
        rp2_ci.pSubpasses = &subpass2_desc;

        oom_rp = (VkRenderPass)(uintptr_t)0xdead;
        fail_after_allocations = 1; /* 0: dep, 1: subpass_flags */
        assert(create_rp(device, &rp_ci, NULL, &oom_rp) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_after_allocations = -1;
        assert(oom_rp == VK_NULL_HANDLE && driver_create_render_pass_calls == 0);

        oom_rp = (VkRenderPass)(uintptr_t)0xdead;
        fail_after_allocations = 1; /* 0: dep, 1: subpass_flags */
        assert(create_rp2(device, &rp2_ci, NULL, &oom_rp) == VK_ERROR_OUT_OF_HOST_MEMORY);
        fail_after_allocations = -1;
        assert(oom_rp == VK_NULL_HANDLE && driver_create_render_pass_calls == 0);

        VkPipelineLayout indep_layout = VK_NULL_HANDLE;
        VkRenderPass indep_rp = VK_NULL_HANDLE;
        VkRenderPass rp2 = VK_NULL_HANDLE;
        assert(create_pl(device, &pl_ci, NULL, &indep_layout) == VK_SUCCESS);
        assert(create_rp(device, &rp_ci, NULL, &indep_rp) == VK_SUCCESS);
        assert(create_rp2(device, &rp2_ci, NULL, &rp2) == VK_SUCCESS);
        driver_destroy_render_pass_calls = 0;
        destroy_rp(device, rp2, NULL);
        assert(driver_destroy_render_pass_calls == 1 && driver_last_destroyed_render_pass == rp2);

        VkShaderModule vert_snap_mod = VK_NULL_HANDLE;
        assert(create_sm(device, &sm_ci, NULL, &vert_snap_mod) == VK_SUCCESS);
        VkPipelineShaderStageCreateInfo indep_stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_VERTEX_BIT,
            .module = vert_snap_mod,
            .pName = "main",
        };
        VkGraphicsPipelineLibraryCreateInfoEXT indep_prerast_gpl = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
            .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
        };
        VkGraphicsPipelineCreateInfo indep_prerast_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &indep_prerast_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 1,
            .pStages = &indep_stage,
            .layout = indep_layout,
            .renderPass = indep_rp,
        };
        VkPipeline indep_prerast_lib = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &indep_prerast_info, NULL, &indep_prerast_lib) == VK_SUCCESS);
        driver_destroy_pipeline_layout_calls = driver_destroy_render_pass_calls = 0;
        destroy_sm(device, vert_snap_mod, NULL);
        destroy_pl(device, indep_layout, NULL);
        destroy_rp(device, indep_rp, NULL);
        assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);

        VkPipeline two_libs[2] = {vi_a2r_lib, indep_prerast_lib};
        VkPipelineLibraryCreateInfoKHR link_two = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 2,
            .pLibraries = two_libs,
        };
        VkGraphicsPipelineCreateInfo indep_exec_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &link_two,
        };
        VkPipeline indep_pipe = VK_NULL_HANDLE;
        driver_create_shader_module_calls = driver_destroy_shader_module_calls = 0;
        driver_create_graphics_pipelines_calls = driver_destroyed_pipeline_count = 0;
        free(driver_code);
        driver_code = NULL;
        driver_code_count = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &indep_exec_info, NULL, &indep_pipe) == VK_SUCCESS);
        assert(driver_create_graphics_pipelines_calls == 2);
        assert(driver_pipeline_layouts[0] == indep_layout && driver_pipeline_render_passes[0] == indep_rp);
        assert(driver_create_shader_module_calls == 1 && driver_destroy_shader_module_calls == 1);
        assert(driver_linked_library_count == 2 && driver_linked_libraries_ptr != two_libs);
        assert(driver_linked_libraries[0] == vi_a2r_lib);
        assert(driver_linked_libraries[1] != indep_prerast_lib && driver_linked_libraries[1] != VK_NULL_HANDLE);
        assert(two_libs[0] == vi_a2r_lib && two_libs[1] == indep_prerast_lib);
        assert(driver_destroyed_pipeline_count == 0);
        bool saw_indep_shuffle = false;
        for (size_t i = 5; i < driver_code_count;) {
            uint32_t wc = driver_code[i] >> 16;
            uint32_t op = driver_code[i] & 0xffffu;
            assert(wc > 0 && i + wc <= driver_code_count);
            if (op == SpvOpVectorShuffle && wc == 9 &&
                driver_code[i + 5] == 2 && driver_code[i + 6] == 1 &&
                driver_code[i + 7] == 0 && driver_code[i + 8] == 3)
                saw_indep_shuffle = true;
            i += wc;
        }
        assert(saw_indep_shuffle);
        VkPipeline exec_temp = driver_linked_libraries[1];
        destroy_pipe_rb(device, indep_pipe, NULL);
        assert(driver_destroyed_pipeline_count == 2 &&
               driver_destroyed_pipelines[0] == indep_pipe &&
               driver_destroyed_pipelines[1] == exec_temp);

        VkGraphicsPipelineCreateInfo dep_exec_info = indep_exec_info;
        dep_exec_info.flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR;
        VkPipeline dep_lib = VK_NULL_HANDLE;
        driver_create_graphics_pipelines_calls = driver_destroyed_pipeline_count = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &dep_exec_info, NULL, &dep_lib) == VK_SUCCESS);
        assert(driver_create_graphics_pipelines_calls == 2 && driver_destroyed_pipeline_count == 0);
        VkPipeline dep_temp = driver_linked_libraries[1];
        assert(dep_temp != indep_prerast_lib && dep_temp != VK_NULL_HANDLE);
        destroy_pipe_rb(device, dep_lib, NULL);
        assert(driver_destroyed_pipeline_count == 2 &&
               driver_destroyed_pipelines[0] == dep_lib &&
               driver_destroyed_pipelines[1] == dep_temp);

        VkPipelineCache sentinel_cache = (VkPipelineCache)(uintptr_t)0xCA01;
        VkGraphicsPipelineCreateInfo fail_compile_info = indep_exec_info;
        fail_compile_info.flags = VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT;
        VkPipeline fail_compile_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        driver_last_pipeline_cache = VK_NULL_HANDLE;
        mock_fail_on_compile_returns_required = true;
        assert(create_gfx_rb(device, sentinel_cache, 1, &fail_compile_info, NULL, &fail_compile_pipe) ==
               VK_PIPELINE_COMPILE_REQUIRED);
        mock_fail_on_compile_returns_required = false;
        assert(fail_compile_pipe == VK_NULL_HANDLE);
        assert(driver_create_graphics_pipelines_calls == 1 && driver_last_pipeline_cache == sentinel_cache);
        assert((driver_pipeline_create_flags[0] & VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT) != 0);

        assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);
        destroy_pipe_rb(device, indep_prerast_lib, NULL);
        assert(driver_destroy_pipeline_layout_calls == 1 &&
               driver_last_destroyed_pipeline_layout == indep_layout);
        assert(driver_destroy_render_pass_calls == 1 &&
               driver_last_destroyed_render_pass == indep_rp);

        /* CreateRenderPass2 held alive across app DestroyRenderPass by PRE_RAST snapshot. */
        VkPipelineLayout pl_rp2 = VK_NULL_HANDLE;
        VkRenderPass held_rp2 = VK_NULL_HANDLE;
        VkShaderModule mod_rp2 = VK_NULL_HANDLE;
        assert(create_pl(device, &pl_ci, NULL, &pl_rp2) == VK_SUCCESS);
        assert(create_rp2(device, &rp2_ci, NULL, &held_rp2) == VK_SUCCESS);
        assert(create_sm(device, &sm_ci, NULL, &mod_rp2) == VK_SUCCESS);
        VkPipelineShaderStageCreateInfo stage_rp2 = indep_stage;
        stage_rp2.module = mod_rp2;
        VkGraphicsPipelineCreateInfo prerast_rp2_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &indep_prerast_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 1,
            .pStages = &stage_rp2,
            .layout = pl_rp2,
            .renderPass = held_rp2,
        };
        VkPipeline prerast_rp2_lib = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &prerast_rp2_info, NULL, &prerast_rp2_lib) == VK_SUCCESS);
        driver_destroy_pipeline_layout_calls = driver_destroy_render_pass_calls = 0;
        destroy_sm(device, mod_rp2, NULL);
        destroy_pl(device, pl_rp2, NULL);
        destroy_rp(device, held_rp2, NULL);
        assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);
        VkPipeline libs_rp2[2] = {vi_a2r_lib, prerast_rp2_lib};
        VkPipelineLibraryCreateInfoKHR link_rp2 = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 2,
            .pLibraries = libs_rp2,
        };
        VkGraphicsPipelineCreateInfo exec_rp2_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &link_rp2,
        };
        VkPipeline exec_rp2 = VK_NULL_HANDLE;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &exec_rp2_info, NULL, &exec_rp2) == VK_SUCCESS);
        assert(driver_pipeline_layouts[0] == pl_rp2 && driver_pipeline_render_passes[0] == held_rp2);
        destroy_pipe_rb(device, exec_rp2, NULL);
        assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);
        destroy_pipe_rb(device, prerast_rp2_lib, NULL);
        assert(driver_destroy_pipeline_layout_calls == 1 &&
               driver_last_destroyed_pipeline_layout == pl_rp2);
        assert(driver_destroy_render_pass_calls == 1 &&
               driver_last_destroyed_render_pass == held_rp2);

        /* Re-create live indep_prerast_lib for mixed batch & owned_temp_libs tests. */
        assert(create_pl(device, &pl_ci, NULL, &indep_layout) == VK_SUCCESS);
        assert(create_rp(device, &rp_ci, NULL, &indep_rp) == VK_SUCCESS);
        assert(create_sm(device, &sm_ci, NULL, &vert_snap_mod) == VK_SUCCESS);
        indep_stage.module = vert_snap_mod;
        indep_prerast_info.layout = indep_layout;
        indep_prerast_info.renderPass = indep_rp;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &indep_prerast_info, NULL, &indep_prerast_lib) == VK_SUCCESS);
        two_libs[1] = indep_prerast_lib;
        destroy_sm(device, vert_snap_mod, NULL);
        destroy_pl(device, indep_layout, NULL);
        destroy_rp(device, indep_rp, NULL);

        /* Mixed count == 2 batches with VK_PIPELINE_COMPILE_REQUIRED and EARLY_RETURN_ON_FAILURE_BIT. */
        struct spirv frag_spv_batch;
        fragment_shader(&frag_spv_batch, 0x00010000, false);
        VkShaderModuleCreateInfo frag_batch_mod = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = frag_spv_batch.n * sizeof(uint32_t),
            .pCode = frag_spv_batch.w,
        };
        VkPipelineShaderStageCreateInfo normal_batch_stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .pNext = &frag_batch_mod,
            .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
            .pName = "main",
        };
        VkGraphicsPipelineCreateInfo normal_batch_exec = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .stageCount = 1,
            .pStages = &normal_batch_stage,
        };
        VkGraphicsPipelineCreateInfo a2r_fail_link = indep_exec_info;
        a2r_fail_link.flags = VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT;

        /* 1) [normal_exec, a2r_link_with_fail_on_compile] */
        VkGraphicsPipelineCreateInfo mix1[2] = {normal_batch_exec, a2r_fail_link};
        VkPipeline mix1_pipes[2] = {(VkPipeline)(uintptr_t)0xdead, (VkPipeline)(uintptr_t)0xdead};
        driver_create_graphics_pipelines_calls = 0;
        mock_fail_on_compile_returns_required = true;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 2, mix1, NULL, mix1_pipes) == VK_PIPELINE_COMPILE_REQUIRED);
        mock_fail_on_compile_returns_required = false;
        assert(mix1_pipes[0] != VK_NULL_HANDLE && mix1_pipes[1] == VK_NULL_HANDLE);
        assert(driver_create_graphics_pipelines_calls == 2);
        destroy_pipe_rb(device, mix1_pipes[0], NULL);

        /* 2) [a2r_link_with_fail_on_compile (no EARLY_RETURN), normal_exec] */
        VkGraphicsPipelineCreateInfo mix2[2] = {a2r_fail_link, normal_batch_exec};
        VkPipeline mix2_pipes[2] = {(VkPipeline)(uintptr_t)0xdead, (VkPipeline)(uintptr_t)0xdead};
        driver_create_graphics_pipelines_calls = 0;
        mock_fail_on_compile_returns_required = true;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 2, mix2, NULL, mix2_pipes) == VK_PIPELINE_COMPILE_REQUIRED);
        mock_fail_on_compile_returns_required = false;
        assert(mix2_pipes[0] == VK_NULL_HANDLE && mix2_pipes[1] != VK_NULL_HANDLE);
        assert(driver_create_graphics_pipelines_calls == 2);
        destroy_pipe_rb(device, mix2_pipes[1], NULL);

        /* 3) [a2r_link_with_fail_on_compile | EARLY_RETURN_ON_FAILURE_BIT, normal_exec] */
        VkGraphicsPipelineCreateInfo a2r_early_fail = a2r_fail_link;
        a2r_early_fail.flags |= VK_PIPELINE_CREATE_EARLY_RETURN_ON_FAILURE_BIT;
        VkGraphicsPipelineCreateInfo mix3[2] = {a2r_early_fail, normal_batch_exec};
        VkPipeline mix3_pipes[2] = {(VkPipeline)(uintptr_t)0xdead, (VkPipeline)(uintptr_t)0xdead};
        driver_create_graphics_pipelines_calls = 0;
        mock_fail_on_compile_returns_required = true;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 2, mix3, NULL, mix3_pipes) == VK_PIPELINE_COMPILE_REQUIRED);
        mock_fail_on_compile_returns_required = false;
        assert(mix3_pipes[0] == VK_NULL_HANDLE && mix3_pipes[1] == VK_NULL_HANDLE);
        assert(driver_create_graphics_pipelines_calls == 1);

        /* 4) VkPipelineCreateFlags2CreateInfo with legacy flags = 0 forwarded to variant */
        VkPipelineCreateFlags2CreateInfo link_flags2 = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
            .pNext = &link_two,
            .flags = VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT,
        };
        VkGraphicsPipelineCreateInfo flags2_fail_link = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &link_flags2,
            .flags = 0,
        };
        VkPipeline flags2_fail_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        mock_fail_on_compile_returns_required = true;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &flags2_fail_link, NULL, &flags2_fail_pipe) ==
               VK_PIPELINE_COMPILE_REQUIRED);
        mock_fail_on_compile_returns_required = false;
        assert(flags2_fail_pipe == VK_NULL_HANDLE && driver_create_graphics_pipelines_calls == 1);
        assert((driver_pipeline_create_flags[0] & VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT) != 0);

        /* Partial batch: outer link fails element 1 via mock_fail_on_compile_returns_required */
        VkGraphicsPipelineCreateInfo partial_batch[2] = {indep_exec_info, a2r_fail_link};
        VkPipeline partial_pipes[2] = {(VkPipeline)(uintptr_t)0xdead, (VkPipeline)(uintptr_t)0xdead};
        driver_create_graphics_pipelines_calls = driver_destroyed_pipeline_count = 0;
        mock_fail_on_compile_returns_required = true;
        mock_fail_on_compile_skip_calls = 2; /* skip both variant calls; fail element 1 on outer batch */
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 2, partial_batch, NULL, partial_pipes) ==
               VK_PIPELINE_COMPILE_REQUIRED);
        mock_fail_on_compile_returns_required = false;
        mock_fail_on_compile_skip_calls = 0;
        assert(driver_create_graphics_pipelines_calls == 3);
        assert(partial_pipes[0] != VK_NULL_HANDLE && partial_pipes[1] == VK_NULL_HANDLE);
        assert(driver_destroyed_pipeline_count == 1);
        assert(rb_dev->owned_temp_libs.reserved == 0 && rb_dev->owned_temp_libs.count == 1);
        VkPipeline partial_temp0 = driver_destroyed_pipelines[0];
        assert(partial_temp0 != VK_NULL_HANDLE);
        destroy_pipe_rb(device, partial_pipes[0], NULL);
        assert(driver_destroyed_pipeline_count == 3 &&
               driver_destroyed_pipelines[1] == partial_pipes[0] &&
               driver_destroyed_pipelines[2] != partial_pipes[0]);
        assert(rb_dev->owned_temp_libs.count == 0);

        /* Mid-batch record_failed unwind: [0]=owns temp lib, [1]=library record OOM, [2]=owns temp lib */
        VkGraphicsPipelineCreateInfo vi_lib_ci = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &vi_a2r_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        };
        VkGraphicsPipelineCreateInfo mid_oom_batch[3] = {indep_exec_info, vi_lib_ci, indep_exec_info};
        VkPipeline mid_oom_pipes[3] = {
            (VkPipeline)(uintptr_t)0xdead,
            (VkPipeline)(uintptr_t)0xdead,
            (VkPipeline)(uintptr_t)0xdead,
        };
        driver_create_graphics_pipelines_calls = driver_destroyed_pipeline_count = 0;
        mock_arm_oom_on_call = 2; /* arm OOM right as outer batch returns */
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 3, mid_oom_batch, NULL, mid_oom_pipes) ==
               VK_ERROR_OUT_OF_HOST_MEMORY);
        mock_arm_oom_on_call = -1;
        fail_after_allocations = -1;
        assert(driver_create_graphics_pipelines_calls == 3);
        assert(mid_oom_pipes[0] == VK_NULL_HANDLE && mid_oom_pipes[1] == VK_NULL_HANDLE &&
               mid_oom_pipes[2] == VK_NULL_HANDLE);
        assert(driver_destroyed_pipeline_count == 5);
        assert((uintptr_t)driver_destroyed_pipelines[0] > (uintptr_t)driver_destroyed_pipelines[1]);
        assert((uintptr_t)driver_destroyed_pipelines[3] > (uintptr_t)driver_destroyed_pipelines[4]);
        assert(rb_dev->owned_temp_libs.reserved == 0 && rb_dev->owned_temp_libs.count == 0);

        destroy_pipe_rb(device, indep_prerast_lib, NULL);

        /* pipeline_destroy_device teardown ordering on separate temporary device */
        VkDevice temp_dev = VK_NULL_HANDLE;
        assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, &sentinel_head, NULL, req_exts, 2,
                                             &temp_dev) == VK_SUCCESS);
        PFN_vkCreatePipelineLayout td_create_pl =
            (PFN_vkCreatePipelineLayout)layer_gdpa(temp_dev, "vkCreatePipelineLayout");
        PFN_vkDestroyPipelineLayout td_destroy_pl =
            (PFN_vkDestroyPipelineLayout)layer_gdpa(temp_dev, "vkDestroyPipelineLayout");
        PFN_vkCreateRenderPass2 td_create_rp2 =
            (PFN_vkCreateRenderPass2)layer_gdpa(temp_dev, "vkCreateRenderPass2");
        PFN_vkDestroyRenderPass td_destroy_rp =
            (PFN_vkDestroyRenderPass)layer_gdpa(temp_dev, "vkDestroyRenderPass");
        PFN_vkCreateShaderModule td_create_sm =
            (PFN_vkCreateShaderModule)layer_gdpa(temp_dev, "vkCreateShaderModule");
        PFN_vkDestroyShaderModule td_destroy_sm =
            (PFN_vkDestroyShaderModule)layer_gdpa(temp_dev, "vkDestroyShaderModule");
        PFN_vkCreateGraphicsPipelines td_create_gfx =
            (PFN_vkCreateGraphicsPipelines)layer_gdpa(temp_dev, "vkCreateGraphicsPipelines");

        VkPipelineLayout td_pl = VK_NULL_HANDLE;
        VkRenderPass td_rp = VK_NULL_HANDLE;
        VkShaderModule td_sm = VK_NULL_HANDLE;
        assert(td_create_pl(temp_dev, &pl_ci, NULL, &td_pl) == VK_SUCCESS);
        assert(td_create_rp2(temp_dev, &rp2_ci, NULL, &td_rp) == VK_SUCCESS);
        assert(td_create_sm(temp_dev, &sm_ci, NULL, &td_sm) == VK_SUCCESS);

        VkPipeline td_vi_lib = VK_NULL_HANDLE;
        assert(td_create_gfx(temp_dev, VK_NULL_HANDLE, 1, &vi_a2r_info, NULL, &td_vi_lib) == VK_SUCCESS);
        VkPipelineShaderStageCreateInfo td_stage = indep_stage;
        td_stage.module = td_sm;
        VkGraphicsPipelineCreateInfo td_prerast_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &indep_prerast_gpl,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 1,
            .pStages = &td_stage,
            .layout = td_pl,
            .renderPass = td_rp,
        };
        VkPipeline td_prerast_lib = VK_NULL_HANDLE;
        assert(td_create_gfx(temp_dev, VK_NULL_HANDLE, 1, &td_prerast_info, NULL, &td_prerast_lib) == VK_SUCCESS);
        td_destroy_sm(temp_dev, td_sm, NULL);
        td_destroy_pl(temp_dev, td_pl, NULL);
        td_destroy_rp(temp_dev, td_rp, NULL);

        VkPipeline td_libs[2] = {td_vi_lib, td_prerast_lib};
        VkPipelineLibraryCreateInfoKHR td_link = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 2,
            .pLibraries = td_libs,
        };
        VkGraphicsPipelineCreateInfo td_exec_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &td_link,
        };
        struct device *td_dev_ptr = device_from_handle(temp_dev);
        VkPipeline oom_owned_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = driver_destroyed_pipeline_count = 0;
        mock_arm_oom_on_call = 0;
        assert(td_create_gfx(temp_dev, VK_NULL_HANDLE, 1, &td_exec_info, NULL, &oom_owned_pipe) ==
               VK_ERROR_OUT_OF_HOST_MEMORY);
        mock_arm_oom_on_call = -1;
        fail_after_allocations = -1;
        assert(oom_owned_pipe == VK_NULL_HANDLE);
        assert(driver_create_graphics_pipelines_calls == 1 && driver_destroyed_pipeline_count == 1);
        assert(td_dev_ptr->owned_temp_libs.reserved == 0 && td_dev_ptr->owned_temp_libs.count == 0);

        VkPipeline td_exec = VK_NULL_HANDLE;
        assert(td_create_gfx(temp_dev, VK_NULL_HANDLE, 1, &td_exec_info, NULL, &td_exec) == VK_SUCCESS);

        driver_destroy_event_count = 0;
        destroy_device(temp_dev);
        assert(driver_destroy_event_count == 4);
        assert(driver_destroy_events[0] == EVT_DESTROY_PIPELINE);
        assert((driver_destroy_events[1] == EVT_DESTROY_PIPELINE_LAYOUT &&
                driver_destroy_events[2] == EVT_DESTROY_RENDER_PASS) ||
               (driver_destroy_events[1] == EVT_DESTROY_RENDER_PASS &&
                driver_destroy_events[2] == EVT_DESTROY_PIPELINE_LAYOUT));
        assert(driver_destroy_events[3] == EVT_DESTROY_DEVICE);

        /* 6g. Independent PRE_RAST library with unknown pNext fails link-time A2R swap with VK_ERROR_UNKNOWN. */
        VkBaseOutStructure unknown_prerast_pnext = {
            .sType = VK_STRUCTURE_TYPE_MAX_ENUM,
            .pNext = (VkBaseOutStructure *)&indep_prerast_gpl,
        };
        VkGraphicsPipelineCreateInfo bad_prerast_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &unknown_prerast_pnext,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 1,
            .pStages = &rb_stage,
        };
        VkPipeline bad_prerast_lib = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &bad_prerast_info, NULL, &bad_prerast_lib) == VK_SUCCESS);
        two_libs[1] = bad_prerast_lib;
        VkPipeline bad_link_pipe = (VkPipeline)(uintptr_t)0xdead;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &indep_exec_info, NULL, &bad_link_pipe) == VK_ERROR_UNKNOWN);
        assert(driver_create_graphics_pipelines_calls == 0 && bad_link_pipe == VK_NULL_HANDLE);
        destroy_pipe_rb(device, bad_prerast_lib, NULL);

        /* 6h. Independent PRE_RAST library with DERIVATIVE|FAIL_ON_COMPILE bits, dynamic viewport/scissor
         *     (pViewports=NULL, pScissors=NULL), and VkPipelineRenderingCreateInfo with NULL color formats
         *     links cleanly with vi_a2r_lib and strips DERIVATIVE|FAIL_ON_COMPILE from the variant. */
        VkPipelineRenderingCreateInfo prerast_rendering = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
            .pNext = &indep_prerast_gpl,
            .viewMask = 3,
            .colorAttachmentCount = 2,
            .pColorAttachmentFormats = NULL,
        };
        VkPipelineCreateFlags2CreateInfo prerast_flags2 = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
            .pNext = &prerast_rendering,
            .flags = VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR | VK_PIPELINE_CREATE_2_DERIVATIVE_BIT |
                     VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT,
        };
        VkDynamicState dyn_vp_sc[2] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
        VkPipelineDynamicStateCreateInfo dyn_vp_sc_ci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
            .dynamicStateCount = 2,
            .pDynamicStates = dyn_vp_sc,
        };
        VkPipelineViewportStateCreateInfo dyn_vp_state = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
            .viewportCount = 1,
            .pViewports = NULL,
            .scissorCount = 1,
            .pScissors = NULL,
        };
        VkGraphicsPipelineCreateInfo flags_prerast_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &prerast_flags2,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR | VK_PIPELINE_CREATE_DERIVATIVE_BIT |
                     VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT,
            .stageCount = 1,
            .pStages = &rb_stage,
            .pViewportState = &dyn_vp_state,
            .pDynamicState = &dyn_vp_sc_ci,
        };
        VkPipeline flags_prerast_lib = VK_NULL_HANDLE;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &flags_prerast_info, NULL, &flags_prerast_lib) == VK_SUCCESS);

        two_libs[1] = flags_prerast_lib;
        VkPipeline flags_link_pipe = VK_NULL_HANDLE;
        driver_create_graphics_pipelines_calls = 0;
        assert(create_gfx_rb(device, VK_NULL_HANDLE, 1, &indep_exec_info, NULL, &flags_link_pipe) == VK_SUCCESS);
        assert(driver_create_graphics_pipelines_calls == 2);
        assert((driver_pipeline_create_flags[0] &
                (VK_PIPELINE_CREATE_DERIVATIVE_BIT | VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT)) == 0);
        assert((driver_pipeline_flags2[0] &
                (VK_PIPELINE_CREATE_2_DERIVATIVE_BIT |
                 VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT)) == 0);
        assert(driver_pipeline_flags2[0] & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR);
        assert(driver_pipeline_view_mask[0] == 3 && driver_pipeline_color_att_count[0] == 0);
        assert(driver_pipeline_vp_null[0] && driver_pipeline_sc_null[0]);
        destroy_pipe_rb(device, flags_link_pipe, NULL);
        destroy_pipe_rb(device, flags_prerast_lib, NULL);

        destroy_pipe_rb(device, vi_a2r_lib, NULL);
        destroy_sm(device, vert_mod, NULL);
    }

    /* 7. CmdSetVertexInputEXT: divisor clamping, clean pass-through, and A2R10G10B10_SNORM command-buffer failure. */
    PFN_vkAllocateCommandBuffers alloc_cmds =
        (PFN_vkAllocateCommandBuffers)layer_gdpa(device, "vkAllocateCommandBuffers");
    PFN_vkFreeCommandBuffers free_cmds =
        (PFN_vkFreeCommandBuffers)layer_gdpa(device, "vkFreeCommandBuffers");
    PFN_vkBeginCommandBuffer begin_cmd =
        (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer end_cmd =
        (PFN_vkEndCommandBuffer)layer_gdpa(device, "vkEndCommandBuffer");
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = (VkCommandPool)(uintptr_t)0xA201,
        .commandBufferCount = 1,
    };
    assert(alloc_cmds(device, &cbai, &cmd) == VK_SUCCESS);
    VkCommandBufferBeginInfo binfo = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);

    VkVertexInputBindingDescription2EXT dyn_bindings[4] = {
        {.sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_BINDING_DESCRIPTION_2_EXT, .binding = 0, .inputRate = VK_VERTEX_INPUT_RATE_VERTEX, .divisor = 0},
        {.sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_BINDING_DESCRIPTION_2_EXT, .binding = 1, .inputRate = VK_VERTEX_INPUT_RATE_INSTANCE, .divisor = 1},
        {.sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_BINDING_DESCRIPTION_2_EXT, .binding = 2, .inputRate = VK_VERTEX_INPUT_RATE_INSTANCE, .divisor = 4},
        {.sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_BINDING_DESCRIPTION_2_EXT, .binding = 3, .inputRate = VK_VERTEX_INPUT_RATE_INSTANCE, .divisor = 0},
    };
    VkVertexInputAttributeDescription2EXT dyn_attribs[2] = {
        {.sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_ATTRIBUTE_DESCRIPTION_2_EXT, .location = 0, .format = VK_FORMAT_R32G32_SFLOAT},
        {.sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_ATTRIBUTE_DESCRIPTION_2_EXT, .location = 1, .format = VK_FORMAT_A2R10G10B10_SNORM_PACK32},
    };
    driver_set_vertex_input_calls = 0;
    set_vi(cmd, 4, dyn_bindings, 1, dyn_attribs);
    assert(driver_set_vertex_input_calls == 1);
    assert(driver_dyn_binding_count == 4);
    assert(driver_dyn_bindings[0].divisor == 0 && driver_dyn_bindings[1].divisor == 1);
    assert(driver_dyn_bindings[2].divisor == 1 && driver_dyn_bindings[3].divisor == 1);
    assert(dyn_bindings[2].divisor == 4 && dyn_bindings[3].divisor == 0);
    assert(driver_dyn_attrib_count == 1 && driver_dyn_attribs[0].format == VK_FORMAT_R32G32_SFLOAT);

    /* Clean call forwards original pointers without copying. */
    set_vi(cmd, 2, dyn_bindings, 1, dyn_attribs);
    assert(driver_dyn_bindings_ptr == dyn_bindings && driver_dyn_attribs_ptr == dyn_attribs);
    assert(end_cmd(cmd) == VK_SUCCESS);

    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    driver_set_vertex_input_calls = 0;
    set_vi(cmd, 2, dyn_bindings, 2, dyn_attribs);
    assert(driver_set_vertex_input_calls == 0);
    assert(end_cmd(cmd) == VK_ERROR_UNKNOWN);
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    assert(end_cmd(cmd) == VK_SUCCESS);
    free_cmds(device, cbai.commandPool, 1, &cmd);

    /* 8. Ignored static pVertexInputState: dynamic vertex input, mesh shader, and non-VI pipeline library
     *    must skip both static rewrites (even with nonzero attribute count and NULL array). */
    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    VkPipelineVertexInputStateCreateInfo ignored_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = NULL,
    };
    struct spirv plain;
    fragment_shader(&plain, 0x00010000, false);
    VkShaderModuleCreateInfo plain_mod = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0,
                                          plain.n * sizeof(uint32_t), plain.w};
    VkPipelineShaderStageCreateInfo plain_stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, &plain_mod, 0,
                                                   VK_SHADER_STAGE_FRAGMENT_BIT, VK_NULL_HANDLE, "main", NULL};
    VkPipelineColorBlendStateCreateInfo plain_blend = {VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, NULL,
                                                       0, VK_FALSE, VK_LOGIC_OP_COPY, 1, &plain_attachment, {0}};
    VkDynamicState dyn_vi_state = VK_DYNAMIC_STATE_VERTEX_INPUT_EXT;
    VkPipelineDynamicStateCreateInfo dyn_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
        .dynamicStateCount = 1,
        .pDynamicStates = &dyn_vi_state,
    };
    VkGraphicsPipelineCreateInfo dyn_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &plain_stage,
        .pVertexInputState = &ignored_vi,
        .pColorBlendState = &plain_blend,
        .pDynamicState = &dyn_vi,
    };
    VkPipeline pipe = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &dyn_info, NULL, &pipe) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);

    VkPipelineShaderStageCreateInfo mesh_stage = plain_stage;
    mesh_stage.stage = VK_SHADER_STAGE_MESH_BIT_EXT;
    VkGraphicsPipelineCreateInfo mesh_info = dyn_info;
    mesh_info.pStages = &mesh_stage;
    mesh_info.pDynamicState = NULL;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &mesh_info, NULL, &pipe) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);

    VkGraphicsPipelineLibraryCreateInfoEXT frag_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &frag_lib_info,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &plain_stage,
        .pVertexInputState = &ignored_vi,
        .pColorBlendState = &plain_blend,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &lib_info, NULL, &pipe) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);
    VkPipeline frag_lib = pipe;

    /* Executable pipeline linking a fragment-only library while supplying vertex input locally DOES rewrite it. */
    VkPipelineLibraryCreateInfoKHR link_frag_lib = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 1,
        .pLibraries = &frag_lib,
    };
    VkPipelineVertexInputStateCreateInfo local_vi_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
        .vertexAttributeDescriptionCount = 2,
        .pVertexAttributeDescriptions = attrs,
    };
    VkShaderModuleCreateInfo vert_mod_loc01 = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_loc01_words),
        .pCode = vert_loc01_words,
    };
    VkPipelineShaderStageCreateInfo vert_stage_loc01 = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &vert_mod_loc01,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .pName = "main",
    };
    VkGraphicsPipelineCreateInfo link_frag_exec = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_frag_lib,
        .stageCount = 1,
        .pStages = &vert_stage_loc01,
        .pVertexInputState = &local_vi_state,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &link_frag_exec, NULL, &pipe) == VK_SUCCESS);
    assert(!driver_saw_pipeline_divisor);
    assert(driver_pipeline_attrib_count == 2 &&
           driver_pipeline_attribs[1].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);

    /* Vertex-input pipeline library DOES rewrite its static pVertexInputState. */
    VkGraphicsPipelineLibraryCreateInfoEXT vi_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    VkPipelineVertexInputStateCreateInfo vi_lib_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
        .vertexAttributeDescriptionCount = 2,
        .pVertexAttributeDescriptions = attrs,
    };
    VkGraphicsPipelineCreateInfo vi_lib_create = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_lib_info,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .pVertexInputState = &vi_lib_state,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_lib_create, NULL, &pipe) == VK_SUCCESS);
    assert(!driver_saw_pipeline_divisor);
    assert(driver_pipeline_attrib_count == 2 &&
           driver_pipeline_attribs[1].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);
    VkPipeline vi_lib = pipe;

    /* Executable pipeline linking a vertex-input library skips its ignored pVertexInputState. */
    VkPipelineLibraryCreateInfoKHR link_vi_lib = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 1,
        .pLibraries = &vi_lib,
    };
    VkGraphicsPipelineCreateInfo link_vi_exec = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_vi_lib,
        .stageCount = 1,
        .pStages = &vert_stage_loc01,
        .pVertexInputState = &ignored_vi,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &link_vi_exec, NULL, &pipe) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);

    /* Mesh-shader pre-rasterization library linked into an executable pipeline also skips pVertexInputState. */
    VkGraphicsPipelineLibraryCreateInfoEXT prerast_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo mesh_lib_create = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &prerast_lib_info,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &mesh_stage,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &mesh_lib_create, NULL, &pipe) == VK_SUCCESS);
    VkPipeline mesh_lib = pipe;
    VkPipelineLibraryCreateInfoKHR link_mesh_lib = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 1,
        .pLibraries = &mesh_lib,
    };
    VkGraphicsPipelineCreateInfo link_mesh_exec = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_mesh_lib,
        .pVertexInputState = &ignored_vi,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &link_mesh_exec, NULL, &pipe) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);

    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");
    destroy_pipe(device, vi_lib, NULL);
    destroy_pipe(device, mesh_lib, NULL);
    destroy_pipe(device, frag_lib, NULL);
    destroy_device(device);
}

static VkResult create_device_with_queues_ex(VkPhysicalDevice physical, const void *pnext,
                                              const char *const *extensions, uint32_t extension_count,
                                              const VkDeviceQueueCreateInfo *queues, uint32_t queue_count,
                                              VkDevice *device)
{
    VkLayerDeviceLink link = {NULL, mock_gipa, mock_gdpa};
    VkLayerDeviceCreateInfo loader = {VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO, pnext, VK_LAYER_LINK_INFO, {&link}};
    VkDeviceCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .pNext = &loader,
        .queueCreateInfoCount = queue_count,
        .pQueueCreateInfos = queues,
        .enabledExtensionCount = extension_count,
        .ppEnabledExtensionNames = extensions,
    };
    PFN_vkCreateDevice create = (PFN_vkCreateDevice)layer_gipa((VkInstance)&mock_instance, "vkCreateDevice");
    return create(physical, &info, NULL, device);
}

static VkResult create_device_with_queues(VkPhysicalDevice physical, const char *const *extensions,
                                          uint32_t extension_count, const VkDeviceQueueCreateInfo *queues,
                                          uint32_t queue_count, VkDevice *device)
{
    bool has_robust2 = false;
    for (uint32_t i = 0; i < extension_count; i++) {
        if (extensions && extensions[i] && strcmp(extensions[i], VK_EXT_ROBUSTNESS_2_EXTENSION_NAME) == 0) {
            has_robust2 = true;
            break;
        }
    }
    VkPhysicalDeviceRobustness2FeaturesEXT robust = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT,
        .nullDescriptor = VK_TRUE,
    };
    return create_device_with_queues_ex(physical, has_robust2 ? &robust : NULL, extensions, extension_count,
                                        queues, queue_count, device);
}

static void test_null_descriptor_init_and_layout(void)
{
    const char *robust_ext[] = {VK_EXT_ROBUSTNESS_2_EXTENSION_NAME};
    float prio = 1.0f;

    /* 1. Graphics+compute queue: stand-in image cleared and transitioned eagerly on a layer-owned submit. */
    VkDeviceQueueCreateInfo gfx_q = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    driver_clear_calls = driver_barrier_calls = driver_queue_submit_calls = driver_fence_wait_calls = 0;
    driver_last_barrier_dst_stage = 0;
    driver_last_barrier_new_layout = VK_IMAGE_LAYOUT_UNDEFINED;
    driver_last_image_usage = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    VkDevice device;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) == VK_SUCCESS);
    assert(driver_last_image_usage & VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    assert(driver_init_pool_family == 0);
    assert(driver_clear_calls == 1 && driver_barrier_calls == 2);
    assert(driver_queue_submit_calls == 1 && driver_fence_wait_calls == 1);
    assert(driver_last_barrier_new_layout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_last_barrier_dst_stage ==
           (VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT));
    assert(driver_created_image_view != VK_NULL_HANDLE);

    /* BeginCommandBuffer (including secondary RENDER_PASS_CONTINUE_BIT) does not record any clear. */
    PFN_vkBeginCommandBuffer begin = (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    VkCommandBufferBeginInfo secondary_begin = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_RENDER_PASS_CONTINUE_BIT,
    };
    assert(begin((VkCommandBuffer)&mock_command_buffer, &secondary_begin) == VK_SUCCESS);
    assert(driver_clear_calls == 1 && driver_barrier_calls == 2);

    /* Descriptor substitution normalizes sampled/combined/storage imageLayout to GENERAL, preserves input attachment
     * and non-null descriptors, for both UpdateDescriptorSets and CmdPushDescriptorSet. */
    PFN_vkUpdateDescriptorSets update_ds = (PFN_vkUpdateDescriptorSets)layer_gdpa(device, "vkUpdateDescriptorSets");
    PFN_vkCmdPushDescriptorSet push_ds = (PFN_vkCmdPushDescriptorSet)layer_gdpa(device, "vkCmdPushDescriptorSet");
    VkImageView real_view = (VkImageView)(uintptr_t)0x5555;
    VkDescriptorImageInfo sampled_infos[2] = {
        {.imageView = VK_NULL_HANDLE, .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL},
        {.imageView = real_view, .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL},
    };
    VkDescriptorImageInfo combined_info = {
        .imageView = VK_NULL_HANDLE, .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
    };
    VkDescriptorImageInfo storage_info = {
        .imageView = VK_NULL_HANDLE, .imageLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkDescriptorImageInfo input_info = {
        .imageView = VK_NULL_HANDLE, .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
    };
    VkWriteDescriptorSet writes[4] = {
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .descriptorCount = 2,
         .descriptorType = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, .pImageInfo = sampled_infos},
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .descriptorCount = 1,
         .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, .pImageInfo = &combined_info},
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .descriptorCount = 1,
         .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, .pImageInfo = &storage_info},
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .descriptorCount = 1,
         .descriptorType = VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT, .pImageInfo = &input_info},
    };
    update_ds(device, 4, writes, 0, NULL);
    assert(driver_desc_image_count == 5);
    assert(driver_desc_images[0].imageView == driver_created_image_view &&
           driver_desc_images[0].imageLayout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_desc_images[1].imageView == real_view &&
           driver_desc_images[1].imageLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    assert(driver_desc_images[2].imageView == driver_created_image_view &&
           driver_desc_images[2].imageLayout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_desc_images[3].imageView == driver_created_image_view &&
           driver_desc_images[3].imageLayout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_desc_images[4].imageView == driver_created_image_view &&
           driver_desc_images[4].imageLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);

    driver_desc_image_count = 0;
    push_ds((VkCommandBuffer)&mock_command_buffer, VK_PIPELINE_BIND_POINT_GRAPHICS, VK_NULL_HANDLE, 0, 4, writes);
    assert(driver_desc_image_count == 5);
    assert(driver_desc_images[0].imageLayout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_desc_images[2].imageLayout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_desc_images[3].imageLayout == VK_IMAGE_LAYOUT_GENERAL);
    assert(driver_desc_images[4].imageLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    destroy_device(device);

    /* 2. Compute-only queue: barrier uses only COMPUTE_SHADER stage (no ALL_GRAPHICS). */
    VkDeviceQueueCreateInfo comp_q = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 1,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    driver_clear_calls = driver_barrier_calls = driver_queue_submit_calls = driver_fence_wait_calls = 0;
    driver_last_barrier_dst_stage = 0;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &comp_q, 1, &device) == VK_SUCCESS);
    assert(driver_init_pool_family == 1);
    assert(driver_clear_calls == 1 && driver_queue_submit_calls == 1 && driver_fence_wait_calls == 1);
    assert(driver_last_barrier_dst_stage == VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    destroy_device(device);

    /* 3. Transfer-only queue: no invalid clear or submit is issued. */
    VkDeviceQueueCreateInfo xfer_q = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 2,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    driver_clear_calls = driver_barrier_calls = driver_queue_submit_calls = driver_fence_wait_calls = 0;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &xfer_q, 1, &device) == VK_SUCCESS);
    assert(driver_clear_calls == 0 && driver_queue_submit_calls == 0);
    destroy_device(device);

    /* 4. Multi-queue device: semaphore handoff establishes cross-queue visibility on every graphics/compute queue
     *    and null_buffer is created with VK_SHARING_MODE_CONCURRENT across all device queue families. */
    VkDeviceQueueCreateInfo both_q[2] = {gfx_q, comp_q};
    driver_clear_calls = driver_queue_submit_calls = driver_fence_wait_calls = driver_submit_trace_count = 0;
    driver_sem_create_calls = driver_sem_destroy_calls = driver_submit_signal_sems = driver_submit_wait_sems = 0;
    driver_submit_wait_stage = 0;
    driver_last_buf_sharing_mode = VK_SHARING_MODE_EXCLUSIVE;
    driver_last_buf_family_count = 0;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, both_q, 2, &device) == VK_SUCCESS);
    assert(driver_last_buf_sharing_mode == VK_SHARING_MODE_CONCURRENT && driver_last_buf_family_count == 2);
    assert(driver_clear_calls == 1 && driver_queue_submit_calls == 2 && driver_fence_wait_calls == 2);
    assert(driver_sem_create_calls == 1 && driver_sem_destroy_calls == 1);
    assert(driver_submit_signal_sems == 1 && driver_submit_wait_sems == 1);
    assert(driver_submit_wait_stage == VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
    assert(driver_submit_trace_count == 2);
    assert(driver_submit_traces[0].queue == (VkQueue)&mock_queues[0][0] &&
           driver_submit_traces[0].signal_count == 1 && driver_submit_traces[0].wait_count == 0);
    assert(driver_submit_traces[1].queue == (VkQueue)&mock_queues[1][0] &&
           driver_submit_traces[1].wait_count == 1 && driver_submit_traces[1].signal_count == 0 &&
           driver_submit_traces[1].wait_sems[0] == driver_submit_traces[0].signal_sems[0]);
    destroy_device(device);

    /* 5. WaitForFences OOM with QueueWaitIdle fallback succeeding confirms completion and cleans up. */
    mock_wait_fences_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_queue_wait_idle_result = VK_SUCCESS;
    driver_queue_wait_idle_calls = driver_fence_destroy_calls = driver_pool_destroy_calls = driver_image_destroy_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) == VK_SUCCESS);
    assert(driver_queue_wait_idle_calls == 1 && driver_fence_destroy_calls == 1 && driver_pool_destroy_calls == 1);
    assert(driver_image_destroy_calls == 0 && driver_created_image_view != VK_NULL_HANDLE);
    destroy_device(device);

    /* 6a. Unconfirmed creation-time wait (WaitForFences + QueueWaitIdle OOM, DeviceWaitIdle OK)
     * confirms completion during teardown, destroys all pending GPU objects and DestroyDevice, and fails CreateDevice. */
    mock_wait_fences_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_queue_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_device_wait_idle_result = VK_SUCCESS;
    driver_fence_wait_calls = driver_queue_wait_idle_calls = driver_device_wait_idle_calls = driver_submit_trace_count = 0;
    driver_sem_destroy_calls = driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, both_q, 2, &device) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(device == VK_NULL_HANDLE);
    assert(driver_submit_trace_count == 2);
    assert(driver_submit_traces[0].queue == (VkQueue)&mock_queues[0][0] && driver_submit_traces[0].signal_count == 1);
    assert(driver_submit_traces[1].queue == (VkQueue)&mock_queues[1][0] && driver_submit_traces[1].wait_count == 1 &&
           driver_submit_traces[1].wait_sems[0] == driver_submit_traces[0].signal_sems[0]);
    assert(driver_device_wait_idle_calls == 1 && driver_destroy_device_calls == 1);
    assert(driver_sem_destroy_calls == 1 && driver_fence_destroy_calls == 2 &&
           driver_pool_destroy_calls == 1 && driver_image_destroy_calls == 1 &&
           driver_buffer_destroy_calls == 1 && driver_free_memory_calls == 2);

    /* 6b. Teardown fallback to DeviceWaitIdle confirming VK_ERROR_DEVICE_LOST destroys retained objects and DestroyDevice. */
    mock_wait_fences_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_queue_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_device_wait_idle_result = VK_ERROR_DEVICE_LOST;
    driver_device_wait_idle_calls = driver_destroy_device_calls = 0;
    driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(device == VK_NULL_HANDLE);
    assert(driver_device_wait_idle_calls == 1 && driver_destroy_device_calls == 1);
    assert(driver_fence_destroy_calls == 1 && driver_pool_destroy_calls == 1 &&
           driver_image_destroy_calls == 1 && driver_buffer_destroy_calls == 1 &&
           driver_free_memory_calls == 2);

    /* 6c. WaitForFences, QueueWaitIdle, and DeviceWaitIdle return OOM while GetFenceStatus returns VK_SUCCESS:
     *     CreateDevice cleans up ALL pending GPU objects and DestroyDevice synchronously before returning OOM. */
    mock_wait_fences_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_queue_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_device_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_get_fence_status_result = VK_SUCCESS;
    driver_fence_wait_calls = driver_queue_wait_idle_calls = driver_device_wait_idle_calls = 0;
    driver_get_fence_status_calls = driver_submit_trace_count = 0;
    driver_sem_destroy_calls = driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, both_q, 2, &device) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(device == VK_NULL_HANDLE);
    assert(driver_submit_trace_count == 2);
    assert(driver_submit_traces[0].queue == (VkQueue)&mock_queues[0][0] && driver_submit_traces[0].signal_count == 1);
    assert(driver_submit_traces[1].queue == (VkQueue)&mock_queues[1][0] && driver_submit_traces[1].wait_count == 1 &&
           driver_submit_traces[1].wait_sems[0] == driver_submit_traces[0].signal_sems[0]);
    assert(driver_fence_wait_calls == 4 && driver_queue_wait_idle_calls == 4 &&
           driver_device_wait_idle_calls == 1 && driver_get_fence_status_calls == 2);
    assert(driver_sem_destroy_calls == 1 && driver_fence_destroy_calls == 2 &&
           driver_pool_destroy_calls == 1 && driver_image_destroy_calls == 1 &&
           driver_buffer_destroy_calls == 1 && driver_free_memory_calls == 2 &&
           driver_destroy_device_calls == 1);

    /* 6d. Unconfirmed creation-time wait AND GetFenceStatus returning VK_NOT_READY:
     *     leaves pending GPU objects alive without DestroyDevice, and subsequent CreateDevice makes ZERO calls
     *     on the failed device handle. */
    mock_wait_fences_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_queue_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_device_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_get_fence_status_result = VK_NOT_READY;
    driver_fence_wait_calls = driver_queue_wait_idle_calls = driver_device_wait_idle_calls = 0;
    driver_get_fence_status_calls = driver_submit_trace_count = 0;
    driver_sem_destroy_calls = driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, both_q, 2, &device) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(device == VK_NULL_HANDLE);
    assert(driver_fence_wait_calls == 4 && driver_queue_wait_idle_calls == 4 &&
           driver_device_wait_idle_calls == 1 && driver_get_fence_status_calls == 64);
    assert(driver_sem_destroy_calls == 0 && driver_fence_destroy_calls == 0 &&
           driver_pool_destroy_calls == 0 && driver_image_destroy_calls == 0);
    assert(driver_buffer_destroy_calls == 1 && driver_free_memory_calls == 1);
    assert(driver_destroy_device_calls == 0);

    mock_wait_fences_result = VK_SUCCESS;
    mock_queue_wait_idle_result = VK_SUCCESS;
    mock_device_wait_idle_result = VK_SUCCESS;
    mock_get_fence_status_result = VK_SUCCESS;
    driver_fence_wait_calls = driver_get_fence_status_calls = 0;
    driver_sem_destroy_calls = driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    VkDevice fresh = VK_NULL_HANDLE;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &fresh) == VK_SUCCESS);
    assert(driver_fence_wait_calls == 1 && driver_get_fence_status_calls == 0);
    assert(driver_sem_destroy_calls == 0 && driver_fence_destroy_calls == 1 &&
           driver_pool_destroy_calls == 1 && driver_image_destroy_calls == 0 &&
           driver_buffer_destroy_calls == 0 && driver_free_memory_calls == 0 &&
           driver_destroy_device_calls == 0);
    destroy_device(fresh);
    assert(driver_image_destroy_calls == 1 && driver_buffer_destroy_calls == 1 &&
           driver_free_memory_calls == 2 && driver_destroy_device_calls == 1);

    /* 7. Confirmed VK_ERROR_DEVICE_LOST cleans up all GPU resources, calls DestroyDevice, and fails CreateDevice. */
    mock_wait_fences_result = VK_ERROR_DEVICE_LOST;
    mock_queue_wait_idle_result = VK_SUCCESS;
    mock_device_wait_idle_result = VK_SUCCESS;
    driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) ==
           VK_ERROR_DEVICE_LOST);
    assert(device == VK_NULL_HANDLE);
    assert(driver_fence_destroy_calls == 1 && driver_pool_destroy_calls == 1 &&
           driver_image_destroy_calls == 1 && driver_buffer_destroy_calls == 1 &&
           driver_free_memory_calls == 2 && driver_destroy_device_calls == 1);
    assert(driver_created_image_view == VK_NULL_HANDLE);
    mock_wait_fences_result = VK_SUCCESS;

    /* 8a. Pre-submit QueueSubmit failure cleans up GPU resources, calls DestroyDevice, and propagates error. */
    mock_queue_submit_result = VK_ERROR_DEVICE_LOST;
    driver_fence_wait_calls = driver_queue_wait_idle_calls = driver_device_wait_idle_calls = 0;
    driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) ==
           VK_ERROR_DEVICE_LOST);
    assert(device == VK_NULL_HANDLE);
    assert(driver_fence_destroy_calls == 1 && driver_pool_destroy_calls == 1 &&
           driver_image_destroy_calls == 1 && driver_buffer_destroy_calls == 1 &&
           driver_free_memory_calls == 2 && driver_destroy_device_calls == 1);
    assert(driver_fence_wait_calls == 0 && driver_queue_wait_idle_calls == 0 && driver_device_wait_idle_calls == 0);
    assert(driver_created_image_view == VK_NULL_HANDLE);
    mock_queue_submit_result = VK_SUCCESS;

    /* 8b. Pre-submit calloc OOM inside init_null_image cleans up GPU resources and calls DestroyDevice. */
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 5; /* 0: names, 1: dev, 2: families, 3: qf_props, 4: null_queues, 5: init_null_image */
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && device == VK_NULL_HANDLE);
    assert(driver_image_destroy_calls == 1 && driver_buffer_destroy_calls == 1 &&
           driver_free_memory_calls == 2 && driver_destroy_device_calls == 1);

    /* 9. Protected-capable graphics/compute queue alongside an ordinary graphics queue fails CreateDevice cleanly. */
    VkDeviceQueueCreateInfo prot_comp_q = comp_q;
    prot_comp_q.flags = VK_DEVICE_QUEUE_CREATE_PROTECTED_BIT;
    VkDeviceQueueCreateInfo mixed_prot[2] = {gfx_q, prot_comp_q};
    driver_clear_calls = driver_queue_submit_calls = 0;
    driver_buffer_destroy_calls = driver_free_memory_calls = driver_destroy_device_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, mixed_prot, 2, &device) ==
           VK_ERROR_INITIALIZATION_FAILED);
    assert(device == VK_NULL_HANDLE);
    assert(driver_clear_calls == 0 && driver_queue_submit_calls == 0 && driver_created_image_view == VK_NULL_HANDLE);
    assert(driver_buffer_destroy_calls == 1 && driver_free_memory_calls == 1 && driver_destroy_device_calls == 1);

    /* 9b. Enabling VK_EXT_robustness2 WITHOUT nullDescriptor = VK_TRUE skips null-stand-in init (even with mixed_prot
     *     or host OOM at queue-discovery allocation point). */
    driver_clear_calls = driver_queue_submit_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    assert(create_device_with_queues_ex((VkPhysicalDevice)&mock_lacking, NULL, robust_ext, 1, mixed_prot, 2,
                                        &device) == VK_SUCCESS);
    assert(driver_clear_calls == 0 && driver_queue_submit_calls == 0 && driver_created_image_view == VK_NULL_HANDLE);
    assert((device_from_handle(device)->emulated & GAP_NULL_DESCRIPTOR) == 0);
    destroy_device(device);

    VkPhysicalDeviceRobustness2FeaturesEXT robust_off = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT,
        .robustBufferAccess2 = VK_TRUE,
        .nullDescriptor = VK_FALSE,
    };
    driver_clear_calls = driver_queue_submit_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    failed_allocations = 0;
    fail_after_allocations = 2; /* 0: names, 1: dev; would fail families if GAP_NULL_DESCRIPTOR were enabled */
    assert(create_device_with_queues_ex((VkPhysicalDevice)&mock_lacking, &robust_off, robust_ext, 1, mixed_prot, 2,
                                        &device) == VK_SUCCESS);
    fail_after_allocations = -1;
    assert(failed_allocations == 0);
    assert(driver_clear_calls == 0 && driver_queue_submit_calls == 0 && driver_created_image_view == VK_NULL_HANDLE);
    assert(robust_off.robustBufferAccess2 == VK_TRUE && robust_off.nullDescriptor == VK_FALSE);
    assert((device_from_handle(device)->emulated & GAP_NULL_DESCRIPTOR) == 0);
    destroy_device(device);

    /* A protected transfer-only queue cannot consume image descriptors, so null_image still initializes. */
    VkDeviceQueueCreateInfo prot_xfer_q = xfer_q;
    prot_xfer_q.flags = VK_DEVICE_QUEUE_CREATE_PROTECTED_BIT;
    VkDeviceQueueCreateInfo gfx_and_prot_xfer[2] = {gfx_q, prot_xfer_q};
    driver_clear_calls = driver_queue_submit_calls = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, gfx_and_prot_xfer, 2, &device) == VK_SUCCESS);
    assert(driver_clear_calls == 1 && driver_queue_submit_calls == 1 && driver_created_image_view != VK_NULL_HANDLE);
    destroy_device(device);

    /* 10. >8 graphics/compute queues initialize null_image cleanly with 1 clear and 10 submits (1 init + 9 handoffs). */
    float prios[6] = {1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f};
    VkDeviceQueueCreateInfo ten_q[2] = {
        {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = 0, .queueCount = 6, .pQueuePriorities = prios},
        {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = 1, .queueCount = 4, .pQueuePriorities = prios},
    };
    driver_clear_calls = driver_queue_submit_calls = driver_fence_wait_calls = driver_submit_trace_count = 0;
    driver_sem_create_calls = driver_sem_destroy_calls = driver_submit_signal_sems = driver_submit_wait_sems = 0;
    driver_created_image_view = VK_NULL_HANDLE;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, ten_q, 2, &device) == VK_SUCCESS);
    assert(driver_clear_calls == 1 && driver_queue_submit_calls == 10 && driver_fence_wait_calls == 10);
    assert(driver_sem_create_calls == 9 && driver_sem_destroy_calls == 9);
    assert(driver_submit_signal_sems == 9 && driver_submit_wait_sems == 9);
    assert(driver_submit_trace_count == 10);
    assert(driver_submit_traces[0].queue == (VkQueue)&mock_queues[0][0] &&
           driver_submit_traces[0].signal_count == 9 && driver_submit_traces[0].wait_count == 0);
    for (uint32_t i = 0; i < 9; i++) {
        assert(driver_submit_traces[0].signal_sems[i] != VK_NULL_HANDLE);
        for (uint32_t j = 0; j < i; j++)
            assert(driver_submit_traces[0].signal_sems[i] != driver_submit_traces[0].signal_sems[j]);
    }
    for (uint32_t i = 1; i < 10; i++) {
        uint32_t fam = i < 6 ? 0 : 1;
        uint32_t idx = i < 6 ? i : i - 6;
        assert(driver_submit_traces[i].queue == (VkQueue)&mock_queues[fam][idx]);
        assert(driver_submit_traces[i].wait_count == 1 && driver_submit_traces[i].signal_count == 0);
        assert(driver_submit_traces[i].wait_sems[0] == driver_submit_traces[0].signal_sems[i - 1]);
    }
    assert(driver_created_image_view != VK_NULL_HANDLE);
    destroy_device(device);

    /* 11. DestroyInstance destroys immediately (never deferring loader handles) with no post-return failed-device calls. */
    PFN_vkCreateInstance create_inst = (PFN_vkCreateInstance)layer_gipa(NULL, "vkCreateInstance");
    VkLayerInstanceLink inst_link1 = {NULL, mock_gipa, NULL};
    VkLayerInstanceCreateInfo inst_loader1 = {
        VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO, NULL, VK_LAYER_LINK_INFO, {&inst_link1}};
    VkInstanceCreateInfo inst_ci1 = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pNext = &inst_loader1};
    VkInstance inst1 = VK_NULL_HANDLE;
    assert(create_inst(&inst_ci1, NULL, &inst1) == VK_SUCCESS);

    mock_wait_fences_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_queue_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_device_wait_idle_result = VK_ERROR_OUT_OF_HOST_MEMORY;
    mock_get_fence_status_result = VK_NOT_READY;
    driver_sem_destroy_calls = driver_fence_destroy_calls = driver_pool_destroy_calls = 0;
    driver_image_destroy_calls = driver_buffer_destroy_calls = driver_free_memory_calls = 0;
    driver_destroy_device_calls = driver_destroy_instance_calls = 0;
    device = (VkDevice)(uintptr_t)0xdead;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, both_q, 2, &device) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(device == VK_NULL_HANDLE && driver_destroy_device_calls == 0);

    PFN_vkDestroyInstance destroy_inst1 = (PFN_vkDestroyInstance)layer_gipa(inst1, "vkDestroyInstance");
    destroy_inst1(inst1, NULL);
    assert(driver_destroy_instance_calls == 1 && driver_destroy_device_calls == 0);
    assert(driver_sem_destroy_calls == 0 && driver_fence_destroy_calls == 0 &&
           driver_pool_destroy_calls == 0 && driver_image_destroy_calls == 0);

    mock_wait_fences_result = VK_SUCCESS;
    mock_queue_wait_idle_result = VK_SUCCESS;
    mock_device_wait_idle_result = VK_SUCCESS;
    mock_get_fence_status_result = VK_SUCCESS;
    VkLayerInstanceLink inst_link2 = {NULL, mock_gipa, NULL};
    VkLayerInstanceCreateInfo inst_loader2 = {
        VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO, NULL, VK_LAYER_LINK_INFO, {&inst_link2}};
    VkInstanceCreateInfo inst_ci2 = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pNext = &inst_loader2};
    VkInstance inst2 = VK_NULL_HANDLE;
    assert(create_inst(&inst_ci2, NULL, &inst2) == VK_SUCCESS);
    assert(driver_destroy_instance_calls == 1 && driver_destroy_device_calls == 0);
    assert(driver_sem_destroy_calls == 0 && driver_fence_destroy_calls == 0 &&
           driver_pool_destroy_calls == 0 && driver_image_destroy_calls == 0);
    ((PFN_vkDestroyInstance)layer_gipa(inst2, "vkDestroyInstance"))(inst2, NULL);
    assert(driver_destroy_instance_calls == 2 && driver_destroy_device_calls == 0);

    /* 12. Allocator safety: CreateDevice/DestroyDevice forward caller VkAllocationCallbacks cleanly. */
    VkAllocationCallbacks custom_alloc = {.pUserData = (void *)(uintptr_t)0xCAFE};
    VkPhysicalDeviceRobustness2FeaturesEXT robust_on = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT,
        .nullDescriptor = VK_TRUE,
    };
    VkLayerDeviceLink alloc_link = {NULL, mock_gipa, mock_gdpa};
    VkLayerDeviceCreateInfo alloc_loader = {
        VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO, &robust_on, VK_LAYER_LINK_INFO, {&alloc_link}};
    VkDeviceCreateInfo alloc_dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .pNext = &alloc_loader,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &gfx_q,
        .enabledExtensionCount = 1,
        .ppEnabledExtensionNames = robust_ext,
    };
    driver_last_create_device_allocator = NULL;
    driver_last_destroy_device_allocator = NULL;
    PFN_vkCreateDevice create_dev_fn = (PFN_vkCreateDevice)layer_gipa((VkInstance)&mock_instance, "vkCreateDevice");
    assert(create_dev_fn((VkPhysicalDevice)&mock_lacking, &alloc_dci, &custom_alloc, &device) == VK_SUCCESS);
    assert(driver_last_create_device_allocator == &custom_alloc);
    ((PFN_vkDestroyDevice)layer_gdpa(device, "vkDestroyDevice"))(device, &custom_alloc);
    assert(driver_last_destroy_device_allocator == &custom_alloc);
}

static void test_pipeline_library_map_grow_oom(void)
{
    const char *req_exts[] = {VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME};
    VkDevice device;
    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, NULL, NULL, req_exts, 1, &device) == VK_SUCCESS);
    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    VkGraphicsPipelineLibraryCreateInfoEXT vi_lib_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo vi_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_lib_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    VkPipeline existing[47];
    for (uint32_t i = 0; i < 47; i++)
        assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_lib_info, NULL, &existing[i]) == VK_SUCCESS);

    struct device *dev = device_from_handle(device);
    /* Batch of 2: entry #48 fits in capacity 64, entry #49 triggers map_grow which fails on OOM. */
    VkGraphicsPipelineCreateInfo batch[2] = {vi_lib_info, vi_lib_info};
    VkPipeline batch_pipes[2] = {(VkPipeline)(uintptr_t)1, (VkPipeline)(uintptr_t)2};
    driver_destroyed_pipeline_count = 0;
    failed_allocations = 0;
    failed_alloc_nmemb = failed_alloc_size = 0;
    fail_after_allocations = 4; /* 0: copies, 1: rewrites, 2: entry[0], 3: entry[1], 4: map_grow keys */
    VkResult res = create_gfx(device, VK_NULL_HANDLE, 2, batch, NULL, batch_pipes);
    fail_after_allocations = -1;
    assert(res == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(failed_allocations == 1);
    assert(failed_alloc_nmemb == 128 && failed_alloc_size == sizeof(uint64_t));
    assert(dev->pipeline_libraries.count == 47 && dev->pipeline_libraries.capacity == 64);
    assert(batch_pipes[0] == VK_NULL_HANDLE && batch_pipes[1] == VK_NULL_HANDLE);
    assert(driver_destroyed_pipeline_count == 2);
    VkPipeline failed_lib0 = driver_destroyed_pipelines[0];

    /* Partial batch entry #48 was removed on unwind (linking it does NOT skip static VI rewrite). */
    VkVertexInputBindingDivisorDescriptionEXT div_desc = {.binding = 0, .divisor = 4};
    VkPipelineVertexInputDivisorStateCreateInfoEXT div_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT,
        .vertexBindingDivisorCount = 1,
        .pVertexBindingDivisors = &div_desc,
    };
    VkPipelineVertexInputStateCreateInfo vi_with_div = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
    };
    VkPipelineLibraryCreateInfoKHR link_failed = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 1,
        .pLibraries = &failed_lib0,
    };
    VkGraphicsPipelineCreateInfo exec_failed = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_failed,
        .pVertexInputState = &vi_with_div,
    };
    VkPipeline exec_pipe = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_failed, NULL, &exec_pipe) == VK_SUCCESS);
    assert(!driver_saw_pipeline_divisor);

    /* Existing map entries stayed intact (linking existing[0] still skips ignored pVertexInputState). */
    VkPipelineLibraryCreateInfoKHR link_existing = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 1,
        .pLibraries = &existing[0],
    };
    VkGraphicsPipelineCreateInfo exec_existing = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_existing,
        .pVertexInputState = &vi_with_div,
    };
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_existing, NULL, &exec_pipe) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);

    for (uint32_t i = 0; i < 47; i++)
        destroy_pipe(device, existing[i], NULL);
    destroy_device(device);
}

static void test_vertex_input_oom_tracking(void)
{
    const char *req_exts[] = {VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME};
    VkDevice device;
    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, NULL, NULL, req_exts, 1, &device) == VK_SUCCESS);

    PFN_vkAllocateCommandBuffers alloc_cmds =
        (PFN_vkAllocateCommandBuffers)layer_gdpa(device, "vkAllocateCommandBuffers");
    PFN_vkFreeCommandBuffers free_cmds =
        (PFN_vkFreeCommandBuffers)layer_gdpa(device, "vkFreeCommandBuffers");
    PFN_vkBeginCommandBuffer begin_cmd =
        (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer end_cmd =
        (PFN_vkEndCommandBuffer)layer_gdpa(device, "vkEndCommandBuffer");
    PFN_vkResetCommandBuffer reset_cmd =
        (PFN_vkResetCommandBuffer)layer_gdpa(device, "vkResetCommandBuffer");
    PFN_vkResetCommandPool reset_pool =
        (PFN_vkResetCommandPool)layer_gdpa(device, "vkResetCommandPool");
    PFN_vkDestroyCommandPool destroy_pool =
        (PFN_vkDestroyCommandPool)layer_gdpa(device, "vkDestroyCommandPool");
    PFN_vkCmdSetVertexInputEXT set_vi =
        (PFN_vkCmdSetVertexInputEXT)layer_gdpa(device, "vkCmdSetVertexInputEXT");
    assert((PFN_vkVoidFunction)alloc_cmds != (PFN_vkVoidFunction)mock_allocate_command_buffers);
    assert((PFN_vkVoidFunction)reset_pool != (PFN_vkVoidFunction)mock_reset_command_pool);
    assert((PFN_vkVoidFunction)destroy_pool != (PFN_vkVoidFunction)mock_destroy_command_pool);

    VkCommandPool pool_a = (VkCommandPool)(uintptr_t)0xA001;
    VkCommandPool pool_b = (VkCommandPool)(uintptr_t)0xB002;
    VkCommandPool pool_c = (VkCommandPool)(uintptr_t)0xC003;
    VkCommandPool pool_d = (VkCommandPool)(uintptr_t)0xD004;

    VkCommandBuffer cmds[40];
    VkCommandBuffer healthy_a, healthy_b, reset_pool_cmd, destroy_pool_cmd;
    VkCommandBufferAllocateInfo ai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool_a,
        .commandBufferCount = 40,
    };
    assert(alloc_cmds(device, &ai, cmds) == VK_SUCCESS);
    ai.commandBufferCount = 1;
    assert(alloc_cmds(device, &ai, &healthy_a) == VK_SUCCESS);
    ai.commandPool = pool_b;
    assert(alloc_cmds(device, &ai, &healthy_b) == VK_SUCCESS);
    ai.commandPool = pool_c;
    assert(alloc_cmds(device, &ai, &reset_pool_cmd) == VK_SUCCESS);
    ai.commandPool = pool_d;
    assert(alloc_cmds(device, &ai, &destroy_pool_cmd) == VK_SUCCESS);

    VkVertexInputBindingDescription2EXT many_bindings[40];
    VkVertexInputAttributeDescription2EXT dummy_attr = {
        .sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_ATTRIBUTE_DESCRIPTION_2_EXT,
        .format = VK_FORMAT_R32G32_SFLOAT,
    };
    memset(many_bindings, 0, sizeof(many_bindings));
    for (uint32_t i = 0; i < 40; i++) {
        many_bindings[i].sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_BINDING_DESCRIPTION_2_EXT;
        many_bindings[i].binding = i;
        many_bindings[i].inputRate = VK_VERTEX_INPUT_RATE_INSTANCE;
        many_bindings[i].divisor = 1;
    }
    many_bindings[39].divisor = 4;

    /* >32 simultaneous failed command buffers: none lost, no healthy buffer poisoned. */
    fail_allocations = true;
    for (uint32_t i = 0; i < 40; i++)
        set_vi(cmds[i], 40, many_bindings, 1, &dummy_attr);
    set_vi(reset_pool_cmd, 40, many_bindings, 1, &dummy_attr);
    set_vi(destroy_pool_cmd, 40, many_bindings, 1, &dummy_attr);
    fail_allocations = false;

    assert(end_cmd(healthy_a) == VK_SUCCESS);
    assert(end_cmd(healthy_b) == VK_SUCCESS);
    for (uint32_t i = 0; i < 40; i++)
        assert(end_cmd(cmds[i]) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(end_cmd(cmds[0]) == VK_SUCCESS);

    /* ResetCommandBuffer and BeginCommandBuffer clear OOM state on that buffer. */
    fail_allocations = true;
    set_vi(cmds[0], 40, many_bindings, 1, &dummy_attr);
    fail_allocations = false;
    assert(reset_cmd(cmds[0], 0) == VK_SUCCESS);
    assert(end_cmd(cmds[0]) == VK_SUCCESS);

    VkCommandBufferBeginInfo binfo = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    fail_allocations = true;
    set_vi(cmds[0], 40, many_bindings, 1, &dummy_attr);
    fail_allocations = false;
    assert(begin_cmd(cmds[0], &binfo) == VK_SUCCESS);
    assert(end_cmd(cmds[0]) == VK_SUCCESS);

    /* ResetCommandPool clears OOM only for buffers belonging to that pool. */
    fail_allocations = true;
    set_vi(cmds[1], 40, many_bindings, 1, &dummy_attr);
    fail_allocations = false;
    driver_pool_reset_calls = 0;
    assert(reset_pool(device, pool_c, 0) == VK_SUCCESS);
    assert(driver_pool_reset_calls == 1);
    assert(end_cmd(reset_pool_cmd) == VK_SUCCESS);
    assert(end_cmd(cmds[1]) == VK_ERROR_OUT_OF_HOST_MEMORY);

    /* DestroyCommandPool retires entries for that pool without disturbing other pools. */
    fail_allocations = true;
    set_vi(cmds[2], 40, many_bindings, 1, &dummy_attr);
    fail_allocations = false;
    destroy_pool(device, pool_d, NULL);
    assert(end_cmd(cmds[2]) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(end_cmd(destroy_pool_cmd) == VK_SUCCESS);

    /* FreeCommandBuffers retires entries cleanly. */
    fail_allocations = true;
    set_vi(cmds[3], 40, many_bindings, 1, &dummy_attr);
    fail_allocations = false;
    free_cmds(device, pool_a, 1, &cmds[3]);
    assert(end_cmd(cmds[3]) == VK_SUCCESS);

    /* AllocateCommandBuffers OOM unwind frees driver-allocated buffers and clears outputs. */
    VkCommandBuffer oom_cmds[3] = {(VkCommandBuffer)1, (VkCommandBuffer)2, (VkCommandBuffer)3};
    VkCommandBufferAllocateInfo ai3 = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool_a,
        .commandBufferCount = 3,
    };
    driver_free_cmd_calls = driver_free_cmd_total = 0;
    fail_after_allocations = 1;
    assert(alloc_cmds(device, &ai3, oom_cmds) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(driver_free_cmd_calls == 1 && driver_free_cmd_total == 3);
    assert(oom_cmds[0] == VK_NULL_HANDLE && oom_cmds[1] == VK_NULL_HANDLE && oom_cmds[2] == VK_NULL_HANDLE);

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
    } fmts[] = {
        {VK_FORMAT_BC1_RGB_UNORM_BLOCK, 8, 4},   {VK_FORMAT_BC1_RGB_SRGB_BLOCK, 8, 4},
        {VK_FORMAT_BC1_RGBA_UNORM_BLOCK, 8, 4},  {VK_FORMAT_BC1_RGBA_SRGB_BLOCK, 8, 4},
        {VK_FORMAT_BC2_UNORM_BLOCK, 16, 4},      {VK_FORMAT_BC2_SRGB_BLOCK, 16, 4},
        {VK_FORMAT_BC3_UNORM_BLOCK, 16, 4},      {VK_FORMAT_BC3_SRGB_BLOCK, 16, 4},
        {VK_FORMAT_BC4_UNORM_BLOCK, 8, 1},       {VK_FORMAT_BC4_SNORM_BLOCK, 8, 1},
        {VK_FORMAT_BC5_UNORM_BLOCK, 16, 2},      {VK_FORMAT_BC5_SNORM_BLOCK, 16, 2},
        {VK_FORMAT_BC6H_UFLOAT_BLOCK, 16, 8},    {VK_FORMAT_BC6H_SFLOAT_BLOCK, 16, 8},
        {VK_FORMAT_BC7_UNORM_BLOCK, 16, 4},      {VK_FORMAT_BC7_SRGB_BLOCK, 16, 4},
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
        for (size_t ci = 0; ci < sizeof(cases) / sizeof(cases[0]); ci++) {
            if (cases[ci].w == 256 && fi != 0 && fi != 12 && fi != 14)
                continue;
            VkImageCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
                                     .format = fmts[fi].fmt, .extent = {cases[ci].w, cases[ci].h, 1},
                                     .mipLevels = 1, .arrayLayers = cases[ci].layers};
            VkImage img;
            assert(create_image(device, &ici, NULL, &img) == VK_SUCCESS);

            VkDeviceSize out_size = (VkDeviceSize)cases[ci].w * cases[ci].h * cases[ci].layers * fmts[fi].texel_bytes;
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
            assert(!memcmp(driver_copy_src + driver_copy_region.bufferOffset, ref, out_size));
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

static void test_physical_device_gaps_oom(void)
{
    PFN_vkEnumerateDeviceExtensionProperties enum_exts = (PFN_vkEnumerateDeviceExtensionProperties)layer_gipa(
        (VkInstance)&mock_instance, "vkEnumerateDeviceExtensionProperties");

    /* OOM during physical_device_gaps extension enumeration must not crash, fabricate extension
     * gap bits, or poison the per-instance physical device gap cache. */
    uint32_t count = 0;
    failed_allocations = 0;
    fail_allocations = true;
    assert(enum_exts((VkPhysicalDevice)&mock_oom_phys, NULL, &count, NULL) == VK_SUCCESS);
    fail_allocations = false;
    assert(failed_allocations == 1);
    assert(count == 1);

    /* Once memory is available, the next call re-enumerates and caches the real gaps. */
    VkExtensionProperties exts[8];
    count = 8;
    assert(enum_exts((VkPhysicalDevice)&mock_oom_phys, NULL, &count, exts) == VK_SUCCESS);
    assert(count == 3);
    assert(has_ext_in_list(exts, count, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME));
    assert(has_ext_in_list(exts, count, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME));
    assert(has_ext_in_list(exts, count, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME));

    /* OOM on EnumerateDeviceExtensionProperties output staging buffer returns OOM cleanly. */
    count = 8;
    fail_allocations = true;
    assert(enum_exts((VkPhysicalDevice)&mock_oom_phys, NULL, &count, exts) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_allocations = false;
    assert(count == 0);
}

static void test_create_device_oom(void)
{
    const char *req_exts[] = {VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME};
    VkPhysicalDeviceRobustness2FeaturesEXT robust = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT,
        .robustBufferAccess2 = VK_TRUE,
        .nullDescriptor = VK_TRUE,
    };
    VkPhysicalDeviceFeatures2 f2 = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
        .pNext = &robust,
        .features = {.dualSrcBlend = VK_TRUE, .robustBufferAccess = VK_FALSE},
    };

    /* 1. OOM on extension-name copy before calling driver restores caller structs and fails cleanly. */
    VkDevice dev = (VkDevice)(uintptr_t)0xdead;
    driver_create_device_calls = driver_destroy_device_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 0;
    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, &f2, NULL, req_exts, 2, &dev) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1);
    assert(driver_create_device_calls == 0 && driver_destroy_device_calls == 0);
    assert(f2.pNext == &robust);
    assert(f2.features.dualSrcBlend == VK_TRUE && f2.features.robustBufferAccess == VK_FALSE);
    assert(robust.robustBufferAccess2 == VK_TRUE && robust.nullDescriptor == VK_TRUE);

    /* 2. OOM on struct device allocation destroys the driver's device and clears *device. */
    dev = (VkDevice)(uintptr_t)0xdead;
    driver_create_device_calls = driver_destroy_device_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 1; /* let names succeed, fail struct device calloc */
    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, &f2, NULL, req_exts, 2, &dev) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1);
    assert(driver_create_device_calls == 1 && driver_destroy_device_calls == 1);
    assert(dev == VK_NULL_HANDLE);
    assert(f2.pNext == &robust);
    assert(f2.features.dualSrcBlend == VK_TRUE && f2.features.robustBufferAccess == VK_FALSE);
    assert(robust.robustBufferAccess2 == VK_TRUE && robust.nullDescriptor == VK_TRUE);

    /* 3. OOM on families and qf_props in CreateDevice with multi-family nullDescriptor queues unwinds cleanly. */
    float prio = 1.0f;
    VkDeviceQueueCreateInfo two_q[2] = {
        {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = 0, .queueCount = 1, .pQueuePriorities = &prio},
        {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = 1, .queueCount = 1, .pQueuePriorities = &prio},
    };
    const char *robust_only[] = {VK_EXT_ROBUSTNESS_2_EXTENSION_NAME};
    dev = (VkDevice)(uintptr_t)0xdead;
    driver_create_device_calls = driver_destroy_device_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 2; /* 0: names, 1: dev, 2: families */
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_only, 1, two_q, 2, &dev) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && driver_create_device_calls == 1 && driver_destroy_device_calls == 1);
    assert(dev == VK_NULL_HANDLE);

    dev = (VkDevice)(uintptr_t)0xdead;
    driver_create_device_calls = driver_destroy_device_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 3; /* 0: names, 1: dev, 2: families, 3: qf_props */
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_only, 1, two_q, 2, &dev) ==
           VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && driver_create_device_calls == 1 && driver_destroy_device_calls == 1);
    assert(dev == VK_NULL_HANDLE);
}

static void test_descriptor_oom_fallback(void)
{
    const char *robust_ext[] = {VK_EXT_ROBUSTNESS_2_EXTENSION_NAME};
    float prio = 1.0f;
    VkDeviceQueueCreateInfo gfx_q = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = 0,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    VkDevice device;
    driver_created_image_view = VK_NULL_HANDLE;
    assert(create_device_with_queues((VkPhysicalDevice)&mock_lacking, robust_ext, 1, &gfx_q, 1, &device) == VK_SUCCESS);
    assert(driver_created_image_view != VK_NULL_HANDLE);

    PFN_vkAllocateCommandBuffers alloc_cmds =
        (PFN_vkAllocateCommandBuffers)layer_gdpa(device, "vkAllocateCommandBuffers");
    PFN_vkEndCommandBuffer end_cmd =
        (PFN_vkEndCommandBuffer)layer_gdpa(device, "vkEndCommandBuffer");
    PFN_vkUpdateDescriptorSets update_ds =
        (PFN_vkUpdateDescriptorSets)layer_gdpa(device, "vkUpdateDescriptorSets");
    PFN_vkCmdPushDescriptorSet push_ds =
        (PFN_vkCmdPushDescriptorSet)layer_gdpa(device, "vkCmdPushDescriptorSet");
    PFN_vkCreateDescriptorUpdateTemplate create_tmpl =
        (PFN_vkCreateDescriptorUpdateTemplate)layer_gdpa(device, "vkCreateDescriptorUpdateTemplate");
    PFN_vkDestroyDescriptorUpdateTemplate destroy_tmpl =
        (PFN_vkDestroyDescriptorUpdateTemplate)layer_gdpa(device, "vkDestroyDescriptorUpdateTemplate");
    PFN_vkUpdateDescriptorSetWithTemplate update_tmpl =
        (PFN_vkUpdateDescriptorSetWithTemplate)layer_gdpa(device, "vkUpdateDescriptorSetWithTemplate");
    PFN_vkCmdPushDescriptorSetWithTemplate push_tmpl =
        (PFN_vkCmdPushDescriptorSetWithTemplate)layer_gdpa(device, "vkCmdPushDescriptorSetWithTemplate");
    PFN_vkCreateDescriptorSetLayout create_ds_layout =
        (PFN_vkCreateDescriptorSetLayout)layer_gdpa(device, "vkCreateDescriptorSetLayout");
    PFN_vkDestroyDescriptorSetLayout destroy_ds_layout =
        (PFN_vkDestroyDescriptorSetLayout)layer_gdpa(device, "vkDestroyDescriptorSetLayout");
    PFN_vkAllocateDescriptorSets alloc_ds =
        (PFN_vkAllocateDescriptorSets)layer_gdpa(device, "vkAllocateDescriptorSets");
    PFN_vkFreeDescriptorSets free_ds =
        (PFN_vkFreeDescriptorSets)layer_gdpa(device, "vkFreeDescriptorSets");
    PFN_vkResetDescriptorPool reset_ds_pool =
        (PFN_vkResetDescriptorPool)layer_gdpa(device, "vkResetDescriptorPool");
    PFN_vkDestroyDescriptorPool destroy_ds_pool =
        (PFN_vkDestroyDescriptorPool)layer_gdpa(device, "vkDestroyDescriptorPool");

    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = (VkCommandPool)(uintptr_t)0xE001,
        .commandBufferCount = 1,
    };
    assert(alloc_cmds(device, &cbai, &cmd) == VK_SUCCESS);

    /* 1. UpdateDescriptorSets & CmdPushDescriptorSet under host OOM chunk >16 descriptors without
     *    passing any raw VK_NULL_HANDLE to the driver. */
    VkDescriptorBufferInfo bufs[20];
    VkDescriptorImageInfo imgs[20];
    VkBufferView texels[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    for (uint32_t i = 0; i < 20; i++) {
        bufs[i] = (VkDescriptorBufferInfo){.buffer = (i & 1) ? (VkBuffer)(uintptr_t)0x7777 : VK_NULL_HANDLE,
                                           .offset = 16, .range = 64};
        imgs[i] = (VkDescriptorImageInfo){.imageView = VK_NULL_HANDLE,
                                          .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    }
    VkWriteDescriptorSet writes[3] = {
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstBinding = 0, .descriptorCount = 20,
         .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .pBufferInfo = bufs},
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstBinding = 1, .descriptorCount = 20,
         .descriptorType = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, .pImageInfo = imgs},
        {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstBinding = 2, .descriptorCount = 2,
         .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER, .pTexelBufferView = texels},
    };
    VkCopyDescriptorSet copy_ds = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .descriptorCount = 1};

    reset_desc_counters();
    fail_allocations = true;
    update_ds(device, 3, writes, 1, &copy_ds);
    fail_allocations = false;
    assert(driver_desc_null_buffers == 0 && driver_desc_null_images == 0 && driver_desc_null_texels == 0);
    assert(driver_desc_total_buffers == 20 && driver_desc_total_images == 20 && driver_desc_total_texels == 2);
    assert(driver_desc_non_general_images == 0 && driver_desc_copy_count == 1);

    reset_desc_counters();
    fail_allocations = true;
    push_ds(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, VK_NULL_HANDLE, 0, 3, writes);
    fail_allocations = false;
    assert(driver_desc_null_buffers == 0 && driver_desc_null_images == 0 && driver_desc_null_texels == 0);
    assert(driver_desc_total_buffers == 20 && driver_desc_total_images == 20 && driver_desc_total_texels == 2);
    assert(driver_desc_non_general_images == 0);

    /* 2. Small descriptor update template (<= 1024 bytes) succeeds under host OOM via stack buffer. */
    VkDescriptorUpdateTemplateEntry small_entries[2] = {
        {.dstBinding = 0, .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
         .offset = offsetof(struct small_template_data, buf), .stride = sizeof(VkDescriptorBufferInfo)},
        {.dstBinding = 1, .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
         .offset = offsetof(struct small_template_data, img), .stride = sizeof(VkDescriptorImageInfo)},
    };
    VkDescriptorUpdateTemplateCreateInfo small_ci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 2,
        .pDescriptorUpdateEntries = small_entries,
    };
    VkDescriptorUpdateTemplate small_tmpl = VK_NULL_HANDLE;
    assert(create_tmpl(device, &small_ci, NULL, &small_tmpl) == VK_SUCCESS);

    struct small_template_data small_data = {
        .buf = {.buffer = VK_NULL_HANDLE, .offset = 8, .range = 32},
        .img = {.imageView = VK_NULL_HANDLE, .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL},
    };
    driver_template_update_calls = driver_template_push_calls = 0;
    driver_template_last_buffer = VK_NULL_HANDLE;
    driver_template_last_image = VK_NULL_HANDLE;
    driver_template_last_layout = VK_IMAGE_LAYOUT_UNDEFINED;
    fail_allocations = true;
    update_tmpl(device, VK_NULL_HANDLE, small_tmpl, &small_data);
    assert(driver_template_update_calls == 1);
    assert(driver_template_last_buffer != VK_NULL_HANDLE);
    assert(driver_template_last_image == driver_created_image_view &&
           driver_template_last_layout == VK_IMAGE_LAYOUT_GENERAL);

    driver_template_last_buffer = VK_NULL_HANDLE;
    driver_template_last_image = VK_NULL_HANDLE;
    driver_template_last_layout = VK_IMAGE_LAYOUT_UNDEFINED;
    push_tmpl(cmd, small_tmpl, VK_NULL_HANDLE, 0, &small_data);
    fail_allocations = false;
    assert(driver_template_push_calls == 1);
    assert(driver_template_last_buffer != VK_NULL_HANDLE);
    assert(driver_template_last_image == driver_created_image_view &&
           driver_template_last_layout == VK_IMAGE_LAYOUT_GENERAL);
    assert(end_cmd(cmd) == VK_SUCCESS);

    /* 3. Large descriptor update template (> 1024 bytes) under host OOM:
     *    - UpdateDescriptorSetWithTemplate falls back to chunked UpdateDescriptorSets with zero nulls
     *      and preserves all entries (buffers >16, images, texels, inline uniform block).
     *    - CmdPushDescriptorSetWithTemplate never forwards raw nulls and marks EndCommandBuffer OOM. */
    struct large_template_data {
        uint8_t pad[1024];
        VkDescriptorBufferInfo bufs[20];
        VkDescriptorImageInfo imgs[2];
        VkBufferView texel;
        uint8_t inline_ub[16];
    };
    VkDescriptorUpdateTemplateEntry large_entries[4] = {
        {.dstBinding = 0, .descriptorCount = 20, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
         .offset = offsetof(struct large_template_data, bufs), .stride = sizeof(VkDescriptorBufferInfo)},
        {.dstBinding = 1, .descriptorCount = 2, .descriptorType = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
         .offset = offsetof(struct large_template_data, imgs), .stride = sizeof(VkDescriptorImageInfo)},
        {.dstBinding = 2, .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER,
         .offset = offsetof(struct large_template_data, texel), .stride = sizeof(VkBufferView)},
        {.dstBinding = 3, .descriptorCount = 16, .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK,
         .offset = offsetof(struct large_template_data, inline_ub), .stride = 1},
    };
    VkDescriptorUpdateTemplateCreateInfo large_ci = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 4,
        .pDescriptorUpdateEntries = large_entries,
    };
    VkDescriptorUpdateTemplate large_tmpl = VK_NULL_HANDLE;
    assert(create_tmpl(device, &large_ci, NULL, &large_tmpl) == VK_SUCCESS);

    struct large_template_data *large_data = calloc(1, sizeof(*large_data));
    assert(large_data);
    for (uint32_t i = 0; i < 20; i++) {
        large_data->bufs[i] = (VkDescriptorBufferInfo){
            .buffer = (i & 1) ? (VkBuffer)(uintptr_t)0x8888 : VK_NULL_HANDLE,
            .offset = 0,
            .range = 64,
        };
    }
    large_data->imgs[0] = (VkDescriptorImageInfo){.imageView = VK_NULL_HANDLE,
                                                  .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    large_data->imgs[1] = (VkDescriptorImageInfo){.imageView = VK_NULL_HANDLE,
                                                  .imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    large_data->texel = VK_NULL_HANDLE;

    reset_desc_counters();
    driver_template_update_calls = driver_template_push_calls = 0;
    fail_allocations = true;
    update_tmpl(device, VK_NULL_HANDLE, large_tmpl, large_data);
    push_tmpl(cmd, large_tmpl, VK_NULL_HANDLE, 0, large_data);
    fail_allocations = false;
    assert(driver_template_update_calls == 0 && driver_template_push_calls == 0);
    assert(driver_desc_null_buffers == 0 && driver_desc_null_images == 0 && driver_desc_null_texels == 0);
    assert(driver_desc_total_buffers == 20 && driver_desc_total_images == 2 && driver_desc_total_texels == 1);
    assert(driver_desc_non_general_images == 0 && driver_desc_inline_ub_bytes == 16);
    assert(end_cmd(cmd) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(end_cmd(cmd) == VK_SUCCESS);

    free(large_data);

    /* 4. CmdPushDescriptorSet >256 null descriptors under OOM skips write and marks EndCommandBuffer OOM. */
    VkDescriptorBufferInfo bufs260[260];
    for (uint32_t i = 0; i < 260; i++) {
        bufs260[i] = (VkDescriptorBufferInfo){.buffer = (i & 1) ? (VkBuffer)(uintptr_t)0x9999 : VK_NULL_HANDLE,
                                              .offset = 0, .range = 64};
    }
    VkWriteDescriptorSet write257 = {
        .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
        .dstBinding = 0,
        .descriptorCount = 257,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .pBufferInfo = bufs260,
    };
    reset_desc_counters();
    driver_cmd_push_descriptor_set_calls = 0;
    fail_allocations = true;
    push_ds(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, VK_NULL_HANDLE, 0, 1, &write257);
    fail_allocations = false;
    assert(driver_cmd_push_descriptor_set_calls == 0);
    assert(driver_desc_total_buffers == 0 && driver_desc_null_buffers == 0);
    assert(end_cmd(cmd) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(end_cmd(cmd) == VK_SUCCESS);

    /* 5. Single-binding 257-descriptor UpdateDescriptorSets & UpdateDescriptorSetWithTemplate under OOM
     *    emit exact chunks (binding=0, elem=0, count=256) and (binding=0, elem=256, count=1) with 0 raw nulls. */
    VkDescriptorPool pool = (VkDescriptorPool)(uintptr_t)0xD100;
    VkDescriptorSetLayoutBinding b257 = {
        .binding = 0,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .descriptorCount = 257,
        .stageFlags = VK_SHADER_STAGE_ALL,
    };
    VkDescriptorSetLayoutCreateInfo lci257 = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = 1,
        .pBindings = &b257,
    };
    VkDescriptorSetLayout layout257 = VK_NULL_HANDLE;
    assert(create_ds_layout(device, &lci257, NULL, &layout257) == VK_SUCCESS);
    VkDescriptorSetAllocateInfo dsai257 = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = pool,
        .descriptorSetCount = 1,
        .pSetLayouts = &layout257,
    };
    VkDescriptorSet set257 = VK_NULL_HANDLE;
    assert(alloc_ds(device, &dsai257, &set257) == VK_SUCCESS);

    VkDescriptorUpdateTemplateEntry entry257 = {
        .dstBinding = 0,
        .dstArrayElement = 0,
        .descriptorCount = 257,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .offset = 0,
        .stride = sizeof(VkDescriptorBufferInfo),
    };
    VkDescriptorUpdateTemplateCreateInfo tmpl_ci257 = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 1,
        .pDescriptorUpdateEntries = &entry257,
        .templateType = VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET,
        .descriptorSetLayout = layout257,
    };
    VkDescriptorUpdateTemplate tmpl257 = VK_NULL_HANDLE;
    assert(create_tmpl(device, &tmpl_ci257, NULL, &tmpl257) == VK_SUCCESS);

    write257.dstSet = set257;
    reset_desc_counters();
    fail_allocations = true;
    update_ds(device, 1, &write257, 0, NULL);
    fail_allocations = false;
    assert(driver_desc_total_buffers == 257 && driver_desc_null_buffers == 0);
    assert(driver_write_trace_count == 2);
    assert(driver_write_traces[0].dst_binding == 0 && driver_write_traces[0].dst_array_element == 0 &&
           driver_write_traces[0].descriptor_count == 256);
    assert(driver_write_traces[1].dst_binding == 0 && driver_write_traces[1].dst_array_element == 256 &&
           driver_write_traces[1].descriptor_count == 1);

    reset_desc_counters();
    driver_template_update_calls = 0;
    fail_allocations = true;
    update_tmpl(device, set257, tmpl257, bufs260);
    fail_allocations = false;
    assert(driver_template_update_calls == 0);
    assert(driver_desc_total_buffers == 257 && driver_desc_null_buffers == 0);
    assert(driver_write_trace_count == 2);
    assert(driver_write_traces[0].dst_binding == 0 && driver_write_traces[0].dst_array_element == 0 &&
           driver_write_traces[0].descriptor_count == 256);
    assert(driver_write_traces[1].dst_binding == 0 && driver_write_traces[1].dst_array_element == 256 &&
           driver_write_traces[1].descriptor_count == 1);

    destroy_tmpl(device, tmpl257, NULL);
    assert(free_ds(device, pool, 1, &set257) == VK_SUCCESS);
    destroy_ds_layout(device, layout257, NULL);

    /* 6. Multi-binding consecutive rollover under OOM: binding 0 (200) + binding 1 (100), 260-descriptor write
     *    emits (0, 0, 200) then (1, 0, 60) with 0 raw nulls for UpdateDescriptorSets & UpdateDescriptorSetWithTemplate. */
    VkDescriptorSetLayoutBinding b_roll[2] = {
        {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .descriptorCount = 200, .stageFlags = VK_SHADER_STAGE_ALL},
        {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .descriptorCount = 100, .stageFlags = VK_SHADER_STAGE_ALL},
    };
    VkDescriptorSetLayoutCreateInfo lci_roll = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = 2,
        .pBindings = b_roll,
    };
    VkDescriptorSetLayout layout_roll = VK_NULL_HANDLE;
    assert(create_ds_layout(device, &lci_roll, NULL, &layout_roll) == VK_SUCCESS);
    VkDescriptorSetAllocateInfo dsai_roll = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = pool,
        .descriptorSetCount = 1,
        .pSetLayouts = &layout_roll,
    };
    VkDescriptorSet set_roll = VK_NULL_HANDLE;
    assert(alloc_ds(device, &dsai_roll, &set_roll) == VK_SUCCESS);

    VkDescriptorUpdateTemplateEntry entry_roll = {
        .dstBinding = 0,
        .dstArrayElement = 0,
        .descriptorCount = 260,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .offset = 0,
        .stride = sizeof(VkDescriptorBufferInfo),
    };
    VkDescriptorUpdateTemplateCreateInfo tmpl_ci_roll = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_UPDATE_TEMPLATE_CREATE_INFO,
        .descriptorUpdateEntryCount = 1,
        .pDescriptorUpdateEntries = &entry_roll,
        .templateType = VK_DESCRIPTOR_UPDATE_TEMPLATE_TYPE_DESCRIPTOR_SET,
        .descriptorSetLayout = layout_roll,
    };
    VkDescriptorUpdateTemplate tmpl_roll = VK_NULL_HANDLE;
    assert(create_tmpl(device, &tmpl_ci_roll, NULL, &tmpl_roll) == VK_SUCCESS);

    VkWriteDescriptorSet write_roll = {
        .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
        .dstSet = set_roll,
        .dstBinding = 0,
        .dstArrayElement = 0,
        .descriptorCount = 260,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .pBufferInfo = bufs260,
    };
    reset_desc_counters();
    fail_allocations = true;
    update_ds(device, 1, &write_roll, 0, NULL);
    fail_allocations = false;
    assert(driver_desc_total_buffers == 260 && driver_desc_null_buffers == 0);
    assert(driver_write_trace_count == 2);
    assert(driver_write_traces[0].dst_binding == 0 && driver_write_traces[0].dst_array_element == 0 &&
           driver_write_traces[0].descriptor_count == 200);
    assert(driver_write_traces[1].dst_binding == 1 && driver_write_traces[1].dst_array_element == 0 &&
           driver_write_traces[1].descriptor_count == 60);

    reset_desc_counters();
    driver_template_update_calls = 0;
    fail_allocations = true;
    update_tmpl(device, set_roll, tmpl_roll, bufs260);
    fail_allocations = false;
    assert(driver_template_update_calls == 0);
    assert(driver_desc_total_buffers == 260 && driver_desc_null_buffers == 0);
    assert(driver_write_trace_count == 2);
    assert(driver_write_traces[0].dst_binding == 0 && driver_write_traces[0].dst_array_element == 0 &&
           driver_write_traces[0].descriptor_count == 200);
    assert(driver_write_traces[1].dst_binding == 1 && driver_write_traces[1].dst_array_element == 0 &&
           driver_write_traces[1].descriptor_count == 60);

    destroy_tmpl(device, tmpl_roll, NULL);
    assert(reset_ds_pool(device, pool, 0) == VK_SUCCESS);
    destroy_ds_layout(device, layout_roll, NULL);

    /* 7. Variable descriptor count binding + AllocateDescriptorSets OOM pre-reservation. */
    VkDescriptorSetLayoutBinding b_var[2] = {
        {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .descriptorCount = 10, .stageFlags = VK_SHADER_STAGE_ALL},
        {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, .descriptorCount = 300, .stageFlags = VK_SHADER_STAGE_ALL},
    };
    VkDescriptorBindingFlags var_flags[2] = {0, VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT};
    VkDescriptorSetLayoutBindingFlagsCreateInfo lbf = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO,
        .bindingCount = 2,
        .pBindingFlags = var_flags,
    };
    VkDescriptorSetLayoutCreateInfo lci_var = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .pNext = &lbf,
        .bindingCount = 2,
        .pBindings = b_var,
    };
    VkDescriptorSetLayout layout_var = VK_NULL_HANDLE;
    assert(create_ds_layout(device, &lci_var, NULL, &layout_var) == VK_SUCCESS);

    uint32_t var_count = 5;
    VkDescriptorSetVariableDescriptorCountAllocateInfo var_ai = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO,
        .descriptorSetCount = 1,
        .pDescriptorCounts = &var_count,
    };
    VkDescriptorSetAllocateInfo dsai_var = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .pNext = &var_ai,
        .descriptorPool = pool,
        .descriptorSetCount = 1,
        .pSetLayouts = &layout_var,
    };
    VkDescriptorSet set_var = VK_NULL_HANDLE;
    assert(alloc_ds(device, &dsai_var, &set_var) == VK_SUCCESS);

    VkWriteDescriptorSet write_var = {
        .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
        .dstSet = set_var,
        .dstBinding = 0,
        .dstArrayElement = 0,
        .descriptorCount = 18,
        .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
        .pBufferInfo = bufs260,
    };
    reset_desc_counters();
    fail_allocations = true;
    update_ds(device, 1, &write_var, 0, NULL);
    fail_allocations = false;
    assert(driver_desc_total_buffers == 15 && driver_desc_null_buffers == 0);
    assert(driver_write_trace_count == 2);
    assert(driver_write_traces[0].dst_binding == 0 && driver_write_traces[0].dst_array_element == 0 &&
           driver_write_traces[0].descriptor_count == 10);
    assert(driver_write_traces[1].dst_binding == 1 && driver_write_traces[1].dst_array_element == 0 &&
           driver_write_traces[1].descriptor_count == 5);

    /* Omitting VkDescriptorSetVariableDescriptorCountAllocateInfo gives the variable-count binding size 0. */
    VkDescriptorSetAllocateInfo dsai_var_omitted = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = pool,
        .descriptorSetCount = 1,
        .pSetLayouts = &layout_var,
    };
    VkDescriptorSet set_var_omitted = VK_NULL_HANDLE;
    assert(alloc_ds(device, &dsai_var_omitted, &set_var_omitted) == VK_SUCCESS);

    VkWriteDescriptorSet write_var_omitted = write_var;
    write_var_omitted.dstSet = set_var_omitted;
    reset_desc_counters();
    fail_allocations = true;
    update_ds(device, 1, &write_var_omitted, 0, NULL);
    fail_allocations = false;
    assert(driver_desc_total_buffers == 10 && driver_desc_null_buffers == 0);
    assert(driver_write_trace_count == 1);
    assert(driver_write_traces[0].dst_binding == 0 && driver_write_traces[0].dst_array_element == 0 &&
           driver_write_traces[0].descriptor_count == 10);

    VkDescriptorSet oom_set = (VkDescriptorSet)(uintptr_t)0xdead;
    driver_alloc_ds_calls = driver_free_ds_calls = 0;
    fail_allocations = true;
    assert(alloc_ds(device, &dsai_var, &oom_set) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_allocations = false;
    assert(oom_set == VK_NULL_HANDLE && driver_alloc_ds_calls == 0 && driver_free_ds_calls == 0);

    destroy_ds_pool(device, pool, NULL);
    destroy_ds_layout(device, layout_var, NULL);

    destroy_tmpl(device, large_tmpl, NULL);
    destroy_tmpl(device, small_tmpl, NULL);
    destroy_device(device);
}

static void test_bc_bind_and_map_oom(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.textureCompressionBC = VK_TRUE};
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);

    PFN_vkCreateBuffer create_buf = (PFN_vkCreateBuffer)layer_gdpa(device, "vkCreateBuffer");
    PFN_vkDestroyBuffer destroy_buf = (PFN_vkDestroyBuffer)layer_gdpa(device, "vkDestroyBuffer");
    PFN_vkAllocateMemory alloc_mem = (PFN_vkAllocateMemory)layer_gdpa(device, "vkAllocateMemory");
    PFN_vkFreeMemory free_mem = (PFN_vkFreeMemory)layer_gdpa(device, "vkFreeMemory");
    PFN_vkBindBufferMemory bind_buf = (PFN_vkBindBufferMemory)layer_gdpa(device, "vkBindBufferMemory");
    PFN_vkBindBufferMemory2 bind_buf2 = (PFN_vkBindBufferMemory2)layer_gdpa(device, "vkBindBufferMemory2");
    PFN_vkMapMemory map_mem = (PFN_vkMapMemory)layer_gdpa(device, "vkMapMemory");
    PFN_vkMapMemory2 map_mem2 = (PFN_vkMapMemory2)layer_gdpa(device, "vkMapMemory2");
    PFN_vkUnmapMemory unmap_mem = (PFN_vkUnmapMemory)layer_gdpa(device, "vkUnmapMemory");
    PFN_vkUnmapMemory2 unmap_mem2 = (PFN_vkUnmapMemory2)layer_gdpa(device, "vkUnmapMemory2");

    VkBuffer bufs[50];
    VkDeviceMemory mems[50];
    VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = 64};
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = 64};
    for (uint32_t i = 0; i < 50; i++) {
        assert(create_buf(device, &bci, NULL, &bufs[i]) == VK_SUCCESS);
        assert(alloc_mem(device, &mai, NULL, &mems[i]) == VK_SUCCESS);
    }

    /* 1. BindBufferMemory bound_buffer calloc OOM does not call driver. */
    driver_bind_buffer_calls = 0;
    failed_allocations = 0;
    fail_allocations = true;
    assert(bind_buf(device, bufs[0], mems[0], 0) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_allocations = false;
    assert(failed_allocations == 1 && driver_bind_buffer_calls == 0);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == NULL);

    /* 2. Fill dev->buffers to 48 entries (capacity 64), then fail map_grow on 49th BindBufferMemory. */
    for (uint32_t i = 0; i < 48; i++)
        assert(bind_buf(device, bufs[i], mems[i], 0) == VK_SUCCESS);
    assert(dev->buffers.count == 48 && dev->buffers.capacity == 64);
    void *prior0 = map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]);
    assert(prior0 != NULL);

    driver_bind_buffer_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 1; /* allow bound_buffer calloc, fail map_grow keys calloc */
    assert(bind_buf(device, bufs[48], mems[48], 0) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && driver_bind_buffer_calls == 0);
    assert(dev->buffers.count == 48 && dev->buffers.capacity == 64);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[48]) == NULL);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == prior0);

    /* 3. BindBufferMemory2: entries calloc OOM, bound_buffer calloc OOM, and map_grow OOM. */
    VkBindBufferMemoryInfo infos17[17];
    for (uint32_t i = 0; i < 17; i++) {
        infos17[i] = (VkBindBufferMemoryInfo){
            .sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO,
            .buffer = bufs[i],
            .memory = mems[i],
            .memoryOffset = 0,
        };
    }
    driver_bind_buffer2_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 0;
    assert(bind_buf2(device, 17, infos17) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && driver_bind_buffer2_calls == 0);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == prior0);

    VkBindBufferMemoryInfo infos2[2] = {
        {.sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO, .buffer = bufs[0], .memory = mems[48], .memoryOffset = 16},
        {.sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO, .buffer = bufs[48], .memory = mems[48], .memoryOffset = 0},
    };
    driver_bind_buffer2_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 1; /* first bound_buffer succeeds, second fails */
    assert(bind_buf2(device, 2, infos2) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && driver_bind_buffer2_calls == 0);
    assert(dev->buffers.count == 48 && map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == prior0);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[48]) == NULL);

    /* Drop bufs[47] so dev->buffers has 47 entries; batch of 3 inserts #48 and hits map_grow on #49. */
    destroy_buf(device, bufs[47], NULL);
    assert(create_buf(device, &bci, NULL, &bufs[47]) == VK_SUCCESS);
    assert(dev->buffers.count == 47 && dev->buffers.capacity == 64);

    VkBindBufferMemoryInfo infos3[3] = {
        {.sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO, .buffer = bufs[0], .memory = mems[48], .memoryOffset = 16},
        {.sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO, .buffer = bufs[47], .memory = mems[47], .memoryOffset = 0},
        {.sType = VK_STRUCTURE_TYPE_BIND_BUFFER_MEMORY_INFO, .buffer = bufs[48], .memory = mems[48], .memoryOffset = 0},
    };
    driver_bind_buffer2_calls = 0;
    failed_allocations = 0;
    fail_after_allocations = 3; /* 3 bound_buffer callocs succeed, map_grow fails */
    assert(bind_buf2(device, 3, infos3) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && driver_bind_buffer2_calls == 0);
    assert(dev->buffers.count == 47 && dev->buffers.capacity == 64);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == prior0);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[47]) == NULL);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[48]) == NULL);

    /* 4. Driver BindBufferMemory & BindBufferMemory2 failure rolls back new entries and preserves prior entries. */
    mock_bind_buffer_result = VK_ERROR_OUT_OF_DEVICE_MEMORY;
    driver_bind_buffer_calls = 0;
    assert(bind_buf(device, bufs[48], mems[48], 0) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(driver_bind_buffer_calls == 1 && dev->buffers.count == 47);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[48]) == NULL);
    assert(bind_buf(device, bufs[0], mems[48], 16) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    assert(driver_bind_buffer_calls == 2 && dev->buffers.count == 47);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == prior0);

    driver_bind_buffer2_calls = 0;
    assert(bind_buf2(device, 3, infos3) == VK_ERROR_OUT_OF_DEVICE_MEMORY);
    mock_bind_buffer_result = VK_SUCCESS;
    assert(driver_bind_buffer2_calls == 1 && dev->buffers.count == 47);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[0]) == prior0);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[47]) == NULL);
    assert(map_get(&dev->buffers, (uint64_t)(uintptr_t)bufs[48]) == NULL);

    /* 5. MapMemory & MapMemory2 pre-reserve dev->memories before calling the driver:
     *    - driver failure removes the NULL reservation so a subsequent MapMemory succeeds cleanly;
     *    - map_grow OOM does not call driver MapMemory/MapMemory2 or UnmapMemory/UnmapMemory2, sets *data = NULL,
     *      and returns VK_ERROR_OUT_OF_HOST_MEMORY. */
    void *mapped = NULL;
    for (uint32_t i = 0; i < 47; i++)
        assert(map_mem(device, mems[i], 0, 64, 0, &mapped) == VK_SUCCESS);
    assert(dev->memories.count == 47 && dev->memories.capacity == 64);

    mock_map_memory_result = VK_ERROR_MEMORY_MAP_FAILED;
    driver_map_memory_calls = 0;
    assert(map_mem(device, mems[47], 0, 64, 0, &mapped) == VK_ERROR_MEMORY_MAP_FAILED);
    mock_map_memory_result = VK_SUCCESS;
    assert(driver_map_memory_calls == 1);
    assert(dev->memories.count == 47 && dev->memories.capacity == 64);
    assert(map_get(&dev->memories, (uint64_t)(uintptr_t)mems[47]) == NULL);

    assert(map_mem(device, mems[47], 0, 64, 0, &mapped) == VK_SUCCESS && mapped != NULL);
    assert(dev->memories.count == 48 && dev->memories.capacity == 64);

    mapped = (void *)(uintptr_t)0xdeadbeef;
    driver_map_memory_calls = driver_unmap_memory_calls = 0;
    failed_allocations = 0;
    fail_allocations = true;
    assert(map_mem(device, mems[48], 0, 64, 0, &mapped) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_allocations = false;
    assert(failed_allocations >= 1 && driver_map_memory_calls == 0 && driver_unmap_memory_calls == 0);
    assert(mapped == NULL && dev->memories.count == 48 && dev->memories.capacity == 64);
    assert(map_get(&dev->memories, (uint64_t)(uintptr_t)mems[48]) == NULL);
    assert(map_get(&dev->memories, (uint64_t)(uintptr_t)mems[0]) != NULL);

    VkMemoryMapInfo map2_info = {.sType = VK_STRUCTURE_TYPE_MEMORY_MAP_INFO, .memory = mems[48], .offset = 0, .size = 64};
    mapped = (void *)(uintptr_t)0xdeadbeef;
    driver_map_memory2_calls = driver_unmap_memory_calls = driver_unmap_memory2_calls = 0;
    failed_allocations = 0;
    fail_allocations = true;
    assert(map_mem2(device, &map2_info, &mapped) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_allocations = false;
    assert(failed_allocations >= 1 && driver_map_memory2_calls == 0);
    assert(driver_unmap_memory2_calls == 0 && driver_unmap_memory_calls == 0);
    assert(mapped == NULL && dev->memories.count == 48 && dev->memories.capacity == 64);
    assert(map_get(&dev->memories, (uint64_t)(uintptr_t)mems[48]) == NULL);

    assert(map_mem2(device, &map2_info, &mapped) == VK_SUCCESS && mapped != NULL);
    VkMemoryUnmapInfo unmap2_info = {.sType = VK_STRUCTURE_TYPE_MEMORY_UNMAP_INFO, .memory = mems[48]};
    assert(unmap_mem2(device, &unmap2_info) == VK_SUCCESS);

    for (uint32_t i = 0; i < 48; i++)
        unmap_mem(device, mems[i]);
    for (uint32_t i = 0; i < 50; i++) {
        destroy_buf(device, bufs[i], NULL);
        free_mem(device, mems[i], NULL);
    }
    destroy_device(device);
}

static void test_pipeline_create_flags2(void)
{
    const char *req_exts[] = {VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME};
    VkDevice device;
    assert(create_device_with_extensions((VkPhysicalDevice)&mock_lacking, NULL, NULL, req_exts, 1, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);

    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");
    PFN_vkBeginCommandBuffer begin_cmd = (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    PFN_vkCmdBindPipeline bind_pipe = (PFN_vkCmdBindPipeline)layer_gdpa(device, "vkCmdBindPipeline");
    PFN_vkCmdSetDepthCompareOp set_op = (PFN_vkCmdSetDepthCompareOp)layer_gdpa(device, "vkCmdSetDepthCompareOp");

    VkVertexInputBindingDivisorDescriptionEXT div_desc = {.binding = 0, .divisor = 4};
    VkPipelineVertexInputDivisorStateCreateInfoEXT div_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT,
        .vertexBindingDivisorCount = 1,
        .pVertexBindingDivisors = &div_desc,
    };
    VkVertexInputAttributeDescription attrs[2] = {
        {0, 0, VK_FORMAT_R32G32_SFLOAT, 0},
        {1, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 8},
    };
    VkPipelineVertexInputStateCreateInfo vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
        .vertexAttributeDescriptionCount = 2,
        .pVertexAttributeDescriptions = attrs,
    };
    VkPipelineDepthStencilStateCreateInfo depth_off = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO,
        .depthTestEnable = VK_FALSE,
        .depthCompareOp = VK_COMPARE_OP_NEVER,
    };
    VkDynamicState dyn_op = VK_DYNAMIC_STATE_DEPTH_COMPARE_OP;
    VkPipelineDynamicStateCreateInfo dyn_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
        .dynamicStateCount = 1,
        .pDynamicStates = &dyn_op,
    };

    VkShaderModuleCreateInfo vert_ci_f2 = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_loc01_words),
        .pCode = vert_loc01_words,
    };
    VkPipelineShaderStageCreateInfo vert_stage_f2 = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &vert_ci_f2,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .pName = "main",
    };

    /* 1. Legacy LIBRARY_BIT overridden by VkPipelineCreateFlags2CreateInfo.flags = 0 is treated as executable. */
    VkPipelineCreateFlags2CreateInfo flags2_exec = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
        .flags = 0,
    };
    VkGraphicsPipelineCreateInfo exec_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &flags2_exec,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &vert_stage_f2,
        .pVertexInputState = &vi,
        .pDepthStencilState = &depth_off,
        .pDynamicState = &dyn_state,
    };
    VkPipeline exec_pipe = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_info, NULL, &exec_pipe) == VK_SUCCESS);
    assert(!driver_saw_pipeline_divisor);
    assert(driver_pipeline_attrib_count == 2 &&
           driver_pipeline_attribs[1].format == VK_FORMAT_A2B10G10R10_SNORM_PACK32);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)exec_pipe) != NULL);
    assert(map_get(&dev->pipeline_libraries, (uint64_t)(uintptr_t)exec_pipe) == NULL);

    VkCommandBuffer cmd = (VkCommandBuffer)&mock_command_buffer;
    VkCommandBufferBeginInfo binfo = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    driver_depth_op = VK_COMPARE_OP_LESS;
    bind_pipe(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, exec_pipe);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);
    set_op(cmd, VK_COMPARE_OP_LESS);
    assert(driver_depth_op == VK_COMPARE_OP_ALWAYS);

    /* 2. Legacy flags = 0 with VkPipelineCreateFlags2CreateInfo.flags = LIBRARY_BIT_KHR is treated as a library. */
    VkGraphicsPipelineLibraryCreateInfoEXT frag_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT,
    };
    VkPipelineCreateFlags2CreateInfo flags2_lib = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
        .pNext = &frag_gpl,
        .flags = VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR,
    };
    VkGraphicsPipelineCreateInfo frag_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &flags2_lib,
        .flags = 0,
        .pVertexInputState = &vi,
        .pDepthStencilState = &depth_off,
        .pDynamicState = &dyn_state,
    };
    VkPipeline frag_lib2 = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &frag_lib_info, NULL, &frag_lib2) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);
    assert(driver_pipeline_attrib_count == 2 &&
           driver_pipeline_attribs[1].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)frag_lib2) == NULL);
    assert(map_get(&dev->pipeline_libraries, (uint64_t)(uintptr_t)frag_lib2) == NULL);

    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    driver_depth_op_calls = 0;
    bind_pipe(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, frag_lib2);
    assert(driver_depth_op_calls == 0);

    /* VI library via VkPipelineCreateFlags2CreateInfo is recorded in pipeline_libraries and skipped by depth_pipeline_record. */
    VkGraphicsPipelineLibraryCreateInfoEXT vi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    flags2_lib.pNext = &vi_gpl;
    VkGraphicsPipelineCreateInfo vi_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &flags2_lib,
        .flags = 0,
        .pDepthStencilState = &depth_off,
        .pDynamicState = &dyn_state,
    };
    VkPipeline vi_lib2 = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_lib_info, NULL, &vi_lib2) == VK_SUCCESS);
    assert(map_get(&dev->pipeline_libraries, (uint64_t)(uintptr_t)vi_lib2) != NULL);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)vi_lib2) == NULL);

    VkPipelineLibraryCreateInfoKHR link_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 1,
        .pLibraries = &vi_lib2,
    };
    VkGraphicsPipelineCreateInfo linked_exec_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_vi,
        .pVertexInputState = &vi,
    };
    VkPipeline linked_exec = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &linked_exec_info, NULL, &linked_exec) == VK_SUCCESS);
    assert(driver_saw_pipeline_divisor);

    destroy_pipe(device, linked_exec, NULL);
    destroy_pipe(device, vi_lib2, NULL);
    destroy_pipe(device, frag_lib2, NULL);
    destroy_pipe(device, exec_pipe, NULL);
    destroy_device(device);
}

static void test_depth_pipeline_record_oom(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);

    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    VkGraphicsPipelineCreateInfo exec_info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    VkPipeline existing[48];
    for (uint32_t i = 0; i < 47; i++)
        assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_info, NULL, &existing[i]) == VK_SUCCESS);
    assert(dev->depth_pipelines.count == 47 && dev->depth_pipelines.capacity == 64);

    /* Batch of 2: #48 fits in capacity 64, #49 hits map_grow OOM and unwinds both created pipelines. */
    VkGraphicsPipelineCreateInfo batch[2] = {exec_info, exec_info};
    VkPipeline batch_pipes[2] = {(VkPipeline)(uintptr_t)1, (VkPipeline)(uintptr_t)2};
    driver_destroyed_pipeline_count = 0;
    failed_allocations = 0;
    fail_after_allocations = 2; /* allow copies + rewrites, fail depth_pipelines map_grow calloc */
    VkResult res = create_gfx(device, VK_NULL_HANDLE, 2, batch, NULL, batch_pipes);
    fail_after_allocations = -1;
    assert(res == VK_ERROR_OUT_OF_HOST_MEMORY && failed_allocations == 1);
    assert(batch_pipes[0] == VK_NULL_HANDLE && batch_pipes[1] == VK_NULL_HANDLE);
    assert(driver_destroyed_pipeline_count == 2);
    assert(dev->depth_pipelines.count == 47 && dev->depth_pipelines.capacity == 64);
    for (uint32_t i = 0; i < 47; i++)
        assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)existing[i]) != NULL);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)driver_destroyed_pipelines[0]) == NULL);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)driver_destroyed_pipelines[1]) == NULL);

    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_info, NULL, &existing[47]) == VK_SUCCESS);
    assert(dev->depth_pipelines.count == 48 && dev->depth_pipelines.capacity == 64);

    /* Single executable pipeline at capacity threshold fails cleanly; untracked library still succeeds. */
    VkPipeline oom_pipe = (VkPipeline)(uintptr_t)1;
    driver_destroyed_pipeline_count = 0;
    failed_allocations = 0;
    fail_after_allocations = 2;
    res = create_gfx(device, VK_NULL_HANDLE, 1, &exec_info, NULL, &oom_pipe);
    fail_after_allocations = -1;
    assert(res == VK_ERROR_OUT_OF_HOST_MEMORY && failed_allocations == 1);
    assert(oom_pipe == VK_NULL_HANDLE && driver_destroyed_pipeline_count == 1);
    assert(dev->depth_pipelines.count == 48);

    VkGraphicsPipelineCreateInfo lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    VkPipeline lib_pipe = VK_NULL_HANDLE;
    failed_allocations = 0;
    fail_after_allocations = 2; /* allow copies + rewrites, fail any extra heap alloc */
    res = create_gfx(device, VK_NULL_HANDLE, 1, &lib_info, NULL, &lib_pipe);
    fail_after_allocations = -1;
    assert(res == VK_SUCCESS && failed_allocations == 0 && lib_pipe != VK_NULL_HANDLE);
    assert(dev->depth_pipelines.count == 48);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)lib_pipe) == NULL);

    destroy_pipe(device, lib_pipe, NULL);
    for (uint32_t i = 0; i < 48; i++)
        destroy_pipe(device, existing[i], NULL);
    destroy_device(device);
}

static void test_depth_states_oom_gap_depth_op_only(void)
{
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_capable, NULL, NULL, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);
    assert(dev->emulated == (GAP_DEPTH_OP | GAP_EMPTY_PASS));

    PFN_vkAllocateCommandBuffers alloc_cmds =
        (PFN_vkAllocateCommandBuffers)layer_gdpa(device, "vkAllocateCommandBuffers");
    PFN_vkFreeCommandBuffers free_cmds =
        (PFN_vkFreeCommandBuffers)layer_gdpa(device, "vkFreeCommandBuffers");
    PFN_vkBeginCommandBuffer begin_cmd =
        (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer end_cmd =
        (PFN_vkEndCommandBuffer)layer_gdpa(device, "vkEndCommandBuffer");
    PFN_vkResetCommandBuffer reset_cmd =
        (PFN_vkResetCommandBuffer)layer_gdpa(device, "vkResetCommandBuffer");
    PFN_vkResetCommandPool reset_pool =
        (PFN_vkResetCommandPool)layer_gdpa(device, "vkResetCommandPool");
    PFN_vkCmdSetDepthCompareOp set_op =
        (PFN_vkCmdSetDepthCompareOp)layer_gdpa(device, "vkCmdSetDepthCompareOp");
    PFN_vkCmdSetDepthTestEnable set_test =
        (PFN_vkCmdSetDepthTestEnable)layer_gdpa(device, "vkCmdSetDepthTestEnable");
    PFN_vkCmdBindPipeline bind_pipe =
        (PFN_vkCmdBindPipeline)layer_gdpa(device, "vkCmdBindPipeline");

    assert((PFN_vkVoidFunction)alloc_cmds != (PFN_vkVoidFunction)mock_allocate_command_buffers);
    assert((PFN_vkVoidFunction)end_cmd != (PFN_vkVoidFunction)mock_end_command_buffer);
    assert((PFN_vkVoidFunction)begin_cmd != (PFN_vkVoidFunction)mock_begin_command_buffer);
    assert((PFN_vkVoidFunction)reset_cmd != (PFN_vkVoidFunction)mock_reset_command_buffer);
    assert((PFN_vkVoidFunction)reset_pool != (PFN_vkVoidFunction)mock_reset_command_pool);

    VkCommandPool pool_a = (VkCommandPool)(uintptr_t)0xF001;
    VkCommandPool pool_b = (VkCommandPool)(uintptr_t)0xF002;
    VkCommandBuffer cmds[51];
    VkCommandBufferAllocateInfo ai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool_a,
        .commandBufferCount = 50,
    };
    assert(alloc_cmds(device, &ai, cmds) == VK_SUCCESS);
    ai.commandPool = pool_b;
    ai.commandBufferCount = 1;
    assert(alloc_cmds(device, &ai, &cmds[50]) == VK_SUCCESS);

    for (uint32_t i = 0; i < 48; i++)
        set_op(cmds[i], VK_COMPARE_OP_LESS);
    assert(dev->depth_states.count == 48 && dev->depth_states.capacity == 64);

    fail_allocations = true;
    set_op(cmds[48], VK_COMPARE_OP_GREATER);
    set_test(cmds[49], VK_TRUE);
    bind_pipe(cmds[50], VK_PIPELINE_BIND_POINT_GRAPHICS, (VkPipeline)(uintptr_t)0x2001);
    fail_allocations = false;
    assert(dev->depth_states.count == 48 && dev->depth_states.capacity == 64);

    assert(end_cmd(cmds[0]) == VK_SUCCESS);
    assert(end_cmd(cmds[48]) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(end_cmd(cmds[49]) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(end_cmd(cmds[50]) == VK_ERROR_OUT_OF_HOST_MEMORY);

    VkCommandBufferBeginInfo binfo = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    assert(begin_cmd(cmds[48], &binfo) == VK_SUCCESS);
    assert(end_cmd(cmds[48]) == VK_SUCCESS);

    fail_allocations = true;
    set_op(cmds[49], VK_COMPARE_OP_NEVER);
    set_op(cmds[50], VK_COMPARE_OP_NEVER);
    fail_allocations = false;
    assert(reset_cmd(cmds[49], 0) == VK_SUCCESS);
    assert(end_cmd(cmds[49]) == VK_SUCCESS);
    assert(reset_pool(device, pool_b, 0) == VK_SUCCESS);
    assert(end_cmd(cmds[50]) == VK_SUCCESS);

    free_cmds(device, pool_a, 50, cmds);
    free_cmds(device, pool_b, 1, &cmds[50]);
    destroy_device(device);
}

static void test_bc_staging_oom(void)
{
    VkDevice device;
    VkPhysicalDeviceFeatures enabled = {.textureCompressionBC = VK_TRUE};
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);
    uint32_t saved_emulated = dev->emulated;
    dev->emulated = GAP_BC;
    assert(layer_gdpa(device, "vkEndCommandBuffer") == (PFN_vkVoidFunction)EndCommandBuffer);
    dev->emulated = saved_emulated;

    PFN_vkCreateImage create_image = (PFN_vkCreateImage)layer_gdpa(device, "vkCreateImage");
    PFN_vkDestroyImage destroy_image = (PFN_vkDestroyImage)layer_gdpa(device, "vkDestroyImage");
    PFN_vkCreateBuffer create_buffer = (PFN_vkCreateBuffer)layer_gdpa(device, "vkCreateBuffer");
    PFN_vkDestroyBuffer destroy_buffer = (PFN_vkDestroyBuffer)layer_gdpa(device, "vkDestroyBuffer");
    PFN_vkAllocateMemory alloc_mem = (PFN_vkAllocateMemory)layer_gdpa(device, "vkAllocateMemory");
    PFN_vkFreeMemory free_mem = (PFN_vkFreeMemory)layer_gdpa(device, "vkFreeMemory");
    PFN_vkBindBufferMemory bind_buf = (PFN_vkBindBufferMemory)layer_gdpa(device, "vkBindBufferMemory");
    PFN_vkMapMemory map_mem = (PFN_vkMapMemory)layer_gdpa(device, "vkMapMemory");
    PFN_vkUnmapMemory unmap_mem = (PFN_vkUnmapMemory)layer_gdpa(device, "vkUnmapMemory");
    PFN_vkAllocateCommandBuffers alloc_cmds =
        (PFN_vkAllocateCommandBuffers)layer_gdpa(device, "vkAllocateCommandBuffers");
    PFN_vkFreeCommandBuffers free_cmds =
        (PFN_vkFreeCommandBuffers)layer_gdpa(device, "vkFreeCommandBuffers");
    PFN_vkBeginCommandBuffer begin_cmd =
        (PFN_vkBeginCommandBuffer)layer_gdpa(device, "vkBeginCommandBuffer");
    PFN_vkEndCommandBuffer end_cmd =
        (PFN_vkEndCommandBuffer)layer_gdpa(device, "vkEndCommandBuffer");
    PFN_vkCmdCopyBufferToImage copy_b2i =
        (PFN_vkCmdCopyBufferToImage)layer_gdpa(device, "vkCmdCopyBufferToImage");
    PFN_vkCmdCopyBufferToImage2 copy_b2i2 =
        (PFN_vkCmdCopyBufferToImage2)layer_gdpa(device, "vkCmdCopyBufferToImage2");

    VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = 256};
    VkBuffer src_buf = VK_NULL_HANDLE;
    assert(create_buffer(device, &bci, NULL, &src_buf) == VK_SUCCESS);
    VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = 256};
    VkDeviceMemory src_mem = VK_NULL_HANDLE;
    assert(alloc_mem(device, &mai, NULL, &src_mem) == VK_SUCCESS);
    assert(bind_buf(device, src_buf, src_mem, 0) == VK_SUCCESS);
    void *mapped = NULL;
    assert(map_mem(device, src_mem, 0, 256, 0, &mapped) == VK_SUCCESS);

    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_BC1_RGBA_UNORM_BLOCK,
        .extent = {4, 4, 1},
        .mipLevels = 1,
        .arrayLayers = 1,
    };
    VkImage img = VK_NULL_HANDLE;
    assert(create_image(device, &ici, NULL, &img) == VK_SUCCESS);

    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = (VkCommandPool)(uintptr_t)0xBC01,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    assert(alloc_cmds(device, &cbai, &cmd) == VK_SUCCESS);

    VkCommandBufferBeginInfo binfo = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VkBufferImageCopy region = {
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageExtent = {4, 4, 1},
    };
    driver_copy_count = 0;
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    fail_allocations = true;
    copy_b2i(cmd, src_buf, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
    fail_allocations = false;
    assert(driver_copy_count == 0);
    assert(end_cmd(cmd) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    assert(end_cmd(cmd) == VK_SUCCESS);

    VkBufferImageCopy2 region2 = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_IMAGE_COPY_2,
        .imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
        .imageExtent = {4, 4, 1},
    };
    VkCopyBufferToImageInfo2 info2 = {
        .sType = VK_STRUCTURE_TYPE_COPY_BUFFER_TO_IMAGE_INFO_2,
        .srcBuffer = src_buf,
        .dstImage = img,
        .dstImageLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .regionCount = 1,
        .pRegions = &region2,
    };
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    fail_allocations = true;
    copy_b2i2(cmd, &info2);
    fail_allocations = false;
    assert(driver_copy_count == 0);
    assert(end_cmd(cmd) == VK_ERROR_OUT_OF_HOST_MEMORY);
    assert(begin_cmd(cmd, &binfo) == VK_SUCCESS);
    assert(end_cmd(cmd) == VK_SUCCESS);

    free_cmds(device, cbai.commandPool, 1, &cmd);
    destroy_image(device, img, NULL);
    unmap_mem(device, src_mem);
    destroy_buffer(device, src_buf, NULL);
    free_mem(device, src_mem, NULL);
    destroy_device(device);
}

static void *VKAPI_CALL dummy_alloc(void *user, size_t size, size_t align, VkSystemAllocationScope scope)
{
    return NULL;
}
static void *VKAPI_CALL dummy_realloc(void *user, void *orig, size_t size, size_t align, VkSystemAllocationScope scope)
{
    return NULL;
}
static void VKAPI_CALL dummy_free(void *user, void *mem) {}

static void test_pipeline_detach_before_destroy(void)
{
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);
    assert(dev->emulated & GAP_A2R10G10B10_SNORM);

    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    VkAllocationCallbacks app_alloc = {
        .pfnAllocation = dummy_alloc,
        .pfnReallocation = dummy_realloc,
        .pfnFree = dummy_free,
    };

    static const uint32_t vert_rb_words[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };

    /* 1. DestroyPipeline detaches pipeline_libraries, owned_temp_libs, depth_pipelines, and
     *    null_alloc_pipelines before calling driver DestroyPipeline. */
    VkVertexInputAttributeDescription rb_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
    VkPipelineVertexInputStateCreateInfo rb_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = &rb_attr,
    };
    VkGraphicsPipelineLibraryCreateInfoEXT vi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo vi_a2r_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .pVertexInputState = &rb_vi,
    };
    VkPipeline vi_lib = VK_NULL_HANDLE;
    driver_last_create_pipeline_allocator = &app_alloc;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_a2r_info, &app_alloc, &vi_lib) == VK_SUCCESS);
    assert(driver_last_create_pipeline_allocator == NULL);
    assert(map_get(&dev->pipeline_libraries, (uint64_t)(uintptr_t)vi_lib) != NULL);
    assert(map_get(&dev->null_alloc_pipelines, (uint64_t)(uintptr_t)vi_lib) != NULL);

    VkShaderModuleCreateInfo vert_mod_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_rb_words),
        .pCode = vert_rb_words,
    };
    VkPipelineShaderStageCreateInfo vert_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &vert_mod_ci,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .pName = "main",
    };
    VkGraphicsPipelineLibraryCreateInfoEXT prerast_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo prerast_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &prerast_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &vert_stage,
    };
    VkPipeline prerast_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &prerast_info, &app_alloc, &prerast_lib) == VK_SUCCESS);

    VkPipeline link_libs[2] = {vi_lib, prerast_lib};
    VkPipelineLibraryCreateInfoKHR link_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link_libs,
    };
    VkGraphicsPipelineCreateInfo swapped_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_ci,
    };
    VkPipeline swapped_exec = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &swapped_info, &app_alloc, &swapped_exec) == VK_SUCCESS);
    assert(map_get(&dev->owned_temp_libs, (uint64_t)(uintptr_t)swapped_exec) != NULL);
    assert(map_get(&dev->null_alloc_pipelines, (uint64_t)(uintptr_t)swapped_exec) != NULL);

    VkGraphicsPipelineCreateInfo exec_info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    VkPipeline plain_exec = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_info, &app_alloc, &plain_exec) == VK_SUCCESS);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)plain_exec) != NULL);
    assert(map_get(&dev->null_alloc_pipelines, (uint64_t)(uintptr_t)plain_exec) != NULL);

    driver_destroyed_pipeline_count = 0;
    driver_destroy_saw_attached_state = false;
    driver_last_destroy_pipeline_allocator = &app_alloc;
    destroy_pipe(device, swapped_exec, &app_alloc);
    assert(driver_destroyed_pipeline_count == 2);
    assert(!driver_destroy_saw_attached_state);
    assert(driver_last_destroy_pipeline_allocator == NULL);
    assert(map_get(&dev->owned_temp_libs, (uint64_t)(uintptr_t)swapped_exec) == NULL);
    assert(map_get(&dev->null_alloc_pipelines, (uint64_t)(uintptr_t)swapped_exec) == NULL);

    driver_destroyed_pipeline_count = 0;
    driver_destroy_saw_attached_state = false;
    driver_last_destroy_pipeline_allocator = &app_alloc;
    destroy_pipe(device, plain_exec, &app_alloc);
    assert(driver_destroyed_pipeline_count == 1);
    assert(!driver_destroy_saw_attached_state);
    assert(driver_last_destroy_pipeline_allocator == NULL);
    assert(map_get(&dev->depth_pipelines, (uint64_t)(uintptr_t)plain_exec) == NULL);
    assert(map_get(&dev->null_alloc_pipelines, (uint64_t)(uintptr_t)plain_exec) == NULL);

    driver_destroyed_pipeline_count = 0;
    driver_destroy_saw_attached_state = false;
    driver_last_destroy_pipeline_allocator = &app_alloc;
    destroy_pipe(device, vi_lib, &app_alloc);
    assert(driver_destroyed_pipeline_count == 1);
    assert(!driver_destroy_saw_attached_state);
    assert(driver_last_destroy_pipeline_allocator == NULL);
    assert(map_get(&dev->pipeline_libraries, (uint64_t)(uintptr_t)vi_lib) == NULL);
    assert(map_get(&dev->null_alloc_pipelines, (uint64_t)(uintptr_t)vi_lib) == NULL);

    destroy_pipe(device, prerast_lib, &app_alloc);
    destroy_device(device);

    /* 2. record_failed unwind: batch[0] (vi_info) inserts into pipeline_libraries before batch[1] (exec_info)
     *    hits depth_pipeline_record OOM; witness confirms non-empty pipeline_libraries before unwind and
     *    driver DestroyPipeline sees no attached state. */
    VkDevice device2;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &device2) == VK_SUCCESS);
    struct device *dev2 = device_from_handle(device2);
    PFN_vkCreateGraphicsPipelines create_gfx2 =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device2, "vkCreateGraphicsPipelines");
    VkGraphicsPipelineCreateInfo vi_plain_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    VkGraphicsPipelineCreateInfo batch[2] = {vi_plain_info, exec_info};
    VkPipeline batch_pipes[2] = {(VkPipeline)(uintptr_t)1, (VkPipeline)(uintptr_t)2};
    driver_create_graphics_pipelines_calls = 0;
    driver_destroyed_pipeline_count = 0;
    driver_destroy_saw_attached_state = false;
    driver_last_destroy_pipeline_allocator = &app_alloc;
    failed_allocations = 0;
    oom_witness_pipeline_libraries_count = 0;
    oom_witness_dev = dev2;
    /* 0: copies, 1: rewrites, 2-3: null_alloc_pipelines map_grow, 4: batch[0] entry,
     * 5-6: pipeline_libraries map_grow -> fail on 7 (depth_pipelines map_grow for batch[1]). */
    fail_after_allocations = 7;
    assert(create_gfx2(device2, VK_NULL_HANDLE, 2, batch, &app_alloc, batch_pipes) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    oom_witness_dev = NULL;
    assert(failed_allocations == 1);
    assert(oom_witness_pipeline_libraries_count == 1);
    assert(!driver_destroy_saw_attached_state);
    assert(driver_last_destroy_pipeline_allocator == NULL);
    assert(driver_destroyed_pipeline_count == 2);
    assert(dev2->pipeline_libraries.count == 0 && dev2->pipeline_libraries.capacity == 64);
    assert(dev2->null_alloc_pipelines.count == 0);
    assert(batch_pipes[0] == VK_NULL_HANDLE && batch_pipes[1] == VK_NULL_HANDLE);
    destroy_device(device2);
}

static void test_pipeline_custom_allocator(void)
{
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);
    assert(dev->emulated & GAP_A2R10G10B10_SNORM);

    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkCreateComputePipelines create_compute =
        (PFN_vkCreateComputePipelines)layer_gdpa(device, "vkCreateComputePipelines");
    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    VkAllocationCallbacks custom_alloc = {
        .pfnAllocation = dummy_alloc,
        .pfnReallocation = dummy_realloc,
        .pfnFree = dummy_free,
    };

    /* Compute pipelines preserve custom_alloc on both create and destroy. */
    VkComputePipelineCreateInfo comp_info = {.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    VkPipeline comp_pipe = VK_NULL_HANDLE;
    driver_create_compute_pipelines_calls = 0;
    driver_last_create_compute_pipeline_allocator = NULL;
    assert(create_compute(device, VK_NULL_HANDLE, 1, &comp_info, &custom_alloc, &comp_pipe) == VK_SUCCESS);
    assert(driver_create_compute_pipelines_calls == 1);
    assert(driver_last_create_compute_pipeline_allocator == &custom_alloc);
    driver_destroyed_pipeline_count = 0;
    driver_last_destroy_pipeline_allocator = NULL;
    destroy_pipe(device, comp_pipe, &custom_alloc);
    assert(driver_destroyed_pipeline_count == 1);
    assert(driver_last_destroy_pipeline_allocator == &custom_alloc);

    /* Graphics pipelines override custom_alloc to NULL on create and matching destroy. */
    VkGraphicsPipelineCreateInfo gfx_info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    VkPipeline gfx_pipe = VK_NULL_HANDLE;
    driver_last_create_pipeline_allocator = &custom_alloc;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &gfx_info, &custom_alloc, &gfx_pipe) == VK_SUCCESS);
    assert(driver_last_create_pipeline_allocator == NULL);
    driver_destroyed_pipeline_count = 0;
    driver_last_destroy_pipeline_allocator = &custom_alloc;
    destroy_pipe(device, gfx_pipe, &custom_alloc);
    assert(driver_destroyed_pipeline_count == 1);
    assert(driver_last_destroy_pipeline_allocator == NULL);

    /* Unhooked pipeline handles (e.g. ray tracing) preserve custom_alloc on destroy. */
    driver_destroyed_pipeline_count = 0;
    driver_last_destroy_pipeline_allocator = NULL;
    destroy_pipe(device, (VkPipeline)(uintptr_t)0x99990001, &custom_alloc);
    assert(driver_destroyed_pipeline_count == 1);
    assert(driver_last_destroy_pipeline_allocator == &custom_alloc);

    destroy_device(device);
}

static void test_inherited_pre_rast_snapshot_and_siblings(void)
{
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);

    PFN_vkCreatePipelineLayout create_pl =
        (PFN_vkCreatePipelineLayout)layer_gdpa(device, "vkCreatePipelineLayout");
    PFN_vkDestroyPipelineLayout destroy_pl =
        (PFN_vkDestroyPipelineLayout)layer_gdpa(device, "vkDestroyPipelineLayout");
    PFN_vkCreateRenderPass2 create_rp2 =
        (PFN_vkCreateRenderPass2)layer_gdpa(device, "vkCreateRenderPass2");
    PFN_vkDestroyRenderPass destroy_rp =
        (PFN_vkDestroyRenderPass)layer_gdpa(device, "vkDestroyRenderPass");
    PFN_vkCreateShaderModule create_sm =
        (PFN_vkCreateShaderModule)layer_gdpa(device, "vkCreateShaderModule");
    PFN_vkDestroyShaderModule destroy_sm =
        (PFN_vkDestroyShaderModule)layer_gdpa(device, "vkDestroyShaderModule");
    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe =
        (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    static const uint32_t vert_rb_words[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    struct spirv frag_spv;
    fragment_shader(&frag_spv, 0x00010000, false);

    VkPipelineLayoutCreateInfo pl_ci = {.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    VkSubpassDescription2 rp2_subpass = {
        .sType = VK_STRUCTURE_TYPE_SUBPASS_DESCRIPTION_2,
        .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
    };
    VkRenderPassCreateInfo2 rp2_ci = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO_2,
        .subpassCount = 1,
        .pSubpasses = &rp2_subpass,
    };
    VkPipelineLayout layout = VK_NULL_HANDLE;
    VkRenderPass rp = VK_NULL_HANDLE;
    assert(create_pl(device, &pl_ci, NULL, &layout) == VK_SUCCESS);
    assert(create_rp2(device, &rp2_ci, NULL, &rp) == VK_SUCCESS);

    VkShaderModule vert_mod = VK_NULL_HANDLE;
    VkShaderModuleCreateInfo sm_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_rb_words),
        .pCode = vert_rb_words,
    };
    assert(create_sm(device, &sm_ci, NULL, &vert_mod) == VK_SUCCESS);

    /* 1. Build independent VI(A2R), PRE_RAST, and FRAG libraries. */
    VkVertexInputAttributeDescription rb_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
    VkPipelineVertexInputStateCreateInfo rb_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = &rb_attr,
    };
    VkGraphicsPipelineLibraryCreateInfoEXT vi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo vi_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .pVertexInputState = &rb_vi,
    };
    VkPipeline vi_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_info, NULL, &vi_lib) == VK_SUCCESS);

    VkPipelineShaderStageCreateInfo vert_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .module = vert_mod,
        .pName = "main",
    };
    VkGraphicsPipelineLibraryCreateInfoEXT prerast_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo prerast_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &prerast_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &vert_stage,
        .layout = layout,
        .renderPass = rp,
    };
    VkPipeline prerast_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &prerast_info, NULL, &prerast_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_pl(device, layout, NULL);
    destroy_rp(device, rp, NULL);

    VkShaderModuleCreateInfo frag_mod_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = frag_spv.n * sizeof(uint32_t),
        .pCode = frag_spv.w,
    };
    VkPipelineShaderStageCreateInfo frag_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &frag_mod_ci,
        .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
        .pName = "main",
    };
    VkGraphicsPipelineLibraryCreateInfoEXT frag_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo frag_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &frag_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &frag_stage,
    };
    VkPipeline frag_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &frag_info, NULL, &frag_lib) == VK_SUCCESS);

    /* 2. Pure link wrapper combining [prerast_lib, frag_lib] inherits snapshot and holds frag_lib. */
    VkPipeline wrap_libs[2] = {prerast_lib, frag_lib};
    VkPipelineLibraryCreateInfoKHR wrap_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = wrap_libs,
    };
    VkGraphicsPipelineCreateInfo wrap_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &wrap_link,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    VkPipeline wrap_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &wrap_info, NULL, &wrap_lib) == VK_SUCCESS);
    assert(dev->held_pipelines.count == 1);

    /* Multi-level pure link wrapper combining [wrap_lib, extra_sib] inherits both frag_lib and extra_sib. */
    VkPipeline extra_sib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &frag_info, NULL, &extra_sib) == VK_SUCCESS);
    VkPipeline wrap2_libs[2] = {wrap_lib, extra_sib};
    VkPipelineLibraryCreateInfoKHR wrap2_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = wrap2_libs,
    };
    VkGraphicsPipelineCreateInfo wrap2_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &wrap2_link,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    VkPipeline wrap2_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &wrap2_info, NULL, &wrap2_lib) == VK_SUCCESS);
    assert(dev->held_pipelines.count == 2);

    /* 3. App destroys prerast_lib, frag_lib, extra_sib, and wrap_lib BEFORE linking wrap2_lib + vi_lib!
     *    prerast_lib and wrap_lib are destroyed immediately, while frag_lib and extra_sib stay alive
     *    and layout/rp stay alive via wrap2_lib's snapshot ref. */
    driver_destroyed_pipeline_count = 0;
    driver_destroy_pipeline_layout_calls = driver_destroy_render_pass_calls = 0;
    destroy_pipe(device, prerast_lib, NULL);
    destroy_pipe(device, frag_lib, NULL);
    destroy_pipe(device, extra_sib, NULL);
    destroy_pipe(device, wrap_lib, NULL);
    assert(driver_destroyed_pipeline_count == 2);
    assert(driver_destroyed_pipelines[0] == prerast_lib && driver_destroyed_pipelines[1] == wrap_lib);
    assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);
    assert(dev->held_pipelines.count == 2);

    /* 4. Linking [vi_lib, wrap2_lib] swaps wrap2_lib for [temp_pre_rast_lib, frag_lib, extra_sib]. */
    VkPipeline exec_libs[2] = {vi_lib, wrap2_lib};
    VkPipelineLibraryCreateInfoKHR exec_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = exec_libs,
    };
    VkGraphicsPipelineCreateInfo exec_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &exec_link,
    };
    VkPipeline exec_pipe = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    free(driver_code);
    driver_code = NULL;
    driver_code_count = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec_info, NULL, &exec_pipe) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_layouts[0] == layout && driver_pipeline_render_passes[0] == rp);
    assert(driver_linked_library_count == 4);
    assert(driver_linked_libraries[0] == vi_lib);
    VkPipeline temp_pre = driver_linked_libraries[1];
    assert(temp_pre != VK_NULL_HANDLE && temp_pre != wrap2_lib);
    assert(driver_linked_libraries[2] == frag_lib);
    assert(driver_linked_libraries[3] == extra_sib);
    bool saw_shuffle = false;
    for (size_t i = 5; i < driver_code_count;) {
        uint32_t wc = driver_code[i] >> 16;
        uint32_t op = driver_code[i] & 0xffffu;
        assert(wc > 0 && i + wc <= driver_code_count);
        if (op == SpvOpVectorShuffle && wc == 9 &&
            driver_code[i + 5] == 2 && driver_code[i + 6] == 1 &&
            driver_code[i + 7] == 0 && driver_code[i + 8] == 3)
            saw_shuffle = true;
        i += wc;
    }
    assert(saw_shuffle);

    /* 5. Destroying wrap2_lib releases snapshot (destroying layout/rp), while frag_lib & extra_sib stay alive. */
    driver_destroyed_pipeline_count = 0;
    destroy_pipe(device, wrap2_lib, NULL);
    assert(driver_destroyed_pipeline_count == 1 && driver_destroyed_pipelines[0] == wrap2_lib);
    assert(driver_destroy_pipeline_layout_calls == 1 && driver_destroy_render_pass_calls == 1);
    assert(dev->held_pipelines.count == 2);

    /* 6. Destroying exec_pipe destroys exec_pipe FIRST, then temp_pre, then frag_lib & extra_sib. */
    driver_destroyed_pipeline_count = 0;
    destroy_pipe(device, exec_pipe, NULL);
    assert(driver_destroyed_pipeline_count == 4);
    assert(driver_destroyed_pipelines[0] == exec_pipe);
    assert(driver_destroyed_pipelines[1] == temp_pre);
    assert((driver_destroyed_pipelines[2] == frag_lib && driver_destroyed_pipelines[3] == extra_sib) ||
           (driver_destroyed_pipelines[2] == extra_sib && driver_destroyed_pipelines[3] == frag_lib));
    assert(dev->held_pipelines.count == 0 && dev->owned_temp_libs.count == 0);

    /* 7. Sibling hold OOM during record_pipeline_library cleanly unwinds and destroys wrapper. */
    VkPipeline prerast2 = VK_NULL_HANDLE;
    VkPipeline sib_oom1 = VK_NULL_HANDLE;
    VkPipeline sib_oom2 = VK_NULL_HANDLE;
    assert(create_pl(device, &pl_ci, NULL, &layout) == VK_SUCCESS);
    assert(create_rp2(device, &rp2_ci, NULL, &rp) == VK_SUCCESS);
    assert(create_sm(device, &sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    vert_stage.module = vert_mod;
    prerast_info.layout = layout;
    prerast_info.renderPass = rp;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &prerast_info, NULL, &prerast2) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_pl(device, layout, NULL);
    destroy_rp(device, rp, NULL);
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &frag_info, NULL, &sib_oom1) == VK_SUCCESS);
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &frag_info, NULL, &sib_oom2) == VK_SUCCESS);

    VkPipeline oom_wrap_libs[3] = {prerast2, sib_oom1, sib_oom2};
    VkPipelineLibraryCreateInfoKHR oom_wrap_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 3,
        .pLibraries = oom_wrap_libs,
    };
    VkGraphicsPipelineCreateInfo oom_wrap_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &oom_wrap_link,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    driver_destroy_pipeline_layout_calls = driver_destroy_render_pass_calls = 0;
    /* Case A: 0: copies, 1: rewrites, 2: sibling_libs, 3: sib_oom1 held_dep ->
     * fail on 4 (sib_oom2 held_dep inside hold_pipeline_locked; held_pipelines capacity is already 64). */
    VkPipeline oom_wrap = (VkPipeline)(uintptr_t)0xdead;
    driver_destroyed_pipeline_count = 0;
    failed_allocations = 0;
    failed_alloc_nmemb = failed_alloc_size = 0;
    fail_after_allocations = 4;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &oom_wrap_info, NULL, &oom_wrap) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && failed_alloc_nmemb == 1 && failed_alloc_size <= 24);
    size_t held_dep_alloc_size = failed_alloc_size;
    assert(oom_wrap == VK_NULL_HANDLE && driver_destroyed_pipeline_count == 1);
    assert(map_get(&dev->held_pipelines, (uint64_t)(uintptr_t)sib_oom1) == NULL);
    assert(dev->held_pipelines.count == 0);
    assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);

    /* Case B: 0: copies, 1: rewrites, 2: sibling_libs, 3: sib_oom1 held_dep, 4: sib_oom2 held_dep ->
     * fail on 5 (struct pipeline_library_info entry) after snapshot->refs was incremented. */
    oom_wrap = (VkPipeline)(uintptr_t)0xdead;
    driver_destroyed_pipeline_count = 0;
    failed_allocations = 0;
    failed_alloc_nmemb = failed_alloc_size = 0;
    fail_after_allocations = 5;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &oom_wrap_info, NULL, &oom_wrap) == VK_ERROR_OUT_OF_HOST_MEMORY);
    fail_after_allocations = -1;
    assert(failed_allocations == 1 && failed_alloc_size > held_dep_alloc_size);
    assert(oom_wrap == VK_NULL_HANDLE && driver_destroyed_pipeline_count == 1);
    assert(map_get(&dev->held_pipelines, (uint64_t)(uintptr_t)sib_oom1) == NULL);
    assert(map_get(&dev->held_pipelines, (uint64_t)(uintptr_t)sib_oom2) == NULL);
    assert(dev->held_pipelines.count == 0);
    assert(driver_destroy_pipeline_layout_calls == 0 && driver_destroy_render_pass_calls == 0);

    /* Wrapper creation succeeds, then pipeline_destroy_device cleans up held siblings + snapshot + exec. */
    VkPipeline td_wrap = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &oom_wrap_info, NULL, &td_wrap) == VK_SUCCESS);
    destroy_pipe(device, sib_oom1, NULL);
    destroy_pipe(device, sib_oom2, NULL);
    assert(dev->held_pipelines.count == 2);
    VkPipeline td_exec_libs[2] = {vi_lib, td_wrap};
    VkPipelineLibraryCreateInfoKHR td_exec_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = td_exec_libs,
    };
    VkGraphicsPipelineCreateInfo td_exec_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &td_exec_link,
    };
    VkPipeline td_exec = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &td_exec_info, NULL, &td_exec) == VK_SUCCESS);
    destroy_pipe(device, prerast2, NULL);
    destroy_pipe(device, vi_lib, NULL);
    driver_destroy_event_count = 0;
    driver_destroyed_pipeline_count = 0;
    destroy_device(device);
    /* td_exec's owned_deps destroys temp_pre, then td_wrap's entry releases sib_oom1/2 + layout + rp, then DestroyDevice. */
    assert(driver_destroyed_pipeline_count == 3);
    assert(driver_destroy_event_count == 6);
    assert(driver_destroy_events[5] == EVT_DESTROY_DEVICE);
}

static void test_batch_compaction_base_pipeline_index(void)
{
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &device) == VK_SUCCESS);

    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe = (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    static const uint32_t vert_rb_words[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    struct spirv frag_spv;
    fragment_shader(&frag_spv, 0x00010000, false);

    VkVertexInputAttributeDescription rb_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
    VkPipelineVertexInputStateCreateInfo rb_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = &rb_attr,
    };
    VkGraphicsPipelineLibraryCreateInfoEXT vi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo vi_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .pVertexInputState = &rb_vi,
    };
    VkPipeline vi_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_info, NULL, &vi_lib) == VK_SUCCESS);

    VkShaderModuleCreateInfo vert_mod_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_rb_words),
        .pCode = vert_rb_words,
    };
    VkPipelineShaderStageCreateInfo vert_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &vert_mod_ci,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .pName = "main",
    };
    VkGraphicsPipelineLibraryCreateInfoEXT prerast_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo prerast_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &prerast_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &vert_stage,
    };
    VkPipeline prerast_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &prerast_info, NULL, &prerast_lib) == VK_SUCCESS);

    VkShaderModuleCreateInfo frag_mod_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = frag_spv.n * sizeof(uint32_t),
        .pCode = frag_spv.w,
    };
    VkPipelineShaderStageCreateInfo frag_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &frag_mod_ci,
        .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
        .pName = "main",
    };
    VkGraphicsPipelineLibraryCreateInfoEXT frag_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo frag_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &frag_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &frag_stage,
    };
    VkPipeline frag_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &frag_info, NULL, &frag_lib) == VK_SUCCESS);

    VkPipeline libs[2] = {vi_lib, prerast_lib};
    VkPipelineLibraryCreateInfoKHR link_a2r = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = libs,
    };
    VkGraphicsPipelineCreateInfo fail_compile_a2r = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_a2r,
        .flags = VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT,
    };
    VkGraphicsPipelineCreateInfo base_exec = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &frag_stage,
        .flags = VK_PIPELINE_CREATE_ALLOW_DERIVATIVES_BIT,
    };

    /* 1. [fail_compile_a2r, base_exec, deriv_of_base(1), deriv_of_dropped(0), deriv_via_flags2_of_dropped(0)] */
    VkGraphicsPipelineCreateInfo deriv_of_base = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &frag_stage,
        .flags = VK_PIPELINE_CREATE_DERIVATIVE_BIT,
        .basePipelineIndex = 1,
    };
    VkGraphicsPipelineCreateInfo deriv_of_dropped = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &frag_stage,
        .flags = VK_PIPELINE_CREATE_DERIVATIVE_BIT,
        .basePipelineIndex = 0,
    };
    VkPipelineRobustnessCreateInfo rob_ci = {.sType = VK_STRUCTURE_TYPE_PIPELINE_ROBUSTNESS_CREATE_INFO};
    VkPipelineLibraryCreateInfoKHR lib_frag_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .pNext = &rob_ci,
        .libraryCount = 1,
        .pLibraries = &frag_lib,
    };
    VkPipelineCreateFlags2CreateInfo deriv_flags2_after_lib = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
        .flags = VK_PIPELINE_CREATE_2_DERIVATIVE_BIT | VK_PIPELINE_CREATE_2_ALLOW_DERIVATIVES_BIT,
    };
    rob_ci.pNext = &deriv_flags2_after_lib;
    VkGraphicsPipelineCreateInfo deriv_flags2_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &lib_frag_ci,
        .basePipelineIndex = 0,
    };

    VkGraphicsPipelineCreateInfo batch1[5] = {
        fail_compile_a2r, base_exec, deriv_of_base, deriv_of_dropped, deriv_flags2_info,
    };
    VkPipeline pipes1[5] = {0};
    mock_fail_on_compile_returns_required = true;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 5, batch1, NULL, pipes1) == VK_PIPELINE_COMPILE_REQUIRED);
    mock_fail_on_compile_returns_required = false;
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(pipes1[0] == VK_NULL_HANDLE);
    for (uint32_t i = 1; i < 5; i++)
        assert(pipes1[i] != VK_NULL_HANDLE);
    assert(driver_batch_count == 4);
    assert(driver_batch_base_idx[1] == 0 && (driver_batch_flags[1] & VK_PIPELINE_CREATE_DERIVATIVE_BIT));
    assert(driver_batch_base_idx[2] == -1 && !(driver_batch_flags[2] & VK_PIPELINE_CREATE_DERIVATIVE_BIT));
    assert(driver_batch_base_idx[3] == -1);
    assert(!(driver_batch_flags2[3] & VK_PIPELINE_CREATE_2_DERIVATIVE_BIT));
    assert(driver_batch_flags2[3] & VK_PIPELINE_CREATE_2_ALLOW_DERIVATIVES_BIT);
    /* Caller's const input structs must not be mutated. */
    assert(deriv_flags2_after_lib.flags ==
           (VK_PIPELINE_CREATE_2_DERIVATIVE_BIT | VK_PIPELINE_CREATE_2_ALLOW_DERIVATIVES_BIT));
    assert(batch1[4].basePipelineIndex == 0);
    for (uint32_t i = 1; i < 5; i++)
        destroy_pipe(device, pipes1[i], NULL);

    /* 2. flags2 BEFORE and AFTER lib_ci when link_time_swap_pre_rast rewrites the same pipeline. */
    VkPipelineCreateFlags2CreateInfo flags2_before = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
        .pNext = &link_a2r,
        .flags = VK_PIPELINE_CREATE_2_DERIVATIVE_BIT,
    };
    VkGraphicsPipelineCreateInfo link_deriv_before = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &flags2_before,
        .basePipelineIndex = 0,
    };
    VkPipelineCreateFlags2CreateInfo flags2_after = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
        .flags = VK_PIPELINE_CREATE_2_DERIVATIVE_BIT | VK_PIPELINE_CREATE_2_ALLOW_DERIVATIVES_BIT,
    };
    VkPipelineLibraryCreateInfoKHR link_a2r_after = link_a2r;
    link_a2r_after.pNext = &rob_ci;
    rob_ci.pNext = &flags2_after;
    VkGraphicsPipelineCreateInfo link_deriv_after = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link_a2r_after,
        .basePipelineIndex = 0,
    };
    VkGraphicsPipelineCreateInfo batch2[3] = {fail_compile_a2r, link_deriv_before, link_deriv_after};
    VkPipeline pipes2[3] = {0};
    mock_fail_on_compile_returns_required = true;
    mock_fail_on_compile_skip_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 3, batch2, NULL, pipes2) == VK_PIPELINE_COMPILE_REQUIRED);
    mock_fail_on_compile_returns_required = false;
    assert(pipes2[0] == VK_NULL_HANDLE && pipes2[1] != VK_NULL_HANDLE && pipes2[2] != VK_NULL_HANDLE);
    assert(driver_batch_count == 2);
    assert(driver_batch_base_idx[0] == -1 && !(driver_batch_flags2[0] & VK_PIPELINE_CREATE_2_DERIVATIVE_BIT));
    assert(driver_batch_base_idx[1] == -1 && !(driver_batch_flags2[1] & VK_PIPELINE_CREATE_2_DERIVATIVE_BIT));
    assert(driver_batch_flags2[1] & VK_PIPELINE_CREATE_2_ALLOW_DERIVATIVES_BIT);
    assert(flags2_before.flags == VK_PIPELINE_CREATE_2_DERIVATIVE_BIT);
    assert(flags2_after.flags == (VK_PIPELINE_CREATE_2_DERIVATIVE_BIT | VK_PIPELINE_CREATE_2_ALLOW_DERIVATIVES_BIT));
    destroy_pipe(device, pipes2[1], NULL);
    destroy_pipe(device, pipes2[2], NULL);

    /* 3. Unknown pNext node before flags2 causes clear_derivative_flag to fail cleanly and unwind active rewrites. */
    VkBaseOutStructure unknown_node = {
        .sType = VK_STRUCTURE_TYPE_MAX_ENUM,
        .pNext = (VkBaseOutStructure *)&flags2_after,
    };
    link_a2r_after.pNext = &unknown_node;
    VkGraphicsPipelineCreateInfo batch3[2] = {fail_compile_a2r, link_deriv_after};
    VkPipeline pipes3[2] = {(VkPipeline)(uintptr_t)0xdead, (VkPipeline)(uintptr_t)0xdead};
    mock_fail_on_compile_returns_required = true;
    driver_create_graphics_pipelines_calls = driver_destroyed_pipeline_count = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 2, batch3, NULL, pipes3) == VK_ERROR_UNKNOWN);
    mock_fail_on_compile_returns_required = false;
    assert(pipes3[0] == VK_NULL_HANDLE && pipes3[1] == VK_NULL_HANDLE);
    /* Only the variant for batch3[0] (failed compile) and batch3[1] (created then unwound) ran; outer did not. */
    assert(driver_create_graphics_pipelines_calls == 2 && driver_destroyed_pipeline_count == 1);

    /* 4. count > 16 batch compaction exercises heap-allocated orig_to_active. */
    VkGraphicsPipelineCreateInfo batch18[18];
    VkPipeline pipes18[18] = {0};
    batch18[0] = fail_compile_a2r;
    for (uint32_t i = 1; i < 17; i++)
        batch18[i] = base_exec;
    batch18[17] = (VkGraphicsPipelineCreateInfo){
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &frag_stage,
        .flags = VK_PIPELINE_CREATE_DERIVATIVE_BIT,
        .basePipelineIndex = 10,
    };
    mock_fail_on_compile_returns_required = true;
    assert(create_gfx(device, VK_NULL_HANDLE, 18, batch18, NULL, pipes18) == VK_PIPELINE_COMPILE_REQUIRED);
    mock_fail_on_compile_returns_required = false;
    assert(pipes18[0] == VK_NULL_HANDLE);
    assert(driver_batch_count == 17 && driver_batch_base_idx[16] == 9);
    for (uint32_t i = 1; i < 18; i++) {
        assert(pipes18[i] != VK_NULL_HANDLE);
        destroy_pipe(device, pipes18[i], NULL);
    }

    /* 5. active_count == count leaves basePipelineIndex and DERIVATIVE_BIT untouched. */
    VkGraphicsPipelineCreateInfo batch_no_compact[2] = {base_exec, deriv_of_dropped};
    VkPipeline pipes_no_compact[2] = {0};
    assert(create_gfx(device, VK_NULL_HANDLE, 2, batch_no_compact, NULL, pipes_no_compact) == VK_SUCCESS);
    assert(driver_batch_count == 2 && driver_batch_base_idx[1] == 0);
    assert(driver_batch_flags[1] & VK_PIPELINE_CREATE_DERIVATIVE_BIT);
    destroy_pipe(device, pipes_no_compact[0], NULL);
    destroy_pipe(device, pipes_no_compact[1], NULL);

    destroy_pipe(device, frag_lib, NULL);
    destroy_pipe(device, prerast_lib, NULL);
    destroy_pipe(device, vi_lib, NULL);
    destroy_device(device);
}

static void test_compute_pipeline_inline_rewrite_fallback(void)
{
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, NULL, &device) == VK_SUCCESS);

    PFN_vkCreateComputePipelines create_compute =
        (PFN_vkCreateComputePipelines)layer_gdpa(device, "vkCreateComputePipelines");

    static const uint32_t comp_1_4[] = {
        SpvMagicNumber, 0x00010400u, 0, 5, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (5u << 16) | SpvOpEntryPoint, SpvExecutionModelGLCompute, 1, 0x6e69616d, 0,
        (6u << 16) | SpvOpExecutionMode, 1, SpvExecutionModeLocalSize, 1, 1, 1,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFunction, 3, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 3,
        (2u << 16) | SpvOpLabel, 4,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };

    VkShaderModuleCreateInfo mod0 = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(comp_1_4),
        .pCode = comp_1_4,
    };
    VkShaderModuleCreateInfo mod1 = mod0;
    VkBaseOutStructure unknown_node = {
        .sType = VK_STRUCTURE_TYPE_MAX_ENUM,
        .pNext = (VkBaseOutStructure *)&mod1,
    };

    VkComputePipelineCreateInfo batch[2] = {
        {
            .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
            .stage = {
                .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                .pNext = &mod0,
                .stage = VK_SHADER_STAGE_COMPUTE_BIT,
                .pName = "main",
            },
        },
        {
            .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
            .stage = {
                .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                .pNext = &unknown_node,
                .stage = VK_SHADER_STAGE_COMPUTE_BIT,
                .pName = "main",
            },
        },
    };
    VkPipeline pipes[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    driver_create_compute_pipelines_calls = 0;
    driver_compute_stage_pnext[0] = driver_compute_stage_pnext[1] = NULL;
    driver_compute_inline_spirv_version[0] = driver_compute_inline_spirv_version[1] = 0;

    assert(create_compute(device, VK_NULL_HANDLE, 2, batch, NULL, pipes) == VK_SUCCESS);
    assert(driver_create_compute_pipelines_calls == 1);
    assert(pipes[0] != VK_NULL_HANDLE && pipes[1] != VK_NULL_HANDLE);
    assert(driver_compute_stage_pnext[0] != &mod0 && driver_compute_inline_spirv_version[0] == 0x00010300u);
    assert(driver_compute_stage_pnext[1] == &unknown_node && driver_compute_inline_spirv_version[1] == 0x00010400u);
    assert(batch[0].stage.pNext == &mod0 && batch[1].stage.pNext == &unknown_node);
    assert(mod0.pCode == comp_1_4 && mod0.codeSize == sizeof(comp_1_4));
    assert(mod1.pCode == comp_1_4 && mod1.codeSize == sizeof(comp_1_4));

    destroy_device(device);
}

static bool spirv_has_rb_shuffle(const uint32_t *words, size_t count)
{
    for (size_t i = 5; i < count;) {
        uint32_t wc = words[i] >> 16;
        uint32_t op = words[i] & 0xffffu;
        assert(wc > 0 && i + wc <= count);
        if (op == SpvOpVectorShuffle && wc == 9 && words[i + 5] == 2 && words[i + 6] == 1 &&
            words[i + 7] == 0 && words[i + 8] == 3)
            return true;
        i += wc;
    }
    return false;
}

static void test_combined_gpl_pre_rast_libraries(void)
{
    VkPhysicalDeviceFeatures enabled = {.dualSrcBlend = VK_TRUE};
    VkDevice device;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &enabled, &device) == VK_SUCCESS);
    struct device *dev = device_from_handle(device);

    PFN_vkCreatePipelineLayout create_pl =
        (PFN_vkCreatePipelineLayout)layer_gdpa(device, "vkCreatePipelineLayout");
    PFN_vkDestroyPipelineLayout destroy_pl =
        (PFN_vkDestroyPipelineLayout)layer_gdpa(device, "vkDestroyPipelineLayout");
    PFN_vkCreateRenderPass2 create_rp2 =
        (PFN_vkCreateRenderPass2)layer_gdpa(device, "vkCreateRenderPass2");
    PFN_vkDestroyRenderPass destroy_rp =
        (PFN_vkDestroyRenderPass)layer_gdpa(device, "vkDestroyRenderPass");
    PFN_vkCreateShaderModule create_sm =
        (PFN_vkCreateShaderModule)layer_gdpa(device, "vkCreateShaderModule");
    PFN_vkDestroyShaderModule destroy_sm =
        (PFN_vkDestroyShaderModule)layer_gdpa(device, "vkDestroyShaderModule");
    PFN_vkCreateGraphicsPipelines create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(device, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline destroy_pipe =
        (PFN_vkDestroyPipeline)layer_gdpa(device, "vkDestroyPipeline");

    static const uint32_t vert_rb_words[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    struct spirv plain_frag, dual_frag;
    fragment_shader(&plain_frag, 0x00010000, false);
    fragment_shader(&dual_frag, 0x00010000, true);

    VkVertexInputAttributeDescription rb_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
    VkPipelineVertexInputStateCreateInfo rb_vi = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = &rb_attr,
    };
    VkGraphicsPipelineLibraryCreateInfoEXT vi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo vi_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &vi_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .pVertexInputState = &rb_vi,
    };
    VkPipeline vi_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &vi_info, NULL, &vi_lib) == VK_SUCCESS);

    /* 1. Combined PRE_RAST | FRAGMENT_SHADER library with multisample, depth-stencil, dynamic rendering,
     *    and an ignored pColorBlendState / pColorAttachmentFormats (FOI absent). */
    VkPipelineLayoutCreateInfo pl_ci = {.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    VkPipelineLayout layout = VK_NULL_HANDLE;
    assert(create_pl(device, &pl_ci, NULL, &layout) == VK_SUCCESS);

    VkShaderModule vert_mod = VK_NULL_HANDLE, frag_mod = VK_NULL_HANDLE;
    VkShaderModuleCreateInfo vert_sm_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_rb_words),
        .pCode = vert_rb_words,
    };
    VkShaderModuleCreateInfo frag_sm_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = plain_frag.n * sizeof(uint32_t),
        .pCode = plain_frag.w,
    };
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    assert(create_sm(device, &frag_sm_ci, NULL, &frag_mod) == VK_SUCCESS);

    VkPipelineShaderStageCreateInfo comb_stages[2] = {
        {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_VERTEX_BIT,
            .module = vert_mod,
            .pName = "main",
        },
        {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
            .module = frag_mod,
            .pName = "main",
        },
    };
    VkSampleMask ms_mask = 0x5u;
    VkPipelineMultisampleStateCreateInfo ms_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_4_BIT,
        .pSampleMask = &ms_mask,
    };
    VkPipelineDepthStencilStateCreateInfo ds_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO,
        .depthTestEnable = VK_FALSE,
        .depthCompareOp = VK_COMPARE_OP_NEVER,
    };
    VkPipelineColorBlendStateCreateInfo ignored_cb = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .pNext = (const void *)(uintptr_t)0x1,
    };
    VkGraphicsPipelineLibraryCreateInfoEXT comb_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT |
                 VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT,
    };
    VkPipelineRenderingCreateInfo comb_rendering = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
        .pNext = &comb_gpl,
        .viewMask = 0x3,
        .colorAttachmentCount = 2,
        .pColorAttachmentFormats = (const VkFormat *)(uintptr_t)0x1,
        .depthAttachmentFormat = VK_FORMAT_D32_SFLOAT,
        .stencilAttachmentFormat = VK_FORMAT_S8_UINT,
    };
    VkGraphicsPipelineCreateInfo comb_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &comb_rendering,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 2,
        .pStages = comb_stages,
        .pMultisampleState = &ms_ci,
        .pDepthStencilState = &ds_ci,
        .pColorBlendState = &ignored_cb,
        .layout = layout,
    };
    VkPipeline comb_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &comb_info, NULL, &comb_lib) == VK_SUCCESS);

    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);
    destroy_pl(device, layout, NULL);

    VkPipeline link1[2] = {vi_lib, comb_lib};
    VkPipelineLibraryCreateInfoKHR link1_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link1,
    };
    VkGraphicsPipelineCreateInfo exec1_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link1_ci,
    };
    VkPipeline exec1 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec1_info, NULL, &exec1) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_gpl_flags[0] ==
           (VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT |
            VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT));
    assert(driver_pipeline_stage_count[0] == 2);
    assert(driver_pipeline_stage_flags[0][0] == VK_SHADER_STAGE_VERTEX_BIT);
    assert(driver_pipeline_stage_flags[0][1] == VK_SHADER_STAGE_FRAGMENT_BIT);
    size_t vs_wc = 0, fs_wc = 0;
    const uint32_t *vs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][0], &vs_wc);
    const uint32_t *fs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][1], &fs_wc);
    assert(vs_words && spirv_has_rb_shuffle(vs_words, vs_wc));
    assert(fs_words && fs_wc == plain_frag.n && !memcmp(fs_words, plain_frag.w, fs_wc * sizeof(uint32_t)));
    assert(driver_pipeline_has_ms[0] && driver_pipeline_ms_samples[0] == VK_SAMPLE_COUNT_4_BIT);
    assert(driver_pipeline_ms_has_mask[0] && driver_pipeline_ms_mask[0][0] == 0x5u);
    assert(driver_pipeline_has_ds[0] && driver_pipeline_ds_test[0] == VK_FALSE &&
           driver_pipeline_ds_op[0] == VK_COMPARE_OP_ALWAYS);
    assert(!driver_pipeline_has_cb[0]);
    assert(driver_pipeline_view_mask[0] == 0x3);
    assert(driver_pipeline_depth_fmt[0] == VK_FORMAT_D32_SFLOAT);
    assert(driver_pipeline_stencil_fmt[0] == VK_FORMAT_S8_UINT);
    assert(driver_pipeline_color_att_count[0] == 0);

    driver_destroy_pipeline_layout_calls = 0;
    destroy_pipe(device, comb_lib, NULL);
    assert(driver_destroy_pipeline_layout_calls == 1 && driver_last_destroyed_pipeline_layout == layout);
    destroy_pipe(device, exec1, NULL);

    /* 2. Combined PRE_RAST | FRAGMENT_SHADER | FRAGMENT_OUTPUT_INTERFACE library with 64-sample mask,
     *    color attachment formats, and dual-source color blend state. */
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    VkShaderModuleCreateInfo dual_sm_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = dual_frag.n * sizeof(uint32_t),
        .pCode = dual_frag.w,
    };
    assert(create_sm(device, &dual_sm_ci, NULL, &frag_mod) == VK_SUCCESS);
    comb_stages[0].module = vert_mod;
    comb_stages[1].module = frag_mod;

    VkSampleMask ms64_mask[2] = {0x12345678u, 0x9abcdef0u};
    VkPipelineMultisampleStateCreateInfo ms64_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_64_BIT,
        .pSampleMask = ms64_mask,
    };
    VkPipelineColorBlendAttachmentState dual_att = {
        .blendEnable = VK_TRUE,
        .srcColorBlendFactor = VK_BLEND_FACTOR_SRC1_COLOR,
        .dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA,
        .srcAlphaBlendFactor = VK_BLEND_FACTOR_SRC1_ALPHA,
        .dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR,
    };
    VkPipelineColorBlendStateCreateInfo cb_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount = 1,
        .pAttachments = &dual_att,
    };
    VkFormat color_fmts[2] = {VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_B8G8R8A8_SRGB};
    VkGraphicsPipelineLibraryCreateInfoEXT all3_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT |
                 VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT |
                 VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT,
    };
    VkPipelineRenderingCreateInfo all3_rendering = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
        .pNext = &all3_gpl,
        .viewMask = 0x5,
        .colorAttachmentCount = 2,
        .pColorAttachmentFormats = color_fmts,
        .depthAttachmentFormat = VK_FORMAT_D24_UNORM_S8_UINT,
    };
    VkGraphicsPipelineCreateInfo all3_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &all3_rendering,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 2,
        .pStages = comb_stages,
        .pMultisampleState = &ms64_ci,
        .pDepthStencilState = &ds_ci,
        .pColorBlendState = &cb_ci,
    };
    VkPipeline all3_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &all3_info, NULL, &all3_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);

    VkPipeline link2[2] = {vi_lib, all3_lib};
    VkPipelineLibraryCreateInfoKHR link2_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link2,
    };
    VkGraphicsPipelineCreateInfo exec2_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link2_ci,
    };
    VkPipeline exec2 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    driver_attachment_count = 0;
    memset(driver_attachments, 0, sizeof(driver_attachments));
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec2_info, NULL, &exec2) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_gpl_flags[0] == all3_gpl.flags);
    assert(driver_pipeline_stage_count[0] == 2);
    vs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][0], &vs_wc);
    fs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][1], &fs_wc);
    assert(vs_words && spirv_has_rb_shuffle(vs_words, vs_wc));
    assert(fs_words && !spirv_uses_dual_source(fs_words, fs_wc));
    assert(driver_pipeline_has_ms[0] && driver_pipeline_ms_samples[0] == VK_SAMPLE_COUNT_64_BIT);
    assert(driver_pipeline_ms_has_mask[0] && driver_pipeline_ms_mask[0][0] == 0x12345678u &&
           driver_pipeline_ms_mask[0][1] == 0x9abcdef0u);
    assert(driver_pipeline_has_ds[0] && driver_pipeline_ds_test[0] == VK_FALSE &&
           driver_pipeline_ds_op[0] == VK_COMPARE_OP_ALWAYS);
    assert(driver_pipeline_view_mask[0] == 0x5);
    assert(driver_pipeline_depth_fmt[0] == VK_FORMAT_D24_UNORM_S8_UINT);
    assert(driver_pipeline_stencil_fmt[0] == VK_FORMAT_UNDEFINED);
    assert(driver_pipeline_color_att_count[0] == 2);
    assert(driver_pipeline_color_formats[0][0] == VK_FORMAT_R8G8B8A8_UNORM &&
           driver_pipeline_color_formats[0][1] == VK_FORMAT_B8G8R8A8_SRGB);
    assert(driver_pipeline_has_cb[0] && driver_attachment_count == 1);
    assert(driver_attachments[0].srcColorBlendFactor == VK_BLEND_FACTOR_SRC_ALPHA);
    assert(driver_attachments[0].dstColorBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    assert(driver_attachments[0].srcAlphaBlendFactor == VK_BLEND_FACTOR_SRC_ALPHA);
    assert(driver_attachments[0].dstAlphaBlendFactor == VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    destroy_pipe(device, exec2, NULL);
    destroy_pipe(device, all3_lib, NULL);

    /* 3. Combined PRE_RAST | FRAGMENT_SHADER wrapped in a pure-link library L2 ([L_comb, L_foi])
     *    -> executable E linking [V_a2r, L2] succeeds even after L_comb & L_foi are destroyed. */
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    assert(create_sm(device, &frag_sm_ci, NULL, &frag_mod) == VK_SUCCESS);
    comb_stages[0].module = vert_mod;
    comb_stages[1].module = frag_mod;
    comb_info.layout = VK_NULL_HANDLE;
    VkPipeline l_comb = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &comb_info, NULL, &l_comb) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);

    VkGraphicsPipelineLibraryCreateInfoEXT foi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT,
    };
    VkGraphicsPipelineCreateInfo foi_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &foi_gpl,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .pColorBlendState = &cb_ci,
    };
    VkPipeline l_foi = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &foi_info, NULL, &l_foi) == VK_SUCCESS);

    VkPipeline l2_libs[2] = {l_comb, l_foi};
    VkPipelineLibraryCreateInfoKHR l2_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = l2_libs,
    };
    VkGraphicsPipelineCreateInfo l2_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &l2_link,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
    };
    VkPipeline l2 = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &l2_info, NULL, &l2) == VK_SUCCESS);
    destroy_pipe(device, l_comb, NULL);
    destroy_pipe(device, l_foi, NULL);
    assert(dev->held_pipelines.count == 1);

    VkPipeline exec3_libs[2] = {vi_lib, l2};
    VkPipelineLibraryCreateInfoKHR exec3_link = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = exec3_libs,
    };
    VkGraphicsPipelineCreateInfo exec3_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &exec3_link,
    };
    VkPipeline exec3 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec3_info, NULL, &exec3) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_gpl_flags[0] ==
           (VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT |
            VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT));
    assert(driver_pipeline_stage_count[0] == 2);
    vs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][0], &vs_wc);
    fs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][1], &fs_wc);
    assert(vs_words && spirv_has_rb_shuffle(vs_words, vs_wc));
    assert(fs_words && fs_wc == plain_frag.n && !memcmp(fs_words, plain_frag.w, fs_wc * sizeof(uint32_t)));
    assert(driver_pipeline_has_ms[0] && driver_pipeline_ms_samples[0] == VK_SAMPLE_COUNT_4_BIT);
    assert(driver_pipeline_ms_has_mask[0] && driver_pipeline_ms_mask[0][0] == 0x5u);
    assert(driver_pipeline_has_ds[0] && driver_pipeline_ds_test[0] == VK_FALSE &&
           driver_pipeline_ds_op[0] == VK_COMPARE_OP_ALWAYS);
    assert(!driver_pipeline_has_cb[0]);
    assert(driver_pipeline_view_mask[0] == 0x3);
    assert(driver_pipeline_depth_fmt[0] == VK_FORMAT_D32_SFLOAT);
    assert(driver_pipeline_stencil_fmt[0] == VK_FORMAT_S8_UINT);
    assert(driver_pipeline_color_att_count[0] == 0);
    assert(driver_linked_library_count == 3);
    assert(driver_linked_libraries[0] == vi_lib);
    assert(driver_linked_libraries[1] != VK_NULL_HANDLE && driver_linked_libraries[1] != l2);
    assert(driver_linked_libraries[2] == l_foi);

    destroy_pipe(device, l2, NULL);
    destroy_pipe(device, exec3, NULL);
    assert(dev->held_pipelines.count == 0 && dev->owned_temp_libs.count == 0);

    /* 4. PRE_RAST | FOI library preserves depthAttachmentFormat / stencilAttachmentFormat on replay. */
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    VkPipelineShaderStageCreateInfo vs_only_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .module = vert_mod,
        .pName = "main",
    };
    VkGraphicsPipelineLibraryCreateInfoEXT pr_foi_gpl = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
        .flags = VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT |
                 VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT,
    };
    VkPipelineRenderingCreateInfo pr_foi_rend = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
        .pNext = &pr_foi_gpl,
        .viewMask = 0x7,
        .colorAttachmentCount = 1,
        .pColorAttachmentFormats = &color_fmts[0],
        .depthAttachmentFormat = VK_FORMAT_D32_SFLOAT,
        .stencilAttachmentFormat = VK_FORMAT_S8_UINT,
    };
    VkGraphicsPipelineCreateInfo pr_foi_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &pr_foi_rend,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 1,
        .pStages = &vs_only_stage,
        .pDepthStencilState = (const VkPipelineDepthStencilStateCreateInfo *)(uintptr_t)0x1,
        .pColorBlendState = &cb_ci,
    };
    VkPipeline pr_foi_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &pr_foi_info, NULL, &pr_foi_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);

    VkPipeline link4[2] = {vi_lib, pr_foi_lib};
    VkPipelineLibraryCreateInfoKHR link4_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link4,
    };
    VkGraphicsPipelineCreateInfo exec4_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link4_ci,
    };
    VkPipeline exec4 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec4_info, NULL, &exec4) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_gpl_flags[0] == pr_foi_gpl.flags);
    assert(driver_pipeline_view_mask[0] == 0x7);
    assert(driver_pipeline_depth_fmt[0] == VK_FORMAT_D32_SFLOAT);
    assert(driver_pipeline_stencil_fmt[0] == VK_FORMAT_S8_UINT);
    assert(driver_pipeline_color_att_count[0] == 1 &&
           driver_pipeline_color_formats[0][0] == VK_FORMAT_R8G8B8A8_UNORM);
    assert(!driver_pipeline_has_ds[0] && driver_pipeline_has_cb[0]);
    destroy_pipe(device, exec4, NULL);
    destroy_pipe(device, pr_foi_lib, NULL);

    /* 5. renderPass != VK_NULL_HANDLE (color-only subpass, no DS) + ignored VkPipelineRenderingCreateInfo
     *    + ignored pDepthStencilState = 0x1 succeeds without dereferencing sentinel pointers. */
    VkAttachmentDescription2 color_att = {
        .sType = VK_STRUCTURE_TYPE_ATTACHMENT_DESCRIPTION_2,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .samples = VK_SAMPLE_COUNT_1_BIT,
    };
    VkAttachmentReference2 color_ref = {
        .sType = VK_STRUCTURE_TYPE_ATTACHMENT_REFERENCE_2,
        .attachment = 0,
    };
    VkSubpassDescription2 color_subpass = {
        .sType = VK_STRUCTURE_TYPE_SUBPASS_DESCRIPTION_2,
        .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS,
        .colorAttachmentCount = 1,
        .pColorAttachments = &color_ref,
    };
    VkRenderPassCreateInfo2 rp_color_ci = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO_2,
        .attachmentCount = 1,
        .pAttachments = &color_att,
        .subpassCount = 1,
        .pSubpasses = &color_subpass,
    };
    VkRenderPass rp_color_only = VK_NULL_HANDLE;
    assert(create_rp2(device, &rp_color_ci, NULL, &rp_color_only) == VK_SUCCESS);

    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    assert(create_sm(device, &frag_sm_ci, NULL, &frag_mod) == VK_SUCCESS);
    comb_stages[0].module = vert_mod;
    comb_stages[1].module = frag_mod;
    VkPipelineRenderingCreateInfo ignored_rp_rend = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
        .pNext = &all3_gpl,
        .viewMask = 0x9,
        .colorAttachmentCount = 1,
        .pColorAttachmentFormats = (const VkFormat *)(uintptr_t)0x1,
        .depthAttachmentFormat = VK_FORMAT_D32_SFLOAT,
        .stencilAttachmentFormat = VK_FORMAT_S8_UINT,
    };
    VkGraphicsPipelineCreateInfo rp_color_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &ignored_rp_rend,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 2,
        .pStages = comb_stages,
        .pDepthStencilState = (const VkPipelineDepthStencilStateCreateInfo *)(uintptr_t)0x1,
        .pColorBlendState = &cb_ci,
        .renderPass = rp_color_only,
        .subpass = 0,
    };
    VkPipeline rp_color_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &rp_color_lib_info, NULL, &rp_color_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);
    destroy_rp(device, rp_color_only, NULL);

    VkPipeline link5[2] = {vi_lib, rp_color_lib};
    VkPipelineLibraryCreateInfoKHR link5_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link5,
    };
    VkGraphicsPipelineCreateInfo exec5_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link5_ci,
    };
    VkPipeline exec5 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec5_info, NULL, &exec5) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_render_passes[0] == rp_color_only);
    assert(!driver_pipeline_has_ds[0] && driver_pipeline_has_cb[0]);
    assert(driver_pipeline_view_mask[0] == 0);
    assert(driver_pipeline_depth_fmt[0] == VK_FORMAT_UNDEFINED &&
           driver_pipeline_stencil_fmt[0] == VK_FORMAT_UNDEFINED);
    assert(driver_pipeline_color_att_count[0] == 0);
    destroy_pipe(device, exec5, NULL);
    driver_destroy_render_pass_calls = 0;
    destroy_pipe(device, rp_color_lib, NULL);
    assert(driver_destroy_render_pass_calls == 1 && driver_last_destroyed_render_pass == rp_color_only);

    /* 6. renderPass == VK_NULL_HANDLE with empty VkPipelineRenderingCreateInfo and sentinel
     *    pDepthStencilState = 0x1, pColorBlendState = 0x1 succeeds without dereferencing sentinels. */
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    assert(create_sm(device, &frag_sm_ci, NULL, &frag_mod) == VK_SUCCESS);
    comb_stages[0].module = vert_mod;
    comb_stages[1].module = frag_mod;
    VkPipelineRenderingCreateInfo empty_rend = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
        .pNext = &all3_gpl,
        .colorAttachmentCount = 0,
        .pColorAttachmentFormats = (const VkFormat *)(uintptr_t)0x1,
        .depthAttachmentFormat = VK_FORMAT_UNDEFINED,
        .stencilAttachmentFormat = VK_FORMAT_UNDEFINED,
    };
    VkGraphicsPipelineCreateInfo empty_rend_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &empty_rend,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 2,
        .pStages = comb_stages,
        .pDepthStencilState = (const VkPipelineDepthStencilStateCreateInfo *)(uintptr_t)0x1,
        .pColorBlendState = (const VkPipelineColorBlendStateCreateInfo *)(uintptr_t)0x1,
    };
    VkPipeline empty_rend_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &empty_rend_lib_info, NULL, &empty_rend_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);

    VkPipeline link6[2] = {vi_lib, empty_rend_lib};
    VkPipelineLibraryCreateInfoKHR link6_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link6,
    };
    VkGraphicsPipelineCreateInfo exec6_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link6_ci,
    };
    VkPipeline exec6 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec6_info, NULL, &exec6) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(!driver_pipeline_has_ds[0] && !driver_pipeline_has_cb[0]);
    assert(driver_pipeline_color_att_count[0] == 0);
    assert(driver_pipeline_depth_fmt[0] == VK_FORMAT_UNDEFINED &&
           driver_pipeline_stencil_fmt[0] == VK_FORMAT_UNDEFINED);
    destroy_pipe(device, exec6, NULL);
    destroy_pipe(device, empty_rend_lib, NULL);

    /* 7. EDS3 dynamic states ignore pSampleMask = 0x1 and pColorBlendState->pAttachments = 0x1. */
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    assert(create_sm(device, &frag_sm_ci, NULL, &frag_mod) == VK_SUCCESS);
    comb_stages[0].module = vert_mod;
    comb_stages[1].module = frag_mod;
    static const VkDynamicState eds3_states[] = {
        VK_DYNAMIC_STATE_SAMPLE_MASK_EXT,
        VK_DYNAMIC_STATE_COLOR_BLEND_ENABLE_EXT,
        VK_DYNAMIC_STATE_COLOR_BLEND_EQUATION_EXT,
        VK_DYNAMIC_STATE_COLOR_WRITE_MASK_EXT,
    };
    VkPipelineDynamicStateCreateInfo eds3_dyn = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
        .dynamicStateCount = 4,
        .pDynamicStates = eds3_states,
    };
    VkPipelineMultisampleStateCreateInfo eds3_ms = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_4_BIT,
        .pSampleMask = (const VkSampleMask *)(uintptr_t)0x1,
    };
    VkPipelineColorBlendStateCreateInfo eds3_cb = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount = 1,
        .pAttachments = (const VkPipelineColorBlendAttachmentState *)(uintptr_t)0x1,
    };
    VkGraphicsPipelineCreateInfo eds3_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &all3_rendering,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 2,
        .pStages = comb_stages,
        .pMultisampleState = &eds3_ms,
        .pDepthStencilState = &ds_ci,
        .pColorBlendState = &eds3_cb,
        .pDynamicState = &eds3_dyn,
    };
    VkPipeline eds3_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &eds3_lib_info, NULL, &eds3_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);

    VkPipeline link7[2] = {vi_lib, eds3_lib};
    VkPipelineLibraryCreateInfoKHR link7_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link7,
    };
    VkGraphicsPipelineCreateInfo exec7_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link7_ci,
    };
    VkPipeline exec7 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    driver_attachment_count = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec7_info, NULL, &exec7) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_has_ms[0] && driver_pipeline_ms_samples[0] == VK_SAMPLE_COUNT_4_BIT &&
           !driver_pipeline_ms_has_mask[0]);
    assert(driver_pipeline_has_cb[0] && driver_attachment_count == 0);
    assert(driver_pipeline_has_ds[0]);
    destroy_pipe(device, exec7, NULL);
    destroy_pipe(device, eds3_lib, NULL);

    /* 8. Dynamic RASTERIZATION_SAMPLES_EXT without SAMPLE_MASK_EXT still captures static pSampleMask. */
    assert(create_sm(device, &vert_sm_ci, NULL, &vert_mod) == VK_SUCCESS);
    assert(create_sm(device, &frag_sm_ci, NULL, &frag_mod) == VK_SUCCESS);
    comb_stages[0].module = vert_mod;
    comb_stages[1].module = frag_mod;
    static const VkDynamicState dyn_samples_state = VK_DYNAMIC_STATE_RASTERIZATION_SAMPLES_EXT;
    VkPipelineDynamicStateCreateInfo dyn_samples_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO,
        .dynamicStateCount = 1,
        .pDynamicStates = &dyn_samples_state,
    };
    VkSampleMask dyn_samples_mask = 0xAu;
    VkPipelineMultisampleStateCreateInfo dyn_samples_ms = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_4_BIT,
        .pSampleMask = &dyn_samples_mask,
    };
    VkGraphicsPipelineCreateInfo dyn_samples_lib_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &comb_rendering,
        .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
        .stageCount = 2,
        .pStages = comb_stages,
        .pMultisampleState = &dyn_samples_ms,
        .pDepthStencilState = &ds_ci,
        .pDynamicState = &dyn_samples_ci,
    };
    VkPipeline dyn_samples_lib = VK_NULL_HANDLE;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &dyn_samples_lib_info, NULL, &dyn_samples_lib) == VK_SUCCESS);
    destroy_sm(device, vert_mod, NULL);
    destroy_sm(device, frag_mod, NULL);

    VkPipeline link8[2] = {vi_lib, dyn_samples_lib};
    VkPipelineLibraryCreateInfoKHR link8_ci = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
        .libraryCount = 2,
        .pLibraries = link8,
    };
    VkGraphicsPipelineCreateInfo exec8_info = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .pNext = &link8_ci,
    };
    VkPipeline exec8 = VK_NULL_HANDLE;
    driver_create_graphics_pipelines_calls = 0;
    assert(create_gfx(device, VK_NULL_HANDLE, 1, &exec8_info, NULL, &exec8) == VK_SUCCESS);
    assert(driver_create_graphics_pipelines_calls == 2);
    assert(driver_pipeline_has_ms[0] && driver_pipeline_ms_samples[0] == VK_SAMPLE_COUNT_4_BIT);
    assert(driver_pipeline_ms_has_mask[0] && driver_pipeline_ms_mask[0][0] == 0xAu);
    vs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][0], &vs_wc);
    assert(vs_words && spirv_has_rb_shuffle(vs_words, vs_wc));
    destroy_pipe(device, exec8, NULL);
    destroy_pipe(device, dyn_samples_lib, NULL);

    destroy_pipe(device, vi_lib, NULL);
    destroy_device(device);

    /* 9. Mixed inline + VkShaderModule PRE_RAST | FS library with GAP_CLIP_DISTANCE | GAP_A2R10G10B10_SNORM:
     *    both (VS-module + FS-inline) and (VS-inline + FS-module) capture consistent post-emulation SPIR-V. */
    static const uint32_t vert_clip_rb_words[] = {
        SpvMagicNumber, 0x00010300, 0, 21, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (2u << 16) | SpvOpCapability, SpvCapabilityClipDistance,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (8u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7, 15,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 15, SpvDecorationBuiltIn, SpvBuiltInClipDistance,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypeInt, 10, 32, 0,
        (4u << 16) | SpvOpConstant, 10, 11, 1,
        (4u << 16) | SpvOpConstant, 10, 12, 0,
        (4u << 16) | SpvOpConstant, 3, 13, 0x3f800000,
        (4u << 16) | SpvOpTypeArray, 14, 3, 11,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpTypePointer, 16, SpvStorageClassOutput, 14,
        (4u << 16) | SpvOpTypePointer, 17, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (4u << 16) | SpvOpVariable, 16, 15, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 18,
        (4u << 16) | SpvOpLoad, 4, 19, 6,
        (3u << 16) | SpvOpStore, 7, 19,
        (5u << 16) | SpvOpAccessChain, 17, 20, 15, 12,
        (3u << 16) | SpvOpStore, 20, 13,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };

    VkPhysicalDeviceFeatures clip_enabled = {.shaderClipDistance = VK_TRUE};
    VkDevice clip_dev = VK_NULL_HANDLE;
    assert(create_device((VkPhysicalDevice)&mock_lacking, NULL, &clip_enabled, &clip_dev) == VK_SUCCESS);
    struct device *cdev = device_from_handle(clip_dev);
    assert((cdev->emulated & (GAP_CLIP_DISTANCE | GAP_A2R10G10B10_SNORM)) ==
           (GAP_CLIP_DISTANCE | GAP_A2R10G10B10_SNORM));

    PFN_vkCreateShaderModule c_create_sm =
        (PFN_vkCreateShaderModule)layer_gdpa(clip_dev, "vkCreateShaderModule");
    PFN_vkDestroyShaderModule c_destroy_sm =
        (PFN_vkDestroyShaderModule)layer_gdpa(clip_dev, "vkDestroyShaderModule");
    PFN_vkCreateGraphicsPipelines c_create_gfx =
        (PFN_vkCreateGraphicsPipelines)layer_gdpa(clip_dev, "vkCreateGraphicsPipelines");
    PFN_vkDestroyPipeline c_destroy_pipe =
        (PFN_vkDestroyPipeline)layer_gdpa(clip_dev, "vkDestroyPipeline");

    VkPipeline c_vi_lib = VK_NULL_HANDLE;
    assert(c_create_gfx(clip_dev, VK_NULL_HANDLE, 1, &vi_info, NULL, &c_vi_lib) == VK_SUCCESS);

    VkShaderModuleCreateInfo clip_vs_sm_ci = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(vert_clip_rb_words),
        .pCode = vert_clip_rb_words,
    };
    VkShaderModule clip_vs_mod = VK_NULL_HANDLE;
    assert(c_create_sm(clip_dev, &clip_vs_sm_ci, NULL, &clip_vs_mod) == VK_SUCCESS);
    VkShaderModule clip_fs_mod = VK_NULL_HANDLE;
    assert(c_create_sm(clip_dev, &frag_sm_ci, NULL, &clip_fs_mod) == VK_SUCCESS);

    for (int mode = 0; mode < 2; mode++) {
        VkPipelineShaderStageCreateInfo mixed_stages[2] = {
            {
                .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                .pNext = mode == 0 ? NULL : &clip_vs_sm_ci,
                .stage = VK_SHADER_STAGE_VERTEX_BIT,
                .module = mode == 0 ? clip_vs_mod : VK_NULL_HANDLE,
                .pName = "main",
            },
            {
                .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                .pNext = mode == 0 ? &frag_sm_ci : NULL,
                .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
                .module = mode == 0 ? VK_NULL_HANDLE : clip_fs_mod,
                .pName = "main",
            },
        };
        VkGraphicsPipelineCreateInfo mixed_lib_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &comb_rendering,
            .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
            .stageCount = 2,
            .pStages = mixed_stages,
            .pMultisampleState = &ms_ci,
            .pDepthStencilState = &ds_ci,
        };
        VkPipeline mixed_lib = VK_NULL_HANDLE;
        assert(c_create_gfx(clip_dev, VK_NULL_HANDLE, 1, &mixed_lib_info, NULL, &mixed_lib) == VK_SUCCESS);

        VkPipeline mixed_link_libs[2] = {c_vi_lib, mixed_lib};
        VkPipelineLibraryCreateInfoKHR mixed_link_ci = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR,
            .libraryCount = 2,
            .pLibraries = mixed_link_libs,
        };
        VkGraphicsPipelineCreateInfo mixed_exec_info = {
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
            .pNext = &mixed_link_ci,
        };
        VkPipeline mixed_exec = VK_NULL_HANDLE;
        driver_create_graphics_pipelines_calls = 0;
        assert(c_create_gfx(clip_dev, VK_NULL_HANDLE, 1, &mixed_exec_info, NULL, &mixed_exec) == VK_SUCCESS);
        assert(driver_create_graphics_pipelines_calls == 2);
        vs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][0], &vs_wc);
        fs_words = find_driver_mod_code(driver_pipeline_stage_modules[0][1], &fs_wc);
        assert(vs_words && spirv_has_rb_shuffle(vs_words, vs_wc) && !spirv_uses_distances(vs_words, vs_wc));
        assert(fs_words && !spirv_uses_distances(fs_words, fs_wc));

        uint32_t kill_count = 0;
        bool fs_has_clip_in_loc1 = false;
        for (size_t k = 5; k < fs_wc;) {
            uint32_t wc = fs_words[k] >> 16;
            uint32_t op = fs_words[k] & 0xffffu;
            assert(wc > 0 && k + wc <= fs_wc);
            if (op == SpvOpKill)
                kill_count++;
            if (op == SpvOpDecorate && wc == 4 && fs_words[k + 2] == SpvDecorationLocation &&
                fs_words[k + 3] == 1)
                fs_has_clip_in_loc1 = true;
            k += wc;
        }
        bool vs_has_clip_out_loc1 = false;
        for (size_t k = 5; k < vs_wc;) {
            uint32_t wc = vs_words[k] >> 16;
            uint32_t op = vs_words[k] & 0xffffu;
            assert(wc > 0 && k + wc <= vs_wc);
            if (op == SpvOpDecorate && wc == 4 && vs_words[k + 1] == 15 &&
                vs_words[k + 2] == SpvDecorationLocation && vs_words[k + 3] == 1)
                vs_has_clip_out_loc1 = true;
            k += wc;
        }
        assert(kill_count == 1 && vs_has_clip_out_loc1 && fs_has_clip_in_loc1);

        c_destroy_pipe(clip_dev, mixed_exec, NULL);
        c_destroy_pipe(clip_dev, mixed_lib, NULL);
    }

    c_destroy_sm(clip_dev, clip_vs_mod, NULL);
    c_destroy_sm(clip_dev, clip_fs_mod, NULL);
    c_destroy_pipe(clip_dev, c_vi_lib, NULL);
    destroy_device(clip_dev);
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
    test_vertex_divisor_and_a2r_snorm();
    test_physical_device_gaps_oom();
    test_create_device_oom();
    test_pipeline_library_map_grow_oom();
    test_vertex_input_oom_tracking();
    test_null_descriptor_init_and_layout();
    test_descriptor_oom_fallback();
    test_depth_compare_op();
    test_pipeline_create_flags2();
    test_depth_pipeline_record_oom();
    test_depth_states_oom_gap_depth_op_only();
    test_render_node();
    test_promoted_command_aliases();
    test_bc_decode();
    test_bc_bind_and_map_oom();
    test_bc_staging_oom();
    test_pipeline_detach_before_destroy();
    test_pipeline_custom_allocator();
    test_inherited_pre_rast_snapshot_and_siblings();
    test_batch_compaction_base_pipeline_index();
    test_compute_pipeline_inline_rewrite_fallback();
    test_combined_gpl_pre_rast_libraries();

    ((PFN_vkDestroyInstance)layer_gipa(instance, "vkDestroyInstance"))(instance, NULL);
    free(driver_code);
    printf("mali compat layer ok\n");
    return 0;
}
