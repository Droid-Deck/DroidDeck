#!/usr/bin/env bash
set -euo pipefail
test -f external/MaliBridge/scripts/build-client-linux.sh
patch_file="$PWD/tools/components/patches/malibridge-null-device-diagnostics.patch"
if git -C external/MaliBridge apply --reverse --check "$patch_file" >/dev/null 2>&1; then
    echo "MaliBridge diagnostics patch already applied"
else
    git -C external/MaliBridge apply "$patch_file"
fi
bash external/MaliBridge/scripts/build-client-linux.sh app/src/main/assets/linuxfs aarch64-linux-gnu-gcc
