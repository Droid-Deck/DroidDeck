set(DROIDDECK_VELA_NPU_DIR "" CACHE PATH "Path to Vela's npu/src (optional)")

add_library(dd_vela_npu SHARED npu_bridge_jni.cpp)
target_compile_features(dd_vela_npu PRIVATE cxx_std_17)
target_compile_options(dd_vela_npu PRIVATE -fvisibility=hidden)
target_link_options(dd_vela_npu PRIVATE -Wl,--no-undefined -Wl,-z,max-page-size=16384)

if(DROIDDECK_VELA_NPU_DIR)
    target_sources(dd_vela_npu PRIVATE "${DROIDDECK_VELA_NPU_DIR}/fsr4npud.cpp")
    target_include_directories(dd_vela_npu PRIVATE "${DROIDDECK_VELA_NPU_DIR}")
    target_compile_definitions(dd_vela_npu PRIVATE
        DD_HAVE_VELA_NPU FSR4NPUD_AS_LIBRARY FSR4NPUD_CLEAN_QNN_ABI)
    target_link_libraries(dd_vela_npu PRIVATE android dl log)
endif()
