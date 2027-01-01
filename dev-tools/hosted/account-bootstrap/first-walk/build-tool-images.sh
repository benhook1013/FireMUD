#!/usr/bin/env bash
# Build the two images only the install tool uses: the Game Session migration driver and the writer
# of Account's signing key. Without a base image, the Dockerfiles' pinned published base is used.

# The combined build stages these alongside the service images for one final source check.
firemud_stage_install_tools() {
  local root=$1 commit=$2 name
  local -a args=()
  if [[ -n ${3:-} ]]; then
    args+=(--build-arg "BASE_IMAGE=$3")
  fi
  bash "$root/dev-tools/validation/run-gradle-with-dependency-recovery.sh" \
    --runner "$root/dev-tools/validation/run-locked-gradle.sh" -- \
    --no-configuration-cache --max-workers=2 \
    '-Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8' \
    -PincludeLoadTesting=false \
    :game-session-service:gameSessionMigrationDriverDist :account-jwt-materializer:installDist --console=plain

  for name in game-session-migration-driver account-jwt-materializer; do
    firemud_stage_image "firemud-$name:$commit" "${args[@]}" --file "$root/k8s/$name/Dockerfile" "$root"
  done
}

if [[ ${BASH_SOURCE[0]} != "$0" ]]; then
  return 0
fi

set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || ! "$1" =~ ^[0-9a-f]{40}$ ]]; then
  echo "usage: $0 <40-character-lowercase-commit-sha> [base-image]" >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
source "$ROOT_DIR/dev-tools/validation/heavy-job-runner.sh"
firemud_maybe_queue_heavy_job bash "$ROOT_DIR/dev-tools/hosted/account-bootstrap/first-walk/build-tool-images.sh" "$@"
IMAGE_TAG="$1"
source "$ROOT_DIR/dev-tools/validation/source-images.sh"
firemud_begin_images "$ROOT_DIR" "$IMAGE_TAG"
firemud_stage_install_tools "$ROOT_DIR" "$IMAGE_TAG" "${2:-}"
firemud_publish_images
