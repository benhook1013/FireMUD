#!/usr/bin/env bash
# Build the migration driver the installed Smoke proof runs. Without a base image,
# the Dockerfile's pinned published base is used.
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || ! "$1" =~ ^[0-9a-f]{40}$ ]]; then
  echo "usage: $0 <40-character-lowercase-commit-sha> [base-image]" >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
source "$ROOT_DIR/dev-tools/validation/heavy-job-runner.sh"
firemud_maybe_queue_heavy_job bash "$ROOT_DIR/dev-tools/hosted/account-bootstrap/installed-smoke/build-migration-driver-image.sh" "$@"
IMAGE_TAG="$1"
BASE_ARGS=()
if [[ $# -eq 2 ]]; then
  BASE_ARGS=(--build-arg "BASE_IMAGE=$2")
fi

bash "$ROOT_DIR/dev-tools/validation/run-gradle-with-dependency-recovery.sh" \
  --runner "$ROOT_DIR/dev-tools/validation/run-locked-gradle.sh" -- \
  --no-configuration-cache --max-workers=2 \
  '-Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8' \
  -PincludeLoadTesting=false :game-session-service:gameSessionMigrationDriverDist --console=plain

docker build "${BASE_ARGS[@]}" \
  --file "$ROOT_DIR/k8s/game-session-migration-driver/Dockerfile" \
  --tag "firemud-game-session-migration-driver:${IMAGE_TAG}" \
  "$ROOT_DIR"
