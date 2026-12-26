#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ROOT_ENV_FILE="$ROOT_DIR/.env"
DOCKER_ENV_FILE="$ROOT_DIR/docker/.env"
ROOT_ENV_BACKUP=""
DOCKER_ENV_BACKUP=""

cleanup() {
  if [[ -n "$ROOT_ENV_BACKUP" && -f "$ROOT_ENV_BACKUP" ]]; then
    mv "$ROOT_ENV_BACKUP" "$ROOT_ENV_FILE"
  else
    rm -f "$ROOT_ENV_FILE"
  fi
  if [[ -n "$DOCKER_ENV_BACKUP" && -f "$DOCKER_ENV_BACKUP" ]]; then
    mv "$DOCKER_ENV_BACKUP" "$DOCKER_ENV_FILE"
  else
    rm -f "$DOCKER_ENV_FILE"
  fi
}
trap cleanup EXIT

if [[ -f "$ROOT_ENV_FILE" ]]; then
  ROOT_ENV_BACKUP="$(mktemp)"
  cp "$ROOT_ENV_FILE" "$ROOT_ENV_BACKUP"
fi
if [[ -f "$DOCKER_ENV_FILE" ]]; then
  DOCKER_ENV_BACKUP="$(mktemp)"
  cp "$DOCKER_ENV_FILE" "$DOCKER_ENV_BACKUP"
fi

cat >"$ROOT_ENV_FILE" <<'EOF'
FIREMUD_AUTH_JWT_SECRET=existing-jwt-secret
EOF

bash "$ROOT_DIR/dev-tools/ensure-local-compose-env.sh" >/dev/null

grep -q '^FIREMUD_AUTH_JWT_SECRET=existing-jwt-secret$' "$ROOT_ENV_FILE"
grep -q '^FIREMUD_REDIS_COORD_HOST=redis-coord$' "$ROOT_ENV_FILE"
grep -q '^FIREMUD_REDIS_CACHE_HOST=redis-cache$' "$ROOT_ENV_FILE"
grep -q '^FIREMUD_AUTH_JWT_SECRET=existing-jwt-secret$' "$DOCKER_ENV_FILE"
grep -q '^FIREMUD_REDIS_COORD_HOST=redis-coord$' "$DOCKER_ENV_FILE"
grep -q '^FIREMUD_REDIS_CACHE_HOST=redis-cache$' "$DOCKER_ENV_FILE"
grep -q "ENSURE_ENV_SCRIPT=\"\\\$ROOT_DIR/dev-tools/ensure-local-compose-env.sh\"" \
  "$ROOT_DIR/dev-tools/verify-fresh-bootstrap.sh"
grep -q "bash \"\\\$ENSURE_ENV_SCRIPT\"" "$ROOT_DIR/dev-tools/verify-fresh-bootstrap.sh"
grep -q "ENSURE_ENV_SCRIPT=\"\\\$ROOT_DIR/dev-tools/ensure-local-compose-env.sh\"" \
  "$ROOT_DIR/dev-tools/verify-restart-state.sh"
grep -q "bash \"\\\$ENSURE_ENV_SCRIPT\"" "$ROOT_DIR/dev-tools/verify-restart-state.sh"

echo "ensure local compose env contract checks passed"
