#!/usr/bin/env bash
# Builds a Java-less NativeActivity APK that asks the vendor dspservice for a FastRPC fd and probes it.
# Usage: build.sh <out.apk>; then: adb install -r out.apk; adb shell am start -n dev.probe.npu/android.app.NativeActivity
# Results go to logcat, tag NPUPROBE.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out=${1:?out.apk}
bt=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
work=$(mktemp -d "$HOME/.cache/npu-probe-build.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/lib/arm64-v8a"
clang=$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin)/aarch64-linux-android34-clang
"$clang" -shared -fPIC "$here/probe.c" -o "$work/lib/arm64-v8a/libnpuprobe.so" -llog -landroid -lbinder_ndk -ldl
"$bt/aapt2" link -o "$work/base.apk" --manifest "$here/AndroidManifest.xml" -I "$ANDROID_HOME/platforms/android-34/android.jar"
(cd "$work" && zip -q -u base.apk lib/arm64-v8a/libnpuprobe.so)
"$bt/zipalign" -f 4 "$work/base.apk" "$work/aligned.apk"
"$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey --out "$out" "$work/aligned.apk"
