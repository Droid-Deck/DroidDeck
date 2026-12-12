#!/usr/bin/env bash
set -euo pipefail
src=${1:?FEX source directory}
release=${2:?FEX release, e.g. FEX-2612.1 or 2612}
release=${release#FEX-}
release=${release%%[.-]*}
dir=$(cd "$(dirname "$0")" && pwd)
for p in "$dir"/*.patch; do
  upstream=$(sed -n 's/^Fixed-upstream: FEX-\([0-9]\{4\}\)$/\1/p' "$p")
  if [ -n "$upstream" ] && [ "$release" -ge "$upstream" ]; then
    echo "$(basename "$p"): already in FEX-$upstream, skipped for FEX-$release"
    continue
  fi
  echo "FEX patch: $(basename "$p")"
  patch -d "$src" -Np1 --no-backup-if-mismatch < "$p"
done
for p in "$dir"/rpmalloc/*.patch; do
  echo "FEX rpmalloc patch: $(basename "$p")"
  patch -d "$src/External/rpmalloc" -Np1 --no-backup-if-mismatch < "$p"
done
