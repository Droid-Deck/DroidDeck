#!/usr/bin/env bash
set -euo pipefail
dir=$(cd "${1:?patch series directory}" && pwd)
src=${2:?source directory}
shift 2
if [ $# -eq 0 ]; then
  set -- "$dir"/*.patch
else
  names=("$@")
  set --
  for n in "${names[@]}"; do set -- "$@" "$dir/$n"; done
fi
for p in "$@"; do
  echo "patch: $(basename "$p")"
  patch -d "$src" -Np1 --no-backup-if-mismatch < "$p"
done
