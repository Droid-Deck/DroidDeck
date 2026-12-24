#!/usr/bin/env bash
# CI component build; this does not change the APK or an installed Proton depot.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
series=$root/tools/dxvk/patches
if [ "${2:-}" = vulkan11 ]; then
  series=$series/vulkan11
  DXVK_REVISION=$(cat "$series/release")
  DXVK_PATCHES=
elif [ -n "${2:-}" ]; then
  . "$2"
else
  DXVK_REVISION=$(cat "$series/release")
  DXVK_PATCHES=
fi
mkdir -p "${1:?output directory required}"
out=$(cd "$1" && pwd)
# Refuse to mix a pinned build with prior DLLs or an incomplete previous build.
# Include dotfiles in the check and leave all existing contents untouched.
shopt -s nullglob dotglob
existing=("$out"/*)
if ((${#existing[@]})); then
  printf '%s\n' 'output directory must be empty; use a fresh build directory' >&2
  exit 1
fi
shopt -u nullglob dotglob
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git init -q "$work/source"
git -C "$work/source" fetch --depth=1 https://github.com/doitsujin/dxvk.git "$DXVK_REVISION"
git -C "$work/source" checkout -q --detach FETCH_HEAD
case $DXVK_REVISION in
  *[!0-9a-f]*) ;;
  *) test "$(git -C "$work/source" rev-parse HEAD)" = "$DXVK_REVISION" ;;
esac
git -C "$work/source" submodule update --init --recursive --depth=1
SOURCE_DATE_EPOCH=$(git -C "$work/source" log -1 --format=%ct)
export SOURCE_DATE_EPOCH
bash "$root/tools/components/apply-series.sh" "$series" "$work/source" $DXVK_PATCHES
if [ "${2:-}" != vulkan11 ]; then
  python3 "$root/tools/dxvk/check_present_sync.py" "$work/source/src/dxvk/dxvk_presenter.cpp"
  python3 "$root/tools/dxvk/check_hud_storage_format.py" "$work/source/src/dxvk/hud/shaders/hud_frame_time_eval.comp"
  python3 "$root/tools/dxvk/check_d3d9_single_sample.py" "$work/source"
fi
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
