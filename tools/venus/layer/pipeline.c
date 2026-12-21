#include "mali_compat.h"

#include <stdlib.h>
#include <string.h>

#define HANDLE(h) ((uint64_t)(uintptr_t)(h))
#define MAX_STAGES 8
#define MAX_LINKS 8
#define VERTEX_INPUT_STACK_MAX 32

enum {
    WARN_DIVISOR = 1u << 0,
    WARN_A2R_SNORM = 1u << 1,
    WARN_DYN_DIVISOR = 1u << 2,
    WARN_DYN_A2R_SNORM = 1u << 3,
    WARN_COMP_INPUT = 1u << 4,
};

static uint32_t pipeline_warned;

static bool warn_once(uint32_t bit)
{
    return (__atomic_fetch_or(&pipeline_warned, bit, __ATOMIC_RELAXED) & bit) == 0;
}

static void log_spirv_version(const char *what, const uint32_t *words, size_t count)
{
    uint32_t version = spirv_version(words, count);
    layer_log("shader module: SPIR-V %u.%u %s (%zu words)", (version >> 16) & 0xff, (version >> 8) & 0xff, what, count);
}

/* A module with distances goes to the driver without them; its original stays here, for the
 * pipeline that can emulate its clip distances. */
VKAPI_ATTR VkResult VKAPI_CALL CreateShaderModule(VkDevice device, const VkShaderModuleCreateInfo *info,
                                                  const VkAllocationCallbacks *allocator, VkShaderModule *module)
{
    struct device *dev = device_from_handle(device);
    size_t count = info->codeSize / sizeof(uint32_t);
    struct spirv_code capped = {0};
    bool have_capped = spirv_cap_version(info->pCode, count, &capped);
    if (have_capped)
        log_spirv_version("lowered to 1.3", info->pCode, count);
    else if (spirv_version(info->pCode, count) > 0x00010300u)
        log_spirv_version("left as it is", info->pCode, count);
    const uint32_t *code = have_capped ? capped.words : info->pCode;
    size_t words = have_capped ? capped.count : count;

    struct spirv_code single = {0};
    if ((dev->emulated & GAP_DUAL_SRC_BLEND) && spirv_uses_dual_source(code, words)) {
        if (spirv_strip_dual_source(code, words, &single)) {
            code = single.words;
            words = single.count;
        } else {
            layer_log("could not take the second blend source out of a shader module");
        }
    }

    struct spirv_code comp = {0};
    if (spirv_fix_component_inputs(code, words, &comp)) {
        if (warn_once(WARN_COMP_INPUT))
            layer_log("emulating Component-decorated stage input(s) as vec4 extract");
        code = comp.words;
        words = comp.count;
    }

    struct spirv_code stripped = {0};
    bool have_stripped = false;
    if ((dev->emulated & GAPS_SHADER) && spirv_uses_distances(code, words)) {
        have_stripped = spirv_strip_distances(code, words, &stripped);
        if (!have_stripped)
            layer_log("could not take the clip and cull distances out of a shader module");
    }
    if (!have_stripped && code == info->pCode)
        return dev->CreateShaderModule(device, info, allocator, module);

    VkShaderModuleCreateInfo copy = *info;
    copy.pCode = have_stripped ? stripped.words : code;
    copy.codeSize = (have_stripped ? stripped.count : words) * sizeof(uint32_t);
    VkResult result = dev->CreateShaderModule(device, &copy, allocator, module);
    if (result != VK_SUCCESS || !have_stripped) {
        free(capped.words);
        free(single.words);
        free(comp.words);
        free(stripped.words);
        return result;
    }

    struct spirv_code *original = malloc(sizeof(*original));
    if (original)
        original->words = malloc(words * sizeof(uint32_t));
    if (!original || !original->words) {
        free(original);
        dev->DestroyShaderModule(device, *module, allocator);
        *module = VK_NULL_HANDLE;
        free(capped.words);
        free(single.words);
        free(comp.words);
        free(stripped.words);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    original->count = words;
    memcpy(original->words, code, words * sizeof(uint32_t));
    pthread_mutex_lock(&dev->lock);
    bool stored = map_put(&dev->shader_modules, HANDLE(*module), original);
    pthread_mutex_unlock(&dev->lock);
    free(capped.words);
    free(single.words);
    free(comp.words);
    free(stripped.words);
    if (!stored) {
        free(original->words);
        free(original);
        dev->DestroyShaderModule(device, *module, allocator);
        *module = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    return VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL DestroyShaderModule(VkDevice device, VkShaderModule module,
                                               const VkAllocationCallbacks *allocator)
{
    struct device *dev = device_from_handle(device);
    pthread_mutex_lock(&dev->lock);
    struct spirv_code *original = map_remove(&dev->shader_modules, HANDLE(module));
    pthread_mutex_unlock(&dev->lock);
    if (original) {
        free(original->words);
        free(original);
    }
    dev->DestroyShaderModule(device, module, allocator);
}

struct stage_code {
    const uint32_t *words;
    size_t count;
    /* The application's own, when the code comes inline in the stage. */
    const VkShaderModuleCreateInfo *inline_info;
    /* A module whose distances were already taken out at creation. */
    bool stripped_module;
    struct spirv_code capped;
};

static void find_stage_code(struct device *dev, const VkPipelineShaderStageCreateInfo *stage, struct stage_code *code)
{
    memset(code, 0, sizeof(*code));
    for (const VkBaseInStructure *s = stage->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO) {
            code->inline_info = (const VkShaderModuleCreateInfo *)s;
            code->words = code->inline_info->pCode;
            code->count = code->inline_info->codeSize / sizeof(uint32_t);
            if (spirv_cap_version(code->words, code->count, &code->capped)) {
                log_spirv_version("lowered to 1.3", code->words, code->count);
                code->words = code->capped.words;
                code->count = code->capped.count;
            } else if (spirv_version(code->words, code->count) > 0x00010300u) {
                log_spirv_version("left as it is", code->words, code->count);
            }
            return;
        }
    }
    if (stage->module == VK_NULL_HANDLE)
        return;
    pthread_mutex_lock(&dev->lock);
    struct spirv_code *original = map_get(&dev->shader_modules, HANDLE(stage->module));
    pthread_mutex_unlock(&dev->lock);
    if (original) {
        code->words = original->words;
        code->count = original->count;
        code->stripped_module = true;
    }
}

union stage_link {
    VkBaseInStructure base;
    VkDebugUtilsObjectNameInfoEXT name;
    VkPipelineRobustnessCreateInfo robustness;
    VkPipelineShaderStageModuleIdentifierCreateInfoEXT identifier;
    VkPipelineShaderStageRequiredSubgroupSizeCreateInfo subgroup;
    VkShaderModuleValidationCacheCreateInfoEXT validation_cache;
};

struct pipeline_rewrite {
    VkPipelineRasterizationStateCreateInfo rasterization;
    VkPipelineColorBlendStateCreateInfo blend;
    VkPipelineColorBlendAttachmentState *attachments;
    /* VK_EXT_depth_clip_enable's state, taken out of the application's chain for the call. */
    VkBaseOutStructure *clip_prev, *clip_node;
    VkPipelineVertexInputStateCreateInfo vertex_input;
    VkVertexInputAttributeDescription *vertex_attribs;
    VkPipelineViewportStateCreateInfo viewport;
    VkPipelineDepthStencilStateCreateInfo depth_stencil;
    VkPipelineShaderStageCreateInfo stages[MAX_STAGES];
    VkShaderModuleCreateInfo modules[MAX_STAGES];
    struct spirv_code code[MAX_STAGES];
    struct spirv_code single[MAX_STAGES];
    struct spirv_code comp[MAX_STAGES];
    VkShaderModule temporary[MAX_STAGES];
    union stage_link links[MAX_STAGES][MAX_LINKS];
};

static size_t link_size(VkStructureType type)
{
    switch (type) {
    case VK_STRUCTURE_TYPE_DEBUG_UTILS_OBJECT_NAME_INFO_EXT:
        return sizeof(VkDebugUtilsObjectNameInfoEXT);
    case VK_STRUCTURE_TYPE_PIPELINE_ROBUSTNESS_CREATE_INFO:
        return sizeof(VkPipelineRobustnessCreateInfo);
    case VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_MODULE_IDENTIFIER_CREATE_INFO_EXT:
        return sizeof(VkPipelineShaderStageModuleIdentifierCreateInfoEXT);
    case VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_REQUIRED_SUBGROUP_SIZE_CREATE_INFO:
        return sizeof(VkPipelineShaderStageRequiredSubgroupSizeCreateInfo);
    case VK_STRUCTURE_TYPE_SHADER_MODULE_VALIDATION_CACHE_CREATE_INFO_EXT:
        return sizeof(VkShaderModuleValidationCacheCreateInfoEXT);
    default:
        return 0;
    }
}

static bool link_inline_code(VkPipelineShaderStageCreateInfo *stage, struct pipeline_rewrite *rw,
                             const struct stage_code *code, uint32_t i)
{
    union stage_link *links = rw->links[i];
    const VkBaseInStructure **next = (const VkBaseInStructure **)&stage->pNext;
    uint32_t used = 0;
    for (const VkBaseInStructure *s = stage->pNext; s != (const VkBaseInStructure *)code->inline_info;
         s = s->pNext) {
        size_t size = link_size(s->sType);
        if (!size || used == MAX_LINKS)
            return false;
        memcpy(&links[used], s, size);
        *next = &links[used].base;
        next = (const VkBaseInStructure **)&links[used].base.pNext;
        used++;
    }
    rw->modules[i] = *code->inline_info;
    rw->modules[i].pCode = rw->code[i].words;
    rw->modules[i].codeSize = rw->code[i].count * sizeof(uint32_t);
    *next = (const VkBaseInStructure *)&rw->modules[i];
    return true;
}

static void use_stage_code(struct device *dev, VkPipelineShaderStageCreateInfo *stage, struct pipeline_rewrite *rw,
                           const struct stage_code *code, uint32_t i)
{
    const struct spirv_code *out = &rw->code[i];
    if (code->inline_info) {
        const void *app_chain = stage->pNext;
        if (!link_inline_code(stage, rw, code, i)) {
            stage->pNext = app_chain;
            layer_log("could not rewrite a pipeline stage's inline shader code");
        }
    } else {
        VkShaderModuleCreateInfo module_info = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = out->count * sizeof(uint32_t),
            .pCode = out->words,
        };
        if (dev->CreateShaderModule(dev->handle, &module_info, NULL, &rw->temporary[i]) == VK_SUCCESS)
            stage->module = rw->temporary[i];
    }
}

static void use_code(struct device *dev, VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw,
                     const struct stage_code *code, uint32_t i)
{
    if (info->pStages != rw->stages) {
        memcpy(rw->stages, info->pStages, info->stageCount * sizeof(*rw->stages));
        info->pStages = rw->stages;
    }
    use_stage_code(dev, &rw->stages[i], rw, code, i);
}

static int stage_index(const VkGraphicsPipelineCreateInfo *info, VkShaderStageFlagBits stage)
{
    for (uint32_t i = 0; i < info->stageCount; i++) {
        if (info->pStages[i].stage == stage)
            return (int)i;
    }
    return -1;
}

/*
 * Clip distances are emulated when the last stage before rasterization is the only one that
 * hands them on: a vertex shader feeding a geometry shader would need a varying of its own.
 * Anywhere else they are dropped, along with every cull distance.
 */
static void rewrite_shaders(struct device *dev, VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw)
{
    uint32_t n = info->stageCount;
    if (!n || n > MAX_STAGES || !info->pStages)
        return;
    struct stage_code code[MAX_STAGES];
    bool uses[MAX_STAGES];
    bool any = false;
    bool distances = (dev->emulated & GAPS_SHADER) != 0;
    for (uint32_t i = 0; i < n; i++) {
        find_stage_code(dev, &info->pStages[i], &code[i]);
        if ((dev->emulated & GAP_DUAL_SRC_BLEND) && code[i].inline_info && code[i].words &&
            spirv_uses_dual_source(code[i].words, code[i].count)) {
            if (spirv_strip_dual_source(code[i].words, code[i].count, &rw->single[i])) {
                code[i].words = rw->single[i].words;
                code[i].count = rw->single[i].count;
            } else {
                layer_log("could not take the second blend source out of a pipeline's shader");
            }
        }
        if (code[i].inline_info && code[i].words &&
            spirv_fix_component_inputs(code[i].words, code[i].count, &rw->comp[i])) {
            if (warn_once(WARN_COMP_INPUT))
                layer_log("emulating Component-decorated stage input(s) as vec4 extract");
            code[i].words = rw->comp[i].words;
            code[i].count = rw->comp[i].count;
        }
        uses[i] = distances && code[i].words && spirv_uses_distances(code[i].words, code[i].count);
        any |= uses[i];
    }

    if (any) {
        int producer = stage_index(info, VK_SHADER_STAGE_GEOMETRY_BIT);
        if (producer < 0)
            producer = stage_index(info, VK_SHADER_STAGE_TESSELLATION_EVALUATION_BIT);
        if (producer < 0)
            producer = stage_index(info, VK_SHADER_STAGE_VERTEX_BIT);
        int consumer = stage_index(info, VK_SHADER_STAGE_FRAGMENT_BIT);
        bool emulate = (dev->emulated & GAP_CLIP_DISTANCE) && producer >= 0 && consumer >= 0 && uses[producer] &&
                       code[consumer].words;
        for (uint32_t i = 0; i < n && emulate; i++) {
            if ((int)i != producer && (int)i != consumer && uses[i])
                emulate = false;
        }
        if (emulate) {
            struct clip_info produced, consumed;
            spirv_clip_info(code[producer].words, code[producer].count, CLIP_PRODUCER, &produced);
            spirv_clip_info(code[consumer].words, code[consumer].count, CLIP_CONSUMER, &consumed);
            uint32_t location = produced.locations_used > consumed.locations_used ? produced.locations_used
                                                                                   : consumed.locations_used;
            emulate = produced.has_clip && location != UINT32_MAX &&
                      location + produced.clip_count <= dev->max_varying_locations &&
                      spirv_emulate_clip(code[producer].words, code[producer].count, CLIP_PRODUCER, location,
                                         produced.clip_count, &rw->code[producer]) &&
                      spirv_emulate_clip(code[consumer].words, code[consumer].count, CLIP_CONSUMER, location,
                                         produced.clip_count, &rw->code[consumer]);
            if (!emulate) {
                free(rw->code[producer].words);
                free(rw->code[consumer].words);
                rw->code[producer] = rw->code[consumer] = (struct spirv_code){0};
            }
        }
    }

    for (uint32_t i = 0; i < n; i++) {
        if (!rw->code[i].words && uses[i] && !code[i].stripped_module &&
            !spirv_strip_distances(code[i].words, code[i].count, &rw->code[i])) {
            layer_log("could not take the clip and cull distances out of a pipeline's shader");
        }
        if (!rw->code[i].words && rw->comp[i].words) {
            rw->code[i] = rw->comp[i];
            rw->comp[i] = (struct spirv_code){0};
        }
        if (!rw->code[i].words && rw->single[i].words) {
            rw->code[i] = rw->single[i];
            rw->single[i] = (struct spirv_code){0};
        }
        if (!rw->code[i].words && code[i].capped.words) {
            rw->code[i] = code[i].capped;
            code[i].capped.words = NULL;
        }
        if (rw->code[i].words)
            use_code(dev, info, rw, &code[i], i);
        free(code[i].capped.words);
    }
}

static bool single_source(VkBlendFactor *factor)
{
    switch (*factor) {
    case VK_BLEND_FACTOR_SRC1_COLOR:
    case VK_BLEND_FACTOR_SRC1_ALPHA:
        *factor = VK_BLEND_FACTOR_SRC_ALPHA;
        return true;
    case VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR:
    case VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA:
        *factor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        return true;
    default:
        return false;
    }
}

static bool single_source_equation(VkBlendFactor *src_color, VkBlendFactor *dst_color, VkBlendFactor *src_alpha,
                                   VkBlendFactor *dst_alpha)
{
    bool changed = single_source(src_color);
    changed |= single_source(dst_color);
    changed |= single_source(src_alpha);
    changed |= single_source(dst_alpha);
    return changed;
}

static bool rewrite_blend(const VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw)
{
    const VkPipelineColorBlendStateCreateInfo *blend = info->pColorBlendState;
    if (!blend || !blend->pAttachments || !blend->attachmentCount)
        return true;
    rw->attachments = calloc(blend->attachmentCount, sizeof(*rw->attachments));
    if (!rw->attachments)
        return false;
    memcpy(rw->attachments, blend->pAttachments, blend->attachmentCount * sizeof(*rw->attachments));
    bool changed = false;
    for (uint32_t i = 0; i < blend->attachmentCount; i++) {
        VkPipelineColorBlendAttachmentState *a = &rw->attachments[i];
        changed |= single_source_equation(&a->srcColorBlendFactor, &a->dstColorBlendFactor, &a->srcAlphaBlendFactor,
                                          &a->dstAlphaBlendFactor);
    }
    if (!changed) {
        free(rw->attachments);
        rw->attachments = NULL;
        return true;
    }
    rw->blend = *blend;
    rw->blend.pAttachments = rw->attachments;
    return true;
}

enum {
    LIB_VERTEX_INPUT = 1u << 0,
    LIB_MESH_SHADER = 1u << 1,
};

static uintptr_t linked_library_flags(struct device *dev, const VkGraphicsPipelineCreateInfo *info)
{
    uintptr_t flags = 0;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR) {
            const VkPipelineLibraryCreateInfoKHR *libs = (const VkPipelineLibraryCreateInfoKHR *)s;
            if (libs->libraryCount && libs->pLibraries) {
                pthread_mutex_lock(&dev->lock);
                for (uint32_t i = 0; i < libs->libraryCount; i++)
                    flags |= (uintptr_t)map_get(&dev->pipeline_libraries, HANDLE(libs->pLibraries[i]));
                pthread_mutex_unlock(&dev->lock);
            }
        }
    }
    return flags;
}

static uintptr_t local_library_flags(const VkGraphicsPipelineCreateInfo *info)
{
    uintptr_t flags = 0;
    if (info->pStages) {
        for (uint32_t i = 0; i < info->stageCount; i++) {
            if (info->pStages[i].stage == VK_SHADER_STAGE_MESH_BIT_EXT)
                flags |= LIB_MESH_SHADER;
        }
    }
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT) {
            const VkGraphicsPipelineLibraryCreateInfoEXT *gpl =
                (const VkGraphicsPipelineLibraryCreateInfoEXT *)s;
            if (gpl->flags & VK_GRAPHICS_PIPELINE_LIBRARY_VERTEX_INPUT_INTERFACE_BIT_EXT)
                flags |= LIB_VERTEX_INPUT;
        }
    }
    return flags;
}

VkPipelineCreateFlags2 pipeline_create_flags(const VkGraphicsPipelineCreateInfo *info)
{
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO)
            return ((const VkPipelineCreateFlags2CreateInfo *)s)->flags;
    }
    return (VkPipelineCreateFlags2)info->flags;
}

static bool record_pipeline_library(struct device *dev, VkPipeline pipeline, const VkGraphicsPipelineCreateInfo *info)
{
    if (!(pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR) || pipeline == VK_NULL_HANDLE)
        return true;
    uintptr_t flags = local_library_flags(info) | linked_library_flags(dev, info);
    if (!flags)
        return true;
    pthread_mutex_lock(&dev->lock);
    bool ok = map_put(&dev->pipeline_libraries, HANDLE(pipeline), (void *)flags);
    pthread_mutex_unlock(&dev->lock);
    return ok;
}

void pipeline_library_forget(struct device *dev, VkPipeline pipeline)
{
    pthread_mutex_lock(&dev->lock);
    map_remove(&dev->pipeline_libraries, HANDLE(pipeline));
    pthread_mutex_unlock(&dev->lock);
}

static bool uses_static_vertex_input(struct device *dev, const VkGraphicsPipelineCreateInfo *info)
{
    if (!info->pVertexInputState)
        return false;
    if (info->pDynamicState && info->pDynamicState->pDynamicStates) {
        for (uint32_t i = 0; i < info->pDynamicState->dynamicStateCount; i++) {
            if (info->pDynamicState->pDynamicStates[i] == VK_DYNAMIC_STATE_VERTEX_INPUT_EXT)
                return false;
        }
    }
    uintptr_t local = local_library_flags(info);
    uintptr_t linked = linked_library_flags(dev, info);
    if ((local | linked) & LIB_MESH_SHADER)
        return false;
    if (linked & LIB_VERTEX_INPUT)
        return false;
    if (pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR)
        return (local & LIB_VERTEX_INPUT) != 0;
    return true;
}

static VkResult rewrite_pipeline(struct device *dev, VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw)
{
    if ((dev->emulated & GAP_FILL_MODE) && info->pRasterizationState &&
        info->pRasterizationState->polygonMode != VK_POLYGON_MODE_FILL) {
        rw->rasterization = *info->pRasterizationState;
        rw->rasterization.polygonMode = VK_POLYGON_MODE_FILL;
        info->pRasterizationState = &rw->rasterization;
    }
    /* No VK_EXT_depth_clip_enable: depth clipping off is the nearest the driver has as depth clamp. */
    if ((dev->emulated & GAP_DEPTH_CLIP) && info->pRasterizationState) {
        VkBaseOutStructure *prev = (VkBaseOutStructure *)info->pRasterizationState;
        while (prev->pNext && prev->pNext->sType != VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_DEPTH_CLIP_STATE_CREATE_INFO_EXT)
            prev = prev->pNext;
        VkBaseOutStructure *node = prev->pNext;
        if (node) {
            bool clip = ((VkPipelineRasterizationDepthClipStateCreateInfoEXT *)node)->depthClipEnable;
            if (info->pRasterizationState != &rw->rasterization) {
                rw->rasterization = *info->pRasterizationState;
                if (prev == (VkBaseOutStructure *)info->pRasterizationState)
                    prev = (VkBaseOutStructure *)&rw->rasterization;
                info->pRasterizationState = &rw->rasterization;
            }
            if (!clip)
                rw->rasterization.depthClampEnable = VK_TRUE;
            if (prev != (VkBaseOutStructure *)&rw->rasterization) {
                rw->clip_prev = prev;
                rw->clip_node = node;
            }
            prev->pNext = node->pNext;
        }
    }
    if ((dev->emulated & GAP_MULTI_VIEWPORT) && info->pViewportState &&
        (info->pViewportState->viewportCount > 1 || info->pViewportState->scissorCount > 1)) {
        rw->viewport = *info->pViewportState;
        if (rw->viewport.viewportCount > 1)
            rw->viewport.viewportCount = 1;
        if (rw->viewport.scissorCount > 1)
            rw->viewport.scissorCount = 1;
        info->pViewportState = &rw->viewport;
    }
    if ((dev->emulated & GAP_DEPTH_OP) && info->pDepthStencilState && !info->pDepthStencilState->depthTestEnable &&
        info->pDepthStencilState->depthCompareOp != VK_COMPARE_OP_ALWAYS) {
        bool dynamic = false;
        for (uint32_t i = 0; info->pDynamicState && i < info->pDynamicState->dynamicStateCount; i++) {
            VkDynamicState state = info->pDynamicState->pDynamicStates[i];
            dynamic |= state == VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE || state == VK_DYNAMIC_STATE_DEPTH_COMPARE_OP;
        }
        if (!dynamic) {
            rw->depth_stencil = *info->pDepthStencilState;
            rw->depth_stencil.depthCompareOp = VK_COMPARE_OP_ALWAYS;
            info->pDepthStencilState = &rw->depth_stencil;
        }
    }
    if (dev->emulated & GAP_DUAL_SRC_BLEND) {
        if (!rewrite_blend(info, rw))
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (rw->attachments)
            info->pColorBlendState = &rw->blend;
    }
    bool static_vi = uses_static_vertex_input(dev, info);
    if ((dev->emulated & GAP_VERTEX_DIVISOR) && static_vi) {
        const VkBaseInStructure *prev = (const VkBaseInStructure *)info->pVertexInputState;
        while (prev->pNext &&
               prev->pNext->sType != VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT)
            prev = prev->pNext;
        const VkBaseInStructure *node = prev->pNext;
        if (node) {
            if (prev != (const VkBaseInStructure *)info->pVertexInputState) {
                layer_log("cannot strip vertex divisor after unknown pVertexInputState pNext struct (sType=%d)",
                          prev->sType);
                return VK_ERROR_UNKNOWN;
            }
            const VkPipelineVertexInputDivisorStateCreateInfoEXT *div =
                (const VkPipelineVertexInputDivisorStateCreateInfoEXT *)node;
            if (div->pVertexBindingDivisors) {
                for (uint32_t i = 0; i < div->vertexBindingDivisorCount; i++) {
                    if (div->pVertexBindingDivisors[i].divisor != 1 && warn_once(WARN_DIVISOR)) {
                        layer_log("vertex attribute divisor %u clamped to 1", div->pVertexBindingDivisors[i].divisor);
                        break;
                    }
                }
            }
            if (info->pVertexInputState != &rw->vertex_input) {
                rw->vertex_input = *info->pVertexInputState;
                info->pVertexInputState = &rw->vertex_input;
            }
            rw->vertex_input.pNext = node->pNext;
        }
    }
    /* Best-effort stand-in for GL_ARB_vertex_type_2_10_10_10_rev (swaps R/B channels if ever drawn). */
    if ((dev->emulated & GAP_A2R10G10B10_SNORM) && static_vi &&
        info->pVertexInputState->vertexAttributeDescriptionCount &&
        info->pVertexInputState->pVertexAttributeDescriptions) {
        bool need_remap = false;
        for (uint32_t i = 0; i < info->pVertexInputState->vertexAttributeDescriptionCount; i++) {
            if (info->pVertexInputState->pVertexAttributeDescriptions[i].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32) {
                need_remap = true;
                break;
            }
        }
        if (need_remap) {
            uint32_t n = info->pVertexInputState->vertexAttributeDescriptionCount;
            rw->vertex_attribs = calloc(n, sizeof(*rw->vertex_attribs));
            if (!rw->vertex_attribs)
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (warn_once(WARN_A2R_SNORM))
                layer_log("remapping vertex format A2R10G10B10_SNORM to A2B10G10R10_SNORM (R/B channels swapped)");
            memcpy(rw->vertex_attribs, info->pVertexInputState->pVertexAttributeDescriptions,
                   n * sizeof(*rw->vertex_attribs));
            for (uint32_t i = 0; i < n; i++) {
                if (rw->vertex_attribs[i].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32)
                    rw->vertex_attribs[i].format = VK_FORMAT_A2B10G10R10_SNORM_PACK32;
            }
            if (info->pVertexInputState != &rw->vertex_input) {
                rw->vertex_input = *info->pVertexInputState;
                info->pVertexInputState = &rw->vertex_input;
            }
            rw->vertex_input.pVertexAttributeDescriptions = rw->vertex_attribs;
        }
    }
    rewrite_shaders(dev, info, rw);
    return VK_SUCCESS;
}

static void undo_rewrite(struct device *dev, struct pipeline_rewrite *rw)
{
    if (rw->clip_prev)
        rw->clip_prev->pNext = rw->clip_node;
    for (uint32_t i = 0; i < MAX_STAGES; i++) {
        if (rw->temporary[i] != VK_NULL_HANDLE)
            dev->DestroyShaderModule(dev->handle, rw->temporary[i], NULL);
        free(rw->code[i].words);
        free(rw->single[i].words);
        free(rw->comp[i].words);
    }
    free(rw->attachments);
    free(rw->vertex_attribs);
}

VKAPI_ATTR VkResult VKAPI_CALL CreateGraphicsPipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                       const VkGraphicsPipelineCreateInfo *infos,
                                                       const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    struct device *dev = device_from_handle(device);
    VkGraphicsPipelineCreateInfo *copies = calloc(count, sizeof(*copies));
    struct pipeline_rewrite *rewrites = calloc(count, sizeof(*rewrites));
    if (count && (!copies || !rewrites)) {
        for (uint32_t i = 0; i < count; i++)
            pipelines[i] = VK_NULL_HANDLE;
        free(copies);
        free(rewrites);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    for (uint32_t i = 0; i < count; i++) {
        copies[i] = infos[i];
        VkResult rewrite_result = rewrite_pipeline(dev, &copies[i], &rewrites[i]);
        if (rewrite_result != VK_SUCCESS) {
            for (uint32_t j = 0; j <= i; j++)
                undo_rewrite(dev, &rewrites[j]);
            for (uint32_t j = 0; j < count; j++)
                pipelines[j] = VK_NULL_HANDLE;
            free(rewrites);
            free(copies);
            return rewrite_result;
        }
    }
    VkResult result = dev->CreateGraphicsPipelines(device, cache, count, copies, allocator, pipelines);
    bool record_failed = false;
    for (uint32_t i = 0; i < count; i++) {
        undo_rewrite(dev, &rewrites[i]);
        if (!record_failed && pipelines[i] != VK_NULL_HANDLE) {
            if (dev->emulated & (GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM)) {
                if (!record_pipeline_library(dev, pipelines[i], &infos[i]))
                    record_failed = true;
            }
            if (!record_failed && (dev->emulated & GAP_DEPTH_OP)) {
                if (!depth_pipeline_record(dev, pipelines[i], &infos[i]))
                    record_failed = true;
            }
        }
    }
    if (record_failed) {
        for (uint32_t i = 0; i < count; i++) {
            if (pipelines[i] != VK_NULL_HANDLE) {
                pthread_mutex_lock(&dev->lock);
                map_remove(&dev->pipeline_libraries, HANDLE(pipelines[i]));
                map_remove(&dev->depth_pipelines, HANDLE(pipelines[i]));
                pthread_mutex_unlock(&dev->lock);
                if (dev->DestroyPipeline)
                    dev->DestroyPipeline(device, pipelines[i], allocator);
                pipelines[i] = VK_NULL_HANDLE;
            }
        }
        result = VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    free(rewrites);
    free(copies);
    return result;
}

VKAPI_ATTR VkResult VKAPI_CALL CreateComputePipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                      const VkComputePipelineCreateInfo *infos,
                                                      const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    struct device *dev = device_from_handle(device);
    VkComputePipelineCreateInfo *copies = calloc(count, sizeof(*copies));
    struct pipeline_rewrite *rewrites = calloc(count, sizeof(*rewrites));
    if (count && (!copies || !rewrites)) {
        for (uint32_t i = 0; i < count; i++)
            pipelines[i] = VK_NULL_HANDLE;
        free(copies);
        free(rewrites);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    for (uint32_t i = 0; i < count; i++) {
        copies[i] = infos[i];
        struct stage_code code;
        find_stage_code(dev, &copies[i].stage, &code);
        if (code.capped.words) {
            rewrites[i].code[0] = code.capped;
            use_stage_code(dev, &copies[i].stage, &rewrites[i], &code, 0);
        }
    }
    VkResult result = dev->CreateComputePipelines(device, cache, count, copies, allocator, pipelines);
    for (uint32_t i = 0; i < count; i++)
        undo_rewrite(dev, &rewrites[i]);
    free(rewrites);
    free(copies);
    return result;
}

/* The driver has one viewport and one scissor; anything past the first is left out. */
VKAPI_ATTR void VKAPI_CALL CmdSetViewport(VkCommandBuffer cmd, uint32_t first, uint32_t count,
                                          const VkViewport *viewports)
{
    struct device *dev = device_from_handle(cmd);
    if (first == 0 && count > 0)
        dev->CmdSetViewport(cmd, 0, 1, viewports);
}

VKAPI_ATTR void VKAPI_CALL CmdSetScissor(VkCommandBuffer cmd, uint32_t first, uint32_t count, const VkRect2D *scissors)
{
    struct device *dev = device_from_handle(cmd);
    if (first == 0 && count > 0)
        dev->CmdSetScissor(cmd, 0, 1, scissors);
}

VKAPI_ATTR void VKAPI_CALL CmdSetViewportWithCount(VkCommandBuffer cmd, uint32_t count, const VkViewport *viewports)
{
    struct device *dev = device_from_handle(cmd);
    dev->CmdSetViewportWithCount(cmd, count > 1 ? 1 : count, viewports);
}

VKAPI_ATTR void VKAPI_CALL CmdSetScissorWithCount(VkCommandBuffer cmd, uint32_t count, const VkRect2D *scissors)
{
    struct device *dev = device_from_handle(cmd);
    dev->CmdSetScissorWithCount(cmd, count > 1 ? 1 : count, scissors);
}

VKAPI_ATTR void VKAPI_CALL CmdSetColorBlendEquationEXT(VkCommandBuffer cmd, uint32_t first, uint32_t count,
                                                       const VkColorBlendEquationEXT *equations)
{
    struct device *dev = device_from_handle(cmd);
    for (uint32_t i = 0; i < count; i++) {
        VkColorBlendEquationEXT equation = equations[i];
        single_source_equation(&equation.srcColorBlendFactor, &equation.dstColorBlendFactor,
                               &equation.srcAlphaBlendFactor, &equation.dstAlphaBlendFactor);
        dev->CmdSetColorBlendEquationEXT(cmd, first + i, 1, &equation);
    }
}

void cmd_recording_oom_mark(struct device *dev, VkCommandBuffer cmd)
{
    pthread_mutex_lock(&dev->lock);
    struct command_buffer *state = map_get(&dev->command_buffers, HANDLE(cmd));
    if (state)
        state->recording_oom = true;
    pthread_mutex_unlock(&dev->lock);
}

static bool pipeline_cmd_oom_take(struct device *dev, VkCommandBuffer cmd)
{
    pthread_mutex_lock(&dev->lock);
    struct command_buffer *state = map_get(&dev->command_buffers, HANDLE(cmd));
    bool failed = state && state->recording_oom;
    if (state)
        state->recording_oom = false;
    pthread_mutex_unlock(&dev->lock);
    return failed;
}

VKAPI_ATTR VkResult VKAPI_CALL EndCommandBuffer(VkCommandBuffer cmd)
{
    struct device *dev = device_from_handle(cmd);
    bool oom = pipeline_cmd_oom_take(dev, cmd);
    VkResult result = dev->EndCommandBuffer(cmd);
    return oom ? VK_ERROR_OUT_OF_HOST_MEMORY : result;
}

VKAPI_ATTR void VKAPI_CALL CmdSetVertexInputEXT(
    VkCommandBuffer cmd, uint32_t binding_count, const VkVertexInputBindingDescription2EXT *bindings,
    uint32_t attribute_count, const VkVertexInputAttributeDescription2EXT *attributes)
{
    struct device *dev = device_from_handle(cmd);
    VkVertexInputBindingDescription2EXT bstack[VERTEX_INPUT_STACK_MAX];
    VkVertexInputAttributeDescription2EXT astack[VERTEX_INPUT_STACK_MAX];
    VkVertexInputBindingDescription2EXT *bcopy = NULL, *bheap = NULL;
    VkVertexInputAttributeDescription2EXT *acopy = NULL, *aheap = NULL;
    bool oom = false;
    if ((dev->emulated & GAP_VERTEX_DIVISOR) && binding_count && bindings) {
        for (uint32_t i = 0; i < binding_count; i++) {
            if (bindings[i].inputRate == VK_VERTEX_INPUT_RATE_INSTANCE && bindings[i].divisor != 1) {
                if (!bcopy) {
                    if (binding_count <= VERTEX_INPUT_STACK_MAX) {
                        bcopy = bstack;
                    } else {
                        bheap = calloc(binding_count, sizeof(*bheap));
                        bcopy = bheap;
                    }
                    if (!bcopy) {
                        oom = true;
                        break;
                    }
                    memcpy(bcopy, bindings, binding_count * sizeof(*bcopy));
                }
                if (warn_once(WARN_DYN_DIVISOR))
                    layer_log("dynamic vertex attribute divisor %u clamped to 1", bindings[i].divisor);
                bcopy[i].divisor = 1;
            }
        }
    }
    if (!oom && (dev->emulated & GAP_A2R10G10B10_SNORM) && attribute_count && attributes) {
        for (uint32_t i = 0; i < attribute_count; i++) {
            if (attributes[i].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32) {
                if (!acopy) {
                    if (attribute_count <= VERTEX_INPUT_STACK_MAX) {
                        acopy = astack;
                    } else {
                        aheap = calloc(attribute_count, sizeof(*aheap));
                        acopy = aheap;
                    }
                    if (!acopy) {
                        oom = true;
                        break;
                    }
                    memcpy(acopy, attributes, attribute_count * sizeof(*acopy));
                }
                if (warn_once(WARN_DYN_A2R_SNORM))
                    layer_log("remapping dynamic vertex format A2R10G10B10_SNORM to A2B10G10R10_SNORM (R/B channels swapped)");
                acopy[i].format = VK_FORMAT_A2B10G10R10_SNORM_PACK32;
            }
        }
    }
    if (oom) {
        layer_log("CmdSetVertexInputEXT: out of host memory; recording failure for EndCommandBuffer");
        cmd_recording_oom_mark(dev, cmd);
        free(bheap);
        free(aheap);
        return;
    }
    dev->CmdSetVertexInputEXT(cmd, binding_count, bcopy ? bcopy : bindings, attribute_count,
                              acopy ? acopy : attributes);
    free(bheap);
    free(aheap);
}
