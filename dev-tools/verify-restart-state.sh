#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILES=(
  -f "$ROOT_DIR/docker/docker-compose.yml"
  -f "$ROOT_DIR/docker/docker-compose.override.yml"
  -f "$ROOT_DIR/docker/docker-compose.grpc-mtls.override.yml"
  -f "$ROOT_DIR/docker/docker-compose.pre-v1-login.override.yml"
)
TCP_SMOKE_SCRIPT="$ROOT_DIR/services/tcp-proxy-service/telnet-login-look-smoke.sh"
WS_SMOKE_SCRIPT="$ROOT_DIR/services/game-session-service/websocket-login-look-smoke.sh"
HEALTH_SCRIPT="$ROOT_DIR/dev-tools/verify-compose-health.sh"
BUILD_JARS_SCRIPT="$ROOT_DIR/dev-tools/build-compose-service-jars.sh"
ENSURE_CERTS_SCRIPT="$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh"
ENSURE_ENV_SCRIPT="$ROOT_DIR/dev-tools/ensure-local-compose-env.sh"
# shellcheck disable=SC1091 # The repository root is resolved at runtime.
source "$ROOT_DIR/dev-tools/smoke/run-owned-compose.sh"
# shellcheck source=dev-tools/smoke/pre-v1-signer-fixtures.sh
source "$ROOT_DIR/dev-tools/smoke/pre-v1-signer-fixtures.sh"
export FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=false
export FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH=/app/run-owned-initial-admission-capability.json
unset FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_HOST_PATH

export TERM="${TERM:-dumb}"
export COMPOSE_PROGRESS="${COMPOSE_PROGRESS:-plain}"

SMOKE_MUTATION_EXTENSION="${SMOKE_MUTATION_EXTENSION:-false}"
case "$SMOKE_MUTATION_EXTENSION" in
  false|0)
    export SMOKE_MUTATION_EXTENSION=false
    ;;
  true|1)
    echo "SMOKE_MUTATION_EXTENSION is not supported by the two-transport wrapper: independent transport identities/state are not proven; run each transport smoke separately." >&2
    exit 1
    ;;
  *)
    echo "SMOKE_MUTATION_EXTENSION must be boolean true/false (or 1/0); refusing to run." >&2
    exit 1
    ;;
esac

initialize_run_owned_compose_proof "$@"
install_run_owned_compose_proof_traps stop_run_owned_pre_v1_compose_project

echo "Restart-state proof: preserve local compose volumes, restart the stack, then run WebSocket/Telnet LOGIN -> PLAY -> LOOK baseline proofs."
echo "Local volumes are preserved during restart; default final proof cleanup disposes the run-owned deployment."

require_run_owned_compose_project
# Once ownership is proven, fixture validation failures must also clean up.
FIREMUD_SMOKE_PROOF_CLAIMED=true
export FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls"
bash "$ENSURE_ENV_SCRIPT"
bash "$ENSURE_CERTS_SCRIPT" --compose-mtls "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" reuse-only
ensure_run_owned_initial_admission_capability "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" reuse-only
# Preserve the original process receipt. A restart with retained PostgreSQL
# must let the native observer detect a missing or changed Redis generation.
reuse_pre_v1_signer_fixtures "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT"
configure_run_owned_websocket_client "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" reuse-only
bash "$BUILD_JARS_SCRIPT"
docker compose "${COMPOSE_FILES[@]}" up -d --build
docker compose "${COMPOSE_FILES[@]}" restart

bash "$HEALTH_SCRIPT" "${COMPOSE_FILES[@]}"
# Both transport legs are baseline-only; mutation parity requires independent
# transport identities/state and is rejected by this wrapper above.
FIREMUD_SMOKE_LOCK_FD="$FIREMUD_SMOKE_LOCK_FD" \
  FIREMUD_SMOKE_LOCK_PROJECT_KEY="$FIREMUD_SMOKE_LOCK_PROJECT_KEY" bash "$WS_SMOKE_SCRIPT"
bash "$TCP_SMOKE_SCRIPT"
