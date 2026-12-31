#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 || ! "$1" =~ ^[0-9a-f]{40}$ ]]; then
  echo "usage: $0 <40-character-lowercase-commit-sha>" >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT_DIR/dev-tools/validation/heavy-job-runner.sh"
firemud_maybe_queue_heavy_job bash "$ROOT_DIR/dev-tools/build-local-smoke-images.sh" "$@"
IMAGE_TAG="$1"
source "$ROOT_DIR/dev-tools/validation/source-images.sh"
firemud_begin_images "$ROOT_DIR" "$IMAGE_TAG"
BASE_IMAGE="ghcr.io/benhook1013/firemud-base:${IMAGE_TAG}"
SERVICES=(
  account-service
  automation-scripting-service
  entity-management-service
  game-design-service
  game-logic-service
  game-session-service
  logging-admin-service
  social-groups-service
  spring-cloud-gateway
  tcp-proxy-service
  world-management-service
)

bash "$ROOT_DIR/dev-tools/build-compose-service-jars.sh"
firemud_check_image_source

docker build \
  --file "$ROOT_DIR/docker/base.Dockerfile" \
  --tag "$BASE_IMAGE" \
  "$ROOT_DIR"

for service in "${SERVICES[@]}"; do
  firemud_stage_image "ghcr.io/benhook1013/${service}:${IMAGE_TAG}" \
    --build-context "repo_root=$ROOT_DIR" \
    --build-arg "BASE_IMAGE=$BASE_IMAGE" \
    --file "$ROOT_DIR/services/$service/Dockerfile" \
    "$ROOT_DIR/services/$service/build/libs"
done

if [[ "${FIREMUD_BUILD_INSTALL_TOOL_IMAGES:-false}" == true ]]; then
  source "$ROOT_DIR/dev-tools/hosted/account-bootstrap/first-walk/build-tool-images.sh"
  firemud_stage_install_tools "$ROOT_DIR" "$IMAGE_TAG" "$BASE_IMAGE"
fi
firemud_publish_images
