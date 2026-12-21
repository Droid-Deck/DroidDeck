#!/usr/bin/env bash
set -euo pipefail
D=${1:?asset directory}
here=$(cd "$(dirname "$0")" && pwd)
. "$here/release.env"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
src="$work/src"
git init -q "$src"
git -C "$src" fetch -q --depth 1 "$FOSSILIZE_REPO" "$FOSSILIZE_COMMIT"
git -C "$src" checkout -q FETCH_HEAD
git -C "$src" submodule update -q --init --depth 1
for patch in "$here"/patches/*.patch; do git -C "$src" apply "$patch"; done
if [[ -n ${2:-} ]]; then
  cmake -S "$src" -B "$work/android" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DCMAKE_CXX_FLAGS="-ffile-prefix-map=$src=." \
    -DANDROID_PLATFORM=android-30 -DANDROID_ABI=arm64-v8a -DANDROID_STL=c++_static \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DFOSSILIZE_ANDROID_WORKERS=ON \
    -DFOSSILIZE_TESTS=OFF -DFOSSILIZE_VULKAN_LAYER=OFF -DFOSSILIZE_REPLAYER_SPIRV_VAL=OFF >/dev/null
  ninja -C "$work/android" fossilize-replay
  mkdir -p "$2"
  install -m755 "$work/android/cli/fossilize-replay" "$2/libddfossilize.so"
  "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-unneeded "$2/libddfossilize.so"
  if [[ "$D" == --android-only ]]; then exit 0; fi
fi
cat > "$work/toolchain.cmake" <<TOOLCHAIN
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR aarch64)
set(CMAKE_C_COMPILER ${CC:-aarch64-linux-gnu-gcc})
set(CMAKE_CXX_COMPILER ${CXX:-aarch64-linux-gnu-g++})
TOOLCHAIN
cmake -S "$src" -B "$work/build" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE="$work/toolchain.cmake" \
  -DFOSSILIZE_TESTS=OFF -DFOSSILIZE_VULKAN_LAYER=OFF -DFOSSILIZE_REPLAYER_SPIRV_VAL=OFF >/dev/null
ninja -C "$work/build" fossilize-replay >/dev/null
out="$D/usr/local/bin/droiddeck-fossilize-replay"
mkdir -p "$(dirname "$out")" "$D/usr/local/share/doc/droiddeck-fossilize"
install -m755 "$work/build/cli/fossilize-replay" "$out"
"${STRIP:-aarch64-linux-gnu-strip}" --strip-unneeded "$out"
doc="$D/usr/local/share/doc/droiddeck-fossilize"
install -m644 "$src/LICENSE" "$doc/LICENSE"
install -m644 "$src/cli/volk/LICENSE.md" "$doc/LICENSE.volk"
install -m644 "$src/rapidjson/license.txt" "$doc/LICENSE.rapidjson"
install -m644 "$src/miniz/LICENSE" "$doc/LICENSE.miniz"
