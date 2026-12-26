#!/system/bin/sh
# DroidDeck-Bionic launcher, Android side. ../proton calls it: launch.sh <verb> <compatdata dir> <exe> [args...]
# Runs <exe> on the bionic Proton layer in ../files with the prefix <compatdata>/pfx, inside DroidDeck's
# gamescope session. Every program from app data starts through /system/bin/linker64 (targetSdk 29+ refuses
# execve of app data files); the runtime pack's execshim does the same for Wine's own starts.
verb=$1; COMPAT=$2; EXE=$3
shift 3
TOOL=$(cd "$(dirname "$0")/.." && pwd)
F=$TOOL/files
PACK=$F/runtime
ROOTFS=${DROIDDECK_BIONIC_ROOT:?started without DROIDDECK_BIONIC_ROOT}
APP=${ROOTFS%/linuxfs}
LINKER=/system/bin/linker64
VERSION=$(awk '{print $2}' "$TOOL/version" 2>/dev/null)
LOGS=${DROIDDECK_BIONIC_LOGS:-}

mkdir -p "$COMPAT"
LOG=$COMPAT/droiddeck-bionic.log
[ "$verb" = runinprefix ] || { [ -f "$LOG" ] && mv -f "$LOG" "$LOG.1"; }
# A game's log is written into DroidDeck's session folder (../proton names it), which Share logs takes only as a
# file with one name; the usual name here points to it, and dangles once that session's folder is removed.
[ -L "$LOG" ] && [ ! -e "$LOG" ] && rm -f "$LOG"
if [ -n "$LOGS" ] && [ ! -e "$LOG" ] && mkdir -p "$LOGS" 2>/dev/null && : >> "$LOGS/droiddeck-bionic.log" 2>/dev/null; then
  ln -s "$LOGS/droiddeck-bionic.log" "$LOG" 2>/dev/null
fi
exec >> "$LOG" 2>&1
echo "$(date +%H:%M:%S) $verb $EXE ($VERSION, uid $(id -u), DISPLAY ${DISPLAY:-unset})"

# Keep Steam's game identity, DroidDeck's input/display/driver/sync settings and its game environment (the names
# ../proton lists in DROIDDECK_BIONIC_KEEP); drop the rest of the glibc guest's environment.
KEEP=" ${DROIDDECK_BIONIC_KEEP:-} "
# The built-in DirectAudio driver reads DroidDeck's AUDIO_DIRECT_* settings (the microphone switch among them) under
# the BANNER_ names droiddeck-proton gives them for Proton.
for v in $(env | sed -n 's/^\(AUDIO_DIRECT_[A-Za-z0-9_]*\)=.*/\1/p'); do
  eval "export BANNER_$v=\"\$$v\""
done
for v in $(env | sed -n 's/^\([A-Za-z_][A-Za-z0-9_]*\)=.*/\1/p'); do
  case "$KEEP" in *" $v "*) continue ;; esac
  case "$v" in
    SteamAppId|SteamGameId|SteamOverlayGameId|SteamClientLaunch|SteamEnv|SteamAppUser|SteamUser|STEAM_COMPAT_*) ;;
    ANDROID_*|BOOTCLASSPATH|DEX2OATBOOTCLASSPATH|SYSTEMSERVERCLASSPATH|EXTERNAL_STORAGE|ASEC_MOUNTPOINT) ;;
    FAKE_*|SDL_*|DD_WIDTH|DD_HEIGHT|DD_VK_DRIVER|WINEDLLOVERRIDES|WINEPATH) ;;
    DISPLAY|GAMESCOPE_WAYLAND_DISPLAY|GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT|FEX_*) ;;
    TU_DEBUG|FD_DEV_FEATURES|MESA_NO_ERROR|DXVK_CONFIG|DXVK_HUD|DROIDDECK_FORCE_SSBS|DROIDDECK_NO_STEAM|BANNER_AUDIO_DIRECT_*) ;;
    mesa_glthread|vblank_mode|ZINK_*|GALLIUM_HUD|GALLIUM_THREAD) ;;
    DD_SYNC|DD_FSYNC_FIRST|DD_SYNC_FALLBACK|PROTON_NO_ESYNC|PROTON_NO_FSYNC|PROTON_NO_NTSYNC|WINEESYNC|DD_SEMPOOL) ;;
    PROTON_USE_D7VK) ;;
    XODUS_*|RUST_LOG) ;;
    WINE_SLEEP0_THROTTLE|WINE_SLEEP0_THROTTLE_SKIP|WINE_OFFSCREEN_CHECK_MS|WINE_CPU_TOPOLOGY|WINE_LARGE_ADDRESS_AWARE|WINESTEAMNOEXEC|TZ|WINE_HOST_TZ) ;;
    DXVK_LOG_LEVEL|DXVK_HDR|VKD3D_DEBUG|VKD3D_SHADER_DEBUG) ;;
    DXVK_LOG_PATH|VKD3D_LOG_FILE|MESA_LOG_FILE|WINEDEBUG) ;;
    DROIDDECK_GPU_LOAD|DROIDDECK_GPU_LOAD_DIR|DROIDDECK_VRAM_CAP|DROIDDECK_VRAM_CAP_MB|DROIDDECK_DISPLAY_DRIVER) ;;
    DROIDDECK_GUEST_ROOT) ;;
    DROIDDECK_UPSCALE|DROIDDECK_UPSCALE_*|WINEDLLPATH|ADSP_LIBRARY_PATH|PROTON_ENABLE_NVAPI|DXVK_ENABLE_NVAPI|WINE_HIDE_NVIDIA_GPU) ;;
    VKD3D_FEATURE_LEVEL|VKD3D_SHADER_MODEL|vk_x11_strict_image_count) ;;
    # droiddeck-game-env's original Xbox switches for this layer's Wine and the Xbox VKD3D-Proton build
    WINE_SPECIAL_APC_INTERRUPT|WINE_MF_DISPLAY_APERTURE|WINE_PRECISE_SLEEP) ;;
    VKD3D_INTEROP_PRESENT|VKD3D_PACKED_422|VKD3D_PACKED_422_SWIZZLE) ;;
    # The exec handoff (../handoff.c): the app's spawn socket and list (the app starts a handed-off program from the
    # glibc root's shell, so its path too), and what a worker hands the program it runs (this script, when it runs
    # in one): the first Wine process's hook knows the worker's binder fds are not its own.
    DD_SPAWN|DD_SPAWN_SESSION|DD_HANDOFF|DD_HANDOFF_DEBUG|DD_HANDOFF_PRESSURE|DDH_*|DDNATV_ROOT) ;;
    *) unset "$v" 2>/dev/null ;;
  esac
done
export PATH=/system/bin:/system/xbin
# DISPLAY: the X server Steam gives games. DroidDeck's gamescope runs two (Steam's UI on :0, games on
# STEAM_GAME_DISPLAY_0), so Steam's menus do not take X focus from the game.
export HOME=$COMPAT WINEPREFIX=$COMPAT/pfx TMPDIR=$ROOTFS/tmp LANG=en_US.UTF-8 DISPLAY=${DISPLAY:-:0}
# Proton's user name: the same C:\users\steamuser (saves, settings) as DroidDeck-Proton in a shared prefix
export USER=steamuser LOGNAME=steamuser

# Graphics: DroidDeck's chosen Turnip (its Android half) through Bannerlator's Wayland adapter, and gamescope's
# WSI layer handing the swapchain to gamescope (zero copy).
drvlib() { # an Android driver folder's library: meta.json's libraryName, else libvulkan_freedreno.so
  l=$(sed -n 's/.*"libraryName"[[:space:]]*:[[:space:]]*"\([^"/]*\)".*/\1/p' "$1/meta.json" 2>/dev/null | head -1)
  echo "${l:-libvulkan_freedreno.so}"
}
DRV=$(basename "$(dirname "${DD_VK_DRIVER:-/x/none/icd.json}")")
DRVDIR=$APP/graphics_driver/$DRV
if [ ! -f "$DRVDIR/$(drvlib "$DRVDIR")" ]; then
  # The runtime driver has no Android build: the one DroidDeck's display uses, else the first one installed.
  DRVDIR=
  if [ -n "${DROIDDECK_DISPLAY_DRIVER:-}" ] && [ "${DROIDDECK_DISPLAY_DRIVER#*/}" = "$DROIDDECK_DISPLAY_DRIVER" ] && \
     [ -f "$APP/graphics_driver/$DROIDDECK_DISPLAY_DRIVER/$(drvlib "$APP/graphics_driver/$DROIDDECK_DISPLAY_DRIVER")" ]; then
    DRVDIR=$APP/graphics_driver/$DROIDDECK_DISPLAY_DRIVER
  else
    for d in "$APP"/graphics_driver/*/; do [ -f "$d$(drvlib "${d%/}")" ] && { DRVDIR=${d%/}; break; }; done
  fi
  echo "driver $DRV has no Android build; using ${DRVDIR:+$(basename "$DRVDIR")}${DRVDIR:-none} (display driver ${DROIDDECK_DISPLAY_DRIVER:-unknown})"
fi
echo "driver $DRVDIR"
RTD=$APP/.wayland-rt
export VK_ICD_FILENAMES=$PACK/adapter/icd.json ADRENOTOOLS_DRIVER_PATH=$DRVDIR/ ADRENOTOOLS_HOOKS_PATH=$PACK/lib
export ADRENOTOOLS_DRIVER_NAME=$(drvlib "$DRVDIR")
# The in-game upscaler's layer is in the APK; DroidDeck writes its manifest to DROIDDECK_UPSCALE_LAYER.
UPSCALE_LAYER=""
[ -n "${DROIDDECK_UPSCALE:-}" ] && [ -n "${DROIDDECK_UPSCALE_LAYER:-}" ] && [ -d "$DROIDDECK_UPSCALE_LAYER" ] && UPSCALE_LAYER=":$DROIDDECK_UPSCALE_LAYER"
# droiddeck-game-env writes the upscaler's files as the glibc root sees them; a bionic game opens Android paths.
if [ -n "${DROIDDECK_UPSCALE:-}" ]; then
  for v in DROIDDECK_UPSCALE_DIR DROIDDECK_UPSCALE_NATIVELIB_DIR DROIDDECK_UPSCALE_STATUS_FILE DROIDDECK_UPSCALE_CTRL_FILE; do
    eval "p=\${$v:-}"
    case $p in /usr/local/lib/droiddeck-upscale/*|/run/droiddeck-hud/*) export "$v=$ROOTFS$p" ;; esac
  done
  rooted() { # $1 = list, $2 = separator: entries under the upscaler folder get the root in front
    out=""; rest=$1$2
    while [ -n "$rest" ]; do
      e=${rest%%"$2"*}; rest=${rest#*"$2"}
      case $e in /usr/local/lib/droiddeck-upscale/*) e=$ROOTFS$e ;; esac
      out=${out:+$out$2}$e
    done
    printf '%s' "$out"
  }
  [ -n "${WINEDLLPATH:-}" ] && export WINEDLLPATH="$(rooted "$WINEDLLPATH" :)"
  [ -n "${ADSP_LIBRARY_PATH:-}" ] && export ADSP_LIBRARY_PATH="$(rooted "$ADSP_LIBRARY_PATH" ';')"
fi
export VK_ADD_IMPLICIT_LAYER_PATH=$PACK/layer$UPSCALE_LAYER ENABLE_GAMESCOPE_WSI=1 GAMESCOPE_WAYLAND_DISPLAY=${GAMESCOPE_WAYLAND_DISPLAY:-gamescope-0}
export XDG_RUNTIME_DIR=$RTD DROIDDECK_WSI_BYPASS_CHECK_MS=100 GAMESCOPE_WSI_FORCE_BYPASS=0
echo "WSI forced XWayland bypass disabled (GAMESCOPE_WSI_FORCE_BYPASS=$GAMESCOPE_WSI_FORCE_BYPASS)"
[ -e "$RTD/droiddeck-gamescope-limiter" ] && export GAMESCOPE_LIMITER_FILE=$RTD/droiddeck-gamescope-limiter

# Wine: DXVK/VKD3D over the builtins, X11 inside gamescope (winewayland would pick DroidDeck's compositor),
# FEX for x86 code, userspace ntsync (no /dev/ntsync on Android), Valve's Android Steam client library.
export WINEDLLOVERRIDES="${WINEDLLOVERRIDES:+$WINEDLLOVERRIDES;}d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=n,b;winewayland.drv=d"
# Sync as chosen in DroidDeck (Wine sync, per-game PROTON_NO_*): ntsync is userspace ntsync (no /dev/ntsync on
# Android) with esync as its fallback; Android has no futex_waitv, so an fsync choice runs ntsync.
on() { case "$1" in 1|on|true|yes) return 0 ;; esac; return 1; }
NT=1; ES=1
[ "${DD_SYNC:-1}" = 0 ] && NT=0
[ "${DD_FSYNC_FIRST:-0}" = 1 ] && NT=1
[ "${DD_SYNC:-1}" = 0 ] && [ "${DD_SYNC_FALLBACK:-1}" = 0 ] && ES=0
on "${PROTON_NO_NTSYNC:-}" && NT=0
{ on "${PROTON_NO_ESYNC:-}" || [ "${WINEESYNC:-}" = 0 ]; } && ES=0
export WINENTSYNC=$NT WINEESYNC=$ES
# Userspace ntsync keeps its state in one file. Per prefix, not in the shared TMPDIR (DroidDeck-Proton's ntsync
# uses that too), and cleared before Wine starts in this prefix: a process killed while it held the file's lock
# leaves it held, and every later start in that prefix hangs at its first ntsync wait.
export NTSYNC_SHM=$COMPAT/ntsync-shm
# DroidDeck's Force SSBS (its glibc libssbs.so preload) is bionic Wine's own WINE_FORCE_SSBS
on "${DROIDDECK_FORCE_SSBS:-}" && export WINE_FORCE_SSBS=1
export HODLL=libwow64fex.dll WINEDEBUG=${WINEDEBUG:-err+all,fixme-all}
# The network adapter list (GetAdaptersAddresses) from the layer's getifaddrs code: its default if_nameindex code never
# answered here, and the Paradox Launcher (Europa Universalis IV) waited on it forever.
export WINE_NEW_NDIS=${WINE_NEW_NDIS:-1}
# A game that waits for its next frame by calling Sleep(0) in a loop keeps a core busy. This Wine sleeps 250 us per
# call only after 50000 such calls in a row, which a 60 fps wait never reaches; here 50 us after 1500. 0 turns it off.
export WINE_SLEEP0_THROTTLE=${WINE_SLEEP0_THROTTLE:-1500,50,10,500}
export XENVIRONMENT=$TOOL/bionic/Xdefaults
# The adapter's Wayland swapchain gets its buffers back from gamescope later than DroidDeck-Proton's Turnip does;
# with gamescope's default three images the game waits for one about a fifth of the time at high frame rates.
# droiddeck-game-env's fix for a game that needs its own image count sets vk_x11_strict_image_count instead.
case "${vk_x11_strict_image_count:-}" in
  true|1) ;;
  *) export GAMESCOPE_WSI_MIN_IMAGE_COUNT=${GAMESCOPE_WSI_MIN_IMAGE_COUNT:-4} GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT=${GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT:-0} ;;
esac
# FEX: DroidDeck-Proton's defaults (its share/fex-emu/Config.json: x87 in 64-bit precision, TSO without the vector
# and memcpy parts); droiddeck-game-env's per-game choices (FEX_* in the environment, e.g. .NET, Unity) win.
# Code a game writes at run time is not cached: it rarely matches at the next launch, and every process loads its index.
export FEX_TSOENABLED=${FEX_TSOENABLED:-1} FEX_VECTORTSOENABLED=${FEX_VECTORTSOENABLED:-0} \
  FEX_MEMCPYSETTSOENABLED=${FEX_MEMCPYSETTSOENABLED:-0} FEX_HALFBARRIERTSOENABLED=${FEX_HALFBARRIERTSOENABLED:-1} \
  FEX_X87REDUCEDPRECISION=${FEX_X87REDUCEDPRECISION:-1} FEX_MULTIBLOCK=${FEX_MULTIBLOCK:-1} FEX_MAXINST=${FEX_MAXINST:-500} FEX_DISKCACHE=${FEX_DISKCACHE:-1} \
  FEX_DISKCACHEANONCACHING=${FEX_DISKCACHEANONCACHING:-0}
echo "fex $(env | grep '^FEX_' | sort | tr '\n' ' ')"
echo "sync ntsync=$WINENTSYNC esync=$WINEESYNC ssbs=${WINE_FORCE_SSBS:-0} tu_debug=${TU_DEBUG:-} kept=$(echo $KEEP)"
export WINESTEAMCLIENTPATH64=$ROOTFS/root/.local/share/Steam/androidarm64/libsteamclient.so
# The layer sends a game's steamclient(64).dll to lsteamclient (and so to DroidDeck's Steam through the library
# above) only with WINE_LSTEAMCLIENT set; without it Valve's Windows steamclient runs alone and SteamAPI_Init fails.
# A game set to start without Steam has no Steam client behind lsteamclient, and a steamclient64.dll it brings itself
# (a Steam emulator such as gbe_fork's ColdClient loader) would be replaced by it, so the game quit after its splash
# screen. Such a game keeps its own; a WINE_LSTEAMCLIENT the player set wins.
if [ -z "${WINE_LSTEAMCLIENT:-}" ] && on "${DROIDDECK_NO_STEAM:-}"; then
  echo "lsteamclient off: started without Steam"
  export WINE_LSTEAMCLIENT=0
fi
export WINE_LSTEAMCLIENT=${WINE_LSTEAMCLIENT:-1}
# Steam Input data (Valve's Steam Deck layouts with game actions) lives in DroidDeck's /dev/shm; libsteamshm.so
# points the Android library's shared memory there (it keeps its own in-process otherwise) and gives it the
# sem_open Android lacks (without it the game hangs once that data arrives).
export DROIDDECK_BIONIC_SHM_DIR=${APP%/files}/no_backup/guest-runtime/shm
export DXVK_LOG_PATH=${DXVK_LOG_PATH:-$COMPAT} PULSE_SERVER=unix:$APP/pulseaudio/PS0
export ANDROID_SYSVSHM_SERVER=$COMPAT/.no-sysvshm-server  # its client faults on an unset name, inside a Wine lock

# The pack's imagefs libraries carry Winlator's prefix for plugins and X11 data. No FONTCONFIG_*: with the
# imagefs fonts.conf (Android's /system/fonts) DiRT Showdown quit right after start.
export GST_PLUGIN_SYSTEM_PATH=$PACK/lib/gstreamer-1.0 GST_REGISTRY=$COMPAT/gst-registry.bin GST_REGISTRY_FORK=no
export XLOCALEDIR=$PACK/share/X11/locale XKB_CONFIG_ROOT=$PACK/share/X11/xkb
export SSL_CERT_FILE=$PACK/etc/tls/cert.pem SSL_CERT_DIR=$PACK/etc/tls/certs OPENSSL_CONF=$PACK/etc/tls/openssl.cnf
export WINE_ADDITIONAL_CERTS_DIR=$PACK/etc/tls/cert.pem

# Controller: the bionic winebus has no udev bus, so Steam's virtual pad is shown to it as an Xbox 360 pad;
# Steam's ignore list names that id because of the built-in pad, which Wine does not see here.
export FAKE_EVDEV_STEAM_PAD_AS_X360=1
export SDL_GAMECONTROLLER_IGNORE_DEVICES="$(echo "${SDL_GAMECONTROLLER_IGNORE_DEVICES:-}" | sed -e 's#0x045e/0x028e,##' -e 's#,0x045e/0x028e$##')"

# OpenGL, and WineD3D on it (DirectDraw, Direct3D 1-8 without DXVK): Mesa's Zink on Vulkan through winex11's EGL
# backend (the runtime's egl/), the way Bannerlator's Fast OpenGL runs it; DroidDeck's GL settings above are kept.
export WINE_USE_EGL=1 WINE_X11FORCEGLX=1 GALLIUM_DRIVER=zink MESA_LOADER_DRIVER_OVERRIDE=zink LIBGL_KOPPER_DRI2=1
export ZINK_DESCRIPTORS=${ZINK_DESCRIPTORS:-lazy} ZINK_DEBUG=${ZINK_DEBUG:-compact} vblank_mode=${vblank_mode:-0}
# Gallium's threaded context off, as in Bannerlator's Fast OpenGL: with it, WineD3D (DirectDraw / Direct3D 1-7)
# crashed in native code within seconds (AIO Direct3D 7, SIGSEGV).
export GALLIUM_THREAD=${GALLIUM_THREAD:-0}
# Mesa's GL thread off unless the game's own DroidDeck environment sets it: with DroidDeck's session-wide
# mesa_glthread=true, WineD3D's persistent buffer writes lost vertex colours on this Mesa build (AIO 64-bit
# Direct3D 7 drew its cube white; DroidDeck-Proton's Mesa does not do this).
case "$KEEP" in *" mesa_glthread "*) ;; *) export mesa_glthread=false ;; esac

# egl/ first: the layer's own lib/ carries a Wayland-only Mesa EGL of the same names, which winex11 cannot use
LIBS=$PACK/egl:$F/lib:$PACK/lib:/system/lib64
# A bundled QNN stub loaded outside sphal needs FastRPC in Wine's own namespace.
# The upscaler can switch to an NPU engine while the game is running.
WINE_LIBS=$LIBS
upscaler_visible() {
  # An implicit layer path override replaces VK_ADD_IMPLICIT_LAYER_PATH.
  case ":${VK_IMPLICIT_LAYER_PATH-$DROIDDECK_UPSCALE_LAYER}:" in
    *:"$DROIDDECK_UPSCALE_LAYER":*|*:"$DROIDDECK_UPSCALE_LAYER/":*) ;;
    *) return 1 ;;
  esac
  [ -n "${VK_LOADER_LAYERS_DISABLE:-}" ] || return 0
  # Loader filters are comma-separated names with optional leading/trailing stars.
  awk '
    function matches(list, disabling, filters, n, i, p) {
      n = split(tolower(list), filters, ",")
      for (i = 1; i <= n; i++) {
        p = filters[i]
        if (p == "~all~" || (disabling && p == "~implicit~")) return 1
        if (p == "" || p !~ /^\*?[a-z0-9_]*\*?$/) continue
        gsub(/\*/, ".*", p)
        if ("vk_layer_droiddeck_upscale" ~ ("^" p "$")) return 1
      }
      return 0
    }
    BEGIN {
      exit (matches(ENVIRON["VK_LOADER_LAYERS_DISABLE"], 1) &&
            !matches(ENVIRON["VK_LOADER_LAYERS_ALLOW"], 0) &&
            !matches(ENVIRON["VK_LOADER_LAYERS_ENABLE"], 0))
    }'
}
# Vulkan tests the enable value but the presence of the disable variable.
if [ -n "$UPSCALE_LAYER" ] && [ "${DROIDDECK_UPSCALE_NPU:-}" = 1 ] &&
   [ "${DROIDDECK_UPSCALE:-}" = 1 ] && [ -z "${DROIDDECK_UPSCALE_DISABLE+x}" ] &&
   [ -r "$DROIDDECK_UPSCALE_LAYER/VK_LAYER_DROIDDECK_upscale.json" ] && upscaler_visible; then
  for dir in /vendor/lib64 /system/vendor/lib64; do
    [ -r "$dir/libcdsprpc.so" ] || continue
    WINE_LIBS=$LIBS:$dir
    break
  done
fi
SEMPOOL=
case "${DD_SEMPOOL:-}" in ""|0) ;; *) SEMPOOL=$PACK/preload/libsempool.so: ;; esac
PRELOAD=$PACK/preload/libexecshim.so:$PACK/preload/libnotag.so:$PACK/preload/libfakeinput.so:$PACK/preload/libsteamshm.so
WINE_PRELOAD=$PACK/preload/libexecshim.so:$PACK/preload/libnotag.so:$SEMPOOL$PACK/preload/libfakeinput.so:$PACK/preload/libsteamshm.so
# libhnavenhancements.so: an empty stand-in for Honor's media plugin (see hnavstub.c).
PRELOAD=$PRELOAD:$PACK/preload/libhnavenhancements.so
WINE_PRELOAD=$WINE_PRELOAD:$PACK/preload/libhnavenhancements.so
wine_() { LD_LIBRARY_PATH=$WINE_LIBS LD_PRELOAD=$WINE_PRELOAD "$LINKER" "$F/lib/wine/aarch64-unix/wine" "$@"; }
wineserver_() { LD_LIBRARY_PATH=$LIBS LD_PRELOAD=$PRELOAD "$LINKER" "$F/bin/wineserver" "$@"; }

is_builtin() { head -c 128 "$1" 2>/dev/null | grep -q "Wine builtin DLL"; }
# Names wine.inf has Wine's update delete from system32 (section FakeDlls) or syswow64 (FakeDllsWow64), "11,,name,-":
# in Windows they live only under Microsoft.NET or winsxs. Wine deletes through a link, so a link there cost this
# tool its own fusion.dll, ngen.exe, comctl32_v6.dll and the rest, and later prefixes their .NET stubs and comctl32 v6.
inf_drops() {
  awk -v s="[$1]" '/^\[/ { h = $0; sub(/[ \t\r]+$/, "", h); on = (h == s); next }
    on && /^11,,[^,]+,-[ \t\r]*$/ { split($0, a, ","); print a[3] }' "$F/share/wine/wine.inf" 2>/dev/null
}
dropped() { # name patterns
  set -f
  for p in $2; do case "$1" in $p) set +f; return 0 ;; esac; done
  set +f; return 1
}
REDIST_DLLS="concrt1*.dll msvcp*.dll msvcr*.dll vcamp1*.dll vcomp*.dll vccorlib1*.dll vcruntime1*.dll atl1*.dll atl80.dll atl90.dll ucrtbase.dll"
link_dir() { # src dst [names]: links every file of src into dst; replaces links and Wine builtin copies, keeps native
  # DLLs; names (wine.inf patterns) are not linked and a link left under one is removed
  [ -d "$1" ] || return 0
  for f in "$1"/*; do
    [ -f "$f" ] || continue
    t=$2/${f##*/}
    if [ -n "${3:-}" ] && dropped "${f##*/}" "$3"; then
      [ -L "$t" ] && rm -f "$t"
      continue
    fi
    copy=
    dropped "${f##*/}" "$REDIST_DLLS" && copy=1
    if [ -L "$t" ]; then
      [ -z "$copy" ] && [ "$(readlink "$t")" = "$f" ] && continue
      [ ! -d "$t" ] || rm -f "$t"
    elif [ -e "$t" ]; then
      is_builtin "$t" || continue
    elif [ -z "$copy" ]; then
      ln -s "$f" "$t" || SETUP_FAILED=1
      continue
    fi
    rm -f "$t.dd-new"
    if [ -n "$copy" ]; then
      cp "$f" "$t.dd-new" && chmod u+w "$t.dd-new"
    else
      ln -s "$f" "$t.dd-new"
    fi && mv -f "$t.dd-new" "$t" || { rm -f "$t.dd-new"; SETUP_FAILED=1; }
  done
}
move_missing() {
  local src dst e d
  src=$1
  dst=$2
  for e in "$src"/* "$src"/.[!.]* "$src"/..?*; do
    [ -e "$e" ] || [ -L "$e" ] || continue
    d=$dst/${e##*/}
    if [ -d "$e" ] && [ ! -L "$e" ] && [ -d "$d" ] && [ ! -L "$d" ]; then
      move_missing "$e" "$d" || return 1
    elif [ ! -e "$d" ] && [ ! -L "$d" ]; then
      mv "$e" "$d" || return 1
    fi
  done
}
copy_template() {
  rm -rf "$COMPAT/pfx.dd-new"
  true > "$COMPAT/.droiddeck-bionic-template" &&
    cp -a "$F/default_pfx" "$COMPAT/pfx.dd-new" &&
    mkdir -p "$P" &&
    move_missing "$COMPAT/pfx.dd-new" "$P" &&
    rm -f "$COMPAT/.droiddeck-bionic-template"
  set -- $?
  rm -rf "$COMPAT/pfx.dd-new"
  return $1
}
winpath() { echo "Z:$1" | sed 's#/#\\#g'; }

# The prefix carries this tool's builtins when it was last set up by this version; another Proton (or an
# older DroidDeck-Bionic) leaves its own links there, and the compatdata version file tells DroidDeck-Proton
# to relink when it runs this prefix again.
# Drive Z: is the whole device for this tool: winpath, getcompatpath and the Xbox paths name Android paths on Z:.
# Proton copies a prefix's links as relative ones, and DroidDeck-Proton's relative z: reaches only the Linux userland
# here, so a game outside it (SD card, shared storage) was on no drive and Wine crashed on its path at start.
# DroidDeck-Proton follows z: -> / in the guest's view, with proot and without.
drive_z() {
  z=$1/dosdevices/z:
  [ -d "$1/dosdevices" ] || return 0
  [ -L "$z" ] || { [ -e "$z" ] && return 0; }
  old=$(readlink "$z" 2>/dev/null)
  [ "$old" = / ] && return 0
  rm -f "$z" && ln -s / "$z" && echo "$(date +%H:%M:%S) drive z: -> / (was ${old:-missing})"
}

program_drive() {
  dev=$COMPAT/pfx/dosdevices
  case "$EXE" in /*) ;; *) return 0 ;; esac
  [ -d "$dev" ] || return 0
  dir=${EXE%/*}
  top=$dir
  ls "$top" > /dev/null 2>&1 || return 0
  while [ "$top" != / ]; do
    up=${top%/*}; up=${up:-/}
    ls "$up" > /dev/null 2>&1 || break
    top=$up
  done
  [ "$top" = / ] && return 0
  for l in "$dev"/[a-y]:; do
    [ -L "$l" ] || continue
    t=$(readlink "$l"); t=${t%/}
    case "$t" in /?*) ;; *) continue ;; esac
    case "$dir/" in "$t"/*) case "$t/" in "$top"/*) return 0 ;; esac ;; esac
  done
  for x in d e f g h i j k l m n o p q r t u v w x y; do
    { [ -e "$dev/$x:" ] || [ -L "$dev/$x:" ]; } && continue
    ln -sn "$top" "$dev/$x:" 2>/dev/null || continue
    echo "$(date +%H:%M:%S) drive $x: -> $top (Android does not let Wine open Z:'s root)"
    return 0
  done
}

prefix_busy() { # a process of this prefix is running
  for p in /proc/[0-9]*; do
    [ "${p#/proc/}" = "$$" ] && continue
    tr '\0' '\n' 2>/dev/null < "$p/environ" | grep -qxF "WINEPREFIX=$COMPAT/pfx" && return 0
  done
  return 1
}

chmod_dirs_writable() { # dir: makes real directories under dir writable without following symlinks
  local dir e
  dir=$1
  chmod u+rwx "$dir" 2>/dev/null
  for e in "$dir"/* "$dir"/.[!.]* "$dir"/..?*; do
    [ -L "$e" ] && continue
    [ -d "$e" ] && chmod_dirs_writable "$e"
  done
}

merge_user_dir() { # src dst src_root: merges real dir src into dst without overwriting newer files or dereferencing links
  local src dst src_root dst_real e name d target tmp
  src=$1
  dst=$2
  src_root=$3
  [ -r "$src" ] && [ -x "$src" ] || return 1
  dst_real=$(cd "$dst" && pwd -P) || return 1
  case "$dst_real" in
    "$src_root"|"$src_root"/*) return 1 ;;
  esac
  for e in "$src"/* "$src"/.[!.]* "$src"/..?*; do
    [ -e "$e" ] || [ -L "$e" ] || continue
    name=${e##*/}
    d=$dst/$name
    if [ -L "$e" ]; then
      if [ ! -e "$d" ] && [ ! -L "$d" ]; then
        target=$(readlink "$e") || return 1
        ln -s "$target" "$d" || return 1
      fi
    elif [ -d "$e" ]; then
      if [ -L "$d" ] && [ ! -e "$d" ]; then
        rm -f "$d" || return 1
      fi
      if [ ! -e "$d" ] && [ ! -L "$d" ]; then
        mkdir -p "$d" || return 1
      elif [ ! -d "$d" ]; then
        return 1
      fi
      merge_user_dir "$e" "$d" "$src_root" || return 1
    elif [ -f "$e" ]; then
      if [ -L "$d" ] && [ -e "$d" ]; then
        return 1
      elif [ -d "$d" ]; then
        return 1
      elif [ -f "$d" ] && [ ! -L "$d" ]; then
        cmp -s "$e" "$d" && continue
        [ "$e" -nt "$d" ] || continue
      fi
      tmp=$d.dd-merge.$$
      if cp -p "$e" "$tmp" && mv -f "$tmp" "$d"; then
        :
      else
        rm -f "$tmp"
        return 1
      fi
    fi
  done
  return 0
}

# This layer's Wine always uses the profile C:\users\xuser, Proton's is C:\users\steamuser: unify them so saves
# and settings are the same whichever tool runs the game. When both exist as real directories, merge xuser into
# steamuser without overwriting newer files, then replace xuser with a symlink to steamuser.
unify_user_profiles() {
  local u backup src_root
  u=$1/drive_c/users
  [ -d "$u" ] || return 0
  [ -L "$u/xuser" ] && [ ! -e "$u/xuser" ] && rm -f "$u/xuser"
  [ -L "$u/steamuser" ] && [ ! -e "$u/steamuser" ] && rm -f "$u/steamuser"
  if [ -d "$u/steamuser" ] && [ ! -L "$u/steamuser" ] && [ -d "$u/xuser" ] && [ ! -L "$u/xuser" ]; then
    if prefix_busy; then
      echo "$(date +%H:%M:%S) Wine running in this prefix; deferring xuser -> steamuser merge"
      return 0
    fi
    src_root=$(cd "$u/xuser" && pwd -P) || return 1
    if ! merge_user_dir "$u/xuser" "$u/steamuser" "$src_root"; then
      echo "$(date +%H:%M:%S) xuser -> steamuser merge failed; keeping xuser"
      return 1
    fi
    backup=$u/.xuser.dd-merged.$$
    mv "$u/xuser" "$backup" || return 1
    if ln -s steamuser "$u/xuser"; then
      if rm -rf "$backup" 2>/dev/null || { chmod_dirs_writable "$backup"; rm -rf "$backup"; }; then
        echo "$(date +%H:%M:%S) merged xuser into steamuser and linked xuser -> steamuser"
      else
        echo "$(date +%H:%M:%S) merged xuser into steamuser and linked xuser -> steamuser (leftover backup $backup)"
      fi
    else
      mv "$backup" "$u/xuser"
      echo "$(date +%H:%M:%S) failed to link xuser -> steamuser; restored xuser"
      return 1
    fi
  elif [ -d "$u/steamuser" ] && [ ! -e "$u/xuser" ] && [ ! -L "$u/xuser" ]; then
    ln -s steamuser "$u/xuser"
  elif [ -d "$u/xuser" ] && [ ! -L "$u/xuser" ] && [ ! -e "$u/steamuser" ] && [ ! -L "$u/steamuser" ]; then
    ln -s xuser "$u/steamuser"
  fi
}

prepare_prefix() { setup_prefix 9> "$COMPAT/.droiddeck-bionic-lock"; }

setup_prefix() {
  flock 9 || echo "$(date +%H:%M:%S) prefix lock not available"
  P=$COMPAT/pfx
  drive_z "$P"
  unify_user_profiles "$P"
  if [ -f "$P/.droiddeck-bionic" ] && [ "$(cat "$P/.droiddeck-bionic")" = "$VERSION" ] && \
     [ "$(cat "$COMPAT/version" 2>/dev/null)" = "$VERSION" ]; then return 0; fi
  rm -f "$P/.droiddeck-bionic"
  SETUP_FAILED=
  if ! echo "$VERSION" > "$COMPAT/version"; then
    echo "$(date +%H:%M:%S) prefix version not written; the next launch tries again"
    return 0
  fi
  [ -e "$COMPAT/tracked_files" ] || true > "$COMPAT/tracked_files" || SETUP_FAILED=1
  if [ ! -f "$P/system.reg" ] || [ -e "$COMPAT/.droiddeck-bionic-template" ]; then
    echo "$(date +%H:%M:%S) new prefix from the layer's template"
    copy_template || SETUP_FAILED=1
  fi
  W=$P/drive_c/windows
  mkdir -p "$W/system32" "$W/syswow64" "$P/dosdevices" || SETUP_FAILED=1
  echo "$(date +%H:%M:%S) linking builtins"
  link_dir "$F/lib/wine/aarch64-windows" "$W/system32" "$(inf_drops FakeDlls)"
  link_dir "$F/lib/wine/i386-windows" "$W/syswow64" "$(inf_drops FakeDllsWow64)"
  for c in dxvk vkd3d-proton; do
    link_dir "$F/lib/wine/$c/aarch64-windows" "$W/system32"
    link_dir "$F/lib/wine/$c/i386-windows" "$W/syswow64"
  done
  unify_user_profiles "$P"
  [ -e "$P/dosdevices/c:" ] || ln -s ../drive_c "$P/dosdevices/c:" || SETUP_FAILED=1
  [ -e "$P/dosdevices/z:" ] || ln -s / "$P/dosdevices/z:" || SETUP_FAILED=1
  wine_ regedit /S "$(winpath "$TOOL/bionic/desktop.reg")" 9>&- || SETUP_FAILED=1
  wineserver_ -w 9>&-
  if [ -n "$SETUP_FAILED" ]; then
    echo "$(date +%H:%M:%S) prefix setup incomplete; the next launch tries again"
    return 0
  fi
  echo "$VERSION" > "$P/.droiddeck-bionic"
  echo "$(date +%H:%M:%S) prefix ready"
}

process_id() { # ID = number, name, start time and environment address (an exec moves it) of process $1, empty once it
  # ended (a zombie too); starts no program
  local s
  ID=
  read -r s 2>/dev/null < "/proc/$1/stat" || return
  set -- "${s%) *})" ${s##*) }
  case "$2" in [ZXx]) return ;; esac
  [ -n "${21}" ] && ID="$1 ${21} ${49}"
}

# The program programs_left found last. A search starts tr and grep per process, on the game's cores, and runs again only
# once this program ended, started another in its place or changed its name (Wine's services start under their loader's).
LEFT=
programs_left() { # a program of this prefix is still running, apart from Wine's own services and this script's helpers
  if [ -n "$LEFT" ]; then
    process_id "${LEFT%% *}"
    [ "$ID" = "$LEFT" ] && return 0
    LEFT=
  fi
  for p in /proc/[0-9]*; do
    q=${p#/proc/}
    [ -O "$p" ] || continue
    [ "$q" = "$$" ] || [ "$q" = "${GT:-x}" ] && continue
    process_id "$q" # before the name is checked: a service that takes its name in between must not be kept
    c=; read -r c < "$p/comm" 2>/dev/null
    case "$c" in
      ""|wineserver|services.exe|winedevice.exe|plugplay.exe|explorer.exe|svchost.exe|rpcss.exe|conhost.exe|start.exe|\
      winemenubuilder|wineboot.exe|tabtip.exe) continue ;;
    esac
    tr '\0' '\n' 2>/dev/null < "$p/environ" | grep -qx "WINEPREFIX=$COMPAT/pfx" && LEFT=$ID && return 0
  done
  return 1
}

stop_wine() { # wineserver -k, then whatever of this prefix is left (e.g. a game's crash reporter)
  wineserver_ -k 2>/dev/null
  sleep 1
  for p in /proc/[0-9]*; do
    tr '\0' '\n' 2>/dev/null < "$p/environ" | grep -qx "WINEPREFIX=$COMPAT/pfx" || continue
    [ "${p#/proc/}" = "$$" ] && continue
    echo "$(date +%H:%M:%S) left over: ${p#/proc/} $(cat "$p/comm" 2>/dev/null)"
    kill -9 "${p#/proc/}" 2>/dev/null
  done
}

# A FEX from DroidDeck's components runs here only as an Android build (its unix libraries link Android's libc).
# Missing or glibc unix libraries (an older app put its glibc FEX here): put the tool's own FEX back.
fex_ok=1
for f in aarch64-unix/libwow64fex.so aarch64-unix/libarm64ecfex.so; do
  if [ ! -f "$F/lib/wine/$f" ] || grep -q "ld-linux-aarch64" "$F/lib/wine/$f"; then fex_ok=0; fi
done
if [ $fex_ok = 0 ]; then
  for f in aarch64-unix/libwow64fex.so aarch64-unix/libarm64ecfex.so aarch64-windows/libwow64fex.dll aarch64-windows/libarm64ecfex.dll; do
    [ -f "$PACK/fex/$f" ] || continue
    cmp -s "$PACK/fex/$f" "$F/lib/wine/$f" || { cat "$PACK/fex/$f" > "$F/lib/wine/$f" && echo "$(date +%H:%M:%S) restored the tool's FEX $f"; }
  done
fi
echo "fex build: $(grep -a -o -m1 'FEX-[0-9][0-9.]*[0-9A-Za-z.+-]*' "$F/lib/wine/aarch64-windows/libarm64ecfex.dll" | head -1)"

if [ "$verb" != runinprefix ] && prefix_busy; then
  echo "$(date +%H:%M:%S) Wine left running in this prefix; stopping it"
  stop_wine
fi
prefix_busy || rm -f "$NTSYNC_SHM".v*

# Steam's running client, as a game's steam_api checks it: Proton names its steam.exe (the prefix's first program,
# alive while the game runs), which this tool does not start. Here the first program is the one Steam started, so a
# launcher that starts the game and quits (EU4's dowser.exe) left a game that reported "Steam not detected". The
# PID is the one this tool's own prefixes carry.
steam_pid() {
  R=$COMPAT/pfx/user.reg
  [ -f "$R" ] || return 0
  awk '/^\[/ { on = index($0, "[Software\\\\Valve\\\\Steam\\\\ActiveProcess]") == 1 }
    on && /^"PID"=dword:/ && $0 != "\"PID\"=dword:0000fffe" { found = 1 } END { exit !found }' "$R" || return 0
  awk '/^\[/ { on = index($0, "[Software\\\\Valve\\\\Steam\\\\ActiveProcess]") == 1 }
    on && /^"PID"=dword:/ { print "\"PID\"=dword:0000fffe"; next } { print }' "$R" > "$R.dd-new.$$" && mv -f "$R.dd-new.$$" "$R" &&
    echo "$(date +%H:%M:%S) Steam's process ID in the registry set to this tool's"
}
prefix_busy || steam_pid

# Links into a tool that is gone (an older DroidDeck-Bionic, a deleted DroidDeck-Proton) or to a file it no longer has.
# Wine's update cannot write over them, so drivers (network, controller) and other files stay missing. Drop them and
# clear both stamps: prepare_prefix relinks this tool's files and Wine's update puts its own back.
dead=0
for d in system32 syswow64 system32/drivers Fonts; do
  for f in "$COMPAT/pfx/drive_c/windows/$d"/*; do
    [ -L "$f" ] && [ ! -e "$f" ] && rm -f "$f" && dead=$((dead + 1))
  done
done
if [ $dead -gt 0 ]; then
  rm -f "$COMPAT/pfx/.update-timestamp" "$COMPAT/pfx/.droiddeck-bionic"
  echo "$(date +%H:%M:%S) removed $dead dead link(s) from the prefix; relinking and Wine's update follow"
fi

prepare_prefix
program_drive

# FEX keeps translated code per program in the prefix and reuses it with whatever FEX runs the prefix next: its cache
# folders tell host CPUs and code settings apart, not FEX builds. Code cached by another FEX build (DroidDeck-Proton's,
# or a different FEX picked in the Components tab) made this FEX crash in Steam's install-script step, and Wine then
# looped on the crash, so Steam never started the game. Each FEX build therefore keeps its cache in a folder of its own,
# and folders of other builds this tool used are removed. A stamp written when the game ended did not work: the session
# kills this script, so the stamp was never current and every launch threw the cache away.
fexid=$(cat "$F/lib/wine/aarch64-windows/libarm64ecfex.dll" "$F/lib/wine/aarch64-windows/libwow64fex.dll" \
  "$F/lib/wine/aarch64-unix/libarm64ecfex.so" "$F/lib/wine/aarch64-unix/libwow64fex.so" 2>/dev/null | md5sum | cut -c1-16)
[ "$FEX_DISKCACHEANONCACHING" = 0 ] && fexid=$fexid-files
rm -f "$COMPAT/pfx/.droiddeck-fex-cache"
if [ -z "${FEX_DISKCACHEPATH:-}" ]; then
  for u in "$COMPAT/pfx/drive_c/users"/*; do
    [ "$verb" = runinprefix ] || [ -L "$u" ] && continue
    for c in "$u/AppData/Local/fex-emu/DiskCache-"*; do
      [ -d "$c" ] && [ "${c##*/}" != "DiskCache-$fexid" ] && rm -rf "$c" && echo "$(date +%H:%M:%S) FEX code cache ${c##*/} of ${u##*/} removed (another FEX build)"
    done
  done
  export FEX_DISKCACHEPATH="C:\\users\\steamuser\\AppData\\Local\\fex-emu\\DiskCache-$fexid\\"
fi

# Steam's Windows client files in the prefix, the ones Proton copies from Steam's legacycompat folder: a game's
# steam_api loads C:\Program Files (x86)\Steam\steamclient64.dll, and a prefix this tool made has none.
SC=$ROOTFS/root/.local/share/Steam/legacycompat
D="$COMPAT/pfx/drive_c/Program Files (x86)/Steam"
if [ -d "$SC" ]; then
  mkdir -p "$D"
  for c in steamclient.dll:steamclient.dll steamclient64.dll:steamclient64.dll GameOverlayRenderer64.dll:GameOverlayRenderer64.dll \
           SteamService.exe:steam.exe Steam.dll:Steam.dll; do
    s=$SC/${c%%:*}; d=$D/${c#*:}
    [ -f "$s" ] || continue
    [ -f "$d" ] && [ ! "$s" -nt "$d" ] && continue
    cp "$s" "$d.new" && mv -f "$d.new" "$d" && touch -r "$s" "$d" && echo "$(date +%H:%M:%S) Steam client file ${c#*:}"
  done
fi

# DXVK and VKD3D-Proton: the prefix uses this tool's files, where DroidDeck puts its component choices. Another Proton
# that ran this prefix left its own copies, which link_dir keeps as native DLLs. A name the tool's DXVK does not ship
# (d3d10.dll, d3d10_1.dll) goes back to Wine's own.
for a in aarch64-windows:system32 i386-windows:syswow64; do
  arch=${a%%:*}; W=$COMPAT/pfx/drive_c/windows/${a#*:}
  [ -d "$W" ] || continue
  for n in d3d8 d3d9 d3d10 d3d10_1 d3d10core d3d11 dxgi d3d12 d3d12core; do
    s=$F/lib/wine/dxvk/$arch/$n.dll
    [ -f "$s" ] || s=$F/lib/wine/vkd3d-proton/$arch/$n.dll
    [ -f "$s" ] || s=$F/lib/wine/$arch/$n.dll
    [ -f "$s" ] || continue
    t=$W/$n.dll
    [ -L "$t" ] && [ "$(readlink "$t")" = "$s" ] && continue
    rm -f "$t" && ln -s "$s" "$t" && echo "$(date +%H:%M:%S) ${a#*:}/$n.dll -> ${s#$F/lib/wine/}"
  done
done

# D7VK (Direct3D 7 and older on Vulkan) for 32-bit games when PROTON_USE_D7VK is set and not 0, as DroidDeck-Proton:
# its ddraw.dll in syswow64 with Wine's own beside it as ddraw_.dll. Switched off, Wine's link goes back. Only the
# links in the prefix are removed, never the files they point to.
S=$COMPAT/pfx/drive_c/windows/syswow64
if [ -n "${PROTON_USE_D7VK:-}" ] && [ "$PROTON_USE_D7VK" != 0 ] && [ -f "$PACK/d7vk/ddraw.dll" ]; then
  rm -f "$S/ddraw.dll" "$S/ddraw_.dll"
  ln -s "$PACK/d7vk/ddraw.dll" "$S/ddraw.dll" && ln -s "$F/lib/wine/i386-windows/ddraw.dll" "$S/ddraw_.dll"
  export WINEDLLOVERRIDES="$WINEDLLOVERRIDES;ddraw=n,b"
  echo "$(date +%H:%M:%S) D7VK on (32-bit ddraw)"
elif [ -L "$S/ddraw_.dll" ] || [ -e "$S/ddraw_.dll" ]; then
  rm -f "$S/ddraw.dll" "$S/ddraw_.dll"
  ln -s "$F/lib/wine/i386-windows/ddraw.dll" "$S/ddraw.dll"
  echo "$(date +%H:%M:%S) D7VK off: Wine's ddraw again"
fi

# dd-directcontroller: games read the controller through dd-directcontroller's XInput DLLs (bionic/dd-directcontroller),
# which answer from the pad state kept in each ring file instead of the queue of HID reports Wine's xinput reads (a
# game that reads slower than the pad reports kept moving after the stick was let go). With or without Steam: in a
# Steam session the DLLs read Steam's virtual pads, so the Steam Input layout stays. When the tool carries them, its
# DirectInput DLLs (dinput, dinput8: controllers only, everything else is Wine's) go in too. They go into the prefix
# as copies, never through the links to this tool's builtins, with renamed copies of Wine's own DLLs beside them
# (dd-directcontroller-wine-*.dll) for rumble and pass-through. The mode file next to the controller folder
# (DD_DIRECTCONTROLLER_CONTROL, '1' direct / '0' Wine's path) is read by the DLLs while the game runs, so DroidDeck can
# switch it live; it starts as DD_DIRECTCONTROLLER says (0 = Wine's path). DD_DIRECTCONTROLLER=off puts Wine's links
# back, DD_DIRECTCONTROLLER_DINPUT=0 only Wine's DirectInput. DD_DIRECTCONTROLLER_MEASURE=1 in a game's environment has
# the DLLs log the input lag of both paths.
DDC=$TOOL/bionic/dd-directcontroller
ddc_names="xinput1_1 xinput1_2 xinput1_3 xinput1_4 xinput9_1_0 xinputuap"
ddc_di_names="dinput dinput8"
ddc_put() { # src dst: dst becomes a copy of src, swapped in only once the copy is complete; a link there is replaced
  # by the rename, so the file it names stays as it was, and a failed copy leaves dst as it was
  [ ! -L "$2" ] && cmp -s "$1" "$2" && return 0
  rm -f "$2.ddc-new" && cp "$1" "$2.ddc-new" && mv -f "$2.ddc-new" "$2" && return 0
  rm -f "$2.ddc-new"
  return 1
}
ddc_ours() { [ -f "$1" ] && [ ! -L "$1" ] && grep -qF "dd-directcontroller" "$1"; }
# ddc_install <names> <copy of Wine's: "wine-dll:copy-name ..."> - our DLLs for each name into system32 / syswow64;
# fails if any copy failed (the caller then puts Wine's links back)
ddc_install() {
  ddc_failed=0
  for a in arm64x:system32:aarch64-windows i386:syswow64:i386-windows; do
    src=$DDC/${a%%:*}; rest=${a#*:}; dir=$DDCW/${rest%%:*}; wine=$F/lib/wine/${rest#*:}
    [ -d "$dir" ] || continue
    for n in $1; do
      t=$dir/$n.dll
      # a native DLL that is neither Wine's nor ours (a game's own or a tool's) stays, as link_dir keeps it
      if [ -f "$t" ] && [ ! -L "$t" ] && ! is_builtin "$t" && ! ddc_ours "$t"; then
        echo "$(date +%H:%M:%S) dd-directcontroller: kept ${dir##*/}/$n.dll (not Wine's)"
        continue
      fi
      ddc_put "$src/$n.dll" "$t" || ddc_failed=1
    done
    for c in $2; do ddc_put "$wine/${c%%:*}" "$dir/${c#*:}" || ddc_failed=1; done
  done
  return $ddc_failed
}
# ddc_remove <names> <copy names> - Wine's links back where our DLLs are; prints how many
ddc_remove() {
  back=0
  for a in system32:aarch64-windows syswow64:i386-windows; do
    dir=$DDCW/${a%%:*}; wine=$F/lib/wine/${a#*:}
    for n in $1; do
      # ours, or gone
      if ddc_ours "$dir/$n.dll" || { [ -d "$dir" ] && [ ! -e "$dir/$n.dll" ] && [ ! -L "$dir/$n.dll" ]; }; then
        rm -f "$dir/$n.dll" && ln -s "$wine/$n.dll" "$dir/$n.dll" && back=$((back + 1))
      fi
    done
    for c in $2; do rm -f "$dir/$c"; done
  done
  echo $back
}
DDCW=$COMPAT/pfx/drive_c/windows
ddc_di=0
ddc_wdi="dd-directcontroller-wine-dinput.dll dd-directcontroller-wine-dinput8.dll"
ddc_on=0
if [ "${DD_DIRECTCONTROLLER:-1}" != off ] && [ -d "$DDC/arm64x" ] && [ -d "$DDC/i386" ]; then
  if ddc_install "$ddc_names" "xinput1_4.dll:dd-directcontroller-wine-xinput.dll"; then
    ddc_on=1
  else
    ddc_remove "$ddc_names" dd-directcontroller-wine-xinput.dll >/dev/null
    echo "$(date +%H:%M:%S) dd-directcontroller: a copy failed (storage full?): Wine's xinput kept"
  fi
fi
if [ $ddc_on = 1 ]; then
  export WINEDLLOVERRIDES="$WINEDLLOVERRIDES;xinput1_1,xinput1_2,xinput1_3,xinput1_4,xinput9_1_0,xinputuap=n,b"
  if [ "${DD_DIRECTCONTROLLER_DINPUT:-1}" != 0 ] && [ -f "$DDC/arm64x/dinput8.dll" ] && [ -f "$DDC/i386/dinput8.dll" ]; then
    if ddc_install "$ddc_di_names" "dinput.dll:dd-directcontroller-wine-dinput.dll dinput8.dll:dd-directcontroller-wine-dinput8.dll"; then
      export WINEDLLOVERRIDES="$WINEDLLOVERRIDES;dinput,dinput8=n,b"
      ddc_di=1
    else
      ddc_remove "$ddc_di_names" "$ddc_wdi" >/dev/null
      echo "$(date +%H:%M:%S) dd-directcontroller: a DirectInput copy failed (storage full?): Wine's DirectInput kept"
    fi
  else
    [ "$(ddc_remove "$ddc_di_names" "$ddc_wdi")" -gt 0 ] && echo "$(date +%H:%M:%S) dd-directcontroller: Wine's DirectInput again"
  fi
  ddc_mode=1 ddc_name=direct
  [ "${DD_DIRECTCONTROLLER:-1}" = 0 ] && ddc_mode=0 ddc_name=pass-through
  if [ -n "${FAKE_EVDEV_DIR:-}" ] && echo "$ddc_mode" > "${FAKE_EVDEV_DIR%/*}/dd-directcontroller.mode"; then
    export DD_DIRECTCONTROLLER_CONTROL="${FAKE_EVDEV_DIR%/*}/dd-directcontroller.mode"
  else
    ddc_name="direct (no mode file)"
  fi
  ddc_what=XInput
  [ $ddc_di = 1 ] && ddc_what="XInput + DirectInput"
  ddc_measure=
  [ "${DD_DIRECTCONTROLLER_MEASURE:-}" = 1 ] && ddc_measure=", measuring"
  echo "$(date +%H:%M:%S) dd-directcontroller on: $ddc_what (starts $ddc_name$ddc_measure)"
else
  back=$(( $(ddc_remove "$ddc_names" dd-directcontroller-wine-xinput.dll) + $(ddc_remove "$ddc_di_names" "$ddc_wdi") ))
  [ $back -gt 0 ] && echo "$(date +%H:%M:%S) dd-directcontroller off: Wine's xinput again"
fi
# dd-directcontroller end

if [ "$verb" = runinprefix ]; then
  wine_ "$EXE" "$@"
  exit $?
fi

name=${EXE##*/}; name=${name##*\\}
comm=$(echo "$name" | cut -c1-15)
game_pids() { # processes of this prefix with the game's name (two prefixes can run programs with the same name)
  for p in $(grep -lFx "$comm" /proc/[0-9]*/comm 2>/dev/null); do
    p=${p%/comm}
    tr '\0' '\n' 2>/dev/null < "$p/environ" | grep -qxF "WINEPREFIX=$COMPAT/pfx" && echo "${p#/proc/}"
  done
}
# The game's windows go straight to gamescope's X server, as with DroidDeck-Proton (no Wine desktop): the game
# sees gamescope's real modes and refresh rate, and gamescope manages its windows.
wine_ "$EXE" "$@" &
WP=$!
# Steam's overlay library marks a game's windows with the app ID Steam tracks (STEAM_GAME); that library is
# glibc-only, so this prefix's windows (WM_CLASS = the Windows program name) are tagged from outside, or gamescope
# never shows them.
GT=
if [ "${SteamAppId:-0}" != 0 ]; then
  XD=${DISPLAY#*:}; XD=${XD%%.*}
  "$LINKER" "$PACK/bin/gstag" "${XD:-0}" "$SteamAppId" .exe 86400 > "$COMPAT/gstag.log" 2>&1 &
  GT=$!
fi
trap 'echo "$(date +%H:%M:%S) stopped by Steam"; [ -n "$GT" ] && kill $GT 2>/dev/null; stop_wine; exit 0' TERM INT HUP
n=0
while [ $n -lt 90 ] && [ -z "$(game_pids)" ]; do
  # A program that ended before it was seen (Steam's install-script step takes about a second) leaves nothing
  # to wait for; a launcher that left a game running is still waited for as before.
  if [ $n -ge 2 ] && ! kill -0 $WP 2>/dev/null && ! programs_left; then break; fi
  sleep 1; n=$((n + 1))
done
echo "$(date +%H:%M:%S) game process $(game_pids | tr '\n' ' ')after ${n}s"
# The program Steam started counts while it runs: a program that names its main thread (Chromium-based games call
# it CrBrowserMain) changes its process name, which Wine copies, and is then no longer found by name. A launcher
# that started the game and ended leaves the game as another program of this prefix, so the wait goes on while any
# program of the prefix runs, apart from Wine's own services (Proton waits for the prefix's programs the same way).
while [ -n "$(game_pids)" ] || kill -0 $WP 2>/dev/null || programs_left; do sleep 2; done
echo "$(date +%H:%M:%S) game exited"
[ -n "$GT" ] && kill $GT 2>/dev/null
stop_wine
wait $WP
rc=$?
echo "$(date +%H:%M:%S) done (exit $rc)"
exit $rc
