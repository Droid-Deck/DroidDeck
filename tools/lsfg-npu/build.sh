#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
. "$here/release.env"
out=$1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 -o "$work/source.tar.gz" \
  "https://github.com/$LSFG_NPU_REPO/archive/$LSFG_NPU_COMMIT.tar.gz"
echo "$LSFG_NPU_SOURCE_SHA256  $work/source.tar.gz" | sha256sum -c - >/dev/null
mkdir "$work/source"
tar -xzf "$work/source.tar.gz" --strip-components=1 -C "$work/source"
CLANG=clang++-18 bash "$work/source/build_dsp.sh" "$work/out"
echo "$LSFG_NPU_LIBRARY_SHA256  $work/out/libthorflow_skel.so" | sha256sum -c - >/dev/null || {
  echo "lsfg-npu: the library is not the pinned one" >&2
  exit 1
}
install -Dm644 "$work/out/libthorflow_skel.so" "$out/libthorflow_skel.so"
