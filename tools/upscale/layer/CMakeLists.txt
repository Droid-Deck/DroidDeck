cmake_minimum_required(VERSION 3.22.1)

# VK_LAYER_DROIDDECK_upscale for the APK (bionic, arm64-v8a). Added from app/src/main/cpp/CMakeLists.txt.
# The glibc build for the PRoot guest is build-glibc.sh.
add_library(VkLayer_droiddeck_upscale SHARED
    fsr4_layer.c
    fsr4_pipeline.c
    fsr4_retire.c
    fsr4_builtin.c
    fsr412_lite.c
    fsr411_full_gpu.c
    fsr3_gpu.c
    sgsr2_gpu.c
    fsr4_qnn.c
    upscale_prep_jni.c
    fsr4_npu_host.c
)

target_include_directories(VkLayer_droiddeck_upscale PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

target_compile_definitions(VkLayer_droiddeck_upscale PRIVATE VK_USE_PLATFORM_ANDROID_KHR=1)

target_compile_options(VkLayer_droiddeck_upscale PRIVATE
    -O2
    -Wall
    -Wextra
    -Wno-unused-function
    -Wno-missing-field-initializers
    -fvisibility=hidden
)

# -Bsymbolic keeps the exported vkGetInstanceProcAddr/vkGetDeviceProcAddr bound to this library even when
# a libvulkan in the global scope exports the same names.
target_link_options(VkLayer_droiddeck_upscale PRIVATE -Wl,-z,max-page-size=16384 -Wl,-Bsymbolic)

target_link_libraries(VkLayer_droiddeck_upscale android log dl m)
