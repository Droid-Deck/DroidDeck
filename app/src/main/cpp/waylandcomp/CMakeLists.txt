add_library(droiddeckwayland SHARED
        src/compositor.c
        src/clock_domain.c
        src/vk_present.c
        src/effects_chain.c
        src/npu_sr.c
        src/npu_sr_graph.c
        ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tools/upscale/layer/fsr4_qnn.c
        src/cardboard.c
        src/spatialpose.c
        src/vk_loader.c
        src/sc_layer.c
        src/ahb_swapchain.c
        src/display_buffers.c
        src/waylandcomp_jni.c
        src/vsync_jni.c
        src/gpu_clock_pin.c
        src/droiddeck_ext.c
        src/wl_dmabuf.c
        src/wl_android_buffer.c
        src/wl_clipboard.c
        src/wl_text_input.c
        src/wl_toplevel_icon.c
        src/wl_single_pixel.c
        src/wl_color_mgmt.c
        src/hdr_compose.c
        src/blend_pass.c
        src/gpu_busy.c
        generated/color-management-v1-protocol.c
        generated/xdg-shell-protocol.c
        generated/linux-dmabuf-v1-protocol.c
        generated/wayland-android-protocol.c
        generated/viewporter-protocol.c
        generated/droiddeck-desktop-v1-protocol.c
        generated/presentation-time-protocol.c
        generated/pointer-constraints-unstable-v1-protocol.c
        generated/relative-pointer-unstable-v1-protocol.c
        generated/wlr-data-control-unstable-v1-protocol.c
        generated/text-input-unstable-v3-protocol.c
        generated/xdg-toplevel-icon-v1-protocol.c
        generated/single-pixel-buffer-v1-protocol.c
        generated/droiddeck-ahb-v1-protocol.c
        generated/droiddeck-refresh-v1-protocol.c
        src/framegen_bridge.c
        src/framegen_hold.c
        src/framegen_jni.c
        src/hudframes.c
        src/hudframes_jni.c
)
option(DROIDDECK_FRAME_ACQUIRE_PROBE "Build opt-in signaled producer acquire protocol support" ON)
if (DROIDDECK_FRAME_ACQUIRE_PROBE)
    target_sources(droiddeckwayland PRIVATE generated/droiddeck-frame-acquire-v1-protocol.c)
    target_compile_definitions(droiddeckwayland PRIVATE DROIDDECK_FRAME_ACQUIRE_PROBE=1)
endif()
target_compile_options(droiddeckwayland PRIVATE
        $<$<COMPILE_LANGUAGE:C>:-Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers>)
target_include_directories(droiddeckwayland PRIVATE
        generated
        prebuilt/include
        src
        ${CMAKE_CURRENT_SOURCE_DIR}/../shaders
        ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tools/gpuload/src
        ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tools/upscale/layer
)

set(DROIDDECK_FRAMEGEN_LSFG_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../framegen/lsfg)
set(DROIDDECK_FRAMEGEN_DDFG_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../framegen/ddfg)
if (TARGET dxbc AND EXISTS ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_engine.cpp
        AND EXISTS ${DROIDDECK_FRAMEGEN_DDFG_DIR}/ddfg_engine.cpp)
    message(STATUS "droiddeckwayland: frame-generation engines built in (LSFG Native, DD-FG Native)")
    target_sources(droiddeckwayland PRIVATE
            src/framegen_engine.cpp
            src/framegen_zerofg.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_probe.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_dll.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_dxbc.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_vkd.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_common.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_shaders.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_mipmaps.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_alpha.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_beta.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_gamma.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_delta.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_generate.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_chain.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg4_chain.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_pacer.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_engine.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_governor.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_jni.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/lsfg_npu_host.cpp
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_client.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_engine.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_local.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_fit.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_model.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_pack.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_spv.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_pipe.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_rpc.c
            ${DROIDDECK_FRAMEGEN_DDFG_DIR}/framegen.cpp
            ${DROIDDECK_FRAMEGEN_DDFG_DIR}/ddfg_vkd.cpp
            ${DROIDDECK_FRAMEGEN_DDFG_DIR}/ddfg_engine.cpp
    )
    target_include_directories(droiddeckwayland PRIVATE
            ${CMAKE_CURRENT_SOURCE_DIR}/..
            ${CMAKE_CURRENT_SOURCE_DIR}/../framegen
    )
    target_compile_options(droiddeckwayland PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:-std=c++20 -fvisibility=hidden>)
    target_compile_definitions(droiddeckwayland PRIVATE
            DDFG_UPSTREAM="${DDFG_UPSTREAM}"
            DDFG_CHAIN_HASH="${DDFG_CHAIN_HASH}"
    )
    # The engine's parameters are defined bit for bit by arithmetic in source order.
    set_source_files_properties(
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_fit.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_model.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_pack.c
            ${DROIDDECK_FRAMEGEN_LSFG_DIR}/npu/lsfg_npu_params_spv.c
            PROPERTIES COMPILE_OPTIONS -ffp-contract=off)
    target_link_libraries(droiddeckwayland dxbc atomic zerofg::zerofg m)
else()
    target_compile_definitions(droiddeckwayland PRIVATE DROIDDECK_NO_LSFG_NPU=1)
    message(STATUS "droiddeckwayland: frame-generation engines NOT built in (standalone build): stub")
    target_sources(droiddeckwayland PRIVATE src/framegen_engine_stub.c)
endif()
add_subdirectory(wayland-server)
target_link_libraries(droiddeckwayland
        wayland-server
        adrenotools
        dl
        log
        android
        nativewindow
)
