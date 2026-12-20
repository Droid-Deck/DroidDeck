// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

#include "lsfg_shaders.hpp"
#include "lsfg_common.hpp"
#include "lsfg_dll.h"

#include <android/log.h>

#define LOG_TAG "LsfgShaders"
#define SHADER_LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define SHADER_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace lsfg {

LsfgShaders::LsfgShaders(const Device& device_, const std::string& cache_path,
                         uint32_t spirv_target)
    : device{device_.Handle()} {
    ModuleSet set;
    const DllStatus status = loadModules(cache_path, set);
    if (status != DllStatus::Ok) {
        SHADER_LOGE("Shader cache unusable (%s)", statusName(status));
        return;
    }

    uint32_t lowered = 0;
    for (Module& module : set.modules) {
        if (module.words.size() > 1 && module.words[1] > spirv_target) {
            if (set.variant != Variant::DxbcTranslated && module.id < kLsfg4First) {
                SHADER_LOGE("shader %u: precompiled SPIR-V 0x%x is above this device's 0x%x; not lowering",
                            module.id, module.words[1], spirv_target);
                return;
            }
            if (!downgradeSpirv(module.words, spirv_target)) {
                SHADER_LOGE("shader %u: could not lower SPIR-V 0x%x to 0x%x",
                            module.id, module.words[1], spirv_target);
                return;
            }
            lowered++;
        }
    }
    if (lowered)
        SHADER_LOGI("Lowered %u modules to SPIR-V 0x%x for this device", lowered, spirv_target);

    for (const Module& module : set.modules) {
        VkShaderModuleCreateInfo module_ci{};
        module_ci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        module_ci.codeSize = module.words.size() * sizeof(uint32_t);
        module_ci.pCode = module.words.data();

        VkShaderModule handle = VK_NULL_HANDLE;
        if (vkd.CreateShaderModule(device, &module_ci, nullptr, &handle) != VK_SUCCESS) {
            SHADER_LOGE("vkCreateShaderModule failed for shader %u", module.id);
            Release();
            return;
        }
        modules.emplace(module.id, handle);
    }

    valid = set.complete();
    lsfg4 = valid && set.hasLsfg4();
    if (valid) {
        SHADER_LOGI("Created %zu LSFG shader modules, variant=%s%s", modules.size(),
                    variantName(set.variant), lsfg4 ? ", LSFG 4 available" : "");
    } else {
        SHADER_LOGE("Expected %u shader modules, got %zu", kShaderCount, modules.size());
        Release();
    }
}

LsfgShaders::~LsfgShaders() {
    Release();
}

void LsfgShaders::Release() {
    if (device != VK_NULL_HANDLE) {
        for (auto& [id, module] : modules) {
            vkd.DestroyShaderModule(device, module, nullptr);
        }
    }
    modules.clear();
    valid = false;
    lsfg4 = false;
}

VkShaderModule LsfgShaders::Get(uint32_t shader_id) const {
    const auto it = modules.find(shader_id);
    return it == modules.end() ? VK_NULL_HANDLE : it->second;
}

}
