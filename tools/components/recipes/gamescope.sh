#!/usr/bin/env bash
set -euo pipefail
D=app/src/main/assets/linuxfs
W=app/build/gamescope-work
rm -rf "$W"
mkdir -p "$W/tools" "$D"
cp -R tools/gamescope "$W/tools/gamescope"
# Arch Linux ARM packages only exist for aarch64; other hosts run the build under emulation.
docker run --rm --platform linux/arm64 -v "$PWD/$W:/work" -w /work \
  menci/archlinuxarm:base-devel@sha256:98c3a92619baebd4e0fffc3c63813aad1f6f2224cd7d4adbf62cef567d318598 \
  bash -c "status=0; bash tools/gamescope/build-in-arch.sh || status=\$?; chown -R $(id -u):$(id -g) /work; exit \$status"
python3 tools/components/gamescope_bundle.py "$W/gamescope.tzst" --extract "$D"
cp "$W/gamescope.tzst" app/build/gamescope.tzst
rm -rf "$W"
