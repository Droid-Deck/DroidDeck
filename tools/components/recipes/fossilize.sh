#!/usr/bin/env bash
set -euo pipefail
export NDK="${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:-$ANDROID_NDK_ROOT}}"
bash tools/fossilize/build.sh app/src/main/assets/linuxfs app/src/main/jniLibs/arm64-v8a
