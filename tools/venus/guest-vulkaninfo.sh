#!/usr/bin/env bash
# Run with DroidDeck's debugging tools enabled and a session running the vtest server.
set -euo pipefail
exec python3 "$(dirname "$0")/../droiddeckctl" native -- /usr/bin/env \
    "DROIDDECK_MALI_COMPAT=${1:-1}" VN_DEBUG=vtest \
    "VK_ICD_FILENAMES=/data/user/0/${DROIDDECK_PACKAGE:-com.droiddeck.launcher}/files/venus/virtio_icd.json" \
    "VTEST_SOCKET_NAME=/data/user/0/${DROIDDECK_PACKAGE:-com.droiddeck.launcher}/files/venus/vtest.sock" vulkaninfo
