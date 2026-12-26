#!/usr/bin/env bash
set -euo pipefail
repo_root=$1
source_dir=$2
: "${NDK:=${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}}"
: "${NDK:?set NDK to the Android NDK root}"
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo 'Unsupported NDK host' >&2; exit 1 ;;
esac
toolchain="$NDK/toolchains/llvm/prebuilt/$host/bin"
patch -d "$source_dir" -p1 < "$repo_root/tools/directaudio/microphone-toggle.patch"
# a restored game hands the relay back the ring an earlier one made for it (tools/snapshot/ddsnap.c)
patch -d "$source_dir" -p1 < "$repo_root/tools/directaudio/relay-resume.patch"
patch -d "$source_dir" -p1 < "$repo_root/tools/directaudio/output-pause.patch"
patch -d "$source_dir" -p1 < "$repo_root/tools/directaudio/android-8.patch"
patch -d "$source_dir" -p1 < "$repo_root/tools/directaudio/output-path.patch"
"$toolchain/aarch64-linux-android26-clang" -O2 -D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -Werror=unguarded-availability -Wl,-z,max-page-size=16384 \
  -I"$repo_root/tools/directaudio" "$source_dir/directaudio-relay.c" -o "$repo_root/app/src/main/jniLibs/arm64-v8a/libdirectaudiorelay.so" \
  -laaudio -llog -pthread
"$toolchain/llvm-strip" --strip-unneeded "$repo_root/app/src/main/jniLibs/arm64-v8a/libdirectaudiorelay.so"
