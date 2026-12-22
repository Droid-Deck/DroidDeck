#!/usr/bin/env bash
set -euo pipefail
work=$1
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
