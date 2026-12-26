#!/usr/bin/env bash
# The installed LOGIN, PLAY and LOOK proof has no Logging and Admin workload, so prove here that
# its image starts and becomes ready against the Compose Postgres and Redis.
set -euo pipefail

if [[ $# -ne 1 || -z "$1" ]]; then
  echo "usage: $0 <local-image-tag>" >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export SMOKE_IMAGE_TAG="$1"
# Only the image already loaded under this tag is under test.
export SMOKE_IMAGE_PULL_POLICY=never
SERVICE=logging-admin-service

created_env=false
if [[ ! -e "$ROOT_DIR/.env" ]]; then
  cp "$ROOT_DIR/.env.sample" "$ROOT_DIR/.env"
  created_env=true
fi

compose() {
  docker compose --project-name "firemud-logging-admin-start-$$" --env-file "$ROOT_DIR/.env" \
    -f "$ROOT_DIR/docker/docker-compose.yml" \
    -f "$ROOT_DIR/docker/docker-compose.override.yml" \
    -f "$ROOT_DIR/docker/docker-compose.smoke-images.override.yml" "$@"
}

cleanup() {
  local status=$?
  trap - EXIT
  if ((status != 0)); then
    compose logs --no-color --tail 200 "$SERVICE" >&2 || true
  fi
  compose down --volumes --timeout 10 || status=1
  if [[ "$created_env" == true ]]; then
    rm -f -- "$ROOT_DIR/.env"
  fi
  exit "$status"
}
trap cleanup EXIT

bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh"
compose up --detach --wait --wait-timeout 180 "$SERVICE"
echo "The $SERVICE image started and became ready."
