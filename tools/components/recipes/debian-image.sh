#!/usr/bin/env bash
set -euo pipefail
. tools/linuxfs/debian-image.env
for attempt in 1 2 3 4 5; do
  if docker pull --platform linux/amd64 "$DEBIAN_IMAGE"; then
    exit 0
  fi
  [ "$attempt" -lt 5 ] || { echo "::error::could not pull pinned Debian image $DEBIAN_IMAGE after $attempt attempts"; exit 1; }
  echo "Debian image pull attempt $attempt failed; retrying in $((attempt * 30)) s"
  sleep $((attempt * 30))
done
