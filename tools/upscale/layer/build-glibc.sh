#!/usr/bin/env bash
# Builds VK_LAYER_DROIDDECK_upscale for the arm64 glibc guest (PRoot mode): tools/upscale/layer/build-glibc.sh OUT
# DD_UPSCALE_NO_ANDROID leaves out AHardwareBuffer, FastRPC, QNN and liblog: NPU engines run through DroidDeck's Android-side
# NPU helper (fsr4_qnn_remote.c) when the session names one, else they use their GPU fallbacks.
# OUT gets libVkLayer_droiddeck_upscale.so and VK_LAYER_DROIDDECK_upscale.json (absolute guest library_path).
# -Bsymbolic: the layer exports vkGetInstanceProcAddr; without it a libvulkan already in the global scope
# wins the lookup and the loader gets its own trampoline back ("Failed to find 'vkCreateInstance'").
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../.." && pwd)

out=${1:?usage: tools/upscale/layer/build-glibc.sh OUT}
case "$out" in /*) ;; *) out="$PWD/$out" ;; esac
guest_lib=${DD_UPSCALE_GUEST_LIB:-/usr/local/lib/droiddeck-upscale-layer/libVkLayer_droiddeck_upscale.so}
cc=${CC:-aarch64-linux-gnu-gcc}
strip=${STRIP:-aarch64-linux-gnu-strip}

vkinc=${VK_INCLUDE:-}
if [ -z "$vkinc" ]; then
    ndks=("${NDK:-}" "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_LATEST_HOME:-}")
    sdk_ndks=("${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/*)
    for ((i = ${#sdk_ndks[@]} - 1; i >= 0; i--)); do ndks+=("${sdk_ndks[i]}"); done
    for ndk in "${ndks[@]}"; do
        [ -n "$ndk" ] && [ -d "$ndk" ] || continue
        for cand in "$ndk"/toolchains/llvm/prebuilt/*/sysroot/usr/include; do
            if [ -f "$cand/vulkan/vulkan_android.h" ]; then vkinc=$cand; break 2; fi
        done
    done
fi
[ -n "$vkinc" ] && [ -f "$vkinc/vulkan/vulkan_core.h" ] && [ -f "$vkinc/vulkan/vulkan_android.h" ] || {
    echo "tools/upscale/layer/build-glibc.sh: no Vulkan headers (set VK_INCLUDE)" >&2; exit 1; }
command -v "$cc" >/dev/null || { echo "tools/upscale/layer/build-glibc.sh: $cc not found (set CC)" >&2; exit 1; }

work="$repo/build/upscale-layer"
rm -rf "$work" && mkdir -p "$work/include" "$work/out"
# Only the Vulkan headers: the NDK sysroot's libc headers must not shadow glibc's.
cp -R "$vkinc/vulkan" "$work/include/"
if [ -d "$vkinc/vk_video" ]; then cp -R "$vkinc/vk_video" "$work/include/"; fi

"$cc" -std=gnu11 -shared -fPIC -O2 -Wall -Wextra -Wno-unused-function -Wno-missing-field-initializers \
    -fvisibility=hidden -pthread -Wl,-z,defs -Wl,-Bsymbolic -DDD_UPSCALE_NO_ANDROID -I"$work/include" -I"$here" \
    -o "$work/out/libVkLayer_droiddeck_upscale.so" \
    "$here/fsr4_layer.c" "$here/fsr4_pipeline.c" "$here/fsr4_retire.c" "$here/fsr4_builtin.c" "$here/fsr412_lite.c" \
    "$here/fsr411_full_gpu.c" "$here/fsr3_gpu.c" "$here/sgsr2_gpu.c" "$here/fsr4_qnn.c" "$here/fsr4_qnn_remote.c" -lm -ldl
"$strip" --strip-unneeded "$work/out/libVkLayer_droiddeck_upscale.so"

python3 -I -c '
import json, sys
with open(sys.argv[1]) as f:
    doc = json.load(f)
doc["layer"]["library_path"] = sys.argv[3]
with open(sys.argv[2], "w") as f:
    json.dump(doc, f, indent=4)
    f.write("\n")
' "$here/VK_LAYER_DROIDDECK_upscale.json" "$work/out/VK_LAYER_DROIDDECK_upscale.json" "$guest_lib"

mkdir -p "$out"
cp "$work/out/libVkLayer_droiddeck_upscale.so" "$work/out/VK_LAYER_DROIDDECK_upscale.json" "$out/"
echo "built $out"
