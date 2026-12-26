#include "mali_compat.h"

#include <spirv/unified1/spirv.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define OPCODE(word) ((word) & 0xffffu)
#define LENGTH(word) ((word) >> 16)

static const uint32_t newer[] = {
    0x07230203, 0x00010600, 0x00070000, 0x0000000a, 0x00000000, 0x00020011, 0x00000001, 0x0003000e,
    0x00000000, 0x00000001, 0x0007000f, 0x00000004, 0x00000001, 0x6e69616d, 0x00000000, 0x00000002,
    0x00000003, 0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e, 0x00000000,
    0x00020013, 0x00000004, 0x00030016, 0x00000005, 0x00000020, 0x00040020, 0x00000006, 0x00000003,
    0x00000005, 0x0004003b, 0x00000006, 0x00000002, 0x00000003, 0x00040020, 0x00000007, 0x00000006,
    0x00000005, 0x0004003b, 0x00000007, 0x00000003, 0x00000006, 0x00030021, 0x00000008, 0x00000004,
    0x00050036, 0x00000004, 0x00000001, 0x00000000, 0x00000008, 0x000200f8, 0x00000009, 0x00011140,
    0x00010038,
};
static const size_t newer_count = sizeof(newer) / sizeof(uint32_t);

static const uint32_t readonly_parameter[] = {
    SpvMagicNumber, 0x00010600, 0, 13, 0,
    (2u << 16) | SpvOpCapability, SpvCapabilityShader,
    (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
    (5u << 16) | SpvOpEntryPoint, SpvExecutionModelFragment, 7, 0x6e69616d, 0,
    (3u << 16) | SpvOpExecutionMode, 7, SpvExecutionModeOriginUpperLeft,
    (3u << 16) | SpvOpDecorate, 3, SpvDecorationBlock,
    (5u << 16) | SpvOpMemberDecorate, 3, 0, SpvDecorationOffset, 0,
    (3u << 16) | SpvOpDecorate, 10, SpvDecorationNonWritable,
    (4u << 16) | SpvOpDecorate, 12, SpvDecorationDescriptorSet, 0,
    (4u << 16) | SpvOpDecorate, 12, SpvDecorationBinding, 0,
    (2u << 16) | SpvOpTypeVoid, 1,
    (3u << 16) | SpvOpTypeFloat, 2, 32,
    (3u << 16) | SpvOpTypeStruct, 3, 2,
    (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassStorageBuffer, 3,
    (4u << 16) | SpvOpVariable, 4, 12, SpvStorageClassStorageBuffer,
    (3u << 16) | SpvOpTypeFunction, 5, 1,
    (4u << 16) | SpvOpTypeFunction, 6, 1, 4,
    (5u << 16) | SpvOpFunction, 1, 7, 0, 5,
    (2u << 16) | SpvOpLabel, 8,
    (1u << 16) | SpvOpReturn,
    (1u << 16) | SpvOpFunctionEnd,
    (5u << 16) | SpvOpFunction, 1, 9, 0, 6,
    (3u << 16) | SpvOpFunctionParameter, 4, 10,
    (2u << 16) | SpvOpLabel, 11,
    (1u << 16) | SpvOpReturn,
    (1u << 16) | SpvOpFunctionEnd,
};

static const uint32_t older[] = {
    0x07230203, 0x00010300, 0x00070000, 0x00000008, 0x00000000, 0x00020011, 0x00000001, 0x0003000e,
    0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d, 0x00000000, 0x00000002,
    0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e, 0x00000000, 0x00020013,
    0x00000003, 0x00030016, 0x00000004, 0x00000020, 0x00040020, 0x00000005, 0x00000003, 0x00000004,
    0x0004003b, 0x00000005, 0x00000002, 0x00000003, 0x00030021, 0x00000006, 0x00000003, 0x00050036,
    0x00000003, 0x00000001, 0x00000000, 0x00000006, 0x000200f8, 0x00000007, 0x000100fd, 0x00010038,
};
static const size_t older_count = sizeof(older) / sizeof(uint32_t);

static const uint32_t capability[] = {
    0x07230203, 0x00010600, 0x00070000, 0x00000008, 0x00000000, 0x00020011, 0x00000001, 0x00020011,
    0x00000046, 0x0003000e, 0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d,
    0x00000000, 0x00000002, 0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e,
    0x00000000, 0x00020013, 0x00000003, 0x00030016, 0x00000004, 0x00000020, 0x00040020, 0x00000005,
    0x00000003, 0x00000004, 0x0004003b, 0x00000005, 0x00000002, 0x00000003, 0x00030021, 0x00000006,
    0x00000003, 0x00050036, 0x00000003, 0x00000001, 0x00000000, 0x00000006, 0x000200f8, 0x00000007,
    0x000100fd, 0x00010038,
};
static const size_t capability_count = sizeof(capability) / sizeof(uint32_t);

static const uint32_t memory[] = {
    0x07230203, 0x00010600, 0x00070000, 0x00000008, 0x00000000, 0x00020011, 0x00000001, 0x00020011,
    0x000014e1, 0x0003000e, 0x00000000, 0x00000003, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d,
    0x00000000, 0x00000002, 0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e,
    0x00000000, 0x00020013, 0x00000003, 0x00030016, 0x00000004, 0x00000020, 0x00040020, 0x00000005,
    0x00000003, 0x00000004, 0x0004003b, 0x00000005, 0x00000002, 0x00000003, 0x00030021, 0x00000006,
    0x00000003, 0x00050036, 0x00000003, 0x00000001, 0x00000000, 0x00000006, 0x000200f8, 0x00000007,
    0x000100fd, 0x00010038,
};
static const size_t memory_count = sizeof(memory) / sizeof(uint32_t);

static const uint32_t zinklike[] = {
    0x07230203, 0x00010600, 0x00070000, 0x00000017, 0x00000000, 0x00020011, 0x00000001, 0x0003000e,
    0x00000000, 0x00000001, 0x0007000f, 0x00000004, 0x00000001, 0x6e69616d, 0x00000000, 0x00000002,
    0x00000003, 0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e, 0x00000000,
    0x00020013, 0x00000004, 0x00030016, 0x00000005, 0x00000020, 0x00040015, 0x00000006, 0x00000020,
    0x00000001, 0x00040017, 0x00000007, 0x00000005, 0x00000004, 0x0003001e, 0x00000008, 0x00000007,
    0x00040020, 0x00000009, 0x00000003, 0x00000005, 0x0004003b, 0x00000009, 0x00000002, 0x00000003,
    0x00040020, 0x0000000a, 0x00000006, 0x00000008, 0x00040020, 0x0000000b, 0x00000007, 0x00000008,
    0x0004003b, 0x0000000a, 0x00000003, 0x00000006, 0x00040020, 0x0000000c, 0x00000006, 0x00000005,
    0x00040020, 0x0000000d, 0x00000007, 0x00000005, 0x0004002b, 0x00000005, 0x0000000e, 0x3f800000,
    0x0004002b, 0x00000006, 0x0000000f, 0x00000000, 0x00030021, 0x00000010, 0x00000004, 0x00050036,
    0x00000004, 0x00000001, 0x00000000, 0x00000010, 0x000200f8, 0x00000011, 0x0004003b, 0x0000000b,
    0x00000012, 0x00000007, 0x00060041, 0x0000000d, 0x00000013, 0x00000012, 0x0000000f, 0x0000000f,
    0x0003003e, 0x00000013, 0x0000000e, 0x0004003d, 0x00000005, 0x00000014, 0x00000013, 0x00070050,
    0x00000007, 0x00000015, 0x00000014, 0x00000014, 0x00000014, 0x00000014, 0x00040041, 0x00000009,
    0x00000016, 0x00000002, 0x0003003e, 0x00000016, 0x00000014, 0x000100fd, 0x00010038,
};
static const size_t zinklike_count = sizeof(zinklike) / sizeof(uint32_t);

static const uint32_t nonuniform[] = {
    0x07230203, 0x00010600, 0x00070000, 0x00000009, 0x00000000, 0x00020011, 0x00000001, 0x00020011,
    0x000014b5, 0x0003000e, 0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d,
    0x00000000, 0x00000002, 0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e,
    0x00000000, 0x00020013, 0x00000003, 0x00030016, 0x00000004, 0x00000020, 0x00040020, 0x00000005,
    0x00000003, 0x00000004, 0x0004003b, 0x00000005, 0x00000002, 0x00000003, 0x0004002b, 0x00000004,
    0x00000006, 0x3f800000, 0x00030021, 0x00000007, 0x00000003, 0x00050036, 0x00000003, 0x00000001,
    0x00000000, 0x00000007, 0x000200f8, 0x00000008, 0x0003003e, 0x00000002, 0x00000006, 0x000100fd,
    0x00010038,
};
static const size_t nonuniform_count = sizeof(nonuniform) / sizeof(uint32_t);

static const uint32_t nonuniform_extension[] = {
    0x07230203, 0x00010600, 0x00070000, 0x00000009, 0x00000000, 0x00020011, 0x00000001, 0x00020011,
    0x000014b5, 0x0008000a, 0x5f565053, 0x5f545845, 0x63736564, 0x74706972, 0x695f726f, 0x7865646e,
    0x00676e69, 0x0003000e, 0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d,
    0x00000000, 0x00000002, 0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e,
    0x00000000, 0x00020013, 0x00000003, 0x00030016, 0x00000004, 0x00000020, 0x00040020, 0x00000005,
    0x00000003, 0x00000004, 0x0004003b, 0x00000005, 0x00000002, 0x00000003, 0x0004002b, 0x00000004,
    0x00000006, 0x3f800000, 0x00030021, 0x00000007, 0x00000003, 0x00050036, 0x00000003, 0x00000001,
    0x00000000, 0x00000007, 0x000200f8, 0x00000008, 0x0003003e, 0x00000002, 0x00000006, 0x000100fd,
    0x00010038,
};
static const size_t nonuniform_extension_count = sizeof(nonuniform_extension) / sizeof(uint32_t);

static const uint32_t select_struct[] = {
    0x07230203, 0x00010600, 0x00070000, 0x00000011, 0x00000000, 0x00020011, 0x00000001, 0x0003000e,
    0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d, 0x00000000, 0x00000002,
    0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e, 0x00000000, 0x00020013,
    0x00000003, 0x00020014, 0x00000004, 0x00030016, 0x00000005, 0x00000020, 0x0004001e, 0x00000006,
    0x00000005, 0x00000005, 0x00040020, 0x00000007, 0x00000003, 0x00000005, 0x0004003b, 0x00000007,
    0x00000002, 0x00000003, 0x0004002b, 0x00000005, 0x00000008, 0x3f800000, 0x0004002b, 0x00000005,
    0x00000009, 0x00000000, 0x00030029, 0x00000004, 0x0000000a, 0x0005002c, 0x00000006, 0x0000000b,
    0x00000008, 0x00000009, 0x0005002c, 0x00000006, 0x0000000c, 0x00000009, 0x00000008, 0x00030021,
    0x0000000d, 0x00000003, 0x00050036, 0x00000003, 0x00000001, 0x00000000, 0x0000000d, 0x000200f8,
    0x0000000e, 0x000600a9, 0x00000006, 0x0000000f, 0x0000000a, 0x0000000b, 0x0000000c, 0x00050051,
    0x00000005, 0x00000010, 0x0000000f, 0x00000000, 0x0003003e, 0x00000002, 0x00000010, 0x000100fd,
    0x00010038,
};
static const size_t select_struct_count = sizeof(select_struct) / sizeof(uint32_t);

static const uint32_t select_scalar[] = {
    0x07230203, 0x00010600, 0x00070000, 0x0000000d, 0x00000000, 0x00020011, 0x00000001, 0x0003000e,
    0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000001, 0x6e69616d, 0x00000000, 0x00000002,
    0x00030010, 0x00000001, 0x00000007, 0x00040047, 0x00000002, 0x0000001e, 0x00000000, 0x00020013,
    0x00000003, 0x00020014, 0x00000004, 0x00030016, 0x00000005, 0x00000020, 0x00040020, 0x00000006,
    0x00000003, 0x00000005, 0x0004003b, 0x00000006, 0x00000002, 0x00000003, 0x0004002b, 0x00000005,
    0x00000007, 0x3f800000, 0x0004002b, 0x00000005, 0x00000008, 0x00000000, 0x00030029, 0x00000004,
    0x00000009, 0x00030021, 0x0000000a, 0x00000003, 0x00050036, 0x00000003, 0x00000001, 0x00000000,
    0x0000000a, 0x000200f8, 0x0000000b, 0x000600a9, 0x00000005, 0x0000000c, 0x00000009, 0x00000007,
    0x00000008, 0x0003003e, 0x00000002, 0x0000000c, 0x000100fd, 0x00010038,
};
static const size_t select_scalar_count = sizeof(select_scalar) / sizeof(uint32_t);

static const uint32_t nonsemantic[] = {
    0x07230203, 0x00010600, 0x00070000, 0x0000000c, 0x00000000, 0x00020011, 0x00000001, 0x0008000b,
    0x00000001, 0x536e6f4e, 0x6e616d65, 0x2e636974, 0x75626544, 0x69725067, 0x0066746e, 0x0003000e,
    0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000002, 0x6e69616d, 0x00000000, 0x00000003,
    0x00030010, 0x00000002, 0x00000007, 0x00030007, 0x00000004, 0x00000078, 0x00040047, 0x00000003,
    0x0000001e, 0x00000000, 0x00020013, 0x00000005, 0x00030016, 0x00000006, 0x00000020, 0x00040020,
    0x00000007, 0x00000003, 0x00000006, 0x0004003b, 0x00000007, 0x00000003, 0x00000003, 0x0004002b,
    0x00000006, 0x00000008, 0x3f800000, 0x00030021, 0x00000009, 0x00000005, 0x00050036, 0x00000005,
    0x00000002, 0x00000000, 0x00000009, 0x000200f8, 0x0000000a, 0x0006000c, 0x00000005, 0x0000000b,
    0x00000001, 0x00000001, 0x00000004, 0x0003003e, 0x00000003, 0x00000008, 0x000100fd, 0x00010038,
};
static const size_t nonsemantic_count = sizeof(nonsemantic) / sizeof(uint32_t);

static const uint32_t nonsemantic_extension[] = {
    0x07230203, 0x00010600, 0x00070000, 0x0000000c, 0x00000000, 0x00020011, 0x00000001, 0x0008000a,
    0x5f565053, 0x5f52484b, 0x5f6e6f6e, 0x616d6573, 0x6369746e, 0x666e695f, 0x0000006f, 0x0008000b,
    0x00000001, 0x536e6f4e, 0x6e616d65, 0x2e636974, 0x75626544, 0x69725067, 0x0066746e, 0x0003000e,
    0x00000000, 0x00000001, 0x0006000f, 0x00000004, 0x00000002, 0x6e69616d, 0x00000000, 0x00000003,
    0x00030010, 0x00000002, 0x00000007, 0x00030007, 0x00000004, 0x00000078, 0x00040047, 0x00000003,
    0x0000001e, 0x00000000, 0x00020013, 0x00000005, 0x00030016, 0x00000006, 0x00000020, 0x00040020,
    0x00000007, 0x00000003, 0x00000006, 0x0004003b, 0x00000007, 0x00000003, 0x00000003, 0x0004002b,
    0x00000006, 0x00000008, 0x3f800000, 0x00030021, 0x00000009, 0x00000005, 0x00050036, 0x00000005,
    0x00000002, 0x00000000, 0x00000009, 0x000200f8, 0x0000000a, 0x0006000c, 0x00000005, 0x0000000b,
    0x00000001, 0x00000001, 0x00000004, 0x0003003e, 0x00000003, 0x00000008, 0x000100fd, 0x00010038,
};
static const size_t nonsemantic_extension_count = sizeof(nonsemantic_extension) / sizeof(uint32_t);

static int failures;

static void check(int condition, const char *what)
{
    if (!condition) {
        printf("FAIL: %s\n", what);
        failures++;
    }
}

static size_t count_opcodes(const uint32_t *words, size_t count, uint32_t opcode)
{
    size_t found = 0;
    for (size_t i = 5; i < count; i += LENGTH(words[i])) {
        if (OPCODE(words[i]) == opcode)
            found++;
    }
    return found;
}

static size_t interface_size(const uint32_t *words, size_t count)
{
    for (size_t i = 5; i < count; i += LENGTH(words[i])) {
        if (OPCODE(words[i]) != SpvOpEntryPoint)
            continue;
        size_t length = LENGTH(words[i]);
        size_t name = 3;
        while (name < length) {
            uint32_t word = words[i + name];
            if (!(word & 0xff) || !(word & 0xff00) || !(word & 0xff0000) || !(word & 0xff000000))
                break;
            name++;
        }
        return length - (name + 1);
    }
    return 0;
}

static void write_module(const char *path, const struct spirv_code *code)
{
    FILE *out = fopen(path, "wb");
    if (!out) {
        printf("FAIL: %s cannot be written\n", path);
        failures++;
        return;
    }
    fwrite(code->words, sizeof(uint32_t), code->count, out);
    fclose(out);
}

static struct device test_device;
static int failed_allocations;
static int fail_after_allocations = -1;
static bool fail_allocations;
static int driver_calls;
static int driver_set_vertex_input_calls;
static bool chain_was_layer_owned;
static VkStructureType first_link;
static uint32_t driver_version;
static uint32_t driver_subgroup_size;

void *test_calloc(size_t count, size_t size)
{
    if (fail_allocations || (fail_after_allocations >= 0 && fail_after_allocations-- == 0)) {
        failed_allocations++;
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

struct device *device_from_handle(const void *dispatchable)
{
    return &test_device;
}

void layer_log(const char *format, ...)
{
}

static struct command_buffer test_cmd_state;

void *map_get(const struct handle_map *map, uint64_t key)
{
    if (map == &test_device.command_buffers && key == (uint64_t)(uintptr_t)&test_device)
        return &test_cmd_state;
    return NULL;
}

bool map_put(struct handle_map *map, uint64_t key, void *value)
{
    return true;
}

bool map_reserve(struct handle_map *map, uint32_t extra)
{
    if ((uint64_t)map->count + map->reserved + extra > UINT32_MAX)
        return false;
    map->reserved += extra;
    return true;
}

void map_unreserve(struct handle_map *map, uint32_t extra)
{
    map->reserved = map->reserved >= extra ? map->reserved - extra : 0;
}

void map_put_reserved(struct handle_map *map, uint64_t key, void *value)
{
    if (map->reserved)
        map->reserved--;
    (void)key;
    (void)value;
}

void *map_remove(struct handle_map *map, uint64_t key)
{
    return NULL;
}

void map_free(struct handle_map *map)
{
    free(map->keys);
    free(map->values);
    *map = (struct handle_map){0};
}

bool depth_pipeline_record(struct device *dev, VkPipeline pipeline, const VkGraphicsPipelineCreateInfo *info)
{
    return true;
}

static bool driver_saw_comp_extract;
static bool driver_saw_comp_dec;

static void read_stage(const VkPipelineShaderStageCreateInfo *stage, const void *app_chain)
{
    driver_calls++;
    chain_was_layer_owned = stage->pNext != app_chain;
    first_link = stage->pNext ? ((const VkBaseInStructure *)stage->pNext)->sType : VK_STRUCTURE_TYPE_MAX_ENUM;
    driver_version = 0;
    driver_subgroup_size = 0;
    driver_saw_comp_extract = false;
    driver_saw_comp_dec = false;
    for (const VkBaseInStructure *s = stage->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO)
            driver_subgroup_size = ((const VkPipelineShaderStageRequiredSubgroupSizeCreateInfo *)s)->requiredSubgroupSize;
        if (s->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO) {
            const VkShaderModuleCreateInfo *info = (const VkShaderModuleCreateInfo *)s;
            size_t n = info->codeSize / sizeof(uint32_t);
            driver_version = spirv_version(info->pCode, n);
            driver_saw_comp_extract = count_opcodes(info->pCode, n, SpvOpCompositeExtract) > 0;
            for (size_t i = 5; i < n; i += LENGTH(info->pCode[i])) {
                if (OPCODE(info->pCode[i]) == SpvOpDecorate && LENGTH(info->pCode[i]) >= 4 &&
                    info->pCode[i + 2] == SpvDecorationComponent)
                    driver_saw_comp_dec = true;
            }
        }
    }
}

static const void *expected_chain;

static VkResult VKAPI_CALL driver_compute(VkDevice device, VkPipelineCache cache, uint32_t count,
                                          const VkComputePipelineCreateInfo *infos,
                                          const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    read_stage(&infos[0].stage, expected_chain);
    return VK_SUCCESS;
}

static VkResult VKAPI_CALL driver_graphics(VkDevice device, VkPipelineCache cache, uint32_t count,
                                           const VkGraphicsPipelineCreateInfo *infos,
                                           const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    read_stage(&infos[0].pStages[0], expected_chain);
    return VK_SUCCESS;
}

static void VKAPI_CALL driver_set_vertex_input(VkCommandBuffer cmd, uint32_t binding_count,
                                               const VkVertexInputBindingDescription2EXT *bindings,
                                               uint32_t attribute_count,
                                               const VkVertexInputAttributeDescription2EXT *attributes)
{
    driver_set_vertex_input_calls++;
}

static VkResult VKAPI_CALL driver_end_command_buffer(VkCommandBuffer cmd)
{
    return VK_SUCCESS;
}

static const VkShaderModuleCreateInfo app_module = {
    .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
    .codeSize = sizeof(newer),
    .pCode = newer,
};

static const VkPipelineShaderStageRequiredSubgroupSizeCreateInfo app_subgroup = {
    .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO,
    .pNext = &app_module,
    .requiredSubgroupSize = 16,
};

static const VkApplicationInfo app_unknown = {
    .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
    .pNext = &app_module,
};

static const VkPipelineShaderStageCreateInfo app_fragment = {
    .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
    .pNext = &app_subgroup,
    .stage = VK_SHADER_STAGE_FRAGMENT_BIT,
    .pName = "main",
};

static void check_pipelines(void)
{
    VkDevice device = (VkDevice)&test_device;
    VkPipeline pipeline = VK_NULL_HANDLE;
    pthread_mutex_init(&test_device.lock, NULL);
    test_device.CreateComputePipelines = driver_compute;
    test_device.CreateGraphicsPipelines = driver_graphics;

    VkComputePipelineCreateInfo compute = {
        .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .stage = {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                  .pNext = &app_subgroup,
                  .stage = VK_SHADER_STAGE_COMPUTE_BIT,
                  .pName = "main"},
    };
    expected_chain = &app_subgroup;
    check(CreateComputePipelines(device, VK_NULL_HANDLE, 1, &compute, NULL, &pipeline) == VK_SUCCESS,
          "a compute pipeline with inline code behind another structure is created");
    check(chain_was_layer_owned, "the compute stage gets the layer's own chain");
    check(first_link == VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO,
          "the compute stage keeps its chain order");
    check(driver_subgroup_size == 16, "the compute stage keeps its required subgroup size");
    check(driver_version == 0x00010300u, "the compute stage's inline code reaches the driver as SPIR-V 1.3");
    check(app_module.pCode == newer && app_module.codeSize == sizeof(newer),
          "the application's shader module create info is untouched");
    check(compute.stage.pNext == &app_subgroup, "the application's compute stage is untouched");

    compute.stage.pNext = &app_module;
    expected_chain = &app_module;
    check(CreateComputePipelines(device, VK_NULL_HANDLE, 1, &compute, NULL, &pipeline) == VK_SUCCESS,
          "a compute pipeline with inline code first in its chain is created");
    check(chain_was_layer_owned && driver_version == 0x00010300u,
          "inline code first in the chain reaches the driver as SPIR-V 1.3");

    compute.stage.pNext = &app_unknown;
    expected_chain = &app_unknown;
    check(CreateComputePipelines(device, VK_NULL_HANDLE, 1, &compute, NULL, &pipeline) == VK_SUCCESS,
          "a compute pipeline behind an unknown structure is created");
    check(!chain_was_layer_owned && driver_version == 0x00010600u,
          "a chain the layer cannot copy reaches the driver as the application wrote it");

    VkGraphicsPipelineCreateInfo graphics = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &app_fragment,
    };
    expected_chain = &app_subgroup;
    check(CreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &graphics, NULL, &pipeline) == VK_SUCCESS,
          "a graphics pipeline with inline code behind another structure is created");
    check(chain_was_layer_owned && driver_subgroup_size == 16 && driver_version == 0x00010300u,
          "the graphics stage reaches the driver capped with its chain intact");
    check(app_fragment.pNext == &app_subgroup && graphics.pStages == &app_fragment,
          "the application's graphics stages are untouched");

    driver_calls = 0;
    failed_allocations = 0;
    fail_allocations = true;
    VkPipeline compute_outputs[2] = {(VkPipeline)(uintptr_t)1, (VkPipeline)(uintptr_t)2};
    VkPipeline graphics_outputs[2] = {(VkPipeline)(uintptr_t)1, (VkPipeline)(uintptr_t)2};
    VkResult compute_result = CreateComputePipelines(device, VK_NULL_HANDLE, 2, &compute, NULL, compute_outputs);
    VkResult graphics_result = CreateGraphicsPipelines(device, VK_NULL_HANDLE, 2, &graphics, NULL, graphics_outputs);
    fail_allocations = false;
    check(failed_allocations > 0, "the allocations were made to fail");
    check(compute_result == VK_ERROR_OUT_OF_HOST_MEMORY, "a compute pipeline without memory reports it");
    check(graphics_result == VK_ERROR_OUT_OF_HOST_MEMORY, "a graphics pipeline without memory reports it");
    check(compute_outputs[0] == VK_NULL_HANDLE && compute_outputs[1] == VK_NULL_HANDLE,
          "failed compute pipeline outputs are cleared");
    check(graphics_outputs[0] == VK_NULL_HANDLE && graphics_outputs[1] == VK_NULL_HANDLE,
          "failed graphics pipeline outputs are cleared");
    check(driver_calls == 0, "the driver is not called without memory");

    /* Scratch allocation failure during static A2R format remap unwinds prior rewrites and fails with OOM. */
    test_device.emulated = GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM;
    test_device.CmdSetVertexInputEXT = driver_set_vertex_input;
    test_device.EndCommandBuffer = driver_end_command_buffer;
    VkVertexInputBindingDivisorDescriptionEXT div_desc = {.binding = 0, .divisor = 4};
    VkBaseOutStructure div_tail = {.sType = VK_STRUCTURE_TYPE_MAX_ENUM};
    VkPipelineVertexInputDivisorStateCreateInfoEXT div_state = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT,
        .pNext = &div_tail,
        .vertexBindingDivisorCount = 1,
        .pVertexBindingDivisors = &div_desc,
    };
    VkVertexInputAttributeDescription a2r_attr = {0, 0, VK_FORMAT_A2R10G10B10_SNORM_PACK32, 0};
    VkPipelineVertexInputStateCreateInfo vi0 = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .pNext = &div_state,
    };
    VkPipelineVertexInputStateCreateInfo vi1 = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,
        .vertexAttributeDescriptionCount = 1,
        .pVertexAttributeDescriptions = &a2r_attr,
    };
    VkGraphicsPipelineCreateInfo batch[2] = {
        {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .pVertexInputState = &vi0},
        {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .pVertexInputState = &vi1},
    };
    graphics_outputs[0] = (VkPipeline)(uintptr_t)1;
    graphics_outputs[1] = (VkPipeline)(uintptr_t)2;
    driver_calls = 0;
    failed_allocations = 0;
    /* Let copies and rewrites succeed (2 calloc calls), then fail rw->vertex_attribs (3rd calloc call). */
    fail_after_allocations = 2;
    graphics_result = CreateGraphicsPipelines(device, VK_NULL_HANDLE, 2, batch, NULL, graphics_outputs);
    fail_after_allocations = -1;
    check(failed_allocations == 1, "vertex attribute scratch allocation was made to fail");
    check(graphics_result == VK_ERROR_OUT_OF_HOST_MEMORY,
          "A2R scratch OOM returns VK_ERROR_OUT_OF_HOST_MEMORY");
    check(driver_calls == 0, "A2R scratch OOM does not forward unsupported format to driver");
    check(graphics_outputs[0] == VK_NULL_HANDLE && graphics_outputs[1] == VK_NULL_HANDLE,
          "A2R scratch OOM clears pipeline outputs");
    check(vi0.pNext == &div_state && div_state.pNext == &div_tail,
          "A2R scratch OOM preserves caller pNext chain");

    /* CmdSetVertexInputEXT heap-path OOM does not forward unsupported divisor or A2R format. */
    VkVertexInputBindingDescription2EXT many_bindings[40];
    VkVertexInputAttributeDescription2EXT many_attribs[40];
    memset(many_bindings, 0, sizeof(many_bindings));
    memset(many_attribs, 0, sizeof(many_attribs));
    for (uint32_t i = 0; i < 40; i++) {
        many_bindings[i].sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_BINDING_DESCRIPTION_2_EXT;
        many_bindings[i].binding = i;
        many_bindings[i].inputRate = VK_VERTEX_INPUT_RATE_INSTANCE;
        many_bindings[i].divisor = 1;
        many_attribs[i].sType = VK_STRUCTURE_TYPE_VERTEX_INPUT_ATTRIBUTE_DESCRIPTION_2_EXT;
        many_attribs[i].location = i;
        many_attribs[i].format = VK_FORMAT_R32G32_SFLOAT;
    }
    many_bindings[39].divisor = 4;
    driver_set_vertex_input_calls = 0;
    fail_allocations = true;
    CmdSetVertexInputEXT((VkCommandBuffer)&test_device, 40, many_bindings, 1, many_attribs);
    fail_allocations = false;
    check(driver_set_vertex_input_calls == 0, "CmdSetVertexInputEXT drops call on binding heap OOM");
    check(EndCommandBuffer((VkCommandBuffer)&test_device) == VK_ERROR_OUT_OF_HOST_MEMORY,
          "EndCommandBuffer reports OOM after CmdSetVertexInputEXT binding heap failure");
    check(EndCommandBuffer((VkCommandBuffer)&test_device) == VK_SUCCESS,
          "subsequent EndCommandBuffer succeeds once OOM state is cleared");

    many_bindings[39].divisor = 1;
    many_attribs[39].format = VK_FORMAT_A2R10G10B10_SNORM_PACK32;
    driver_set_vertex_input_calls = 0;
    CmdSetVertexInputEXT((VkCommandBuffer)&test_device, 1, many_bindings, 40, many_attribs);
    check(driver_set_vertex_input_calls == 0, "CmdSetVertexInputEXT drops call with A2R10G10B10_SNORM format");
    check(EndCommandBuffer((VkCommandBuffer)&test_device) == VK_ERROR_UNKNOWN,
          "EndCommandBuffer reports VK_ERROR_UNKNOWN after CmdSetVertexInputEXT A2R10G10B10_SNORM");
    check(EndCommandBuffer((VkCommandBuffer)&test_device) == VK_SUCCESS,
          "subsequent EndCommandBuffer succeeds once error state is cleared");

    test_device.emulated = 0;
    pthread_mutex_destroy(&test_device.lock);
}

int main(int argc, char **argv)
{
    struct spirv_code capped = {0};
    check(spirv_cap_version(newer, newer_count, &capped), "a SPIR-V 1.6 module is capped");
    check(capped.words != NULL, "the capped module is there");
    if (capped.words) {
        check(capped.words[1] == 0x00010300u, "the capped module is SPIR-V 1.3");
        check(interface_size(capped.words, capped.count) == 1,
              "the entry point lists only the input and output variables");
        check(count_opcodes(capped.words, capped.count, SpvOpKill) == 1, "the discard is an OpKill");
        check(count_opcodes(capped.words, capped.count, SpvOpTerminateInvocation) == 0,
              "no OpTerminateInvocation is left");
        if (argc > 1)
            write_module(argv[1], &capped);
        free(capped.words);
    }

    struct spirv_code kept = {0};
    check(!spirv_cap_version(older, older_count, &kept), "a SPIR-V 1.3 module is left alone");
    check(kept.words == NULL, "the untouched module is not handed back");
    check(!spirv_cap_version(capability, capability_count, &kept),
          "a module with a capability from SPIR-V 1.5 is left alone");
    check(!spirv_cap_version(memory, memory_count, &kept), "a module with the Vulkan memory model is left alone");
    check(!spirv_cap_version(nonuniform, nonuniform_count, &kept),
          "a module with ShaderNonUniform and no SPV_EXT_descriptor_indexing is left alone");
    check(!spirv_cap_version(select_struct, select_struct_count, &kept),
          "a module selecting a structure is left alone");
    check(!spirv_cap_version(nonsemantic, nonsemantic_count, &kept),
          "a module importing a NonSemantic set without SPV_KHR_non_semantic_info is left alone");
    uint32_t private_readonly[sizeof(zinklike) / sizeof(uint32_t) + 3];
    size_t declaration = 5;
    while (OPCODE(zinklike[declaration]) != SpvOpTypeVoid)
        declaration += LENGTH(zinklike[declaration]);
    memcpy(private_readonly, zinklike, declaration * sizeof(uint32_t));
    private_readonly[declaration] = (3u << 16) | SpvOpDecorate;
    private_readonly[declaration + 1] = 3;
    private_readonly[declaration + 2] = SpvDecorationNonWritable;
    memcpy(private_readonly + declaration + 3, zinklike + declaration,
           (zinklike_count - declaration) * sizeof(uint32_t));
    check(!spirv_cap_version(private_readonly, zinklike_count + 3, &kept),
          "a private NonWritable variable is left alone");
    if (argc > 6) {
        struct spirv_code source = {.words = private_readonly, .count = zinklike_count + 3};
        write_module(argv[6], &source);
    }
    uint32_t converted[sizeof(zinklike) / sizeof(uint32_t) + 9];
    size_t function = declaration;
    while (OPCODE(zinklike[function]) != SpvOpFunction)
        function += LENGTH(zinklike[function]);
    memcpy(converted, zinklike, function * sizeof(uint32_t));
    const uint32_t conversion[] = {(4u << 16) | SpvOpTypeInt, 23, 32, 0,
                                   (5u << 16) | SpvOpSpecConstantOp, 23, 24, SpvOpUConvert, 15};
    memcpy(converted + function, conversion, sizeof(conversion));
    memcpy(converted + function + 9, zinklike + function, (zinklike_count - function) * sizeof(uint32_t));
    converted[3] = 25;
    check(!spirv_cap_version(converted, zinklike_count + 9, &kept),
          "a specialization UConvert without its extension is left alone");
    if (argc > 7) {
        struct spirv_code source = {.words = converted, .count = zinklike_count + 9};
        write_module(argv[7], &source);
    }
    check(kept.words == NULL, "no rejected module is handed back");

    struct spirv_code extension = {0};
    check(spirv_cap_version(nonuniform_extension, nonuniform_extension_count, &extension),
          "a module declaring SPV_EXT_descriptor_indexing for ShaderNonUniform is capped");
    if (extension.words) {
        check(extension.words[1] == 0x00010300u, "the module with the extension is SPIR-V 1.3");
        if (argc > 3)
            write_module(argv[3], &extension);
        free(extension.words);
    }

    struct spirv_code scalar = {0};
    check(spirv_cap_version(select_scalar, select_scalar_count, &scalar), "a module selecting a scalar is capped");
    if (scalar.words) {
        check(count_opcodes(scalar.words, scalar.count, SpvOpSelect) == 1, "the scalar select is kept");
        if (argc > 4)
            write_module(argv[4], &scalar);
        free(scalar.words);
    }

    struct spirv_code debug = {0};
    check(spirv_cap_version(nonsemantic_extension, nonsemantic_extension_count, &debug),
          "a module declaring SPV_KHR_non_semantic_info for its NonSemantic import is capped");
    if (debug.words) {
        check(debug.words[1] == 0x00010300u, "the module with the NonSemantic import is SPIR-V 1.3");
        if (argc > 5)
            write_module(argv[5], &debug);
        free(debug.words);
    }

    struct spirv_code guest = {0};
    check(spirv_cap_version(zinklike, zinklike_count, &guest), "a guest module with a private global is capped");
    if (guest.words) {
        check(guest.words[1] == 0x00010300u, "the guest module is SPIR-V 1.3");
        check(interface_size(guest.words, guest.count) == 1,
              "the guest module lists only the input and output variables");
        check(count_opcodes(guest.words, guest.count, SpvOpFunction) == 1, "the guest module keeps its function");
        if (argc > 2)
            write_module(argv[2], &guest);
        free(guest.words);
    }

    struct spirv_code parameter = {0};
    size_t parameter_count = sizeof(readonly_parameter) / sizeof(uint32_t);
    check(spirv_cap_version(readonly_parameter, parameter_count, &parameter),
          "a NonWritable storage buffer parameter is capped");
    if (parameter.words) {
        check(count_opcodes(parameter.words, parameter.count, SpvOpFunctionParameter) == 1,
              "the storage buffer parameter is preserved");
        if (argc > 8)
            write_module(argv[8], &parameter);
        free(parameter.words);
    }
    uint32_t incompatible_parameter[sizeof(readonly_parameter) / sizeof(uint32_t)];
    memcpy(incompatible_parameter, readonly_parameter, sizeof(readonly_parameter));
    for (size_t i = 5; i < parameter_count; i += LENGTH(incompatible_parameter[i])) {
        if (OPCODE(incompatible_parameter[i]) == SpvOpTypePointer) {
            incompatible_parameter[i + 2] = SpvStorageClassPrivate;
            check(!spirv_cap_version(incompatible_parameter, parameter_count, &kept),
                  "a NonWritable Private parameter is left alone");
            incompatible_parameter[i + 2] = SpvStorageClassFunction;
            check(!spirv_cap_version(incompatible_parameter, parameter_count, &kept),
                  "a NonWritable Function parameter is left alone");
        }
    }

    check_pipelines();

    static const uint32_t component_input_vertex[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationComponent, 3,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 4, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 8, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 8,
        (2u << 16) | SpvOpLabel, 9,
        (4u << 16) | SpvOpLoad, 3, 10, 6,
        (3u << 16) | SpvOpStore, 7, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    static const uint32_t component_input_fragment[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelFragment, 1, 0x6e69616d, 0, 6, 7,
        (3u << 16) | SpvOpExecutionMode, 1, SpvExecutionModeOriginUpperLeft,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationComponent, 3,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 4, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 8, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 8,
        (2u << 16) | SpvOpLabel, 9,
        (4u << 16) | SpvOpLoad, 3, 10, 6,
        (3u << 16) | SpvOpStore, 7, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    static const uint32_t component_input_f64[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (2u << 16) | SpvOpCapability, SpvCapabilityFloat64,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationComponent, 2,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 64,
        (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 4, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 8, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 8,
        (2u << 16) | SpvOpLabel, 9,
        (4u << 16) | SpvOpLoad, 3, 10, 6,
        (3u << 16) | SpvOpStore, 7, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    static const uint32_t component_input_shared_loc[] = {
        SpvMagicNumber, 0x00010300, 0, 15, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (8u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7, 11,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationComponent, 3,
        (4u << 16) | SpvOpDecorate, 11, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 11, SpvDecorationComponent, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 4, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 4, 11, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 8, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 8,
        (2u << 16) | SpvOpLabel, 9,
        (4u << 16) | SpvOpLoad, 3, 10, 6,
        (3u << 16) | SpvOpStore, 7, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    static const uint32_t component_input_late_vec4[] = {
        SpvMagicNumber, 0x00010300, 0, 14, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationComponent, 3,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 4, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassOutput,
        /* vec4 defined AFTER variable 6 */
        (4u << 16) | SpvOpTypeVector, 11, 3, 4,
        (3u << 16) | SpvOpTypeFunction, 8, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 8,
        (2u << 16) | SpvOpLabel, 9,
        (4u << 16) | SpvOpLoad, 3, 10, 6,
        (3u << 16) | SpvOpStore, 7, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    static const uint32_t component_input_late_ptr4[] = {
        SpvMagicNumber, 0x00010300, 0, 14, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 2,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationComponent, 3,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 11, 3, 4,
        (4u << 16) | SpvOpTypePointer, 4, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassOutput, 3,
        (4u << 16) | SpvOpVariable, 4, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassOutput,
        /* Input pointer to vec4 defined AFTER variable 6 */
        (4u << 16) | SpvOpTypePointer, 12, SpvStorageClassInput, 11,
        (3u << 16) | SpvOpTypeFunction, 8, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 8,
        (2u << 16) | SpvOpLabel, 9,
        (4u << 16) | SpvOpLoad, 3, 10, 6,
        (3u << 16) | SpvOpStore, 7, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    struct spirv_code comp_out = {0};
    check(!spirv_fix_component_inputs(newer, newer_count, &kept),
          "module without Component decoration is left alone");
    struct spirv_code frag_comp_out = {0};
    check(spirv_fix_component_inputs(component_input_fragment,
                                     sizeof(component_input_fragment) / sizeof(uint32_t), &frag_comp_out),
          "Fragment-stage Component-decorated Input variable is rewritten for Mali/Venus");
    if (frag_comp_out.words) {
        check(count_opcodes(frag_comp_out.words, frag_comp_out.count, SpvOpCompositeExtract) == 1,
              "rewritten Fragment Component input extracts its component from vec4");
        bool has_frag_comp_dec = false;
        for (size_t i = 5; i < frag_comp_out.count; i += LENGTH(frag_comp_out.words[i])) {
            if (OPCODE(frag_comp_out.words[i]) == SpvOpDecorate && LENGTH(frag_comp_out.words[i]) >= 4 &&
                frag_comp_out.words[i + 2] == SpvDecorationComponent)
                has_frag_comp_dec = true;
        }
        check(!has_frag_comp_dec, "Component decoration is removed from rewritten Fragment Input");
        free(frag_comp_out.words);
    }
    check(!spirv_fix_component_inputs(component_input_f64,
                                      sizeof(component_input_f64) / sizeof(uint32_t), &kept),
          "64-bit Component input is left alone");
    check(!spirv_fix_component_inputs(component_input_shared_loc,
                                      sizeof(component_input_shared_loc) / sizeof(uint32_t), &kept),
          "Component input sharing a Location with another input is left alone");
    check(!spirv_fix_component_inputs(component_input_late_vec4,
                                      sizeof(component_input_late_vec4) / sizeof(uint32_t), &kept),
          "Component input with reused vec4 defined after variable is left alone");
    check(!spirv_fix_component_inputs(component_input_late_ptr4,
                                      sizeof(component_input_late_ptr4) / sizeof(uint32_t), &kept),
          "Component input with reused Input ptr4 defined after variable is left alone");
    fail_allocations = true;
    check(!spirv_fix_component_inputs(component_input_vertex,
                                      sizeof(component_input_vertex) / sizeof(uint32_t), &kept),
          "Component input rewrite handles load allocation failure cleanly");
    fail_allocations = false;
    check(kept.words == NULL, "failed Component input rewrite hands nothing back");
    check(spirv_fix_component_inputs(component_input_vertex,
                                     sizeof(component_input_vertex) / sizeof(uint32_t), &comp_out),
          "Vertex-stage Component-decorated Input variable is rewritten");
    if (comp_out.words) {
        check(count_opcodes(comp_out.words, comp_out.count, SpvOpCompositeExtract) == 1,
              "rewritten Component input extracts its component from vec4");
        check(count_opcodes(comp_out.words, comp_out.count, SpvOpTypeVector) == 1,
              "rewritten Component input declares vec4 type");
        bool has_comp_dec = false;
        for (size_t i = 5; i < comp_out.count; i += LENGTH(comp_out.words[i])) {
            if (OPCODE(comp_out.words[i]) == SpvOpDecorate && LENGTH(comp_out.words[i]) >= 4 &&
                comp_out.words[i + 2] == SpvDecorationComponent)
                has_comp_dec = true;
        }
        check(!has_comp_dec, "Component decoration is removed from rewritten Input");
        if (argc > 9)
            write_module(argv[9], &comp_out);
        free(comp_out.words);
    }

    /* Inline Vertex-stage shader module with Component input is also rewritten in CreateGraphicsPipelines. */
    pthread_mutex_init(&test_device.lock, NULL);
    test_device.CreateGraphicsPipelines = driver_graphics;
    VkShaderModuleCreateInfo inline_comp_mod = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(component_input_vertex),
        .pCode = component_input_vertex,
    };
    VkPipelineShaderStageCreateInfo inline_comp_stage = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
        .pNext = &inline_comp_mod,
        .stage = VK_SHADER_STAGE_VERTEX_BIT,
        .pName = "main",
    };
    VkGraphicsPipelineCreateInfo inline_comp_gfx = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .stageCount = 1,
        .pStages = &inline_comp_stage,
    };
    VkPipeline inline_comp_pipe = VK_NULL_HANDLE;
    expected_chain = &inline_comp_mod;
    check(CreateGraphicsPipelines((VkDevice)&test_device, VK_NULL_HANDLE, 1, &inline_comp_gfx, NULL,
                                  &inline_comp_pipe) == VK_SUCCESS,
          "graphics pipeline with inline Component vertex shader succeeds");
    check(chain_was_layer_owned && driver_saw_comp_extract && !driver_saw_comp_dec,
          "inline Component vertex shader is rewritten to vec4 extract without Component decoration");
    pthread_mutex_destroy(&test_device.lock);

    /* Vertex R/B channel swap (A2R10G10B10_SNORM -> A2B10G10R10_SNORM) unit tests. */
    static const uint32_t rb_vert_vec4[] = {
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
    static const uint32_t rb_vert_vec3[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 3,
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
    static const uint32_t rb_vert_vec2_and_float[] = {
        SpvMagicNumber, 0x00010300, 0, 16, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (8u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7, 8,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 1,
        (4u << 16) | SpvOpDecorate, 8, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 2,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 9, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 10, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 9, 7, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 10, 8, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 11, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 11,
        (2u << 16) | SpvOpLabel, 12,
        (4u << 16) | SpvOpLoad, 4, 13, 6,
        (4u << 16) | SpvOpLoad, 3, 14, 7,
        (3u << 16) | SpvOpStore, 8, 13,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    static const uint32_t rb_frag_vec4[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelFragment, 1, 0x6e69616d, 0, 6, 7,
        (3u << 16) | SpvOpExecutionMode, 1, SpvExecutionModeOriginUpperLeft,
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

    check(spirv_has_vertex_stage(rb_vert_vec4, sizeof(rb_vert_vec4) / sizeof(uint32_t)),
          "spirv_has_vertex_stage returns true for vertex module");
    check(!spirv_has_vertex_stage(rb_frag_vec4, sizeof(rb_frag_vec4) / sizeof(uint32_t)),
          "spirv_has_vertex_stage returns false for fragment module");

    struct spirv_code rb_out = {0};
    check(spirv_swap_vertex_rb(rb_vert_vec4, sizeof(rb_vert_vec4) / sizeof(uint32_t), 1ull << 0, &rb_out) ==
              SPIRV_RB_REWRITTEN,
          "vec4 Vertex input R/B swap succeeds");
    if (rb_out.words) {
        check(count_opcodes(rb_out.words, rb_out.count, SpvOpVectorShuffle) == 1,
              "vec4 swap emits exactly one VectorShuffle leaving Location 1 untouched");
        bool saw_vec4_shuffle = false, loc1_load_direct = false;
        for (size_t i = 5; i < rb_out.count; i += LENGTH(rb_out.words[i])) {
            if (OPCODE(rb_out.words[i]) == SpvOpVectorShuffle && LENGTH(rb_out.words[i]) == 9 &&
                rb_out.words[i + 5] == 2 && rb_out.words[i + 6] == 1 &&
                rb_out.words[i + 7] == 0 && rb_out.words[i + 8] == 3)
                saw_vec4_shuffle = true;
            if (OPCODE(rb_out.words[i]) == SpvOpLoad && LENGTH(rb_out.words[i]) >= 4 &&
                rb_out.words[i + 3] == 7 && rb_out.words[i + 2] == 13)
                loc1_load_direct = true;
        }
        check(saw_vec4_shuffle, "vec4 VectorShuffle uses lanes 2, 1, 0, 3");
        check(loc1_load_direct, "untouched Location 1 OpLoad retains original result ID");
        if (argc > 10)
            write_module(argv[10], &rb_out);
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    check(spirv_swap_vertex_rb(rb_vert_vec3, sizeof(rb_vert_vec3) / sizeof(uint32_t), 1ull << 0, &rb_out) ==
              SPIRV_RB_REWRITTEN,
          "vec3 Vertex input R/B swap succeeds");
    if (rb_out.words) {
        bool saw_vec3_shuffle = false;
        for (size_t i = 5; i < rb_out.count; i += LENGTH(rb_out.words[i])) {
            if (OPCODE(rb_out.words[i]) == SpvOpVectorShuffle && LENGTH(rb_out.words[i]) == 8 &&
                rb_out.words[i + 5] == 2 && rb_out.words[i + 6] == 1 && rb_out.words[i + 7] == 0)
                saw_vec3_shuffle = true;
        }
        check(saw_vec3_shuffle, "vec3 VectorShuffle uses lanes 2, 1, 0");
        if (argc > 11)
            write_module(argv[11], &rb_out);
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    check(spirv_swap_vertex_rb(rb_vert_vec2_and_float, sizeof(rb_vert_vec2_and_float) / sizeof(uint32_t), 0x3ull,
                               &rb_out) == SPIRV_RB_REWRITTEN,
          "vec2 and float Vertex input R/B swap succeeds");
    if (rb_out.words) {
        bool saw_vec2_shuffle = false, saw_float_extract = false;
        for (size_t i = 5; i < rb_out.count; i += LENGTH(rb_out.words[i])) {
            if (OPCODE(rb_out.words[i]) == SpvOpVectorShuffle && LENGTH(rb_out.words[i]) == 7 &&
                rb_out.words[i + 5] == 2 && rb_out.words[i + 6] == 1)
                saw_vec2_shuffle = true;
            if (OPCODE(rb_out.words[i]) == SpvOpCompositeExtract && LENGTH(rb_out.words[i]) == 5 &&
                rb_out.words[i + 4] == 2)
                saw_float_extract = true;
        }
        check(saw_vec2_shuffle, "vec2 widened to vec4 and shuffled with lanes 2, 1");
        check(saw_float_extract, "scalar float widened to vec4 and extracted at component 2");
        if (argc > 12)
            write_module(argv[12], &rb_out);
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    check(spirv_swap_vertex_rb(rb_frag_vec4, sizeof(rb_frag_vec4) / sizeof(uint32_t), 1ull << 0, &rb_out) ==
              SPIRV_RB_NONE,
          "Fragment-stage shader at same Location returns SPIRV_RB_NONE");
    check(rb_out.words == NULL, "rejected Fragment R/B swap outputs NULL");

    static const uint32_t rb_vert_access_chain[] = {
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
    check(spirv_swap_vertex_rb(rb_vert_access_chain, sizeof(rb_vert_access_chain) / sizeof(uint32_t), 1ull << 0,
                               &rb_out) == SPIRV_RB_UNSUPPORTED,
          "Vertex input accessed via OpAccessChain returns SPIRV_RB_UNSUPPORTED");
    check(rb_out.words == NULL, "unsupported OpAccessChain R/B swap outputs NULL");

    static const uint32_t rb_vert_unused[] = {
        SpvMagicNumber, 0x00010300, 0, 11, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (6u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_unused, sizeof(rb_vert_unused) / sizeof(uint32_t), 1ull << 0, &rb_out) ==
              SPIRV_RB_NONE,
          "unused Vertex input at A2R location returns SPIRV_RB_NONE");
    check(rb_out.words == NULL, "unused Vertex input R/B swap outputs NULL");

    static const uint32_t rb_vert_vec4_array[] = {
        SpvMagicNumber, 0x00010300, 0, 18, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypeInt, 11, 32, 0,
        (4u << 16) | SpvOpConstant, 11, 12, 2,
        (4u << 16) | SpvOpTypeArray, 13, 4, 12,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 13,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpTypePointer, 14, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpConstant, 11, 15, 1,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (5u << 16) | SpvOpAccessChain, 14, 16, 6, 15,
        (4u << 16) | SpvOpLoad, 4, 17, 16,
        (3u << 16) | SpvOpStore, 7, 17,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_vec4_array, sizeof(rb_vert_vec4_array) / sizeof(uint32_t), 1ull << 1, &rb_out) ==
              SPIRV_RB_UNSUPPORTED,
          "vec4[2] array Vertex input at Location 0 spanning Location 1 returns SPIRV_RB_UNSUPPORTED");
    check(rb_out.words == NULL, "unsupported vec4[2] array R/B swap outputs NULL");
    check(spirv_swap_vertex_rb(rb_vert_vec4_array, sizeof(rb_vert_vec4_array) / sizeof(uint32_t), 1ull << 2, &rb_out) ==
              SPIRV_RB_NONE,
          "vec4[2] array Vertex input at Location 0 returns SPIRV_RB_NONE for Location 2");

    /* Major #29: literal OpVectorShuffle selector matching Input var ID 6 is NOT treated as an ID use. */
    static const uint32_t rb_vert_shuffle_lit6[] = {
        SpvMagicNumber, 0x00010300, 0, 14, 0,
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
        (9u << 16) | SpvOpVectorShuffle, 4, 12, 11, 11, 6, 1, 2, 3,
        (3u << 16) | SpvOpStore, 7, 12,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_shuffle_lit6, sizeof(rb_vert_shuffle_lit6) / sizeof(uint32_t), 1ull << 0,
                               &rb_out) == SPIRV_RB_REWRITTEN,
          "OpVectorShuffle with literal selector 6 matching Input var ID 6 returns SPIRV_RB_REWRITTEN");
    if (rb_out.words) {
        bool saw_rb_shuffle = false, saw_orig_lit6 = false;
        for (size_t i = 5; i < rb_out.count; i += LENGTH(rb_out.words[i])) {
            if (OPCODE(rb_out.words[i]) == SpvOpVectorShuffle && LENGTH(rb_out.words[i]) == 9) {
                if (rb_out.words[i + 5] == 2 && rb_out.words[i + 6] == 1 &&
                    rb_out.words[i + 7] == 0 && rb_out.words[i + 8] == 3)
                    saw_rb_shuffle = true;
                if (rb_out.words[i + 2] == 12 && rb_out.words[i + 5] == 6 &&
                    rb_out.words[i + 6] == 1 && rb_out.words[i + 7] == 2 && rb_out.words[i + 8] == 3)
                    saw_orig_lit6 = true;
            }
        }
        check(saw_rb_shuffle && saw_orig_lit6,
              "rewritten module keeps original OpVectorShuffle literal selector 6 alongside R/B shuffle");
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    /* Function-local OpVariable literal SpvStorageClassFunction (7) matching Input var ID 7 is ignored. */
    static const uint32_t rb_vert_func_var_lit7[] = {
        SpvMagicNumber, 0x00010300, 0, 14, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 7, 8,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpDecorate, 8, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 6, SpvStorageClassFunction, 3,
        (4u << 16) | SpvOpTypePointer, 9, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 7, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 9, 8, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 10, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 10,
        (2u << 16) | SpvOpLabel, 11,
        (4u << 16) | SpvOpVariable, 6, 12, SpvStorageClassFunction,
        (4u << 16) | SpvOpLoad, 4, 13, 7,
        (3u << 16) | SpvOpStore, 8, 13,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_func_var_lit7, sizeof(rb_vert_func_var_lit7) / sizeof(uint32_t), 1ull << 0,
                               &rb_out) == SPIRV_RB_REWRITTEN,
          "OpVariable with literal SpvStorageClassFunction (7) matching Input var ID 7 returns SPIRV_RB_REWRITTEN");
    if (rb_out.words) {
        check(count_opcodes(rb_out.words, rb_out.count, SpvOpVectorShuffle) == 1,
              "OpVariable Function literal test emits one VectorShuffle");
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    static const uint32_t rb_vert_group_loc[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (2u << 16) | SpvOpDecorationGroup, 12,
        (4u << 16) | SpvOpDecorate, 12, SpvDecorationLocation, 0,
        (3u << 16) | SpvOpGroupDecorate, 12, 6,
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
    check(spirv_swap_vertex_rb(rb_vert_group_loc, sizeof(rb_vert_group_loc) / sizeof(uint32_t), 1ull << 0,
                               &rb_out) == SPIRV_RB_REWRITTEN,
          "OpDecorationGroup Location 0 + OpGroupDecorate returns SPIRV_RB_REWRITTEN");
    if (rb_out.words) {
        bool saw_group_shuffle = false;
        for (size_t i = 5; i < rb_out.count; i += LENGTH(rb_out.words[i])) {
            if (OPCODE(rb_out.words[i]) == SpvOpVectorShuffle && LENGTH(rb_out.words[i]) == 9 &&
                rb_out.words[i + 5] == 2 && rb_out.words[i + 6] == 1 &&
                rb_out.words[i + 7] == 0 && rb_out.words[i + 8] == 3)
                saw_group_shuffle = true;
        }
        check(saw_group_shuffle, "group-decorated Location 0 emits swapped R/B VectorShuffle");
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    static const uint32_t rb_vert_group_comp[] = {
        SpvMagicNumber, 0x00010300, 0, 13, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpDecorationGroup, 12,
        (4u << 16) | SpvOpDecorate, 12, SpvDecorationComponent, 1,
        (3u << 16) | SpvOpGroupDecorate, 12, 6,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 3,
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
    check(spirv_swap_vertex_rb(rb_vert_group_comp, sizeof(rb_vert_group_comp) / sizeof(uint32_t), 1ull << 0,
                               &rb_out) == SPIRV_RB_UNSUPPORTED,
          "OpDecorationGroup Component 1 + OpGroupDecorate returns SPIRV_RB_UNSUPPORTED");
    check(rb_out.words == NULL, "unsupported group Component R/B swap outputs NULL");

    static const uint32_t rb_vert_group_conflict[] = {
        SpvMagicNumber, 0x00010300, 0, 16, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpDecorationGroup, 14,
        (4u << 16) | SpvOpDecorate, 14, SpvDecorationLocation, 0,
        (3u << 16) | SpvOpGroupDecorate, 14, 13,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 2,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 15, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 15, 13, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_group_conflict, sizeof(rb_vert_group_conflict) / sizeof(uint32_t), 1ull << 0,
                               &rb_out) == SPIRV_RB_UNSUPPORTED,
          "group-decorated other input at Location 0 conflicts with vec2 A2R input");
    check(rb_out.words == NULL, "group-decorated Location conflict outputs NULL");

    static const uint32_t rb_vert_group_noconflict[] = {
        SpvMagicNumber, 0x00010300, 0, 16, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpDecorationGroup, 14,
        (4u << 16) | SpvOpDecorate, 14, SpvDecorationLocation, 5,
        (3u << 16) | SpvOpGroupDecorate, 14, 13,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 2,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 15, SpvStorageClassInput, 3,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 15, 13, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_group_noconflict, sizeof(rb_vert_group_noconflict) / sizeof(uint32_t),
                               1ull << 0, &rb_out) == SPIRV_RB_REWRITTEN,
          "group-decorated other input at Location 5 does not conflict with Location 0 vec2 input");
    if (rb_out.words) {
        free(rb_out.words);
        rb_out = (struct spirv_code){0};
    }

    static const uint32_t rb_vert_group_member_struct[] = {
        SpvMagicNumber, 0x00010300, 0, 14, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (2u << 16) | SpvOpDecorationGroup, 13,
        (4u << 16) | SpvOpDecorate, 13, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpGroupMemberDecorate, 13, 12, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 4,
        (3u << 16) | SpvOpTypeStruct, 12, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 12,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_group_member_struct,
                               sizeof(rb_vert_group_member_struct) / sizeof(uint32_t), 1ull << 0, &rb_out) ==
              SPIRV_RB_UNSUPPORTED,
          "OpGroupMemberDecorate struct member Location 0 hit returns SPIRV_RB_UNSUPPORTED");
    check(rb_out.words == NULL, "unsupported group member Location R/B swap outputs NULL");

    static const uint32_t rb_vert_group_member_conflict[] = {
        SpvMagicNumber, 0x00010300, 0, 16, 0,
        (2u << 16) | SpvOpCapability, SpvCapabilityShader,
        (3u << 16) | SpvOpMemoryModel, SpvAddressingModelLogical, SpvMemoryModelGLSL450,
        (7u << 16) | SpvOpEntryPoint, SpvExecutionModelVertex, 1, 0x6e69616d, 0, 6, 7,
        (4u << 16) | SpvOpDecorate, 6, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpDecorationGroup, 15,
        (4u << 16) | SpvOpDecorate, 15, SpvDecorationLocation, 0,
        (4u << 16) | SpvOpGroupMemberDecorate, 15, 12, 0,
        (4u << 16) | SpvOpDecorate, 7, SpvDecorationLocation, 0,
        (2u << 16) | SpvOpTypeVoid, 2,
        (3u << 16) | SpvOpTypeFloat, 3, 32,
        (4u << 16) | SpvOpTypeVector, 4, 3, 2,
        (3u << 16) | SpvOpTypeStruct, 12, 4,
        (4u << 16) | SpvOpTypePointer, 5, SpvStorageClassInput, 4,
        (4u << 16) | SpvOpTypePointer, 14, SpvStorageClassInput, 12,
        (4u << 16) | SpvOpTypePointer, 8, SpvStorageClassOutput, 4,
        (4u << 16) | SpvOpVariable, 5, 6, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 14, 13, SpvStorageClassInput,
        (4u << 16) | SpvOpVariable, 8, 7, SpvStorageClassOutput,
        (3u << 16) | SpvOpTypeFunction, 9, 2,
        (5u << 16) | SpvOpFunction, 2, 1, 0, 9,
        (2u << 16) | SpvOpLabel, 10,
        (4u << 16) | SpvOpLoad, 4, 11, 6,
        (3u << 16) | SpvOpStore, 7, 11,
        (1u << 16) | SpvOpReturn,
        (1u << 16) | SpvOpFunctionEnd,
    };
    check(spirv_swap_vertex_rb(rb_vert_group_member_conflict,
                               sizeof(rb_vert_group_member_conflict) / sizeof(uint32_t), 1ull << 0, &rb_out) ==
              SPIRV_RB_UNSUPPORTED,
          "OpGroupMemberDecorate struct member Location 0 conflicts with vec2 A2R input");
    check(rb_out.words == NULL, "group member Location conflict outputs NULL");

    if (failures)
        printf("%d check(s) failed\n", failures);
    else
        printf("mali compat spirv ok\n");
    return failures ? 1 : 0;
}
