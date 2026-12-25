#!/usr/bin/env bash
# Builds DXVK 1.10.3 with the vulkan11 series into an empty directory.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
series=$root/tools/dxvk/patches/vulkan11
mkdir -p "${1:?output directory required}"
out=$(cd "$1" && pwd)
if [ -n "$(ls -A "$out")" ]; then
  echo 'output directory must be empty; use a fresh build directory' >&2
  exit 1
fi
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git init -q "$work/source"
git -C "$work/source" fetch --depth=1 https://github.com/doitsujin/dxvk.git "$(cat "$series/release")"
git -C "$work/source" checkout -q --detach FETCH_HEAD
git -C "$work/source" submodule update --init --recursive --depth=1
# The linker writes this date into the DLLs, so the same sources give the same files.
SOURCE_DATE_EPOCH=$(git -C "$work/source" log -1 --format=%ct)
export SOURCE_DATE_EPOCH
bash "$root/tools/components/apply-series.sh" "$series" "$work/source"
for arch in 32 64; do
  meson setup "$work/build$arch" "$work/source" --cross-file "$work/source/build-win$arch.txt" \
    --buildtype release --prefix "$out" --bindir "x$arch" --libdir "x$arch" -Db_ndebug=if-release --strip
  meson compile -C "$work/build$arch" -j 4
  meson install -C "$work/build$arch"
done
cp "$work/source/LICENSE" "$out/LICENSE"
git -C "$work/source" rev-parse HEAD > "$out/source-commit"
git -C "$work/source" submodule status --recursive > "$out/submodules.txt"
git -C "$work/source" diff > "$out/downstream.patch"
tar --exclude-vcs --zstd -cf "$out/source.tar.zst" -C "$work/source" .
(cd "$out" && find x32 x64 -name '*.dll' -type f -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
