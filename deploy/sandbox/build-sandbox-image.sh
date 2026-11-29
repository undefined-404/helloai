#!/bin/sh
# Build the executor sandbox image for GT-8 plan A: python:3.12 without git.
#
# Source lives in the repo (deploy/sandbox/). The image archive produced by
# --save is a transfer artifact and belongs in deploy/images/ (git-ignored).
#
# Prerequisite: python:3.12 must already be loaded on this host
# (deploy/images/05-python-3.12.tar.gz). The build is fully offline.
#
# Usage:
#   sh build-sandbox-image.sh           # build only
#   sh build-sandbox-image.sh --save    # build + docker save to ../images/
#
# Overrides:
#   SANDBOX_IMAGE        target tag   (default helloai/sandbox-python:3.12-nogit)
#   SANDBOX_BASE_IMAGE   base tag     (default python:3.12)
set -e
cd "$(dirname "$0")"

IMAGE="${SANDBOX_IMAGE:-helloai/sandbox-python:3.12-nogit}"
BASE="${SANDBOX_BASE_IMAGE:-python:3.12}"

if ! docker image inspect "$BASE" >/dev/null 2>&1; then
    echo "ERROR: base image $BASE not found." >&2
    echo "       Load deploy/images/05-python-3.12.tar.gz first." >&2
    exit 1
fi

echo "==> building $IMAGE from $BASE"
docker build -t "$IMAGE" -f Dockerfile.python-nogit .

if [ "$1" = "--save" ]; then
    out_dir="../images"
    [ -d "$out_dir" ] || out_dir="."
    out="$out_dir/11-sandbox-python-3.12-nogit.tar.gz"
    echo "==> saving $out"
    docker save "$IMAGE" | gzip -1 > "$out"
fi

echo "==> verifying git is absent"
docker run --rm "$IMAGE" sh -lc \
    'command -v git >/dev/null 2>&1 && echo GIT_STILL_PRESENT || echo GIT_REMOVED'