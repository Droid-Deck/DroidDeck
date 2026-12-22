#!/usr/bin/env bash
set -euo pipefail
. tools/linuxfs/debian-image.env
digest=${DEBIAN_IMAGE##*@}
local_image=droiddeck-debian:${digest#sha256:}
sources=("$DEBIAN_IMAGE" "mirror.gcr.io/library/debian@$digest" "docker.io/library/debian@$digest")
for attempt in 1 2 3; do
  for source in "${sources[@]}"; do
    if docker pull --platform linux/amd64 "$source"; then
      docker tag "$source" "$local_image"
      exit 0
    fi
    echo "::warning::could not pull $source (attempt $attempt)"
  done
  [ "$attempt" -lt 3 ] || { echo "::error::could not pull the pinned Debian image $digest from ${sources[*]}"; exit 1; }
  sleep $((attempt * 30))
done
