#!/usr/bin/env bash
set -euo pipefail
SDK=vulkan-sdk-1.4.357.0
BCDEC=https://raw.githubusercontent.com/iOrange/bcdec/80859ed3b7afb1c527a2a99d70c61457bea72d0c/bcdec.h
LAYER=$(cd "$(dirname "$0")/layer" && pwd)
LIBRARY=usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so
MANIFEST=usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json

usage() {
    echo "usage: $0 headers <deps-dir> | build <deps-dir> <linuxfs-dir>" >&2
    exit 2
}

headers() {
    local deps=$1
    mkdir -p "$deps/bcdec"
    if [ ! -f "$deps/vulkan/include/vulkan/vk_layer.h" ]; then
        git -c advice.detachedHead=false clone -q --depth 1 -b "$SDK" https://github.com/KhronosGroup/Vulkan-Headers.git "$deps/vulkan"
    fi
    if [ ! -f "$deps/spirv/include/spirv/unified1/spirv.h" ]; then
        git -c advice.detachedHead=false clone -q --depth 1 -b "$SDK" https://github.com/KhronosGroup/SPIRV-Headers.git "$deps/spirv"
    fi
    if [ ! -f "$deps/bcdec/bcdec.h" ]; then
        curl -sSfL --retry 5 --retry-all-errors -o "$deps/bcdec/bcdec.h" "$BCDEC"
    fi
}

build() {
    local deps=$1 out=$2
    mkdir -p "$out/$(dirname "$LIBRARY")" "$out/$(dirname "$MANIFEST")"
    "${CC:-aarch64-linux-gnu-gcc}" -shared -fPIC -O2 -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden -pthread \
        -I"$deps/vulkan/include" -I"$deps/spirv/include" -I"$deps/bcdec" -o "$out/$LIBRARY" "$LAYER"/*.c
    "${STRIP:-aarch64-linux-gnu-strip}" --strip-unneeded "$out/$LIBRARY"
    install -m644 "$LAYER/VkLayer_droiddeck_mali_compat.json" "$out/$MANIFEST"
}

case "${1:-}" in
    headers) [ $# -eq 2 ] || usage; headers "$2" ;;
    build) [ $# -eq 3 ] || usage; build "$2" "$3" ;;
    *) usage ;;
esac
