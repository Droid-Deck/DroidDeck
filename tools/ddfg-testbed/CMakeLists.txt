cmake_minimum_required(VERSION 3.22)
project(ddfg_testbed LANGUAGES C CXX)

set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_program(DDFG_GLSLANG_VALIDATOR glslangValidator REQUIRED)
find_program(DDFG_SPIRV_VAL spirv-val REQUIRED)
find_package(PkgConfig REQUIRED)
pkg_check_modules(VULKAN REQUIRED vulkan)
find_path(DDFG_VULKAN_INCLUDE_DIR vulkan/vulkan.h
  HINTS
    "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/Vulkan-Headers/include"
    "${VULKAN_INCLUDEDIR}")
if(NOT DDFG_VULKAN_INCLUDE_DIR)
  message(FATAL_ERROR "Vulkan headers not found; initialize third_party/Vulkan-Headers or install the Vulkan headers package")
endif()

set(DDFG_SHADER "" CACHE FILEPATH "DDFG GLSL source (.comp) or precompiled SPIR-V (.spv)")
set(DDFG_SHADER_INCLUDE_DIR "" CACHE PATH "Directory for GLSL includes; defaults to the shader source directory")
if(NOT DDFG_SHADER)
  message(FATAL_ERROR "Set -DDDFG_SHADER=/path/to/shader.comp or .spv")
endif()
if(NOT EXISTS "${DDFG_SHADER}")
  message(FATAL_ERROR "DDFG_SHADER does not exist: ${DDFG_SHADER}")
endif()
if(NOT DDFG_SHADER_INCLUDE_DIR)
  get_filename_component(DDFG_SHADER_INCLUDE_DIR "${DDFG_SHADER}" DIRECTORY)
endif()

set(DDFG_SPV "${CMAKE_CURRENT_BINARY_DIR}/ddfg_synth_fallback.spv")
set(DDFG_DEPFILE "${CMAKE_CURRENT_BINARY_DIR}/ddfg_synth_fallback.d")
if(DDFG_SHADER MATCHES "\\.spv$")
  add_custom_command(
    OUTPUT "${DDFG_SPV}"
    COMMAND "${CMAKE_COMMAND}" -E copy_if_different "${DDFG_SHADER}" "${DDFG_SPV}"
    COMMAND "${DDFG_SPIRV_VAL}" --target-env vulkan1.1 "${DDFG_SPV}"
    DEPENDS "${DDFG_SHADER}"
    VERBATIM
    COMMENT "Validating the unmodified upstream DDFG SPIR-V")
else()
  # Compile a build-directory copy so the snapshot directory cannot shadow
  # sibling includes from the selected baseline include context.
  set(DDFG_SHADER_INPUT "${CMAKE_CURRENT_BINARY_DIR}/ddfg_shader_input.comp")
  configure_file("${DDFG_SHADER}" "${DDFG_SHADER_INPUT}" COPYONLY)
  add_custom_command(
    OUTPUT "${DDFG_SPV}"
    COMMAND "${DDFG_GLSLANG_VALIDATOR}" -V --target-env vulkan1.1 -S comp
            --depfile "${DDFG_DEPFILE}" "-I${DDFG_SHADER_INCLUDE_DIR}"
            -o "${DDFG_SPV}" "${DDFG_SHADER_INPUT}"
    COMMAND "${DDFG_SPIRV_VAL}" --target-env vulkan1.1 "${DDFG_SPV}"
    DEPENDS "${DDFG_SHADER}"
    DEPFILE "${DDFG_DEPFILE}"
    VERBATIM
    COMMENT "Compiling and validating the fork DDFG GLSL shader")
endif()
add_custom_target(ddfg_shader_check ALL DEPENDS "${DDFG_SPV}")

add_executable(ddfg_runner src/ddfg_runner.cpp)
target_include_directories(ddfg_runner PRIVATE "${DDFG_VULKAN_INCLUDE_DIR}")
target_compile_options(ddfg_runner PRIVATE ${VULKAN_CFLAGS_OTHER})
target_link_directories(ddfg_runner PRIVATE ${VULKAN_LIBRARY_DIRS})
target_link_libraries(ddfg_runner PRIVATE ${VULKAN_LIBRARIES})
add_dependencies(ddfg_runner ddfg_shader_check)

enable_testing()
add_test(NAME ddfg_vulkan_pixels COMMAND ddfg_runner "${DDFG_SPV}")

message(STATUS "DDFG testbed shader input: ${DDFG_SHADER}")
message(STATUS "Vulkan headers: ${DDFG_VULKAN_INCLUDE_DIR}")
