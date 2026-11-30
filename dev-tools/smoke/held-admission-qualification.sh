#!/usr/bin/env bash
set -euo pipefail

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  echo "Held-admission qualification must be invoked by sourcing it from the run-owned smoke wrapper." >&2
  exit 2
fi

HELD_ADMISSION_REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

# The smoke mTLS profile enables pre-v1 gate waivers (ADR 0185): Gateway and TCP
# Proxy then admit gameplay and cannot stay held. A held request, such as the
# trusted default-branch refresh, runs the full baseline proof instead. Only the
# diagnostics contract may keep exercising the held wrapper.
apply_pre_v1_waived_admission_qualification() {
  [[ "${FIREMUD_SMOKE_ADMISSION_QUALIFICATION:-}" == "held" ]] || return 0
  if [[ "${FIREMUD_SMOKE_TEST_MODE:-}" == "1" && "${SMOKE_TEST_HELD_IGNORES_WAIVERS:-}" == "true" ]]; then
    return 0
  fi
  if grep -Eq '^[[:space:]]*FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED:[[:space:]]*"true"' \
    "$HELD_ADMISSION_REPO_ROOT/docker/docker-compose.grpc-mtls.override.yml"; then
    echo "Held admission is unattainable with pre-v1 gate waivers enabled; running the baseline proof." >&2
    FIREMUD_SMOKE_ADMISSION_QUALIFICATION=baseline
  fi
}

run_held_admission_qualification() {
  local gateway_api_base="${SMOKE_GATEWAY_API_BASE:-http://localhost:8080}"
  local tcp_proxy_api_base="${SMOKE_TCP_PROXY_API_BASE:-http://localhost:8089}"
  local telnet_host="${SMOKE_TELNET_HOST:-localhost}"
  local telnet_port="${TCP_PROXY_PORT:-2323}"

  if [[ "${FIREMUD_SMOKE_ADMISSION_QUALIFICATION:-}" != "held" ]]; then
    echo "Set FIREMUD_SMOKE_ADMISSION_QUALIFICATION=held to run this qualification." >&2
    return 1
  fi
  if [[ "$gateway_api_base" != "http://localhost:8080" ]]; then
    echo "Held-admission Gateway probe requires the canonical localhost:8080 endpoint." >&2
    return 1
  fi
  if [[ "$tcp_proxy_api_base" != "http://localhost:8089" ]]; then
    echo "Held-admission TCP Proxy probe requires the canonical localhost:8089 endpoint." >&2
    return 1
  fi
  if [[ "$telnet_host" != "localhost" || "$telnet_port" != "2323" ]]; then
    echo "Held-admission Telnet probe requires the canonical localhost:2323 endpoint." >&2
    return 1
  fi
  if ! declare -F require_run_owned_compose_service >/dev/null; then
    echo "Held-admission qualification requires the run-owned Compose service guard." >&2
    return 1
  fi

  require_run_owned_compose_service gateway 8080 8080 || return 1
  require_run_owned_compose_service tcp-proxy-service 8080 8089 || return 1
  require_run_owned_compose_service tcp-proxy-service 2323 2323 || return 1

  export SMOKE_GATEWAY_API_BASE="$gateway_api_base"
  export SMOKE_TCP_PROXY_API_BASE="$tcp_proxy_api_base"
  export SMOKE_TELNET_HOST="$telnet_host"
  export TCP_PROXY_PORT="$telnet_port"
  PYTHONPATH="$HELD_ADMISSION_REPO_ROOT/dev-tools/smoke${PYTHONPATH:+:$PYTHONPATH}" \
    python3 - "$@" <<'PY'
import sys

from held_admission_qualification import run_qualification

raise SystemExit(run_qualification(sys.argv[1:]))
PY
}
