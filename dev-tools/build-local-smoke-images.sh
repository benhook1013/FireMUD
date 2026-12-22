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

docker build \
  --file "$ROOT_DIR/docker/base.Dockerfile" \
  --tag "$BASE_IMAGE" \
  "$ROOT_DIR"

for service in "${SERVICES[@]}"; do
  docker build \
    --build-context "repo_root=$ROOT_DIR" \
    --build-arg "BASE_IMAGE=$BASE_IMAGE" \
    --file "$ROOT_DIR/services/$service/Dockerfile" \
    --tag "ghcr.io/benhook1013/${service}:${IMAGE_TAG}" \
    "$ROOT_DIR/services/$service/build/libs"
done

if [[ "${FIREMUD_BUILD_MIGRATION_DRIVER:-false}" == true ]]; then
  bash "$ROOT_DIR/dev-tools/validation/run-gradle-with-dependency-recovery.sh" \
    --runner "$ROOT_DIR/dev-tools/validation/run-locked-gradle.sh" -- \
    --no-configuration-cache --max-workers=2 \
    '-Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8' \
    -PincludeLoadTesting=false :game-session-service:gameSessionMigrationDriverDist --console=plain

  docker build \
    --build-arg "BASE_IMAGE=$BASE_IMAGE" \
    --file "$ROOT_DIR/k8s/game-session-migration-driver/Dockerfile" \
    --tag "firemud-game-session-migration-driver:${IMAGE_TAG}" \
    "$ROOT_DIR"
fi
