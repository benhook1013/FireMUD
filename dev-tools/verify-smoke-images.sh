#!/usr/bin/env bash
set -euo pipefail

# Protected digest qualification uses the trusted workflow's entrypoint with
# the source commit's Compose files, local fixtures and transport probes.
SMOKE_TOOLS_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# The source-root override applies only to protected digest runs; tag-only
# smoke always uses its own checkout so it never stages files elsewhere.
ROOT_DIR="$SMOKE_TOOLS_ROOT"
if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
  ROOT_DIR="${FIREMUD_SMOKE_SOURCE_ROOT:-$SMOKE_TOOLS_ROOT}"
fi
DOCKER_DIR="$ROOT_DIR/docker"
ROOT_ENV_FILE="$ROOT_DIR/.env"
ROOT_ENV_SAMPLE="$ROOT_DIR/.env.sample"
DOCKER_ENV_FILE="$DOCKER_DIR/.env"
ROOT_ENV_BACKUP=""
COMPOSE_FILES=(
  -f "$DOCKER_DIR/docker-compose.yml"
  -f "$DOCKER_DIR/docker-compose.override.yml"
  -f "$DOCKER_DIR/docker-compose.smoke-images.override.yml"
)
COMPOSE_CONFIG_FILE=""
TCP_SMOKE_SCRIPT="$ROOT_DIR/services/tcp-proxy-service/telnet-login-look-smoke.sh"
WS_SMOKE_SCRIPT="$ROOT_DIR/services/game-session-service/websocket-login-look-smoke.sh"
HEALTH_CHECK_SCRIPT="$ROOT_DIR/dev-tools/verify-compose-health.sh"
HELD_ADMISSION_QUALIFICATION_SCRIPT="$SMOKE_TOOLS_ROOT/dev-tools/smoke/held-admission-qualification.sh"
ENSURE_CERTS_SCRIPT="$SMOKE_TOOLS_ROOT/dev-tools/certs/ensure-dev-certs.sh"
COMPOSE_UP_ARGS=(up -d --remove-orphans)
SMOKE_COMPOSE_UP_ATTEMPTS="${SMOKE_COMPOSE_UP_ATTEMPTS:-3}"
SMOKE_COMPOSE_UP_RETRY_DELAY_SECONDS="${SMOKE_COMPOSE_UP_RETRY_DELAY_SECONDS:-5}"
COMPOSE_START_ATTEMPTED=false
# shellcheck disable=SC1091 # The repository root is resolved at runtime.
source "$SMOKE_TOOLS_ROOT/dev-tools/smoke/run-owned-compose.sh"
# shellcheck source=dev-tools/smoke/held-admission-qualification.sh
source "$HELD_ADMISSION_QUALIFICATION_SCRIPT"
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

# Milestones qualify the current PR's run-owned image fixture only.
FIREMUD_SMOKE_HELD_PLAY_PHASE="${FIREMUD_SMOKE_HELD_PLAY_PHASE:-}"
case "$FIREMUD_SMOKE_HELD_PLAY_PHASE" in
  "")
    ;;
  before-first-open|login)
    if [[ "$FIREMUD_SMOKE_ADMISSION_QUALIFICATION" != held ||
          "${GITHUB_ACTIONS:-}" != true || "${GITHUB_EVENT_NAME:-}" != pull_request ||
          "${SMOKE_IMAGE_LOCAL_ONLY:-}" != true || -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
      echo "FIREMUD_SMOKE_HELD_PLAY_PHASE requires the current PR's held local-image smoke fixture." >&2
      exit 1
    fi
    ;;
  *)
    echo "FIREMUD_SMOKE_HELD_PLAY_PHASE must be before-first-open, login, or unset." >&2
    exit 1
    ;;
esac
export FIREMUD_SMOKE_HELD_PLAY_PHASE

initialize_run_owned_compose_proof "$@"

if [[ -z "${SMOKE_IMAGE_TAG:-}" ]]; then
  echo "SMOKE_IMAGE_TAG is required" >&2
  exit 1
fi

if [[ "${SMOKE_IMAGE_LOCAL_ONLY:-false}" == "true" ]]; then
  export SMOKE_IMAGE_PULL_POLICY=never
fi
if [[ "${SMOKE_IMAGE_LOCAL_ONLY:-false}" == "true" || -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
  # An empty process entry takes precedence over Compose's inherited .env values
  # and selects the requested tag when no exact digest set is active.
  export SMOKE_IMAGE_REF_ACCOUNT_SERVICE='' SMOKE_IMAGE_REF_AUTOMATION_SCRIPTING_SERVICE='' \
    SMOKE_IMAGE_REF_ENTITY_MANAGEMENT_SERVICE='' SMOKE_IMAGE_REF_GAME_DESIGN_SERVICE='' \
    SMOKE_IMAGE_REF_GAME_LOGIC_SERVICE='' SMOKE_IMAGE_REF_GAME_SESSION_SERVICE='' \
    SMOKE_IMAGE_REF_LOGGING_ADMIN_SERVICE='' SMOKE_IMAGE_REF_SOCIAL_GROUPS_SERVICE='' \
    SMOKE_IMAGE_REF_SPRING_CLOUD_GATEWAY='' SMOKE_IMAGE_REF_TCP_PROXY_SERVICE='' \
    SMOKE_IMAGE_REF_WORLD_MANAGEMENT_SERVICE=''
fi

SMOKE_MINIO_LOCAL_ONLY="${SMOKE_MINIO_LOCAL_ONLY:-false}"
case "$SMOKE_MINIO_LOCAL_ONLY" in
  true)
    [[ "${SMOKE_MINIO_SERVER_IMAGE:-}" =~ ^firemud-minio-server-smoke:[A-Za-z0-9_.-]+$ ]] || {
      echo "SMOKE_MINIO_LOCAL_ONLY=true requires a unique local server image tag." >&2
      exit 1
    }
    [[ "${SMOKE_MINIO_CLIENT_IMAGE:-}" =~ ^firemud-minio-client-smoke:[A-Za-z0-9_.-]+$ ]] || {
      echo "SMOKE_MINIO_LOCAL_ONLY=true requires a unique local client image tag." >&2
      exit 1
    }
    for image_id in "${SMOKE_MINIO_SERVER_IMAGE_ID:-}" "${SMOKE_MINIO_CLIENT_IMAGE_ID:-}"; do
      if [[ ! "$image_id" =~ ^sha256:[a-f0-9]{64}$ ]]; then
        echo "SMOKE_MINIO_LOCAL_ONLY=true requires the built server and client sha256 image IDs." >&2
        exit 1
      fi
    done
    COMPOSE_FILES+=( -f "$DOCKER_DIR/docker-compose.pr-local-minio.override.yml" )
    ;;
  false)
    ;;
  *)
    echo "SMOKE_MINIO_LOCAL_ONLY must be boolean true/false; refusing to run." >&2
    exit 1
    ;;
  esac

# The proof's mTLS profile must be last so it supersedes the ordinary local
# plaintext override and all image/MinIO-specific overlays.
COMPOSE_FILES+=( -f "$DOCKER_DIR/docker-compose.grpc-mtls.override.yml" )
# Pre-v1 LOGIN fixtures are for tag-only smoke only; protected digest runs keep
# the canonical four-file stack.
if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
  COMPOSE_FILES+=( -f "$DOCKER_DIR/docker-compose.pre-v1-login.override.yml" )
fi

if [[ "$SMOKE_MINIO_LOCAL_ONLY" == "true" && "${SMOKE_COMPOSE_CONFIG_ONLY:-false}" != "true" ]]; then
  for image_ref_and_id in "$SMOKE_MINIO_SERVER_IMAGE|$SMOKE_MINIO_SERVER_IMAGE_ID" \
    "$SMOKE_MINIO_CLIENT_IMAGE|$SMOKE_MINIO_CLIENT_IMAGE_ID"; do
    image_ref="${image_ref_and_id%%|*}"
    image_id="${image_ref_and_id#*|}"
    local_image_id="$(docker image inspect --format '{{.Id}}' "$image_ref")" || {
      echo "Required source-built MinIO image $image_ref is not available locally." >&2
      exit 1
    }
    [[ "$local_image_id" == "$image_id" ]] || {
      echo "Local MinIO image $image_ref ID did not match the pinned-source build output." >&2
      exit 1
    }
    printf 'Verified source-built MinIO image ID: %s -> %s\n' "$image_ref" "$image_id"
  done
fi

cleanup() {
  local exit_status=$?
  local capture_failed=false
  local capture_file
  local service
  local stop_project=stop_run_owned_compose_project
  trap - EXIT
  trap '' INT TERM HUP
  if [[ "$COMPOSE_START_ATTEMPTED" == true && -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
    COMPOSE_FILES=(--project-directory "$DOCKER_DIR" -f "$COMPOSE_CONFIG_FILE")
  fi
  if ((exit_status != 0)) && [[ "$COMPOSE_START_ATTEMPTED" == true ]]; then
    for service in game-design-service game-session-service world-management-service; do
      echo "Capturing bounded run-owned smoke logs for $service." >&2
      if ! capture_file="$(mktemp)"; then
        capture_failed=true
        continue
      fi
      if docker compose "${COMPOSE_FILES[@]}" logs \
        --no-color --timestamps --tail 200 "$service" >"$capture_file" 2>&1; then
        if ! head -c 65536 "$capture_file"; then
          capture_failed=true
        fi
      else
        capture_failed=true
        head -c 65536 "$capture_file" || true
      fi
      rm -f "$capture_file"
    done
    if [[ "$capture_failed" == true ]]; then
      echo "Could not capture run-owned smoke service logs." >&2
    fi
  fi
  if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]] && declare -F stop_run_owned_pre_v1_compose_project >/dev/null; then
    stop_project=stop_run_owned_pre_v1_compose_project
  fi
  finish_run_owned_compose_proof "$exit_status" "$stop_project" || exit_status=$?
  if [[ -n "$COMPOSE_CONFIG_FILE" ]] &&
    { [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]] ||
      [[ ! -e "${FIREMUD_SMOKE_MARKER_PATH:-}" && ! -L "${FIREMUD_SMOKE_MARKER_PATH:-}" ]]; }; then
    rm -f "$COMPOSE_CONFIG_FILE"
  fi
  rm -f "$DOCKER_ENV_FILE"
  if [[ -n "$ROOT_ENV_BACKUP" && -f "$ROOT_ENV_BACKUP" ]]; then
    mv "$ROOT_ENV_BACKUP" "$ROOT_ENV_FILE"
  else
    rm -f "$ROOT_ENV_FILE"
  fi
  exit "$exit_status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

merge_env_vars() {
  local source_file="$1"
  local target_file="$2"
  [[ -f "$source_file" ]] || return 0
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" =~ ^[A-Za-z_][A-Za-z0-9_]*= ]] || continue
    local key="${line%%=*}"
    local value="${line#*=}"
    upsert_env_var "$target_file" "$key" "$value"
  done <"$source_file"
}
upsert_env_var() {
  local file="$1"
  local key="$2"
  local value="$3"
  local tmp
  tmp="$(mktemp)"
  if [[ -f "$file" ]]; then
    grep -v "^${key}=" "$file" >"$tmp" || true
  fi
  printf '%s=%s\n' "$key" "$value" >>"$tmp"
  mv "$tmp" "$file"
}

verify_pinned_runtime_images() (
  # shellcheck source=dev-tools/hosted/shared/protected-runtime-image-registry.sh
  source "$SMOKE_TOOLS_ROOT/dev-tools/hosted/shared/protected-runtime-image-registry.sh"
  python3 -c '
import json
import os
import re
import sys

def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate digest-map key")
        result[key] = value
    return result

try:
    digests = json.loads(os.environ["FIREMUD_SMOKE_RUNTIME_DIGESTS"], object_pairs_hook=unique_object)
except ValueError:
    raise SystemExit("Protected smoke requires a valid digest map with unique service names") from None
if not isinstance(digests, dict) or digests.keys() != set(sys.argv[1:]):
    raise SystemExit("Protected smoke requires exactly the canonical runtime image services")

services = json.load(sys.stdin)["services"]
for service, digest in digests.items():
    if not isinstance(digest, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise SystemExit(f"Protected smoke requires an exact digest for {service}")
    compose_name = "gateway" if service == "spring-cloud-gateway" else service
    rendered = services.get(compose_name, {})
    if rendered.get("image") != f"ghcr.io/benhook1013/{service}@{digest}" or rendered.get("build") is not None:
        raise SystemExit(f"Effective smoke Compose does not select the fixed digest without a build for {service}")
' "${services[@]}" <"$1"
)

render_pinned_runtime_config() {
  local candidate
  candidate="$(mktemp "${COMPOSE_CONFIG_FILE}.XXXXXX")" || return 1
  if docker compose "${COMPOSE_FILES[@]}" config --format json >"$candidate" &&
    verify_pinned_runtime_images "$candidate" &&
    mv -f -- "$candidate" "$COMPOSE_CONFIG_FILE"; then
    return 0
  fi
  rm -f -- "$candidate"
  return 1
}

compose_up_with_retry() {
  local attempt=1
  local max_attempts="$SMOKE_COMPOSE_UP_ATTEMPTS"
  local -a startup_files=("${COMPOSE_FILES[@]}")
  while true; do
    if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
      render_pinned_runtime_config || return 1
      startup_files=(--project-directory "$DOCKER_DIR" -f "$COMPOSE_CONFIG_FILE")
    fi
    COMPOSE_START_ATTEMPTED=true
    if { [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]] ||
         issue_fresh_pre_v1_redis_owner_probe "${startup_files[@]}"; } &&
       docker compose "${startup_files[@]}" "${COMPOSE_UP_ARGS[@]}"; then
      return 0
    fi
    if (( attempt >= max_attempts )); then
      return 1
    fi
    echo "docker compose up failed on attempt ${attempt}/${max_attempts}; retrying after ${SMOKE_COMPOSE_UP_RETRY_DELAY_SECONDS}s" >&2
    claim_run_owned_compose_project
    if ! docker compose "${startup_files[@]}" down -v --remove-orphans; then
      return 1
    fi
    if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
      discard_run_owned_receipt_after_fresh_reset || return 1
    fi
    sleep "$SMOKE_COMPOSE_UP_RETRY_DELAY_SECONDS"
    attempt=$((attempt + 1))
  done
}

echo "Smoke image proof: destroy this run-owned compose project's state, resolve smoke-image tags via docker/.env, start the stack, then run the selected admission qualification."
if [[ "${SMOKE_IMAGE_LOCAL_ONLY:-false}" == "true" ]]; then
  echo "Local-only mode enabled: compose will reuse matching local FireMUD images while pulling missing dependencies."
fi
if [[ "$SMOKE_MINIO_LOCAL_ONLY" == "true" ]]; then
  echo "PR-local MinIO mode enabled: compose will use unique local tags whose image IDs match the pinned-source build outputs, with pull_policy never."
fi

if [[ -f "$ROOT_ENV_FILE" ]]; then
  ROOT_ENV_BACKUP="$(mktemp)"
  cp "$ROOT_ENV_FILE" "$ROOT_ENV_BACKUP"
elif [[ -f "$ROOT_ENV_SAMPLE" ]]; then
  cp "$ROOT_ENV_SAMPLE" "$ROOT_ENV_FILE"
else
  echo ".env.sample is missing; cannot seed local compose defaults for smoke images." >&2
  exit 1
fi

if [[ -f "$ROOT_ENV_SAMPLE" ]]; then
  cp "$ROOT_ENV_SAMPLE" "$ROOT_ENV_FILE"
elif [[ -n "$ROOT_ENV_BACKUP" && -f "$ROOT_ENV_BACKUP" ]]; then
  cp "$ROOT_ENV_BACKUP" "$ROOT_ENV_FILE"
else
  echo ".env.sample is missing; cannot seed local compose defaults for smoke images." >&2
  exit 1
fi

if [[ -n "$ROOT_ENV_BACKUP" && -f "$ROOT_ENV_BACKUP" ]]; then
  merge_env_vars "$ROOT_ENV_BACKUP" "$ROOT_ENV_FILE"
fi

cp "$ROOT_ENV_FILE" "$DOCKER_ENV_FILE"
upsert_env_var "$ROOT_ENV_FILE" "SMOKE_IMAGE_TAG" "$SMOKE_IMAGE_TAG"
upsert_env_var "$DOCKER_ENV_FILE" "SMOKE_IMAGE_TAG" "$SMOKE_IMAGE_TAG"

claim_run_owned_compose_project
FIREMUD_SMOKE_PROOF_CLAIMED=true
# Make the tag-only stopper available even if retained fixture validation fails.
# shellcheck source=dev-tools/smoke/pre-v1-signer-fixtures.sh
source "$SMOKE_TOOLS_ROOT/dev-tools/smoke/pre-v1-signer-fixtures.sh"
export FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls"
bash "$ENSURE_CERTS_SCRIPT" --compose-mtls "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT"
ensure_run_owned_initial_admission_capability "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" create-or-verify
if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
  # Only the tag-only pre-v1 LOGIN override consumes these fixtures.
  prepare_pre_v1_signer_fixtures "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT"
  configure_run_owned_websocket_client "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" create-or-verify
else
  # Keep the inherited-fingerprint reset the fixture helper does on the tag-only path.
  unset FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256
fi

if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
  if [[ "$SMOKE_MINIO_LOCAL_ONLY" == "true" || "${SMOKE_IMAGE_LOCAL_ONLY:-false}" == "true" ]]; then
    echo "Protected digest qualification cannot use local-only smoke images." >&2
    exit 1
  fi
  COMPOSE_CONFIG_FILE="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.compose.json"
  render_pinned_runtime_config
elif [[ "$SMOKE_MINIO_LOCAL_ONLY" == "true" ]]; then
  COMPOSE_CONFIG_FILE="$(mktemp)"
  FIREMUD_PRE_V1_SIGNER_FIXTURES=/tmp/firemud-pre-v1-config-only \
  FIREMUD_PRE_V1_NAMESPACE_UID=config-only \
  FIREMUD_PRE_V1_CLUSTER_UID=config-only \
  FIREMUD_PRE_V1_CONFIG_MAP_UID=config-only \
  FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT=/tmp/firemud-compose-grpc-mtls-config-only \
    docker compose "${COMPOSE_FILES[@]}" config --format json >"$COMPOSE_CONFIG_FILE"
  python3 - "$COMPOSE_CONFIG_FILE" "$SMOKE_MINIO_SERVER_IMAGE" "$SMOKE_MINIO_CLIENT_IMAGE" <<'PY'
import json
import sys

config_path, server_image, client_image = sys.argv[1:]
with open(config_path, encoding="utf-8") as source:
    config = json.load(source)

services = config.get("services", {})
expected = {"minio": server_image, "minio-setup": client_image}
for service_name, image_ref in expected.items():
    service = services.get(service_name, {})
    if service.get("image") != image_ref:
        raise SystemExit(f"Compose {service_name} image did not match its unique local tag")
    if service.get("pull_policy") != "never":
        raise SystemExit(f"Compose {service_name} must use pull_policy: never")
print("Verified PR-local MinIO Compose image tags and pull policies.")
PY
else
  FIREMUD_PRE_V1_SIGNER_FIXTURES=/tmp/firemud-pre-v1-config-only \
  FIREMUD_PRE_V1_NAMESPACE_UID=config-only \
  FIREMUD_PRE_V1_CLUSTER_UID=config-only \
  FIREMUD_PRE_V1_CONFIG_MAP_UID=config-only \
  FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT=/tmp/firemud-compose-grpc-mtls-config-only \
    docker compose "${COMPOSE_FILES[@]}" config >/dev/null
fi
if [[ "${SMOKE_COMPOSE_CONFIG_ONLY:-false}" == "true" ]]; then
  exit 0
fi

case "$FIREMUD_SMOKE_ADMISSION_QUALIFICATION" in
  baseline)
    echo "Smoke admission qualification: baseline (both transports must complete LOGIN -> PLAY -> LOOK)."
    ;;
  held)
    if [[ -n "$FIREMUD_SMOKE_HELD_PLAY_PHASE" ]]; then
      echo "Smoke admission qualification: held PLAY phase $FIREMUD_SMOKE_HELD_PLAY_PHASE plus Gateway/Telnet fail-closed proof."
    else
      echo "Smoke admission qualification: held (direct backend LOGIN -> PLAY -> LOOK plus Gateway/Telnet fail-closed proof)."
    fi
    ;;
esac

docker compose "${COMPOSE_FILES[@]}" down -v --remove-orphans
compose_up_with_retry

if [[ "$FIREMUD_SMOKE_ADMISSION_QUALIFICATION" == "baseline" ]]; then
  bash "$HEALTH_CHECK_SCRIPT" "${COMPOSE_FILES[@]}"
  # Both transport legs are baseline-only; mutation parity requires independent
  # transport identities/state and is rejected by this wrapper above.
  FIREMUD_SMOKE_LOCK_FD="$FIREMUD_SMOKE_LOCK_FD" \
    FIREMUD_SMOKE_LOCK_PROJECT_KEY="$FIREMUD_SMOKE_LOCK_PROJECT_KEY" bash "$WS_SMOKE_SCRIPT"
  if [[ -n "${FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256:-}" ]]; then
    reset_run_owned_fixture_for_next_transport "${COMPOSE_FILES[@]}"
    compose_up_with_retry
    bash "$HEALTH_CHECK_SCRIPT" "${COMPOSE_FILES[@]}"
  fi
  bash "$TCP_SMOKE_SCRIPT"
else
  run_held_admission_qualification "${COMPOSE_FILES[@]}"
  # The direct backend probe keeps a strict command plan for the selected phase.
  # The legacy diagnostic applies only to the original positive probe.
  ws_status=0
  FIREMUD_SMOKE_LOCK_FD="$FIREMUD_SMOKE_LOCK_FD" \
    FIREMUD_SMOKE_LOCK_PROJECT_KEY="$FIREMUD_SMOKE_LOCK_PROJECT_KEY" bash "$WS_SMOKE_SCRIPT" || ws_status=$?
  if [[ -z "$FIREMUD_SMOKE_HELD_PLAY_PHASE" && "$ws_status" -eq 86 ]]; then
    if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
      echo "known_play_failure=direct-backend-play-entitlement-unavailable-after-login" >> "$GITHUB_OUTPUT"
    fi
    exit "$ws_status"
  elif [[ "$ws_status" -ne 0 ]]; then
    exit "$ws_status"
  fi
  echo "Held-admission smoke qualification passed; public successful admission remains unproved."
  if [[ -n "$FIREMUD_SMOKE_HELD_PLAY_PHASE" && -n "${GITHUB_OUTPUT:-}" ]]; then
    echo "held_play_phase=$FIREMUD_SMOKE_HELD_PLAY_PHASE" >> "$GITHUB_OUTPUT"
  fi
  if [[ -n "$FIREMUD_SMOKE_HELD_PLAY_PHASE" && -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    echo "Held PLAY phase \`$FIREMUD_SMOKE_HELD_PLAY_PHASE\` passed. Backend gameplay admission and LOOK remain unqualified." >> "$GITHUB_STEP_SUMMARY"
  fi
fi

# Publication requires affirmative proof, not the absence of a diagnostic output.
# Held-only milestones and config-only paths never qualify.
if [[ -z "$FIREMUD_SMOKE_HELD_PLAY_PHASE" && -n "${GITHUB_OUTPUT:-}" ]]; then
  echo "preview_artifact_qualified=true" >> "$GITHUB_OUTPUT"
fi
