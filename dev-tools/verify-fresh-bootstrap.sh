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
HELD_ADMISSION_QUALIFICATION_SCRIPT="$ROOT_DIR/dev-tools/smoke/held-admission-qualification.sh"
BUILD_JARS_SCRIPT="$ROOT_DIR/dev-tools/build-compose-service-jars.sh"
ENSURE_CERTS_SCRIPT="$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh"
ENSURE_ENV_SCRIPT="$ROOT_DIR/dev-tools/ensure-local-compose-env.sh"
# shellcheck disable=SC1091 # The repository root is resolved at runtime.
source "$ROOT_DIR/dev-tools/smoke/run-owned-compose.sh"
# shellcheck source=dev-tools/smoke/held-admission-qualification.sh
source "$HELD_ADMISSION_QUALIFICATION_SCRIPT"
# shellcheck source=dev-tools/smoke/pre-v1-signer-fixtures.sh
source "$ROOT_DIR/dev-tools/smoke/pre-v1-signer-fixtures.sh"
export FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=false
export FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH=/app/run-owned-initial-admission-capability.json
unset FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_HOST_PATH

# Prefer noninteractive compose output for AI/automation callers. PTY-backed runs
# under Docker Desktop/WSL can hang in compose teardown even when the same command
# completes immediately in plain mode.
export TERM="${TERM:-dumb}"
export COMPOSE_PROGRESS="${COMPOSE_PROGRESS:-plain}"
FIREMUD_SMOKE_SERIAL_BUILD="${FIREMUD_SMOKE_SERIAL_BUILD:-1}"
FIREMUD_SMOKE_NO_CACHE_SERVICES="${FIREMUD_SMOKE_NO_CACHE_SERVICES:-}"
FIREMUD_SMOKE_COMPOSE_SERVICES="${FIREMUD_SMOKE_COMPOSE_SERVICES:-}"
FIREMUD_SMOKE_VALIDATE_ONLY="${FIREMUD_SMOKE_VALIDATE_ONLY:-0}"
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

FIREMUD_SMOKE_ADMISSION_QUALIFICATION="${FIREMUD_SMOKE_ADMISSION_QUALIFICATION:-baseline}"
case "$FIREMUD_SMOKE_ADMISSION_QUALIFICATION" in
  baseline|held)
    export FIREMUD_SMOKE_ADMISSION_QUALIFICATION
    ;;
  *)
    echo "FIREMUD_SMOKE_ADMISSION_QUALIFICATION must be baseline or held; refusing to run." >&2
    exit 1
    ;;
esac

initialize_run_owned_compose_proof "$@"
# Cleanup must parse the pre-v1 overlay even if fixture preparation failed.
install_run_owned_compose_proof_traps stop_run_owned_pre_v1_compose_project

bash "$ENSURE_ENV_SCRIPT"
COMPOSE_SERVICES=()
if [[ -n "$FIREMUD_SMOKE_COMPOSE_SERVICES" ]]; then
  while IFS= read -r service; do
    if [[ -n "$service" ]]; then
      COMPOSE_SERVICES+=("$service")
    fi
  done <<<"$FIREMUD_SMOKE_COMPOSE_SERVICES"
else
  if ! compose_services_output="$(FIREMUD_PRE_V1_SIGNER_FIXTURES=/tmp/firemud-pre-v1-config-only FIREMUD_PRE_V1_NAMESPACE_UID=config-only FIREMUD_PRE_V1_CLUSTER_UID=config-only FIREMUD_PRE_V1_CONFIG_MAP_UID=config-only FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT=/tmp/firemud-compose-grpc-mtls-config-only FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH=/tmp/firemud-compose-authored-world-source-config-only docker compose "${COMPOSE_FILES[@]}" config --services)"; then
    echo "Docker Compose service discovery failed." >&2
    exit 1
  fi
  while IFS= read -r service; do
    if [[ -n "$service" ]]; then
      COMPOSE_SERVICES+=("$service")
    fi
  done <<<"$compose_services_output"
fi
if ((${#COMPOSE_SERVICES[@]} == 0)); then
  echo "No Docker Compose services were discovered." >&2
  exit 1
fi

declare -A ALL_COMPOSE_SERVICES=()
for service in "${COMPOSE_SERVICES[@]}"; do
  ALL_COMPOSE_SERVICES["$service"]=1
done

declare -A NO_CACHE_SERVICES=()
if [[ -n "$FIREMUD_SMOKE_NO_CACHE_SERVICES" ]]; then
  for service in ${FIREMUD_SMOKE_NO_CACHE_SERVICES//,/ }; do
    if [[ -z "${ALL_COMPOSE_SERVICES[$service]:-}" ]]; then
      echo "Unknown service in FIREMUD_SMOKE_NO_CACHE_SERVICES: $service" >&2
      echo "Use Docker Compose service ids here, not Gradle module names. Example: 'gateway', not 'spring-cloud-gateway'." >&2
      echo "Known compose services: ${COMPOSE_SERVICES[*]}" >&2
      exit 1
    fi
    NO_CACHE_SERVICES["$service"]=1
  done
fi

if [[ "$FIREMUD_SMOKE_ADMISSION_QUALIFICATION" == "baseline" ]]; then
  echo "Fresh bootstrap proof: destroy this run-owned compose project's containers, networks, and named volumes, then rebuild and run WebSocket/Telnet LOGIN -> PLAY -> LOOK baseline proofs."
else
  echo "Fresh bootstrap proof: destroy this run-owned compose project's containers, networks, and named volumes, then rebuild and run held-admission edge checks plus the isolated backend LOGIN -> PLAY -> LOOK proof."
fi
echo "Reset removes all named volumes in the selected run-owned Compose configuration, including the signer volumes pre-v1-jwt-secret and pre-v1-jwks-projection"
if [[ -n "$FIREMUD_SMOKE_NO_CACHE_SERVICES" ]]; then
  echo "Forcing no-cache compose rebuild for: ${FIREMUD_SMOKE_NO_CACHE_SERVICES//,/ }"
fi

if [[ "$FIREMUD_SMOKE_VALIDATE_ONLY" == "1" ]]; then
  echo "Validation-only mode: compose service selector parsing succeeded."
  exit 0
fi

claim_run_owned_compose_project
FIREMUD_SMOKE_PROOF_CLAIMED=true
export FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls"
bash "$ENSURE_CERTS_SCRIPT" --compose-mtls "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT"
ensure_run_owned_initial_admission_capability "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" create-or-verify
prepare_pre_v1_signer_fixtures "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT"
configure_run_owned_websocket_client "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" create-or-verify
docker compose "${COMPOSE_FILES[@]}" down -v --remove-orphans
discard_run_owned_receipt_after_fresh_reset
bash "$BUILD_JARS_SCRIPT"
if [[ "$FIREMUD_SMOKE_SERIAL_BUILD" == "1" ]]; then
  for service in "${COMPOSE_SERVICES[@]}"; do
    if [[ -n "${NO_CACHE_SERVICES[$service]:-}" ]]; then
      docker compose "${COMPOSE_FILES[@]}" build --no-cache "$service"
    else
      docker compose "${COMPOSE_FILES[@]}" build "$service"
    fi
  done
else
  remaining_services=()
  for service in "${COMPOSE_SERVICES[@]}"; do
    if [[ -n "${NO_CACHE_SERVICES[$service]:-}" ]]; then
      docker compose "${COMPOSE_FILES[@]}" build --no-cache "$service"
    else
      remaining_services+=("$service")
    fi
  done
  export COMPOSE_PARALLEL_LIMIT="${COMPOSE_PARALLEL_LIMIT:-4}"
  if ((${#remaining_services[@]} > 0)); then
    docker compose "${COMPOSE_FILES[@]}" build "${remaining_services[@]}"
  fi
fi
issue_fresh_pre_v1_redis_owner_probe "${COMPOSE_FILES[@]}"
docker compose "${COMPOSE_FILES[@]}" up -d --remove-orphans

if [[ "$FIREMUD_SMOKE_ADMISSION_QUALIFICATION" == "baseline" ]]; then
  bash "$HEALTH_SCRIPT" "${COMPOSE_FILES[@]}"
  # Both transport legs are baseline-only; mutation parity requires independent
  # transport identities/state and is rejected by this wrapper above.
  FIREMUD_SMOKE_LOCK_FD="$FIREMUD_SMOKE_LOCK_FD" \
    FIREMUD_SMOKE_LOCK_PROJECT_KEY="$FIREMUD_SMOKE_LOCK_PROJECT_KEY" bash "$WS_SMOKE_SCRIPT"
  if [[ -n "${FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256:-}" ]]; then
    reset_run_owned_fixture_for_next_transport "${COMPOSE_FILES[@]}"
    issue_fresh_pre_v1_redis_owner_probe "${COMPOSE_FILES[@]}"
    docker compose "${COMPOSE_FILES[@]}" up -d --remove-orphans
    bash "$HEALTH_SCRIPT" "${COMPOSE_FILES[@]}"
  fi
  bash "$TCP_SMOKE_SCRIPT"
else
  echo "Smoke admission qualification: held (direct backend LOGIN -> PLAY -> LOOK plus Gateway/Telnet fail-closed proof)."
  run_held_admission_qualification "${COMPOSE_FILES[@]}"
  # This is the existing isolated backend positive proof. Public successful
  # admission remains a separate runtime obligation.
  bash "$WS_SMOKE_SCRIPT"
  echo "Held-admission smoke qualification passed; public successful admission remains unproved."
fi
