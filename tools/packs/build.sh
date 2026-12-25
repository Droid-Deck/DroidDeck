#!/usr/bin/env bash
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
out=${1:?usage: build.sh <out-dir>}
mkdir -p "$out"
out=$(cd "$out" && pwd)
linuxfs="$repo/app/src/main/assets/linuxfs/usr/local/lib"
# shellcheck source=tracking/release.env
source "$here/tracking/release.env"
# shellcheck source=webrtc/release.env
source "$here/webrtc/release.env"
# shellcheck source=butler/release.env
source "$here/butler/release.env"
# shellcheck source=zstd/release.env
source "$here/zstd/release.env"
# shellcheck source=machlator/release.env
source "$here/machlator/release.env"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

fetch() {
    bash "$here/fetch-verified.sh" "$@"
}

zstd_version() { "$1" -V 2>/dev/null | sed -n 's/.* v\([0-9][0-9.]*\),.*/\1/p'; }
zstd=$(command -v zstd || true)
if [ -z "$zstd" ] || [ "$(zstd_version "$zstd")" != "$ZSTD_VERSION" ]; then
    zstd="${DROIDDECK_PACK_CACHE:-"$HOME/.cache/droiddeck-pack-inputs"}/zstd-$ZSTD_VERSION/zstd"
    if [ ! -x "$zstd" ] || [ "$(zstd_version "$zstd")" != "$ZSTD_VERSION" ]; then
        fetch "https://github.com/facebook/zstd/releases/download/v$ZSTD_VERSION/zstd-$ZSTD_VERSION.tar.gz" \
            "$ZSTD_SHA256" "$work/zstd.tar.gz"
        tar -xzf "$work/zstd.tar.gz" -C "$work"
        make -s -C "$work/zstd-$ZSTD_VERSION" -j"$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)" zstd-release >/dev/null
        mkdir -p "$(dirname "$zstd")"
        install -m755 "$work/zstd-$ZSTD_VERSION/programs/zstd" "$zstd.part.$$"
        mv -f "$zstd.part.$$" "$zstd"
    fi
fi
[ "$(zstd_version "$zstd")" = "$ZSTD_VERSION" ] || { echo "packs need zstd $ZSTD_VERSION, $zstd is not it" >&2; exit 1; }

pack() {
    local name=$1 src=$2
    shift 2
    for required in "$@"; do
        [ -f "$src/$required" ] || { echo "$name pack: $src/$required is missing" >&2; exit 1; }
    done
    python3 -I - "$src" "$work/$name.tar" <<'EOF'
import os, sys, tarfile
src, dest = sys.argv[1], sys.argv[2]
files = []
for base, dirs, names in os.walk(src):
    dirs.sort()
    for name in names:
        path = os.path.join(base, name)
        if os.path.islink(path) or not os.path.isfile(path):
            sys.exit(f"{path}: only regular files can be packed")
        files.append(os.path.relpath(path, src))
with tarfile.open(dest, "w", format=tarfile.USTAR_FORMAT) as tar:
    for rel in sorted(files):
        path = os.path.join(src, rel)
        info = tar.gettarinfo(path, arcname=rel)
        info.mtime, info.uid, info.gid, info.uname, info.gname = 0, 0, 0, "", ""
        info.mode = 0o755 if os.stat(path).st_mode & 0o111 else 0o644
        with open(path, "rb") as f:
            tar.addfile(info, f)
EOF
    "$zstd" -q -19 -f "$work/$name.tar" -o "$out/$name.tar.zst"
    echo "$name $(sha256 "$out/$name.tar.zst") $(wc -c < "$out/$name.tar.zst" | tr -d ' ')"
}

mkdir "$work/tracking"
fetch "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task" \
    fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1 "$work/tracking/hand_landmarker.task"
fetch "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task" \
    59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a "$work/tracking/pose_landmarker_lite.task"
cp "$here/tracking/hand_landmarker_lite.task" "$work/tracking/"
[ "$(sha256 "$work/tracking/hand_landmarker_lite.task")" = 173c0f47ecee7e935bd4a1e93aa580756b4180c1307c07d709313e82c28672c8 ] || {
    echo "checksum mismatch for hand_landmarker_lite.task" >&2; exit 1; }
opencv_path="org/opencv/opencv/${OPENCV_VERSION}/opencv-${OPENCV_VERSION}.aar"
fetch "https://repo.maven.apache.org/maven2/$opencv_path" "$OPENCV_AAR_SHA256" "$work/opencv.aar" \
    "https://maven-central.storage-download.googleapis.com/maven2/$opencv_path"
fetch "https://dl.google.com/dl/android/maven2/com/google/mediapipe/tasks-core/${MEDIAPIPE_VERSION}/tasks-core-${MEDIAPIPE_VERSION}.aar" \
    "$MEDIAPIPE_AAR_SHA256" "$work/tasks-core.aar"
unzip -q -j "$work/opencv.aar" jni/arm64-v8a/libopencv_java4.so -d "$work/tracking"
unzip -q -j "$work/tasks-core.aar" jni/arm64-v8a/libmediapipe_tasks_jni.so -d "$work/tracking"
chmod 0644 "$work/tracking"/*

mkdir "$work/proot"
install -m755 "$repo/app/src/main/jniLibs/arm64-v8a/libproot.so" "$repo/app/src/main/jniLibs/arm64-v8a/libproot-loader.so" "$work/proot/"
pack proot "$work/proot" libproot.so libproot-loader.so
pack directaudio "$repo/app/src/main/assets/directaudio" \
    linux-wine11/version.txt linux-wine11-systhread/version.txt
pack tracking "$work/tracking" hand_landmarker.task hand_landmarker_lite.task pose_landmarker_lite.task \
    libopencv_java4.so libmediapipe_tasks_jni.so
pack xbox "$linuxfs/droiddeck-xbox" version xodus-cli xodus-service
pack comet "$linuxfs/droiddeck-comet" version comet
pack powervr "$repo/app/src/main/assets/hybris" runtime.tzst version.txt
[ ! -f "$linuxfs/droiddeck-ubisoft/droiddeck-upc.exe" ] || pack ubisoft "$linuxfs/droiddeck-ubisoft" droiddeck-upc.exe
[ ! -f "$linuxfs/droiddeck-rockstar/Launcher64.exe" ] || pack rockstar "$linuxfs/droiddeck-rockstar" Launcher32.exe Launcher64.exe
[ ! -f "$linuxfs/droiddeck-dirt/ws2_32.dll" ] || pack dirt "$linuxfs/droiddeck-dirt" ws2_32.dll
upscale=(_nvngx.dll amd_fidelityfx_dx12.dll amd_fidelityfx_loader_dx12.dll amd_fidelityfx_upscaler_dx12.dll
         amd_fidelityfx_upscaler_vk.dll amd_fidelityfx_vk.dll ffx_fsr2_api_x64.dll ffx_fsr3upscaler_x64.dll
         libxess.dll nvapi64.dll nvngx.dll nvngx_dlss.dll)
[ ! -f "$linuxfs/droiddeck-upscale/bridges/x86_64-windows/nvngx.dll" ] || pack upscale "$linuxfs/droiddeck-upscale" \
    "${upscale[@]/#/bridges/x86_64-windows/}" "${upscale[@]/#/bridges/aarch64-windows/}"
[ ! -f "$linuxfs/droiddeck-epic/EpicGamesLauncher.exe" ] || pack epic "$linuxfs/droiddeck-epic" EpicGamesLauncher.exe

mkdir "$work/butler"
fetch "https://broth.itch.zone/butler/linux-arm64/${BUTLER_VERSION}/archive/default" \
    "$BUTLER_ZIP_SHA256" "$work/butler.zip"
unzip -q -j "$work/butler.zip" butler 7z.so libc7zip.so -d "$work/butler"
printf '%s\n' "$BUTLER_VERSION" > "$work/butler/version"
pack butler "$work/butler" version butler 7z.so libc7zip.so

mkdir "$work/machlator"
fetch "https://github.com/$MACHLATOR_REPO/releases/download/$MACHLATOR_VERSION/machlator-linux-arm64.tar.gz" \
    "$MACHLATOR_SHA256" "$work/machlator.tar.gz"
tar -xzf "$work/machlator.tar.gz" -C "$work/machlator" --strip-components=1 machlator/machlator machlator/version \
    machlator/lib
pack machlator "$work/machlator" version machlator

mkdir "$work/syncthing"
install -m755 "$repo/app/src/main/jniLibs/arm64-v8a/libsyncthingnative.so" "$work/syncthing/"
pack syncthing "$work/syncthing" libsyncthingnative.so

mkdir "$work/webrtc"
webrtc_path="io/github/webrtc-sdk/android/${WEBRTC_VERSION}/android-${WEBRTC_VERSION}.aar"
fetch "https://repo.maven.apache.org/maven2/$webrtc_path" "$WEBRTC_AAR_SHA256" "$work/webrtc.aar" \
    "https://maven-central.storage-download.googleapis.com/maven2/$webrtc_path"
unzip -q -j "$work/webrtc.aar" jni/arm64-v8a/libjingle_peerconnection_so.so -d "$work/webrtc"
chmod 0644 "$work/webrtc/libjingle_peerconnection_so.so"
pack webrtc "$work/webrtc" libjingle_peerconnection_so.so

mkdir "$work/turnip"
cp "$repo/app/src/main/assets/graphics_driver/"*.tzst "$work/turnip/"
cp "$repo/app/build/prepared-assets/graphics_driver/"*.tzst "$work/turnip/"
chmod 0644 "$work/turnip/"*.tzst
pack turnip "$work/turnip" \
    adrenotools-turnip25.1.0.tzst adrenotools-turnip-sdk36.tzst \
    adrenotools-turnip25.1.0-quest1.tzst adrenotools-turnip26.3.0-a6xx.tzst adrenotools-turnip26.3.0-quest2.tzst

mkdir "$work/mali-xwayland"
python3 -I - "$repo" "$work/mali-xwayland" <<'EOF'
import importlib.util, os, shutil, sys
from pathlib import Path
repo, dest = Path(sys.argv[1]), Path(sys.argv[2])
spec = importlib.util.spec_from_file_location('mali_assets', repo / 'tools/mali-xwayland/assets.py')
mali = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mali)
pin = mali.read_release(repo)
files = mali.assets(repo, pin, os.getenv('DROIDDECK_MALI_XWAYLAND_ARCHIVE'), materialize=True)
for source, asset in files.items():
    rel = asset.removeprefix('assets/')
    target = dest / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)
    target.chmod(0o755 if rel.startswith('linuxfs/') else 0o644)
EOF
pack mali-xwayland "$work/mali-xwayland" \
    linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/libgallium-26.0.8.so \
    linuxfs/usr/local/libexec/droiddeck-panvk-x11/Xwayland

pack desktop-removal "$repo/app/src/main/assets/desktop-removal" \
    lxqt-r1.tsv.gzip kde-remove.tsv.gzip kde-keep.txt.gzip emulators-keep.txt.gzip versions.txt sources.json

pack vr "$linuxfs/droiddeck-vr" \
    droiddeck/bin/linuxarm64/driver_droiddeck.so layer/libVkLayer_droiddeck_vr.so

mkdir "$work/ime"
python3 -I - "$repo/app/src/main/assets/linuxfs" "$work/ime" <<'EOF'
import json, shutil, sys
from pathlib import Path
src, dest = Path(sys.argv[1]), Path(sys.argv[2])
manifest_rel = 'usr/local/share/droiddeck/ime-files.json'
manifest = src / manifest_rel
data = json.loads(manifest.read_text())
entries = {manifest_rel: '644'}
for rel, meta in data['files'].items():
    entries[rel] = meta.get('mode', '644')
for rel, mode_str in entries.items():
    source = src / rel
    if not source.is_file():
        sys.exit(f"ime pack: {source} is missing")
    target = dest / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)
    mode = int(mode_str, 8)
    target.chmod(0o755 if (mode & 0o111) else 0o644)
EOF
pack ime "$work/ime" usr/local/share/droiddeck/ime-files.json usr/local/lib/droiddeck-ime/ibus-engine-pinyin
