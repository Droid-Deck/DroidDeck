#!/usr/bin/env bash
# The NPU library for tools/build_local.sh: build.sh in the local build image, with the compiler release.env names.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
. "$repo/tools/docker_platform.sh" --prepare
mkdir -p "$repo/app/build/prepared-assets/lsfg-npu"
docker run --rm --platform "$DROIDDECK_DOCKER_PLATFORM" -v "$repo:/src" -w /src "$DROIDDECK_BUILD_IMAGE" bash -lc '
    set -euo pipefail
    trap "chown -R '"$(id -u):$(id -g)"' app/build/prepared-assets/lsfg-npu 2>/dev/null || true" EXIT
    apt-get update -qq
    apt-get install -y -qq curl ca-certificates clang-18 lld-18 >/dev/null
    bash tools/lsfg-npu/build.sh app/build/prepared-assets/lsfg-npu
  '
