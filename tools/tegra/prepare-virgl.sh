#!/usr/bin/env bash
set -euo pipefail

jni_dir=$1
licenses=$2
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

# Termux's build uses Android EGL/GLES without a DRM render node.
package=virglrenderer-android_1.3.0-1_aarch64.deb
base=https://packages.termux.dev/apt/termux-main/pool/main/v/virglrenderer-android
cloudflare_base=https://packages-cf.termux.dev/apt/termux-main/pool/main/v/virglrenderer-android
mirror_base=https://mirrors.qlu.edu.cn/termux/apt/termux-main/pool/main/v/virglrenderer-android
digest=f1a7297bc0edf701b2955fcc9ba679707e092e1b78d9f1d620ba9e4567aa0c5b
if ! curl -fsSL --retry 2 --retry-all-errors --connect-timeout 20 -o "$scratch/virgl.deb" "$base/$package"; then
    echo "Primary Termux endpoint failed; retrying the official Cloudflare endpoint." >&2
    if ! curl -fsSL --retry 2 --retry-all-errors --connect-timeout 20 -o "$scratch/virgl.deb" "$cloudflare_base/$package"; then
        echo "Cloudflare endpoint failed; retrying the QLU Termux mirror." >&2
        curl -fsSL --retry 2 --retry-all-errors --connect-timeout 20 -o "$scratch/virgl.deb" "$mirror_base/$package"
    fi
fi
printf '%s  %s\n' "$digest" "$scratch/virgl.deb" | sha256sum -c -
dpkg-deb -x "$scratch/virgl.deb" "$scratch"
prefix="$scratch/data/data/com.termux/files/usr"
lib="$prefix/opt/virglrenderer-android/lib"
server=libdroiddeck_tegra_vtest.so
renderer=libdroiddeck_tegra_virgl.so
epoxy=libdroiddeck_tegra_epoxy.so

# Keep this server and its dependencies separate from the Venus component in the APK.
install -m755 "$prefix/bin/virgl_test_server_android" "$scratch/$server"
install -m755 "$lib/libvirglrenderer.so" "$scratch/$renderer"
install -m755 "$lib/libepoxy.so" "$scratch/$epoxy"
patchelf --page-size 16384 --remove-rpath --replace-needed libvirglrenderer.so "$renderer" \
    --replace-needed libepoxy.so "$epoxy" "$scratch/$server"
patchelf --page-size 16384 --remove-rpath --set-soname "$renderer" \
    --replace-needed libepoxy.so "$epoxy" "$scratch/$renderer"
patchelf --page-size 16384 --remove-rpath --set-soname "$epoxy" "$scratch/$epoxy"
mkdir -p "$jni_dir" "$licenses"
install -m755 "$scratch/$server" "$scratch/$renderer" "$scratch/$epoxy" "$jni_dir/"
install -m644 "$prefix/share/doc/virglrenderer-android"/COPYING-* "$licenses/"
