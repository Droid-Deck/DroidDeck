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
    bool keep_for_a2r = (dev->emulated & GAP_A2R10G10B10_SNORM) != 0;
    if (!have_stripped && !keep_for_a2r && code == info->pCode)
        return dev->CreateShaderModule(device, info, allocator, module);

    VkShaderModuleCreateInfo copy = *info;
    copy.pCode = have_stripped ? stripped.words : code;
    copy.codeSize = (have_stripped ? stripped.count : words) * sizeof(uint32_t);
    VkResult result = dev->CreateShaderModule(device, &copy, allocator, module);
    if (result != VK_SUCCESS || (!have_stripped && !keep_for_a2r)) {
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
    original->stripped = have_stripped;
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
        code->stripped_module = original->stripped;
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

#define MAX_PIPELINE_PNEXT_PREFIX 8

union pipeline_pnext_link {
    VkBaseInStructure base;
    VkPipelineCreateFlags2CreateInfo flags2;
    VkGraphicsPipelineLibraryCreateInfoEXT gpl;
    VkPipelineLibraryCreateInfoKHR lib;
    VkPipelineRenderingCreateInfo rendering;
    VkPipelineCreationFeedbackCreateInfo feedback;
    VkPipelineRobustnessCreateInfo robustness;
    VkDebugUtilsObjectNameInfoEXT name;
};

struct owned_pipeline_deps {
    VkPipeline temp_pre_rast_lib;
    VkPipeline *held_siblings;
    uint32_t held_sibling_count;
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
    struct spirv_code rb_swap[MAX_STAGES];
    VkShaderModule temporary[MAX_STAGES];
    union stage_link links[MAX_STAGES][MAX_LINKS];
    struct owned_pipeline_deps *owned_deps;
    VkPipeline *copied_libraries;
    VkPipelineLibraryCreateInfoKHR copied_lib_ci;
    union pipeline_pnext_link pnext_prefix[MAX_PIPELINE_PNEXT_PREFIX];
    VkPipelineCreateFlags2CreateInfo deriv_flags2;
    union pipeline_pnext_link deriv_pnext_prefix[MAX_PIPELINE_PNEXT_PREFIX];
    uint64_t a2r_mask;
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

static VkResult use_stage_code(struct device *dev, VkPipelineShaderStageCreateInfo *stage, struct pipeline_rewrite *rw,
                               const struct stage_code *code, uint32_t i)
{
    const struct spirv_code *out = &rw->code[i];
    if (code->inline_info) {
        const void *app_chain = stage->pNext;
        if (!link_inline_code(stage, rw, code, i)) {
            stage->pNext = app_chain;
            layer_log("could not rewrite a pipeline stage's inline shader code");
            return VK_ERROR_UNKNOWN;
        }
        return VK_SUCCESS;
    }
    VkShaderModuleCreateInfo module_info = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = out->count * sizeof(uint32_t),
        .pCode = out->words,
    };
    VkResult result = dev->CreateShaderModule(dev->handle, &module_info, NULL, &rw->temporary[i]);
    if (result == VK_SUCCESS)
        stage->module = rw->temporary[i];
    else
        rw->temporary[i] = VK_NULL_HANDLE;
    return result;
}

static VkResult use_code(struct device *dev, VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw,
                         const struct stage_code *code, uint32_t i)
{
    if (info->pStages != rw->stages) {
        memcpy(rw->stages, info->pStages, info->stageCount * sizeof(*rw->stages));
        info->pStages = rw->stages;
    }
    return use_stage_code(dev, &rw->stages[i], rw, code, i);
}

static int stage_index(const VkGraphicsPipelineCreateInfo *info, VkShaderStageFlagBits stage)
{
    if (!info->pStages)
        return -1;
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
static VkResult rewrite_shaders(struct device *dev, VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw,
                                uint64_t a2r_swap_mask, bool is_library)
{
    uint32_t n = info->stageCount;
    if (!n || !info->pStages)
        return (a2r_swap_mask && !is_library) ? VK_ERROR_UNKNOWN : VK_SUCCESS;
    if (n > MAX_STAGES)
        return a2r_swap_mask ? VK_ERROR_UNKNOWN : VK_SUCCESS;
    int vs = stage_index(info, VK_SHADER_STAGE_VERTEX_BIT);
    if (a2r_swap_mask && vs < 0)
        return is_library ? VK_SUCCESS : VK_ERROR_UNKNOWN;

    struct stage_code code[MAX_STAGES] = {0};
    bool uses[MAX_STAGES] = {0};
    bool any = false;
    bool rb_required = false;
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
        if (a2r_swap_mask && (int)i == vs) {
            if (!code[i].words) {
                for (uint32_t j = 0; j < n; j++)
                    free(code[j].capped.words);
                return VK_ERROR_UNKNOWN;
            }
            enum spirv_rb_result r =
                spirv_swap_vertex_rb(code[i].words, code[i].count, a2r_swap_mask, &rw->rb_swap[i]);
            if (r == SPIRV_RB_OOM) {
                for (uint32_t j = 0; j < n; j++)
                    free(code[j].capped.words);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            if (r == SPIRV_RB_UNSUPPORTED) {
                for (uint32_t j = 0; j < n; j++)
                    free(code[j].capped.words);
                return VK_ERROR_UNKNOWN;
            }
            if (r == SPIRV_RB_REWRITTEN) {
                code[i].words = rw->rb_swap[i].words;
                code[i].count = rw->rb_swap[i].count;
                rb_required = true;
            }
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

    bool stage_had_rb[MAX_STAGES] = {0};
    for (uint32_t i = 0; i < n; i++) {
        stage_had_rb[i] = rw->rb_swap[i].words != NULL;
        if (!rw->code[i].words && uses[i] && (!code[i].stripped_module || rw->rb_swap[i].words) &&
            !spirv_strip_distances(code[i].words, code[i].count, &rw->code[i])) {
            layer_log("could not take the clip and cull distances out of a pipeline's shader");
            if (rw->rb_swap[i].words) {
                for (uint32_t j = i; j < n; j++)
                    free(code[j].capped.words);
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
        }
        if (!rw->code[i].words && rw->rb_swap[i].words) {
            rw->code[i] = rw->rb_swap[i];
            rw->rb_swap[i] = (struct spirv_code){0};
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
        if (rw->code[i].words) {
            VkResult ur = use_code(dev, info, rw, &code[i], i);
            if (ur != VK_SUCCESS && (stage_had_rb[i] || ((int)i == vs && rb_required))) {
                for (uint32_t j = i; j < n; j++)
                    free(code[j].capped.words);
                return ur;
            }
        }
        free(code[i].capped.words);
        code[i].capped.words = NULL;
    }
    return VK_SUCCESS;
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
    LIB_PRE_RAST_VERTEX = 1u << 2,
};

struct pre_rast_stage_snap {
    VkPipelineShaderStageCreateInfo info;
    char *name;
    VkSpecializationInfo *spec;
    VkSpecializationMapEntry *map_entries;
    void *spec_data;
    uint32_t *words;
    size_t count;
    bool stripped;
    union stage_link links[MAX_LINKS];
    char *link_object_names[MAX_LINKS];
    uint32_t link_count;
};

struct pre_rast_snapshot {
    VkPipelineCreateFlags flags;
    bool has_flags2;
    VkPipelineCreateFlags2 flags2;
    bool has_gpl;
    VkGraphicsPipelineLibraryFlagsEXT gpl_flags;
    bool has_rendering;
    VkPipelineRenderingCreateInfo rendering;
    VkFormat *color_formats;
    uint32_t stage_count;
    struct pre_rast_stage_snap *stages;
    bool has_tess;
    VkPipelineTessellationStateCreateInfo tess;
    bool has_viewport;
    VkPipelineViewportStateCreateInfo viewport;
    VkViewport *viewports;
    VkRect2D *scissors;
    bool has_raster;
    VkPipelineRasterizationStateCreateInfo raster;
    bool has_depth_clip;
    VkPipelineRasterizationDepthClipStateCreateInfoEXT depth_clip;
    bool has_multisample;
    VkPipelineMultisampleStateCreateInfo multisample;
    VkSampleMask *sample_mask;
    bool has_depth_stencil;
    VkPipelineDepthStencilStateCreateInfo depth_stencil;
    bool has_color_blend;
    VkPipelineColorBlendStateCreateInfo color_blend;
    VkPipelineColorBlendAttachmentState *blend_attachments;
    bool has_dynamic;
    VkPipelineDynamicStateCreateInfo dynamic;
    VkDynamicState *dynamic_states;
    VkPipelineLayout layout;
    VkRenderPass render_pass;
    uint32_t subpass;
    bool held_layout;
    bool held_render_pass;
    bool valid;
    uint32_t refs;
};

enum {
    RP_SUBPASS_HAS_COLOR = 1u << 0,
    RP_SUBPASS_HAS_DS = 1u << 1,
};

struct held_dep {
    uint32_t refs;
    bool app_destroyed;
    uint32_t subpass_count;
    uint8_t *subpass_flags;
};

static void free_held_dep(struct held_dep *dep)
{
    if (dep) {
        free(dep->subpass_flags);
        free(dep);
    }
}

struct pipeline_library_info {
    uint32_t flags;
    uint64_t a2r_mask;
    struct pre_rast_snapshot *snapshot;
    VkPipeline *sibling_libs;
    uint32_t sibling_count;
};

static void release_held_layout(struct device *dev, VkPipelineLayout layout)
{
    if (!dev || layout == VK_NULL_HANDLE)
        return;
    struct held_dep *free_dep = NULL;
    pthread_mutex_lock(&dev->lock);
    struct held_dep *dep = map_get(&dev->pipeline_layouts, HANDLE(layout));
    if (dep && dep->refs > 0) {
        dep->refs--;
        if (dep->refs == 0) {
            map_remove(&dev->pipeline_layouts, HANDLE(layout));
            free_dep = dep;
        }
    }
    pthread_mutex_unlock(&dev->lock);
    if (free_dep) {
        free_held_dep(free_dep);
        if (dev->DestroyPipelineLayout)
            dev->DestroyPipelineLayout(dev->handle, layout, NULL);
    }
}

static void release_held_render_pass(struct device *dev, VkRenderPass render_pass)
{
    if (!dev || render_pass == VK_NULL_HANDLE)
        return;
    struct held_dep *free_dep = NULL;
    pthread_mutex_lock(&dev->lock);
    struct held_dep *dep = map_get(&dev->render_passes, HANDLE(render_pass));
    if (dep && dep->refs > 0) {
        dep->refs--;
        if (dep->refs == 0) {
            map_remove(&dev->render_passes, HANDLE(render_pass));
            free_dep = dep;
        }
    }
    pthread_mutex_unlock(&dev->lock);
    if (free_dep) {
        free_held_dep(free_dep);
        if (dev->DestroyRenderPass)
            dev->DestroyRenderPass(dev->handle, render_pass, NULL);
    }
}

static void free_pre_rast_snapshot(struct device *dev, struct pre_rast_snapshot *snap)
{
    if (!snap)
        return;
    if (snap->held_layout)
        release_held_layout(dev, snap->layout);
    if (snap->held_render_pass)
        release_held_render_pass(dev, snap->render_pass);
    if (snap->stages) {
        for (uint32_t i = 0; i < snap->stage_count; i++) {
            free(snap->stages[i].name);
            free(snap->stages[i].map_entries);
            free(snap->stages[i].spec_data);
            free(snap->stages[i].spec);
            free(snap->stages[i].words);
            for (uint32_t j = 0; j < snap->stages[i].link_count; j++)
                free(snap->stages[i].link_object_names[j]);
        }
        free(snap->stages);
    }
    free(snap->color_formats);
    free(snap->viewports);
    free(snap->scissors);
    free(snap->sample_mask);
    free(snap->blend_attachments);
    free(snap->dynamic_states);
    free(snap);
}

static void release_pre_rast_snapshot(struct device *dev, struct pre_rast_snapshot *snap)
{
    if (!snap)
        return;
    pthread_mutex_lock(&dev->lock);
    if (snap->refs > 1) {
        snap->refs--;
        pthread_mutex_unlock(&dev->lock);
        return;
    }
    snap->refs = 0;
    pthread_mutex_unlock(&dev->lock);
    free_pre_rast_snapshot(dev, snap);
}

static void release_owned_pipeline_deps(struct device *dev, struct owned_pipeline_deps *deps);

static bool hold_pipeline_locked(struct device *dev, VkPipeline lib, bool allow_app_destroyed)
{
    if (lib == VK_NULL_HANDLE)
        return false;
    struct held_dep *dep = map_get(&dev->held_pipelines, HANDLE(lib));
    if (dep) {
        if (!allow_app_destroyed && dep->app_destroyed)
            return false;
        dep->refs++;
        return true;
    }
    if (allow_app_destroyed)
        return false;
    dep = calloc(1, sizeof(*dep));
    if (!dep)
        return false;
    dep->refs = 2;
    dep->app_destroyed = false;
    if (!map_put(&dev->held_pipelines, HANDLE(lib), dep)) {
        free_held_dep(dep);
        return false;
    }
    return true;
}

static void release_held_pipeline(struct device *dev, VkPipeline lib)
{
    if (!dev || lib == VK_NULL_HANDLE)
        return;
    struct held_dep *free_dep = NULL;
    struct owned_pipeline_deps *owned_deps = NULL;
    bool destroy_now = false;
    pthread_mutex_lock(&dev->lock);
    struct held_dep *dep = map_get(&dev->held_pipelines, HANDLE(lib));
    if (dep && dep->refs > 0) {
        dep->refs--;
        if (dep->refs == 0) {
            map_remove(&dev->held_pipelines, HANDLE(lib));
            owned_deps = map_remove(&dev->owned_temp_libs, HANDLE(lib));
            free_dep = dep;
            destroy_now = true;
        } else if (dep->refs == 1 && !dep->app_destroyed) {
            map_remove(&dev->held_pipelines, HANDLE(lib));
            free_dep = dep;
        }
    }
    pthread_mutex_unlock(&dev->lock);
    free_held_dep(free_dep);
    if (destroy_now) {
        if (dev->DestroyPipeline)
            dev->DestroyPipeline(dev->handle, lib, NULL);
        release_owned_pipeline_deps(dev, owned_deps);
    }
}

static void release_owned_pipeline_deps(struct device *dev, struct owned_pipeline_deps *deps)
{
    if (!deps)
        return;
    if (deps->temp_pre_rast_lib != VK_NULL_HANDLE && dev->DestroyPipeline)
        dev->DestroyPipeline(dev->handle, deps->temp_pre_rast_lib, NULL);
    for (uint32_t i = 0; i < deps->held_sibling_count; i++)
        release_held_pipeline(dev, deps->held_siblings[i]);
    free(deps->held_siblings);
    free(deps);
}

static void free_pipeline_library_info(struct device *dev, struct pipeline_library_info *entry)
{
    if (!entry)
        return;
    release_pre_rast_snapshot(dev, entry->snapshot);
    for (uint32_t i = 0; i < entry->sibling_count; i++)
        release_held_pipeline(dev, entry->sibling_libs[i]);
    free(entry->sibling_libs);
    free(entry);
}

VKAPI_ATTR VkResult VKAPI_CALL CreatePipelineLayout(VkDevice device, const VkPipelineLayoutCreateInfo *info,
                                                    const VkAllocationCallbacks *allocator, VkPipelineLayout *layout)
{
    (void)allocator;
    struct device *dev = device_from_handle(device);
    struct held_dep *dep = calloc(1, sizeof(*dep));
    if (!dep) {
        *layout = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    dep->refs = 1;
    dep->app_destroyed = false;
    pthread_mutex_lock(&dev->lock);
    if (!map_reserve(&dev->pipeline_layouts, 1)) {
        pthread_mutex_unlock(&dev->lock);
        free_held_dep(dep);
        *layout = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    pthread_mutex_unlock(&dev->lock);

    VkResult result = dev->CreatePipelineLayout(device, info, NULL, layout);
    pthread_mutex_lock(&dev->lock);
    if (result == VK_SUCCESS && *layout != VK_NULL_HANDLE) {
        map_put_reserved(&dev->pipeline_layouts, HANDLE(*layout), dep);
    } else {
        map_unreserve(&dev->pipeline_layouts, 1);
        free_held_dep(dep);
    }
    pthread_mutex_unlock(&dev->lock);
    return result;
}

VKAPI_ATTR void VKAPI_CALL DestroyPipelineLayout(VkDevice device, VkPipelineLayout layout,
                                                 const VkAllocationCallbacks *allocator)
{
    (void)allocator;
    struct device *dev = device_from_handle(device);
    if (layout == VK_NULL_HANDLE) {
        dev->DestroyPipelineLayout(device, layout, NULL);
        return;
    }
    pthread_mutex_lock(&dev->lock);
    struct held_dep *dep = map_get(&dev->pipeline_layouts, HANDLE(layout));
    if (dep) {
        if (!dep->app_destroyed) {
            dep->app_destroyed = true;
            dep->refs--;
        }
        if (dep->refs == 0) {
            map_remove(&dev->pipeline_layouts, HANDLE(layout));
            pthread_mutex_unlock(&dev->lock);
            free_held_dep(dep);
            dev->DestroyPipelineLayout(device, layout, NULL);
            return;
        }
        pthread_mutex_unlock(&dev->lock);
        return;
    }
    pthread_mutex_unlock(&dev->lock);
    dev->DestroyPipelineLayout(device, layout, NULL);
}

VKAPI_ATTR VkResult VKAPI_CALL CreateRenderPass(VkDevice device, const VkRenderPassCreateInfo *info,
                                                const VkAllocationCallbacks *allocator, VkRenderPass *render_pass)
{
    (void)allocator;
    struct device *dev = device_from_handle(device);
    struct held_dep *dep = calloc(1, sizeof(*dep));
    if (!dep) {
        *render_pass = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    dep->refs = 1;
    dep->app_destroyed = false;
    if (info->subpassCount && info->pSubpasses) {
        dep->subpass_flags = calloc(info->subpassCount, 1);
        if (!dep->subpass_flags) {
            free_held_dep(dep);
            *render_pass = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        dep->subpass_count = info->subpassCount;
        for (uint32_t s = 0; s < info->subpassCount; s++) {
            const VkSubpassDescription *sub = &info->pSubpasses[s];
            uint8_t flags = 0;
            if (sub->pColorAttachments) {
                for (uint32_t a = 0; a < sub->colorAttachmentCount; a++) {
                    if (sub->pColorAttachments[a].attachment != VK_ATTACHMENT_UNUSED) {
                        flags |= RP_SUBPASS_HAS_COLOR;
                        break;
                    }
                }
            }
            if (sub->pDepthStencilAttachment && sub->pDepthStencilAttachment->attachment != VK_ATTACHMENT_UNUSED)
                flags |= RP_SUBPASS_HAS_DS;
            dep->subpass_flags[s] = flags;
        }
    }
    pthread_mutex_lock(&dev->lock);
    if (!map_reserve(&dev->render_passes, 1)) {
        pthread_mutex_unlock(&dev->lock);
        free_held_dep(dep);
        *render_pass = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    pthread_mutex_unlock(&dev->lock);

    VkResult result = dev->CreateRenderPass(device, info, NULL, render_pass);
    pthread_mutex_lock(&dev->lock);
    if (result == VK_SUCCESS && *render_pass != VK_NULL_HANDLE) {
        map_put_reserved(&dev->render_passes, HANDLE(*render_pass), dep);
    } else {
        map_unreserve(&dev->render_passes, 1);
        free_held_dep(dep);
    }
    pthread_mutex_unlock(&dev->lock);
    return result;
}

VKAPI_ATTR VkResult VKAPI_CALL CreateRenderPass2(VkDevice device, const VkRenderPassCreateInfo2 *info,
                                                 const VkAllocationCallbacks *allocator, VkRenderPass *render_pass)
{
    (void)allocator;
    struct device *dev = device_from_handle(device);
    struct held_dep *dep = calloc(1, sizeof(*dep));
    if (!dep) {
        *render_pass = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    dep->refs = 1;
    dep->app_destroyed = false;
    if (info->subpassCount && info->pSubpasses) {
        dep->subpass_flags = calloc(info->subpassCount, 1);
        if (!dep->subpass_flags) {
            free_held_dep(dep);
            *render_pass = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        dep->subpass_count = info->subpassCount;
        for (uint32_t s = 0; s < info->subpassCount; s++) {
            const VkSubpassDescription2 *sub = &info->pSubpasses[s];
            uint8_t flags = 0;
            if (sub->pColorAttachments) {
                for (uint32_t a = 0; a < sub->colorAttachmentCount; a++) {
                    if (sub->pColorAttachments[a].attachment != VK_ATTACHMENT_UNUSED) {
                        flags |= RP_SUBPASS_HAS_COLOR;
                        break;
                    }
                }
            }
            if (sub->pDepthStencilAttachment && sub->pDepthStencilAttachment->attachment != VK_ATTACHMENT_UNUSED)
                flags |= RP_SUBPASS_HAS_DS;
            dep->subpass_flags[s] = flags;
        }
    }
    pthread_mutex_lock(&dev->lock);
    if (!map_reserve(&dev->render_passes, 1)) {
        pthread_mutex_unlock(&dev->lock);
        free_held_dep(dep);
        *render_pass = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    pthread_mutex_unlock(&dev->lock);

    VkResult result = dev->CreateRenderPass2(device, info, NULL, render_pass);
    pthread_mutex_lock(&dev->lock);
    if (result == VK_SUCCESS && *render_pass != VK_NULL_HANDLE) {
        map_put_reserved(&dev->render_passes, HANDLE(*render_pass), dep);
    } else {
        map_unreserve(&dev->render_passes, 1);
        free_held_dep(dep);
    }
    pthread_mutex_unlock(&dev->lock);
    return result;
}

VKAPI_ATTR void VKAPI_CALL DestroyRenderPass(VkDevice device, VkRenderPass render_pass,
                                             const VkAllocationCallbacks *allocator)
{
    (void)allocator;
    struct device *dev = device_from_handle(device);
    if (render_pass == VK_NULL_HANDLE) {
        dev->DestroyRenderPass(device, render_pass, NULL);
        return;
    }
    pthread_mutex_lock(&dev->lock);
    struct held_dep *dep = map_get(&dev->render_passes, HANDLE(render_pass));
    if (dep) {
        if (!dep->app_destroyed) {
            dep->app_destroyed = true;
            dep->refs--;
        }
        if (dep->refs == 0) {
            map_remove(&dev->render_passes, HANDLE(render_pass));
            pthread_mutex_unlock(&dev->lock);
            free_held_dep(dep);
            dev->DestroyRenderPass(device, render_pass, NULL);
            return;
        }
        pthread_mutex_unlock(&dev->lock);
        return;
    }
    pthread_mutex_unlock(&dev->lock);
    dev->DestroyRenderPass(device, render_pass, NULL);
}

void pipeline_destroy_device(struct device *dev)
{
    pthread_mutex_lock(&dev->lock);
    struct handle_map owned_libs = dev->owned_temp_libs;
    struct handle_map libs = dev->pipeline_libraries;
    struct handle_map null_allocs = dev->null_alloc_pipelines;
    dev->owned_temp_libs = (struct handle_map){0};
    dev->pipeline_libraries = (struct handle_map){0};
    dev->null_alloc_pipelines = (struct handle_map){0};
    pthread_mutex_unlock(&dev->lock);

    if (owned_libs.keys) {
        for (uint32_t i = 0; i < owned_libs.capacity; i++) {
            if (owned_libs.keys[i])
                release_owned_pipeline_deps(dev, owned_libs.values[i]);
        }
    }
    map_free(&owned_libs);

    if (libs.keys) {
        for (uint32_t i = 0; i < libs.capacity; i++) {
            if (libs.keys[i])
                free_pipeline_library_info(dev, libs.values[i]);
        }
    }
    map_free(&libs);
    map_free(&null_allocs);

    pthread_mutex_lock(&dev->lock);
    struct handle_map held_pipes = dev->held_pipelines;
    struct handle_map layouts = dev->pipeline_layouts;
    struct handle_map rps = dev->render_passes;
    dev->held_pipelines = (struct handle_map){0};
    dev->pipeline_layouts = (struct handle_map){0};
    dev->render_passes = (struct handle_map){0};
    pthread_mutex_unlock(&dev->lock);

    if (held_pipes.keys) {
        for (uint32_t i = 0; i < held_pipes.capacity; i++) {
            if (held_pipes.keys[i]) {
                struct held_dep *dep = held_pipes.values[i];
                if (dep) {
                    if (dep->app_destroyed && dev->DestroyPipeline)
                        dev->DestroyPipeline(dev->handle, (VkPipeline)(uintptr_t)held_pipes.keys[i], NULL);
                    free_held_dep(dep);
                }
            }
        }
    }
    map_free(&held_pipes);

    if (layouts.keys) {
        for (uint32_t i = 0; i < layouts.capacity; i++) {
            if (layouts.keys[i]) {
                struct held_dep *dep = layouts.values[i];
                if (dep) {
                    if (dep->app_destroyed && dev->DestroyPipelineLayout)
                        dev->DestroyPipelineLayout(dev->handle, (VkPipelineLayout)(uintptr_t)layouts.keys[i], NULL);
                    free_held_dep(dep);
                }
            }
        }
    }
    map_free(&layouts);

    if (rps.keys) {
        for (uint32_t i = 0; i < rps.capacity; i++) {
            if (rps.keys[i]) {
                struct held_dep *dep = rps.values[i];
                if (dep) {
                    if (dep->app_destroyed && dev->DestroyRenderPass)
                        dev->DestroyRenderPass(dev->handle, (VkRenderPass)(uintptr_t)rps.keys[i], NULL);
                    free_held_dep(dep);
                }
            }
        }
    }
    map_free(&rps);
}

static bool capture_pre_rast_snapshot(struct device *dev, const VkGraphicsPipelineCreateInfo *info,
                                      const struct pipeline_rewrite *rw, struct pre_rast_snapshot **out)
{
    *out = NULL;
    if (!info->stageCount || info->stageCount > MAX_STAGES || !info->pStages)
        return true;

    bool has_flags2 = false;
    VkPipelineCreateFlags2 flags2 = 0;
    bool has_gpl = false;
    VkGraphicsPipelineLibraryFlagsEXT gpl_flags = 0;
    bool has_rendering = false;
    const VkPipelineRenderingCreateInfo *src_rendering = NULL;

    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        switch (s->sType) {
        case VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO:
            if (has_flags2)
                return true;
            has_flags2 = true;
            flags2 = ((const VkPipelineCreateFlags2CreateInfo *)s)->flags;
            break;
        case VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT:
            if (has_gpl)
                return true;
            has_gpl = true;
            gpl_flags = ((const VkGraphicsPipelineLibraryCreateInfoEXT *)s)->flags;
            break;
        case VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO:
            if (has_rendering)
                return true;
            has_rendering = true;
            src_rendering = (const VkPipelineRenderingCreateInfo *)s;
            break;
        default:
            return true;
        }
    }
    if (info->renderPass != VK_NULL_HANDLE) {
        has_rendering = false;
        src_rendering = NULL;
    }

    const VkGraphicsPipelineLibraryFlagsEXT allowed_gpl =
        VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT |
        VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT |
        VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT;
    if (!has_gpl || !(gpl_flags & VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT) ||
        (gpl_flags & ~allowed_gpl) != 0)
        return true;

    bool has_fs = (gpl_flags & VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT) != 0;
    bool has_foi = (gpl_flags & VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT) != 0;

    bool has_tess_stage = false;
    for (uint32_t i = 0; i < info->stageCount; i++) {
        if (info->pStages[i].stage &
            (VK_SHADER_STAGE_TESSELLATION_CONTROL_BIT | VK_SHADER_STAGE_TESSELLATION_EVALUATION_BIT))
            has_tess_stage = true;
    }

    bool dyn_viewport = false;
    bool dyn_scissor = false;
    bool dyn_raster_discard = false;
    bool dyn_samples = false;
    bool dyn_sample_mask = false;
    bool dyn_blend_enable = false;
    bool dyn_blend_eq = false;
    bool dyn_color_write_mask = false;
    if (info->pDynamicState) {
        if (info->pDynamicState->pNext)
            return true;
        if (info->pDynamicState->pDynamicStates) {
            for (uint32_t i = 0; i < info->pDynamicState->dynamicStateCount; i++) {
                VkDynamicState st = info->pDynamicState->pDynamicStates[i];
                if (st == VK_DYNAMIC_STATE_VIEWPORT || st == VK_DYNAMIC_STATE_VIEWPORT_WITH_COUNT)
                    dyn_viewport = true;
                if (st == VK_DYNAMIC_STATE_SCISSOR || st == VK_DYNAMIC_STATE_SCISSOR_WITH_COUNT)
                    dyn_scissor = true;
                if (st == VK_DYNAMIC_STATE_RASTERIZER_DISCARD_ENABLE)
                    dyn_raster_discard = true;
                if (st == VK_DYNAMIC_STATE_RASTERIZATION_SAMPLES_EXT)
                    dyn_samples = true;
                if (st == VK_DYNAMIC_STATE_SAMPLE_MASK_EXT)
                    dyn_sample_mask = true;
                if (st == VK_DYNAMIC_STATE_COLOR_BLEND_ENABLE_EXT)
                    dyn_blend_enable = true;
                if (st == VK_DYNAMIC_STATE_COLOR_BLEND_EQUATION_EXT)
                    dyn_blend_eq = true;
                if (st == VK_DYNAMIC_STATE_COLOR_WRITE_MASK_EXT)
                    dyn_color_write_mask = true;
            }
        }
    }
    bool dyn_blend_attachments = dyn_blend_enable && dyn_blend_eq && dyn_color_write_mask;

    bool raster_discard = info->pRasterizationState && info->pRasterizationState->rasterizerDiscardEnable;
    bool active_raster = !raster_discard || dyn_raster_discard;
    bool has_depth_clip = false;
    VkPipelineRasterizationDepthClipStateCreateInfoEXT depth_clip = {0};
    if (info->pRasterizationState) {
        for (const VkBaseInStructure *s = info->pRasterizationState->pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_DEPTH_CLIP_STATE_CREATE_INFO_EXT &&
                !has_depth_clip) {
                has_depth_clip = true;
                depth_clip = *(const VkPipelineRasterizationDepthClipStateCreateInfoEXT *)s;
                depth_clip.pNext = NULL;
            } else {
                return true;
            }
        }
    }

    if (has_tess_stage && info->pTessellationState && info->pTessellationState->pNext)
        return true;
    if (active_raster && info->pViewportState && info->pViewportState->pNext)
        return true;
    if ((has_fs || has_foi) && active_raster && info->pMultisampleState) {
        if (info->pMultisampleState->pNext != NULL)
            return true;
        if (!dyn_sample_mask && info->pMultisampleState->pSampleMask != NULL) {
            if (dyn_samples)
                return true;
            uint32_t samples = (uint32_t)info->pMultisampleState->rasterizationSamples;
            if (!samples || samples > 64 || (samples & (samples - 1)) != 0)
                return true;
        }
    }

    bool rp_has_ds = false;
    bool rp_has_color = false;
    if (info->layout != VK_NULL_HANDLE || info->renderPass != VK_NULL_HANDLE) {
        pthread_mutex_lock(&dev->lock);
        bool deps_ok = true;
        if (info->layout != VK_NULL_HANDLE) {
            struct held_dep *ldep = map_get(&dev->pipeline_layouts, HANDLE(info->layout));
            if (!ldep || ldep->app_destroyed)
                deps_ok = false;
        }
        if (deps_ok && info->renderPass != VK_NULL_HANDLE) {
            struct held_dep *rdep = map_get(&dev->render_passes, HANDLE(info->renderPass));
            if (!rdep || rdep->app_destroyed || info->subpass >= rdep->subpass_count) {
                deps_ok = false;
            } else {
                rp_has_ds = (rdep->subpass_flags[info->subpass] & RP_SUBPASS_HAS_DS) != 0;
                rp_has_color = (rdep->subpass_flags[info->subpass] & RP_SUBPASS_HAS_COLOR) != 0;
            }
        }
        pthread_mutex_unlock(&dev->lock);
        if (!deps_ok)
            return true;
    }
    if (info->renderPass == VK_NULL_HANDLE) {
        rp_has_ds = has_rendering && (src_rendering->depthAttachmentFormat != VK_FORMAT_UNDEFINED ||
                                      src_rendering->stencilAttachmentFormat != VK_FORMAT_UNDEFINED);
        rp_has_color = has_rendering && src_rendering->colorAttachmentCount != 0;
    }

    bool use_ds = has_fs && active_raster && rp_has_ds && info->pDepthStencilState != NULL;
    bool use_cb = has_foi && active_raster && rp_has_color && info->pColorBlendState != NULL;
    if (use_ds && info->pDepthStencilState->pNext != NULL)
        return true;
    if (use_cb && info->pColorBlendState->pNext != NULL)
        return true;

    struct pre_rast_snapshot *snap = calloc(1, sizeof(*snap));
    if (!snap)
        return false;
    snap->refs = 1;

    snap->flags = info->flags;
    snap->has_flags2 = has_flags2;
    snap->flags2 = flags2;
    snap->has_gpl = has_gpl;
    snap->gpl_flags = gpl_flags;
    snap->has_rendering = has_rendering;
    if (has_rendering) {
        snap->rendering = (VkPipelineRenderingCreateInfo){
            .sType = VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO,
            .viewMask = src_rendering->viewMask,
        };
        if (has_fs || has_foi) {
            snap->rendering.depthAttachmentFormat = src_rendering->depthAttachmentFormat;
            snap->rendering.stencilAttachmentFormat = src_rendering->stencilAttachmentFormat;
        }
        if (has_foi && src_rendering->colorAttachmentCount && src_rendering->pColorAttachmentFormats) {
            snap->color_formats = calloc(src_rendering->colorAttachmentCount, sizeof(*snap->color_formats));
            if (!snap->color_formats) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(snap->color_formats, src_rendering->pColorAttachmentFormats,
                   src_rendering->colorAttachmentCount * sizeof(*snap->color_formats));
            snap->rendering.colorAttachmentCount = src_rendering->colorAttachmentCount;
            snap->rendering.pColorAttachmentFormats = snap->color_formats;
        }
    }
    snap->layout = info->layout;
    snap->render_pass = info->renderPass;
    snap->subpass = info->subpass;

    if (has_tess_stage && info->pTessellationState) {
        snap->has_tess = true;
        snap->tess = *info->pTessellationState;
        snap->tess.pNext = NULL;
    }

    if (active_raster && info->pViewportState) {
        snap->has_viewport = true;
        snap->viewport = *info->pViewportState;
        snap->viewport.pNext = NULL;
        if (!dyn_viewport && snap->viewport.viewportCount && info->pViewportState->pViewports) {
            snap->viewports = calloc(snap->viewport.viewportCount, sizeof(*snap->viewports));
            if (!snap->viewports) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(snap->viewports, info->pViewportState->pViewports,
                   snap->viewport.viewportCount * sizeof(*snap->viewports));
            snap->viewport.pViewports = snap->viewports;
        } else {
            snap->viewport.pViewports = NULL;
        }
        if (!dyn_scissor && snap->viewport.scissorCount && info->pViewportState->pScissors) {
            snap->scissors = calloc(snap->viewport.scissorCount, sizeof(*snap->scissors));
            if (!snap->scissors) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(snap->scissors, info->pViewportState->pScissors,
                   snap->viewport.scissorCount * sizeof(*snap->scissors));
            snap->viewport.pScissors = snap->scissors;
        } else {
            snap->viewport.pScissors = NULL;
        }
    }

    if (info->pRasterizationState) {
        snap->has_raster = true;
        snap->raster = *info->pRasterizationState;
        snap->raster.pNext = NULL;
        snap->has_depth_clip = has_depth_clip;
        snap->depth_clip = depth_clip;
    }

    if ((has_fs || has_foi) && active_raster && info->pMultisampleState) {
        snap->has_multisample = true;
        snap->multisample = *info->pMultisampleState;
        snap->multisample.pNext = NULL;
        snap->multisample.pSampleMask = NULL;
        if (!dyn_sample_mask && info->pMultisampleState->pSampleMask != NULL) {
            uint32_t mask_words = ((uint32_t)snap->multisample.rasterizationSamples + 31u) / 32u;
            snap->sample_mask = calloc(mask_words, sizeof(*snap->sample_mask));
            if (!snap->sample_mask) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(snap->sample_mask, info->pMultisampleState->pSampleMask,
                   mask_words * sizeof(*snap->sample_mask));
            snap->multisample.pSampleMask = snap->sample_mask;
        }
    }

    if (use_ds) {
        snap->has_depth_stencil = true;
        snap->depth_stencil = *info->pDepthStencilState;
        snap->depth_stencil.pNext = NULL;
    }

    if (use_cb) {
        snap->has_color_blend = true;
        snap->color_blend = *info->pColorBlendState;
        snap->color_blend.pNext = NULL;
        snap->color_blend.pAttachments = NULL;
        if (!dyn_blend_attachments && snap->color_blend.attachmentCount && info->pColorBlendState->pAttachments) {
            snap->blend_attachments =
                calloc(snap->color_blend.attachmentCount, sizeof(*snap->blend_attachments));
            if (!snap->blend_attachments) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(snap->blend_attachments, info->pColorBlendState->pAttachments,
                   snap->color_blend.attachmentCount * sizeof(*snap->blend_attachments));
            snap->color_blend.pAttachments = snap->blend_attachments;
        }
    }

    if (info->pDynamicState) {
        snap->has_dynamic = true;
        snap->dynamic = *info->pDynamicState;
        snap->dynamic.pNext = NULL;
        if (snap->dynamic.dynamicStateCount && info->pDynamicState->pDynamicStates) {
            snap->dynamic_states = calloc(snap->dynamic.dynamicStateCount, sizeof(*snap->dynamic_states));
            if (!snap->dynamic_states) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(snap->dynamic_states, info->pDynamicState->pDynamicStates,
                   snap->dynamic.dynamicStateCount * sizeof(*snap->dynamic_states));
            snap->dynamic.pDynamicStates = snap->dynamic_states;
        } else {
            snap->dynamic.pDynamicStates = NULL;
        }
    }

    snap->stages = calloc(info->stageCount, sizeof(*snap->stages));
    if (!snap->stages) {
        free_pre_rast_snapshot(dev, snap);
        return false;
    }
    snap->stage_count = info->stageCount;

    for (uint32_t i = 0; i < info->stageCount; i++) {
        const VkPipelineShaderStageCreateInfo *src = &info->pStages[i];
        struct pre_rast_stage_snap *dst = &snap->stages[i];
        dst->info = *src;
        dst->info.pNext = NULL;
        dst->info.module = VK_NULL_HANDLE;
        dst->info.pName = NULL;
        dst->info.pSpecializationInfo = NULL;

        if (src->pName) {
            size_t len = strlen(src->pName) + 1;
            dst->name = calloc(len, 1);
            if (!dst->name) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            memcpy(dst->name, src->pName, len);
            dst->info.pName = dst->name;
        }

        if (src->pSpecializationInfo) {
            const VkSpecializationInfo *spec_src = src->pSpecializationInfo;
            dst->spec = calloc(1, sizeof(*dst->spec));
            if (!dst->spec) {
                free_pre_rast_snapshot(dev, snap);
                return false;
            }
            *dst->spec = *spec_src;
            dst->spec->pMapEntries = NULL;
            dst->spec->pData = NULL;
            if (spec_src->mapEntryCount && spec_src->pMapEntries) {
                dst->map_entries = calloc(spec_src->mapEntryCount, sizeof(*dst->map_entries));
                if (!dst->map_entries) {
                    free_pre_rast_snapshot(dev, snap);
                    return false;
                }
                memcpy(dst->map_entries, spec_src->pMapEntries,
                       spec_src->mapEntryCount * sizeof(*dst->map_entries));
                dst->spec->pMapEntries = dst->map_entries;
            }
            if (spec_src->dataSize && spec_src->pData) {
                dst->spec_data = calloc(spec_src->dataSize, 1);
                if (!dst->spec_data) {
                    free_pre_rast_snapshot(dev, snap);
                    return false;
                }
                memcpy(dst->spec_data, spec_src->pData, spec_src->dataSize);
                dst->spec->pData = dst->spec_data;
            }
            dst->info.pSpecializationInfo = dst->spec;
        }

        const VkShaderModuleCreateInfo *inline_info = NULL;
        for (const VkBaseInStructure *s = src->pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO) {
                inline_info = (const VkShaderModuleCreateInfo *)s;
                continue;
            }
            if (s->sType == VK_STRUCTURE_TYPE_SHADER_MODULE_VALIDATION_CACHE_CREATE_INFO_EXT)
                continue;
            if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_MODULE_IDENTIFIER_CREATE_INFO_EXT) {
                free_pre_rast_snapshot(dev, snap);
                return true;
            }
            size_t sz = link_size(s->sType);
            if (!sz || dst->link_count == MAX_LINKS) {
                free_pre_rast_snapshot(dev, snap);
                return true;
            }
            uint32_t idx = dst->link_count++;
            memcpy(&dst->links[idx], s, sz);
            dst->links[idx].base.pNext = NULL;
            if (s->sType == VK_STRUCTURE_TYPE_DEBUG_UTILS_OBJECT_NAME_INFO_EXT &&
                dst->links[idx].name.pObjectName) {
                size_t nlen = strlen(dst->links[idx].name.pObjectName) + 1;
                dst->link_object_names[idx] = calloc(nlen, 1);
                if (!dst->link_object_names[idx]) {
                    free_pre_rast_snapshot(dev, snap);
                    return false;
                }
                memcpy(dst->link_object_names[idx], dst->links[idx].name.pObjectName, nlen);
                dst->links[idx].name.pObjectName = dst->link_object_names[idx];
            }
        }
        const VkBaseInStructure **next = (const VkBaseInStructure **)&dst->info.pNext;
        for (uint32_t j = 0; j < dst->link_count; j++) {
            *next = &dst->links[j].base;
            next = (const VkBaseInStructure **)&dst->links[j].base.pNext;
        }

        const uint32_t *w = NULL;
        size_t wc = 0;
        bool stripped = false;
        if (rw->code[i].words) {
            w = rw->code[i].words;
            wc = rw->code[i].count;
        } else if (inline_info) {
            if (rw->comp[i].words) {
                w = rw->comp[i].words;
                wc = rw->comp[i].count;
            } else if (rw->single[i].words) {
                w = rw->single[i].words;
                wc = rw->single[i].count;
            } else {
                w = inline_info->pCode;
                wc = inline_info->codeSize / sizeof(uint32_t);
            }
        } else if (src->module != VK_NULL_HANDLE) {
            pthread_mutex_lock(&dev->lock);
            struct spirv_code *original = map_get(&dev->shader_modules, HANDLE(src->module));
            pthread_mutex_unlock(&dev->lock);
            if (original) {
                w = original->words;
                wc = original->count;
                stripped = original->stripped;
            }
        }
        if (!w || !wc) {
            free_pre_rast_snapshot(dev, snap);
            return true;
        }
        dst->words = calloc(wc, sizeof(uint32_t));
        if (!dst->words) {
            free_pre_rast_snapshot(dev, snap);
            return false;
        }
        memcpy(dst->words, w, wc * sizeof(uint32_t));
        dst->count = wc;
        dst->stripped = stripped;
    }

    if (snap->layout != VK_NULL_HANDLE || snap->render_pass != VK_NULL_HANDLE) {
        pthread_mutex_lock(&dev->lock);
        struct held_dep *ldep = snap->layout != VK_NULL_HANDLE
                                    ? map_get(&dev->pipeline_layouts, HANDLE(snap->layout))
                                    : NULL;
        struct held_dep *rdep = snap->render_pass != VK_NULL_HANDLE
                                    ? map_get(&dev->render_passes, HANDLE(snap->render_pass))
                                    : NULL;
        if ((snap->layout != VK_NULL_HANDLE && (!ldep || ldep->app_destroyed)) ||
            (snap->render_pass != VK_NULL_HANDLE && (!rdep || rdep->app_destroyed))) {
            pthread_mutex_unlock(&dev->lock);
            free_pre_rast_snapshot(dev, snap);
            return true;
        }
        if (ldep) {
            ldep->refs++;
            snap->held_layout = true;
        }
        if (rdep) {
            rdep->refs++;
            snap->held_render_pass = true;
        }
        pthread_mutex_unlock(&dev->lock);
    }

    snap->valid = true;
    *out = snap;
    return true;
}

static void linked_library_info(struct device *dev, const VkGraphicsPipelineCreateInfo *info, uint32_t *out_flags,
                                uint64_t *out_a2r_mask)
{
    uint32_t flags = 0;
    uint64_t a2r_mask = 0;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR) {
            const VkPipelineLibraryCreateInfoKHR *libs = (const VkPipelineLibraryCreateInfoKHR *)s;
            if (libs->libraryCount && libs->pLibraries) {
                pthread_mutex_lock(&dev->lock);
                for (uint32_t i = 0; i < libs->libraryCount; i++) {
                    const struct pipeline_library_info *entry =
                        map_get(&dev->pipeline_libraries, HANDLE(libs->pLibraries[i]));
                    if (entry) {
                        flags |= entry->flags;
                        a2r_mask |= entry->a2r_mask;
                    }
                }
                pthread_mutex_unlock(&dev->lock);
            }
        }
    }
    if (out_flags)
        *out_flags = flags;
    if (out_a2r_mask)
        *out_a2r_mask = a2r_mask;
}

static uint32_t local_library_flags(const VkGraphicsPipelineCreateInfo *info)
{
    uint32_t flags = 0;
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
    if ((pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR) &&
        stage_index(info, VK_SHADER_STAGE_VERTEX_BIT) >= 0 && !(flags & LIB_VERTEX_INPUT))
        flags |= LIB_PRE_RAST_VERTEX;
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

static bool record_pipeline_library(struct device *dev, VkPipeline pipeline, const VkGraphicsPipelineCreateInfo *info,
                                    const struct pipeline_rewrite *rw)
{
    if (!(pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR) || pipeline == VK_NULL_HANDLE)
        return true;
    uint32_t linked_flags = 0;
    linked_library_info(dev, info, &linked_flags, NULL);
    uint32_t local_flags = local_library_flags(info);
    uint32_t flags = local_flags | linked_flags;
    if (flags & LIB_VERTEX_INPUT)
        flags &= ~LIB_PRE_RAST_VERTEX;
    VkGraphicsPipelineLibraryFlagsEXT local_gpl = 0;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT)
            local_gpl |= ((const VkGraphicsPipelineLibraryCreateInfoEXT *)s)->flags;
    }
    bool pure_link_wrapper = (info->stageCount == 0 && local_gpl == 0);
    uint64_t pending_a2r = rw->a2r_mask;
    struct pre_rast_snapshot *snapshot = NULL;
    VkPipeline *sibling_libs = NULL;
    uint32_t sibling_count = 0;
    if ((dev->emulated & GAP_A2R10G10B10_SNORM) && (local_flags & LIB_PRE_RAST_VERTEX)) {
        if (!capture_pre_rast_snapshot(dev, info, rw, &snapshot))
            return false;
    } else if ((dev->emulated & GAP_A2R10G10B10_SNORM) && !(local_flags & LIB_PRE_RAST_VERTEX) &&
               (flags & LIB_PRE_RAST_VERTEX) && pure_link_wrapper) {
        const VkPipelineLibraryCreateInfoKHR *lib_ci = NULL;
        for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR) {
                lib_ci = (const VkPipelineLibraryCreateInfoKHR *)s;
                break;
            }
        }
        if (lib_ci && lib_ci->libraryCount && lib_ci->pLibraries) {
            pthread_mutex_lock(&dev->lock);
            const struct pipeline_library_info *pre_entry = NULL;
            uint32_t pre_idx = 0;
            uint32_t pre_matches = 0;
            for (uint32_t i = 0; i < lib_ci->libraryCount; i++) {
                const struct pipeline_library_info *e =
                    map_get(&dev->pipeline_libraries, HANDLE(lib_ci->pLibraries[i]));
                if (e && ((e->flags & LIB_PRE_RAST_VERTEX) || e->snapshot)) {
                    pre_entry = e;
                    pre_idx = i;
                    pre_matches++;
                }
            }
            if (pre_matches == 1 && pre_entry->snapshot && pre_entry->snapshot->valid) {
                uint32_t extra_sibs = lib_ci->libraryCount - 1;
                if (pre_entry->sibling_count > UINT32_MAX - extra_sibs) {
                    pthread_mutex_unlock(&dev->lock);
                    return false;
                }
                uint32_t total_sibs = pre_entry->sibling_count + extra_sibs;
                if (total_sibs > 0) {
                    sibling_libs = calloc(total_sibs, sizeof(*sibling_libs));
                    if (!sibling_libs) {
                        pthread_mutex_unlock(&dev->lock);
                        return false;
                    }
                    uint32_t held_count = 0;
                    bool hold_ok = true;
                    for (uint32_t j = 0; j < pre_entry->sibling_count; j++) {
                        if (!hold_pipeline_locked(dev, pre_entry->sibling_libs[j], true)) {
                            hold_ok = false;
                            break;
                        }
                        sibling_libs[held_count++] = pre_entry->sibling_libs[j];
                    }
                    for (uint32_t i = 0; hold_ok && i < lib_ci->libraryCount; i++) {
                        if (i == pre_idx)
                            continue;
                        if (!hold_pipeline_locked(dev, lib_ci->pLibraries[i], false)) {
                            hold_ok = false;
                            break;
                        }
                        sibling_libs[held_count++] = lib_ci->pLibraries[i];
                    }
                    if (!hold_ok) {
                        pthread_mutex_unlock(&dev->lock);
                        for (uint32_t j = 0; j < held_count; j++)
                            release_held_pipeline(dev, sibling_libs[j]);
                        free(sibling_libs);
                        return false;
                    }
                }
                pre_entry->snapshot->refs++;
                snapshot = pre_entry->snapshot;
                sibling_count = total_sibs;
            }
            pthread_mutex_unlock(&dev->lock);
        }
    }
    if (!flags && !pending_a2r && !snapshot)
        return true;
    struct pipeline_library_info *entry = calloc(1, sizeof(*entry));
    if (!entry) {
        release_pre_rast_snapshot(dev, snapshot);
        for (uint32_t j = 0; j < sibling_count; j++)
            release_held_pipeline(dev, sibling_libs[j]);
        free(sibling_libs);
        return false;
    }
    entry->flags = flags;
    entry->a2r_mask = pending_a2r;
    entry->snapshot = snapshot;
    entry->sibling_libs = sibling_libs;
    entry->sibling_count = sibling_count;
    pthread_mutex_lock(&dev->lock);
    struct pipeline_library_info *old = map_get(&dev->pipeline_libraries, HANDLE(pipeline));
    bool ok = map_put(&dev->pipeline_libraries, HANDLE(pipeline), entry);
    pthread_mutex_unlock(&dev->lock);
    if (!ok) {
        free_pipeline_library_info(dev, entry);
        return false;
    }
    if (old && old != entry)
        free_pipeline_library_info(dev, old);
    return true;
}

bool pipeline_detach(struct device *dev, VkPipeline pipeline, struct detached_pipeline *out)
{
    *out = (struct detached_pipeline){0};
    if (pipeline == VK_NULL_HANDLE)
        return false;
    bool defer = false;
    pthread_mutex_lock(&dev->lock);
    out->entry = map_remove(&dev->pipeline_libraries, HANDLE(pipeline));
    map_remove(&dev->depth_pipelines, HANDLE(pipeline));
    out->use_null_alloc = map_remove(&dev->null_alloc_pipelines, HANDLE(pipeline)) != NULL;
    struct held_dep *dep = map_get(&dev->held_pipelines, HANDLE(pipeline));
    if (dep) {
        if (!dep->app_destroyed) {
            dep->app_destroyed = true;
            if (dep->refs > 0)
                dep->refs--;
        }
        if (dep->refs > 0) {
            defer = true;
        } else {
            map_remove(&dev->held_pipelines, HANDLE(pipeline));
            free_held_dep(dep);
        }
    }
    if (!defer)
        out->owned_deps = map_remove(&dev->owned_temp_libs, HANDLE(pipeline));
    pthread_mutex_unlock(&dev->lock);
    return defer;
}

void pipeline_release_detached(struct device *dev, struct detached_pipeline *detached)
{
    release_owned_pipeline_deps(dev, detached->owned_deps);
    free_pipeline_library_info(dev, detached->entry);
    *detached = (struct detached_pipeline){0};
}

static bool uses_static_vertex_input(const VkGraphicsPipelineCreateInfo *info, uint32_t linked_flags)
{
    if (!info->pVertexInputState)
        return false;
    if (info->pDynamicState && info->pDynamicState->pDynamicStates) {
        for (uint32_t i = 0; i < info->pDynamicState->dynamicStateCount; i++) {
            if (info->pDynamicState->pDynamicStates[i] == VK_DYNAMIC_STATE_VERTEX_INPUT_EXT)
                return false;
        }
    }
    uint32_t local = local_library_flags(info);
    if ((local | linked_flags) & LIB_MESH_SHADER)
        return false;
    if (linked_flags & LIB_VERTEX_INPUT)
        return false;
    if (pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR)
        return (local & LIB_VERTEX_INPUT) != 0;
    return true;
}

static size_t pipeline_pnext_size(VkStructureType type)
{
    switch (type) {
    case VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO:
        return sizeof(VkPipelineCreateFlags2CreateInfo);
    case VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT:
        return sizeof(VkGraphicsPipelineLibraryCreateInfoEXT);
    case VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR:
        return sizeof(VkPipelineLibraryCreateInfoKHR);
    case VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO:
        return sizeof(VkPipelineRenderingCreateInfo);
    case VK_STRUCTURE_TYPE_PIPELINE_CREATION_FEEDBACK_CREATE_INFO:
        return sizeof(VkPipelineCreationFeedbackCreateInfo);
    case VK_STRUCTURE_TYPE_PIPELINE_ROBUSTNESS_CREATE_INFO:
        return sizeof(VkPipelineRobustnessCreateInfo);
    case VK_STRUCTURE_TYPE_DEBUG_UTILS_OBJECT_NAME_INFO_EXT:
        return sizeof(VkDebugUtilsObjectNameInfoEXT);
    default:
        return 0;
    }
}

static VkResult link_time_swap_pre_rast(struct device *dev, VkPipelineCache cache,
                                        VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw,
                                        uint64_t effective_a2r, bool *out_a2r_consumed)
{
    *out_a2r_consumed = false;
    const VkPipelineLibraryCreateInfoKHR *lib_ci = NULL;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR) {
            lib_ci = (const VkPipelineLibraryCreateInfoKHR *)s;
            break;
        }
    }
    if (!lib_ci || !lib_ci->libraryCount || !lib_ci->pLibraries)
        return VK_SUCCESS;

    struct pre_rast_snapshot *held_snap = NULL;
    uint32_t pre_rast_idx = 0;
    bool found_pre_rast = false;
    bool multiple_pre_rast = false;
    VkPipeline held_sibs_stack[8];
    VkPipeline *held_sibs = held_sibs_stack;
    uint32_t sibling_count = 0;
    uint32_t held_sib_count = 0;
    bool sib_oom = false;

    pthread_mutex_lock(&dev->lock);
    const struct pipeline_library_info *matched_entry = NULL;
    for (uint32_t i = 0; i < lib_ci->libraryCount; i++) {
        const struct pipeline_library_info *entry =
            map_get(&dev->pipeline_libraries, HANDLE(lib_ci->pLibraries[i]));
        if (entry && ((entry->flags & LIB_PRE_RAST_VERTEX) || entry->snapshot)) {
            if (found_pre_rast) {
                multiple_pre_rast = true;
                break;
            }
            found_pre_rast = true;
            pre_rast_idx = i;
            matched_entry = entry;
        }
    }
    if (!multiple_pre_rast && matched_entry && matched_entry->snapshot && matched_entry->snapshot->valid) {
        sibling_count = matched_entry->sibling_count;
        if (sibling_count > 8) {
            held_sibs = calloc(sibling_count, sizeof(*held_sibs));
            if (!held_sibs)
                sib_oom = true;
        }
        for (uint32_t j = 0; !sib_oom && j < sibling_count; j++) {
            if (!hold_pipeline_locked(dev, matched_entry->sibling_libs[j], true)) {
                sib_oom = true;
                break;
            }
            held_sibs[held_sib_count++] = matched_entry->sibling_libs[j];
        }
        if (!sib_oom) {
            matched_entry->snapshot->refs++;
            held_snap = matched_entry->snapshot;
        }
    }
    pthread_mutex_unlock(&dev->lock);

    if (sib_oom) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    if (multiple_pre_rast)
        return VK_ERROR_UNKNOWN;
    if (!found_pre_rast)
        return VK_SUCCESS;
    if (!held_snap || !held_snap->stage_count || held_snap->stage_count > MAX_STAGES || !held_snap->stages) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_UNKNOWN;
    }

    if (sibling_count > UINT32_MAX - lib_ci->libraryCount) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_UNKNOWN;
    }

    int snap_vs = -1;
    for (uint32_t i = 0; i < held_snap->stage_count; i++) {
        if (held_snap->stages[i].info.stage == VK_SHADER_STAGE_VERTEX_BIT) {
            snap_vs = (int)i;
            break;
        }
    }
    if (snap_vs < 0) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_UNKNOWN;
    }

    /* Validate the pNext prefix before creating a temporary pipeline variant. */
    uint32_t prefix_count = 0;
    for (const VkBaseInStructure *s = info->pNext; s != (const VkBaseInStructure *)lib_ci; s = s->pNext) {
        if (!pipeline_pnext_size(s->sType) || prefix_count == MAX_PIPELINE_PNEXT_PREFIX) {
            for (uint32_t j = 0; j < held_sib_count; j++)
                release_held_pipeline(dev, held_sibs[j]);
            if (held_sibs != held_sibs_stack)
                free(held_sibs);
            release_pre_rast_snapshot(dev, held_snap);
            return VK_ERROR_UNKNOWN;
        }
        prefix_count++;
    }

    struct spirv_code swapped_vs = {0};
    enum spirv_rb_result rb = spirv_swap_vertex_rb(held_snap->stages[snap_vs].words,
                                                   held_snap->stages[snap_vs].count, effective_a2r, &swapped_vs);
    if (rb == SPIRV_RB_OOM) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    if (rb == SPIRV_RB_UNSUPPORTED) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_UNKNOWN;
    }
    if (rb == SPIRV_RB_NONE) {
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        *out_a2r_consumed = true;
        return VK_SUCCESS;
    }

    struct owned_pipeline_deps *deps = calloc(1, sizeof(*deps));
    if (!deps) {
        free(swapped_vs.words);
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    if (sibling_count > 0) {
        deps->held_siblings = calloc(sibling_count, sizeof(*deps->held_siblings));
        if (!deps->held_siblings) {
            free(deps);
            free(swapped_vs.words);
            for (uint32_t j = 0; j < held_sib_count; j++)
                release_held_pipeline(dev, held_sibs[j]);
            if (held_sibs != held_sibs_stack)
                free(held_sibs);
            release_pre_rast_snapshot(dev, held_snap);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
    }
    rw->copied_libraries = calloc(lib_ci->libraryCount + sibling_count, sizeof(*rw->copied_libraries));
    if (!rw->copied_libraries) {
        free(deps->held_siblings);
        free(deps);
        free(swapped_vs.words);
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    VkPipelineShaderStageCreateInfo stages[MAX_STAGES];
    VkShaderModule temp_mods[MAX_STAGES] = {0};
    struct spirv_code stripped_stages[MAX_STAGES] = {0};
    VkPipelineColorBlendAttachmentState *blend_attachments = NULL;
    VkResult res = VK_SUCCESS;

    const uint32_t *w[MAX_STAGES] = {0};
    size_t wc[MAX_STAGES] = {0};
    bool uses[MAX_STAGES] = {0};
    bool any_distances = false;
    int gs_idx = -1;
    int tes_idx = -1;
    int consumer = -1;
    for (uint32_t i = 0; i < held_snap->stage_count; i++) {
        stages[i] = held_snap->stages[i].info;
        w[i] = (int)i == snap_vs ? swapped_vs.words : held_snap->stages[i].words;
        wc[i] = (int)i == snap_vs ? swapped_vs.count : held_snap->stages[i].count;
        if (stages[i].stage == VK_SHADER_STAGE_GEOMETRY_BIT)
            gs_idx = (int)i;
        else if (stages[i].stage == VK_SHADER_STAGE_TESSELLATION_EVALUATION_BIT)
            tes_idx = (int)i;
        else if (stages[i].stage == VK_SHADER_STAGE_FRAGMENT_BIT)
            consumer = (int)i;
        if ((dev->emulated & GAPS_SHADER) && spirv_uses_distances(w[i], wc[i])) {
            uses[i] = true;
            any_distances = true;
        }
    }

    if (any_distances && (dev->emulated & GAP_CLIP_DISTANCE)) {
        int producer = gs_idx >= 0 ? gs_idx : (tes_idx >= 0 ? tes_idx : snap_vs);
        bool emulate = producer >= 0 && consumer >= 0 && uses[producer];
        for (uint32_t i = 0; i < held_snap->stage_count && emulate; i++) {
            if ((int)i != producer && (int)i != consumer && uses[i])
                emulate = false;
        }
        if (emulate) {
            struct clip_info produced, consumed;
            spirv_clip_info(w[producer], wc[producer], CLIP_PRODUCER, &produced);
            spirv_clip_info(w[consumer], wc[consumer], CLIP_CONSUMER, &consumed);
            uint32_t location = produced.locations_used > consumed.locations_used ? produced.locations_used
                                                                                   : consumed.locations_used;
            emulate = produced.has_clip && location != UINT32_MAX &&
                      produced.clip_count <= dev->max_varying_locations &&
                      location <= dev->max_varying_locations - produced.clip_count &&
                      spirv_emulate_clip(w[producer], wc[producer], CLIP_PRODUCER, location,
                                         produced.clip_count, &stripped_stages[producer]) &&
                      spirv_emulate_clip(w[consumer], wc[consumer], CLIP_CONSUMER, location,
                                         produced.clip_count, &stripped_stages[consumer]);
            if (emulate) {
                w[producer] = stripped_stages[producer].words;
                wc[producer] = stripped_stages[producer].count;
                w[consumer] = stripped_stages[consumer].words;
                wc[consumer] = stripped_stages[consumer].count;
            } else {
                free(stripped_stages[producer].words);
                free(stripped_stages[consumer].words);
                stripped_stages[producer] = stripped_stages[consumer] = (struct spirv_code){0};
            }
        }
    }

    for (uint32_t i = 0; i < held_snap->stage_count; i++) {
        if (!stripped_stages[i].words && uses[i]) {
            if (!spirv_strip_distances(w[i], wc[i], &stripped_stages[i])) {
                res = VK_ERROR_OUT_OF_HOST_MEMORY;
                goto cleanup;
            }
            w[i] = stripped_stages[i].words;
            wc[i] = stripped_stages[i].count;
        }
        VkShaderModuleCreateInfo mod_ci = {
            .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
            .codeSize = wc[i] * sizeof(uint32_t),
            .pCode = w[i],
        };
        res = dev->CreateShaderModule(dev->handle, &mod_ci, NULL, &temp_mods[i]);
        if (res != VK_SUCCESS) {
            temp_mods[i] = VK_NULL_HANDLE;
            goto cleanup;
        }
        stages[i].module = temp_mods[i];
    }

    VkPipelineViewportStateCreateInfo viewport = held_snap->viewport;
    if (held_snap->has_viewport && (dev->emulated & GAP_MULTI_VIEWPORT)) {
        if (viewport.viewportCount > 1)
            viewport.viewportCount = 1;
        if (viewport.scissorCount > 1)
            viewport.scissorCount = 1;
    }

    VkPipelineRasterizationStateCreateInfo raster = held_snap->raster;
    VkPipelineRasterizationDepthClipStateCreateInfoEXT depth_clip = held_snap->depth_clip;
    if (held_snap->has_raster) {
        if ((dev->emulated & GAP_FILL_MODE) && raster.polygonMode != VK_POLYGON_MODE_FILL)
            raster.polygonMode = VK_POLYGON_MODE_FILL;
        if (held_snap->has_depth_clip) {
            if (dev->emulated & GAP_DEPTH_CLIP) {
                if (!depth_clip.depthClipEnable)
                    raster.depthClampEnable = VK_TRUE;
            } else {
                depth_clip.pNext = NULL;
                raster.pNext = &depth_clip;
            }
        }
    }

    VkPipelineDepthStencilStateCreateInfo depth_stencil = held_snap->depth_stencil;
    if (held_snap->has_depth_stencil && (dev->emulated & GAP_DEPTH_OP) && !depth_stencil.depthTestEnable &&
        depth_stencil.depthCompareOp != VK_COMPARE_OP_ALWAYS) {
        bool dynamic = false;
        if (held_snap->has_dynamic && held_snap->dynamic.pDynamicStates) {
            for (uint32_t i = 0; i < held_snap->dynamic.dynamicStateCount; i++) {
                VkDynamicState st = held_snap->dynamic.pDynamicStates[i];
                if (st == VK_DYNAMIC_STATE_DEPTH_TEST_ENABLE || st == VK_DYNAMIC_STATE_DEPTH_COMPARE_OP)
                    dynamic = true;
            }
        }
        if (!dynamic)
            depth_stencil.depthCompareOp = VK_COMPARE_OP_ALWAYS;
    }

    VkPipelineColorBlendStateCreateInfo color_blend = held_snap->color_blend;
    if (held_snap->has_color_blend && (dev->emulated & GAP_DUAL_SRC_BLEND) && color_blend.attachmentCount &&
        color_blend.pAttachments) {
        blend_attachments = calloc(color_blend.attachmentCount, sizeof(*blend_attachments));
        if (!blend_attachments) {
            res = VK_ERROR_OUT_OF_HOST_MEMORY;
            goto cleanup;
        }
        memcpy(blend_attachments, color_blend.pAttachments,
               color_blend.attachmentCount * sizeof(*blend_attachments));
        for (uint32_t i = 0; i < color_blend.attachmentCount; i++) {
            VkPipelineColorBlendAttachmentState *a = &blend_attachments[i];
            single_source_equation(&a->srcColorBlendFactor, &a->dstColorBlendFactor, &a->srcAlphaBlendFactor,
                                   &a->dstAlphaBlendFactor);
        }
        color_blend.pAttachments = blend_attachments;
    }

    bool caller_fail_on_compile =
        (pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT) != 0;
    VkPipelineCreateFlags variant_flags =
        held_snap->flags & ~(VK_PIPELINE_CREATE_DERIVATIVE_BIT |
                             VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT);
    if (caller_fail_on_compile)
        variant_flags |= VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT;

    VkPipelineCreateFlags2CreateInfo flags2_ci = {0};
    VkGraphicsPipelineLibraryCreateInfoEXT gpl_ci = {0};
    VkPipelineRenderingCreateInfo rendering_ci = {0};
    VkGraphicsPipelineCreateInfo variant_ci = {
        .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
        .flags = variant_flags,
        .stageCount = held_snap->stage_count,
        .pStages = stages,
        .pTessellationState = held_snap->has_tess ? &held_snap->tess : NULL,
        .pViewportState = held_snap->has_viewport ? &viewport : NULL,
        .pRasterizationState = held_snap->has_raster ? &raster : NULL,
        .pMultisampleState = held_snap->has_multisample ? &held_snap->multisample : NULL,
        .pDepthStencilState = held_snap->has_depth_stencil ? &depth_stencil : NULL,
        .pColorBlendState = held_snap->has_color_blend ? &color_blend : NULL,
        .pDynamicState = held_snap->has_dynamic ? &held_snap->dynamic : NULL,
        .layout = held_snap->layout,
        .renderPass = held_snap->render_pass,
        .subpass = held_snap->subpass,
    };
    const VkBaseInStructure **vnext = (const VkBaseInStructure **)&variant_ci.pNext;
    if (held_snap->has_flags2) {
        VkPipelineCreateFlags2 variant_flags2 =
            held_snap->flags2 & ~(VK_PIPELINE_CREATE_2_DERIVATIVE_BIT |
                                  VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT);
        if (caller_fail_on_compile)
            variant_flags2 |= VK_PIPELINE_CREATE_2_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT;
        flags2_ci = (VkPipelineCreateFlags2CreateInfo){
            .sType = VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO,
            .flags = variant_flags2,
        };
        *vnext = (const VkBaseInStructure *)&flags2_ci;
        vnext = (const VkBaseInStructure **)&flags2_ci.pNext;
    }
    if (held_snap->has_gpl) {
        gpl_ci = (VkGraphicsPipelineLibraryCreateInfoEXT){
            .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT,
            .flags = held_snap->gpl_flags,
        };
        *vnext = (const VkBaseInStructure *)&gpl_ci;
        vnext = (const VkBaseInStructure **)&gpl_ci.pNext;
    }
    if (held_snap->has_rendering) {
        rendering_ci = held_snap->rendering;
        rendering_ci.pNext = NULL;
        *vnext = (const VkBaseInStructure *)&rendering_ci;
    }

    res = dev->CreateGraphicsPipelines(dev->handle, cache, 1, &variant_ci, NULL, &deps->temp_pre_rast_lib);
    if (res != VK_SUCCESS) {
        if (deps->temp_pre_rast_lib != VK_NULL_HANDLE && dev->DestroyPipeline)
            dev->DestroyPipeline(dev->handle, deps->temp_pre_rast_lib, NULL);
        deps->temp_pre_rast_lib = VK_NULL_HANDLE;
    }

cleanup:
    free(blend_attachments);
    for (uint32_t i = 0; i < held_snap->stage_count; i++) {
        if (temp_mods[i] != VK_NULL_HANDLE)
            dev->DestroyShaderModule(dev->handle, temp_mods[i], NULL);
        free(stripped_stages[i].words);
    }
    free(swapped_vs.words);

    if (res != VK_SUCCESS) {
        free(deps->held_siblings);
        free(deps);
        free(rw->copied_libraries);
        rw->copied_libraries = NULL;
        for (uint32_t j = 0; j < held_sib_count; j++)
            release_held_pipeline(dev, held_sibs[j]);
        if (held_sibs != held_sibs_stack)
            free(held_sibs);
        release_pre_rast_snapshot(dev, held_snap);
        return res;
    }

    for (uint32_t i = 0; i < pre_rast_idx; i++)
        rw->copied_libraries[i] = lib_ci->pLibraries[i];
    rw->copied_libraries[pre_rast_idx] = deps->temp_pre_rast_lib;
    for (uint32_t j = 0; j < sibling_count; j++) {
        rw->copied_libraries[pre_rast_idx + 1 + j] = held_sibs[j];
        deps->held_siblings[j] = held_sibs[j];
    }
    for (uint32_t i = pre_rast_idx + 1; i < lib_ci->libraryCount; i++)
        rw->copied_libraries[i + sibling_count] = lib_ci->pLibraries[i];
    deps->held_sibling_count = sibling_count;
    rw->owned_deps = deps;
    if (held_sibs != held_sibs_stack)
        free(held_sibs);
    release_pre_rast_snapshot(dev, held_snap);

    rw->copied_lib_ci = *lib_ci;
    rw->copied_lib_ci.libraryCount = lib_ci->libraryCount + sibling_count;
    rw->copied_lib_ci.pLibraries = rw->copied_libraries;

    const VkBaseInStructure **next = (const VkBaseInStructure **)&info->pNext;
    uint32_t used = 0;
    for (const VkBaseInStructure *s = info->pNext; s != (const VkBaseInStructure *)lib_ci; s = s->pNext) {
        size_t size = pipeline_pnext_size(s->sType);
        memcpy(&rw->pnext_prefix[used], s, size);
        *next = &rw->pnext_prefix[used].base;
        next = (const VkBaseInStructure **)&rw->pnext_prefix[used].base.pNext;
        used++;
    }
    *next = (const VkBaseInStructure *)&rw->copied_lib_ci;
    *out_a2r_consumed = true;
    return VK_SUCCESS;
}

static void analyze_pipeline_state(struct device *dev, const VkGraphicsPipelineCreateInfo *info, bool is_library,
                                   bool *out_has_pre_rast, bool *out_active_raster, bool *out_use_ds,
                                   bool *out_use_cb_attachments)
{
    bool has_gpl = false;
    VkGraphicsPipelineLibraryFlagsEXT gpl_flags = 0;
    bool has_lib_ci = false;
    const VkPipelineRenderingCreateInfo *src_rendering = NULL;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_LIBRARY_CREATE_INFO_EXT && !has_gpl) {
            has_gpl = true;
            gpl_flags = ((const VkGraphicsPipelineLibraryCreateInfoEXT *)s)->flags;
        } else if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR &&
                   ((const VkPipelineLibraryCreateInfoKHR *)s)->libraryCount) {
            has_lib_ci = true;
        } else if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO && !src_rendering &&
                   info->renderPass == VK_NULL_HANDLE) {
            src_rendering = (const VkPipelineRenderingCreateInfo *)s;
        }
    }

    bool has_pre_rast = true;
    bool has_fs = true;
    bool has_foi = true;
    if (has_gpl) {
        has_pre_rast = (gpl_flags & VK_GRAPHICS_PIPELINE_LIBRARY_PRE_RASTERIZATION_SHADERS_BIT_EXT) != 0;
        has_fs = (gpl_flags & VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_SHADER_BIT_EXT) != 0;
        has_foi = (gpl_flags & VK_GRAPHICS_PIPELINE_LIBRARY_FRAGMENT_OUTPUT_INTERFACE_BIT_EXT) != 0;
    } else if (is_library && has_lib_ci) {
        has_pre_rast = false;
        has_fs = false;
        has_foi = false;
    }

    bool dyn_raster_discard = false;
    bool dyn_blend_enable = false;
    bool dyn_blend_eq = false;
    bool dyn_color_write_mask = false;
    if (info->pDynamicState && info->pDynamicState->pDynamicStates) {
        for (uint32_t i = 0; i < info->pDynamicState->dynamicStateCount; i++) {
            VkDynamicState st = info->pDynamicState->pDynamicStates[i];
            if (st == VK_DYNAMIC_STATE_RASTERIZER_DISCARD_ENABLE)
                dyn_raster_discard = true;
            else if (st == VK_DYNAMIC_STATE_COLOR_BLEND_ENABLE_EXT)
                dyn_blend_enable = true;
            else if (st == VK_DYNAMIC_STATE_COLOR_BLEND_EQUATION_EXT)
                dyn_blend_eq = true;
            else if (st == VK_DYNAMIC_STATE_COLOR_WRITE_MASK_EXT)
                dyn_color_write_mask = true;
        }
    }
    bool dyn_blend_attachments = dyn_blend_enable && dyn_blend_eq && dyn_color_write_mask;

    bool raster_discard =
        has_pre_rast && info->pRasterizationState && info->pRasterizationState->rasterizerDiscardEnable;
    bool active_raster = !raster_discard || dyn_raster_discard;

    bool rp_has_ds = false;
    bool rp_has_color = false;
    if (info->renderPass != VK_NULL_HANDLE) {
        if (dev->emulated & GAP_A2R10G10B10_SNORM) {
            pthread_mutex_lock(&dev->lock);
            struct held_dep *rdep = map_get(&dev->render_passes, HANDLE(info->renderPass));
            if (rdep && !rdep->app_destroyed && info->subpass < rdep->subpass_count) {
                rp_has_ds = (rdep->subpass_flags[info->subpass] & RP_SUBPASS_HAS_DS) != 0;
                rp_has_color = (rdep->subpass_flags[info->subpass] & RP_SUBPASS_HAS_COLOR) != 0;
            }
            pthread_mutex_unlock(&dev->lock);
        } else {
            rp_has_ds = true;
            rp_has_color = true;
        }
    } else if (src_rendering) {
        rp_has_ds = src_rendering->depthAttachmentFormat != VK_FORMAT_UNDEFINED ||
                    src_rendering->stencilAttachmentFormat != VK_FORMAT_UNDEFINED;
        rp_has_color = src_rendering->colorAttachmentCount != 0;
    } else {
        rp_has_ds = !has_gpl;
        rp_has_color = !has_gpl;
    }

    *out_has_pre_rast = has_pre_rast;
    *out_active_raster = active_raster;
    *out_use_ds = has_fs && active_raster && rp_has_ds && info->pDepthStencilState != NULL;
    *out_use_cb_attachments =
        has_foi && active_raster && rp_has_color && !dyn_blend_attachments && info->pColorBlendState != NULL;
}

static VkResult rewrite_pipeline(struct device *dev, VkPipelineCache cache, VkGraphicsPipelineCreateInfo *info,
                                 struct pipeline_rewrite *rw, uint64_t *out_a2r_mask)
{
    bool is_library = (pipeline_create_flags(info) & VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR) != 0;
    bool has_pre_rast = true;
    bool active_raster = true;
    bool use_ds = false;
    bool use_cb_attachments = false;
    analyze_pipeline_state(dev, info, is_library, &has_pre_rast, &active_raster, &use_ds, &use_cb_attachments);

    if ((dev->emulated & GAP_FILL_MODE) && has_pre_rast && info->pRasterizationState &&
        info->pRasterizationState->polygonMode != VK_POLYGON_MODE_FILL) {
        rw->rasterization = *info->pRasterizationState;
        rw->rasterization.polygonMode = VK_POLYGON_MODE_FILL;
        info->pRasterizationState = &rw->rasterization;
    }
    /* No VK_EXT_depth_clip_enable: depth clipping off is the nearest the driver has as depth clamp. */
    if ((dev->emulated & GAP_DEPTH_CLIP) && has_pre_rast && info->pRasterizationState) {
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
    if ((dev->emulated & GAP_MULTI_VIEWPORT) && has_pre_rast && active_raster && info->pViewportState &&
        (info->pViewportState->viewportCount > 1 || info->pViewportState->scissorCount > 1)) {
        rw->viewport = *info->pViewportState;
        if (rw->viewport.viewportCount > 1)
            rw->viewport.viewportCount = 1;
        if (rw->viewport.scissorCount > 1)
            rw->viewport.scissorCount = 1;
        info->pViewportState = &rw->viewport;
    }
    if ((dev->emulated & GAP_DEPTH_OP) && use_ds && !info->pDepthStencilState->depthTestEnable &&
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
    if ((dev->emulated & GAP_DUAL_SRC_BLEND) && use_cb_attachments) {
        if (!rewrite_blend(info, rw))
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        if (rw->attachments)
            info->pColorBlendState = &rw->blend;
    }
    uint32_t linked_flags = 0;
    uint64_t linked_a2r = 0;
    linked_library_info(dev, info, &linked_flags, &linked_a2r);
    bool static_vi = uses_static_vertex_input(info, linked_flags);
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
    uint64_t local_a2r = 0;
    /* Best-effort stand-in for GL_ARB_vertex_type_2_10_10_10_rev (swaps R/B channels in shader). */
    if ((dev->emulated & GAP_A2R10G10B10_SNORM) && static_vi &&
        info->pVertexInputState->vertexAttributeDescriptionCount &&
        info->pVertexInputState->pVertexAttributeDescriptions) {
        bool need_remap = false;
        for (uint32_t i = 0; i < info->pVertexInputState->vertexAttributeDescriptionCount; i++) {
            if (info->pVertexInputState->pVertexAttributeDescriptions[i].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32) {
                if (info->pVertexInputState->pVertexAttributeDescriptions[i].location >= 64)
                    return VK_ERROR_UNKNOWN;
                need_remap = true;
            }
        }
        if (need_remap) {
            uint32_t n = info->pVertexInputState->vertexAttributeDescriptionCount;
            rw->vertex_attribs = calloc(n, sizeof(*rw->vertex_attribs));
            if (!rw->vertex_attribs)
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            if (warn_once(WARN_A2R_SNORM))
                layer_log("remapping vertex format A2R10G10B10_SNORM to A2B10G10R10_SNORM (R/B channels swapped) in shader");
            memcpy(rw->vertex_attribs, info->pVertexInputState->pVertexAttributeDescriptions,
                   n * sizeof(*rw->vertex_attribs));
            for (uint32_t i = 0; i < n; i++) {
                if (rw->vertex_attribs[i].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32) {
                    rw->vertex_attribs[i].format = VK_FORMAT_A2B10G10R10_SNORM_PACK32;
                    local_a2r |= (1ull << rw->vertex_attribs[i].location);
                }
            }
            if (info->pVertexInputState != &rw->vertex_input) {
                rw->vertex_input = *info->pVertexInputState;
                info->pVertexInputState = &rw->vertex_input;
            }
            rw->vertex_input.pVertexAttributeDescriptions = rw->vertex_attribs;
        }
    }
    uint64_t effective_a2r = local_a2r | linked_a2r;
    bool a2r_consumed = false;
    if (effective_a2r != 0 && stage_index(info, VK_SHADER_STAGE_VERTEX_BIT) < 0) {
        VkResult link_res = link_time_swap_pre_rast(dev, cache, info, rw, effective_a2r, &a2r_consumed);
        if (link_res != VK_SUCCESS)
            return link_res;
    }
    VkResult shader_result = rewrite_shaders(dev, info, rw, a2r_consumed ? 0 : effective_a2r, is_library);
    if (shader_result != VK_SUCCESS)
        return shader_result;
    uint64_t pending_a2r =
        (a2r_consumed || (is_library && stage_index(info, VK_SHADER_STAGE_VERTEX_BIT) >= 0)) ? 0 : effective_a2r;
    if (out_a2r_mask)
        *out_a2r_mask = pending_a2r;
    return VK_SUCCESS;
}

static void undo_rewrite(struct device *dev, struct pipeline_rewrite *rw)
{
    if (rw->clip_prev)
        rw->clip_prev->pNext = rw->clip_node;
    release_owned_pipeline_deps(dev, rw->owned_deps);
    rw->owned_deps = NULL;
    free(rw->copied_libraries);
    for (uint32_t i = 0; i < MAX_STAGES; i++) {
        if (rw->temporary[i] != VK_NULL_HANDLE)
            dev->DestroyShaderModule(dev->handle, rw->temporary[i], NULL);
        free(rw->code[i].words);
        free(rw->single[i].words);
        free(rw->comp[i].words);
        free(rw->rb_swap[i].words);
    }
    free(rw->attachments);
    free(rw->vertex_attribs);
    *rw = (struct pipeline_rewrite){0};
}

static bool clear_derivative_flag(VkGraphicsPipelineCreateInfo *info, struct pipeline_rewrite *rw)
{
    info->flags &= ~VK_PIPELINE_CREATE_DERIVATIVE_BIT;
    info->basePipelineIndex = -1;

    const VkBaseInStructure *f2 = NULL;
    for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO) {
            f2 = s;
            break;
        }
    }
    if (!f2 || !(((const VkPipelineCreateFlags2CreateInfo *)f2)->flags & VK_PIPELINE_CREATE_2_DERIVATIVE_BIT))
        return true;

    for (uint32_t i = 0; i < MAX_PIPELINE_PNEXT_PREFIX; i++) {
        if ((const void *)f2 == (const void *)&rw->pnext_prefix[i]) {
            rw->pnext_prefix[i].flags2.flags &= ~VK_PIPELINE_CREATE_2_DERIVATIVE_BIT;
            return true;
        }
    }

    const VkBaseInStructure **head = (const VkBaseInStructure **)&info->pNext;
    if (rw->copied_libraries) {
        for (const VkBaseInStructure *s = rw->copied_lib_ci.pNext; s; s = s->pNext) {
            if (s == f2) {
                head = (const VkBaseInStructure **)&rw->copied_lib_ci.pNext;
                break;
            }
        }
    }

    uint32_t count = 0;
    for (const VkBaseInStructure *s = *head; s != f2; s = s->pNext) {
        if (!s || !pipeline_pnext_size(s->sType) || count == MAX_PIPELINE_PNEXT_PREFIX)
            return false;
        count++;
    }

    const VkBaseInStructure **next = head;
    uint32_t idx = 0;
    for (const VkBaseInStructure *s = *head; s != f2; s = s->pNext) {
        size_t sz = pipeline_pnext_size(s->sType);
        memcpy(&rw->deriv_pnext_prefix[idx], s, sz);
        *next = &rw->deriv_pnext_prefix[idx].base;
        next = (const VkBaseInStructure **)&rw->deriv_pnext_prefix[idx].base.pNext;
        idx++;
    }
    rw->deriv_flags2 = *(const VkPipelineCreateFlags2CreateInfo *)f2;
    rw->deriv_flags2.flags &= ~VK_PIPELINE_CREATE_2_DERIVATIVE_BIT;
    *next = (const VkBaseInStructure *)&rw->deriv_flags2;
    return true;
}

VKAPI_ATTR VkResult VKAPI_CALL CreateGraphicsPipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                       const VkGraphicsPipelineCreateInfo *infos,
                                                       const VkAllocationCallbacks *allocator, VkPipeline *pipelines)
{
    struct device *dev = device_from_handle(device);
    bool track_null_alloc = (dev->emulated & GAP_A2R10G10B10_SNORM) && allocator != NULL;
    const VkAllocationCallbacks *down_alloc = track_null_alloc ? NULL : allocator;
    VkGraphicsPipelineCreateInfo *copies = calloc(count, sizeof(*copies));
    struct pipeline_rewrite *rewrites = calloc(count, sizeof(*rewrites));
    uint32_t active_idx_stack[16];
    VkPipeline active_pipes_stack[16];
    int32_t orig_to_active_stack[16];
    uint32_t *active_idx = active_idx_stack;
    VkPipeline *active_pipelines = active_pipes_stack;
    int32_t *orig_to_active = orig_to_active_stack;
    if (count > 16) {
        active_idx = calloc(count, sizeof(*active_idx));
        active_pipelines = calloc(count, sizeof(*active_pipelines));
        orig_to_active = calloc(count, sizeof(*orig_to_active));
    }
    if (count && (!copies || !rewrites || !active_idx || !active_pipelines || !orig_to_active)) {
        for (uint32_t i = 0; i < count; i++)
            pipelines[i] = VK_NULL_HANDLE;
        free(copies);
        free(rewrites);
        if (active_idx != active_idx_stack)
            free(active_idx);
        if (active_pipelines != active_pipes_stack)
            free(active_pipelines);
        if (orig_to_active != orig_to_active_stack)
            free(orig_to_active);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    for (uint32_t i = 0; i < count; i++)
        orig_to_active[i] = -1;

    uint32_t active_count = 0;
    bool compile_required = false;
    for (uint32_t i = 0; i < count; i++) {
        copies[active_count] = infos[i];
        VkResult rewrite_result =
            rewrite_pipeline(dev, cache, &copies[active_count], &rewrites[i], &rewrites[i].a2r_mask);
        if (rewrite_result == VK_PIPELINE_COMPILE_REQUIRED) {
            undo_rewrite(dev, &rewrites[i]);
            pipelines[i] = VK_NULL_HANDLE;
            compile_required = true;
            if (pipeline_create_flags(&infos[i]) & VK_PIPELINE_CREATE_2_EARLY_RETURN_ON_FAILURE_BIT) {
                for (uint32_t j = i + 1; j < count; j++)
                    pipelines[j] = VK_NULL_HANDLE;
                break;
            }
            continue;
        }
        if (rewrite_result != VK_SUCCESS) {
            for (uint32_t j = 0; j <= i; j++)
                undo_rewrite(dev, &rewrites[j]);
            for (uint32_t j = 0; j < count; j++)
                pipelines[j] = VK_NULL_HANDLE;
            free(rewrites);
            free(copies);
            if (active_idx != active_idx_stack)
                free(active_idx);
            if (active_pipelines != active_pipes_stack)
                free(active_pipelines);
            if (orig_to_active != orig_to_active_stack)
                free(orig_to_active);
            return rewrite_result;
        }
        orig_to_active[i] = (int32_t)active_count;
        active_idx[active_count++] = i;
    }

    if (active_count == 0) {
        VkResult result = VK_PIPELINE_COMPILE_REQUIRED;
        if (count == 0)
            result = dev->CreateGraphicsPipelines(device, cache, 0, copies, allocator, pipelines);
        free(rewrites);
        free(copies);
        if (active_idx != active_idx_stack)
            free(active_idx);
        if (active_pipelines != active_pipes_stack)
            free(active_pipelines);
        if (orig_to_active != orig_to_active_stack)
            free(orig_to_active);
        return result;
    }

    if (active_count < count) {
        for (uint32_t k = 0; k < active_count; k++) {
            VkPipelineCreateFlags2 eff = pipeline_create_flags(&copies[k]);
            if ((eff & VK_PIPELINE_CREATE_2_DERIVATIVE_BIT) &&
                copies[k].basePipelineHandle == VK_NULL_HANDLE &&
                copies[k].basePipelineIndex >= 0) {
                int32_t base = copies[k].basePipelineIndex;
                if ((uint32_t)base < count && orig_to_active[base] >= 0) {
                    copies[k].basePipelineIndex = orig_to_active[base];
                } else if (!clear_derivative_flag(&copies[k], &rewrites[active_idx[k]])) {
                    for (uint32_t j = 0; j < active_count; j++)
                        undo_rewrite(dev, &rewrites[active_idx[j]]);
                    for (uint32_t j = 0; j < count; j++)
                        pipelines[j] = VK_NULL_HANDLE;
                    free(rewrites);
                    free(copies);
                    if (active_idx != active_idx_stack)
                        free(active_idx);
                    if (active_pipelines != active_pipes_stack)
                        free(active_pipelines);
                    if (orig_to_active != orig_to_active_stack)
                        free(orig_to_active);
                    return VK_ERROR_UNKNOWN;
                }
            }
        }
    }

    uint32_t owned_needed = 0;
    for (uint32_t k = 0; k < active_count; k++) {
        if (rewrites[active_idx[k]].owned_deps != NULL)
            owned_needed++;
    }
    if (owned_needed > 0) {
        pthread_mutex_lock(&dev->lock);
        bool reserved = map_reserve(&dev->owned_temp_libs, owned_needed);
        pthread_mutex_unlock(&dev->lock);
        if (!reserved) {
            for (uint32_t k = 0; k < active_count; k++)
                undo_rewrite(dev, &rewrites[active_idx[k]]);
            for (uint32_t i = 0; i < count; i++)
                pipelines[i] = VK_NULL_HANDLE;
            free(rewrites);
            free(copies);
            if (active_idx != active_idx_stack)
                free(active_idx);
            if (active_pipelines != active_pipes_stack)
                free(active_pipelines);
            if (orig_to_active != orig_to_active_stack)
                free(orig_to_active);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
    }
    if (track_null_alloc) {
        pthread_mutex_lock(&dev->lock);
        bool reserved = map_reserve(&dev->null_alloc_pipelines, active_count);
        if (!reserved && owned_needed > 0)
            map_unreserve(&dev->owned_temp_libs, owned_needed);
        pthread_mutex_unlock(&dev->lock);
        if (!reserved) {
            for (uint32_t k = 0; k < active_count; k++)
                undo_rewrite(dev, &rewrites[active_idx[k]]);
            for (uint32_t i = 0; i < count; i++)
                pipelines[i] = VK_NULL_HANDLE;
            free(rewrites);
            free(copies);
            if (active_idx != active_idx_stack)
                free(active_idx);
            if (active_pipelines != active_pipes_stack)
                free(active_pipelines);
            if (orig_to_active != orig_to_active_stack)
                free(orig_to_active);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
    }

    VkResult result;
    if (active_count == count) {
        result = dev->CreateGraphicsPipelines(device, cache, count, copies, down_alloc, pipelines);
    } else {
        result = dev->CreateGraphicsPipelines(device, cache, active_count, copies, down_alloc, active_pipelines);
        for (uint32_t k = 0; k < active_count; k++)
            pipelines[active_idx[k]] = active_pipelines[k];
    }

    bool record_failed = false;
    for (uint32_t k = 0; k < active_count; k++) {
        uint32_t orig = active_idx[k];
        if (rewrites[orig].owned_deps != NULL) {
            pthread_mutex_lock(&dev->lock);
            if (pipelines[orig] != VK_NULL_HANDLE) {
                map_put_reserved(&dev->owned_temp_libs, HANDLE(pipelines[orig]), rewrites[orig].owned_deps);
                rewrites[orig].owned_deps = NULL;
            } else {
                map_unreserve(&dev->owned_temp_libs, 1);
            }
            pthread_mutex_unlock(&dev->lock);
        }
        if (track_null_alloc) {
            pthread_mutex_lock(&dev->lock);
            if (pipelines[orig] != VK_NULL_HANDLE)
                map_put_reserved(&dev->null_alloc_pipelines, HANDLE(pipelines[orig]), (void *)(uintptr_t)1);
            else
                map_unreserve(&dev->null_alloc_pipelines, 1);
            pthread_mutex_unlock(&dev->lock);
        }
        if (!record_failed && pipelines[orig] != VK_NULL_HANDLE) {
            if (dev->emulated & (GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM)) {
                if (!record_pipeline_library(dev, pipelines[orig], &infos[orig], &rewrites[orig]))
                    record_failed = true;
            }
            if (!record_failed && (dev->emulated & GAP_DEPTH_OP)) {
                if (!depth_pipeline_record(dev, pipelines[orig], &infos[orig]))
                    record_failed = true;
            }
        }
        undo_rewrite(dev, &rewrites[orig]);
    }
    if (record_failed) {
        for (uint32_t k = 0; k < active_count; k++) {
            uint32_t orig = active_idx[k];
            if (pipelines[orig] != VK_NULL_HANDLE) {
                struct detached_pipeline detached;
                bool defer_destroy = pipeline_detach(dev, pipelines[orig], &detached);
                if (!defer_destroy && dev->DestroyPipeline)
                    dev->DestroyPipeline(device, pipelines[orig], detached.use_null_alloc ? NULL : allocator);
                pipeline_release_detached(dev, &detached);
                pipelines[orig] = VK_NULL_HANDLE;
            }
        }
        result = VK_ERROR_OUT_OF_HOST_MEMORY;
    } else if (result == VK_SUCCESS && compile_required) {
        result = VK_PIPELINE_COMPILE_REQUIRED;
    }
    free(rewrites);
    free(copies);
    if (active_idx != active_idx_stack)
        free(active_idx);
    if (active_pipelines != active_pipes_stack)
        free(active_pipelines);
    if (orig_to_active != orig_to_active_stack)
        free(orig_to_active);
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
            VkResult sr = use_stage_code(dev, &copies[i].stage, &rewrites[i], &code, 0);
            /* Inline SPIR-V version lowering is best-effort; use_stage_code already restored stage.pNext. */
            if (sr != VK_SUCCESS && sr != VK_ERROR_UNKNOWN) {
                for (uint32_t j = 0; j <= i; j++)
                    undo_rewrite(dev, &rewrites[j]);
                for (uint32_t j = 0; j < count; j++)
                    pipelines[j] = VK_NULL_HANDLE;
                free(rewrites);
                free(copies);
                return sr;
            }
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

void cmd_recording_error_mark(struct device *dev, VkCommandBuffer cmd, VkResult error)
{
    pthread_mutex_lock(&dev->lock);
    struct command_buffer *state = map_get(&dev->command_buffers, HANDLE(cmd));
    if (state && (state->recording_error == VK_SUCCESS || error == VK_ERROR_OUT_OF_HOST_MEMORY))
        state->recording_error = error;
    pthread_mutex_unlock(&dev->lock);
}

void cmd_recording_oom_mark(struct device *dev, VkCommandBuffer cmd)
{
    cmd_recording_error_mark(dev, cmd, VK_ERROR_OUT_OF_HOST_MEMORY);
}

static VkResult pipeline_cmd_error_take(struct device *dev, VkCommandBuffer cmd)
{
    pthread_mutex_lock(&dev->lock);
    struct command_buffer *state = map_get(&dev->command_buffers, HANDLE(cmd));
    VkResult err = state ? state->recording_error : VK_SUCCESS;
    if (state)
        state->recording_error = VK_SUCCESS;
    pthread_mutex_unlock(&dev->lock);
    return err;
}

VKAPI_ATTR VkResult VKAPI_CALL EndCommandBuffer(VkCommandBuffer cmd)
{
    struct device *dev = device_from_handle(cmd);
    VkResult err = pipeline_cmd_error_take(dev, cmd);
    VkResult result = dev->EndCommandBuffer(cmd);
    return err != VK_SUCCESS ? err : result;
}

VKAPI_ATTR void VKAPI_CALL CmdSetVertexInputEXT(
    VkCommandBuffer cmd, uint32_t binding_count, const VkVertexInputBindingDescription2EXT *bindings,
    uint32_t attribute_count, const VkVertexInputAttributeDescription2EXT *attributes)
{
    struct device *dev = device_from_handle(cmd);
    VkVertexInputBindingDescription2EXT bstack[VERTEX_INPUT_STACK_MAX];
    VkVertexInputBindingDescription2EXT *bcopy = NULL, *bheap = NULL;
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
    if (oom) {
        layer_log("CmdSetVertexInputEXT: out of host memory; recording failure for EndCommandBuffer");
        cmd_recording_oom_mark(dev, cmd);
        free(bheap);
        return;
    }
    if ((dev->emulated & GAP_A2R10G10B10_SNORM) && attribute_count && attributes) {
        for (uint32_t i = 0; i < attribute_count; i++) {
            if (attributes[i].format == VK_FORMAT_A2R10G10B10_SNORM_PACK32) {
                if (warn_once(WARN_DYN_A2R_SNORM)) {
                    layer_log("dynamic vertex format A2R10G10B10_SNORM cannot be channel-swapped without static "
                              "vertex input; failing command buffer");
                }
                cmd_recording_error_mark(dev, cmd, VK_ERROR_UNKNOWN);
                free(bheap);
                return;
            }
        }
    }
    dev->CmdSetVertexInputEXT(cmd, binding_count, bcopy ? bcopy : bindings, attribute_count, attributes);
    free(bheap);
}
