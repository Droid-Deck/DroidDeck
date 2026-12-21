#define _GNU_SOURCE
#include "mali_compat.h"

#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define LAYER_NAME "VK_LAYER_DROIDDECK_mali_compat"

static pthread_mutex_t global_lock = PTHREAD_MUTEX_INITIALIZER;
static struct instance *instances;
static struct device *devices;
static struct instance *retired_instances = NULL;

void layer_log(const char *format, ...)
{
    char line[512];
    va_list args;
    va_start(args, format);
    vsnprintf(line, sizeof(line), format, args);
    va_end(args);
    fprintf(stderr, "droiddeck-mali-compat: %s\n", line);
}

/* The loader's dispatch table pointer: shared by an instance and its physical devices, and by a
 * device and its queues and command buffers. */
static void *dispatch_key(const void *dispatchable)
{
    return *(void *const *)dispatchable;
}

struct instance *instance_from_handle(const void *dispatchable)
{
    void *key = dispatch_key(dispatchable);
    pthread_mutex_lock(&global_lock);
    struct instance *inst = instances;
    while (inst && inst->key != key)
        inst = inst->next;
    pthread_mutex_unlock(&global_lock);
    return inst;
}

struct device *device_from_handle(const void *dispatchable)
{
    void *key = dispatch_key(dispatchable);
    pthread_mutex_lock(&global_lock);
    struct device *dev = devices;
    while (dev && dev->key != key)
        dev = dev->next;
    pthread_mutex_unlock(&global_lock);
    return dev;
}

static uint64_t hash(uint64_t key)
{
    key ^= key >> 33;
    key *= 0xff51afd7ed558ccdull;
    key ^= key >> 33;
    return key;
}

/* Key 0 marks an empty slot, so VK_NULL_HANDLE is never looked up, stored or removed. Destroying a
 * null handle is valid Vulkan, and map_remove(0) would otherwise match an empty slot and drop count. */
void *map_get(const struct handle_map *map, uint64_t key)
{
    if (!map->capacity || !key)
        return NULL;
    for (uint32_t i = hash(key) & (map->capacity - 1);; i = (i + 1) & (map->capacity - 1)) {
        if (map->keys[i] == key)
            return map->values[i];
        if (!map->keys[i])
            return NULL;
    }
}

static void map_insert_unchecked(struct handle_map *map, uint64_t key, void *value)
{
    uint32_t mask = map->capacity - 1;
    uint32_t i = hash(key) & mask;
    while (map->keys[i] && map->keys[i] != key)
        i = (i + 1) & mask;
    if (!map->keys[i])
        map->count++;
    map->keys[i] = key;
    map->values[i] = value;
}

static bool map_grow(struct handle_map *map)
{
    if (map->capacity >= (1u << 28))
        return false;
    uint32_t next_cap = map->capacity ? map->capacity * 2 : 64;
    struct handle_map bigger = {
        .capacity = next_cap,
        .reserved = map->reserved,
        .keys = calloc(next_cap, sizeof(*map->keys)),
        .values = calloc(next_cap, sizeof(*map->values)),
    };
    if (!bigger.keys || !bigger.values) {
        free(bigger.keys);
        free(bigger.values);
        return false;
    }
    for (uint32_t i = 0; i < map->capacity; i++) {
        if (map->keys[i])
            map_insert_unchecked(&bigger, map->keys[i], map->values[i]);
    }
    free(map->keys);
    free(map->values);
    *map = bigger;
    return true;
}

bool map_reserve(struct handle_map *map, uint32_t extra)
{
    if ((uint64_t)map->count + map->reserved + extra > UINT32_MAX)
        return false;
    uint64_t needed = (uint64_t)map->count + map->reserved + extra;
    while (needed * 4 > (uint64_t)map->capacity * 3) {
        if (!map_grow(map))
            return false;
    }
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
    if (!key || !map->capacity)
        return;
    uint32_t mask = map->capacity - 1;
    for (uint32_t i = hash(key) & mask; map->keys[i]; i = (i + 1) & mask) {
        if (map->keys[i] == key) {
            map->values[i] = value;
            return;
        }
    }
    map_insert_unchecked(map, key, value);
}

bool map_put(struct handle_map *map, uint64_t key, void *value)
{
    if (!key)
        return false;
    if (map->capacity) {
        uint32_t mask = map->capacity - 1;
        for (uint32_t i = hash(key) & mask; map->keys[i]; i = (i + 1) & mask) {
            if (map->keys[i] == key) {
                map->values[i] = value;
                return true;
            }
        }
    }
    if (((uint64_t)map->count + map->reserved + 1) * 4 > (uint64_t)map->capacity * 3) {
        if (!map_grow(map))
            return false;
    }
    map_insert_unchecked(map, key, value);
    return true;
}

void *map_remove(struct handle_map *map, uint64_t key)
{
    if (!map->capacity || !key)
        return NULL;
    uint32_t mask = map->capacity - 1;
    uint32_t i = hash(key) & mask;
    while (map->keys[i] != key) {
        if (!map->keys[i])
            return NULL;
        i = (i + 1) & mask;
    }
    void *value = map->values[i];
    map->count--;
    /* Backward-shift deletion keeps every remaining key reachable from its home slot. */
    for (uint32_t j = (i + 1) & mask; map->keys[j]; j = (j + 1) & mask) {
        uint32_t home = hash(map->keys[j]) & mask;
        if (((j - home) & mask) >= ((j - i) & mask)) {
            map->keys[i] = map->keys[j];
            map->values[i] = map->values[j];
            i = j;
        }
    }
    map->keys[i] = 0;
    map->values[i] = NULL;
    return value;
}

void map_free(struct handle_map *map)
{
    free(map->keys);
    free(map->values);
    *map = (struct handle_map){0};
}

/* Wine processes by default. DROIDDECK_MALI_COMPAT=1 (the app's Venus route) turns it on everywhere
 * but gamescope, so Zink in the Steam client and Xwayland gets robustness2's nullDescriptor, which it
 * requires; gamescope runs fine on the driver's own features. =all includes gamescope too. */
static bool wanted(void)
{
    const char *setting = getenv("DROIDDECK_MALI_COMPAT");
    if (setting) {
        if (strcmp(setting, "0") == 0)
            return false;
        if (strcmp(setting, "all") == 0)
            return true;
        return strcmp(program_invocation_short_name, "gamescope") != 0;
    }
    return getenv("WINEPREFIX") != NULL;
}

/* Clamping vertex attribute divisors != 1 to 1 is lossy for games that actually depend on
 * divisor > 1 or 0, so it is opt-in via DROIDDECK_MALI_COMPAT_CLAMP_DIVISOR=1 (set per-game
 * for games like Mewgenics that require VK_EXT_vertex_attribute_divisor on Mali/Venus). */
static bool clamp_divisor_wanted(void)
{
    const char *setting = getenv("DROIDDECK_MALI_COMPAT_CLAMP_DIVISOR");
    return setting && strcmp(setting, "1") == 0;
}

/* DROIDDECK_MALI_COMPAT_TRACE=1: what an application asks before it creates a device (Zink on a
 * Mali-G615 through Venus gave up before vkCreateDevice without a word). */
static bool tracing(void)
{
    static int on = -1;
    if (on < 0) {
        const char *v = getenv("DROIDDECK_MALI_COMPAT_TRACE");
        on = v && *v && strcmp(v, "0") != 0;
    }
    return on;
}

static bool ext_list_has(const VkExtensionProperties *extensions, uint32_t count, const char *name)
{
    if (!extensions)
        return false;
    for (uint32_t i = 0; i < count; i++) {
        if (strcmp(extensions[i].extensionName, name) == 0)
            return true;
    }
    return false;
}

uint32_t physical_device_gaps(struct instance *inst, VkPhysicalDevice physical_device)
{
    pthread_mutex_lock(&inst->lock);
    for (uint32_t i = 0; i < inst->physical_device_count; i++) {
        if (inst->physical_devices[i].handle == physical_device) {
            uint32_t gaps = inst->physical_devices[i].gaps;
            pthread_mutex_unlock(&inst->lock);
            return gaps;
        }
    }
    pthread_mutex_unlock(&inst->lock);

    uint32_t ext_count = 0;
    VkResult ext_res = inst->EnumerateDeviceExtensionProperties(physical_device, NULL, &ext_count, NULL);
    VkExtensionProperties *extensions = NULL;
    bool ext_ok = (ext_res == VK_SUCCESS);
    if (ext_ok && ext_count) {
        extensions = calloc(ext_count, sizeof(*extensions));
        if (!extensions) {
            ext_ok = false;
        } else {
            ext_res = inst->EnumerateDeviceExtensionProperties(physical_device, NULL, &ext_count, extensions);
            if (ext_res != VK_SUCCESS)
                ext_ok = false;
        }
    }

    bool robustness2 = ext_ok && ext_list_has(extensions, ext_count, "VK_EXT_robustness2");
    VkPhysicalDeviceRobustness2FeaturesEXT robust = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT,
    };
    VkPhysicalDeviceFeatures2 features = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
        .pNext = robustness2 ? &robust : NULL,
    };
    inst->GetPhysicalDeviceFeatures2(physical_device, &features);
    uint32_t gaps = 0;
    if (!features.features.fillModeNonSolid)
        gaps |= GAP_FILL_MODE;
    if (!features.features.multiViewport)
        gaps |= GAP_MULTI_VIEWPORT;
    if (!features.features.shaderClipDistance)
        gaps |= GAP_CLIP_DISTANCE;
    if (!features.features.shaderCullDistance)
        gaps |= GAP_CULL_DISTANCE;
    if (!features.features.textureCompressionBC)
        gaps |= GAP_BC;
    if (robustness2 && !robust.robustBufferAccess2)
        gaps |= GAP_ROBUSTNESS2;
    if (!features.features.multiDrawIndirect)
        gaps |= GAP_MULTI_DRAW;
    if (!features.features.dualSrcBlend)
        gaps |= GAP_DUAL_SRC_BLEND;
    if (ext_ok) {
        if (!ext_list_has(extensions, ext_count, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME))
            gaps |= GAP_DEPTH_CLIP;
        /* No robustness2 at all: the extension is offered with robustBufferAccess2 (as robustBufferAccess)
         * and nullDescriptor (stand-ins, draw.c). */
        if (!robustness2)
            gaps |= GAP_ROBUSTNESS2 | GAP_NULL_DESCRIPTOR;
        if (clamp_divisor_wanted() &&
            !ext_list_has(extensions, ext_count, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME) &&
            !ext_list_has(extensions, ext_count, VK_KHR_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME))
            gaps |= GAP_VERTEX_DIVISOR;
    }
    free(extensions);
    if (inst->GetPhysicalDeviceFormatProperties) {
        VkFormatProperties a2r_snorm = {0}, a2b_snorm = {0};
        inst->GetPhysicalDeviceFormatProperties(physical_device, VK_FORMAT_A2R10G10B10_SNORM_PACK32, &a2r_snorm);
        inst->GetPhysicalDeviceFormatProperties(physical_device, VK_FORMAT_A2B10G10R10_SNORM_PACK32, &a2b_snorm);
        if (!(a2r_snorm.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT) &&
            (a2b_snorm.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT))
            gaps |= GAP_A2R10G10B10_SNORM;
    }

    if (ext_ok) {
        pthread_mutex_lock(&inst->lock);
        bool cached = false;
        for (uint32_t i = 0; i < inst->physical_device_count; i++) {
            if (inst->physical_devices[i].handle == physical_device) {
                cached = true;
                break;
            }
        }
        if (!cached &&
            inst->physical_device_count < sizeof(inst->physical_devices) / sizeof(inst->physical_devices[0])) {
            inst->physical_devices[inst->physical_device_count++] =
                (struct physical_device){.handle = physical_device, .gaps = gaps};
        }
        pthread_mutex_unlock(&inst->lock);
    }
    return gaps;
}

/* Structures of extensions the driver does not have are taken out of a chain for the call down and
 * put back after it: the driver (and Venus) must not see them. */
struct unlinked {
    VkBaseOutStructure *prev, *node;
};

static uint32_t unlink_types(void *head, const VkStructureType *types, uint32_t type_count,
                             struct unlinked *out, uint32_t max)
{
    uint32_t n = 0;
    VkBaseOutStructure *prev = head;
    while (prev && prev->pNext && n < max) {
        VkBaseOutStructure *s = prev->pNext;
        bool drop = false;
        for (uint32_t i = 0; i < type_count; i++)
            drop |= s->sType == types[i];
        if (drop) {
            out[n++] = (struct unlinked){prev, s};
            prev->pNext = s->pNext;
        } else {
            prev = s;
        }
    }
    return n;
}

static void relink(struct unlinked *list, uint32_t n)
{
    while (n--)
        list[n].prev->pNext = list[n].node;
}

static uint32_t foreign_types(uint32_t gaps, VkStructureType *types)
{
    uint32_t n = 0;
    if (gaps & GAP_DEPTH_CLIP)
        types[n++] = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT;
    if (gaps & GAP_NULL_DESCRIPTOR)
        types[n++] = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT;
    if (gaps & GAP_VERTEX_DIVISOR)
        types[n++] = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT;
    return n;
}

static void report_features(VkPhysicalDeviceFeatures *features, uint32_t gaps)
{
    if (gaps & GAP_FILL_MODE)
        features->fillModeNonSolid = VK_TRUE;
    if (gaps & GAP_MULTI_VIEWPORT)
        features->multiViewport = VK_TRUE;
    if (gaps & GAP_CLIP_DISTANCE)
        features->shaderClipDistance = VK_TRUE;
    if (gaps & GAP_CULL_DISTANCE)
        features->shaderCullDistance = VK_TRUE;
    if (gaps & GAP_BC)
        features->textureCompressionBC = VK_TRUE;
    if (gaps & GAP_MULTI_DRAW)
        features->multiDrawIndirect = VK_TRUE;
    if (gaps & GAP_DUAL_SRC_BLEND)
        features->dualSrcBlend = VK_TRUE;
}

/* Which made-up features the application asked for, and off with them before the driver sees them. */
static uint32_t take_features(VkPhysicalDeviceFeatures *features, uint32_t gaps)
{
    uint32_t requested = 0;
    if ((gaps & GAP_FILL_MODE) && features->fillModeNonSolid) {
        requested |= GAP_FILL_MODE;
        features->fillModeNonSolid = VK_FALSE;
    }
    if ((gaps & GAP_MULTI_VIEWPORT) && features->multiViewport) {
        requested |= GAP_MULTI_VIEWPORT;
        features->multiViewport = VK_FALSE;
    }
    if ((gaps & GAP_CLIP_DISTANCE) && features->shaderClipDistance) {
        requested |= GAP_CLIP_DISTANCE;
        features->shaderClipDistance = VK_FALSE;
    }
    if ((gaps & GAP_CULL_DISTANCE) && features->shaderCullDistance) {
        requested |= GAP_CULL_DISTANCE;
        features->shaderCullDistance = VK_FALSE;
    }
    if ((gaps & GAP_BC) && features->textureCompressionBC) {
        requested |= GAP_BC;
        features->textureCompressionBC = VK_FALSE;
    }
    if ((gaps & GAP_MULTI_DRAW) && features->multiDrawIndirect) {
        requested |= GAP_MULTI_DRAW;
        features->multiDrawIndirect = VK_FALSE;
    }
    if ((gaps & GAP_DUAL_SRC_BLEND) && features->dualSrcBlend) {
        requested |= GAP_DUAL_SRC_BLEND;
        features->dualSrcBlend = VK_FALSE;
    }
    return requested;
}

#define ARM_VENDOR_ID 0x13b5u
#define ARM_PIPELINE_LAYOUT_MAX_SETS 8u

static void report_limits(VkPhysicalDeviceProperties *properties, uint32_t gaps)
{
    VkPhysicalDeviceLimits *limits = &properties->limits;
    if (properties->vendorID == ARM_VENDOR_ID && limits->maxBoundDescriptorSets > ARM_PIPELINE_LAYOUT_MAX_SETS)
        limits->maxBoundDescriptorSets = ARM_PIPELINE_LAYOUT_MAX_SETS;
    if (gaps & GAP_MULTI_VIEWPORT)
        limits->maxViewports = 16;
    if ((gaps & GAP_MULTI_DRAW) && limits->maxDrawIndirectCount < (1u << 30))
        limits->maxDrawIndirectCount = 1u << 30;
    if ((gaps & GAP_DUAL_SRC_BLEND) && !limits->maxFragmentDualSrcAttachments)
        limits->maxFragmentDualSrcAttachments = 1;
    if (gaps & GAPS_SHADER) {
        limits->maxClipDistances = 8;
        limits->maxCullDistances = 8;
        limits->maxCombinedClipAndCullDistances = 8;
    }
}

/* Mali's driver crashes compiling Zink's geometry shaders (SIGSEGV at 0x40 in
 * cmpbe_v2_compile_multiple_shaders) and takes the render server and the application with it; a plain
 * one draws nothing. Zink draws GL_QUADS through one; without the feature Mesa splits quads into
 * triangles itself. DXVK needs the feature for D3D10 and 11, so only Zink loses it.
 * DROIDDECK_MALI_COMPAT_NO_GS=0 keeps it for Zink, =1 hides it from every application. */
static bool hide_geometry_shader(struct instance *inst, VkPhysicalDevice physical_device)
{
    const char *setting = getenv("DROIDDECK_MALI_COMPAT_NO_GS");
    if (setting && *setting)
        return strcmp(setting, "1") == 0;
    if (!inst->zink)
        return false;
    VkPhysicalDeviceProperties properties;
    inst->GetPhysicalDeviceProperties(physical_device, &properties);
    return properties.vendorID == 0x13b5; /* ARM */
}

static VKAPI_ATTR void VKAPI_CALL GetPhysicalDeviceFeatures(VkPhysicalDevice physical_device,
                                                            VkPhysicalDeviceFeatures *features)
{
    struct instance *inst = instance_from_handle(physical_device);
    inst->GetPhysicalDeviceFeatures(physical_device, features);
    report_features(features, physical_device_gaps(inst, physical_device));
    if (hide_geometry_shader(inst, physical_device))
        features->geometryShader = VK_FALSE;
}

static VKAPI_ATTR void VKAPI_CALL GetPhysicalDeviceFeatures2(VkPhysicalDevice physical_device,
                                                             VkPhysicalDeviceFeatures2 *features)
{
    struct instance *inst = instance_from_handle(physical_device);
    uint32_t gaps = physical_device_gaps(inst, physical_device);
    VkStructureType types[4];
    struct unlinked dropped[8];
    uint32_t dropped_count = unlink_types(features, types, foreign_types(gaps, types), dropped, 8);
    inst->GetPhysicalDeviceFeatures2(physical_device, features);
    relink(dropped, dropped_count);
    report_features(&features->features, gaps);
    if (hide_geometry_shader(inst, physical_device))
        features->features.geometryShader = VK_FALSE;
    if (tracing()) {
        char chain[512] = "";
        size_t used = 0;
        for (VkBaseOutStructure *s = features->pNext; s && used + 16 < sizeof(chain); s = s->pNext)
            used += (size_t)snprintf(chain + used, sizeof(chain) - used, " %d", (int)s->sType);
        layer_log("trace: vkGetPhysicalDeviceFeatures2 (gaps 0x%x, %u structures held back), chain:%s", gaps, dropped_count, chain);
    }
    for (VkBaseOutStructure *s = features->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT && (gaps & GAP_ROBUSTNESS2)) {
            ((VkPhysicalDeviceRobustness2FeaturesEXT *)s)->robustBufferAccess2 = VK_TRUE;
            if (gaps & GAP_NULL_DESCRIPTOR)
                ((VkPhysicalDeviceRobustness2FeaturesEXT *)s)->nullDescriptor = VK_TRUE;
        }
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_ENABLE_FEATURES_EXT && (gaps & GAP_DEPTH_CLIP))
            ((VkPhysicalDeviceDepthClipEnableFeaturesEXT *)s)->depthClipEnable = VK_TRUE;
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT &&
            (gaps & GAP_VERTEX_DIVISOR)) {
            VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT *vdiv =
                (VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT *)s;
            vdiv->vertexAttributeInstanceRateDivisor = VK_TRUE;
            vdiv->vertexAttributeInstanceRateZeroDivisor = VK_FALSE;
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL GetPhysicalDeviceProperties(VkPhysicalDevice physical_device,
                                                              VkPhysicalDeviceProperties *properties)
{
    struct instance *inst = instance_from_handle(physical_device);
    inst->GetPhysicalDeviceProperties(physical_device, properties);
    report_limits(properties, physical_device_gaps(inst, physical_device));
}

static VKAPI_ATTR void VKAPI_CALL GetPhysicalDeviceProperties2(VkPhysicalDevice physical_device,
                                                               VkPhysicalDeviceProperties2 *properties)
{
    struct instance *inst = instance_from_handle(physical_device);
    uint32_t gaps = physical_device_gaps(inst, physical_device);
    VkStructureType prop_types[2];
    uint32_t prop_type_count = 0;
    if (gaps & GAP_VERTEX_DIVISOR) {
        prop_types[prop_type_count++] = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_EXT;
        prop_types[prop_type_count++] = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_KHR;
    }
    struct unlinked dropped[4];
    uint32_t dropped_count = unlink_types(properties, prop_types, prop_type_count, dropped, 4);
    inst->GetPhysicalDeviceProperties2(physical_device, properties);
    relink(dropped, dropped_count);
    report_limits(&properties->properties, gaps);
    if (gaps & GAP_VERTEX_DIVISOR) {
        for (VkBaseOutStructure *s = properties->pNext; s; s = s->pNext) {
            if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_EXT) {
                ((VkPhysicalDeviceVertexAttributeDivisorPropertiesEXT *)s)->maxVertexAttribDivisor = 1;
            } else if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_KHR) {
                VkPhysicalDeviceVertexAttributeDivisorPropertiesKHR *p =
                    (VkPhysicalDeviceVertexAttributeDivisorPropertiesKHR *)s;
                p->maxVertexAttribDivisor = 1;
                p->supportsNonZeroFirstInstance = VK_TRUE;
            }
        }
    }
    if (tracing())
        layer_log("trace: vkGetPhysicalDeviceProperties2: %s, Vulkan %u.%u.%u, type %d", properties->properties.deviceName,
                  VK_API_VERSION_MAJOR(properties->properties.apiVersion), VK_API_VERSION_MINOR(properties->properties.apiVersion),
                  VK_API_VERSION_PATCH(properties->properties.apiVersion), (int)properties->properties.deviceType);
}

/* The extensions the layer stands in for, added to the driver's list. */
static VKAPI_ATTR VkResult VKAPI_CALL EnumerateDeviceExtensionProperties(VkPhysicalDevice physical_device,
                                                                         const char *layer_name, uint32_t *count,
                                                                         VkExtensionProperties *properties)
{
    struct instance *inst = instance_from_handle(physical_device);
    if (layer_name)
        return inst->EnumerateDeviceExtensionProperties(physical_device, layer_name, count, properties);
    uint32_t gaps = physical_device_gaps(inst, physical_device);
    VkExtensionProperties extra[4];
    uint32_t extra_count = 0;
    if (gaps & GAP_DEPTH_CLIP)
        extra[extra_count++] = (VkExtensionProperties){VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME, 1};
    if (gaps & GAP_NULL_DESCRIPTOR)
        extra[extra_count++] = (VkExtensionProperties){VK_EXT_ROBUSTNESS_2_EXTENSION_NAME, 1};
    if (gaps & GAP_VERTEX_DIVISOR)
        extra[extra_count++] = (VkExtensionProperties){VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME, 3};
    uint32_t own = 0;
    VkResult result = inst->EnumerateDeviceExtensionProperties(physical_device, NULL, &own, NULL);
    if (result != VK_SUCCESS)
        return result;
    uint32_t total = own + extra_count;
    if (!properties) {
        *count = total;
        return VK_SUCCESS;
    }
    if (!total) {
        *count = 0;
        return VK_SUCCESS;
    }
    VkExtensionProperties *all = calloc(total, sizeof(*all));
    if (!all) {
        *count = 0;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    if (own) {
        result = inst->EnumerateDeviceExtensionProperties(physical_device, NULL, &own, all);
        if (result != VK_SUCCESS && result != VK_INCOMPLETE) {
            free(all);
            *count = 0;
            return result;
        }
    }
    memcpy(all + own, extra, extra_count * sizeof(*extra));
    total = own + extra_count;
    if (tracing()) {
        layer_log("trace: vkEnumerateDeviceExtensionProperties: %u from the driver, %u added by the layer", own, extra_count);
        trace_extension_names(all, total);
    }
    uint32_t n = *count < total ? *count : total;
    memcpy(properties, all, n * sizeof(*all));
    free(all);
    *count = n;
    return n < total ? VK_INCOMPLETE : VK_SUCCESS;
}

static void reclaim_retired_instances(void);

static VKAPI_ATTR VkResult VKAPI_CALL CreateInstance(const VkInstanceCreateInfo *info,
                                                     const VkAllocationCallbacks *allocator, VkInstance *instance)
{
    reclaim_retired_instances();
    VkLayerInstanceCreateInfo *link = (VkLayerInstanceCreateInfo *)info->pNext;
    while (link && !(link->sType == VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO && link->function == VK_LAYER_LINK_INFO))
        link = (VkLayerInstanceCreateInfo *)link->pNext;
    if (!link)
        return VK_ERROR_INITIALIZATION_FAILED;
    PFN_vkGetInstanceProcAddr gipa = link->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    link->u.pLayerInfo = link->u.pLayerInfo->pNext;

    bool active = wanted();
    const VkAllocationCallbacks *down_alloc = active ? NULL : allocator;
    PFN_vkCreateInstance create = (PFN_vkCreateInstance)gipa(VK_NULL_HANDLE, "vkCreateInstance");
    VkResult result = create(info, down_alloc, instance);
    if (tracing())
        layer_log("trace: vkCreateInstance for %s (API %u.%u): %d, layer %s", info->pApplicationInfo && info->pApplicationInfo->pApplicationName ?
                  info->pApplicationInfo->pApplicationName : "?", info->pApplicationInfo ? VK_API_VERSION_MAJOR(info->pApplicationInfo->apiVersion) : 0,
                  info->pApplicationInfo ? VK_API_VERSION_MINOR(info->pApplicationInfo->apiVersion) : 0, (int)result, active ? "active" : "idle");
    if (result != VK_SUCCESS)
        return result;

    struct instance *inst = calloc(1, sizeof(*inst));
    if (!inst) {
        PFN_vkDestroyInstance destroy = (PFN_vkDestroyInstance)gipa(*instance, "vkDestroyInstance");
        if (destroy)
            destroy(*instance, down_alloc);
        *instance = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    inst->key = dispatch_key(*instance);
    inst->handle = *instance;
    inst->active = active;
    inst->null_allocator = active;
    const char *engine = info->pApplicationInfo ? info->pApplicationInfo->pEngineName : NULL;
    inst->zink = engine && strcmp(engine, "mesa zink") == 0;
    inst->gipa = gipa;
    pthread_mutex_init(&inst->lock, NULL);
#define LOAD(name) inst->name = (PFN_vk##name)gipa(*instance, "vk" #name);
#define LOAD_KHR(name) \
    if (!inst->name) \
        inst->name = (PFN_vk##name)gipa(*instance, "vk" #name "KHR");
    LOAD(DestroyInstance)
    LOAD(EnumerateDeviceExtensionProperties)
    LOAD(GetPhysicalDeviceFeatures)
    LOAD(GetPhysicalDeviceFeatures2)
    LOAD_KHR(GetPhysicalDeviceFeatures2)
    LOAD(GetPhysicalDeviceProperties)
    LOAD(GetPhysicalDeviceProperties2)
    LOAD_KHR(GetPhysicalDeviceProperties2)
    LOAD(GetPhysicalDeviceMemoryProperties)
    LOAD(GetPhysicalDeviceQueueFamilyProperties)
    LOAD(GetPhysicalDeviceFormatProperties)
    LOAD(GetPhysicalDeviceFormatProperties2)
    LOAD_KHR(GetPhysicalDeviceFormatProperties2)
    LOAD(GetPhysicalDeviceImageFormatProperties)
    LOAD(GetPhysicalDeviceImageFormatProperties2)
    LOAD_KHR(GetPhysicalDeviceImageFormatProperties2)
#undef LOAD
#undef LOAD_KHR
    if (tracing())
        trace_load(inst);
    /* Without the Vulkan 1.1 queries there is no way to answer the chained ones. */
    if (!inst->GetPhysicalDeviceFeatures2 || !inst->GetPhysicalDeviceProperties2 ||
        !inst->GetPhysicalDeviceFormatProperties2 || !inst->GetPhysicalDeviceImageFormatProperties2)
        inst->active = false;

    pthread_mutex_lock(&global_lock);
    inst->next = instances;
    instances = inst;
    pthread_mutex_unlock(&global_lock);
    return VK_SUCCESS;
}

static void finalize_device_host(struct device *dev)
{
    for (uint32_t i = 0; i < dev->shader_modules.capacity; i++) {
        struct spirv_code *code = dev->shader_modules.values[i];
        if (code) {
            free(code->words);
            free(code);
        }
    }
    map_free(&dev->shader_modules);
    map_free(&dev->depth_states);
    map_free(&dev->depth_pipelines);
    for (uint32_t i = 0; i < dev->pipeline_libraries.capacity; i++)
        free(dev->pipeline_libraries.values[i]);
    map_free(&dev->pipeline_libraries);
    pthread_mutex_destroy(&dev->lock);
    free(dev);
}

static void retire_device(struct device *dev)
{
    pthread_mutex_lock(&global_lock);
    dev->retired_next = dev->inst->retired_devices;
    dev->inst->retired_devices = dev;
    pthread_mutex_unlock(&global_lock);
}

static bool reclaim_instance_devices(struct instance *inst)
{
    pthread_mutex_lock(&global_lock);
    struct device *list = inst->retired_devices;
    inst->retired_devices = NULL;
    pthread_mutex_unlock(&global_lock);

    struct device *still_pending = NULL;
    struct device *still_pending_tail = NULL;
    while (list) {
        struct device *dev = list;
        list = dev->retired_next;
        dev->retired_next = NULL;

        if (null_resources_destroy(dev)) {
            if (dev->DestroyDevice)
                dev->DestroyDevice(dev->handle, NULL);
            finalize_device_host(dev);
        } else {
            dev->retired_next = still_pending;
            if (!still_pending_tail)
                still_pending_tail = dev;
            still_pending = dev;
        }
    }

    pthread_mutex_lock(&global_lock);
    if (still_pending) {
        still_pending_tail->retired_next = inst->retired_devices;
        inst->retired_devices = still_pending;
    }
    bool empty = (inst->retired_devices == NULL);
    pthread_mutex_unlock(&global_lock);
    return empty;
}

static void reclaim_retired_instances(void)
{
    pthread_mutex_lock(&global_lock);
    struct instance *list = retired_instances;
    retired_instances = NULL;
    pthread_mutex_unlock(&global_lock);

    struct instance *still_pending = NULL;
    struct instance *still_pending_tail = NULL;
    while (list) {
        struct instance *inst = list;
        list = inst->retired_next;
        inst->retired_next = NULL;

        if (reclaim_instance_devices(inst)) {
            if (inst->DestroyInstance)
                inst->DestroyInstance(inst->handle, NULL);
            pthread_mutex_destroy(&inst->lock);
            free(inst);
        } else {
            inst->retired_next = still_pending;
            if (!still_pending_tail)
                still_pending_tail = inst;
            still_pending = inst;
        }
    }

    if (still_pending) {
        pthread_mutex_lock(&global_lock);
        still_pending_tail->retired_next = retired_instances;
        retired_instances = still_pending;
        pthread_mutex_unlock(&global_lock);
    }
}

static VKAPI_ATTR void VKAPI_CALL DestroyInstance(VkInstance instance, const VkAllocationCallbacks *allocator)
{
    if (!instance)
        return;
    void *key = dispatch_key(instance);
    pthread_mutex_lock(&global_lock);
    struct instance **link = &instances;
    while (*link && (*link)->key != key)
        link = &(*link)->next;
    struct instance *inst = *link;
    if (inst)
        *link = inst->next;
    pthread_mutex_unlock(&global_lock);
    if (!inst)
        return;
    if (reclaim_instance_devices(inst)) {
        if (inst->DestroyInstance)
            inst->DestroyInstance(instance, inst->null_allocator ? NULL : allocator);
        pthread_mutex_destroy(&inst->lock);
        free(inst);
    } else {
        pthread_mutex_lock(&global_lock);
        inst->retired_next = retired_instances;
        retired_instances = inst;
        pthread_mutex_unlock(&global_lock);
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL CreateDevice(VkPhysicalDevice physical_device, const VkDeviceCreateInfo *info,
                                                   const VkAllocationCallbacks *allocator, VkDevice *device)
{
    VkLayerDeviceCreateInfo *link = (VkLayerDeviceCreateInfo *)info->pNext;
    while (link && !(link->sType == VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO && link->function == VK_LAYER_LINK_INFO))
        link = (VkLayerDeviceCreateInfo *)link->pNext;
    if (!link)
        return VK_ERROR_INITIALIZATION_FAILED;
    PFN_vkSetDeviceLoaderData set_device_loader_data = NULL;
    for (const VkLayerDeviceCreateInfo *cb = (const VkLayerDeviceCreateInfo *)info->pNext; cb;
         cb = (const VkLayerDeviceCreateInfo *)cb->pNext) {
        if (cb->sType == VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO && cb->function == VK_LOADER_DATA_CALLBACK) {
            set_device_loader_data = cb->u.pfnSetDeviceLoaderData;
            break;
        }
    }
    PFN_vkGetInstanceProcAddr gipa = link->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr gdpa = link->u.pLayerInfo->pfnNextGetDeviceProcAddr;
    link->u.pLayerInfo = link->u.pLayerInfo->pNext;

    struct instance *inst = instance_from_handle(physical_device);
    reclaim_instance_devices(inst);
    PFN_vkCreateDevice create = (PFN_vkCreateDevice)gipa(inst->handle, "vkCreateDevice");
    uint32_t gaps = inst->active ? physical_device_gaps(inst, physical_device) : 0;

    /* The application's own structures are put back after the call: DXVK reads its enabled
     * features again later, and must keep seeing what it asked for. */
    VkDeviceCreateInfo copy = *info;
    VkPhysicalDeviceFeatures features;
    VkPhysicalDeviceFeatures2 *features2 = NULL;
    VkPhysicalDeviceRobustness2FeaturesEXT *robust = NULL;
    for (VkBaseOutStructure *s = (VkBaseOutStructure *)info->pNext; s; s = s->pNext) {
        if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
            features2 = (VkPhysicalDeviceFeatures2 *)s;
        else if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT)
            robust = (VkPhysicalDeviceRobustness2FeaturesEXT *)s;
    }
    VkPhysicalDeviceFeatures *enabled = NULL;
    VkPhysicalDeviceFeatures saved_features = {0};
    if (info->pEnabledFeatures) {
        features = *info->pEnabledFeatures;
        copy.pEnabledFeatures = &features;
        enabled = &features;
    } else if (features2) {
        saved_features = features2->features;
        enabled = &features2->features;
    }
    uint32_t requested = enabled ? take_features(enabled, gaps) : 0;
    VkBool32 saved_robust = robust ? robust->robustBufferAccess2 : VK_FALSE;
    if (robust && robust->robustBufferAccess2) {
        if (gaps & GAP_ROBUSTNESS2) {
            requested |= GAP_ROBUSTNESS2;
            robust->robustBufferAccess2 = VK_FALSE;
        }
        /* The first version of robust buffer access is the nearest the driver has. */
        if ((gaps & (GAP_ROBUSTNESS2 | GAP_NULL_DESCRIPTOR)) && enabled)
            enabled->robustBufferAccess = VK_TRUE;
    }
    if ((gaps & GAP_NULL_DESCRIPTOR) && robust && robust->nullDescriptor == VK_TRUE)
        requested |= GAP_NULL_DESCRIPTOR;

    /* The extensions the layer stands in for leave the list, and their structures the chain. */
    const char **names = NULL;
    if (gaps & (GAP_DEPTH_CLIP | GAP_NULL_DESCRIPTOR | GAP_VERTEX_DIVISOR)) {
        names = calloc(info->enabledExtensionCount ? info->enabledExtensionCount : 1, sizeof(*names));
        if (!names) {
            if (features2 && !info->pEnabledFeatures)
                features2->features = saved_features;
            if (robust)
                robust->robustBufferAccess2 = saved_robust;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        copy.enabledExtensionCount = 0;
        for (uint32_t i = 0; i < info->enabledExtensionCount; i++) {
            const char *name = info->ppEnabledExtensionNames[i];
            if ((gaps & GAP_DEPTH_CLIP) && !strcmp(name, VK_EXT_DEPTH_CLIP_ENABLE_EXTENSION_NAME)) {
                requested |= GAP_DEPTH_CLIP;
                continue;
            }
            if ((gaps & GAP_NULL_DESCRIPTOR) && !strcmp(name, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME))
                continue;
            if ((gaps & GAP_VERTEX_DIVISOR) && !strcmp(name, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME)) {
                requested |= GAP_VERTEX_DIVISOR;
                continue;
            }
            names[copy.enabledExtensionCount++] = name;
        }
        copy.ppEnabledExtensionNames = names;
    }
    VkStructureType foreign[4];
    struct unlinked dropped[8];
    uint32_t dropped_count = unlink_types(&copy, foreign, foreign_types(gaps, foreign), dropped, 8);

    bool null_alloc = (requested & GAP_NULL_DESCRIPTOR) != 0;
    const VkAllocationCallbacks *down_alloc = null_alloc ? NULL : allocator;
    VkResult result = create(physical_device, &copy, down_alloc, device);

    relink(dropped, dropped_count);
    free(names);
    if (features2 && !info->pEnabledFeatures)
        features2->features = saved_features;
    if (robust)
        robust->robustBufferAccess2 = saved_robust;
    if (result != VK_SUCCESS)
        return result;

    struct device *dev = calloc(1, sizeof(*dev));
    if (!dev) {
        PFN_vkDestroyDevice destroy = (PFN_vkDestroyDevice)gdpa(*device, "vkDestroyDevice");
        if (destroy)
            destroy(*device, down_alloc);
        *device = VK_NULL_HANDLE;
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    dev->key = dispatch_key(*device);
    dev->handle = *device;
    dev->gdpa = gdpa;
    dev->set_device_loader_data = set_device_loader_data;
    dev->inst = inst;
    dev->null_allocator = null_alloc;
    dev->emulated = requested | (gaps ? GAP_DEPTH_OP : 0) | (gaps & GAP_A2R10G10B10_SNORM);
    pthread_mutex_init(&dev->lock, NULL);
#define LOAD(name) \
    dev->name = (PFN_vk##name)gdpa(*device, "vk" #name); \
    if (!dev->name) \
        dev->name = (PFN_vk##name)gdpa(*device, "vk" #name "KHR"); \
    if (!dev->name) \
        dev->name = (PFN_vk##name)gdpa(*device, "vk" #name "EXT");
    DEVICE_FUNCTIONS(LOAD)
#undef LOAD
    inst->GetPhysicalDeviceMemoryProperties(physical_device, &dev->memory_properties);
    if (dev->emulated & GAP_NULL_DESCRIPTOR) {
        uint32_t *families = NULL;
        uint32_t family_count = 0;
        if (info->queueCreateInfoCount && info->pQueueCreateInfos) {
            families = calloc(info->queueCreateInfoCount, sizeof(*families));
            if (!families) {
                pthread_mutex_destroy(&dev->lock);
                free(dev);
                PFN_vkDestroyDevice destroy = (PFN_vkDestroyDevice)gdpa(*device, "vkDestroyDevice");
                if (destroy)
                    destroy(*device, down_alloc);
                *device = VK_NULL_HANDLE;
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            for (uint32_t i = 0; i < info->queueCreateInfoCount; i++) {
                const VkDeviceQueueCreateInfo *qci = &info->pQueueCreateInfos[i];
                if (!qci->queueCount)
                    continue;
                bool seen = false;
                for (uint32_t j = 0; j < family_count; j++) {
                    if (families[j] == qci->queueFamilyIndex) {
                        seen = true;
                        break;
                    }
                }
                if (!seen)
                    families[family_count++] = qci->queueFamilyIndex;
            }
        }
        struct null_queue *null_queues = NULL;
        uint32_t null_queue_count = 0;
        bool has_graphics_or_compute = false;
        if (inst->GetPhysicalDeviceQueueFamilyProperties && info->queueCreateInfoCount && info->pQueueCreateInfos) {
            uint32_t qf_count = 0;
            inst->GetPhysicalDeviceQueueFamilyProperties(physical_device, &qf_count, NULL);
            VkQueueFamilyProperties *qf_props = qf_count ? calloc(qf_count, sizeof(*qf_props)) : NULL;
            if (qf_count && !qf_props) {
                free(families);
                pthread_mutex_destroy(&dev->lock);
                free(dev);
                PFN_vkDestroyDevice destroy = (PFN_vkDestroyDevice)gdpa(*device, "vkDestroyDevice");
                if (destroy)
                    destroy(*device, down_alloc);
                *device = VK_NULL_HANDLE;
                return VK_ERROR_OUT_OF_HOST_MEMORY;
            }
            if (qf_props) {
                inst->GetPhysicalDeviceQueueFamilyProperties(physical_device, &qf_count, qf_props);
                bool unhandled_queue = false;
                uint32_t total_null_queues = 0;
                for (uint32_t i = 0; i < info->queueCreateInfoCount; i++) {
                    const VkDeviceQueueCreateInfo *qci = &info->pQueueCreateInfos[i];
                    if (!qci->queueCount || qci->queueFamilyIndex >= qf_count)
                        continue;
                    VkQueueFlags qflags = qf_props[qci->queueFamilyIndex].queueFlags;
                    if (!(qflags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)))
                        continue;
                    has_graphics_or_compute = true;
                    /* Protected-capable or unfetchable graphics/compute queues cannot join the
                     * unprotected semaphore handoff, so withhold the device-wide null image. */
                    if ((qci->flags & VK_DEVICE_QUEUE_CREATE_PROTECTED_BIT) ||
                        (qci->flags && !dev->GetDeviceQueue2)) {
                        unhandled_queue = true;
                        continue;
                    }
                    if (qci->queueCount > UINT32_MAX - total_null_queues) {
                        free(qf_props);
                        free(families);
                        pthread_mutex_destroy(&dev->lock);
                        free(dev);
                        PFN_vkDestroyDevice destroy = (PFN_vkDestroyDevice)gdpa(*device, "vkDestroyDevice");
                        if (destroy)
                            destroy(*device, down_alloc);
                        *device = VK_NULL_HANDLE;
                        return VK_ERROR_OUT_OF_HOST_MEMORY;
                    }
                    total_null_queues += qci->queueCount;
                }
                if (!unhandled_queue && total_null_queues) {
                    null_queues = calloc(total_null_queues, sizeof(*null_queues));
                    if (!null_queues) {
                        free(qf_props);
                        free(families);
                        pthread_mutex_destroy(&dev->lock);
                        free(dev);
                        PFN_vkDestroyDevice destroy = (PFN_vkDestroyDevice)gdpa(*device, "vkDestroyDevice");
                        if (destroy)
                            destroy(*device, down_alloc);
                        *device = VK_NULL_HANDLE;
                        return VK_ERROR_OUT_OF_HOST_MEMORY;
                    }
                    int best_score = 0;
                    uint32_t best_idx = 0;
                    for (uint32_t i = 0; i < info->queueCreateInfoCount; i++) {
                        const VkDeviceQueueCreateInfo *qci = &info->pQueueCreateInfos[i];
                        if (!qci->queueCount || qci->queueFamilyIndex >= qf_count)
                            continue;
                        VkQueueFlags qflags = qf_props[qci->queueFamilyIndex].queueFlags;
                        if (!(qflags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)))
                            continue;
                        int score = (qflags & VK_QUEUE_GRAPHICS_BIT) ? 2 : 1;
                        if (!qci->flags)
                            score += 2;
                        for (uint32_t qi = 0; qi < qci->queueCount; qi++) {
                            uint32_t slot = null_queue_count++;
                            null_queues[slot] = (struct null_queue){
                                .family = qci->queueFamilyIndex,
                                .index = qi,
                                .caps = qflags,
                                .flags = qci->flags,
                            };
                            if (score > best_score) {
                                best_score = score;
                                best_idx = slot;
                            }
                        }
                    }
                    if (best_idx > 0 && best_idx < null_queue_count) {
                        struct null_queue tmp = null_queues[0];
                        null_queues[0] = null_queues[best_idx];
                        null_queues[best_idx] = tmp;
                    }
                }
                free(qf_props);
            }
        }
        VkResult null_res = null_resources_init(dev, families, family_count, null_queues, null_queue_count,
                                                has_graphics_or_compute);
        free(null_queues);
        free(families);
        if (null_res != VK_SUCCESS) {
            if (null_resources_destroy(dev)) {
                if (dev->DestroyDevice)
                    dev->DestroyDevice(*device, down_alloc);
                finalize_device_host(dev);
            } else {
                retire_device(dev);
            }
            *device = VK_NULL_HANDLE;
            return null_res;
        }
    }
    VkPhysicalDeviceProperties properties;
    inst->GetPhysicalDeviceProperties(physical_device, &properties);
    dev->active = inst->active && (requested != 0 || (dev->emulated & GAP_A2R10G10B10_SNORM) != 0 ||
                                   properties.apiVersion >= VK_API_VERSION_1_2);
    uint32_t components = properties.limits.maxVertexOutputComponents;
    if (properties.limits.maxFragmentInputComponents < components)
        components = properties.limits.maxFragmentInputComponents;
    dev->max_varying_locations = components / 4;
    if (inst->active && hide_geometry_shader(inst, physical_device))
        layer_log("geometryShader is hidden from %s: the driver crashes compiling geometry shaders",
                  inst->zink ? "Zink" : "every application");

    pthread_mutex_lock(&global_lock);
    dev->next = devices;
    devices = dev;
    pthread_mutex_unlock(&global_lock);

    if (requested) {
        layer_log("emulating%s%s%s%s%s%s%s%s%s%s%s for %s", (requested & GAP_FILL_MODE) ? " fillModeNonSolid" : "",
                  (requested & GAP_MULTI_VIEWPORT) ? " multiViewport" : "",
                  (requested & GAP_CLIP_DISTANCE) ? " shaderClipDistance" : "",
                  (requested & GAP_CULL_DISTANCE) ? " shaderCullDistance" : "",
                  (requested & GAP_ROBUSTNESS2) ? " robustBufferAccess2" : "",
                  (requested & GAP_BC) ? " textureCompressionBC" : "",
                  (requested & GAP_MULTI_DRAW) ? " multiDrawIndirect" : "",
                  (requested & GAP_DEPTH_CLIP) ? " depthClipEnable" : "",
                  (requested & GAP_NULL_DESCRIPTOR) ? " nullDescriptor" : "",
                  (requested & GAP_DUAL_SRC_BLEND) ? " dualSrcBlend" : "",
                  (requested & GAP_VERTEX_DIVISOR) ? " vertexAttributeDivisor" : "", properties.deviceName);
    }
    if (dev->emulated & GAP_DEPTH_OP)
        layer_log("depthCompareOp becomes ALWAYS while the depth test is off");
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL DestroyDevice(VkDevice device, const VkAllocationCallbacks *allocator)
{
    if (!device)
        return;
    void *key = dispatch_key(device);
    pthread_mutex_lock(&global_lock);
    struct device **link = &devices;
    while (*link && (*link)->key != key)
        link = &(*link)->next;
    struct device *dev = *link;
    if (dev)
        *link = dev->next;
    pthread_mutex_unlock(&global_lock);
    if (!dev)
        return;
    struct instance *inst = dev->inst;
    const VkAllocationCallbacks *down_alloc = dev->null_allocator ? NULL : allocator;
    bc_destroy_device(dev);
    if (null_resources_destroy(dev)) {
        if (dev->DestroyDevice)
            dev->DestroyDevice(device, down_alloc);
        finalize_device_host(dev);
    } else {
        retire_device(dev);
    }
    if (inst)
        reclaim_instance_devices(inst);
}

struct hook {
    const char *name;
    PFN_vkVoidFunction function;
    uint32_t gaps;
    bool always;
};

#define HOOK(name, gaps) {"vk" #name, (PFN_vkVoidFunction)name, gaps, false}
#define HOOK_ALIAS(name, alias, gaps) {"vk" #alias, (PFN_vkVoidFunction)name, gaps, false}
#define HOOK_ALWAYS(name) {"vk" #name, (PFN_vkVoidFunction)name, 0, true}

static const struct hook device_hooks[] = {
    HOOK_ALWAYS(CreateShaderModule),
    HOOK_ALWAYS(DestroyShaderModule),
    HOOK_ALWAYS(CreateGraphicsPipelines),
    HOOK_ALWAYS(CreateComputePipelines),
    HOOK(CmdSetViewport, GAP_MULTI_VIEWPORT),
    HOOK(CmdSetScissor, GAP_MULTI_VIEWPORT),
    HOOK(CmdSetViewportWithCount, GAP_MULTI_VIEWPORT),
    HOOK_ALIAS(CmdSetViewportWithCount, CmdSetViewportWithCountEXT, GAP_MULTI_VIEWPORT),
    HOOK(CmdSetScissorWithCount, GAP_MULTI_VIEWPORT),
    HOOK_ALIAS(CmdSetScissorWithCount, CmdSetScissorWithCountEXT, GAP_MULTI_VIEWPORT),
    HOOK(CmdSetColorBlendEquationEXT, GAP_DUAL_SRC_BLEND),
    HOOK(CmdSetDepthTestEnable, GAP_DEPTH_OP),
    HOOK_ALIAS(CmdSetDepthTestEnable, CmdSetDepthTestEnableEXT, GAP_DEPTH_OP),
    HOOK(CmdSetDepthCompareOp, GAP_DEPTH_OP),
    HOOK_ALIAS(CmdSetDepthCompareOp, CmdSetDepthCompareOpEXT, GAP_DEPTH_OP),
    HOOK(CmdBindPipeline, GAP_DEPTH_OP),
    HOOK(DestroyPipeline, GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM),
    HOOK(CreateImage, GAP_BC),
    HOOK(DestroyImage, GAP_BC),
    HOOK(CreateImageView, GAP_BC),
    HOOK(GetDeviceImageMemoryRequirements, GAP_BC),
    HOOK_ALIAS(GetDeviceImageMemoryRequirements, GetDeviceImageMemoryRequirementsKHR, GAP_BC),
    HOOK(GetDeviceImageSparseMemoryRequirements, GAP_BC),
    HOOK_ALIAS(GetDeviceImageSparseMemoryRequirements, GetDeviceImageSparseMemoryRequirementsKHR, GAP_BC),
    HOOK(GetDeviceImageSubresourceLayout, GAP_BC),
    HOOK_ALIAS(GetDeviceImageSubresourceLayout, GetDeviceImageSubresourceLayoutKHR, GAP_BC),
    HOOK(CmdCopyBufferToImage, GAP_BC),
    HOOK(CmdCopyBufferToImage2, GAP_BC),
    HOOK_ALIAS(CmdCopyBufferToImage2, CmdCopyBufferToImage2KHR, GAP_BC),
    HOOK(CmdCopyImageToBuffer, GAP_BC),
    HOOK(CmdCopyImageToBuffer2, GAP_BC),
    HOOK_ALIAS(CmdCopyImageToBuffer2, CmdCopyImageToBuffer2KHR, GAP_BC),
    HOOK(CmdCopyImage, GAP_BC),
    HOOK(CmdCopyImage2, GAP_BC),
    HOOK_ALIAS(CmdCopyImage2, CmdCopyImage2KHR, GAP_BC),
    HOOK(BindBufferMemory, GAP_BC),
    HOOK(BindBufferMemory2, GAP_BC),
    HOOK_ALIAS(BindBufferMemory2, BindBufferMemory2KHR, GAP_BC),
    HOOK(DestroyBuffer, GAP_BC),
    HOOK(FreeMemory, GAP_BC),
    HOOK(MapMemory, GAP_BC),
    HOOK(MapMemory2, GAP_BC),
    HOOK_ALIAS(MapMemory2, MapMemory2KHR, GAP_BC),
    HOOK(UnmapMemory, GAP_BC),
    HOOK(UnmapMemory2, GAP_BC),
    HOOK_ALIAS(UnmapMemory2, UnmapMemory2KHR, GAP_BC),
    HOOK(AllocateCommandBuffers, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(FreeCommandBuffers, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(BeginCommandBuffer, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(EndCommandBuffer, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(ResetCommandBuffer, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(ResetCommandPool, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(DestroyCommandPool, GAP_BC | GAP_DEPTH_OP | GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM | GAP_NULL_DESCRIPTOR),
    HOOK(CmdDrawIndirect, GAP_MULTI_DRAW),
    HOOK(CmdDrawIndexedIndirect, GAP_MULTI_DRAW),
    HOOK(CreateDescriptorSetLayout, GAP_NULL_DESCRIPTOR),
    HOOK(DestroyDescriptorSetLayout, GAP_NULL_DESCRIPTOR),
    HOOK(AllocateDescriptorSets, GAP_NULL_DESCRIPTOR),
    HOOK(FreeDescriptorSets, GAP_NULL_DESCRIPTOR),
    HOOK(ResetDescriptorPool, GAP_NULL_DESCRIPTOR),
    HOOK(DestroyDescriptorPool, GAP_NULL_DESCRIPTOR),
    HOOK(UpdateDescriptorSets, GAP_NULL_DESCRIPTOR),
    HOOK(CmdPushDescriptorSet, GAP_NULL_DESCRIPTOR),
    HOOK_ALIAS(CmdPushDescriptorSet, CmdPushDescriptorSetKHR, GAP_NULL_DESCRIPTOR),
    HOOK(CreateDescriptorUpdateTemplate, GAP_NULL_DESCRIPTOR),
    HOOK_ALIAS(CreateDescriptorUpdateTemplate, CreateDescriptorUpdateTemplateKHR, GAP_NULL_DESCRIPTOR),
    HOOK(DestroyDescriptorUpdateTemplate, GAP_NULL_DESCRIPTOR),
    HOOK_ALIAS(DestroyDescriptorUpdateTemplate, DestroyDescriptorUpdateTemplateKHR, GAP_NULL_DESCRIPTOR),
    HOOK(UpdateDescriptorSetWithTemplate, GAP_NULL_DESCRIPTOR),
    HOOK_ALIAS(UpdateDescriptorSetWithTemplate, UpdateDescriptorSetWithTemplateKHR, GAP_NULL_DESCRIPTOR),
    HOOK(CmdPushDescriptorSetWithTemplate, GAP_NULL_DESCRIPTOR),
    HOOK_ALIAS(CmdPushDescriptorSetWithTemplate, CmdPushDescriptorSetWithTemplateKHR, GAP_NULL_DESCRIPTOR),
    HOOK(CmdBindVertexBuffers, GAP_NULL_DESCRIPTOR),
    HOOK(CmdBindVertexBuffers2, GAP_NULL_DESCRIPTOR),
    HOOK_ALIAS(CmdBindVertexBuffers2, CmdBindVertexBuffers2EXT, GAP_NULL_DESCRIPTOR),
    HOOK(CmdSetVertexInputEXT, GAP_VERTEX_DIVISOR | GAP_A2R10G10B10_SNORM),
};

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL GetDeviceProcAddr(VkDevice device, const char *name);

static PFN_vkVoidFunction next_device_proc(const struct device *dev, VkDevice device, const char *name)
{
    PFN_vkVoidFunction next = dev->gdpa(device, name);
    if (!next && dev->active && !strcmp(name, "vkGetDeviceBufferMemoryRequirements"))
        next = dev->gdpa(device, "vkGetDeviceBufferMemoryRequirementsKHR");
    return next;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL GetDeviceProcAddr(VkDevice device, const char *name)
{
    if (!strcmp(name, "vkGetDeviceProcAddr"))
        return (PFN_vkVoidFunction)GetDeviceProcAddr;
    struct device *dev = device_from_handle(device);
    if (!dev)
        return NULL;
    if (!strcmp(name, "vkDestroyDevice"))
        return (PFN_vkVoidFunction)DestroyDevice;
    PFN_vkVoidFunction next = next_device_proc(dev, device, name);
    if (!next)
        return NULL;
    for (size_t i = 0; i < sizeof(device_hooks) / sizeof(device_hooks[0]); i++) {
        bool installed = device_hooks[i].always ? dev->active : (dev->emulated & device_hooks[i].gaps) != 0;
        if (installed && !strcmp(name, device_hooks[i].name))
            return device_hooks[i].function;
    }
    return next;
}

static const struct hook physical_device_hooks[] = {
    HOOK(EnumerateDeviceExtensionProperties, 0),
    HOOK(GetPhysicalDeviceFeatures, 0),
    HOOK(GetPhysicalDeviceFeatures2, 0),
    HOOK_ALIAS(GetPhysicalDeviceFeatures2, GetPhysicalDeviceFeatures2KHR, 0),
    HOOK(GetPhysicalDeviceProperties, 0),
    HOOK(GetPhysicalDeviceProperties2, 0),
    HOOK_ALIAS(GetPhysicalDeviceProperties2, GetPhysicalDeviceProperties2KHR, 0),
    HOOK(GetPhysicalDeviceFormatProperties, 0),
    HOOK(GetPhysicalDeviceFormatProperties2, 0),
    HOOK_ALIAS(GetPhysicalDeviceFormatProperties2, GetPhysicalDeviceFormatProperties2KHR, 0),
    HOOK(GetPhysicalDeviceImageFormatProperties, 0),
    HOOK(GetPhysicalDeviceImageFormatProperties2, 0),
    HOOK_ALIAS(GetPhysicalDeviceImageFormatProperties2, GetPhysicalDeviceImageFormatProperties2KHR, 0),
};

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL GetInstanceProcAddr(VkInstance instance, const char *name)
{
    if (!strcmp(name, "vkGetInstanceProcAddr"))
        return (PFN_vkVoidFunction)GetInstanceProcAddr;
    if (!strcmp(name, "vkCreateInstance"))
        return (PFN_vkVoidFunction)CreateInstance;
    if (!strcmp(name, "vkGetDeviceProcAddr"))
        return (PFN_vkVoidFunction)GetDeviceProcAddr;
    if (!instance)
        return NULL;
    struct instance *inst = instance_from_handle(instance);
    if (!inst)
        return NULL;
    if (!strcmp(name, "vkDestroyInstance"))
        return (PFN_vkVoidFunction)DestroyInstance;
    /* Always ours, even when inactive: each layer moves the device chain one link on. */
    if (!strcmp(name, "vkCreateDevice"))
        return (PFN_vkVoidFunction)CreateDevice;
    PFN_vkVoidFunction next = inst->gipa(instance, name);
    if (next && tracing()) {
        PFN_vkVoidFunction traced = trace_hook(inst, name);
        if (traced)
            return traced;
    }
    if (!next || !inst->active)
        return next;
    for (size_t i = 0; i < sizeof(physical_device_hooks) / sizeof(physical_device_hooks[0]); i++) {
        if (!strcmp(name, physical_device_hooks[i].name))
            return physical_device_hooks[i].function;
    }
    return next;
}

__attribute__((visibility("default"))) VKAPI_ATTR VkResult VKAPI_CALL
vkNegotiateLoaderLayerInterfaceVersion(VkNegotiateLayerInterface *interface)
{
    if (interface->loaderLayerInterfaceVersion < 2)
        return VK_ERROR_INITIALIZATION_FAILED;
    interface->loaderLayerInterfaceVersion = 2;
    interface->pfnGetInstanceProcAddr = GetInstanceProcAddr;
    interface->pfnGetDeviceProcAddr = GetDeviceProcAddr;
    interface->pfnGetPhysicalDeviceProcAddr = NULL;
    return VK_SUCCESS;
}
