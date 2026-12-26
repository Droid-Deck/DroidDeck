#!/usr/bin/env bash
# Builds DroidDeck's bionic runtime pack: the Android-side (bionic libc) pieces a bionic DroidDeck-Proton layer
# needs inside DroidDeck's gamescope session. The Proton layer itself comes from The412Banner/proton-wine releases;
# GPU drivers, DXVK/VKD3D and FEX stay app options. Binaries target Android 11+ (API 30: the fake-input
# library hooks statx).
#
# usage: NDK=<Android NDK root> tools/bionic-runtime/build.sh <work dir> <out dir>
# host needs: curl git tar zstd python3, wayland-scanner, and the X11/xcb/wayland/glm headers
#   (Debian/Ubuntu: libwayland-bin libwayland-dev libx11-dev libx11-xcb-dev libxcb1-dev libxcb-composite0-dev libglm-dev)
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
WORK=${1:?usage: build.sh <work dir> <out dir>}
OUT=${2:?usage: build.sh <work dir> <out dir>}
: "${NDK:?set NDK to the Android NDK root}"
API=30

# Pinned inputs (bump together with their sha256).
IMAGEFS_URL=https://github.com/The412Banner/winlator-contents/releases/download/base-assets-v1/imagefs.tar.zst
IMAGEFS_SHA256=7838756e6a05c91afff68f4bf12aa2780f815877753f8dd354e203e99b9caf8a   # same pin as Bannerlator app/build.gradle
BL_COMMIT=410c969dfe37ed0c687d6a5ee3327ea21a53e0f8                                  # The412Banner/Bannerlator
BL_ASSETS=https://raw.githubusercontent.com/The412Banner/Bannerlator/$BL_COMMIT/app/src/main/assets
# The Wayland adapter: the same build Bannerlator ships (bionic-vulkan-wrapper banner/wayland-wsi-system-placed
# bbce5d5 = HDR + Qualcomm's own driver + the placed-mapping fixes 32-bit OpenGL / WineD3D need), from that repository's release.
ADAPTER_URL=https://github.com/The412Banner/bionic-vulkan-wrapper/releases/download/wayland-adapter-system-placed-r1
ADAPTER_SHA256=57d0651bcedf7b5aac093101c4669ca38fd6e0d31638f2a2813a55c104d2bcee   # libvulkan_wrapper.so
ADAPTER_JSON_SHA256=f037b843c4c75ca1d4c6a2b0e62090dbf24af8763ee7e0e860e0403d416100e3
# OpenGL: the Fast OpenGL Mesa set (EGL + GLX + Zink) rebuilt from Mesa main d8cfbe82766 for Zink's kopper readback
# fixes (Banners-Turnip fix/fastgl-zink-readback e07e94d0, run 44232301491); Bannerlator's copy is the 7cda7850 build.
FASTGL_URL=https://github.com/The412Banner/Banners-Turnip/releases/download/fastgl-x11egl-mesa-d8cfbe8-r1
FFMPEG8_SHA256=34ca9076b6b69bc96ee0d53fcb7b9d0d8df869b9f1255dd686bf89cc590b1b08   # ffmpeg8.tzst
GST_LIBAV_VERSION=1.26.11
GST_LIBAV_SHA256=9bb3d2681ef0de92d1b1a9d955186236ee22e64f372db9bfc0d22e2d0df19865
GST_LIBAV_DEB_POOL=https://snapshot.debian.org/archive/debian/20261206T000000Z/pool/main
GST_LIBAV_HEADER_DEBS="g/glib2.0/libgio-2.0-dev_2.84.4-3~deb13u5_arm64.deb:1fe9975a28332e4606eab301902e8ab445365ee0ad7c3ddeba56cd0f658fadad
g/gstreamer1.0/libgstreamer1.0-dev_1.26.2-2_arm64.deb:e890c136ee723461aca05c839d78c4ac3fd0256fe3107102ab1b5c7b3245db0c
g/gst-plugins-base1.0/libgstreamer-plugins-base1.0-dev_1.26.2-1+deb13u2_arm64.deb:f833a80427fd21688676a63f5ae0e8628ad85bb4efcea79c1167fe028007c8f3
f/ffmpeg/libavcodec-dev_7.1.5-0+deb13u1_arm64.deb:95838ff81565adbb91ba649c51ed77de071438c9a30096c16854d390c32a0d97
f/ffmpeg/libavformat-dev_7.1.5-0+deb13u1_arm64.deb:2a01ef135054378c818eb150268cb0677c67d983675a63283b0283672e42b34e
f/ffmpeg/libavfilter-dev_7.1.5-0+deb13u1_arm64.deb:8080e5657d17aa24cb8df7e8c763dd2e73ade772d3224b60a631941293158d6f
f/ffmpeg/libavutil-dev_7.1.5-0+deb13u1_arm64.deb:928be2dbec3dedb339769622f0600315d6cd51583f08d3480057050a3b4ea25b"
# GnuTLS 3.8.9 with aarch64 acceleration (Bannerlator tools/gnutls-accel): the imagefs copy is a Termux build without it,
# and its CBC code aborts the game when Wine's bcrypt gives no IV (every A Plague Tale: Requiem save load).
GNUTLS_COMMIT=f56f75cb6beca9dbfa165b87313d723ea4e462ed                              # The412Banner/Bannerlator
GNUTLS_SHA256=da74237147c68996712a394645e4a1362577ba5ac5be9ae9c26858a918df97cd   # gnutls-accel.tzst (libgnutls.so 22817f98)
GAMESCOPE_TAG=3.16.29
GAMESCOPE_COMMIT=8f212644c46460549035971ab914421180f61a7c
GAMESCOPE_PATCHES="0117-wsi-cache-present-bypass-check.patch 0119-wsi-default-images-under-limiter.patch 0156-wsi-list-hdr-formats-only-with-their-colour-space.patch"
VULKAN_HEADERS_TAG=v1.4.341
# The bionic DroidDeck-Proton layer the pack is made for: linked against (libwayland-client) and checked against, not packed.
# Layer 19.1: DroidDeck-Proton 11.0-19.1 (Valve Wine 7f082c6b, as GE-Proton11-19). It is the 14.1 layer's Bionic branch
# (ARM64EC code-map/unwind fixes, original Xbox fixes, fixed MAC 83b31019, EA/GOG/Epic launcher fixes, 16 KB layout)
# merged onto that Valve base, plus CachyOS's wineserver memory-view tree, FSR fullscreen fixes and ARM spin-lock series.
LAYER_URL=https://github.com/The412Banner/proton-wine/releases/download/build-bionic-layers-20261215-ge1119/DroidDeck-Proton-11.0-19.1-arm64ec.wcp
LAYER_SHA256=8a65241ff3ebf08d3b82dda6bf02a0ae82da4acba9111470efcddd3d1f4ec44a   # proton-wine cab24cd7 (run 49541584989), GE-Proton11-19 Valve base
# The DroidDeck-Bionic release version, on DroidDeck-Proton's numbering; it can move ahead of the layer file's own.
LAYER_VERSION=19.6
# Builds count r1, r2, ... per layer version: the pack run number before the first build of this LAYER_VERSION.
# Set it again when LAYER_VERSION changes.
LAYER_REV_BASE=535
# Packed into the DroidDeck-Bionic tool next to the layer: FEX with Android-built unix libraries, and default
# DXVK / VKD3D-Proton (DroidDeck components can swap these in files/lib/wine/{dxvk,vkd3d-proton} later).
FEX_URL=https://github.com/Droid-Deck/DroidDeck-Components/releases/download/FEXCore-2611.1/FEXCore-2611.1-unix.wcp
FEX_SHA256=caca997e5e077feb5d9b7cf0f2c680cd93b442278903e3f3e7b1bd9cd544770c
DXVK_URL=https://github.com/Droid-Deck/DroidDeck-Components/releases/download/Dxvk-gplasync-Linux/dxvk-gplasync-2.4.1-1-pre-reg-linux.wcp
DXVK_SHA256=379b5dcde331de45a5f0ac7775d2c657c9c1510616afb9143ab8cdfbfa8e5342
# VKD3D-Proton from DroidDeck-Components' stable release: the linux-nightly files are replaced as nightlies land.
VKD3D_URL=https://github.com/Droid-Deck/DroidDeck-Components/releases/download/linux-stable/DD-vkd3d-proton-arm64ec-3.1.wcp
VKD3D_SHA256=bd458d8adb08631d7d5da93c51ad02ce224178127d3408ca693b2947bf85bdd0
# Wine Mono, which .NET programs (many launchers) need: the release the layer's mscoree.dll looks for.
WINEMONO=wine-mono-10.4.1
WINEMONO_URL=https://github.com/wine-mono/wine-mono/releases/download/$WINEMONO/$WINEMONO-x86.tar.xz
WINEMONO_SHA256=a16606ef0724202e6a6848ece6e0cbba64d11e2f11aefe744af1d93c6d9f99bb
# D7VK's 32-bit ddraw.dll (PROTON_USE_D7VK): the same file DroidDeck-Proton 11-12.8 ships, built there from
# WinterSnowfall/d7vk; only that file is taken out of the release archive.
D7VK_FROM=https://github.com/Droid-Deck/DroidDeck-Proton/releases/download/DroidDeck-Proton-11-12.8/DroidDeck-Proton-11-12.8-aarch64.tar.gz
D7VK_MEMBER="DroidDeck-Proton 11-12.8/files/lib/wine/d7vk/i386-windows/ddraw.dll"
D7VK_SHA256=aaf28d3dee147fd359d14bb08228f9d21335fb5fec334415e396353a967574aa
D7VK_COMMIT=06656b9e94bf275854e3d83d6426517253937738

case "$(uname -s):$(uname -m)" in
  Linux:x86_64) NDK_HOST=linux-x86_64 ;;
  Linux:aarch64|Linux:arm64) NDK_HOST=linux-aarch64 ;;
  Darwin:arm64) NDK_HOST=darwin-arm64 ;;
  Darwin:x86_64) NDK_HOST=darwin-x86_64 ;;
  *) echo "unsupported host $(uname -s):$(uname -m)" >&2; exit 1 ;;
esac
TC="$NDK/toolchains/llvm/prebuilt/$NDK_HOST/bin"
[[ -d "$TC" ]] || TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TC/aarch64-linux-android${API}-clang"
CXX="$TC/aarch64-linux-android${API}-clang++"
READELF="$TC/llvm-readelf"
STRIP="$TC/llvm-strip"
[[ -x "$CC" && -x "$CXX" ]] || { echo "no NDK clang under $TC" >&2; exit 1; }

fetch() { # url sha256 dest
  curl -fsSL --retry 5 --retry-delay 3 --retry-connrefused -o "$3" "$1"
  echo "$2  $3" | sha256sum -c -
}

rm -rf "$WORK"; mkdir -p "$WORK" "$OUT"
PACK="$WORK/droiddeck-bionic-runtime"
mkdir -p "$PACK"/{lib,layer,preload,bin,adapter,share,etc}

echo "== imagefs (Bannerlator base, pinned)"
fetch "$IMAGEFS_URL" "$IMAGEFS_SHA256" "$WORK/imagefs.tar.zst"
mkdir -p "$WORK/imagefs"
tar --zstd -xf "$WORK/imagefs.tar.zst" -C "$WORK/imagefs"
IMG="$WORK/imagefs/usr/lib"
[[ -d "$IMG" ]] || { echo "imagefs has no usr/lib" >&2; exit 1; }

echo "== bionic DroidDeck-Proton layer (pinned; its lib/ is on the library path at run time)"
fetch "$LAYER_URL" "$LAYER_SHA256" "$WORK/layer.wcp"
mkdir -p "$WORK/layer"
tar --zstd -xf "$WORK/layer.wcp" -C "$WORK/layer" lib
LAYERLIB="$WORK/layer/lib"

echo "== Wayland adapter (pinned release)"
fetch "$ADAPTER_URL/libvulkan_wrapper.so" "$ADAPTER_SHA256" "$PACK/adapter/libvulkan_wrapper.so"
fetch "$ADAPTER_URL/adapter.json" "$ADAPTER_JSON_SHA256" "$PACK/adapter/adapter.json"
echo "== Bannerlator assets (pinned): FFmpeg 8"
fetch "$BL_ASSETS/ffmpeg8.tzst" "$FFMPEG8_SHA256" "$WORK/ffmpeg8.tzst"
fetch "https://raw.githubusercontent.com/The412Banner/Bannerlator/$GNUTLS_COMMIT/app/src/main/assets/gnutls-accel.tzst" "$GNUTLS_SHA256" "$WORK/gnutls-accel.tzst"

echo "== D7VK ddraw.dll (DroidDeck-Proton 11-12.8 release, that file only)"
mkdir -p "$PACK/d7vk"
curl -fsSL --retry 5 --retry-delay 3 --retry-connrefused "$D7VK_FROM" | tar -xzO -f - "$D7VK_MEMBER" > "$PACK/d7vk/ddraw.dll"
echo "$D7VK_SHA256  $PACK/d7vk/ddraw.dll" | sha256sum -c -
# OpenGL: bionic Mesa (EGL + GLX + Zink, x11 and wayland platforms) for winex11's EGL backend, the set Bannerlator's
# Fast OpenGL uses, from the newer Mesa build pinned in FASTGL_URL
mkdir -p "$PACK/egl"
for e in libEGL.so.1:7d1febabcb0cb6348128bc44885886fba6a2edc103fcfc91f5f858e460b33fd6 \
         libGL.so.1:8de5c26d4de6dcac4dd2605d8742622711adcdb76d9fe5f5848894e439bb3826 \
         libGLESv2.so.2:2136442182ed8d724f80b2d69ee89f654694fd84439fdeb14010034c14f57658 \
         libgallium-27.0.0-devel.so:392ca9d6d3127b2ac5fc232d25830111c759dc672f437794731fc2778ff0eb34 \
         libwayland-client.so:fa49c2f119b84a0cf54669de1706a6bc427bb8a7f147c977328575ccbb920126 \
         libarchive.so:eb3b13634bd2c188d71e886f8c690ef32f6b4a2a0e8a7197a7f974b2d341b7ab \
         x11egl.json:90c1dcebb746625b81b4cf5335e177a4b7cbe608b359c9be5eaa43d8f0de499b; do
  fetch "$FASTGL_URL/${e%%:*}" "${e#*:}" "$PACK/egl/${e%%:*}"
done
cp "$HERE/icd.json" "$PACK/adapter/icd.json"

echo "== libraries from the imagefs"
copy_lib() { # name: copies the file and every link on the way to it, as links (Android's own libraries are skipped)
  local name=$1 src=$IMG/$1 target
  [[ -e "$src" || -L "$src" ]] || { echo "missing in imagefs: $name" >&2; return 1; }
  [[ -L "$src" && "$(readlink "$src")" == /* ]] && return 0
  while [[ -L "$src" ]]; do
    target=$(readlink "$src")
    [[ -e "$PACK/lib/$(basename "$src")" || -L "$PACK/lib/$(basename "$src")" ]] || ln -s "$(basename "$target")" "$PACK/lib/$(basename "$src")"
    src="$(dirname "$src")/$target"
  done
  [[ -e "$PACK/lib/$(basename "$src")" ]] || cp "$src" "$PACK/lib/"
}
grep -v -e '^#' -e '^$' "$HERE/runtime-libs.txt" | while read -r name; do copy_lib "$name"; done
rm -f "$PACK/lib/libgnutls.so" && tar --zstd -xf "$WORK/gnutls-accel.tzst" -C "$PACK/lib"   # over the imagefs copy
[[ -e "$PACK/lib/libSDL2-2.0.so.0" ]] || ln -s libSDL2-2.0.so "$PACK/lib/libSDL2-2.0.so.0"
mkdir -p "$PACK/lib/gstreamer-1.0"
grep -v -e '^#' -e '^$' "$HERE/gst-plugins.txt" | while read -r p; do cp "$IMG/gstreamer-1.0/libgst$p.so" "$PACK/lib/gstreamer-1.0/"; done
tar --zstd -xf "$WORK/ffmpeg8.tzst" -C "$PACK/lib"
for f in "$PACK"/lib/libav*.so.* "$PACK"/lib/libsw*.so.*; do  # soname links for the FFmpeg 8 files
  [[ -L "$f" ]] && continue
  so=$("$READELF" -d "$f" | sed -n 's/.*(SONAME).*\[\(.*\)\]/\1/p')
  [[ -n "$so" && ! -e "$PACK/lib/$so" ]] && ln -s "$(basename "$f")" "$PACK/lib/$so"
done
echo "== gst-libav $GST_LIBAV_VERSION from source, against the imagefs's GStreamer and FFmpeg 7.1 libraries"
GL="$WORK/gst-libav"; GLU="$GL/sysroot/usr"
mkdir -p "$GL/sysroot"
fetch "https://gstreamer.freedesktop.org/src/gst-libav/gst-libav-$GST_LIBAV_VERSION.tar.xz" "$GST_LIBAV_SHA256" "$GL/src.tar.xz"
tar -xJf "$GL/src.tar.xz" -C "$GL"
for d in $GST_LIBAV_HEADER_DEBS; do
  fetch "$GST_LIBAV_DEB_POOL/${d%%:*}" "${d#*:}" "$GL/pkg.deb"
  (cd "$GL" && ar x pkg.deb data.tar.xz && tar -xJf data.tar.xz -C sysroot && rm pkg.deb data.tar.xz)
done
printf '#define %s\n' 'PACKAGE "gst-libav"' "PACKAGE_VERSION \"$GST_LIBAV_VERSION\"" \
  'GST_PACKAGE_NAME "GStreamer FFMPEG Plug-ins source release"' 'GST_PACKAGE_ORIGIN "https://github.com/Droid-Deck/DroidDeck"' \
  'LIBAV_SOURCE "system install"' 'HAVE_UNISTD_H 1' > "$GL/config.h"
"$CC" -std=gnu99 -O2 -fPIC -shared -fvisibility=hidden -fno-strict-aliasing -Wno-deprecated-declarations -DHAVE_CONFIG_H \
  -I"$GL" -I"$GLU/include/glib-2.0" -I"$GLU/lib/aarch64-linux-gnu/glib-2.0/include" -I"$GLU/include/gstreamer-1.0" \
  -I"$GLU/include/aarch64-linux-gnu" "$GL/gst-libav-$GST_LIBAV_VERSION"/ext/libav/*.c -L"$IMG" -Wl,-rpath-link,"$IMG" \
  -lgstpbutils-1.0 -lgstaudio-1.0 -lgstvideo-1.0 -lgstbase-1.0 -lgstreamer-1.0 -lgobject-2.0 -lglib-2.0 \
  -lavfilter -lavformat -lavcodec -lavutil -Wl,-z,nodelete -Wl,--no-undefined -o "$PACK/lib/gstreamer-1.0/libgstlibav.so"
"$STRIP" --strip-unneeded "$PACK/lib/gstreamer-1.0/libgstlibav.so"
"$READELF" -d "$PACK/lib/gstreamer-1.0/libgstlibav.so" | grep -q 'NEEDED.*\[libavcodec\.so\.61\]'
# GStreamer plugins: add the libraries they need from the imagefs; drop plugins needing something it lacks
python3 "$HERE/check-needed.py" "$READELF" "$PACK" --available "$LAYERLIB" --fill "$IMG" --prune lib/gstreamer-1.0
cp -a "$WORK/imagefs/usr/share/X11" "$PACK/share/"
cp -a "$WORK/imagefs/etc/fonts" "$WORK/imagefs/etc/tls" "$PACK/etc/"

echo "== gamescope $GAMESCOPE_TAG WSI layer (+ DroidDeck patches: $GAMESCOPE_PATCHES)"
GS="$WORK/gamescope"
git clone -q --depth 1 --branch "$GAMESCOPE_TAG" https://github.com/ValveSoftware/gamescope "$GS"
[[ "$(git -C "$GS" rev-parse HEAD)" == "$GAMESCOPE_COMMIT" ]] || { echo "gamescope $GAMESCOPE_TAG is not $GAMESCOPE_COMMIT" >&2; exit 1; }
git -C "$GS" submodule update -q --init --depth 1 subprojects/vkroots || git -C "$GS" submodule update -q --init subprojects/vkroots
for p in $GAMESCOPE_PATCHES; do git -C "$GS" apply "$ROOT/tools/gamescope/patches/$p"; done
git clone -q --depth 1 --branch "$VULKAN_HEADERS_TAG" https://github.com/KhronosGroup/Vulkan-Headers "$WORK/vulkan-headers"
INC="$WORK/inc"; GEN="$WORK/gen"; mkdir -p "$INC" "$GEN"
cp -r "$WORK/vulkan-headers/include/vulkan" "$WORK/vulkan-headers/include/vk_video" "$INC/"
cp -r /usr/include/X11 /usr/include/xcb /usr/include/glm "$INC/"
cp /usr/include/wayland-*.h "$INC/"
for p in gamescope-swapchain gamescope-limiter; do
  wayland-scanner client-header "$GS/protocol/$p.xml" "$GEN/$p-client-protocol.h"
  wayland-scanner private-code "$GS/protocol/$p.xml" "$GEN/$p-protocol.c"
  "$CC" -O2 -fPIC -c -I"$INC" "$GEN/$p-protocol.c" -o "$GEN/$p-protocol.o"
done
LINK=(-L"$PACK/lib" -Wl,-rpath-link,"$PACK/lib" -L"$LAYERLIB" -Wl,-rpath-link,"$LAYERLIB")
"$CXX" -std=c++20 -O2 -fPIC -shared -DWLR_USE_UNSTABLE -D_GNU_SOURCE -include "$HERE/bionic_compat.h" \
  -I"$GS/subprojects/vkroots" -I"$GEN" -I"$INC" -I"$GS/layer" -I"$GS/src" \
  "$GS/layer/VkLayer_FROG_gamescope_wsi.cpp" "$GEN"/*.o "${LINK[@]}" \
  -lwayland-client -lX11-xcb -lX11 -lxcb -lxcb-composite -static-libstdc++ -Wl,--no-undefined \
  -o "$PACK/layer/libVkLayer_FROG_gamescope_wsi_aarch64.so"
cp "$HERE/VkLayer_FROG_gamescope_wsi.aarch64.json" "$PACK/layer/"

echo "== DroidDeck GPU-load and VRAM-cap layers (tools/gpuload), off unless their DroidDeck variables are set"
for l in gpuload vramcap; do
  "$CC" -std=c11 -shared -fPIC -O2 -Wall -Wno-unused-parameter -Wno-missing-field-initializers -fvisibility=hidden \
    -pthread -Wl,-z,defs -include "$HERE/bionic_compat.h" -I"$INC" -I"$ROOT/tools/gpuload/src" \
    "$ROOT/tools/gpuload/src/vk_layer_droiddeck_$l.c" -o "$PACK/layer/libVkLayer_droiddeck_$l.so"
done
for j in gpu_load:gpuload vram_cap:vramcap; do
  sed 's#"library_path": *"[^"]*"#"library_path": "./libVkLayer_droiddeck_'"${j#*:}"'.so"#' \
    "$ROOT/tools/gpuload/layer/VK_LAYER_DROIDDECK_${j%%:*}.json" > "$PACK/layer/VK_LAYER_DROIDDECK_${j%%:*}.json"
  grep -q '"library_path": "./libVkLayer_droiddeck_' "$PACK/layer/VK_LAYER_DROIDDECK_${j%%:*}.json"
done

echo "== DroidDeck fake input (app/src/main/cpp/fakeinput_steam.cpp), heap-tagging off, window tagger"
"$CXX" -shared -fPIC -O2 -Wall -Wno-attributes -pthread -std=c++17 -fno-exceptions "$ROOT/app/src/main/cpp/fakeinput_steam.cpp" \
  -ldl -static-libstdc++ -o "$PACK/preload/libfakeinput.so"
"$CC" -shared -fPIC -O2 -Wall "$HERE/notag.c" -ldl -o "$PACK/preload/libnotag.so"
"$CC" -shared -fPIC -O2 -Wall "$HERE/execshim.c" "$HERE/handoff.c" -ldl -o "$PACK/preload/libexecshim.so"
"$CC" -shared -fPIC -O2 -Wall -Wextra -fvisibility=hidden "$HERE/steamshm.c" -ldl -o "$PACK/preload/libsteamshm.so"
"$CC" -shared -fPIC -O2 -Wall "$HERE/hnavstub.c" -Wl,-soname,libhnavenhancements.so -o "$PACK/preload/libhnavenhancements.so"
"$CC" -std=c11 -shared -fPIC -O2 -Wall -Wextra -fvisibility=hidden -pthread \
  "$ROOT/tools/linuxfs/preload/sempool.c" "$HERE/sempool_helpers.c" -ldl -o "$PACK/preload/libsempool.so"
"$CC" -O2 -Wall "$HERE/gstag.c" -o "$PACK/bin/gstag"
"$STRIP" --strip-unneeded "$PACK/layer/"*.so "$PACK/preload/"*.so "$PACK/bin/gstag"

echo "== every library a pack file needs must be in the pack or on Android"
python3 "$HERE/check-needed.py" "$READELF" "$PACK" --available "$LAYERLIB"

echo "== manifest"
REV=$(git -C "$ROOT" rev-parse --short=8 HEAD)
cp "$HERE/NOTICE" "$PACK/NOTICE"
{
  echo "droiddeck-bionic-runtime $REV ($(date -u +%Y-%m-%dT%H:%M:%SZ), Android API $API, NDK $(basename "$NDK"))"
  echo "imagefs $IMAGEFS_URL sha256 $IMAGEFS_SHA256"
  echo "bannerlator $BL_COMMIT (ffmpeg8.tzst)"
  echo "gst-libav $GST_LIBAV_VERSION sha256 $GST_LIBAV_SHA256 (lib/gstreamer-1.0/libgstlibav.so); headers: $GST_LIBAV_DEB_POOL" \
    $GST_LIBAV_HEADER_DEBS
  echo "gnutls bannerlator $GNUTLS_COMMIT (gnutls-accel.tzst: GnuTLS 3.8.9 with aarch64 acceleration)"
  echo "fastgl $FASTGL_URL (egl/: Mesa EGL + GLX + Zink, Mesa main d8cfbe82766)"
  echo "adapter $ADAPTER_URL (libvulkan_wrapper.so sha256 $ADAPTER_SHA256)"
  echo "layer $LAYER_URL sha256 $LAYER_SHA256 (not packed)"
  echo "d7vk $D7VK_COMMIT: i386 ddraw.dll from $D7VK_FROM"
  echo "gamescope $GAMESCOPE_TAG $GAMESCOPE_COMMIT + $GAMESCOPE_PATCHES; vkroots $(git -C "$GS/subprojects/vkroots" rev-parse HEAD); Vulkan-Headers $VULKAN_HEADERS_TAG"
  echo
  (cd "$PACK" && find . -type f ! -name MANIFEST.txt | sort | xargs sha256sum)
} > "$PACK/MANIFEST.txt"
tar --zstd -cf "$OUT/droiddeck-bionic-runtime-$REV.tar.zst" -C "$WORK" droiddeck-bionic-runtime
(cd "$OUT" && sha256sum "droiddeck-bionic-runtime-$REV.tar.zst" > "droiddeck-bionic-runtime-$REV.tar.zst.sha256")
du -sh "$PACK" "$OUT"/*.tar.zst

echo "== DroidDeck-Bionic tool: layer + this pack + FEX + DXVK/VKD3D + tool scripts, in Proton's layout"
REV_NUMBER=$(( ${BUILD_NUMBER:-0} - LAYER_REV_BASE ))
[ "$REV_NUMBER" -ge 1 ] || REV_NUMBER=${BUILD_NUMBER:-0}
NAME="DroidDeck-Bionic-$LAYER_VERSION-r$REV_NUMBER"
T="$WORK/tool/$NAME"
mkdir -p "$T/files" "$T/bionic"
tar --zstd -xf "$WORK/layer.wcp" -C "$T/files" bin lib share prefixPack.txz
python3 "$HERE/ntdll-47bit.py" "$T/files/lib/wine/aarch64-unix/ntdll.so"
python3 "$HERE/ntdll-cmdline.py" "$T/files/lib/wine/aarch64-unix/ntdll.so"
mkdir -p "$WORK/pfx" && tar -xJf "$T/files/prefixPack.txz" -C "$WORK/pfx" && rm "$T/files/prefixPack.txz"
mv "$WORK/pfx/.wine" "$T/files/default_pfx"
for d in aarch64-windows i386-windows; do
  python3 -c 'import sys; sys.exit(sys.argv[2].encode("utf-16-le") not in open(sys.argv[1], "rb").read())' \
    "$T/files/lib/wine/$d/mscoree.dll" "$WINEMONO" || { echo "the layer's $d mscoree.dll wants another release than $WINEMONO" >&2; exit 1; }
done
fetch "$WINEMONO_URL" "$WINEMONO_SHA256" "$WORK/wine-mono.tar.xz"
mkdir -p "$T/files/share/wine/mono" && tar -xJf "$WORK/wine-mono.tar.xz" -C "$T/files/share/wine/mono"
# No drives in the template: its links point into Winlator, and a Z: -> / link here once let DroidDeck's tool delete
# walk the whole device. launch.sh makes C: and Z: in each game's own prefix.
rm -rf "$T/files/default_pfx/dosdevices"
for c in FEX:"$FEX_URL":"$FEX_SHA256" DXVK:"$DXVK_URL":"$DXVK_SHA256" VKD3D:"$VKD3D_URL":"$VKD3D_SHA256"; do
  n=${c%%:*}; rest=${c#*:}; sha=${rest##*:}; url=${rest%:*}
  fetch "$url" "$sha" "$WORK/$n.wcp"
  mkdir -p "$WORK/$n" && tar --zstd -xf "$WORK/$n.wcp" -C "$WORK/$n"
done
cp "$WORK/FEX/aarch64-unix/"*.so "$T/files/lib/wine/aarch64-unix/"
cp "$WORK/FEX/system32/"*.dll "$T/files/lib/wine/aarch64-windows/"
cp -r "$WORK/DXVK/files/lib/wine/dxvk" "$WORK/VKD3D/files/lib/wine/vkd3d-proton" "$T/files/lib/wine/"
cp -a "$PACK" "$T/files/runtime"
# a spare copy of the tool's FEX for launch.sh, which puts it back if DroidDeck's component check swapped in its
# own FEX (glibc unix libraries) for a game with a per-game FEX choice
mkdir -p "$T/files/runtime/fex/aarch64-unix" "$T/files/runtime/fex/aarch64-windows"
cp "$WORK/FEX/aarch64-unix/"*.so "$T/files/runtime/fex/aarch64-unix/"
cp "$WORK/FEX/system32/"*.dll "$T/files/runtime/fex/aarch64-windows/"
install -m 755 "$HERE/tool/proton" "$T/proton"
install -m 755 "$HERE/tool/launch.sh" "$T/bionic/launch.sh"
cp "$HERE/tool/desktop.reg" "$HERE/tool/Xdefaults" "$T/bionic/"
# dd-directcontroller: the XInput DLLs launch.sh puts in the prefix of a game set to start without Steam, and the
# host test of their ring reader
"$HERE/dd-directcontroller/build.sh" host "$WORK/dd-directcontroller-host"
"$WORK/dd-directcontroller-host/host_test"
"$HERE/dd-directcontroller/build.sh" dlls "$T/bionic/dd-directcontroller"
# ... and its DirectInput DLLs (dinput.dll / dinput8.dll, Rust, dd-directcontroller/dinput) next to them: the host
# tests of their ring reader and Wine models, the DLLs, and their exports against this layer's own builtins
"$HERE/dd-directcontroller/dinput/build.sh" host
"$HERE/dd-directcontroller/dinput/build.sh" dlls "$T/bionic/dd-directcontroller"
"$HERE/dd-directcontroller/dinput/build.sh" wine-check "$T/bionic/dd-directcontroller" "$T/files/lib/wine"
cp "$HERE/tool/toolmanifest.vdf" "$T/"
# The name Steam registers the tool under ends in -Proton: Steam maps Windows save folders (WinAppDataLocal, WinMyDocuments
# ...) into compatdata/<app>/pfx only for tools whose name contains "proton" (a case-insensitive search in
# steamclient.so's compat manager); without it Steam Cloud skipped every such save rule. The folder, the version file and
# the release keep $NAME, which is what DroidDeck matches on.
sed -e "s/@NAME@/$NAME-Proton/" -e "s/@DISPLAY@/DroidDeck-Bionic $LAYER_VERSION r$REV_NUMBER/" "$HERE/tool/compatibilitytool.vdf.in" > "$T/compatibilitytool.vdf"
echo "$(date -u +%s) $NAME" > "$T/version"
{
  echo "$NAME: DroidDeck runtime pack $REV + layer + FEX/DXVK/VKD3D"
  echo "fex $FEX_URL sha256 $FEX_SHA256"
  echo "dxvk $DXVK_URL sha256 $DXVK_SHA256"
  echo "vkd3d $VKD3D_URL sha256 $VKD3D_SHA256"
  echo "wine-mono $WINEMONO_URL sha256 $WINEMONO_SHA256 (files/share/wine/mono; sources and licences: https://github.com/wine-mono/wine-mono)"
} > "$T/SOURCES.txt"
python3 "$HERE/check-needed.py" "$READELF" "$T/files" --available "$T/files/lib"
find "$T/files/lib/wine" -type f -path '*-windows/*' ! -name 'lib*fex.dll' -exec chmod a-w {} +
echo "== no link may point out of the tool (DroidDeck deletes old tool folders)"
python3 - "$T" <<'PY'
import os, sys
root = os.path.realpath(sys.argv[1])
bad = []
for d, dirs, files in os.walk(root):
    for n in dirs + files:
        p = os.path.join(d, n)
        if os.path.islink(p):
            t = os.path.realpath(p)
            if t != root and not t.startswith(root + os.sep):
                bad.append("%s -> %s" % (os.path.relpath(p, root), os.readlink(p)))
if bad:
    sys.exit("links out of the tool:\n" + "\n".join(bad))
print("no links out of the tool")
PY
tar -C "$WORK/tool" -cf - "$NAME" | xz -T0 -6 > "$OUT/$NAME-aarch64.tar.xz"
(cd "$OUT" && sha512sum "$NAME-aarch64.tar.xz" > "$NAME-aarch64.sha512sum")
du -sh "$T" "$OUT/$NAME-aarch64.tar.xz"
