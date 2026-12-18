#!/usr/bin/env bash
# Builds the session snapshot tools into the runtime's assets: ddsnap (saves and restores the session's
# processes), ddwlrelay (carries gamescope's Wayland state across a restore) and the Vulkan shim.
# usage: tools/snapshot/build.sh <assets linuxfs directory> [compiler, default aarch64-linux-gnu-gcc]
# VULKAN_HEADERS_DIR: a checkout of Khronos Vulkan-Headers to use instead of fetching the pinned one.
# STRIP: the strip to use; by default the one named like the compiler (aarch64-linux-gnu-gcc-14 gives
# aarch64-linux-gnu-strip).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
out=${1:?output directory}
cc=${2:-aarch64-linux-gnu-gcc}
# The shim forwards every command of this registry: the one the session's drivers are built against.
VULKAN_HEADERS_TAG=v1.4.370
VULKAN_HEADERS_COMMIT=ca4ece43971296ea761ab4d80425b2bdc142db71

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
vk=${VULKAN_HEADERS_DIR:-}
if [ -z "$vk" ]; then
  git clone -q --depth 1 --branch "$VULKAN_HEADERS_TAG" https://github.com/KhronosGroup/Vulkan-Headers "$work/vulkan-headers"
  got=$(git -C "$work/vulkan-headers" rev-parse HEAD)
  [ "$got" = "$VULKAN_HEADERS_COMMIT" ] || { echo "tools/snapshot/build.sh: Vulkan-Headers $VULKAN_HEADERS_TAG is $got, not $VULKAN_HEADERS_COMMIT" >&2; exit 1; }
  vk=$work/vulkan-headers
fi
[ -f "$vk/registry/vk.xml" ] && [ -f "$vk/include/vulkan/vulkan_core.h" ] || { echo "tools/snapshot/build.sh: no Vulkan headers in $vk" >&2; exit 1; }

mkdir -p "$out/usr/local/bin" "$out/usr/local/lib/droiddeck-snapshot"

"$cc" -O2 -Wall -Wextra -mbranch-protection=standard -o "$out/usr/local/bin/ddsnap" "$here/ddsnap.c"

# The window system headers give the shim nothing but the names of a few types.
mkdir -p "$work/platform/X11/extensions" "$work/platform/xcb"
cat > "$work/platform/X11/Xlib.h" <<'EOF'
typedef struct _XDisplay Display;
typedef unsigned long XID;
typedef XID Window;
typedef unsigned long VisualID;
EOF
cat > "$work/platform/X11/extensions/Xrandr.h" <<'EOF'
#include <X11/Xlib.h>
typedef XID RROutput;
EOF
cat > "$work/platform/xcb/xcb.h" <<'EOF'
#include <stdint.h>
typedef struct xcb_connection_t xcb_connection_t;
typedef uint32_t xcb_window_t;
typedef uint32_t xcb_visualid_t;
EOF
cat > "$work/platform/wayland-client.h" <<'EOF'
struct wl_display;
struct wl_surface;
EOF
# gen.py writes next to itself: a copy keeps the generated sources out of the tree.
cp -R "$here/vkshim" "$work/vkshim"
python3 "$work/vkshim/gen.py" "$vk/registry/vk.xml" > /dev/null
"$cc" -shared -fPIC -fvisibility=hidden -O2 -Wall -Wno-unused-function -Wno-incompatible-pointer-types \
  -mbranch-protection=standard -I"$vk/include" -I"$work/platform" -I"$work/vkshim" \
  -o "$out/usr/local/lib/droiddeck-snapshot/libvkshim.so" "$work/vkshim/vkshim.c" "$work/vkshim/vkshim_gen.c" -ldl -lpthread

# tablet-v2 stays out: its tablet and tool objects are created by the compositor, which the relay cannot
# rebuild on a new one, and the relay never offers a global it has no table for. Gamescope gets no tablet anyway.
protocols=()
for x in "$root"/app/src/main/cpp/waylandcomp/protocols/*.xml; do
  [ "$(basename "$x")" = tablet-v2.xml ] || protocols+=("$x")
done
python3 "$here/wlrelay/gen.py" "$work/wlproto_gen.c" "$here/wlrelay/protocols/wayland.xml" "${protocols[@]}"
"$cc" -O2 -Wall -Wextra -Wno-unused-parameter -mbranch-protection=standard -I"$here/wlrelay" \
  -o "$out/usr/local/bin/ddwlrelay" "$here/wlrelay/wlrelay.c" "$work/wlproto_gen.c"

strip=${STRIP:-${cc%gcc*}strip}
"$strip" --strip-unneeded "$out/usr/local/bin/ddsnap" "$out/usr/local/bin/ddwlrelay" \
  "$out/usr/local/lib/droiddeck-snapshot/libvkshim.so"
