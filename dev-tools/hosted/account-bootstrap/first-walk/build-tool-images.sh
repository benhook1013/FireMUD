#!/usr/bin/env bash
# Build the two images only the install tool uses: the Game Session migration driver and the writer
# of Account's signing key. Without a base image, the Dockerfiles' pinned published base is used.
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || ! "$1" =~ ^[0-9a-f]{40}$ ]]; then
  echo "usage: $0 <40-character-lowercase-commit-sha> [base-image]" >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
source "$ROOT_DIR/dev-tools/validation/heavy-job-runner.sh"
firemud_maybe_queue_heavy_job bash "$ROOT_DIR/dev-tools/hosted/account-bootstrap/first-walk/build-tool-images.sh" "$@"
IMAGE_TAG="$1"
BUILD_ARGS=(--label "net.firedevops.firemud.play.source=$IMAGE_TAG")
if [[ $# -eq 2 ]]; then
  BUILD_ARGS+=(--build-arg "BASE_IMAGE=$2")
fi

bash "$ROOT_DIR/dev-tools/validation/run-gradle-with-dependency-recovery.sh" \
  --runner "$ROOT_DIR/dev-tools/validation/run-locked-gradle.sh" -- \
  --no-configuration-cache --max-workers=2 \
  '-Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8' \
  -PincludeLoadTesting=false \
  :game-session-service:gameSessionMigrationDriverDist :account-jwt-materializer:installDist --console=plain

for name in game-session-migration-driver account-jwt-materializer; do
  docker build "${BUILD_ARGS[@]}" \
    --file "$ROOT_DIR/k8s/$name/Dockerfile" \
    --tag "firemud-$name:${IMAGE_TAG}" \
    "$ROOT_DIR"
done
