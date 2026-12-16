#!/usr/bin/env bash
set -euo pipefail

# Mock contracts never admit work to the live user resource slot.
export CI=true
# An inherited source root would make the verifier rewrite another checkout's docker/.env.
unset FIREMUD_SMOKE_SOURCE_ROOT FIREMUD_SMOKE_RUNTIME_DIGESTS

DIAGNOSTICS_ONLY=false
case "$#:${1:-}" in
  0:) ;;
  1:--diagnostics-only) DIAGNOSTICS_ONLY=true ;;
  *)
    echo "Usage: $0 [--diagnostics-only]" >&2
    exit 2
    ;;
esac

if ! python3 -c 'import yaml' >/dev/null 2>&1; then
  echo "The smoke image environment contract requires Python 3 with PyYAML to load the workflow steps." >&2
  exit 1
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ROOT_ENV_FILE="$ROOT_DIR/.env"
DOCKER_ENV_FILE="$ROOT_DIR/docker/.env"
ROOT_ENV_BACKUP=""
DOCKER_ENV_BACKUP=""
ERR_FILE="$(mktemp)"
OUT_FILE="$(mktemp)"
TEST_OWNERSHIP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/firemud-smoke-image-env-contract.XXXXXX")"
TEST_RUN_ID="smoke-image-env-contract-$$"
chmod 700 "$TEST_OWNERSHIP_DIR"
export TEST_OWNERSHIP_DIR

docker() {
  local redis_container=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc
  local redis_run_id=dddddddddddddddddddddddddddddddddddddddd
  local redis_started="$TEST_OWNERSHIP_DIR/${GITHUB_RUN_ID:-}.redis-started"
  local redis_script="$redis_started.sha"
  case "$1 $2" in
    "inspect --format")
      [[ -f "$redis_started" && $# -eq 4 &&
        "$3" == '{{.State.Running}} {{.State.StartedAt}}' && "$4" == "$redis_container" ]] || return 90
      printf 'true 2026-01-01T00:00:00Z\n'
      ;;
    "exec $redis_container")
      [[ -f "$redis_started" && "$*" == "exec $redis_container redis-cli -h 127.0.0.1 --raw INFO server" ]] || return 90
      printf 'run_id:%s\r\n' "$redis_run_id"
      ;;
    "exec -i")
      [[ -f "$redis_started" && "$3" == "$redis_container" ]] || return 90
      shift 3
      case "$*" in
        "redis-cli -h 127.0.0.1 --raw -x SCRIPT LOAD")
          sha1sum | cut -d ' ' -f 1 | tee "$redis_script"
          ;;
        "sh -ec "*)
          # The nested shell script receives the digest as its own positional argument.
          # shellcheck disable=SC2016
          [[ $# -eq 5 && "$3" == *'EVALSHA "$1" 0'* && "$4" == sh &&
            "$5" == "$(<"$redis_script")" ]] || return 90
          local password
          IFS= read -r password && [[ "$password" == pre-v1-game-session-coordination ]] || return 90
          printf '%s\n' "$redis_run_id"
          ;;
        *) return 90 ;;
      esac
      ;;
    "ps -a"|"network ls"|"volume ls")
      if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true && "$1 $2" == "ps -a" \
        && -e "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.resources" ]]; then
        printf 'mock-container\n'
      fi
      return 0
      ;;
    "ps --filter")
      if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true ]]; then
        local arguments=" $* "
        case "$arguments" in
          *"label=com.docker.compose.service=gateway"*) printf 'mock-gateway\n' ;;
          *"label=com.docker.compose.service=tcp-proxy-service"*) printf 'mock-tcp-proxy-service\n' ;;
          *)
            echo "Unexpected smoke service lookup: $*" >&2
            return 90
            ;;
        esac
        return 0
      fi
      return 0
      ;;
    "port mock-gateway"|"port mock-tcp-proxy-service")
      if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true ]]; then
        local host_port=""
        case "$2 $3" in
          "mock-gateway 8080/tcp")
            host_port=8080
            [[ "${SMOKE_TEST_MISSING_BINDING:-}" != gateway ]] || host_port=8180
            ;;
          "mock-tcp-proxy-service 8080/tcp")
            host_port=8089
            [[ "${SMOKE_TEST_MISSING_BINDING:-}" != tcp-management ]] || host_port=8189
            ;;
          "mock-tcp-proxy-service 2323/tcp")
            host_port=2323
            [[ "${SMOKE_TEST_MISSING_BINDING:-}" != tcp-telnet ]] || host_port=2324
            ;;
          *)
            echo "Unexpected smoke service port lookup: $*" >&2
            return 90
            ;;
        esac
        printf '0.0.0.0:%s\n' "$host_port"
        return 0
      fi
      return 0
      ;;
    compose\ *)
      shift
      local explicit_project=false
      if [[ "${1:-}" == --project-name ]]; then
        [[ -n "${COMPOSE_PROJECT_NAME:-}" && "${2:-}" == "$COMPOSE_PROJECT_NAME" ]] || return 97
        explicit_project=true
        shift 2
      fi
      local -a compose_options=()
      while [[ "${1:-}" == -f || "${1:-}" == --project-directory ]]; do
        [[ $# -ge 3 ]] || return 97
        compose_options+=("$1" "$2")
        shift 2
      done
      local operation="${1:-}"
      if [[ "$explicit_project" == true && "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true &&
        -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" && "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-}" == true ]]; then
        case "$*" in
          "up -d --wait --wait-timeout 90 redis-coord")
            touch "$redis_started" "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.resources"
            return
            ;;
          "ps --quiet redis-coord")
            [[ -f "$redis_started" ]] || return 90
            printf '%s\n' "$redis_container"
            return
            ;;
        esac
      fi
      if [[ "$explicit_project" == true ]]; then
        [[ "$operation" == down && $# -eq 3 && "$2" == -v && "$3" == --remove-orphans ]] || return 97
      elif [[ "$operation" == -* ]]; then
        return 97
      fi
      if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" && "${compose_options[0]:-}" == -f &&
        "${SMOKE_MINIO_LOCAL_ONLY:-false}" != true ]]; then
        # Tag-only smoke adds the pre-v1 LOGIN fixtures after the mTLS profile.
        local -a tag_files=() option
        for option in "${compose_options[@]}"; do
          [[ "$option" == -f ]] || tag_files+=("${option##*/}")
        done
        [[ ${#compose_options[@]} -eq 10 && "${tag_files[*]}" == "docker-compose.yml docker-compose.override.yml docker-compose.smoke-images.override.yml docker-compose.grpc-mtls.override.yml docker-compose.pre-v1-login.override.yml" ]] || {
          printf '%q ' compose "${compose_options[@]}" "$@" >>"$TEST_OWNERSHIP_DIR/disallowed-compose-operations"
          return 98
        }
      fi
      local protected_options_match=false
      if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
        local compose_root="$FIREMUD_SMOKE_SOURCE_ROOT/docker"
        local -a expected_options=(-f "$compose_root/docker-compose.yml" -f "$compose_root/docker-compose.override.yml"
          -f "$compose_root/docker-compose.smoke-images.override.yml" -f "$compose_root/docker-compose.grpc-mtls.override.yml")
        if (( ${#compose_options[@]} == ${#expected_options[@]} )); then
          protected_options_match=true
          local index
          for index in "${!expected_options[@]}"; do
            if [[ "${compose_options[$index]}" != "${expected_options[$index]}" ]]; then
              protected_options_match=false
              break
            fi
          done
        fi
      fi
      if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true ]]; then
        if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
          local config_marker="$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.config"
          local startup_marker="$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.up"
          if [[ "$operation" == config ]]; then
            [[ "$protected_options_match" == true && $# -eq 3 && "$2" == --format && "$3" == json ]] || return 93
            printf '%s\n' "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" >"$config_marker"
            local drift="${SMOKE_TEST_PROTECTED_DRIFT:-}"
            if [[ "$drift" == retry && -e "$startup_marker" ]] ||
              [[ "$drift" == teardown && -e "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.down" ]]; then
              drift=image
            fi
            jq -cn --argjson digests "$FIREMUD_SMOKE_RUNTIME_DIGESTS" --arg drift "$drift" '
              {services: ($digests | to_entries | map({
                key: (if .key == "spring-cloud-gateway" then "gateway" else .key end),
                value: {image: env["SMOKE_IMAGE_REF_" + (.key | ascii_upcase | gsub("-"; "_"))]}
              }) | from_entries)}
              | if $drift == "image" then .services.gateway.image = "example.invalid/gateway:older"
                elif $drift == "build" then .services.gateway.build = {context:"."}
                else . end
            ' | tee "$config_marker.json"
            return
          fi
          if [[ "$operation" == up ]]; then
            [[ ${#compose_options[@]} -eq 4 && "${compose_options[0]}" == --project-directory &&
              "${compose_options[1]}" == "$compose_root" && "${compose_options[2]}" == -f &&
              $# -eq 3 && "$2" == -d && "$3" == --remove-orphans &&
              -f "$config_marker" && "$(<"$config_marker")" == "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" ]] || return 94
            cmp -s "$config_marker.json" "${compose_options[3]}" || return 94
            cp -- "${compose_options[3]}" "$startup_marker.config.json"
            printf '%s\n' up >>"$startup_marker"
          fi
        fi
        local startup_mounts="$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.mounts"
        if [[ "$operation" == up ]]; then
          if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" && "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-}" == true ]]; then
            jq -e --arg run "$FIREMUD_SMOKE_RUN_ID" --arg id "$redis_run_id" --arg sha "$(<"$redis_script")" \
              '.runId == $run and .redisRunId == $id and .scriptSha1 == $sha' \
              "$FIREMUD_PRE_V1_SIGNER_FIXTURES/redis-owner-process/process-probe.json" >/dev/null || return 90
          fi
          printf '%s\n' "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" \
            "$FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH" >"$startup_mounts"
          touch "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.resources"
          printf 'up\n' >>"$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.starts"
          touch "$FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH/source-receipt.json"
          if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" && "${SMOKE_TEST_PROTECTED_DRIFT:-}" == retry ]]; then
            [[ -f "${FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT%.grpc-mtls}.marker" ]] || return 94
            return 95
          fi
        elif [[ "$operation" == down ]]; then
          if [[ -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" &&
            ( "${FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT:-}" == /tmp/firemud-compose-grpc-mtls-config-only || "${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH:-}" == /tmp/firemud-compose-authored-world-source-config-only ) ]]; then
            # Tag-only automatic teardown renders with inert values after fixture cleanup.
            [[ "$explicit_project" == true &&
              "${FIREMUD_PRE_V1_SIGNER_FIXTURES:-}" == /tmp/firemud-pre-v1-config-only &&
              "${FIREMUD_PRE_V1_NAMESPACE_UID:-}" == config-only &&
              "${FIREMUD_PRE_V1_CLUSTER_UID:-}" == config-only &&
              "${FIREMUD_PRE_V1_CONFIG_MAP_UID:-}" == config-only &&
              "${FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT:-}" == /tmp/firemud-compose-grpc-mtls-config-only &&
              "${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH:-}" == /tmp/firemud-compose-authored-world-source-config-only ]] || return 96
          elif [[ -e "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.resources" ]]; then
            [[ -n "${FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT:-}" &&
              -n "${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH:-}" &&
              "$(printf '%s\n' "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" \
                "$FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH")" == "$(<"$startup_mounts")" ]] || return 96
          fi
          if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
            [[ $# -eq 3 && "$2" == -v && "$3" == --remove-orphans ]] || return 96
            if [[ -e "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.up" ]]; then
              [[ ${#compose_options[@]} -eq 4 && "${compose_options[0]}" == --project-directory &&
                "${compose_options[1]}" == "$FIREMUD_SMOKE_SOURCE_ROOT/docker" &&
                "${compose_options[2]}" == -f ]] || return 96
              cmp -s "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.up.config.json" "${compose_options[3]}" || return 96
            elif [[ "$protected_options_match" != true ]]; then
              return 96
            fi
          fi
          if [[ "${SMOKE_TEST_CHECK_STOP_CONFIG:-false}" == true ]]; then
            command docker compose "${compose_options[@]}" config --quiet || return $?
          fi
          touch "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.down"
          if [[ -e "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.resources" && "${SMOKE_TEST_CLEANUP_FAIL:-false}" == true ]] \
            && [[ -e "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.telnet-probed" || "${SMOKE_TEST_PROBE_STATUS:-0}" != 0 ]]; then
            return 92
          fi
          rm -f "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.resources" "$redis_started" "$redis_script"
        fi
        if [[ "$operation" == logs ]]; then
          if [[ $# -ne 6 || "$2" != --no-color || "$3" != --timestamps || "$4" != --tail || "$5" != 200 ]]; then
            echo "Unexpected smoke diagnostic log command: $*" >&2
            return 90
          fi
          local service="$6"
          case "$service" in
            game-design-service|game-session-service|world-management-service) ;;
            *)
              echo "Unexpected smoke diagnostic service selection: $*" >&2
              return 90
              ;;
          esac
          printf 'MOCK_LOG service=%s safeDiagnostic=true\n' "$service"
          [[ "${SMOKE_TEST_LOG_CAPTURE_FAIL:-false}" != true ]] || return 91
        fi
        return 0
      fi
      local expected_receipt_directory
      expected_receipt_directory="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.authored-world-source"
      if [[ "${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH:-}" != "$expected_receipt_directory" ||
        ! -d "$expected_receipt_directory" ||
        "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-}" != true ||
        ! -f "${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_HOST_PATH:-}" ]]; then
        echo "Compose ran before the claimed initial-admission receipt directory was prepared." >&2
        return 1
      fi
      if [[ "${SMOKE_COMPOSE_CONFIG_ONLY:-false}" == true ]]; then
        if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
          [[ "$protected_options_match" == true && "$operation" == config && $# -eq 3 && "$2" == --format && "$3" == json ]] || {
            echo "Only the protected digest Compose JSON config render may reach real Docker." >&2
            printf '%q ' compose "${compose_options[@]}" "$@" >>"$TEST_OWNERSHIP_DIR/disallowed-compose-operations"
            return 96
          }
          local model_file="$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.rendered.json"
          local restarted_file="$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.reloaded.json"
          command docker compose "${compose_options[@]}" "$@" >"$model_file" || return $?
          command docker compose --project-directory "$compose_root" -f "$model_file" \
            config --format json >"$restarted_file" || return $?
          jq -es --arg gateway "$SMOKE_IMAGE_REF_SPRING_CLOUD_GATEWAY" \
            --arg root "$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT" '
              .[0].services.gateway as $rendered | .[1].services.gateway as $reloaded |
              $reloaded.image == $gateway and ($reloaded.volumes == $rendered.volumes) and
              any($reloaded.volumes[]; .type == "bind" and (.source | startswith($root + "/")))
            ' "$model_file" "$restarted_file" >/dev/null || return $?
          # Record only a render that also reloaded with the expected Gateway.
          touch "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.docker-config-json"
          cat "$model_file"
          return 0
        fi
        if [[ "$operation" == config && ( $# -eq 1 || ( $# -eq 3 && "$2" == --format && "$3" == json ) ) ]]; then
          if [[ "${SMOKE_TEST_ASSERT_TAG_ONLY:-false}" == true ]]; then
            local model
            model="$(command docker compose "${compose_options[@]}" config --format json)" || return $?
            jq -e --arg image "ghcr.io/benhook1013/account-service:$SMOKE_IMAGE_TAG" \
              '.services["account-service"].image == $image' <<<"$model" >/dev/null || return $?
            if [[ $# -eq 3 ]]; then printf '%s\n' "$model"; fi
            return 0
          fi
          command docker compose "${compose_options[@]}" "$@"
          return $?
        fi
      fi
      echo "Unexpected real Docker compose operation in smoke image contract: $*" >&2
      printf '%q ' compose "${compose_options[@]}" "$@" >>"$TEST_OWNERSHIP_DIR/disallowed-compose-operations"
      return 97
      ;;
    *)
      echo "Unexpected Docker command in smoke image env contract: $*" >&2
      return 1
      ;;
  esac
}
export -f docker

python3() {
  if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true && "${1:-}" == "-" \
    && "${2:-}" == "-f" ]]; then
    printf 'MOCK_HELD_ADMISSION_PROBE\n'
    return "${SMOKE_TEST_HELD_ADMISSION_STATUS:-0}"
  fi
  if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" == true \
    && "${1:-}" == */pre-v1-signer-fixtures.py ]]; then
    # The diagnostic stack only consumes the signer fixture identity.
    mkdir -p "$2"
    printf '%s\n' '{"expectedNamespaceUid":"mock-ns","expectedClusterIncarnationUid":"mock-cluster","configMapUid":"mock-cm"}' \
      >"$2/identity.json"
    return 0
  fi
  command python3 "$@"
}
export -f python3

bash() {
  if [[ "${SMOKE_TEST_DIAGNOSTICS_MODE:-}" != true ]]; then
    command bash "$@"
    return $?
  fi
  case "${1##*/}" in
    verify-smoke-images.sh)
      if [[ -n "${SMOKE_TEST_ENTRYPOINT_LOG:-}" ]]; then
        printf '%s\t%s\n' "$1" "${FIREMUD_SMOKE_SOURCE_ROOT:-}" >"$SMOKE_TEST_ENTRYPOINT_LOG"
      fi
      command /bin/bash "$@"
      ;;
    ensure-dev-certs.sh)
      if [[ -n "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" && -n "${FIREMUD_SMOKE_SOURCE_ROOT:-}" &&
        "$1" == "$FIREMUD_SMOKE_SOURCE_ROOT/dev-tools/certs/ensure-dev-certs.sh" ]]; then
        echo "Protected smoke selected the source checkout's certificate helper." >&2
        return 89
      fi
      local certificate_root="${FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT:?}"
      local certificate_generator="${1%/*}/generate-dev-certs.sh"
      # This harness stubs Compose and probes but exercises real fixture client issuance.
      (
        umask 077
        mkdir -p "$certificate_root/authority" || exit
        openssl req -new -x509 -newkey rsa:2048 -noenc -days 1 \
          -subj /CN=smoke-image-contract-ca -addext basicConstraints=critical,CA:true \
          -out "$certificate_root/authority/ca.crt" -keyout "$certificate_root/authority/ca.key" \
          >/dev/null 2>&1 || exit
        local workload
        for workload in game-session-service world-management-service; do
          local directory="$certificate_root/workloads/$workload"
          command /bin/bash "$certificate_generator" --workload \
            "$certificate_root/authority/ca.crt" "$certificate_root/authority/ca.key" \
            "$directory/client.crt" "$directory/client.key" dev "$workload" || exit
          cp "$certificate_root/authority/ca.crt" "$directory/ca.crt" || exit
        done
      )
      ;;
    verify-compose-health.sh)
      return 0
      ;;
    websocket-login-look-smoke.sh)
      printf 'MOCK_WEBSOCKET_PROBE\n'
      return "${SMOKE_TEST_PROBE_STATUS:-0}"
      ;;
    telnet-login-look-smoke.sh)
      touch "$TEST_OWNERSHIP_DIR/$GITHUB_RUN_ID.telnet-probed"
      printf 'MOCK_TELNET_PROBE\n'
      ;;
    *)
      command /bin/bash "$@"
      ;;
  esac
}
export -f bash

run_diagnostic_smoke_case() {
  local suffix="$1"
  local config_only="$2"
  local probe_status="$3"
  local logs_fail="$4"
  local expected_status="$5"
  local admission_mode="${7:-baseline}"
  local gateway_api_base="${8:-}"
  local tcp_proxy_api_base="${9:-}"
  local telnet_host="${10:-}"
  local telnet_port="${11:-}"
  local missing_binding="${12:-}"
  local run_id="${TEST_RUN_ID}-${suffix}"
  local actual_status=0
  local keep_args=()
  [[ "${6:-}" != keep ]] || keep_args=(--keep-running)

  set +e
  GITHUB_ACTIONS=true \
    GITHUB_RUN_ID="$run_id" \
    GITHUB_RUN_ATTEMPT=1 \
    GITHUB_JOB=smoke-image-env-contract \
    COMPOSE_PROJECT_NAME="smoke-full-$run_id-1" \
    FIREMUD_SMOKE_TEST_MODE=1 \
    FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
    SMOKE_IMAGE_TAG=contract-smoke-tag \
    SMOKE_COMPOSE_CONFIG_ONLY="$config_only" \
    SMOKE_TEST_DIAGNOSTICS_MODE=true \
    FIREMUD_SMOKE_ADMISSION_QUALIFICATION="$admission_mode" \
    FIREMUD_SMOKE_CANONICAL_TRANSPORT_FIXTURE_ENABLED="${SMOKE_TEST_CANONICAL_TRANSPORT:-false}" \
    SMOKE_GATEWAY_API_BASE="$gateway_api_base" \
    SMOKE_TCP_PROXY_API_BASE="$tcp_proxy_api_base" \
    SMOKE_TELNET_HOST="$telnet_host" \
    TCP_PROXY_PORT="$telnet_port" \
    SMOKE_TEST_MISSING_BINDING="$missing_binding" \
    SMOKE_TEST_PROBE_STATUS="$probe_status" \
    SMOKE_TEST_LOG_CAPTURE_FAIL="$logs_fail" \
    bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh" "${keep_args[@]}" >"$OUT_FILE" 2>"$ERR_FILE"
  actual_status=$?
  set -e

  if [[ "$actual_status" -ne "$expected_status" ]]; then
    echo "smoke diagnostics case '$suffix' returned $actual_status; expected $expected_status" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
}

run_failure_diagnostic_regressions() {
  SMOKE_TEST_CANONICAL_TRANSPORT=true run_diagnostic_smoke_case cleanup-success false 0 false 0
  [[ ! -e "$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-cleanup-success.resources" ]]
  [[ "$(wc -l <"$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-cleanup-success.starts")" -eq 2 ]]
  SMOKE_TEST_CANONICAL_TRANSPORT=true SMOKE_TEST_CLEANUP_FAIL=true \
    run_diagnostic_smoke_case cleanup-failure false 0 false 1
  [[ -e "$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-cleanup-failure.resources" ]]
  grep -Fq 'proof cleanup failed or remains unknown' "$ERR_FILE"
  SMOKE_TEST_CLEANUP_FAIL=true run_diagnostic_smoke_case combined-failure false 37 false 37
  [[ -e "$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-combined-failure.resources" ]]
  run_diagnostic_smoke_case deliberate-keep false 0 false 0 keep
  [[ -e "$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-deliberate-keep.resources" ]]

  local stop_step="$TEST_OWNERSHIP_DIR/stop-smoke-stack.sh"
  python3 - "$ROOT_DIR/.github/workflows/smoke-full.yml" <<'PY_STOP' >"$stop_step"
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text())
steps = (step for job in workflow["jobs"].values() for step in job["steps"])
stop = next(step for step in steps if step.get("name") == "🧹 Stop Smoke Stack")
# Teardown must run after a failure too.
assert stop.get("if") in ("always()", "${{ always() }}"), stop.get("if")
print(stop["run"])
PY_STOP
  local retained_run_id="$TEST_RUN_ID-deliberate-keep"
  local check_stop_config=true
  if [[ "$DIAGNOSTICS_ONLY" == true ]]; then check_stop_config=false; fi
  (
    cd "$ROOT_DIR"
    unset FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH
    GITHUB_ACTIONS=true GITHUB_RUN_ID="$retained_run_id" GITHUB_RUN_ATTEMPT=1 \
      GITHUB_JOB=smoke-image-env-contract COMPOSE_PROJECT_NAME="smoke-full-$retained_run_id-1" \
      FIREMUD_SMOKE_TEST_MODE=1 FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
      SMOKE_IMAGE_TAG=contract-smoke-tag FIREMUD_SMOKE_RUNTIME_DIGESTS='' \
      SMOKE_TEST_CHECK_STOP_CONFIG="$check_stop_config" SMOKE_TEST_DIAGNOSTICS_MODE=true bash "$stop_step"
  )
  [[ -e "$TEST_OWNERSHIP_DIR/$retained_run_id.down" && ! -e "$TEST_OWNERSHIP_DIR/$retained_run_id.resources" ]]
  local retained_cert_root
  IFS= read -r retained_cert_root <"$TEST_OWNERSHIP_DIR/$retained_run_id.mounts"
  [[ ! -e "${retained_cert_root%.grpc-mtls}.marker" ]]
  run_diagnostic_smoke_case probe-failure false 37 false 37
  for service in game-design-service game-session-service world-management-service; do
    if ! grep -Fq "MOCK_LOG service=$service safeDiagnostic=true" "$OUT_FILE"; then
      echo "failed smoke did not print bounded diagnostics for $service" >&2
      cat "$OUT_FILE" >&2
      cat "$ERR_FILE" >&2
      return 1
    fi
  done

  local step_output="$TEST_OWNERSHIP_DIR/runtime-smoke.outputs"
  GITHUB_OUTPUT="$step_output" run_diagnostic_smoke_case probe-success false 0 false 0
  grep -Fxq 'preview_artifact_qualified=true' "$step_output"
  if grep -Fq 'MOCK_LOG service=' "$OUT_FILE" || grep -Fq 'Capturing bounded' "$ERR_FILE"; then
    echo "successful smoke unexpectedly printed failure diagnostics" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
  if ! grep -Fq 'MOCK_WEBSOCKET_PROBE' "$OUT_FILE" || ! grep -Fq 'MOCK_TELNET_PROBE' "$OUT_FILE"; then
    echo "baseline image smoke did not preserve both positive transport probes" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi

  : > "$step_output"
  GITHUB_OUTPUT="$step_output" run_diagnostic_smoke_case held-success false 0 false 0 "" held
  grep -Fxq 'preview_artifact_qualified=true' "$step_output"
  if ! grep -Fq 'MOCK_HELD_ADMISSION_PROBE' "$OUT_FILE" ||
    ! grep -Fq 'MOCK_WEBSOCKET_PROBE' "$OUT_FILE" ||
    grep -Fq 'MOCK_TELNET_PROBE' "$OUT_FILE" ||
    ! grep -Fq 'public successful admission remains unproved' "$OUT_FILE"; then
    echo "held-admission image smoke did not retain truthful qualification and backend proof" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi

  : > "$step_output"
  GITHUB_OUTPUT="$step_output" GITHUB_EVENT_NAME=pull_request SMOKE_IMAGE_LOCAL_ONLY=true \
    FIREMUD_SMOKE_HELD_PLAY_PHASE=login run_diagnostic_smoke_case held-login false 0 false 0 "" held
  [[ "$(cat "$step_output")" == 'held_play_phase=login' ]]
  grep -Fq 'held PLAY phase login' "$OUT_FILE"

  : > "$step_output"
  GITHUB_OUTPUT="$step_output" run_diagnostic_smoke_case output-failure false 37 false 37 "" held
  [[ ! -s "$step_output" ]]
  GITHUB_OUTPUT="$step_output" run_diagnostic_smoke_case output-config-only true 0 false 0
  [[ ! -s "$step_output" ]]

  SMOKE_TEST_HELD_ADMISSION_STATUS=37 run_diagnostic_smoke_case held-probe-failure false 0 false 37 "" held
  if [[ -e "$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-held-probe-failure.resources" ]]; then
    echo "held-admission probe failure did not clean up its run-owned Compose project" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
  if grep -Fq 'MOCK_WEBSOCKET_PROBE' "$OUT_FILE"; then
    echo "held-admission image smoke continued to positive backend proof after a failed edge assertion" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi

  run_diagnostic_smoke_case held-gateway-override false 0 false 1 "" held http://localhost:8180
  grep -Fq 'requires the canonical localhost:8080 endpoint' "$ERR_FILE"
  if grep -Fq 'MOCK_HELD_ADMISSION_PROBE' "$OUT_FILE"; then
    echo "held-admission Gateway override reached the edge probe" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
  run_diagnostic_smoke_case held-tcp-management-override false 0 false 1 "" held "" http://localhost:8189
  grep -Fq 'requires the canonical localhost:8089 endpoint' "$ERR_FILE"
  if grep -Fq 'MOCK_HELD_ADMISSION_PROBE' "$OUT_FILE"; then
    echo "held-admission TCP management override reached the edge probe" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
  run_diagnostic_smoke_case held-telnet-host-override false 0 false 1 "" held "" "" 127.0.0.1
  grep -Fq 'requires the canonical localhost:2323 endpoint' "$ERR_FILE"
  if grep -Fq 'MOCK_HELD_ADMISSION_PROBE' "$OUT_FILE"; then
    echo "held-admission Telnet host override reached the edge probe" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
  run_diagnostic_smoke_case held-telnet-port-override false 0 false 1 "" held "" "" "" 2324
  grep -Fq 'requires the canonical localhost:2323 endpoint' "$ERR_FILE"
  if grep -Fq 'MOCK_HELD_ADMISSION_PROBE' "$OUT_FILE"; then
    echo "held-admission Telnet port override reached the edge probe" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi

  for binding in gateway tcp-management tcp-telnet; do
    run_diagnostic_smoke_case \
      "held-unbound-$binding" false 0 false 1 "" held "" "" "" "" "$binding"
    if ! grep -Fq 'does not publish' "$ERR_FILE" || grep -Fq 'MOCK_HELD_ADMISSION_PROBE' "$OUT_FILE"; then
      echo "held-admission proof did not fail its run-owned $binding port attribution" >&2
      cat "$OUT_FILE" >&2
      cat "$ERR_FILE" >&2
      return 1
    fi
  done

  run_diagnostic_smoke_case config-only true 37 false 0
  if [[ -e "$TEST_OWNERSHIP_DIR/${TEST_RUN_ID}-config-only.mounts" ]] ||
    grep -Fq 'MOCK_LOG service=' "$OUT_FILE" || grep -Fq 'MOCK_WEBSOCKET_PROBE' "$OUT_FILE"; then
    echo "config-only smoke unexpectedly started the stack or printed failure diagnostics" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi

  run_diagnostic_smoke_case diagnostic-failure false 37 true 37
  if ! grep -Fq 'Could not capture run-owned smoke service logs.' "$ERR_FILE"; then
    echo "diagnostic command failure was not reported" >&2
    cat "$OUT_FILE" >&2
    cat "$ERR_FILE" >&2
    return 1
  fi
  for service in game-design-service game-session-service world-management-service; do
    if ! grep -Fq "MOCK_LOG service=$service safeDiagnostic=true" "$OUT_FILE"; then
      echo "diagnostic capture failure prevented attempting logs for $service" >&2
      cat "$OUT_FILE" >&2
      cat "$ERR_FILE" >&2
      return 1
    fi
  done
}

run_protected_digest_regressions() (
  local source_root="$TEST_OWNERSHIP_DIR/source-checkout"
  mkdir -p "$source_root/docker" "$source_root/dev-tools"
  ln -s "$ROOT_DIR/.env.sample" "$source_root/.env.sample"
  ln -s "$ROOT_DIR/dev-tools/certs" "$source_root/dev-tools/certs"
  ln -s "$ROOT_DIR/services" "$source_root/services"
  local compose_file
  for compose_file in docker-compose.yml docker-compose.override.yml \
    docker-compose.grpc-mtls.override.yml; do
    ln -s "$ROOT_DIR/docker/$compose_file" "$source_root/docker/$compose_file"
  done

  cat >"$source_root/docker/docker-compose.smoke-images.override.yml" <<'TAG_ONLY_OVERRIDE'
services:
  account-service:
    image: ghcr.io/example/account-service:legacy-smoke
TAG_ONLY_OVERRIDE
  ln -s "$ROOT_DIR" "$source_root/.trusted-runtime-workflow"

  local digest_map
  digest_map="$(jq -cn '
    ["account-service", "automation-scripting-service", "entity-management-service",
     "game-design-service", "game-logic-service", "game-session-service", "logging-admin-service",
     "social-groups-service", "spring-cloud-gateway", "tcp-proxy-service", "world-management-service"]
    | to_entries | map({key: .value, value: ("sha256:" + ("a" * (63 - .key)) + ("b" * (1 + .key)))})
    | from_entries')"

  local export_references="$TEST_OWNERSHIP_DIR/export-runtime-refs.sh"
  local install_override="$TEST_OWNERSHIP_DIR/install-trusted-override.sh"
  local workflow_smoke="$TEST_OWNERSHIP_DIR/workflow-smoke.sh"
  local exported_refs="$TEST_OWNERSHIP_DIR/runtime-refs.env"
  python3 - "$ROOT_DIR/.github/workflows/smoke-full.yml" "$install_override" "$workflow_smoke" <<'PY_EXPORT' >"$export_references"
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text())
steps = {step.get("name"): step for job in workflow["jobs"].values() for step in job["steps"]}
Path(sys.argv[2]).write_text(steps["Install the trusted digest-aware smoke override"]["run"])
smoke_step = steps["🧪 Run Canonical Image Smoke Proof"]
assert smoke_step["env"]["FIREMUD_SMOKE_RUNTIME_DIGESTS"] == "${{ inputs.runtime_digests }}"
Path(sys.argv[3]).write_text(smoke_step["run"])
print(steps["Export exact runtime image references"]["run"])
PY_EXPORT
  local workflow_sha
  workflow_sha="$(git -C "$ROOT_DIR" rev-parse HEAD)"
  (cd "$source_root" && GITHUB_WORKFLOW_SHA="$workflow_sha" bash -e "$install_override")
  RUNTIME_DIGESTS="$digest_map" GITHUB_ENV="$exported_refs" bash -e "$export_references"
  local image_ref
  while IFS= read -r image_ref; do
    export "${image_ref:?}"
  done <"$exported_refs"

  # The retained Account image and the staged gateway use distinct exact
  # digests. Real Compose rendering and the verifier run without a local
  # candidate tag, a registry resolver, or a container startup.
  if ! (
    GITHUB_ACTIONS=true GITHUB_RUN_ID="$TEST_RUN_ID-digest-config" GITHUB_RUN_ATTEMPT=1 \
      GITHUB_JOB=smoke-image-env-contract COMPOSE_PROJECT_NAME="smoke-full-$TEST_RUN_ID-digest-config-1" \
      FIREMUD_SMOKE_TEST_MODE=1 FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
      SMOKE_IMAGE_TAG=contract-smoke-tag SMOKE_COMPOSE_CONFIG_ONLY=true \
      FIREMUD_SMOKE_SOURCE_ROOT="$source_root" FIREMUD_SMOKE_RUNTIME_DIGESTS="$digest_map" \
      bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh"
  ) >"$OUT_FILE" 2>"$ERR_FILE"; then
    cat "$OUT_FILE" "$ERR_FILE" >&2
    return 1
  fi
  [[ -e "$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-config.docker-config-json" ]]
  [[ ! -e "$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-config.up" ]]
  [[ ! -e "$TEST_OWNERSHIP_DIR/disallowed-compose-operations" ]]

  # Tag-only smoke ignores a leftover source-root override and uses its own
  # checkout, so it never stages or deletes .env files elsewhere.
  if ! (
    GITHUB_ACTIONS=true GITHUB_RUN_ID="$TEST_RUN_ID-tag-root" GITHUB_RUN_ATTEMPT=1 \
      GITHUB_JOB=smoke-image-env-contract COMPOSE_PROJECT_NAME="smoke-full-$TEST_RUN_ID-tag-root-1" \
      FIREMUD_SMOKE_TEST_MODE=1 FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
      SMOKE_IMAGE_TAG=contract-smoke-tag SMOKE_COMPOSE_CONFIG_ONLY=true \
      FIREMUD_SMOKE_SOURCE_ROOT="$TEST_OWNERSHIP_DIR/not-a-checkout" \
      bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh"
  ) >"$OUT_FILE" 2>"$ERR_FILE"; then
    cat "$OUT_FILE" "$ERR_FILE" >&2
    return 1
  fi
  [[ ! -e "$TEST_OWNERSHIP_DIR/not-a-checkout" ]]

  local invalid_digest_map
  invalid_digest_map="$(jq -c '.postgres = ."world-management-service" | del(."world-management-service")' <<<"$digest_map")"
  FIREMUD_SMOKE_SOURCE_ROOT="$source_root" FIREMUD_SMOKE_RUNTIME_DIGESTS="$invalid_digest_map" \
    run_diagnostic_smoke_case digest-wrong-service false 0 false 1
  grep -Fxq 'Protected smoke requires exactly the canonical runtime image services' "$ERR_FILE"
  [[ ! -e "$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-wrong-service.up" ]]

  local drift
  local retained_run_id="$TEST_RUN_ID-digest-pinned"
  local entrypoint_log="$TEST_OWNERSHIP_DIR/protected-entrypoint.log"
  cat >"$source_root/dev-tools/verify-smoke-images.sh" <<'CANDIDATE_VERIFIER'
echo "protected smoke unexpectedly selected the source's verifier" >&2
exit 89
CANDIDATE_VERIFIER
  (
    cd "$source_root"
    unset FIREMUD_SMOKE_SOURCE_ROOT
    GITHUB_WORKSPACE="$source_root" \
      GITHUB_ACTIONS=true GITHUB_RUN_ID="$retained_run_id" GITHUB_RUN_ATTEMPT=1 \
      GITHUB_JOB=smoke-image-env-contract COMPOSE_PROJECT_NAME="smoke-full-$retained_run_id-1" \
      FIREMUD_SMOKE_TEST_MODE=1 FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
      SMOKE_IMAGE_TAG=contract-smoke-tag FIREMUD_SMOKE_RUNTIME_DIGESTS="$digest_map" \
      SMOKE_TEST_DIAGNOSTICS_MODE=true SMOKE_TEST_ENTRYPOINT_LOG="$entrypoint_log" \
      bash "$workflow_smoke"
  ) >"$OUT_FILE" 2>"$ERR_FILE" || {
    cat "$OUT_FILE" "$ERR_FILE" >&2
    return 1
  }
  grep -Fxq "$(printf '%s\t%s' '.trusted-runtime-workflow/dev-tools/verify-smoke-images.sh' "$source_root")" "$entrypoint_log"
  [[ -s "$TEST_OWNERSHIP_DIR/$retained_run_id.up" && -e "$TEST_OWNERSHIP_DIR/$retained_run_id.resources" ]]
  # The verifier stages .env files for Compose and removes them on exit; this
  # checks only that none is left behind.
  [[ ! -e "$source_root/.env" && ! -e "$source_root/docker/.env" ]]
  (
    cd "$source_root"
    unset FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH
    GITHUB_WORKFLOW_SHA="$workflow_sha" \
      GITHUB_ACTIONS=true GITHUB_RUN_ID="$retained_run_id" GITHUB_RUN_ATTEMPT=1 \
      GITHUB_JOB=smoke-image-env-contract COMPOSE_PROJECT_NAME="smoke-full-$retained_run_id-1" \
      FIREMUD_SMOKE_TEST_MODE=1 FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
      SMOKE_IMAGE_TAG=contract-smoke-tag FIREMUD_SMOKE_SOURCE_ROOT="$source_root" \
      FIREMUD_SMOKE_RUNTIME_DIGESTS="$digest_map" SMOKE_TEST_WORKFLOW_STOP=true \
      SMOKE_TEST_CHECK_STOP_CONFIG=true \
      SMOKE_TEST_DIAGNOSTICS_MODE=true bash "$TEST_OWNERSHIP_DIR/stop-smoke-stack.sh"
  )
  [[ -e "$TEST_OWNERSHIP_DIR/$retained_run_id.down" && ! -e "$TEST_OWNERSHIP_DIR/$retained_run_id.resources" ]]
  local retained_cert_root
  IFS= read -r retained_cert_root <"$TEST_OWNERSHIP_DIR/$retained_run_id.mounts"
  [[ ! -e "${retained_cert_root%.grpc-mtls}.marker" ]]
  [[ ! -e "${retained_cert_root%.grpc-mtls}.compose.json" ]]
  for drift in image build teardown retry; do
    FIREMUD_SMOKE_SOURCE_ROOT="$source_root" FIREMUD_SMOKE_RUNTIME_DIGESTS="$digest_map" \
      SMOKE_TEST_PROTECTED_DRIFT="$drift" SMOKE_COMPOSE_UP_ATTEMPTS=2 SMOKE_COMPOSE_UP_RETRY_DELAY_SECONDS=0 \
      run_diagnostic_smoke_case "digest-$drift" false 0 false 1
    grep -Fq 'Effective smoke Compose does not select the fixed digest without a build for spring-cloud-gateway' "$ERR_FILE"
    if [[ "$drift" == retry ]]; then
      [[ "$(<"$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-$drift.up")" == up ]]
      [[ ! -e "$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-$drift.resources" ]]
      local project_key marker
      project_key="$(printf '%s' "smoke-full-$TEST_RUN_ID-digest-$drift-1" | sha256sum)"
      marker="$TEST_OWNERSHIP_DIR/${project_key%% *}.marker"
      [[ ! -e "$marker" && ! -L "$marker" ]]
    else
      [[ ! -e "$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-$drift.up" ]]
      if [[ "$drift" == teardown ]]; then
        [[ -e "$TEST_OWNERSHIP_DIR/$TEST_RUN_ID-digest-$drift.down" ]]
        if grep -Fq 'Capturing bounded run-owned smoke logs' "$ERR_FILE"; then
          echo 'Smoke logs captured before Compose startup was attempted' >&2
          exit 1
        fi
      fi
    fi
  done
)

cleanup() {
  rm -f "$ERR_FILE" "$OUT_FILE"
  rm -rf -- "$TEST_OWNERSHIP_DIR"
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
FIREMUD_AUTH_JWT_SECRET=contract-override-jwt-secret
SMOKE_IMAGE_REF_ACCOUNT_SERVICE=example.invalid/account-service:older
EOF

unset FIREMUD_SMOKE_RUNTIME_DIGESTS
if [[ "$DIAGNOSTICS_ONLY" == true ]]; then
  run_failure_diagnostic_regressions
  echo "smoke image failure diagnostics contract checks passed"
  exit 0
fi

GITHUB_ACTIONS=true \
GITHUB_RUN_ID="$TEST_RUN_ID" \
GITHUB_RUN_ATTEMPT=1 \
GITHUB_JOB=smoke-image-env-contract \
COMPOSE_PROJECT_NAME="smoke-full-$TEST_RUN_ID-1" \
FIREMUD_SMOKE_TEST_MODE=1 \
FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
SMOKE_IMAGE_TAG=contract-smoke-tag \
SMOKE_COMPOSE_CONFIG_ONLY=true \
SMOKE_TEST_ASSERT_TAG_ONLY=true \
bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh" >"$OUT_FILE" 2>"$ERR_FILE"

if grep -q 'variable is not set' "$ERR_FILE"; then
  echo "verify-smoke-images left compose variables unresolved:" >&2
  cat "$ERR_FILE" >&2
  exit 1
fi

if grep -q 'Defaulting to a blank string' "$ERR_FILE"; then
  echo "verify-smoke-images detected and rejected blank-string Compose defaults:" >&2
  cat "$ERR_FILE" >&2
  exit 1
fi

GITHUB_ACTIONS=true \
GITHUB_RUN_ID="$TEST_RUN_ID" \
GITHUB_RUN_ATTEMPT=1 \
GITHUB_JOB=smoke-image-env-contract \
COMPOSE_PROJECT_NAME="smoke-full-$TEST_RUN_ID-1" \
FIREMUD_SMOKE_TEST_MODE=1 \
FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
SMOKE_IMAGE_TAG=contract-smoke-tag \
SMOKE_IMAGE_LOCAL_ONLY=true \
SMOKE_COMPOSE_CONFIG_ONLY=true \
bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh" >"$OUT_FILE" 2>"$ERR_FILE"

if grep -q 'Defaulting to a blank string' "$ERR_FILE"; then
  echo "local-only smoke configuration detected and rejected blank-string Compose defaults:" >&2
  cat "$ERR_FILE" >&2
  exit 1
fi

if SMOKE_IMAGE_TAG=contract-smoke-tag \
  SMOKE_MINIO_LOCAL_ONLY=true \
  SMOKE_COMPOSE_CONFIG_ONLY=true \
  bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh" >"$OUT_FILE" 2>"$ERR_FILE"; then
  echo "PR-local MinIO smoke accepted missing built image references and IDs" >&2
  exit 1
fi

if ! grep -Fq 'SMOKE_MINIO_LOCAL_ONLY=true requires a unique local server image tag.' "$ERR_FILE"; then
  echo "PR-local MinIO smoke did not reject the missing server image tag with the expected error" >&2
  cat "$ERR_FILE" >&2
  exit 1
fi

if ! GITHUB_ACTIONS=true \
  GITHUB_RUN_ID="$TEST_RUN_ID" \
  GITHUB_RUN_ATTEMPT=1 \
  GITHUB_JOB=smoke-image-env-contract \
  COMPOSE_PROJECT_NAME="smoke-full-$TEST_RUN_ID-1" \
  FIREMUD_SMOKE_TEST_MODE=1 \
  FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_OWNERSHIP_DIR" \
  SMOKE_IMAGE_TAG=contract-smoke-tag \
  SMOKE_MINIO_LOCAL_ONLY=true \
  SMOKE_MINIO_SERVER_IMAGE=firemud-minio-server-smoke:contract \
  SMOKE_MINIO_CLIENT_IMAGE=firemud-minio-client-smoke:contract \
  SMOKE_MINIO_SERVER_IMAGE_ID=sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  SMOKE_MINIO_CLIENT_IMAGE_ID=sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
  SMOKE_COMPOSE_CONFIG_ONLY=true \
  bash "$ROOT_DIR/dev-tools/verify-smoke-images.sh" >"$OUT_FILE" 2>"$ERR_FILE"; then
  echo "PR-local MinIO smoke positive path failed:" >&2
  cat "$OUT_FILE" >&2
  cat "$ERR_FILE" >&2
  exit 1
fi

if ! grep -q 'Verified PR-local MinIO Compose image tags and pull policies.' "$OUT_FILE"; then
  echo "PR-local MinIO smoke did not prove the rendered image tags and no-pull policy" >&2
  cat "$OUT_FILE" >&2
  cat "$ERR_FILE" >&2
  exit 1
fi

if grep -q -- '--pull never' "$ROOT_DIR/dev-tools/verify-smoke-images.sh"; then
  echo "local-only smoke must not suppress pulls for external dependency images" >&2
  exit 1
fi

# shellcheck disable=SC2016 # Match the literal Compose interpolation contract.
if [[ "$(grep -Fc 'pull_policy: ${SMOKE_IMAGE_PULL_POLICY:-always}' "$ROOT_DIR/docker/docker-compose.smoke-images.override.yml")" -ne 11 ]]; then
  echo "every FireMUD smoke image must use the configurable per-service pull policy" >&2
  exit 1
fi

run_failure_diagnostic_regressions
run_protected_digest_regressions

echo "smoke image env contract checks passed"
