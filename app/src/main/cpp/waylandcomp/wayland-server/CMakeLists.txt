include(FetchContent)
FetchContent_Declare(wayland
        GIT_REPOSITORY https://gitlab.freedesktop.org/wayland/wayland.git
        GIT_TAG 87cc8a8728a923fc57938faa81ba0e74f34ecdc7
        GIT_PROGRESS TRUE
)
FetchContent_Declare(libffi
        GIT_REPOSITORY https://github.com/libffi/libffi.git
        GIT_TAG e2eda0cf72a0598b44278cc91860ea402273fa29
        GIT_PROGRESS TRUE
)
FetchContent_MakeAvailable(wayland libffi)

set(VERSION 3.5.2)
set(TARGET AARCH64)
set(HAVE_LONG_DOUBLE 1)
set(FFI_EXEC_TRAMPOLINE_TABLE 0)
set(FFI_VERSION_STRING 3.5.2)
set(FFI_VERSION_NUMBER 30502)
configure_file(${libffi_SOURCE_DIR}/include/ffi.h.in ${CMAKE_CURRENT_BINARY_DIR}/ffi/ffi.h @ONLY)
configure_file(${libffi_SOURCE_DIR}/src/aarch64/ffitarget.h ${CMAKE_CURRENT_BINARY_DIR}/ffi/ffitarget.h COPYONLY)
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/config/config.h "")
file(MAKE_DIRECTORY ${CMAKE_CURRENT_BINARY_DIR}/config/src)

add_library(ffi SHARED IMPORTED)
set_target_properties(ffi PROPERTIES IMPORTED_LOCATION
        ${CMAKE_CURRENT_SOURCE_DIR}/../../../jniLibs/arm64-v8a/libffi.so)

add_library(wayland-server SHARED
        ../generated/wayland-protocol.c
        ${wayland_SOURCE_DIR}/src/connection.c
        ${wayland_SOURCE_DIR}/src/event-loop.c
        ${wayland_SOURCE_DIR}/src/wayland-os.c
        ${wayland_SOURCE_DIR}/src/wayland-server.c
        ${wayland_SOURCE_DIR}/src/wayland-shm.c
        ${wayland_SOURCE_DIR}/src/wayland-util.c
)
target_compile_definitions(wayland-server PRIVATE
        _POSIX_C_SOURCE=200809L
        HAVE_ACCEPT4
        HAVE_GETTID
        HAVE_XUCRED_CR_PID=0
        HAVE_BROKEN_MSG_CMSG_CLOEXEC=0
)
target_compile_options(wayland-server PRIVATE -std=gnu99 -fvisibility=hidden -Wno-unused-parameter)
target_include_directories(wayland-server PRIVATE
        ${CMAKE_CURRENT_BINARY_DIR}/config
        ${CMAKE_CURRENT_BINARY_DIR}/config/src
        ${CMAKE_CURRENT_BINARY_DIR}/ffi
        ../prebuilt/include
        ${wayland_SOURCE_DIR}
        ${wayland_SOURCE_DIR}/src
)
target_link_options(wayland-server PRIVATE -Wl,--pack-dyn-relocs=none)
target_link_libraries(wayland-server PRIVATE ffi)
