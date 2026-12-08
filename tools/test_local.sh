#!/usr/bin/env bash
# Runs tools/tests on Linux, elsewhere in the build image. Arguments are discover options (-p 'test_x*.py'), or
# module names (tools.tests.test_x ...) to run just those.
set -euo pipefail
repo_root=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_root"
if [[ $# -gt 0 && $1 == tools.tests.* ]]; then
    tests=(python3 -m unittest "$@")
else
    tests=(python3 -m unittest discover -s tools/tests "$@")
fi
if [[ $(uname -s) == Linux ]]; then
    exec "${tests[@]}"
fi
mount=$repo_root
case $(uname -s) in
    # Git Bash rewrites /src and the volume spec into Windows paths unless told not to.
    MINGW*|MSYS*|CYGWIN*) export MSYS_NO_PATHCONV=1; mount=$(pwd -W) ;;
esac
. "${repo_root}/tools/docker_platform.sh"
image=${DROIDDECK_BUILD_IMAGE}
python3 tools/docker_preflight.py "$image"
exec docker run --rm --platform "${DROIDDECK_DOCKER_PLATFORM}" --user "$(id -u):$(id -g)" \
    -v "$mount:/src:ro" -w /src "$image" "${tests[@]}"
